package com.shurufa.ime;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Cross-word predictions must never consume the active spelling on their own. */
public final class SemanticModelTest {
    private static int checks;

    private static void check(boolean ok,String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }

    private static void vector(SemanticModel model,String left,String word,double expected) {
        SemanticModel.Query q=model.encode(left);
        double score=q.score(word);
        check(Math.abs(score-expected)<.0002, "PSC2 "+left+" / "+word+" got "+score);
        WordPack.Term t=new WordPack.Term(word,"shi du",60);
        check(Math.abs(q.topic(t)-score)<1.e-7 && q.topic(t)==score, "cached term vector");
    }

    private static void model(byte[] data) throws IOException {
        SemanticModel model=new SemanticModel(new ByteArrayInputStream(data));
        // Generated independently with the PyTorch reference GRU.
        vector(model,"天气预报说今天有","大雨",7.609325);
        vector(model,"天气预报说今天有","章节",3.354727);
        vector(model,"我在追的小说刚更新了","章节",.822658);
        vector(model,"我在追的小说刚更新了","大雨",.682709);
        vector(model,"再","考虑一下",4.648417);
        vector(model,"快到了，记得来","车站",1.433658);
        vector(model,"开会之前我们把今天要用到的资料都发到","工作群",1.272808);
        vector(model,"这个月工资终于","到账",2.721549);
        check(model.encode("")==null && model.encode("字。\n")==null && model.encode("，")==null
                && model.encode("账号123")==null, "empty suffix");
        check(model.encode("上一条消息。再").score("考虑一下")==model.encode("再").score("考虑一下"),
                "sentence boundary");
        check(model.encode("快到了，记得来").score("车站")==model.encode("快到了,记得来").score("车站"),
                "comma normalization");
        for (String word:new String[]{"只","看A","小，心","不能容纳超过八个字的词"})
            check(model.encode("再").score(word)==Double.NEGATIVE_INFINITY,"not a word "+word);
        for (int i:new int[]{0,4,8,32,4096,data.length-1,data.length,data.length+1}) {
            byte[] copy=Arrays.copyOf(data,i<data.length?data.length:i==data.length?i-1:i);
            if (i<data.length) copy[i]^=1;
            try {
                new SemanticModel(new ByteArrayInputStream(copy));
                throw new AssertionError("unexpected load "+i);
            } catch (IOException expected) { checks++; }
        }
    }

    private static void publicIndex(byte[] data,Path file) throws IOException {
        SemanticModel model=new SemanticModel(new ByteArrayInputStream(data));
        try (InputStream stream=Files.newInputStream(file); DailyWords daily=new DailyWords(stream,true)) {
            DailyWords.Scores scores=daily.next("差点忘了");
            check(scores!=null,"daily reference");
            String common=daily.word(7);
            scores.near.put(common,.01);
            scores.far.put(common,.02);
            scores.endings.put(common,.04);
            int tested=0;
            for (int id=2;id<16384;id++) {
                String word=daily.word(id);
                check(scores.indexedWeight(id)==scores.weight(word),"daily index "+id);
                if (word.length()==1 || !(id<128 || id%257==0)) continue;
                for (String left:new String[]{"我不知道","我们一起去"}) {
                    SemanticModel.Query q=model.encode(left);
                    check(q.common(daily,word)==q.score(word),"public vector "+id);
                }
                tested++;
            }
            check(tested>20,"common words and uncached words");
            model.clearDaily();
            SemanticModel.Query q=model.encode("我知道");
            check(q.common(daily,"什么")==q.score("什么"),"rebuilt public vector");
        }
    }

    private static WordPack.Term term(String text,String reading,String topic) {
        check(WordPack.validReading(text,reading),"test pronunciation");
        WordPack.Term t=new WordPack.Term(text,reading,65);
        t.topic=topic;
        return t;
    }

