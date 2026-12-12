import com.shurufa.ime.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** 长串纠错评测：无错 / 一处错键 / 两处错误（错键、漏打、多打、颠倒随机）/ 一处漏打 / 三处错误 */
public class CorrEval {
    static Random rnd;
    static String corrupt(String py, int k, String kind) {
        String s = py;
        for (int t = 0; t < k; t++) {
            String type = kind.equals("mix") ? new String[]{"sub", "miss", "extra", "swap"}[rnd.nextInt(4)] : kind;
            int pos = 1 + rnd.nextInt(Math.max(1, s.length() - 2));
            char c = s.charAt(pos);
            switch (type) {
                case "sub": {
                    List<Character> nb = new ArrayList<>();
                    for (char d = 'a'; d <= 'z'; d++) if (d != c && Engine.keyDistance(c, d) <= 1.2) nb.add(d);
                    s = s.substring(0, pos) + nb.get(rnd.nextInt(nb.size())) + s.substring(pos + 1); break;
                }
                case "miss": s = s.substring(0, pos) + s.substring(pos + 1); break;
                case "extra": {
                    List<Character> nb = new ArrayList<>();
                    for (char d = 'a'; d <= 'z'; d++) if (Engine.keyDistance(c, d) <= 1.2) nb.add(d);
                    s = s.substring(0, pos) + nb.get(rnd.nextInt(nb.size())) + s.substring(pos); break;
                }
                default: if (pos + 1 < s.length()) s = s.substring(0, pos) + s.charAt(pos + 1) + c + s.substring(pos + 2);
            }
        }
        return s;
    }

    public static void main(String[] a) throws Exception {
        Engine e = new Engine();
        Tune.apply(e);
        e.load(new FileInputStream("../data/lexicon.tsv"), new FileInputStream("../data/bigram.tsv"));
        if (a.length > 1) e.neural = new Neural(Files.readAllBytes(Paths.get("../data/lm/model.onnx")), new String(Files.readAllBytes(Paths.get("../data/lm/vocab.txt")), "UTF-8"));
        e.alpha = a.length > 1 ? 0.3 : 0;
        int per = Integer.parseInt(a[0]);
        List<String[]> items = new ArrayList<>();
        for (String l : Files.readAllLines(Paths.get("../data/test.tsv"))) {
            String[] p = l.split("\t", -1);
            int n = p.length == 4 ? p[2].codePointCount(0, p[2].length()) : 0;
            if (n >= 6 && n <= 14) items.add(p);
        }
        int step = Math.max(1, items.size() / per);
        String[][] conds = System.getProperty("quick") != null ? new String[][]{{"0", "sub"}, {"1", "sub"}, {"1", "miss"}, {"2", "mix"}} : new String[][]{{"0", "sub"}, {"1", "sub"}, {"1", "miss"}, {"1", "extra"}, {"2", "mix"}, {"3", "mix"}};
        String[] cfgs = System.getProperty("cfgs", "old,6:3.5").split(",");
        for (String cfg : cfgs) {
            boolean fuzzy = !cfg.equals("old");
            e.fuzzyLattice = fuzzy;
            if (fuzzy) { e.fuzzyPenaltyParsable = Double.parseDouble(cfg.split(":")[0]); e.fuzzyPenaltyBroken = Double.parseDouble(cfg.split(":")[1]); }
            StringBuilder b = new StringBuilder(fuzzy ? "音节格容错 " + cfg + " " : "旧单次变体 ");
            for (String[] c : conds) {
                rnd = new Random(11);
                int n = 0, t1 = 0, t3 = 0; long tt = 0, mx = 0;
                for (int i = 0; i < items.size() && n < per; i += step) {
                    String[] it = items.get(i);
                    String typo = corrupt(it[3], Integer.parseInt(c[0]), c[1]);
                    e.setContext(it[1]);
                    long t = System.nanoTime();
                    List<Engine.Candidate> cs = e.query(typo);
                    long dt = System.nanoTime() - t; tt += dt; mx = Math.max(mx, dt);
                    n++;
                    for (int k = 0; k < Math.min(3, cs.size()); k++) if (cs.get(k).text.equals(it[2])) { if (k == 0) t1++; t3++; break; }
                }
                b.append(String.format("| %s×%s top1 %.1f%% top3 %.1f%% %.0fms(max %.0f) ", c[1], c[0], 100.0 * t1 / n, 100.0 * t3 / n, tt / 1e6 / n, mx / 1e6));
            }
            System.out.println(b);
        }
    }
}
