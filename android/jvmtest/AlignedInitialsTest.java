package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

/** Regression tests using the same assets and deferred ranking path as the IME. */
public final class AlignedInitialsTest {
    private static int count;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        count++;
    }

    private static String initials(String pinyin) {
        StringBuilder keys=new StringBuilder();
        for (String s:pinyin.split("[ '/]")) if (!s.isEmpty()) keys.append(s.charAt(0));
        return keys.toString();
    }

    private static String signature(List<Engine.Candidate> candidates) {
        StringBuilder s=new StringBuilder();
        for (Engine.Candidate c:candidates)
            s.append(c.text).append(':').append(c.consumed).append(':').append(c.score).append(';');
        return s.toString();
    }

    private static List<Engine.Candidate> deferred(Engine e,String keys) {
        List<Engine.Candidate> before=e.query(keys,false);
        String snapshot=signature(before);
        List<Engine.Candidate> list=e.rerankCopy(before);
        check(snapshot.equals(signature(before)),"deferred pass mutated first page");
        if (list==null) list=before;
        check(!list.isEmpty() && !list.get(0).completion,keys+" automatic result");
        return list;
    }

    private static void topThree(Engine e,String keys,String expected) {
        List<Engine.Candidate> cs=deferred(e,keys);
        int found=0;
        for (int i=0;i<Math.min(3,cs.size());i++) {
            Engine.Candidate c=cs.get(i);
            if (!c.completion && c.consumed==keys.length() && expected.equals(c.text)) found++;
        }
        check(found==1,keys+" -> "+expected+" (first "+cs.get(0).text+")");
    }

    private static void sentence(Engine e,String code,String target) {
        e.resetSession("example.chat");
        List<Engine.Candidate> list=deferred(e,code);
        check(list.get(0).text.equals(target),code+" -> "+list.get(0).text);
        check(e.query(code).get(0).text.equals(target),"blocking and deferred rankings agree");
        check(list.size()<=e.maxCandidates+Engine.MAX_EXACT_TAIL,"bounded list");
        HashSet<String> choices=new HashSet<>();
        for (int i=0;i<3;i++) {
            Engine.Candidate c=list.get(i);
            check(e.current(c) && !c.completion && !c.corrected && c.extra==null,"ordinary current candidate");
            check(code.length()==c.consumed && c.text.length()==code.length(),"no lost letter");
            check(code.equals(initials(e.pinyinOf(c))),"reading matches every key");
            check(choices.add(c.text),"no duplicate on first page");
        }
        int rows=e.user.recordCount();
        Engine.SelectResult choice=e.selectDeferred(code,list.get(0),true);
        check(target.equals(choice.commit) && choice.remaining.isEmpty(),"complete commit");
        check(e.user.recordCount()==rows,"no training before editor acknowledgement");
        e.acknowledge(choice);
        check(e.user.recordCount()==rows+1 && code.equals(initials(e.user.records().get(0).reading)),
                "learning uses the confirmed canonical reading");
    }

    private static void load(Engine e,Path p) throws IOException {
        try (InputStream in=Files.newInputStream(p.resolve("aligned-zh.bin"))) { e.loadAligned(in); }
    }

    private static void bypass(Engine e,Path p,String code) throws IOException {
        String on=signature(deferred(e,code));
        e.loadAligned(null);
        check(on.equals(signature(deferred(e,code))),"must use original ranking for "+code);
        load(e,p);
    }

    private static void reject(Engine e,byte[] bytes,boolean aligned) throws IOException {
        try (InputStream in=new ByteArrayInputStream(bytes)) {
            if (aligned) e.loadAligned(in); else e.loadChatSpellings(in);
            throw new AssertionError("accepted corrupt asset");
        } catch (IOException expected) { count++; }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=2) throw new IllegalArgumentException("DATA PREDICTION");
        Path path=Paths.get(args[1]);
        Engine e=PredictionEval.load(new String[]{args[0],"",args[1]});
        try {
            for (boolean aligned:new boolean[]{false,true}) {
                byte[] b=Files.readAllBytes(path.resolve(aligned ? "aligned-zh.bin" : "chat-spellings.bin"));
                reject(e,Arrays.copyOf(b,b.length-1),aligned);
                reject(e,Arrays.copyOf(b,b.length+1),aligned);
                b[4]=0; b[5]=0; b[6]=0; b[7]=0;
                reject(e,b,aligned);
            }
            sentence(e,"njtwscsm","你今天晚上吃什么");
            sentence(e,"wmyqqcfb","我们一起去吃饭吧");
            sentence(e,"wmyqqkdym","我们一起去看电影吗");
            e.resetSession("example.chat");
            String code="wmyqqcfb";
            e.privacy=true;
            int before=e.user.recordCount();
            bypass(e,path,code);
            e.acknowledge(e.selectDeferred(code,deferred(e,code).get(0),true));
            check(e.user.recordCount()==before,"private selection");
            e.privacy=false;
            e.resetSession("example.chat");
            e.preferChat=false;
            bypass(e,path,code);
            e.preferChat=true;
            e.enhanceIncomplete=false;
            bypass(e,path,code);
            e.enhanceIncomplete=true;
            List<Engine.Candidate> pending=e.query(code,false);
            e.offerStarters=false;
            check(signature(e.query(code)).equals(signature(e.rerankCopy(pending))),"switch while ranking");
            bypass(e,path,code);
            e.offerStarters=true;
            e.offerNext=false;
            bypass(e,path,code);
            e.offerNext=true;
            for (String s:new String[]{"nihao","nihaom","wmy'qqcfb","wmyqq","wanshan","woaini"})
                bypass(e,path,s);
            check(ChatSpellings.bounced("shennme","shenme"),"one extra key");
            check(ChatSpellings.bounced("jintiann","jintian"),"trailing repeat");
            check(!ChatSpellings.bounced("shennnme","shenme"),"do not remove two keys");
            check(!ChatSpellings.bounced("shendme","shenme"),"not a repeat");
            check(!ChatSpellings.bounced("shenn'me","shenme"),"explicit separator");
            topThree(e,"shennme","什么");
            topThree(e,"mmingtian","明天");
            topThree(e,"women","我们");
            // An intact syllable plus an edited one must not turn into
            // a sentence simply because a/e/o are legal zero initials.
            topThree(e,"fengshwng","丰盛");
            topThree(e,"gandpng","感动");
            topThree(e,"gongzhng","公众");
            topThree(e,"zhongsgongy","中山公园");
            e.t9=true;
            for (String[] pair:new String[][]{{"shenme","什么"},{"zaijian","再见"},{"nihao","你好"},
                    {"jintian","今天"},{"woaini","我爱你"}})
                topThree(e,Engine.toT9(pair[0]),pair[1]);
            bypass(e,path,"ni'426");
            e.t9=false;
            e.loadDaily(null);
            topThree(e,"nihao","你好");
            System.out.println("PASS "+count+" aligned initials, repeated key and T9 checks");
        } finally {
            e.loadDaily(null);
            e.neural.close();
        }
    }
}
