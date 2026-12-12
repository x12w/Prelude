import com.shurufa.ime.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** 在电脑 JVM 上跑 Java 版引擎，与 Rust 版 eval 的 A/B 组对照。 */
public class EvalJvm {
    static void group(String name, int[] g, int o) {
        int n = g[o];
        if (n == 0) { System.out.println(name + "：无样本"); return; }
        System.out.printf("%s n=%d top1=%d (%.1f%%) top3=%d (%.1f%%)%n", name, n, g[o + 1], 100.0 * g[o + 1] / n, g[o + 2], 100.0 * g[o + 2] / n);
    }

    static String sha(Path p) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(Files.readAllBytes(p));
        StringBuilder b = new StringBuilder("sha256:");
        for (int i = 0; i < 6; i++) b.append(String.format("%02x", d[i]));
        return b.toString();
    }

    public static void main(String[] a) throws Exception {
        String dir = a[0];
        int per = Integer.parseInt(a[1]);
        Engine e = new Engine();
        Tune.apply(e);
        long t0 = System.currentTimeMillis();
        e.load(new FileInputStream(dir + "/lexicon.tsv"), new FileInputStream(dir + "/bigram.tsv"));
        System.out.println("加载 " + (System.currentTimeMillis() - t0) + "ms，词条 " + e.entryCount());
        e.neural = new Neural(Files.readAllBytes(Paths.get(dir, "lm/model.onnx")), new String(Files.readAllBytes(Paths.get(dir, "lm/vocab.txt")), "UTF-8"));
        List<String[]> items = new ArrayList<>();
        for (String l : Files.readAllLines(Paths.get(dir, "test.tsv"))) {
            String[] p = l.split("\t", -1);
            if (p.length == 4 && p[2].codePointCount(0, p[2].length()) >= 4 && p[2].codePointCount(0, p[2].length()) <= 12) items.add(p);
        }
        int step = Math.max(1, items.size() / per);
        // 按"目标整句是否出现在随附语料里"分组报告：见过的句子几乎都能命中，混在一起会高估效果
        Set<String> corpus = new HashSet<>();
        File cf = new File(dir, "corpus.txt");
        if (cf.exists()) corpus.addAll(Files.readAllLines(cf.toPath()));
        System.out.printf("数据：test.tsv %d 行（%s），抽样步长 %d，样本 %d；语料 %d 句%n", items.size(),
                sha(Paths.get(dir, "test.tsv")), step, Math.min(per, (items.size() + step - 1) / step), corpus.size());
        if (System.getenv("T9ONLY") == null) {
        for (double alpha : new double[]{0.0, 0.3}) {
            e.alpha = alpha;
            int n = 0, top1 = 0, top3 = 0; long tot = 0;
            int[] g = new int[6];   // 见过：n, top1, top3；没见过：n, top1, top3
            for (int i = 0; i < items.size() && n < per; i += step) {
                String[] it = items.get(i);
                e.setContext(it[1]);
                long t = System.nanoTime();
                List<Engine.Candidate> c = e.query(it[3]);
                tot += System.nanoTime() - t;
                n++;
                int o = corpus.contains(it[2]) ? 0 : 3, hit = 0;
                for (int k = 0; k < Math.min(3, c.size()); k++) {
                    if (c.get(k).text.equals(it[2]) && c.get(k).consumed == it[3].length()) { hit = k == 0 ? 2 : 1; break; }
                }
                g[o]++; if (hit == 2) { top1++; g[o + 1]++; } if (hit > 0) { top3++; g[o + 2]++; }
            }
            System.out.printf("alpha=%.1f n=%d top1=%d (%.1f%%) top3=%d (%.1f%%) avg=%.1fms%n", alpha, n, top1, 100.0 * top1 / n, top3, 100.0 * top3 / n, tot / 1e6 / n);
            group("  语料里见过", g, 0);
            group("  语料里没见过", g, 3);
        }
        // —— 打错一个键：相邻键替换 ——
        e.alpha = 0.3;
        Random rnd = new Random(42);
        for (boolean corr : new boolean[]{false, true}) {
            e.correction = corr;
            int n = 0, top1 = 0, top3 = 0, clean1 = 0; long tot = 0;
            rnd = new Random(42);
            for (int i = 0; i < items.size() && n < per; i += step) {
                String[] it = items.get(i);
                String py = it[3];
                int pos = rnd.nextInt(py.length());
                char c = py.charAt(pos);
                List<Character> nb = new ArrayList<>();
                for (char d = 'a'; d <= 'z'; d++) if (d != c && Engine.keyDistance(c, d) <= 1.2) nb.add(d);
                String typo = py.substring(0, pos) + nb.get(rnd.nextInt(nb.size())) + py.substring(pos + 1);
                e.setContext(it[1]);
                long t = System.nanoTime();
                List<Engine.Candidate> cs = e.query(typo);
                tot += System.nanoTime() - t;
                n++;
                for (int k = 0; k < Math.min(3, cs.size()); k++) if (cs.get(k).text.equals(it[2])) { if (k == 0) top1++; top3++; break; }
                e.setContext(it[1]);
                List<Engine.Candidate> cl = e.query(py);
                if (!cl.isEmpty() && cl.get(0).text.equals(it[2])) clean1++;
            }
            System.out.printf("纠错=%s 打错一键: top1=%.1f%% top3=%.1f%% avg=%.1fms | 无错输入 top1=%.1f%%%n", corr, 100.0 * top1 / n, 100.0 * top3 / n, tot / 1e6 / n, 100.0 * clean1 / n);
        }
        }
        // —— 九键：拼音转数字串 ——
        e.correction = true;
        e.t9 = true;
        for (double alpha : new double[]{0.0, 0.3}) {
            e.alpha = alpha;
            int n = 0, top1 = 0, top3 = 0; long tot = 0, worst = 0;
            int[] g = new int[6];
            for (int i = 0; i < items.size() && n < per; i += step) {
                String[] it = items.get(i);
                String d = Engine.toT9(it[3]);
                e.setContext(it[1]);
                long t = System.nanoTime();
                List<Engine.Candidate> c = e.query(d);
                long dt = System.nanoTime() - t; tot += dt; worst = Math.max(worst, dt);
                n++;
                int o = corpus.contains(it[2]) ? 0 : 3, hit = 0;
                for (int k = 0; k < Math.min(3, c.size()); k++) if (c.get(k).text.equals(it[2])) { hit = k == 0 ? 2 : 1; break; }
                g[o]++; if (hit == 2) { top1++; g[o + 1]++; } if (hit > 0) { top3++; g[o + 2]++; }
            }
            System.out.printf("九键 alpha=%.1f n=%d top1=%d (%.1f%%) top3=%d (%.1f%%) avg=%.1fms max=%.0fms%n", alpha, n, top1, 100.0 * top1 / n, top3, 100.0 * top3 / n, tot / 1e6 / n, worst / 1e6);
            group("  语料里见过", g, 0);
            group("  语料里没见过", g, 3);
        }
        e.t9 = false; e.alpha = 0.3;
        // —— 触摸纠错：模拟手指落点偏差（高斯，σ=0.4 键宽） ——
        for (double sigma : new double[]{0.3, 0.4}) {
            int keys = 0, errSpatial = 0, errPrior = 0;
            Random rnd = new Random(7);
            for (int i = 0; i < items.size() && i < per * step; i += step) {
                String py = items.get(i)[3];
                for (int k = 0; k < py.length(); k++) {
                    char c = py.charAt(k);
                    float[] p = Engine.keyPos(c);
                    double x = p[0] + rnd.nextGaussian() * sigma, y = p[1] + rnd.nextGaussian() * sigma * 0.8;
                    if (TouchModel.decode(x, y, null) != c) errSpatial++;
                    if (TouchModel.decode(x, y, e.nextLetterPrior(py.substring(0, k))) != c) errPrior++;
                    keys++;
                }
            }
            System.out.printf("触点偏差 σ=%.1f: 按键错误率 仅按位置=%.2f%%  位置+拼音先验=%.2f%%（%d 次按键）%n", sigma, 100.0 * errSpatial / keys, 100.0 * errPrior / keys, keys);
        }
        e.correction = true;
        for (String in : new String[]{"nihao", "nihap", "nihso", "womenqushangabn", "fangjianhenganjjing"}) {
            List<Engine.Candidate> c = e.query(in);
            StringBuilder b = new StringBuilder(in + " →");
            for (int k = 0; k < Math.min(5, c.size()); k++) b.append(" ").append(c.get(k).text);
            System.out.println(b);
        }
    }
}
