package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** Regression checks against the shipped files, including the two-pass keyboard path. */
public final class SpokenModelTest {
    private static int checks;

    private static void check(boolean ok,String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private static String snapshot(List<Engine.Candidate> candidates) {
        StringBuilder s=new StringBuilder();
        for (Engine.Candidate c:candidates)
            s.append(c.text).append('/').append(c.consumed).append('/').append(c.score).append(' ');
        return s.toString();
    }

    private static List<Engine.Candidate> ranked(Engine e,String input) {
        List<Engine.Candidate> a=e.query(input,false);
        String old=snapshot(a);
        List<Engine.Candidate> b=e.rerankCopy(a);
        check(snapshot(a).equals(old),"first frame changed");
        if (b==null) b=a;
        check(!b.isEmpty() && !b.get(0).completion && !b.get(0).isSymbol(),"no tap-only head "+input);
        HashSet<String> seen=new HashSet<>();
        for (int i=0;i<Math.min(5,b.size());i++) {
            Engine.Candidate c=b.get(i);
            check(seen.add(c.text) && e.current(c),"duplicate or stale "+input+" "+c.text);
        }
        return b;
    }

    private static Engine.Candidate find(List<Engine.Candidate> items,String text,int limit) {
        for (int i=0;i<Math.min(limit,items.size());i++) if (items.get(i).text.equals(text)) return items.get(i);
        throw new AssertionError(text+" missing from "+snapshot(items));
    }

    private static void reject(Engine e,byte[] bytes) {
        try {
            e.loadSpoken(new ByteArrayInputStream(bytes));
            throw new AssertionError("accepted broken PSR1");
        } catch (IOException expected) { checks++; }
    }

    private static void chinese(Engine e,Path models) throws Exception {
        byte[] bytes=Files.readAllBytes(models.resolve("spoken.bin"));
        reject(e,Arrays.copyOf(bytes,bytes.length-1));
        reject(e,Arrays.copyOf(bytes,bytes.length+1));
        for (int offset:new int[]{0,4,8,12,16,20,21,29}) {
            byte[] altered=bytes.clone();
            altered[offset]=(byte)0xff;
            reject(e,altered);
        }
        for (String[] test:new String[][]{{"yyds","永远的神"},{"xswl","笑死我了"},{"nzgmn","你在干嘛呢"},
                {"wmsjd","我马上就到"},{"xiexien","谢谢你"},{"wozailushangne","我在路上呢"},
                {"yongyuandes","永远的神"},{"qingxujiazhi","情绪价值"},
                {"nue","虐"},{"lue","略"},{"shenmo","什么"},{"nihaom","你好吗"},{"hhhh","哈哈哈哈"}}) {
            e.resetSession("test.chat");
            String code=test[0];
            Engine.Candidate c=find(ranked(e,code),test[1],3);
            check(c.consumed==code.length() && !c.completion && !c.isSymbol(),"consumption "+code);
            find(e.query(code),test[1],3);
            Engine.SelectResult choice=e.selectDeferred(code,c,false);
            check(test[1].equals(choice.commit) && choice.remaining.isEmpty(),"commit "+code);
            e.acknowledge(choice);
        }
        e.t9=true;
        for (String[] test:new String[][]{{"yongyuandeshen","永远的神"},{"xswl","笑死我了"},
                {"qingxujiazhi","情绪价值"},{"wmsjd","我马上就到"}}) {
            e.resetSession("test.chat");
            String code=Engine.toT9(test[0]);
            Engine.Candidate c=find(ranked(e,code),test[1],5);
            check(c.consumed==code.length() && !c.completion,"T9 consumed "+code);
        }
        e.t9=false;
        e.resetSession("test.chat");
        e.setContext("我马上");
        Engine.Candidate end=find(e.predictNext(12),"就到",3);
        check(end.prediction && end.consumed==0,"next");
        e.setContext("我在路");
        check(!e.current(end),"next expires");
        end=find(e.predictNext(12),"上呢",5);
        check("上呢".equals(e.select("",end,false).commit),"next commit");
        e.resetSession("test.chat");
        e.offerEmpty=false;
        check(e.predictNext(12).isEmpty(),"empty disabled");
        e.offerEmpty=true;
        e.setContext("我马上");
        e.offerNext=false;
        check(e.predictNext(12).isEmpty(),"next disabled");
        e.offerNext=true;
        e.resetSession("test.chat");
        e.offerCompletions=false;
        for (Engine.Candidate c:ranked(e,"xswl")) check(!c.completion,"no incomplete completions");
        e.offerCompletions=true;
        String code="yyds";
        List<Engine.Candidate> first=e.query(code,false);
        Engine.Candidate special=find(first,"永远的神",1);
        e.preferChat=false;
        check(!e.current(special),"chat change expires generated path");
        check(e.selectDeferred(code,special,true).commit==null,"no stale commit");
        check(snapshot(e.rerankCopy(first)).equals(snapshot(e.query(code))),"chat changed during rerank");
        String formal=snapshot(ranked(e,code));
        e.loadSpoken(null);
        check(formal.equals(snapshot(ranked(e,code))),"formal path unchanged");
        e.loadSpoken(new ByteArrayInputStream(bytes));
        e.preferChat=true;
        e.privacy=true;
        int count=e.user.recordCount();
        String privatePath=snapshot(ranked(e,code));
        e.loadSpoken(null);
        check(privatePath.equals(snapshot(ranked(e,code))),"private path unchanged");
        e.loadSpoken(new ByteArrayInputStream(bytes));
        e.select(code,ranked(e,code).get(0),true);
        check(e.user.recordCount()==count,"no private recording");
        e.privacy=false;
        e.resetSession("test.chat");
        e.enhanceIncomplete=false;
        String plain=snapshot(ranked(e,code));
        e.loadSpoken(null);
        check(plain.equals(snapshot(ranked(e,code))),"incomplete disabled");
        e.loadSpoken(new ByteArrayInputStream(bytes));
        e.enhanceIncomplete=true;
        e.offerStarters=false;
        plain=snapshot(ranked(e,code));
        e.loadSpoken(null);
        check(plain.equals(snapshot(ranked(e,code))),"opening disabled");
        e.offerStarters=true;
        e.loadSpoken(new ByteArrayInputStream(bytes));
        e.resetSession("test.chat");
        Engine.Candidate c=find(ranked(e,code),"永远的神",1);
        check("yong'yuan'de'shen".equals(e.pinyinOf(c)),e.pinyinOf(c));
        Engine.SelectResult r=e.selectDeferred(code,c,true);
        check(e.user.recordCount()==count && "永远的神".equals(r.commit),"await editor");
        e.acknowledge(r);
        check(e.user.recordCount()==count+1,"exactly one record after acknowledgement");
        String py=e.user.records().get(0).reading.replaceAll("[ '/]","");
        check(py.equals("yongyuandeshen"),"learn exact reading "+py);
    }

    private static void english(Path data,Path models,Path checksFile) throws Exception {
        for (String bad:new String[]{"PEC1\t0\n","PEC2\t1\nlol\t3\t1\n","PEC1\t1\nlol\t3\t1\nx",
                "PEC1\t1\none two\t3\t0\n","PEC1\t2\nlol\t3\t1\nlol\t1\t1\n","PEC1\t1\nlol\t6000\t0\n"}) {
            try {
                new EnglishChat(new ByteArrayInputStream(bad.getBytes(StandardCharsets.US_ASCII)));
                throw new AssertionError("accepted malformed chat table");
            } catch (IOException expected) { checks++; }
        }
        EnglishArchive.Assets assets=name -> Files.newInputStream(
                (name.startsWith("en_") ? data : models).resolve(name));
        EnglishArchive archive=new EnglishArchive(assets);
        EnglishEngine bare=archive.open(false);
        check(bare.autoCorrect("afk",null)!=null,"model deselected");
        EnglishEngine g=archive.open(true);
        try {
            String[] forms=Files.readAllLines(checksFile).get(0).split(" ");
            check(forms.length==102,"author cases");
            for (String word:forms) for (String form:new String[]{word,word.toUpperCase(Locale.ROOT)}) {
                check(g.autoCorrect(form,null)==null,"false correction "+form);
                LanguageEngine.Result view=EnglishCandidates.build(g,form,"hello",true,false,
                        false,false,Collections.<String>emptyList());
                check(form.equals(view.conversion) && form.equals(view.words.get(0)),"Space changed "+form);
            }
            for (String[] pair:new String[][]{{"teh","the"},{"wrold","world"},{"thabks","thanks"},{"dont","don't"}})
                check(pair[1].equals(g.autoCorrect(pair[0],null)),"spelling "+pair[0]);
            // The shipped word list also contains "recieve". Its correction
            // is offered first in suggestions but intentionally not forced.
            check(g.autoCorrect("recieve",null)==null &&
                    "receive".equals(g.suggest("recieve",null,3).get(0).word),"transposition suggestion");
            g.preferChat=false;
            check(g.autoCorrect("afk",null)!=null,"chat switched off");
            g.preferChat=true;
            g.privacy=true;
            check(g.autoCorrect("afk",null)!=null && g.predict("we can",5).isEmpty(),"no private prediction");
            g.privacy=false;
            check(g.autoCorrect("afk",null)==null,"preference restored");
            g.learn(null,"teh");
            g.adopt(archive.open(true));
            check(g.autoCorrect("afk",null)==null && g.autoCorrect("teh",null)==null,
                    "model refresh preserves learning");
            EnglishArchive missing=new EnglishArchive(name -> {
                if (name.equals("spoken-en.tsv")) throw new IOException("not installed");
                return assets.open(name);
            });
            g.adopt(missing.open(true));
            check(g.probe() && g.autoCorrect("afk",null)!=null,"compatible without optional English prior");
        } finally {
            bare.loadDaily(null);
            g.loadDaily(null);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=3) throw new IllegalArgumentException("DATA MODEL_DIRECTORY SPOKEN_DIRECTORY");
        Path models=Paths.get(args[1]);
        Engine e=PredictionEval.load(new String[]{args[0],"",args[1]});
        try { chinese(e,models); }
        finally { e.loadDaily(null); e.neural.close(); }
        english(Paths.get(args[0]),models,Paths.get(args[2],"english-checks.txt"));
        System.out.println("PASS "+checks+" conversation model and selection checks");
    }
}
