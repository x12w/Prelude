package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.HashMap;

/**
 * 手写识别：Zinnia（BSD）SVM 识别器的 Java 移植，特征提取与 zinnia/feature.cpp 一致。
 * 模型来自 Tegaki handwriting-zh_CN（LGPL-2.1+），由 tools/convert_zinnia.py 转成 hw.bin。
 */
public final class Handwriting {
    /** Read-only labels for shape recognition. Handwriting can be enabled without a Pinyin engine. */
    static final class Readings {
        static final Readings EMPTY = new Readings(new String[0]);
        private static final int FIRST = 0x4e00;
        private final String[] labels;
        final Map<String, String> repeats = new HashMap<>();

        private Readings(String[] labels) { this.labels = labels; }

        static Readings read(InputStream data) throws IOException {
            String[] labels = new String[0xa000 - FIRST];
            Readings table = new Readings(labels);
            BufferedReader reader = new BufferedReader(new InputStreamReader(data, "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null) {
                int i = line.isEmpty() ? -1 : line.charAt(0) - FIRST;
                if (i < 0 || i >= labels.length || labels[i] != null || line.length() < 3
                        || line.length() > 24 || line.charAt(1) != '\t') throw new IOException("hand-readings");
                int tab = line.indexOf('\t', 2);
                if (tab >= 0) {
                    String part = line.substring(tab + 1);
                    if (part.length() != 2 || "34".indexOf(part.charAt(0)) < 0
                            || part.charAt(1) < FIRST || part.charAt(1) >= 0xa000
                            || table.repeats.put(part, line.substring(0, 1)) != null)
                        throw new IOException("hand-readings component");
                }
                String label = line.substring(2, tab < 0 ? line.length() : tab);
                if (label.isEmpty() || label.startsWith("/") || label.endsWith("/")
                        || label.indexOf('/') != label.lastIndexOf('/')) throw new IOException("hand-readings");
                for (int j = 0; j < label.length(); j++) {
                    char c = label.charAt(j);
                    if (c != '/' && !Character.isLowerCase(c)) throw new IOException("hand-readings");
                }
                labels[i] = label;
            }
            return table;
        }

        String get(String word) {
            int i = word.length() == 1 ? word.charAt(0) - FIRST : -1;
            return i >= 0 && i < labels.length && labels[i] != null ? labels[i] : "";
        }

        void keepVisual(List<String> out, String best, boolean clear, boolean noContext) {
            // With no context, a generic sentence starter should not replace
            // a clear shape. In context protect rare characters penalized as UNK.
            if (!(clear && noContext) && get(best).isEmpty()) return;
            int index = out.indexOf(best), target = clear ? 0 : 1;
            if (index >= 0 && index <= target) return;
            if (index >= 0) out.remove(index);
            out.add(Math.min(target, out.size()), best);
            if (out.size() > 15) out.remove(out.size() - 1);
        }

        List<String> hints(List<String> words) {
            List<String> result = new ArrayList<>(words.size());
            for (String w : words) result.add(get(w));
            return result;
        }
    }

    private int[] featIndex;        // 压缩下标 -> 原特征下标
    private String[] chars;
    private float[] bias;
    private int[] start;            // 每个字在 ids/vals 中的起点（长度 nChars+1）
    private char[] ids;             // 压缩下标（无符号 16 位）
    private float[] vals;

    public void load(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(1 << 24);
        byte[] buf = new byte[1 << 16];
        int r;
        while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
        ByteBuffer b = ByteBuffer.wrap(bo.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt() != 0x31574850) throw new IOException("bad hw model");
        int nIdx = b.getInt();
        featIndex = new int[nIdx];
        for (int i = 0; i < nIdx; i++) featIndex[i] = b.getInt();
        int n = b.getInt();
        chars = new String[n];
        bias = new float[n];
        start = new int[n + 1];
        // 先扫一遍得到总数
        int pos0 = b.position(), total = 0;
        for (int c = 0; c < n; c++) {
            int len = b.get() & 0xff;
            b.position(b.position() + len + 4);
            int k = b.getInt();
            total += k;
            b.position(b.position() + 4 * k);
        }
        ids = new char[total];
        vals = new float[total];
        b.position(pos0);
        int p = 0;
        for (int c = 0; c < n; c++) {
            int len = b.get() & 0xff;
            byte[] s = new byte[len];
            b.get(s);
            chars[c] = new String(s, "UTF-8");
            bias[c] = b.getFloat();
            int k = b.getInt();
            start[c] = p;
            for (int i = 0; i < k; i++) ids[p + i] = b.getChar();
            for (int i = 0; i < k; i++) vals[p + i] = halfToFloat(b.getShort());
            p += k;
        }
        start[n] = p;
    }

