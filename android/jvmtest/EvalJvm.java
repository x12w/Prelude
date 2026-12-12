import com.shurufa.ime.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** 在电脑 JVM 上跑 Java 版引擎，与 Rust 版 eval 的 A/B 组对照。 */
public class EvalJvm {
    public static void main(String[] a) throws Exception {
        String dir = a[0];
        int per = Integer.parseInt(a[1]);
        Engine e = new Engine();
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
        for (double alpha : new double[]{0.0, 0.3}) {
            e.alpha = alpha;
            int n = 0, top1 = 0, top3 = 0; long tot = 0;
            for (int i = 0; i < items.size() && n < per; i += step) {
                String[] it = items.get(i);
                e.setContext(it[1]);
                long t = System.nanoTime();
                List<Engine.Candidate> c = e.query(it[3]);
                tot += System.nanoTime() - t;
                n++;
                for (int k = 0; k < Math.min(3, c.size()); k++) {
                    if (c.get(k).text.equals(it[2]) && c.get(k).consumed == it[3].length()) { if (k == 0) top1++; top3++; break; }
                }
            }
            System.out.printf("alpha=%.1f n=%d top1=%.1f%% top3=%.1f%% avg=%.1fms%n", alpha, n, 100.0 * top1 / n, 100.0 * top3 / n, tot / 1e6 / n);
        }
        e.alpha = 0.3;
        for (String in : new String[]{"nihao", "womenqushangban", "xi'an", "fangjianhenganjing"}) {
            List<Engine.Candidate> c = e.query(in);
            StringBuilder b = new StringBuilder(in + " →");
            for (int k = 0; k < Math.min(5, c.size()); k++) b.append(" ").append(c.get(k).text);
            System.out.println(b);
        }
    }
}
