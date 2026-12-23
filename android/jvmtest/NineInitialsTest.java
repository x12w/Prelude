package com.shurufa.ime;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Whole-message nine-key replay, including the IME's two-pass selection contract. */
public final class NineInitialsTest {
    private static int checks;
    private static void check(boolean value,String label) {
        if (!value) throw new AssertionError(label);
        checks++;
    }

    private static String snapshot(List<Engine.Candidate> list) {
        StringBuilder b=new StringBuilder();
        for (Engine.Candidate c:list)
            b.append(c.text).append('/').append(c.score).append('/').append(c.consumed)
                    .append(c.corrected).append(c.completion).append(';');
        return b.toString();
    }

    private static List<Engine.Candidate> ranked(Engine e,String code) {
        List<Engine.Candidate> first=e.query(code,false);
        String old=snapshot(first);
        List<Engine.Candidate> next=e.rerankCopy(first);
        check(old.equals(snapshot(first)),"mutated first frame");
        return next==null ? first : next;
    }

    private static void baseline(Engine e,Engine ref,String code) {
        check(snapshot(e.query(code)).equals(snapshot(ref.query(code))),"blocking change: "+code);
        check(snapshot(ranked(e,code)).equals(snapshot(ranked(ref,code))),"deferred change: "+code);
    }

    private static Engine.Candidate find(List<Engine.Candidate> items,String word) {
        for (int i=0;i<Math.min(5,items.size());i++) if (items.get(i).text.equals(word)) return items.get(i);
        throw new AssertionError("missing "+word+" in "+snapshot(items.subList(0,Math.min(5,items.size()))));
    }

    private static String initials(String reading) {
        StringBuilder b=new StringBuilder();
        for (String s:reading.split("['/ ]")) if (!s.isEmpty()) b.append(Engine.t9Digit(s.charAt(0)));
        return b.toString();
    }

    // Exhaust the dictionary without running ORT for every row. Exercise the
    // same gate used before the new encoder, even when the word beam prunes a
    // valid full parse. This is separate from the end-to-end candidate replay.
    private static void fullSpellings(Engine engine,Path lexicon) throws Exception {
        java.lang.reflect.Method accepts=Engine.class.getDeclaredMethod("fullNineSpelling",String.class);
        accepts.setAccessible(true);
        int eligible=0;
        Set<String> codes=new HashSet<>();
        try (BufferedReader lines=Files.newBufferedReader(lexicon)) {
            for (String line;(line=lines.readLine())!=null;) {
                int start=line.indexOf('\t')+1, end=line.indexOf('\t',start);
                String full=line.substring(start,end).replace(" ","");
                if (full.length()<3 || full.length()>AlignedInitials.MAX) continue;
                eligible++;
                String code=Engine.toT9(full);
                if (codes.add(code) && !Boolean.TRUE.equals(accepts.invoke(engine,code)))
                    throw new AssertionError("full spelling reached digit model: "+full);
            }
        }
        check(!codes.isEmpty() && !Boolean.TRUE.equals(accepts.invoke(engine,"6767445")),
                "full-spelling gate is selective");
        System.out.println("PASS full-spelling gate: "+eligible+" readings / "+codes.size()+" numeric codes");
    }