    private static void spelling() {
        WordPack.Term t=term("安全策略","an quan ce lve","practice");
        for (String s:new String[]{"a","an","aq","anq","anqu","aqc","aqcl","anquancel","anquancelu"}) {
            check(t.starts(s,false),"partial "+s);
            if (!s.endsWith("lu")) check(t.starts(Engine.toT9(s),true),"partial T9 "+s);
        }
        for (String s:new String[]{"","3","q","ac","a'q","a3","aqx","anquancelve","anquancelue"})
            check(!t.starts(s,false),"invalid partial "+s);
        for (String s:new String[]{"a","1","21","a2","20","22s","22'","999"})
            check(!t.starts(s,true),"manual T9 "+s);
        check(!t.continues(0,"a",false),"a whole term is not a suffix");
        SemanticOffers offers=new SemanticOffers("a");
        for (String item:new String[]{"甲","乙","丙","丁","丙","丙"}) {
            double value=item.equals("甲")?4:item.equals("乙")?3:item.equals("丙") && offers.hits[2]!=null?6:1;
            offers.offer(new PredictionModel.Ending(item,1,value));
        }
        check(offers.hits[0].word.equals("丙") && offers.hits[1].word.equals("甲")
                && offers.hits[2].word.equals("乙"),"stable, unique top three");
    }

    private static Engine.Candidate find(List<Engine.Candidate> row,String word,int length) {
        Engine.Candidate hit=null;
        for (int i=0;i<Math.min(12,row.size());i++) {
            Engine.Candidate c=row.get(i);
            if (!c.text.equals(word) || c.consumed!=length) continue;
            check(hit==null, "duplicate "+word);
            hit=c;
        }
        return hit;
    }

    private static Engine.Candidate tap(Engine e,String left,String keys,String word) {
        e.setContext(left);
        List<Engine.Candidate> initial=e.query(keys,false);
        Engine.Candidate first=find(initial,word,keys.length());
        check(first!=null && initial.indexOf(first)>=2 && first.completion && !first.prediction,
                "first frame "+keys+" / "+word);
        List<Engine.Candidate> snapshot=new ArrayList<>(initial);
        List<Engine.Candidate> after=e.rerankCopy(initial);
        check(snapshot.equals(initial),"first frame mutated");
        if (after==null) after=initial;
        Engine.Candidate last=find(after,word,keys.length());
        check(last!=null && last.completion && after.indexOf(last)>=2 && e.current(last),
                "lost on rerank "+keys+" / "+word);
        return last;
    }

    private static void boundaries(Engine e) {
        WordPack.Term round=term("一轮游","yi lun you","sport");
        WordPack.Term other=term("月票榜","yue piao bang","novels");
        WordPack pack=new WordPack(1,"two",Arrays.asList(round,other));
        e.install(pack);
        String left="刚接到通知，晋级下一轮";
        for (boolean nine:new boolean[]{false,true}) {
            String code=nine?"9":"y";
            e.t9=nine;
            PredictionModel.Endings literal=PredictionModel.continuations(WordPack.EMPTY,pack,left,code,nine);
            check(SemanticOffers.repeats(left,round.word,literal),"detect repeated beginning");
            check(!SemanticOffers.repeats(left,other.word,literal)
                    && !SemanticOffers.repeats("别的前文",round.word,literal),"unrelated word");
            e.setContext(left);
            e.predictNext(12);
            List<Engine.Candidate> initial=e.query(code,false), after=e.rerankCopy(initial);
            for (List<Engine.Candidate> row:Arrays.asList(initial,after==null?initial:after)) {
                Engine.Candidate suffix=find(row,"游",1);
                check(suffix!=null && row.indexOf(suffix)<5,"literal ending lost "+code);
                Engine.Candidate duplicate=find(row,"一轮游",1);
                check(duplicate==null || !duplicate.completion,"duplicate phrase "+code);
            }
        }
        e.t9=false;
        List<WordPack.Term> terms=new ArrayList<>();
        terms.add(round);
        for (int i=0;i<4*WordPack.TOPIC_LIMIT;i++) {
            WordPack.Term t=new WordPack.Term("新"+(char)(0x4e00+i),"xin zi",45);
            t.topic="other";
            terms.add(t);
        }
        WordPack medium=new WordPack(1,"medium",terms.subList(0,WordPack.TOPIC_LIMIT+1));
        check(medium.related("还没",false).isEmpty() && medium.related("还没",true).size()==WordPack.TOPIC_LIMIT+1,
                "no zero-key scan of unanchored medium collection");
        WordPack many=new WordPack(1,"many",terms);
        check(many.related("还没",true).isEmpty(),"large unanchored collection");
        check(many.related("又是一轮游",false).equals(Collections.singletonList(round)),"specific active topic");
    }

