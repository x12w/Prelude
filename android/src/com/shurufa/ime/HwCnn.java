package com.shurufa.ime;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 手写识别（CNN 版）。只看字形图像，与笔顺、笔画数、是否连笔无关。
 * 模型：hwcnn.onnx（输入 "img" float[1,1,48,48]，墨迹=1 背景=0；输出 "logp" float[1,N] 对数概率）
 * 字表：hwcnn_chars.txt（UTF-8，一行，第 i 个字对应输出第 i 维）
 * 预处理必须与训练一致：外接框等比缩放（长边 40px）居中到 48×48，线宽 2px，3 倍超采样后 3×3 平均缩小。
 * 线程：classify 可在后台线程调用；同一实例内部加锁。
 */
public final class HwCnn {
    public static final int S = 48, FILL = 40, SS = 3;
    public static final float WIDTH = 2.0f;

    private final OrtEnvironment env;
    private final OrtSession session;
    private final String[] chars;

    public HwCnn(byte[] onnx, String charsUtf8) throws Exception {
        env = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions o = new OrtSession.SessionOptions();
        o.setIntraOpNumThreads(2);
        session = env.createSession(onnx, o);
        String s = charsUtf8.trim();
        int n = s.codePointCount(0, s.length());
        chars = new String[n];
        for (int i = 0, p = 0; i < n; i++) { int q = s.offsetByCodePoints(p, 1); chars[i] = s.substring(p, q); p = q; }
    }

    public int size() { return chars.length; }
    public String charAt(int i) { return chars[i]; }

    public static final class Result {
        public final String ch; public final float logp;
        public Result(String c, float l) { ch = c; logp = l; }
        @Override public String toString() { return ch + ":" + logp; }
    }

    /** strokes：每笔 [x0,y0,x1,y1,...]，任意坐标系，y 向下。返回前 nbest 个（logp 降序）。 */
    public synchronized List<Result> classify(List<float[]> strokes, int nbest) throws Exception {
        float[] lp = logProbs(strokes);
        if (lp == null) return new ArrayList<>();
        return top(lp, nbest);
    }

    // Reuse the same recognizer for a short list of characters outside
    // its alphabet. Require a triangular or square arrangement of complete,
    // independently recognized components. Never change the auto-commit.
    void suggestRepeated(List<float[]> strokes, Map<String, String> forms, List<String> out) {
        if (forms.isEmpty() || out.size() < 2 || strokes.size() < 6 || strokes.size() > 60) return;
        Bounds all = new Bounds();
        for (float[] s : strokes) {
            if (s.length < 2 || s.length % 2 != 0) return;
            all.include(s);
        }
        float w = all.right - all.left, h = all.bottom - all.top;
        if (!(w > .5f * h && h > .5f * w)) return;
        Bounds top = new Bounds();
        List<float[]> upper = new ArrayList<>(), lower = new ArrayList<>();
        if (!split(strokes, 1, all.top, h, upper, lower)) return;
        for (float[] s : upper) top.include(s);
        boolean triangle = top.left > all.left + .10f * w && top.right < all.right - .10f * w;
        int count = triangle ? 3 : 4;
        List<List<float[]>> pieces = new ArrayList<>(count);
        for (int i = 0; i < count; i++) pieces.add(new ArrayList<float[]>());
        if (!split(lower, 0, all.left, w, pieces.get(0), pieces.get(1))) return;
        if (triangle) pieces.set(2, upper);
        else if (!split(upper, 0, all.left, w, pieces.get(2), pieces.get(3))) return;
        int least = strokes.size(), most = 0;
        for (List<float[]> part : pieces) {
            least = Math.min(least, part.size());
            most = Math.max(most, part.size());
            Bounds box = new Bounds();
            for (float[] s : part) box.include(s);
            float dx = (box.right - box.left) / w, dy = (box.bottom - box.top) / h;
            if (dx < .18f || dy < .18f || dx > .65f || dy > .65f) return;
        }
        if (least < 2 || most - least > 2) return;
        String component = null, match = null;
        try {
            for (List<float[]> part : pieces) {
                List<Result> r = classify(part, 1);
                if (r.isEmpty() || r.get(0).logp < -1.35f) return;
                String current = r.get(0).ch;
                if (component == null) {
                    component = current;
                    match = forms.get(count + current);
                    if (match == null || match.equals(out.get(0))) return;
                } else if (!component.equals(current)) return;
            }
        } catch (Exception ignored) {
            return; // Keep the whole-character results on a failed component pass.
        }
        if (match != null) {
            if (!out.remove(match)) out.remove(out.size() - 1);
            out.add(1, match);
        }
    }

    private static final class Bounds {
        float left = Float.MAX_VALUE, right = -Float.MAX_VALUE;
        float top = Float.MAX_VALUE, bottom = -Float.MAX_VALUE;
        void include(float[] path) {
            for (int i=0; i<path.length; i+=2) {
                left = Math.min(left, path[i]); right = Math.max(right, path[i]);
                top = Math.min(top, path[i+1]); bottom = Math.max(bottom, path[i+1]);
            }
        }
    }