    private static void protect(Engine e,Engine ref) {
        String code=Engine.toT9("nsmshhl");
        for (String s:new String[]{"nihao","wmyqqcfb","nsmshhl","nue","lue","woaini","shurufa","hhh"})
            baseline(e,ref,s);
        e.t9=ref.t9=true;
        for (String s:new String[]{"nihao","nue","lue","zahao","jintian","women","woaini","xiexie",
                "zhongguo","womenshizhongguoren","nihaoma","wanshanghao","nzgsm",
                "nihaom","xiexien","woxiangch","woxiangsh","jtwanshangyqchifanma",
                "jintianwanshangyqchifanma","zaodianxiuxib","wojinwanxiangchihg"})
            baseline(e,ref,Engine.toT9(s));
        for (String s:new String[]{"","6","64","64426","ni'426","644'2674","67617445","67607445",
                "444","4444","222222","9999999999999999999999999","8642826472452349846237972"})
            baseline(e,ref,s);
        e.privacy=ref.privacy=true;
        baseline(e,ref,code);
        e.privacy=ref.privacy=false;
        e.enhanceIncomplete=ref.enhanceIncomplete=false;
        baseline(e,ref,code);
        e.enhanceIncomplete=ref.enhanceIncomplete=true;
        e.preferChat=ref.preferChat=false;
        baseline(e,ref,code);
        e.preferChat=ref.preferChat=true;
        e.offerNext=ref.offerNext=false;
        baseline(e,ref,code);
        e.offerNext=ref.offerNext=true;
        e.offerStarters=ref.offerStarters=false;
        baseline(e,ref,code);
        e.offerStarters=ref.offerStarters=true;
        e.setContext("你说");
        ref.setContext("你说");
        baseline(e,ref,code);
        e.resetSession("chat");
        ref.resetSession("chat");
        for (String input:new String[]{"2745","9477","99293",code}) {
            List<Engine.Candidate> first=e.query(input,false);
            List<Engine.Candidate> with=e.rerankCopy(first);
            List<Engine.Candidate> direct=new ArrayList<>();
            for (Engine.Candidate c:first) if (!c.completion) direct.add(c);
            List<Engine.Candidate> without=e.rerankCopy(direct);
            Engine.Candidate a=(with==null ? first : with).get(0);
            Engine.Candidate b=(without==null ? direct : without).get(0);
            check(a.text.equals(b.text) && a.consumed==b.consumed && !a.completion,"tap changed choice");
        }
    }

    private static void coldReplies(Engine e,Engine ref) {
        String empty=Engine.toT9("nmtykm");
        check(ref.query(empty,false).isEmpty(),"empty baseline fixture");
        List<Engine.Candidate> frame=e.query(empty,false);
        check(!frame.isEmpty() && frame.get(0).text.equals("你明天有空吗"),"fill empty first frame");
        for (String[] pair:new String[][]{{"nmtykm","你明天有空吗"},{"jtwscsm","今天晚上吃什么"},
                {"zdxxb","早点休息吧"},{"nsmshhl","你什么时候回来"},{"wmyqqcfb","我们一起去吃饭吧"}}) {
            String code=Engine.toT9(pair[0]);
            List<Engine.Candidate> list=ranked(e,code);
            Engine.Candidate head=list.get(0);
            check(head.text.equals(pair[1]) && head.consumed==code.length(),"complete cold reply "+pair[0]);
            check(code.equals(initials(e.pinyinOf(head))),"terminal digit and reading "+pair[0]);
            int shown=0;
            for (Engine.Candidate item:list) if (item.text.equals(head.text)) shown++;
            check(shown==1,"unique whole sentence "+pair[0]);
        }
        e.offerEmpty=false;
        find(ranked(e,empty),"你明天有空吗");
        e.offerEmpty=true;
    }

