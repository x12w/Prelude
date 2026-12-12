package com.shurufa.ime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 手写识别：Zinnia（BSD）SVM 识别器的 Java 移植，特征提取与 zinnia/feature.cpp 一致。
 * 模型来自 Tegaki handwriting-zh_CN（LGPL-2.1+），由 tools/convert_zinnia.py 转成 hw.bin。
 */
public final class Handwriting {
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

    /** strokes：每笔为 [x0,y0,x1,y1,...]，坐标范围 [0,width]×[0,height]，y 向下 */
    public List<Result> classify(List<float[]> strokes, float width, float height, int nbest) {
        ArrayList<Result> out = new ArrayList<>();
        if (!ready() || strokes.isEmpty() || width <= 0 || height <= 0) return out;
        // 稀疏特征 -> 稠密向量（只保留模型里出现过的下标）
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
        // 取 nbest
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        final float[] sc = score;
        Arrays.sort(order, new java.util.Comparator<Integer>() {
            public int compare(Integer a, Integer b) { return Float.compare(sc[b], sc[a]); }
        });
        for (int i = 0; i < Math.min(nbest, n); i++) out.add(new Result(chars[order[i]], score[order[i]]));
        return out;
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