    private static void exercise(Engine e,byte[] data) throws Exception {
        boundaries(e);
        WordPack.Term novel=term("试毒","shi du","fiction");
        WordPack.Term game=term("鬼步","gui bu","action");
        WordPack pack=new WordPack(1,"example",Arrays.asList(novel,game));
        WordPack local=new WordPack(1,"local",Collections.singletonList(term("试毒","shi du",null)));
        check(local.related("我先去",true).isEmpty(),"an imported word is not an installed topic");
        e.install(pack);
        for (boolean nine:new boolean[]{false,true}) {
            e.t9=nine;
            String left=nine?"我这两天就在练":"我先去", code=nine?"4":"s", word=nine?"鬼步":"试毒";
            e.setContext("我这两天就在练");
            Engine.Candidate predicted=find(e.predictNext(12),game.word,0);
            check(predicted!=null && predicted.prediction && e.current(predicted),"zero key "+game.word);
            check(e.selectDeferred(code,predicted,false).commit==null,"zero key consumed typed input");
            check(game.word.equals(e.selectDeferred("",predicted,false).commit),"zero key tap");
            Engine.Candidate c=tap(e,left,code,word);
            check((nine?"gui'bu":"shi'du").equals(e.pinyinOf(c)),"selected pronunciation");
            check(e.selectDeferred("x",c,false).commit==null,"changed spelling");
            Engine.SelectResult result=e.selectDeferred(code,c,false);
            check(word.equals(result.commit) && result.remaining.isEmpty() && !e.current(c),"explicit tap");
        }
        e.t9=false;
        e.setContext("我先去");
        List<Engine.Candidate> filtered=new ArrayList<>(e.query("s",false));
        check(filtered.removeIf(c -> c.text.equals("试毒") && c.completion),"filter semantic suggestion");
        List<Engine.Candidate> filteredAfter=e.rerankCopy(filtered);
        check(filteredAfter==null || find(filteredAfter,"试毒",1)==null,"rerank recreated a filtered word");
        Set<String> saved=WordPack.suppressedWords;
        double alpha=e.alpha;
        try {
            for (int i=0;i<11;i++) {
                Engine.Candidate c=tap(e,"我先去","s","试毒");
                switch (i) {
                    case 0:e.alpha=0; break;
                    case 1:e.offerNext=false; break;
                    case 2:e.offerCompletions=false; break;
                    case 3:e.enhanceIncomplete=false; break;
                    case 4:e.preferChat=false; break;
                    case 5:e.privacy=true; break;
                    case 6:e.install(local); break;
                    case 7:e.setContext(""); break;
                    case 8:e.t9=true; break;
                    case 9:WordPack.suppressedWords=Collections.singleton("试毒"); break;
                    case 10:e.loadSemantics(null); break;
                }
                check(!e.current(c) && e.selectDeferred("s",c,false).commit==null,"stale candidate "+i);
                if (!e.t9) check(find(e.query("s"),"试毒",1)==null,"disabled candidate "+i);
                e.alpha=alpha;
                e.preferChat=e.offerNext=e.offerCompletions=e.enhanceIncomplete=true;
                e.privacy=e.t9=false;
                e.install(pack);
                WordPack.suppressedWords=saved;
                if (i==10) e.loadSemantics(new ByteArrayInputStream(data));
            }
        } finally { WordPack.suppressedWords=saved; }
        e.setContext("我先去");
        List<Engine.Candidate> typed=e.query("s",false);
        e.resetSession("another.editor");
        check(e.rerankCopy(typed)==null,"stale editor rerank");
        check(find(e.query("s"),"试毒",1)==null,"session leaked");
        check(e.user.wordCount()==0 && e.user.recordCount()==0,"learned during inference");
        check(e.neural!=null && e.neural.lastError==null,"neural model failure");
    }

    public static void main(String[] args) throws Exception {
        byte[] data=Files.readAllBytes(Paths.get(args[1],"semantic-zh.bin"));
        model(data);
        publicIndex(data,Paths.get(args[1],"daily-zh.bin"));
        spelling();
        Engine e=PredictionEval.load(new String[]{args[0],"-",args[1]});
        try { exercise(e,data); }
        finally {
            e.loadDaily(null);
            if (e.neural!=null) e.neural.close();
        }
        System.out.println("PASS "+checks+" semantic checks");
    }
}
