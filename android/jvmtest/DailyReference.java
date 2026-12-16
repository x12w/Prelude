package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Compile only against the reference checkout. Simulate entering an existing
 * editor, with no learned words or previously typed keys. For English the
 * supplied left text ends at a word boundary, with an optional trailing space. */
public final class DailyReference {
    private static final Pattern LAST=Pattern.compile("([A-Za-z']+)\\s*$");

    private static void show(DailyReplay replay,String left,int row) {
        List<String> words=new ArrayList<>();
        float[] keys;
        String alphabet="abcdefghijklmnopqrstuvwxyz";
        int length;
        if (replay.ext!=null) {
            String[] history=DailyReplay.previousWords(left);
            length=history.length;
            LanguageEngine.Result result=replay.ext.predict(replay.profile,"",history,
                    Collections.emptyMap(),true,false,true);
            words=result.words;
            alphabet=replay.profile.letters;
            keys=result.prior;
        } else {
            left=left.substring(Math.max(0,left.length()-48));
            int mode;
            if (replay.zh!=null) {
                length=left.length();
                replay.zh.setContext(left);
                for (Engine.Candidate c:replay.zh.predictNext(12)) words.add(c.text);
                mode=replay.zh.t9 ? KeyPredictor.T9 : KeyPredictor.PINYIN;
                if (replay.zh.t9) alphabet="23456789";
            } else {
                Matcher m=LAST.matcher(left);
                length=m.find() ? 1 : 0;
                if (length==1) words=replay.en.predict(m.group(1).toLowerCase(Locale.ROOT),10);
                mode=KeyPredictor.ENGLISH;
            }
            keys=replay.keys.next(mode,"","");
        }
        DailyReplay.printPrediction(row,length,words,alphabet,keys);
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=6 || !Boolean.getBoolean("previous"))
            throw new IllegalArgumentException("expected reference code data prediction keys pack version");
        boolean nine="t9".equals(args[0]);
        DailyReplay replay=new DailyReplay(nine ? "zh" : args[0],Paths.get(args[1]),Paths.get(args[2]),
                Paths.get(args[3]),Paths.get(args[4]),Integer.parseInt(args[5]));
        if (nine) replay.zh.t9=true;
        try (BufferedReader in=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8))) {
            System.out.println("行号\t可见长度\t前五候选\t前三首键");
            String line;
            int row=0;
            while ((line=in.readLine())!=null) show(replay,line,++row);
        } finally {
            if (replay.keys!=null) replay.keys.close();
            if (replay.zh!=null && replay.zh.neural!=null) replay.zh.neural.close();
        }
    }
}
