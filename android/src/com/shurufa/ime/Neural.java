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
    private final int vocabSize;
    private final int ctx = 32;

    public Neural(byte[] model, String vocab) throws Exception {
        String[] lines = vocab.replace("\r\n", "\n").split("\n", -1);
        vocabSize = lines.length - (lines[lines.length - 1].isEmpty() ? 1 : 0);
        if (vocabSize <= 3 || !"<pad>".equals(lines[0]) || !"<unk>".equals(lines[1]) || !"<bos>".equals(lines[2]))
            throw new IllegalArgumentException("重排模型字表缺少保留标记");
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (int i = 3; i < vocabSize; i++) {
            String token = lines[i];
            if (token.codePointCount(0, token.length()) != 1 || !seen.add(token))
                throw new IllegalArgumentException("重排模型字表存在无效项");
            if (token.length() == 1) stoi.put(token.charAt(0), (long) i);
        }
        env = OrtEnvironment.getEnvironment();
        try (OrtSession.SessionOptions o = new OrtSession.SessionOptions()) {
            o.setIntraOpNumThreads(2);
            o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            session = env.createSession(model, o);
        }
    }

    /** 同时核对批大小、序列长度和字表维数，防止字表索引落入下一个时间步。 */
    private int outputSize(OnnxTensor tensor, int batch, int length) {
        long[] shape = tensor.getInfo().getShape();
        if (shape.length != 3 || shape[0] != batch || shape[1] != length || shape[2] != vocabSize)
            throw new IllegalStateException("重排模型输出与字表不匹配");
        return vocabSize;
    }

    synchronized void close() {
        try { session.close(); } catch (Exception ignored) { }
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
    public float[] scoreBatch(String context, String[] cands) {
        return scoreBatch(context, cands, null);
    }

    /** 仅给非完整输入保留本批次首字和末字的条件分数，避免再次运行模型。 */
    static final class BoundaryScores {
        final float[] first, last;
        final int contextChars;
        BoundaryScores(int count, int contextChars) {
            first = new float[count];
            last = new float[count];
            this.contextChars = contextChars;
        }
    }

    private static boolean samePrefix(long[] rows, int a, int b, int count) {
        for (int i=0; i<count; i++) if (rows[a+i]!=rows[b+i]) return false;
        return true;
    }

    synchronized float[] scoreBatch(String context, String[] cands, BoundaryScores ends) {
        int b=cands.length;
        float[] out=new float[b];
        if (b==0) return out;
        long[] cx=ids(context);
        long[][] cs=new long[b][];
        int longest=0;
        for (int r=0; r<b; r++) {
            cs[r]=ids(cands[r]);
            longest=Math.max(longest,cs[r].length);
        }
        if (longest==0) return out;
        int len=Math.max(2,1+Math.min(ctx-1,longest+cx.length));
        int[] row=new int[b], start=new int[b], end=new int[b];
        long[] rows=new long[b*len];
        // The first 31 tokens use the original batch. A longer path advances
        // 16 tokens per pass, retaining the previous 15–30 as context. Overlap
        // is never added to the score twice. Short paths leave the batch.
        for (int from=0; from<longest; ) {
            int limit=from==0 ? ctx-1 : from+ctx/2;
            int unique=0;
            for (int r=0; r<b; r++) {
                if (cs[r].length<=from) continue;
                end[r]=Math.min(limit,cs[r].length);
                int offset=unique*len, p=offset;
                rows[p++]=BOS;
                int first=Math.max(0,end[r]-(len-1));
                int room=len-1-end[r]+first;
                for (int i=Math.max(0,cx.length-room); i<cx.length; i++) rows[p++]=cx[i];
                start[r]=p-offset+from-first;
                for (int i=first; i<end[r]; i++) rows[p++]=cs[r][i];
                int used=p-offset;
                // The causal decoder never reads the final input token for
                // these scores, so variants of just that token share a row.
                row[r]=unique;
                for (int j=0; j<r; j++) {
                    if (cs[j].length>from && start[j]==start[r] && end[j]==end[r]
                            && samePrefix(rows,row[j]*len,offset,used-1)) {
                        row[r]=row[j];
                        break;
                    }
                }
                if (row[r]==unique) {
                    java.util.Arrays.fill(rows,p,offset+len,PAD);
                    unique++;
                }
            }
            try (OnnxTensor in=OnnxTensor.createTensor(env,LongBuffer.wrap(rows,0,unique*len),new long[]{unique,len});
                 OrtSession.Result res=session.run(Collections.singletonMap("ids",in))) {
                OnnxTensor t0=(OnnxTensor)res.get(0);
                int v=outputSize(t0,unique,len);
                java.nio.FloatBuffer lp=t0.getFloatBuffer();
                for (int r=0; r<b; r++) {
                    if (cs[r].length<=from) continue;
                    int offset=row[r]*len+start[r]-1;
                    for (int k=from; k<end[r]; k++) {
                        int t=(int)cs[r][k];
                        float value=lp.get((offset+k-from)*v+t)-(t==UNK ? UNK_PENALTY : 0);
                        if (ends!=null) {
                            if (k==0) ends.first[r]=value;
                            if (k+1==cs[r].length) ends.last[r]=value;
                        }
                        out[r]+=value;
                    }
                    if (!Float.isFinite(out[r])) throw new IllegalStateException("重排分数无效");
                }
            } catch (Exception e) {
                lastError=e.toString();
                return null;
            }
            from=limit;
        }
        return out;
    }

    /**
     * 上文之后"下一个字"的对数概率（整张词表，一次前向）。手写重排和下一字预测都用它，
     * 比对 30 个单字候选调用 scoreBatch（30 行前向）快一个数量级。失败返回 null。
     */
    public synchronized float[] nextLogProbs(String context) {
        long[] cx = ids(context);
        int n = Math.min(cx.length, ctx - 1);
        long[] row = new long[n + 1];
        row[0] = BOS;
        System.arraycopy(cx, cx.length - n, row, 1, n);
        try (OnnxTensor in = OnnxTensor.createTensor(env, LongBuffer.wrap(row), new long[]{1, row.length});
             OrtSession.Result res = session.run(Collections.singletonMap("ids", in))) {
            OnnxTensor t0 = (OnnxTensor) res.get(0);
            int v = outputSize(t0, 1, row.length);
            java.nio.FloatBuffer lp = t0.getFloatBuffer();
            float[] out = new float[v];
            lp.position(n * v);
            lp.get(out);
            for (float score : out) if (!Float.isFinite(score)) throw new IllegalStateException("下一字分数无效");
            return out;
        } catch (Exception e) {
            lastError = String.valueOf(e);
            return null;
        }
    }

    /** 从 nextLogProbs 的结果里取某个字的分数；词表外的字按 UNK 再扣 UNK_PENALTY */
    public float charLogProb(float[] next, String ch) {
        Long id = ch.length() == 1 ? stoi.get(ch.charAt(0)) : null;
        return id == null ? next[(int) UNK] - UNK_PENALTY : next[id.intValue()];
    }

    /** 下一字预测：词表里概率最高的 k 个字（跳过 pad/unk/bos 和非汉字） */
    public java.util.List<String> topNext(float[] next, int k) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        if (itos == null) { itos = new char[next.length]; for (java.util.Map.Entry<Character, Long> e : stoi.entrySet()) if (e.getValue() < itos.length) itos[e.getValue().intValue()] = e.getKey(); }
        if (k <= 0 || next.length == 0) return out;
        int[] best = new int[Math.min(k, next.length)];
        int n = 0;
        for (int i = (int) BOS + 1; i < next.length && i < itos.length; i++) {
            if (itos[i] < 0x4e00 || itos[i] > 0x9fff || Float.isNaN(next[i]) || Float.isInfinite(next[i])) continue;
            if (n == best.length && next[i] <= next[best[n-1]]) continue;
            int at = Math.min(n, best.length-1);
            while (at > 0 && next[i] > next[best[at-1]]) {
                best[at] = best[at-1];
                at--;
            }
            best[at] = i;
            n = Math.min(best.length, n+1);
        }
        for (int i = 0; i < n; i++) out.add(String.valueOf(itos[best[i]]));
        return out;
    }
    private char[] itos;
}
