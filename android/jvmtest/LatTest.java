import com.shurufa.ime.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** 逐键输入长串时每次查询的耗时（模拟真实打字：每按一个键查询一次） */
public class LatTest {
    public static void main(String[] a) throws Exception {
        Engine e = new Engine();
        e.load(new FileInputStream("../data/lexicon.tsv"), new FileInputStream("../data/bigram.tsv"));
        e.alpha = 0;
        List<String> pys = new ArrayList<>();
        for (String l : Files.readAllLines(Paths.get("../data/test.tsv"))) {
            String[] p = l.split("\t", -1);
            if (p.length == 4 && p[3].length() >= 30 && p[3].length() <= 60) pys.add(p[3]);
        }
        for (int warm = 0; warm < 2; warm++) {
            long[] byLen = new long[61]; int[] cnt = new int[61]; long worst = 0;
            for (int s = 0; s < Math.min(40, pys.size()); s++) {
                String py = pys.get(s);
                for (int k = 1; k <= py.length(); k++) {
                    long t = System.nanoTime();
                    e.query(py.substring(0, k), false);
                    long dt = System.nanoTime() - t;
                    byLen[k] += dt; cnt[k]++; worst = Math.max(worst, dt);
                }
            }
            if (warm == 0) continue;
            StringBuilder b = new StringBuilder("按键时长度→平均耗时: ");
            for (int k = 10; k <= 60; k += 10) if (cnt[k] > 0) b.append(String.format("%d字母 %.1fms  ", k, byLen[k] / 1e6 / cnt[k]));
            System.out.println(b + String.format("最慢 %.0fms", worst / 1e6));
        }
    }
}