    static float halfToFloat(short h) {
        int s = (h >> 15) & 1, e = (h >> 10) & 0x1f, m = h & 0x3ff;
        float v;
        if (e == 0) v = (float) (m * Math.pow(2, -24));
        else if (e == 31) v = m == 0 ? Float.POSITIVE_INFINITY : Float.NaN;
        else v = (float) ((1 + m / 1024.0) * Math.pow(2, e - 15));
        return s == 1 ? -v : v;
    }

    public boolean ready() { return chars != null; }

    public boolean has(String c) { for (String s : chars) if (s.equals(c)) return true; return false; }

    public static final class Result {
        public final String ch; public final float score;
        Result(String c, float s) { ch = c; score = s; }
    }

    /** 每个字的 SVM 分数 */
    float[] scoreAll(List<float[]> strokes, float width, float height) {
        Feat f = new Feat();
        f.extract(strokes, width, height);
        float[] x = new float[featIndex.length];
        for (int i = 0; i < f.n; i++) {
            int k = Arrays.binarySearch(featIndex, f.idx[i]);
            if (k >= 0) x[k] += f.val[i];
        }
        int n = chars.length;
        float[] score = new float[n];
        for (int c = 0; c < n; c++) {
            float s = bias[c];
            for (int p = start[c], e = start[c + 1]; p < e; p++) s += vals[p] * x[ids[p]];
            score[c] = s;
        }
        return score;
    }

    private List<Result> top(float[] score, int nbest) {
        ArrayList<Result> out = new ArrayList<>();
        int n = score.length;
        // 部分选择：维护前 nbest
        int[] best = new int[Math.min(nbest, n)];
        int m = 0;
        for (int c = 0; c < n; c++) {
            if (m < best.length) { best[m++] = c; }
            else if (score[c] > score[best[m - 1]]) best[m - 1] = c;
            else continue;
            for (int k = m - 1; k > 0 && score[best[k]] > score[best[k - 1]]; k--) { int t = best[k]; best[k] = best[k - 1]; best[k - 1] = t; }
        }
        for (int k = 0; k < m; k++) out.add(new Result(chars[best[k]], score[best[k]]));
        return out;
    }

    /** strokes：每笔为 [x0,y0,x1,y1,...]，坐标范围 [0,width]×[0,height]，y 向下 */
    public List<Result> classify(List<float[]> strokes, float width, float height, int nbest) {
        if (!ready() || strokes.isEmpty() || width <= 0 || height <= 0) return new ArrayList<>();
        return top(scoreAll(strokes, width, height), nbest);
    }

    /**
     * 多视角融合：同一笔迹按"保持原大小水平居中""外接框缩放""整体居中"三种方式归一化，
     * 分数取平均，对书写位置、大小的偏差更稳。side 为书写区（正方形）边长。
     */
    public List<Result> classifyRobust(List<float[]> strokes, float side, int nbest) {
        if (!ready() || strokes.isEmpty() || side <= 0) return new ArrayList<>();
        float[] acc = scoreAll(centerX(strokes, side), side, side);
        float[] b = scoreAll(boxFit(strokes, side, 0.85f), side, side);
        float[] c = scoreAll(centerBoth(strokes, side), side, side);
        for (int i = 0; i < acc.length; i++) acc[i] = (acc[i] + b[i] + c[i]) / 3f;
        return top(acc, nbest);
    }

    /** 与 zinnia::Features 一致的特征提取 */
    static final class Feat {
        int[] idx = new int[256]; float[] val = new float[256]; int n = 0;
        float[] xs, ys;

        void add(int i, float v) {
            if (n == idx.length) { idx = Arrays.copyOf(idx, n * 2); val = Arrays.copyOf(val, n * 2); }
            idx[n] = i; val[n] = v; n++;
        }

        void extract(List<float[]> strokes, float w, float h) {
            add(0, 1f);
            int prevS = -1, prevI = -1;
            float[][] sx = new float[strokes.size()][], sy = new float[strokes.size()][];
            for (int s = 0; s < strokes.size(); s++) {
                float[] st = strokes.get(s);
                int m = st.length / 2;
                sx[s] = new float[m]; sy[s] = new float[m];
                for (int j = 0; j < m; j++) { sx[s][j] = st[2 * j] / w; sy[s][j] = st[2 * j + 1] / h; }
            }
            for (int sid = 0; sid < strokes.size(); sid++) {
                xs = sx[sid]; ys = sy[sid];
                int m = xs.length;
                if (m == 0) continue;
                ArrayList<int[]> pairs = new ArrayList<>();
                getVertex(0, m - 1, 0, pairs);
                for (int i = 0; i < pairs.size(); i++) {
                    if (i > 50) break;
                    int[] pr = pairs.get(i);
                    if (pr == null) continue;
                    basic(sid * 1000 + 20 * i, xs[pr[0]], ys[pr[0]], xs[pr[1]], ys[pr[1]]);
                }
                if (prevS >= 0) basic(100000 + sid * 1000, sx[prevS][prevI], sy[prevS][prevI], xs[0], ys[0]);
                prevS = sid; prevI = m - 1;
            }
            add(2000000, strokes.size());
            add(2000000 + strokes.size(), 10);
        }

