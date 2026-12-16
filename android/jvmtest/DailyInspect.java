package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Local, one independent editor prefix per line. No right context, learned
 * choices, previous keystrokes, file of prompts or changes to the models. */
public final class DailyInspect {
    private static void show(DailyReplay engine,String left,List<String> all,int row,int limit) throws Exception {
        List<String> candidates=new ArrayList<>();
        float[] prior;
        String alphabet="abcdefghijklmnopqrstuvwxyz";
        int length;
        if (engine.zh!=null) {
            Engine e=engine.zh;
            length=Math.min(left.length(),limit);
            e.setContext(left.substring(left.length()-length));
            List<Engine.Candidate> list=e.predictNext(12);
            for (Engine.Candidate c:list) candidates.add(c.text);
            int mode=e.t9 ? KeyPredictor.T9 : KeyPredictor.PINYIN;
            if (e.t9) alphabet="23456789";
            float[] mass=list.isEmpty() ? null : e.keyMass(list.get(0),e.t9);
            prior=KeyPredictor.withWords(engine.keys.next(mode,"",""),mass,mode,0);
        } else {
            length=Math.min(all.size(),limit);
            List<String> words=all.subList(all.size()-length,all.size());
            if (engine.en!=null) {
                String history=String.join(" ",words);
                candidates=engine.en.predict(history,10);
                int mode=KeyPredictor.ENGLISH;
                prior=KeyPredictor.withWords(engine.keys.next(mode,"",""),engine.en.keyMass(history,""),mode,0);
            } else {
                LanguageEngine.Result result=engine.ext.predict(engine.profile,"",words.toArray(new String[0]),
                        Collections.emptyMap(),true,false,true);
                candidates=result.words;
                prior=result.prior;
                alphabet=engine.profile.letters;
            }
        }
        DailyReplay.printPrediction(row,length,candidates,alphabet,prior);
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=5) throw new IllegalArgumentException("code data prediction keys pack");
        boolean nine=args[0].equals("t9");
        String code=nine ? "zh" : args[0];
        DailyReplay engine=new DailyReplay(code,Paths.get(args[1]),Paths.get(args[2]),
                                          Paths.get(args[3]),Paths.get(args[4]),3);
        if (nine) engine.zh.t9=true;
        try (BufferedReader in=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8))) {
            System.out.println("行号\t可见长度\t前五候选\t前三首键");
            int row=0;
            String line;
            while ((line=in.readLine())!=null) {
                row++;
                List<String> words=engine.zh==null ? WordContext.words(code,line) : Collections.emptyList();
                // Count recovered Japanese words before clipping to three
                // or eight. A continuous editor line can contain many words.
                if ("ja".equals(code)) words=Arrays.asList(engine.ext.japaneseContext(words.toArray(new String[0])));
                int length=engine.zh==null ? words.size() : line.length();
                int[] windows=engine.zh==null ? new int[]{3,8,24} : new int[]{10,32,Engine.CONTEXT_CHARS};
                for (int limit:windows) {
                    show(engine,line,words,row,limit);
                    if (length<=limit) break;
                }
            }
        } finally {
            if (engine.keys!=null) engine.keys.close();
            if (engine.zh!=null) {
                engine.zh.loadDaily(null);
                if (engine.zh.neural!=null) engine.zh.neural.close();
            }
            if (engine.en!=null) engine.en.loadDaily(null);
        }
    }
}
