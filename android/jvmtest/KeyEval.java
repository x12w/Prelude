package com.shurufa.ime;

import java.io.InputStream;
import java.nio.file.*;
import java.util.*;

/** Simulated touches, normalized to each key's rectangle. No real touch coordinates. */
public final class KeyEval {
    private static final double[] SIGMA = {.16, .24, .32};
    private final Random noise = new Random(20261214);
    private final Engine e = new Engine();
    private final EnglishEngine english = new EnglishEngine();
    private final WubiTable wubi = new WubiTable();
    private final KeyPredictor model;
    private final Path dictionary;
    private final SortedMap<String,Counts> results = new TreeMap<>();
    private final ArrayList<Long> nanos = new ArrayList<>();

    static final class Counts {
        int n, raw, old, right, wrong, top, all;
        void sample(String given, String before, String after, String target) {
            n++;
            if (!target.equals(given)) raw++;
            if (!target.equals(before)) old++;
            if (target.equals(given) && !target.equals(after)) wrong++;
            if (!target.equals(given) && target.equals(after)) right++;
        }
        void print(String group) {
            System.out.printf(Locale.ROOT, "%s\t%d\t%.2f\t%.2f\t%.2f\t%d\t%d\t%.2f%n",
                group,n,100.*raw/n,100.*old/n,100.*(raw-right+wrong)/n,right,wrong,100.*top/all);
        }
    }

    private KeyEval(Path data, Path weights) throws Exception {
        try (InputStream lex=Files.newInputStream(data.resolve("lexicon.tsv"));
             InputStream bi=Files.newInputStream(data.resolve("bigram.tsv"));
             InputStream en=Files.newInputStream(data.resolve("en_words.tsv"));
             InputStream eb=Files.newInputStream(data.resolve("en_bigram.tsv"))) {
            e.load(lex,bi);
            english.load(en,eb);
        }
        model = new KeyPredictor(Files.readAllBytes(weights));
        dictionary = data.resolve("en_words.tsv");
    }

    // Preserve the old decoder for the benchmark only. Its 2% threshold even
    // allowed a confident prediction to change a touch in the key's centre.
    private static String previous(int x, int y, float[] prior) {
        double best = Double.NEGATIVE_INFINITY;
        char result = 0;
        for (char c='a'; c<='z'; c++) {
            float[] pos=Engine.keyPos(c);
            double dx=(x-54.)/108-pos[0], dy=(y-50.)/100-pos[1];
            double d2=dx*dx+dy*dy;
            if (d2<.09 && prior[c-'a']>=.02) return ""+c;
            if (d2>2.25) continue;
            double score=-d2/(2*.45*.45)+.6*Math.log(prior[c-'a']);
            if (score > best) { best=score; result=c; }
        }
        return ""+result;
    }

    private void sample(KeyboardLayout layout, String history, String word) {
        sample(layout,history,word,layout.mode);
    }

    private void sample(KeyboardLayout layout, String history, String word, String group) {
        int mode=layout.mode.equals("t9") ? KeyPredictor.T9 :
                layout.mode.equals("english") ? KeyPredictor.ENGLISH : KeyPredictor.PINYIN;
        boolean nine=mode==KeyPredictor.T9, shape=layout.mode.equals("wubi");
        if (nine) { word=Engine.toT9(word); history=Engine.toT9(history); }
        for (int i=0; i<word.length(); i++) {
            String prefix=word.substring(0,i), target=(nine?"T":"")+word.charAt(i);
            KeyboardLayout.Box b=layout.cells.get(target);
            long t=System.nanoTime();
            float[] prior=shape ? wubi.nextLetterPrior(prefix) : model.next(mode,history,prefix);
            if (!shape) nanos.add(System.nanoTime()-t);
            if (!shape && prior==null) throw new AssertionError("key model unavailable");
            float[] old=nine || shape ? null : mode==KeyPredictor.PINYIN ? e.nextLetterPrior(prefix) : english.nextLetterPrior(prefix);
            if(mode==KeyPredictor.ENGLISH && !prefix.isEmpty()) KeyPredictor.blendEnglish(prior,old);
            int top=prior==null ? -1 : 0;
            for (int j=1; prior!=null && j<prior.length; j++) if (prior[j]>prior[top]) top=j;
            for (double sigma : SIGMA) {
                String name=group+"\t"+sigma;
                Counts row=results.computeIfAbsent(name,k->new Counts());
                if (prior!=null) row.all++;
                if (top==KeyPredictor.index(mode,word.charAt(i))) row.top++;
                for (int rep=0; rep<4; rep++) {
                    int x=(int)Math.floor(b.x+(.5+sigma*noise.nextGaussian())*b.w);
                    int y=(int)Math.floor(b.y+(.5+sigma*noise.nextGaussian())*b.h);
                    String hit=layout.at(x,y);
                    // Only compare touches on active input keys. The geometry
                    // of dead zones, function buttons and panel borders varies.
                    if (hit==null || !(nine ? KeyboardSymbols.t9(hit) && !hit.equals("T1") : KeyboardSymbols.letter(hit))) continue;
                    String before=nine || shape ? hit : previous(x,y,old);
                    row.sample(hit,before,layout.correctEdge(hit,x,y,prior),target);
                }
            }
        }
    }

