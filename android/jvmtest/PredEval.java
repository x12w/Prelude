import com.shurufa.ime.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * 联想评测：取 test.tsv 的目标句，用全拼首选切成词；在句中每个词的位置，以"上文 + 已打的词"为光标前文本，
 * 看 predictNext 的前 1/5 个里有没有下一个词。统计"无联想"的比例。
 * 用法：java PredEval <data> [句数=300]
 */
public class PredEval {
    public static void main(String[] a) throws Exception {
        String dir = a[0];
        int per = a.length > 1 ? Integer.parseInt(a[1]) : 300;
        Engine e = new Engine();
        Tune.apply(e);
        e.load(new FileInputStream(dir + "/lexicon.tsv"), new FileInputStream(dir + "/bigram.tsv"));
        e.neural = new Neural(Files.readAllBytes(Paths.get(dir, "lm/model.onnx")), new String(Files.readAllBytes(Paths.get(dir, "lm/vocab.txt")), "UTF-8"));
        List<String[]> items = new ArrayList<>();
        for (String l : Files.readAllLines(Paths.get(dir, "test.tsv"))) {
            String[] p = l.split("\t", -1);
            if (p.length == 4 && p[2].codePointCount(0, p[2].length()) >= 4) items.add(p);
        }
        int step = Math.max(1, items.size() / per);
        int n = 0, h1 = 0, h5 = 0, empty = 0, sent = 0; long tot = 0;
        for (int i = 0; i < items.size() && sent < per; i += step) {
            String[] it = items.get(i);
            e.setContext(it[1]);
            List<Engine.Candidate> c = e.query(it[3], false);
            if (c.isEmpty() || !c.get(0).text.equals(it[2])) continue;
            List<String> words = e.wordsOf(c.get(0));
            sent++;
            StringBuilder typed = new StringBuilder(it[1]);
            for (int k = 0; k < words.size(); k++) {
                if (k > 0) {
                    e.setContext(typed.toString());
                    long t = System.nanoTime();
                    List<Engine.Candidate> p = e.predictNext(5);
                    tot += System.nanoTime() - t;
                    n++;
                    if (p.isEmpty()) empty++;
                    for (int r = 0; r < p.size(); r++) if (p.get(r).text.equals(words.get(k))) { if (r == 0) h1++; h5++; break; }
                }
                typed.append(words.get(k));
            }
        }
        System.out.printf("联想：句 %d，位置 %d，top1=%d (%.1f%%) top5=%d (%.1f%%) 无联想=%d (%.1f%%) avg=%.1fms%n",
                sent, n, h1, 100.0 * h1 / n, h5, 100.0 * h5 / n, empty, 100.0 * empty / n, tot / 1e6 / n);
    }
}
