import com.shurufa.ime.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * 手写评测（合成手写）：Make Me a Hanzi 笔画中线 + 随机仿射、笔画形变、重采样和抖动，
 * 按测试句逐字书写，比较：仅识别器 / 多种归一化融合 / 加上下文语言模型重排。
 */
public class HwEval2 {
    static Random rnd = new Random(3);

    static List<float[]> distort(List<float[]> base) {
        double s = 0.75 + rnd.nextDouble() * 0.3, asp = 1 + (rnd.nextDouble() - 0.5) * 0.2;
        double rot = Math.toRadians((rnd.nextDouble() - 0.5) * 12), sh = (rnd.nextDouble() - 0.5) * 0.3;
        double tx = (rnd.nextDouble() - 0.5) * 120, ty = (rnd.nextDouble() - 0.5) * 120;
        List<float[]> out = new ArrayList<>();
        for (float[] st : base) {
            // 每笔端点随机偏移（线性插值到整笔），模拟笔画形状差异
            double ax = rnd.nextGaussian() * 18, ay = rnd.nextGaussian() * 18, bx = rnd.nextGaussian() * 18, by = rnd.nextGaussian() * 18;
            ArrayList<Float> pts = new ArrayList<>();
            int m = st.length / 2;
            double total = 0;
            for (int i = 1; i < m; i++) total += Math.hypot(st[2 * i] - st[2 * i - 2], st[2 * i + 1] - st[2 * i - 1]);
            double acc = 0;
            for (int i = 0; i < m; i++) {
                if (i > 0) {
                    // 重采样：每 ~8 单位一个点
                    double x0 = st[2 * i - 2], y0 = st[2 * i - 1], x1 = st[2 * i], y1 = st[2 * i + 1];
                    double L = Math.hypot(x1 - x0, y1 - y0);
                    int k = Math.max(1, (int) (L / 8));
                    for (int j = 1; j <= k; j++) {
                        double t = j / (double) k, x = x0 + (x1 - x0) * t, y = y0 + (y1 - y0) * t;
                        double u = total > 0 ? (acc + L * t) / total : 0;
                        x += ax * (1 - u) + bx * u + rnd.nextGaussian() * 3;
                        y += ay * (1 - u) + by * u + rnd.nextGaussian() * 3;
                        add(pts, x, y, s, asp, rot, sh, tx, ty);
                    }
                    acc += L;
                } else add(pts, st[0] + ax, st[1] + ay, s, asp, rot, sh, tx, ty);
            }
            float[] a = new float[pts.size()];
            for (int i = 0; i < a.length; i++) a[i] = pts.get(i);
            out.add(a);
        }
        return out;
    }

    static void add(ArrayList<Float> pts, double x, double y, double s, double asp, double rot, double sh, double tx, double ty) {
        x -= 512; y -= 512;
        x += sh * y;
        double xr = x * Math.cos(rot) - y * Math.sin(rot), yr = x * Math.sin(rot) + y * Math.cos(rot);
        pts.add((float) (xr * s * asp + 512 + tx)); pts.add((float) (yr * s / asp + 512 + ty));
    }

    public static void main(String[] a) throws Exception {
        Handwriting hw = new Handwriting();
        hw.load(new FileInputStream("../data/hw.bin"));
        Neural nn = new Neural(Files.readAllBytes(Paths.get("../data/lm/model.onnx")), new String(Files.readAllBytes(Paths.get("../data/lm/vocab.txt")), "UTF-8"));
        HashMap<String, List<float[]>> glyph = new HashMap<>();
        Pattern cp = Pattern.compile("\"character\":\"(.)\"");
        Pattern sp = Pattern.compile("\\[(\\[-?\\d+,-?\\d+\\](?:,\\[-?\\d+,-?\\d+\\])*)\\]");
        Pattern pp = Pattern.compile("\\[(-?\\d+),(-?\\d+)\\]");
        for (String line : Files.readAllLines(Paths.get("/tmp/dl/mmah/graphics.txt"))) {
            Matcher m = cp.matcher(line);
            if (!m.find() || !hw.has(m.group(1))) continue;
            List<float[]> strokes = new ArrayList<>();
            Matcher sm = sp.matcher(line.substring(line.indexOf("\"medians\":")));
            while (sm.find()) {
                Matcher pm = pp.matcher(sm.group(1));
                ArrayList<Float> pts = new ArrayList<>();
                while (pm.find()) { pts.add(Float.parseFloat(pm.group(1))); pts.add(900 - Float.parseFloat(pm.group(2))); }
                float[] s = new float[pts.size()];
                for (int i = 0; i < s.length; i++) s[i] = pts.get(i);
                strokes.add(s);
            }
            glyph.put(m.group(1), strokes);
        }
        int limit = Integer.parseInt(a[0]);
        double[] betas = {0, 0.1, 0.2, 0.3, 0.5};
        String[] variants = {"原始", "水平居中", "融合"};
        int[][] t1 = new int[variants.length][betas.length], t5 = new int[variants.length][betas.length];
        int n = 0;
        long tt = 0;
        outer:
        for (String l : Files.readAllLines(Paths.get("../data/test.tsv"))) {
            String sent = l.split("\t", -1)[2];
            for (int i = 0; i < sent.length(); i++) {
                String ch = String.valueOf(sent.charAt(i));
                List<float[]> g = glyph.get(ch);
                if (g == null) continue;
                String ctx = sent.substring(Math.max(0, i - 10), i);
                List<float[]> d = distort(g);
                long t0 = System.nanoTime();
                List<List<Handwriting.Result>> rs = new ArrayList<>();
                rs.add(hw.classify(d, 1024, 1024, 20));
                rs.add(hw.classify(Handwriting.centerX(d, 1024), 1024, 1024, 20));
                rs.add(hw.classifyRobust(d, 1024, 20));
                tt += System.nanoTime() - t0;
                for (int v = 0; v < variants.length; v++) {
                    List<Handwriting.Result> r = rs.get(v);
                    String[] cs = new String[r.size()];
                    for (int k = 0; k < cs.length; k++) cs[k] = r.get(k).ch;
                    float[] lm = nn.scoreBatch(ctx, cs);
                    for (int bi = 0; bi < betas.length; bi++) {
                        Integer[] ord = new Integer[cs.length];
                        final double[] sc = new double[cs.length];
                        for (int k = 0; k < cs.length; k++) { ord[k] = k; sc[k] = r.get(k).score + betas[bi] * lm[k]; }
                        Arrays.sort(ord, (x, y) -> Double.compare(sc[y], sc[x]));
                        for (int k = 0; k < Math.min(5, ord.length); k++) if (cs[ord[k]].equals(ch)) { if (k == 0) t1[v][bi]++; t5[v][bi]++; }
                    }
                }
                if (++n >= limit) break outer;
            }
        }
        for (int v = 0; v < variants.length; v++) for (int bi = 0; bi < betas.length; bi++)
            System.out.printf("%s β=%.1f top1 %.1f%% top5 %.1f%%%n", variants[v], betas[bi], 100.0 * t1[v][bi] / n, 100.0 * t5[v][bi] / n);
        System.out.printf("n=%d 识别 %.1fms/字（三种合计）%n", n, tt / 1e6 / n);
    }
}