    private void run(Path tests) throws Exception {
        KeyboardLayout q=new KeyboardLayout("qwerty"), nine=new KeyboardLayout("t9"), en=new KeyboardLayout("english");
        for (String row : Files.readAllLines(tests)) {
            String[] f=row.split("\t");
            sample(q,f[1],f[2]);
            sample(nine,f[1],f[2]);
        }
        // English is a smoke test, not a held-out corpus.
        String prev="";
        for (String word : ("could you please send me the time for the next meeting i will see you there tomorrow "
                +"morning the keyboard feels comfortable and quick thanks for letting me know how it works "
                +"have a great day are you ready for lunch can we call later").split(" ")) {
            sample(en,prev,word); prev=word;
        }
        // A separate cold-prefix check across the 2000 most frequent English
        // lexical entries. The legacy prior also uses this dictionary. This is
        // a coverage check, not a held-out estimate of English typing accuracy.
        int count=0;
        for(String line : Files.readAllLines(dictionary)) {
            String word=line.split("\t")[0];
            if(!word.matches("[a-z]{2,16}")) continue;
            sample(en,"",word,"english_words");
            if(++count==2000) break;
        }
        if(count!=2000) throw new AssertionError("missing English words");
        if (System.getProperty("nine")!=null) {
            Path path=dictionary.resolveSibling("wubi.tsv");
            try (InputStream stream=Files.newInputStream(path)) { wubi.load(stream); }
            KeyboardLayout keys=new KeyboardLayout("wubi");
            Map<String,String> codes=new HashMap<>();
            for(String line: Files.readAllLines(path)) {
                String[] fields=line.split("\t");
                if (!fields[1].matches("[a-z]{1,4}")) continue;
                String old=codes.get(fields[0]);
                if (old==null || old.length()<fields[1].length()) codes.put(fields[0],fields[1]);
            }
            // Reuse only the target words, never their pinyin codes.
            for(String line:Files.readAllLines(Paths.get(System.getProperty("nine")))) {
                String[] fields=line.split("\t");
                if (!fields[1].equals("t9_full")) continue;
                String word=fields[4], code=codes.get(word);
                if (code!=null) sample(keys,"",code);
                else for(int i=0;i<word.length();i++) {
                    code=codes.get(word.substring(i,i+1));
                    if (code!=null) sample(keys,"",code);
                }
            }
        }
        System.out.println("layout\tsigma\ttouches\tgeometry_error\tlegacy_error\tnew_error\trescued\tspoiled\ttop1_key");
        results.forEach((k,v)->v.print(k));
        Collections.sort(nanos);
        System.out.printf(Locale.ROOT,"inference n=%d p50=%.3fms p95=%.3fms%n",nanos.size(),
                nanos.get(nanos.size()/2)/1e6,nanos.get(nanos.size()*95/100)/1e6);
    }
    public static void main(String[] args) throws Exception {
        KeyEval eval=new KeyEval(Paths.get(args[0]), Paths.get(args[1]));
        try { eval.run(Paths.get(args[2])); } finally { eval.model.close(); }
    }
}