    private static void contextual(Engine e,Engine ref) {
        final String code=Engine.toT9("wjdnsdhsydld");
        final String reply="我觉得你说的还是有道理的";
        for (Engine model:new Engine[]{e,ref}) {
            model.resetSession("chat");
            model.t9=true;
            model.setContext("刚才你说的");
        }
        List<Engine.Candidate> row=ranked(e,code);
        Engine.Candidate original=ranked(ref,code).get(0);
        check(row.get(0).text.equals(original.text) && row.get(0).consumed==original.consumed,
                "contextual alternative changed Space");
        Engine.Candidate match=find(row,reply);
        check(match.omitted==code.length() && code.equals(initials(e.pinyinOf(match))),
                "aligned contextual reading");
        find(e.query(code),reply);
        Engine.Candidate prefix=null;
        for (Engine.Candidate c:row.subList(0,Math.min(9,row.size()))) {
            if (c.text.equals("我觉得")) { prefix=c; break; }
            check(!c.text.equals("我觉"),"weak fragment outranked a common word");
        }
        check(prefix!=null && prefix.consumed==3 && e.current(prefix),"contextual prefix");
        Engine.SelectResult part=e.selectDeferred(code,prefix,false);
        check(part.remaining.equals(code.substring(3)) && e.pendingText().equals("我觉得"),
                "consumed a mixed spelling instead of three initials");
        check(ranked(e,part.remaining).get(0).text.equals(reply.substring(3)),"carry the aligned suffix");
        e.undoPendingPick();
        check(e.pendingText().isEmpty(),"undo contextual prefix");
        // A highly ambiguous numeric opening should offer another real
        // word, even if all the aligned sentences start with 我已经.
        e.setContext("你什么时候回来");
        String digits="9959453575";
        row=ranked(e,digits);
        find(row,"我已经在回家的路上了");
        Engine.Candidate alternative=null;
        for (Engine.Candidate c:row.subList(0,Math.min(9,row.size())))
            if (c.text.equals("现在")) alternative=c;
        check(alternative!=null && alternative.consumed==2,"common alternative for 99");
        part=e.selectDeferred(digits,alternative,false);
        check(part.commit==null && part.remaining.equals(digits.substring(2))
                && e.pendingText().equals("现在"),"alternative must consume only its own keys");
        check(!ranked(e,part.remaining).isEmpty(),"continue after a different opening");
        e.undoPendingPick();
        e.setContext("刚才你说的");
        match=find(ranked(e,code),reply);
        baseline(e,ref,Engine.toT9("womenshizhongguoren"));
        baseline(e,ref,Engine.toT9("jtwanshangyqchifanma"));
        baseline(e,ref,code.substring(0,3)+"'"+code.substring(3));
        baseline(e,ref,"555555555555");
        e.offerNext=ref.offerNext=false;
        check(!e.current(match),"opt-out invalidates a contextual reply");
        baseline(e,ref,code);
        e.offerNext=ref.offerNext=true;
        e.enhanceIncomplete=ref.enhanceIncomplete=false;
        baseline(e,ref,code);
        e.enhanceIncomplete=ref.enhanceIncomplete=true;
        e.privacy=ref.privacy=true;
        baseline(e,ref,code);
        e.privacy=ref.privacy=false;
        e.setContext("验证码");
        ref.setContext("验证码");
        baseline(e,ref,code);
        check(!e.current(match) && e.selectDeferred(code,match,false).commit==null,"stale reply");
        e.resetSession("chat");
        ref.resetSession("chat");
    }

    private static void select(Engine e) throws Exception {
        String code=Engine.toT9("nsmshhl"), word="你什么时候回来";
        e.resetSession("chat");
        List<Engine.Candidate> list=ranked(e,code);
        check(list.size()<=e.maxCandidates,"list cap");
        Engine.Candidate c=find(list,word);
        find(e.query(code),word);
        check(c.omitted==code.length() && code.equals(initials(e.pinyinOf(c))),"one digit per character");
        check(!c.prediction && !c.completion && !c.isSymbol() && e.current(c),"ordinary aligned choice");
        check(e.selectDeferred("2222222",c,false).commit==null,"stale digit sequence");
        e.t9=false;
        check(!e.current(c) && e.selectDeferred(code,c,false).commit==null,"stale layout");
        e.t9=true;
        e.setContext("昨天");
        check(!e.current(c) && e.selectDeferred(code,c,false).commit==null,"stale context");
        e.resetSession("chat");
        Set<String> old=WordPack.suppressedWords;
        try {
            WordPack.suppressedWords=Collections.singleton(word);
            for (Engine.Candidate other:ranked(e,code))
                check(!word.equals(other.text),"withdrawn phrase appeared");
        } finally { WordPack.suppressedWords=old; }
        c=find(ranked(e,code),word);
        int rows=e.user.recordCount();
        Engine.SelectResult selected=e.selectDeferred(code,c,true);
        check(word.equals(selected.commit) && selected.remaining.isEmpty(),"entire selection");
        check(e.user.recordCount()==rows,"no learning before acknowledgement");
        e.acknowledge(selected);
        check(e.user.recordCount()==rows+1 && code.equals(initials(e.user.records().get(0).reading)),
                "learn actual syllables");
    }

