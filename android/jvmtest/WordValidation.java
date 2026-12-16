package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;

/** Export only numeric validation features for comparing interpolation weights.
 * The data format is deliberately independent of the final test replay. */
public final class WordValidation {
    private static double value(Double v) { return v==null ? 0 : v; }

    public static void main(String[] args) throws Exception {
        Path models=Paths.get(args[1]);
        DailyWords daily;
        try (InputStream data=Files.newInputStream(models.resolve("daily-zh.bin"))) {
            daily=new DailyWords(data,true);
        }
        try (InputStream table=Files.newInputStream(models.resolve("daily-zh-links.bin"))) {
            daily.loadLinks(table);
        }
        Engine zh=PredictionEval.load(new String[]{args[0],"",models.toString()},false);
        try (BufferedReader lines=Files.newBufferedReader(Paths.get(args[2],"zh.tsv"))) {
            String line;
            while ((line=lines.readLine())!=null) {
                String[] f=line.split("\t",-1);
                String text=f[4],gold=f[5];
                zh.setContext(text);
                DailyWords.Scores words=daily.next(text);
                LinkedHashMap<String,Double> base=new LinkedHashMap<>();
                for (Engine.Candidate c:zh.predictNext(12)) base.put(c.text,Math.exp(c.score));
                for (String w:words.top) base.putIfAbsent(w,0.);
                for (String w:words.near.keySet()) base.putIfAbsent(w,0.);
                for (String w:words.far.keySet()) base.putIfAbsent(w,0.);
                for (String w:words.endings.keySet()) base.putIfAbsent(w,0.);
                StringBuilder row=new StringBuilder(f[0]+"\t"+f[2]+"\t"+gold.length()+"\t"+f[1]);
                for (String w:base.keySet()) {
                    row.append('\t').append(w.equals(gold) ? 1 : 0).append(' ').append(w.length())
                            .append(' ').append((float)value(base.get(w)))
                            .append(' ').append((float)words.probability(w))
                            .append(' ').append((float)value(words.near.get(w)))
                            .append(' ').append((float)value(words.far.get(w)))
                            .append(' ').append((float)value(words.endings.get(w)));
                }
                System.out.println(row);
            }
        }
        zh.neural.close();
        daily.close();
    }
}
