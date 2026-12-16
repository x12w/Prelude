package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.Arrays;

/** Fixed readers for PLT1, PLG1 and PLT2. Downloaded packs contain tensors only. */
final class LanguageNetwork {
    final int size, window;
    private final RecurrentNetwork recurrent;
    private final DailyCompact compact;
    private final LanguageTransformer legacy;

    LanguageNetwork(byte[] weights, int classes, boolean keys) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(weights));
        int format=in.readInt();
        if (format==DailyCompact.MAGIC) {
            if (keys || classes<8190) throw new IOException("PLT2 classes");
            compact=new DailyCompact(in);
            recurrent=null;
            legacy=null;
            size=DailyCompact.SIZE;
            window=DailyCompact.WINDOW;
        } else if (format==RecurrentNetwork.MAGIC) {
            compact=null;
            if (keys ? classes < 2 || classes > 64 : classes < 8190)
                throw new IOException("PLG1 classes");
            recurrent = keys ? new RecurrentNetwork(in, classes + 2, 32, 112, 24, true)
                             : new RecurrentNetwork(in, 8192, 96, 160, 16, false);
            legacy = null;
            size = recurrent.size;
            window = recurrent.window;
        } else {
            compact=null;
            legacy = new LanguageTransformer(weights, classes, keys);
            recurrent = null;
            size = legacy.size;
            window = legacy.window;
        }
    }

    boolean compact() { return compact!=null; }

    float[] next(int[] ids) {
        if (compact!=null) return compact.next(ids);
        return recurrent != null ? recurrent.next(ids) : legacy.next(ids);
    }

    void clear() {
        if (compact!=null) compact.clear();
        else if (recurrent!=null) recurrent.clear();
        else legacy.clear();
    }
}

/**
 * Inference for learn.py. A PLT1 file contains signed 16-bit tensor values only.
 * Shape, operators, memory limits and the last-position causal query are fixed here.
 * Instances belong to the language worker. The returned probabilities never alias scratch space.
 */
final class LanguageTransformer {
    private static final int HEADS = 4;
    final int size, width, window;
    private final float[] embed, position, x, q, k, v, alpha, context, y, z, ff;
    private final Layer query, key, value, out, norm, hidden, back, last, head;

    LanguageTransformer(byte[] weights, int classes, boolean keys) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(weights));
        if (in.readInt() != 0x504c5431) throw new IOException("PLT1");
        size = in.readInt();
        width = in.readInt();
        window = in.readInt();
        if (size < 4 || size > (keys ? 66 : 4096) || (keys ? size != classes + 2 : size > classes + 2)
                || width != (keys ? 32 : 48) || window != (keys ? 16 : 8) || in.readInt() != HEADS)
            throw new IOException("PLT1 shape");
        int d = width, n = window * d;
        embed = tensor(in, size * d);
        position = tensor(in, n);
        query = new Layer(in, d, d);
        key = new Layer(in, d, d);
        value = new Layer(in, d, d);
        out = new Layer(in, d, d);
        norm = new Layer(in, 1, d);
        hidden = new Layer(in, d, 2*d);
        back = new Layer(in, 2*d, d);
        last = new Layer(in, 1, d);
        head = new Layer(in, d, size-2);
        if (in.read() != -1) throw new IOException("PLT1 trailing bytes");
        x = new float[n]; q = new float[d]; k = new float[n]; v = new float[n];
        alpha = new float[window]; context = new float[d]; y = new float[d];
        z = new float[d]; ff = new float[2*d];
    }

    void clear() {
        for (float[] scratch : new float[][]{x,q,k,v,alpha,context,y,z,ff}) Arrays.fill(scratch,0);
    }

    private static float[] tensor(DataInputStream in, int n) throws IOException {
        float scale = in.readFloat();
        if (!(scale > 0 && scale < .002f)) throw new IOException("PLT1 scale");
        float[] a = new float[n];
        for (int i = 0; i < n; i++) a[i] = scale * in.readShort();
        return a;
    }

    private static final class Layer {
        final float[] w, bias;
        final int n;
        Layer(DataInputStream in, int inputs, int outputs) throws IOException {
            n = inputs;
            w = tensor(in, n * outputs);
            bias = tensor(in, outputs);
        }
        void linear(float[] from, int start, float[] to, int offset) {
            int p = 0;
            for (int i = 0; i < bias.length; i++) {
                float sum = bias[i];
                for (int j = 0; j < n; j++) sum += w[p++] * from[start+j];
                to[offset+i] = sum;
            }
        }
        void normalize(float[] a) {
            float mean = 0, squared = 0;
            for (float x : a) mean += x;
            mean /= a.length;
            for (float x : a) squared += (x-mean) * (x-mean);
            float inv = (float) (1 / Math.sqrt(squared/a.length + 1e-5));
            for (int i = 0; i < a.length; i++) a[i] = (a[i]-mean) * inv * w[i] + bias[i];
        }
    }

    private static void softmax(float[] arr) {
        float max = -Float.MAX_VALUE;
        double sum = 0;
        for (float f : arr) if (f > max) max = f;
        for (int i = 0; i < arr.length; i++) sum += arr[i] = (float) Math.exp(arr[i] - max);
        for (int i = 0; i < arr.length; i++) arr[i] /= sum;
    }

    // id=0 is left padding, id=1 is a word boundary (key net) or OOV (word net).
    synchronized float[] next(int[] ids) {
        int end = (window-1)*width;
        for (int t = 0; t < window; t++) {
            int index = ids.length-window+t, token = index < 0 ? 0 : ids[index];
            if (token < 0 || token >= size) token = 1;
            int off = t*width;
            for (int j = 0; j < width; j++) x[off+j] = embed[token*width+j] + position[off+j];
            key.linear(x, off, k, off);
            value.linear(x, off, v, off);
        }
        query.linear(x, end, q, 0);
        Arrays.fill(context, 0);
        int group = width / HEADS;
        float scale = (float) (1 / Math.sqrt(group));
        for (int h = 0; h < width; h += group) {
            for (int t = 0; t < window; t++) {
                float s = 0;
                for (int j = h; j < h+group; j++) s += q[j]*k[t*width+j];
                alpha[t] = s * scale;
            }
            softmax(alpha);
            for (int t = 0; t < window; t++) {
                for (int j = h; j < h+group; j++) context[j] += alpha[t]*v[t*width+j];
            }
        }
        out.linear(context, 0, y, 0);
        for (int i = 0; i < width; i++) y[i] += x[end+i];
        norm.normalize(y);
        hidden.linear(y, 0, ff, 0);
        for (int i = 0; i < ff.length; i++) if (ff[i] < 0) ff[i] = 0;
        back.linear(ff, 0, z, 0);
        for (int i = 0; i < width; i++) z[i] += y[i];
        last.normalize(z);
        float[] p = new float[size-2];
        head.linear(z, 0, p, 0);
        softmax(p);
        return p;
    }
}
