package com.shurufa.ime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/** Local paired replay. No transcript or typed test word goes to stdout. */
public final class EnglishChatReplay {
    private static int rank(List<String> values,String target) {
        for (int i=0;i<Math.min(values.size(),5);i++) if (target.equalsIgnoreCase(values.get(i))) return i+1;
        return 0;
    }

    private static final class Metric {
        int n,one,three,five;
        void record(List<String> words,String target) {
            n++;
            int r=rank(words,target);
            if (r==1) one++;
            if (r>0 && r<=3) three++;
            if (r>0) five++;
        }
        @Override public String toString() { return n+"\t"+one+"\t"+three+"\t"+five; }
    }

    private static List<String> candidates(EnglishEngine e,String text,String context) {
        return EnglishCandidates.build(e,text,context,true,false,false,false,Collections.emptyList()).words;
    }

    private static void test(EnglishEngine engine,String source,List<String> samples) {
        Metric next=new Metric(), typed=new Metric(), cold=new Metric();
        int changed=0;
        for (String row:samples) {
            String[] parts=row.trim().toLowerCase(Locale.ROOT).split(" ");
            String word=parts[parts.length-1];
            if (word.length()>20 || !word.matches("[a-z]+(?:'[a-z]+)?")) continue;
            String left=String.join(" ",Arrays.copyOfRange(parts,Math.max(0,parts.length-7),parts.length-1));
            if (!left.isEmpty()) next.record(engine.predict(left,12),word);
            if (word.length()>=3) {
                String prefix=word.substring(0,Math.min(word.length()-1,Math.max(2,(word.length()+1)/2)));
                if (!left.isEmpty()) typed.record(candidates(engine,prefix,left),word);
                cold.record(candidates(engine,prefix,""),word);
            }
            if (engine.autoCorrect(word,left)!=null) {
                changed++;
                if (source.equals("author") && Boolean.getBoolean("diagnose"))
                    System.err.println(word+" -> "+engine.autoCorrect(word,left));
            }
        }
        System.out.println(source+"\tprefix\t"+cold+"\tchanged="+changed);
        System.out.println(source+"\tcontext\t"+typed);
        System.out.println(source+"\tnext\t"+next);
    }

    public static void main(String[] args) throws Exception {
        Path data=Paths.get(args[0]), models=Paths.get(args[1]), daily=data.resolve("daily/out/en");
        EnglishArchive archive=new EnglishArchive(name -> Files.newInputStream(
                (name.endsWith(".tsv") && name.startsWith("en_") ? data : models).resolve(name)));
        EnglishEngine engine=archive.open(true);
        if (!engine.probe()) throw new IllegalStateException("daily model not ready");
        try {
            List<String> examples=Arrays.asList(Files.readAllLines(Paths.get(args[2])).get(0).split(" "));
            test(engine,"author",examples);
            for(int i=3;i<args.length;i++)
                test(engine,args[i],Files.readAllLines(daily.resolve(args[i]+".lines")));
        } finally { engine.loadDaily(null); }
    }
}
