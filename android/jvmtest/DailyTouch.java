package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/** Paired key-edge simulation. No user data, calibration, learned counts or real coordinates.
 * The stock geometry and correction rule are identical across the two revisions. */
public final class DailyTouch {
    private static final double[] SIGMA={.16,.24,.32};
    private final Random noise=new Random(90111539);
    private final KeyboardLayout en=new KeyboardLayout("english"), zh=new KeyboardLayout("qwerty"),
            nine=new KeyboardLayout("t9");
    private final Map<String,int[]> counts=new TreeMap<>();
    private final EnglishEngine words=new EnglishEngine();

    private DailyTouch(Path data) throws Exception {
        try (InputStream dictionary=Files.newInputStream(data.resolve("en_words.tsv"));
             InputStream pairs=Files.newInputStream(data.resolve("en_bigram.tsv"))) {
            words.load(dictionary,pairs);
        }
    }

    private void sample(String[] row,KeyPredictor previous,KeyPredictor updated) {
        String group=row[0], kind=row[2], history=row[3], prefix=row[4];
        KeyboardLayout layout=kind.equals("english") ? en : kind.equals("t9") ? nine : zh;
        int mode=layout==en ? KeyPredictor.ENGLISH : layout==nine ? KeyPredictor.T9 : KeyPredictor.PINYIN;
        String target=layout==nine ? "T"+row[5] : row[5];
        KeyboardLayout.Box cell=layout.cells.get(target);
        float[] old=previous.next(mode,history,prefix);
        float[] now=updated.next(mode,history,prefix);
        if (cell==null || old==null || now==null) throw new AssertionError("model or key unavailable");
        if (layout==en && !prefix.isEmpty()) {
            float[] prior=words.nextLetterPrior(prefix);
            // Frozen 0.1.56 English mixture. No personal history on either side.
            if (prior!=null) for (int j=0;j<26;j++) old[j]=.35f*old[j]+.65f*prior[j];
            KeyPredictor.blendEnglish(now,prior);
        }
        for (double sigma:SIGMA) {
            String key=group+"\t"+kind+"\t"+sigma;
            int[] stats=counts.computeIfAbsent(key,k->new int[8]);
            for (int trial=0;trial<6;trial++) {
                int x=cell.x+(int)Math.floor((.5+sigma*noise.nextGaussian())*cell.w);
                int y=cell.y+(int)Math.floor((.5+sigma*noise.nextGaussian())*cell.h);
                String hit=layout.at(x,y);
                if (hit==null || !(layout==nine ? KeyboardSymbols.t9(hit) && !hit.equals("T1")
                                                  : KeyboardSymbols.letter(hit))) continue;
                boolean raw=target.equals(hit);
                boolean a=target.equals(layout.correctEdge(hit,x,y,old));
                boolean b=target.equals(layout.correctEdge(hit,x,y,now));
                stats[0]++;
                if (!raw) stats[1]++;
                if (!a) stats[2]++;
                if (!b) stats[3]++;
                if (!raw && b) stats[4]++;
                if (raw && !b) stats[5]++;
                if (!a && b) stats[6]++;
                if (a && !b) stats[7]++;
            }
        }
    }

    private void print() {
        System.out.println("corpus\tmode\tsigma\tn\traw_errors\tbefore_errors\tafter_errors\trescued\tspoiled\tgained\tlost\tdelta_errors_pp");
        for (Map.Entry<String,int[]> row:counts.entrySet()) {
            int[] r=row.getValue();
            if (r[3]!=r[1]-r[4]+r[5] || r[3]!=r[2]-r[6]+r[7]) throw new AssertionError("inconsistent counts");
            System.out.print(row.getKey());
            for (int x:r) System.out.print("\t"+x);
            System.out.printf(Locale.ROOT,"\t%.4f%n",100.*(r[3]-r[2])/r[0]);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=5) throw new IllegalArgumentException("data cases before.onnx after.onnx daily-initials.bin");
        DailyTouch sim=new DailyTouch(Paths.get(args[0]));
        try (KeyPredictor old=new KeyPredictor(Files.readAllBytes(Paths.get(args[2])));
             KeyPredictor now=new KeyPredictor(Files.readAllBytes(Paths.get(args[3])));
             InputStream in=Files.newInputStream(Paths.get(args[4]))) {
            now.loadInitials(in);
            for (String code:new String[]{"zh","en"}) {
                try (BufferedReader rows=Files.newBufferedReader(Paths.get(args[1],code+".keys.tsv"))) {
                    String line;
                    while ((line=rows.readLine())!=null) sim.sample(line.split("\t",-1),old,now);
                }
            }
        }
        sim.print();
    }
}
