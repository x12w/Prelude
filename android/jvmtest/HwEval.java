import com.shurufa.ime.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** 用 Make Me a Hanzi 的笔画中线（medians）测手写识别准确率 */
public class HwEval {
    public static void main(String[] a) throws Exception {
        Handwriting hw = new Handwriting();
        long t0 = System.currentTimeMillis();
        hw.load(new FileInputStream(a[0]));
        System.out.println("加载 " + (System.currentTimeMillis() - t0) + "ms");
        HashMap<String, Double> cf = new HashMap<>(); double tot = 0;
        for (String l : Files.readAllLines(Paths.get("../data/lexicon.tsv"))) { String[] q = l.split("\t"); if (q.length == 3 && q[0].length() == 1) { double v = Double.parseDouble(q[2]); cf.merge(q[0], v, Double::sum); tot += v; } }
        double[] betas = {0, 0.02, 0.05, 0.1, 0.2}; int[] bt = new int[betas.length], bt5 = new int[betas.length];
        int limit = Integer.parseInt(a[2]);
        boolean jitter = a.length > 3;
        Random rnd = new Random(1);
        Pattern cp = Pattern.compile("\"character\":\"(.)\"");
        int n = 0, t1 = 0, t5 = 0, tn = 0; long tt = 0;
        int nn = 0, t1n = 0;
        BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(a[1]), "UTF-8"));
        String line; int li = 0;
        while ((line = r.readLine()) != null && n < limit) {
            if (li++ % 3 != 0) continue;
            Matcher m = cp.matcher(line);
            if (!m.find()) continue;
            String ch = m.group(1);
            int mi = line.indexOf("\"medians\":");
            String med = line.substring(mi + 10);
            List<float[]> strokes = new ArrayList<>();
            Matcher sm = Pattern.compile("\\[(\\[\\d+,\\d+\\](?:,\\[\\d+,\\d+\\])*)\\]").matcher(med);
            while (sm.find()) {
                Matcher pm = Pattern.compile("\\[(\\d+),(\\d+)\\]").matcher(sm.group(1));
                ArrayList<Float> pts = new ArrayList<>();
                while (pm.find()) {
                    float x = Float.parseFloat(pm.group(1)), y = (System.getenv("NOFLIP") != null ? 0 : 900) + (System.getenv("NOFLIP") != null ? 1 : -1) * Float.parseFloat(pm.group(2));
                    if (jitter) { x += rnd.nextGaussian() * 15; y += rnd.nextGaussian() * 15; }
                    pts.add(x); pts.add(y);
                }
                float[] s = new float[pts.size()];
                for (int i = 0; i < s.length; i++) s[i] = pts.get(i);
                strokes.add(s);
            }
            long t = System.nanoTime();
            List<Handwriting.Result> res = hw.classify(strokes, 1024, 1024, 10);
            List<Handwriting.Result> res2 = hw.classify(Handwriting.centerX(strokes, 1024), 1024, 1024, 10);
            tt += System.nanoTime() - t;
            if (!hw.has(ch)) continue;
            n++;
            for (int bi = 0; bi < betas.length; bi++) {
                List<Handwriting.Result> rr = hw.classify(strokes, 1024, 1024, 30);
                final double B = betas[bi], T = tot; final HashMap<String, Double> CF = cf;
                ArrayList<double[]> sc = new ArrayList<>();
                for (int i = 0; i < rr.size(); i++) sc.add(new double[]{rr.get(i).score + B * Math.log((CF.getOrDefault(rr.get(i).ch, 0.0) + 1) / T), i});
                sc.sort((x, y) -> Double.compare(y[0], x[0]));
                for (int i = 0; i < 5; i++) if (rr.get((int) sc.get(i)[1]).ch.equals(ch)) { if (i == 0) bt[bi]++; bt5[bi]++; }
            }
            if (n <= 0 && !res.get(0).ch.equals(ch)) { StringBuilder sb = new StringBuilder(); for (int i = 0; i < 5; i++) sb.append(res.get(i).ch); System.out.println(ch + " " + strokes.size() + " -> " + sb); }
            for (int i = 0; i < res.size(); i++) if (res.get(i).ch.equals(ch)) { if (i == 0) t1++; if (i < 5) t5++; }
            for (int i = 0; i < res2.size(); i++) if (res2.get(i).ch.equals(ch)) { if (i == 0) t1n++; if (i < 5) tn++; }
        }
        for (int bi = 0; bi < betas.length; bi++) System.out.printf("beta %.2f top1 %.1f%% top5 %.1f%%%n", betas[bi], 100.0 * bt[bi] / n, 100.0 * bt5[bi] / n);
        System.out.printf("样本 %d：原坐标 top1 %.1f%% top5 %.1f%%；水平居中 top1 %.1f%% top5 %.1f%%；平均 %.1fms/2次%n",
            n, 100.0 * t1 / n, 100.0 * t5 / n, 100.0 * t1n / n, 100.0 * tn / n, tt / 1e6 / n);
    }
}
