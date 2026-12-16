package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Sweep the amount of spelling-list evidence on the fixed English validation prefixes. */
public final class KeyValidation {
    public static void main(String[] args) throws Exception {
        Path data=Paths.get(args[0]);
        EnglishEngine en=new EnglishEngine();
        try (InputStream words=Files.newInputStream(data.resolve("en_words.tsv"));
             InputStream pairs=Files.newInputStream(data.resolve("en_bigram.tsv"))) {
            en.load(words,pairs);
        }
        int[][] totals=new int[21][3];
        try (KeyPredictor keys=new KeyPredictor(Files.readAllBytes(Paths.get(args[1])));
             BufferedReader lines=Files.newBufferedReader(Paths.get(args[2],"en.keys.tsv"))) {
            String line;
            while ((line=lines.readLine())!=null) {
                String[] f=line.split("\t",-1);
                if (!"english".equals(f[2]) || f[4].isEmpty()) continue;
                float[] dict=en.nextLetterPrior(f[4]);
                if (dict==null) continue;
                float[] net=keys.next(KeyPredictor.ENGLISH,f[3],f[4]);
                int target=f[5].charAt(0)-'a';
                for (int step=0;step<=20;step++) {
                    float alpha=step*.05f;
                    float expected=alpha*net[target]+(1-alpha)*dict[target];
                    int rank=1;
                    for (int i=0;i<net.length;i++) {
                        float v=alpha*net[i]+(1-alpha)*dict[i];
                        if (v>expected || v==expected && i<target) rank++;
                    }
                    totals[step][0]++;
                    if (rank==1) totals[step][1]++;
                    if (rank<=3) totals[step][2]++;
                }
            }
        }
        for (int i=0;i<totals.length;i++)
            System.out.println((i*5)+" "+totals[i][0]+" "+totals[i][1]+" "+totals[i][2]);
    }
}
