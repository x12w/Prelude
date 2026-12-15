package com.shurufa.ime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/** Device-independent replay. No unknown-word filtering. Metrics use the actual quantized PLP1. */
public final class LanguageEval {
    static final int TARGETS = 4000, STROKES = 20000;
    static final class Rate {
        int n, top, five;
        void add(int position) {
            n++;
            if (position == 0) top++;
            if (position >= 0 && position < 5) five++;
        }
        public String toString() { return n + "\t" + top + "\t" + five; }
    }
    static int rank(List<String> items, String lower) {
        for (int i=0; i<items.size(); i++) if (items.get(i).equalsIgnoreCase(lower)) return i;
        return -1;
    }
    static int[] histogram(byte[] stream) {
        int[] counts = new int[256];
        for (byte b:stream) if (b>1) counts[b]++;
        return counts;
    }
    static void keys(Path data, String split, LanguageEngine engine, Rate base, Rate next) throws Exception {
        int[] counts = histogram(Files.readAllBytes(data.resolve("train.keys")));
        byte[] seq = Files.readAllBytes(data.resolve(split+".keys"));
        ArrayList<Integer> pos = new ArrayList<>();
        for (int i=0; i<seq.length; i++) if (seq[i]>=2) pos.add(i);
        Collections.shuffle(pos,new Random(17003));
        for (int i=0; i<Math.min(pos.size(),STROKES); i++) {
            int j=pos.get(i);
            int[] ids = new int[engine.keyNet.window];
            for (int k=0; k<ids.length && j>k && seq[j-k-1]!=0; k++) ids[ids.length-1-k]=seq[j-k-1];
            float[] p = engine.keyNet.next(ids);
            int gold = seq[j]-2, a=0, b=0;
            for (int k=0; k<p.length; k++) {
                if (p[k]>p[gold] || p[k]==p[gold] && k<gold) a++;
                if (counts[k+2]>counts[gold+2] || counts[k+2]==counts[gold+2] && k<gold) b++;
            }
            next.add(a);
            base.add(b);
        }
    }
    private static List<String> predict(LanguageEngine e, LanguageProfile p, String raw, String[] ctx) {
        return e.predict(p, raw, ctx, Collections.<String,Integer>emptyMap(),true,true,false).words;
    }

    // A repeatable interior transposition. No alteration of the reference corpus.
    private static String typo(String keys) {
        if (keys.length()<4) return "";
        int n=keys.length()-1;
        for (int offset=0;offset<n;offset++) {
            int i=(keys.length()/2-1+offset)%n;
            if (keys.charAt(i)!=keys.charAt(i+1)) return keys.substring(0,i)+keys.charAt(i+1)
                    +keys.charAt(i)+keys.substring(i+2);
        }
        return "";
    }

    public static void main(String[] args) throws Exception {
        Path folder = Paths.get(args[0]);
        String split = args[1];
        if (!split.equals("valid") && !split.equals("test")) throw new IllegalArgumentException("split");
        System.out.println("code\twords\tfreq1\tfreq5\tcontexts\tnext1\tnext5\tcold_n\tcold1\tcold5\tprefix_n\tprefix1\tprefix5\tbase_n\tkeyFreq1\tkeyFreq5\tkey_n\tkey1\tkey5"
                +"\tfull_n\tfull1\tfull5\tswap_n\tswap1\tswap5");
        for (String code: LanguageProfile.FIRST) {
            if (args.length>2 && !args[2].equals(code)) continue;
            LanguageEngine e = LanguageTest.load(folder,code);
            LanguageProfile p = LanguageProfile.forCode(code).get(0);
            Path data = folder.resolve("out/"+code);
            Rate freq = new Rate(), next = new Rate(), cold = new Rate(), warm = new Rate();
            Rate base = new Rate(), key = new Rate(), full = new Rate(), swap = new Rate();
            List<String> pool = Files.readAllLines(data.resolve(split+".lines"));
            Random rng = new Random(310693);
            Collections.shuffle(pool,rng);
            String[] empty = {};
            for (String line:pool) {
                if (next.n>=TARGETS && warm.n>=TARGETS) break;
                String[] terms = line.split(" ");
                int pos = 1+rng.nextInt(terms.length-1);
                // One randomly selected non-initial target per utterance.
                String[] ctx = new String[Math.min(pos,8)];
                for (int i=0; i<ctx.length; i++) {
                    String term = terms[pos-ctx.length+i];
                    ctx[i] = term.substring(0,term.indexOf(':'));
                }
                String[] w = terms[pos].split(":");
                if (next.n < TARGETS) {
                    int idx=e.wordId(w[0]);
                    freq.add(idx < 2 ? -1 : idx-2);
                    next.add(rank(predict(e,p,"",ctx),w[0]));
                }
                String keys = code.equals("ko") || code.equals("ja") ? ScriptInput.fold(code,w[1]) : w[1];
                if (keys.length()<3 || warm.n>=TARGETS) continue;
                String part = keys.substring(0, (keys.length()+1)/2);
                cold.add(rank(predict(e,p,part,empty), w[0]));
                warm.add(rank(predict(e,p,part,ctx), w[0]));
                // Full spelling includes the raw-text fallback. It measures preservation,
                // not prediction. Typo replay covers alphabetic scripts with autocorrect.
                full.add(rank(predict(e,p,keys,ctx),w[0]));
                if (!p.korean() && !p.japanese() && swap.n<800) {
                    String swapped=typo(keys);
                    if (!swapped.isEmpty()) swap.add(rank(predict(e,p,swapped,ctx),w[0]));
                }
            }
            keys(data,split,e,base,key);
            System.out.println(code+"\t"+freq+"\t"+next+"\t"+cold+"\t"+warm+"\t"+base+"\t"+key+"\t"+full+"\t"+swap);
        }
    }
}