    private static void reject(Engine e,byte[] bytes,boolean order) throws Exception {
        try {
            if (order) e.loadNineOrder(new ByteArrayInputStream(bytes));
            else e.loadNineInitials(new ByteArrayInputStream(bytes));
            throw new AssertionError("accepted bad nine-key asset");
        } catch (IOException expected) { checks++; }
    }

    private static void resources(Engine e,Path folder) throws Exception {
        reject(e,Files.readAllBytes(folder.resolve("aligned-zh.bin")),false);
        for (boolean order:new boolean[]{true,false}) {
            byte[] data=Files.readAllBytes(folder.resolve(order ? "nine-order.bin" : "nine-initials.bin"));
            reject(e,Arrays.copyOf(data,data.length-1),order);
            reject(e,Arrays.copyOf(data,data.length+1),order);
            data[0]=0;
            reject(e,data,order);
        }
        int n=0;
        for (int len=3;len<=6;len++) for (int v=0;v<(1<<(len*3));v++) {
            char[] code=new char[len];
            for (int i=0;i<len;i++) code[len-i-1]=(char)('2'+((v>>(3*i))&7));
            if (NineOrder.index(new String(code))!=n++) throw new AssertionError("order index");
        }
        check(n==NineOrder.SIZE,"all short codes");
        byte[] data=Files.readAllBytes(folder.resolve("nine-order.bin"));
        NineOrder trained=new NineOrder(new ByteArrayInputStream(data));
        check(trained.initialsOdds(Engine.toT9("nsmshhl"))>1,"initials signal");
        check(trained.initialsOdds(Engine.toT9("jtwanshangyqchifanma"))<-4,"mixed signal");
        check(trained.initialsOdds(Engine.toT9("woxiangch"))<-1,"unfinished signal");
        String[] words={"甲","乙","丙","丁"};
        List<Engine.Candidate> pool=new ArrayList<>();
        for (String word:words) pool.add(new Engine.Candidate(word,word,1,0,new int[0],0,false));
        java.nio.ByteBuffer.wrap(data).putInt(4+4*NineOrder.index("235"),NineOrder.tag(words)|0x0123);
        NineOrder test=new NineOrder(new ByteArrayInputStream(data));
        test.apply("235",new String[]{"甲","乙","丙","戊"},pool);
        check(pool.get(0).text.equals("甲"),"beam change ignores order");
        test.apply("235",words,pool);
        check(pool.get(0).text.equals("丁") && pool.get(3).text.equals("甲"),"offline order");
    }

    public static void main(String[] args) throws Exception {
        Path dir=Paths.get(args[1]);
        String[] cfg={args[0],"",args[1]};
        Engine e=PredictionEval.load(cfg);
        System.setProperty("noNineInitials","true");
        Engine ref;
        try { ref=PredictionEval.load(cfg); } finally { System.clearProperty("noNineInitials"); }
        try {
            resources(e,dir);
            fullSpellings(e,Paths.get(args[0],"lexicon.tsv"));
            protect(e,ref);
            coldReplies(e,ref);
            contextual(e,ref);
            for (String[] pair:new String[][]{{"jrm","家人们"},{"djlm","到家了吗"},
                    {"jtqk","具体情况"},{"sjfx","数据分析"}}) {
                String code=Engine.toT9(pair[0]);
                List<Engine.Candidate> before=ranked(ref,code), after=ranked(e,code);
                Engine.Candidate x=find(before,pair[1]), y=find(after,pair[1]);
                check(after.indexOf(y)<=before.indexOf(x),"protected position "+pair[1]);
            }
            select(e);
            e.resetSession("chat");
            String code=Engine.toT9("wmyqqcfb");
            Engine.Candidate c=find(ranked(e,code),"我们一起去吃饭吧");
            e.loadNineOrder(null);
            baseline(e,ref,Engine.toT9("jtwanshangyqchifanma"));
            e.loadNineInitials(null);
            check(!e.current(c),"unloaded model");
            check(e.selectDeferred(code,c,false).commit==null,"unloaded selection");
        } finally {
            for (Engine model:new Engine[]{e,ref}) {
                model.loadDaily(null);
                model.neural.close();
            }
        }
        System.out.println("PASS "+checks+" nine-key checks");
    }
}
