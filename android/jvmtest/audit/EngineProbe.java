package com.shurufa.ime;
import java.io.*;
import java.nio.file.*;
import java.util.*;
public class EngineProbe {
    static final String RAW="xiaomaoxingqiu", WORD="小猫星球";
    static Engine engine;
    static String rank(){
        engine.setContext("");
        int ix=0;
        for(Engine.Candidate c:engine.query(RAW)) {
            ++ix;
            if(c.text.equals(WORD))return "rank="+ix+" entryCount="+c.entries.length;
        }
        return "not returned";
    }
    static Engine.Candidate find(String raw,String w){
        for(Engine.Candidate c:engine.query(raw))if(c.text.equals(w))return c;
        throw new IllegalStateException("test word missing: "+w);
    }
    static class Stats {
        List<Long> times=new ArrayList<>();int first,third;
        void measure(List<Engine.Candidate> out,String raw,String target,long ns){
            times.add(ns);
            for(int i=0;i<Math.min(out.size(),3);i++){
                Engine.Candidate c=out.get(i);
                if(c.text.equals(target)&&c.consumed==raw.length()){third++;if(i==0)first++;break;}
            }
        }
        void report(String name){
            Collections.sort(times);int n=times.size();
            System.out.printf(Locale.ROOT,"%s n=%d top1=%d (%.1f%%) top3=%d (%.1f%%) p50=%.2fms p95=%.2fms%n",name,n,
                first,100.0*first/n,third,100.0*third/n,
                times.get((int)Math.ceil(n*0.50)-1)/1e6,times.get((int)Math.ceil(n*0.95)-1)/1e6);
        }
    }
    public static void main(String[] a)throws Exception{
        Path data=Paths.get(a[0]), temp=Paths.get(a[1]);
        engine=new Engine(); engine.reviewFirst=false; // Explicitly exercise legacy immediate learning.
        engine.load(Files.newInputStream(data.resolve("lexicon.tsv")),Files.newInputStream(data.resolve("bigram.tsv")));
        engine.neural=new Neural(Files.readAllBytes(data.resolve("lm/model.onnx")),new String(Files.readAllBytes(data.resolve("lm/vocab.txt")),"UTF-8"));
        Set<String> corpus=new HashSet<>(Files.readAllLines(data.resolve("corpus.txt")));
        List<String[]> items=new ArrayList<>();
        for(String s:Files.readAllLines(data.resolve("test.tsv"))){
            String[] r=s.split("\t",-1);
            if(r.length==4&&r[2].length()>=4&&r[2].length()<=12)items.add(r);
        }
        engine.t9=false;
        System.out.println("phrase fresh "+rank());
        Engine.SelectResult seg=engine.select(RAW,find(RAW,"小猫"));
        engine.select(seg.remaining,find(seg.remaining,"星球"));
        System.out.println("phrase learnt "+rank());
        engine.privacy=true;
        System.out.println("phrase privacy "+rank());
        engine.privacy=false;engine.user.clear();
        System.out.println("phrase cleared words="+engine.user.wordCount()+" userEntries="+engine.userEntryCount()+" "+rank());
        // 重新学习后保存，再载入全新引擎（模拟重启），隐私往返
        seg=engine.select(RAW,find(RAW,"小猫"));engine.select(seg.remaining,find(seg.remaining,"星球"));
        File uf=temp.resolve("user.tsv").toFile();engine.user.save(uf);
        Engine fresh=new Engine(); fresh.reviewFirst=false; fresh.load(Files.newInputStream(data.resolve("lexicon.tsv")),Files.newInputStream(data.resolve("bigram.tsv")));
        fresh.neural=engine.neural;fresh.user.load(uf);fresh.restorePhrases();Engine keep=engine;engine=fresh;
        System.out.println("restart relearnt "+rank());
        engine.privacy=true;System.out.println("restart privacy "+rank());engine.privacy=false;System.out.println("restart privacy off "+rank());
        engine.user.forgetWord(WORD);System.out.println("restart forget word "+rank()+" userEntries="+engine.userEntryCount());
        engine=keep;
        UserModel u=new UserModel();long half=30L*86400L;
        u.learnWord("前","甲","场景",1000);
        u.learnWord("前","乙","场景",1000+half);
        System.out.println("Java P(乙) before="+Arrays.deepToString(u.probs("前","乙","场景",1000+half)));
        File file=temp.resolve("count.tsv").toFile();u.save(file);
        UserModel copy=new UserModel();copy.load(file);
        System.out.println("Java P(乙) after="+Arrays.deepToString(copy.probs("前","乙","场景",1000+half)));
        copy.load(file);
        System.out.println("Java P(乙) reload twice="+Arrays.deepToString(copy.probs("前","乙","场景",1000+half))+" history="+copy.historyNewestFirst().size());
    }
}
