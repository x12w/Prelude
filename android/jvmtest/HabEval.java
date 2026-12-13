import com.shurufa.ime.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * 简拼评测：从 test.tsv 取 2–4 字目标（带上文），用全拼查出首选的音节切分，
 * 生成"只打声母"（nh→你好、zg→中国）和"首音节全拼+其余声母"（nih→你好）两种输入，统计整段命中。
 * 用法：java -Dd=<简拼罚分增量> HabEval <data> [样本数]（输入习惯引擎评测：样本固定后再改罚分）
 */
public class HabEval {
    public static void main(String[] a) throws Exception {
        String dir = a[0];
        int per = a.length > 1 ? Integer.parseInt(a[1]) : 600;
        Engine e = new Engine();
        Tune.apply(e); double d=Double.parseDouble(System.getProperty("d","0"));
        e.load(new FileInputStream(dir + "/lexicon.tsv"), new FileInputStream(dir + "/bigram.tsv"));
        e.neural = new Neural(Files.readAllBytes(Paths.get(dir, "lm/model.onnx")), new String(Files.readAllBytes(Paths.get(dir, "lm/vocab.txt")), "UTF-8"));
        List<String[]> items = new ArrayList<>();   // ctx, target, syllables（空格分隔）
        for (String l : Files.readAllLines(Paths.get(dir, "test.tsv"))) {
            String[] p = l.split("\t", -1);
            if (p.length != 4) continue;
            int n = p[2].codePointCount(0, p[2].length());
            if (n < 2 || n > 4) continue;
            e.setContext(p[1]);
            for (Engine.Candidate c : e.query(p[3], false)) {
                if (c.text.equals(p[2]) && c.consumed == p[3].length()) {
                    String py = e.pinyinOf(c);
                    if (py.split("'").length == n) items.add(new String[]{p[1], p[2], py.replace("'", " ")});
                    break;
                }
            }
        }
        int step = Math.max(1, items.size() / per);
        List<String[]> sample = new ArrayList<>();
        for (int i = 0; i < items.size() && sample.size() < per; i += step) sample.add(items.get(i));
        e.abbrevPenalty=2+d; e.abbrevPenaltyPure=1.5+d*0.5; e.multiWordBonus=Double.parseDouble(System.getProperty("wb2","0"));
        System.out.println("可用样本 " + items.size() + "，抽样 " + sample.size());
        String[] kinds = {"只打声母", "首音节全拼+声母", "全拼"};
        for (int kind = 0; kind < 3; kind++) {
            int[] byLen = new int[5], hit1 = new int[5], hit3 = new int[5], hit5 = new int[5];
            long tot = 0; List<String> misses = new ArrayList<>();
            for (String[] it : sample) {
                String[] sy = it[2].split(" ");
                StringBuilder q = new StringBuilder();
                for (int k = 0; k < sy.length; k++) q.append(kind == 2 || (kind == 1 && k == 0) ? sy[k] : sy[k].substring(0, 1));
                String in = q.toString();
                int n = sy.length;
                e.setContext(it[0]);
                long t = System.nanoTime();
                List<Engine.Candidate> c = e.query(in);
                tot += System.nanoTime() - t;
                byLen[n]++;
                int rank = -1;
                for (int k = 0; k < Math.min(5, c.size()); k++) if (c.get(k).text.equals(it[1]) && c.get(k).consumed == in.length()) { rank = k; break; }
                if (rank == 0) hit1[n]++;
                if (rank >= 0 && rank < 3) hit3[n]++;
                if (rank >= 0) hit5[n]++;
                if (rank != 0 && misses.size() < 12) misses.add(in + "→" + it[1] + "（首选 " + (c.isEmpty() ? "无" : c.get(0).text) + "）");
            }
            int N = 0, H1 = 0, H3 = 0, H5 = 0;
            for (int n = 2; n <= 4; n++) { N += byLen[n]; H1 += hit1[n]; H3 += hit3[n]; H5 += hit5[n]; }
            System.out.printf("%s：n=%d top1=%d (%.1f%%) top3=%d (%.1f%%) top5=%d (%.1f%%) avg=%.1fms%n", kinds[kind], N, H1, 100.0 * H1 / N, H3, 100.0 * H3 / N, H5, 100.0 * H5 / N, tot / 1e6 / N);
            for (int n = 2; n <= 4; n++) if (byLen[n] > 0)
                System.out.printf("  %d 字 n=%d top1 %.1f%% top3 %.1f%%%n", n, byLen[n], 100.0 * hit1[n] / byLen[n], 100.0 * hit3[n] / byLen[n]);
            System.out.println("  未命中示例：" + String.join("  ", misses));
        }
        // 常用词（无上文）
        String[][] common = {{"nh","你好"},{"wm","我们"},{"zg","中国"},{"jt","今天"},{"xx","谢谢"},{"bzd","不知道"},{"sj","时间"},{"dj","大家"},{"mt","明天"},{"py","朋友"},{"gz","工作"},{"xs","学生"},{"ds","但是"},{"yx","一下"},{"kn","可能"},{"mg","没关系"}};
        int ok = 0; StringBuilder sb = new StringBuilder();
        for (String[] w : common) {
            e.setContext("");
            List<Engine.Candidate> c = e.query(w[0]);
            boolean h = !c.isEmpty() && c.get(0).text.equals(w[1]);
            if (h) ok++;
            sb.append(w[0]).append("→").append(c.isEmpty() ? "无" : c.get(0).text).append(h ? "" : "✗").append(" ");
        }
        System.out.println("常用词（无上文）首选 " + ok + "/" + common.length + "：" + sb);
    }
}