        void getVertex(int first, int last, int id, ArrayList<int[]> pairs) {
            while (pairs.size() <= id) pairs.add(null);
            pairs.set(id, new int[]{first, last});
            if (first == last) return;
            float a = xs[last] - xs[first], b = ys[last] - ys[first];
            float c = (float) ((double) (ys[last] * xs[first]) - (double) (xs[last] * ys[first]));
            float max = -1; int best = first;
            for (int k = first; k != last; k++) {
                float d = Math.abs(a * ys[k] - b * xs[k] + c);
                if (d > max) { max = d; best = k; }
            }
            float dist = max * max / (a * a + b * b);
            if (dist > 0.001f) {   // a=b=0 时为 NaN，比较为假，与 C++ 相同
                getVertex(first, best, id * 2 + 1, pairs);
                getVertex(best, last, id * 2 + 2, pairs);
            }
        }

        void basic(int off, float fx, float fy, float lx, float ly) {
            add(off + 1, (float) (10 * Math.sqrt((fx - lx) * (fx - lx) + (fy - ly) * (fy - ly))));
            add(off + 2, (float) Math.atan2(ly - fy, lx - fx));
            add(off + 3, 10 * (fx - 0.5f));
            add(off + 4, 10 * (fy - 0.5f));
            add(off + 5, 10 * (lx - 0.5f));
            add(off + 6, 10 * (ly - 0.5f));
            add(off + 7, (float) Math.atan2(fy - 0.5f, fx - 0.5f));
            add(off + 8, (float) Math.atan2(ly - 0.5f, lx - 0.5f));
            add(off + 9, (float) (10 * Math.sqrt((fx - 0.5f) * (fx - 0.5f) + (fy - 0.5f) * (fy - 0.5f))));
            add(off + 10, (float) (10 * Math.sqrt((lx - 0.5f) * (lx - 0.5f) + (ly - 0.5f) * (ly - 0.5f))));
            add(off + 11, 5 * (lx - fx));
            add(off + 12, 5 * (ly - fy));
        }
    }

    private static float[] bbox(List<float[]> strokes) {
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (float[] s : strokes) for (int i = 0; i + 1 < s.length; i += 2) {
            minX = Math.min(minX, s[i]); maxX = Math.max(maxX, s[i]);
            minY = Math.min(minY, s[i + 1]); maxY = Math.max(maxY, s[i + 1]);
        }
        return new float[]{minX, minY, maxX, maxY};
    }

    private static List<float[]> affine(List<float[]> strokes, float k, float dx, float dy) {
        ArrayList<float[]> out = new ArrayList<>();
        for (float[] s : strokes) {
            float[] t = new float[s.length];
            for (int i = 0; i + 1 < s.length; i += 2) { t[i] = s[i] * k + dx; t[i + 1] = s[i + 1] * k + dy; }
            out.add(t);
        }
        return out;
    }

    /** 按外接框等比缩放到正方形中央，fill 为长边占比 */
    public static List<float[]> boxFit(List<float[]> strokes, float side, float fill) {
        float[] b = bbox(strokes);
        float w = b[2] - b[0], h = b[3] - b[1], k = side * fill / Math.max(Math.max(w, h), side * 0.05f);
        return affine(strokes, k, side / 2 - (b[0] + w / 2) * k, side / 2 - (b[1] + h / 2) * k);
    }

    /** 保持大小，整体平移到正方形中心 */
    public static List<float[]> centerBoth(List<float[]> strokes, float side) {
        float[] b = bbox(strokes);
        return affine(strokes, 1, side / 2 - (b[0] + b[2]) / 2, side / 2 - (b[1] + b[3]) / 2);
    }

    /**
     * 书写板通常比字宽：以板高为边长取一个正方形画布，只做水平平移让字居中，
     * 保留字的自然大小和上下位置（在字体中线测试集上比外接框缩放准确率高约 6 个点）。
     */
    public static List<float[]> centerX(List<float[]> strokes, float side) {
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        for (float[] s : strokes) for (int i = 0; i + 1 < s.length; i += 2) { minX = Math.min(minX, s[i]); maxX = Math.max(maxX, s[i]); }
        float dx = side / 2 - (minX + maxX) / 2;
        ArrayList<float[]> out = new ArrayList<>();
        for (float[] s : strokes) {
            float[] t = s.clone();
            for (int i = 0; i + 1 < t.length; i += 2) t[i] += dx;
            out.add(t);
        }
        return out;
    }
}