    private static boolean split(List<float[]> strokes, int axis, float origin, float size,
                                 List<float[]> first, List<float[]> second) {
        for (float[] path : strokes) {
            float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
            for (int i=axis; i<path.length; i+=2) {
                lo = Math.min(lo, path[i]); hi = Math.max(hi, path[i]);
            }
            if (lo < origin + .38f * size && hi > origin + .62f * size) return false;
            (lo + hi < 2 * origin + size ? first : second).add(path);
        }
        return first.size() >= 2 && second.size() >= 2;
    }

    public synchronized float[] logProbs(List<float[]> strokes) throws Exception {
        float[] img = rasterize(strokes);
        if (img == null) return null;
        try (OnnxTensor t = OnnxTensor.createTensor(env, FloatBuffer.wrap(img), new long[]{1, 1, S, S});
             OrtSession.Result r = session.run(Collections.singletonMap("img", t))) {
            FloatBuffer fb = ((OnnxTensor) r.get(0)).getFloatBuffer();
            float[] out = new float[fb.remaining()];
            fb.get(out);
            return out;
        }
    }

    public List<Result> top(float[] score, int nbest) {
        int n = score.length, k = Math.min(nbest, n), m = 0;
        int[] best = new int[k];
        for (int c = 0; c < n; c++) {
            if (m < k) best[m++] = c;
            else if (score[c] > score[best[m - 1]]) best[m - 1] = c;
            else continue;
            for (int j = m - 1; j > 0 && score[best[j]] > score[best[j - 1]]; j--) { int t = best[j]; best[j] = best[j - 1]; best[j - 1] = t; }
        }
        ArrayList<Result> out = new ArrayList<>();
        for (int j = 0; j < m; j++) out.add(new Result(chars[best[j]], score[best[j]]));
        return out;
    }

    /** 笔迹 -> 48×48 灰度（0..1）。纯 Java，无 Android 依赖，便于 JVM 测试。 */
    public static float[] rasterize(List<float[]> strokes) {
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        int pts = 0;
        for (float[] s : strokes) for (int i = 0; i + 1 < s.length; i += 2) {
            minX = Math.min(minX, s[i]); maxX = Math.max(maxX, s[i]);
            minY = Math.min(minY, s[i + 1]); maxY = Math.max(maxY, s[i + 1]);
            pts++;
        }
        if (pts == 0) return null;
        float span = Math.max(Math.max(maxX - minX, maxY - minY), 1e-3f);
        float k = FILL / span * SS, cx = (minX + maxX) / 2, cy = (minY + maxY) / 2, half = S * SS / 2f;
        int B = S * SS;
        boolean[] big = new boolean[B * B];
        float r = Math.max(1, Math.round(WIDTH * SS)) / 2f, r2 = r * r;
        for (float[] s : strokes) {
            int m = s.length / 2;
            if (m == 0) continue;
            float px = (s[0] - cx) * k + half, py = (s[1] - cy) * k + half;
            if (m == 1) capsule(big, B, px, py, px, py, r, r2);
            for (int i = 1; i < m; i++) {
                float qx = (s[2 * i] - cx) * k + half, qy = (s[2 * i + 1] - cy) * k + half;
                capsule(big, B, px, py, qx, qy, r, r2);
                px = qx; py = qy;
            }
        }
        float[] img = new float[S * S];
        float inv = 1f / (SS * SS);
        for (int y = 0; y < S; y++) for (int x = 0; x < S; x++) {
            int c = 0;
            for (int dy = 0; dy < SS; dy++) for (int dx = 0; dx < SS; dx++) if (big[(y * SS + dy) * B + x * SS + dx]) c++;
            img[y * S + x] = c * inv;
        }
        return img;
    }

    private static void capsule(boolean[] g, int B, float ax, float ay, float bx, float by, float r, float r2) {
        int x0 = Math.max(0, (int) Math.floor(Math.min(ax, bx) - r)), x1 = Math.min(B - 1, (int) Math.ceil(Math.max(ax, bx) + r));
        int y0 = Math.max(0, (int) Math.floor(Math.min(ay, by) - r)), y1 = Math.min(B - 1, (int) Math.ceil(Math.max(ay, by) + r));
        float vx = bx - ax, vy = by - ay, vv = vx * vx + vy * vy;
        for (int y = y0; y <= y1; y++) for (int x = x0; x <= x1; x++) {
            float wx = x - ax, wy = y - ay;   // 与 PIL 一致：像素 (x,y) 以整数坐标为中心
            float t = vv > 0 ? Math.max(0, Math.min(1, (wx * vx + wy * vy) / vv)) : 0;
            float dx = wx - t * vx, dy = wy - t * vy;
            if (dx * dx + dy * dy <= r2) g[y * B + x] = true;
        }
    }
}
