package com.shurufa.ime;

import java.nio.LongBuffer;
import java.util.Collections;
import java.util.HashMap;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/** 小型 Transformer 重排（ONNX Runtime）。与 engine/src/neural.rs 的打分方式一致。 */
public final class Neural {
    private static final long PAD = 0, UNK = 1, BOS = 2;
    private static final float UNK_PENALTY = 8f;
    private final OrtEnvironment env;
    /** 最近一次推理失败的原因（null 表示正常） */
    public volatile String lastError = null;
    private final OrtSession session;
    private final HashMap<Character, Long> stoi = new HashMap<>();
    private final int ctx = 32;

    public Neural(byte[] model, String vocab) throws Exception {
        env = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions o = new OrtSession.SessionOptions();
        o.setIntraOpNumThreads(2);
        o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        session = env.createSession(model, o);
        String[] lines = vocab.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].length() == 1) stoi.put(lines[i].charAt(0), (long) i);
        }
    }

    private long[] ids(String s) {
        long[] out = new long[s.length()];
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) continue;
            Long id = stoi.get(c);
            out[n++] = id == null ? UNK : id;
        }
        return java.util.Arrays.copyOf(out, n);
    }

    /** 一次前向给一批候选打分：Σ log P(cand | context) */
    public synchronized float[] scoreBatch(String context, String[] cands) {
        long[] cx = ids(context);
        int b = cands.length;
        long[][] cs = new long[b][];
        int len = 2;
        for (int r = 0; r < b; r++) {
            cs[r] = ids(cands[r]);
            if (cs[r].length > ctx - 1) cs[r] = java.util.Arrays.copyOf(cs[r], ctx - 1);
            len = Math.max(len, 1 + Math.min(ctx - 1, cs[r].length + cx.length));
        }
        long[] rows = new long[b * len];
        int[][] spans = new int[b][2];
        for (int r = 0; r < b; r++) {
            int room = len - 1 - cs[r].length;
            int cxStart = Math.max(0, cx.length - room);
            int p = r * len;
            rows[p++] = BOS;
            for (int i = cxStart; i < cx.length; i++) rows[p++] = cx[i];
            int start = p - r * len;
            for (long t : cs[r]) rows[p++] = t;
            while (p < (r + 1) * len) rows[p++] = PAD;
            spans[r][0] = start;
            spans[r][1] = start + cs[r].length;
        }
        try (OnnxTensor in = OnnxTensor.createTensor(env, LongBuffer.wrap(rows), new long[]{b, len});
             OrtSession.Result res = session.run(Collections.singletonMap("ids", in))) {
            OnnxTensor t0 = (OnnxTensor) res.get(0);
            long[] shape = t0.getInfo().getShape();
            int v = (int) shape[2];
            java.nio.FloatBuffer lp = t0.getFloatBuffer(); // 直接读缓冲区，避免分配三维数组
            float[] out = new float[b];
            for (int r = 0; r < b; r++) {
                float s = 0;
                for (int p = spans[r][0]; p < spans[r][1]; p++) {
                    int t = (int) rows[r * len + p];
                    s += lp.get((r * len + (p - 1)) * v + t) - (t == UNK ? UNK_PENALTY : 0);
                }
                out[r] = s;
            }
            return out;
        } catch (Exception e) {
            lastError = e.toString();   // 推理失败时退回 n-gram 结果，原因留给界面显示
            return null;
        }
    }
}
