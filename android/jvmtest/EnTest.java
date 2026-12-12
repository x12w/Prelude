import com.shurufa.ime.*;
import java.io.*;
import java.util.*;
public class EnTest {
    public static void main(String[] a) throws Exception {
        EnglishEngine e = new EnglishEngine();
        long t0 = System.currentTimeMillis();
        e.load(new FileInputStream("../data/en_words.tsv"), new FileInputStream("../data/en_bigram.tsv"));
        System.out.println("加载 " + (System.currentTimeMillis() - t0) + "ms");
        String[][] cases = {{"th", null}, {"hel", null}, {"teh", null}, {"recieve", null}, {"dont", null}, {"wprld", "the"}, {"goos", "very"}, {"tomorow", null}, {"wh", "i"}};
        for (String[] c : cases) {
            long t = System.nanoTime();
            StringBuilder b = new StringBuilder(c[0] + " → ");
            for (EnglishEngine.Suggestion s : e.suggest(c[0], c[1], 5)) b.append(s.word).append(s.corrected ? "*" : "").append(' ');
            b.append(" | 自动改正: ").append(e.autoCorrect(c[0], c[1]));
            System.out.println(b + String.format("  %.1fms", (System.nanoTime() - t) / 1e6));
        }
        for (String p : new String[]{"i", "thank", "how", "see"}) System.out.println(p + " ⇒ " + e.predict(p, 6));
        // 纠错评测：常用词随机一处相邻键替换
        BufferedReader r = new BufferedReader(new FileReader("../data/en_words.tsv"));
        List<String> ws = new ArrayList<>(); String l;
        while ((l = r.readLine()) != null && ws.size() < 3000) { String w = l.split("\t")[0]; if (w.length() >= 4) ws.add(w); }
        Random rnd = new Random(1);
        int n = 0, t1 = 0, t3 = 0, ac = 0, keep = 0;
        for (int i = 0; i < ws.size(); i += 6) {
            String w = ws.get(i);
            int pos = rnd.nextInt(w.length());
            char c = w.charAt(pos);
            List<Character> nb = new ArrayList<>();
            for (char d = 'a'; d <= 'z'; d++) if (d != c && Engine.keyDistance(c, d) <= 1.2) nb.add(d);
            if (nb.isEmpty()) continue;
            String typo = w.substring(0, pos) + nb.get(rnd.nextInt(nb.size())) + w.substring(pos + 1);
            List<EnglishEngine.Suggestion> s = e.suggest(typo, null, 3);
            n++;
            for (int k = 0; k < s.size(); k++) if (s.get(k).word.equals(w)) { if (k == 0) t1++; t3++; }
            if (w.equals(e.autoCorrect(typo, null))) ac++;
            if (e.autoCorrect(w, null) == null) keep++;
        }
        int rare = 0, rn = 0;
        r = new BufferedReader(new FileReader("../data/en_words.tsv")); int li = 0;
        while ((l = r.readLine()) != null) { li++; if (li % 20 != 0) continue; String w = l.split("\t")[0]; if (w.length() < 3) continue; rn++; if (e.autoCorrect(w, null) != null) { rare++; if (rare < 15) System.out.print(w + "→" + e.autoCorrect(w, null) + " "); } }
        System.out.printf("%n词表抽样 %d 词被误改 %.1f%%%n", rn, 100.0 * rare / rn);
        System.out.printf("打错一键 %d 词：top1 %.1f%% top3 %.1f%%，空格自动改对 %.1f%%；正确词不被误改 %.1f%%%n", n, 100.0 * t1 / n, 100.0 * t3 / n, 100.0 * ac / n, 100.0 * keep / n);
    }
}
