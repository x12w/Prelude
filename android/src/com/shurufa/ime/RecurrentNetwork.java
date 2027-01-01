package com.shurufa.ime;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.Arrays;

/**
 * Fixed single-layer GRU exported by training/daily/recurrent.py. All dimensions
 * are bound to the asset kind before allocation. No operator graph or executable
 * metadata. Inputs are 0 for the start and 1 for an unknown word or key separator.
 */
final class RecurrentNetwork {
    static final int MAGIC = 0x504c4731;  // PLG1
    final int size, window;
    private final int dim, hidden;
    private final boolean keys;
    private final float[] embedding, input, state, inputBias, stateBias;
    private final float[] projection, projectionBias, norm, shift, bias;
    private final float[] h, gates, recurrent, projected, keyInputs;

    RecurrentNetwork(DataInputStream in, int expectedSize, int expectedDim,
                     int expectedHidden, int expectedWindow, boolean keys) throws IOException {
        this.keys = keys;
        size = in.readInt();
        dim = in.readInt();
        hidden = in.readInt();
        window = in.readInt();
        boolean longChinese = !keys && size == 16384 && expectedWindow == 32 && window == 64;
        if (size != expectedSize || dim != expectedDim || hidden != expectedHidden
                || (window != expectedWindow && !longChinese) || in.readInt() != (keys ? 1 : 0))
            throw new IOException("PLG1 shape");
        embedding = matrix(in, size, dim);
        input = matrix(in, 3 * hidden, dim);
        state = matrix(in, 3 * hidden, hidden);
        inputBias = vector(in, 3 * hidden);
        stateBias = vector(in, 3 * hidden);
        int outputs = keys ? size - 2 : dim;
        projection = matrix(in, outputs, hidden);
        projectionBias = vector(in, outputs);
        norm = keys ? null : vector(in, dim);
        shift = keys ? null : vector(in, dim);
        bias = keys ? null : vector(in, size - 2);
        if (in.read() != -1) throw new IOException("PLG1 trailing data");
        h = new float[hidden];
        gates = new float[3 * hidden];
        recurrent = new float[3 * hidden];
        projected = new float[outputs];
        // For keys the entire input alphabet is tiny. Precompute W_ih x + b_ih.
        keyInputs = keys ? new float[size * gates.length] : null;
        if (keys) for (int id = 0; id < size; id++)
            linear(embedding, id * dim, input, 0, dim, inputBias, keyInputs, id * gates.length);
    }

    static float[] vector(DataInputStream in, int count) throws IOException {
        float[] v = new float[count];
        for (int i = 0; i < count; i++) {
            v[i] = in.readFloat();
            if (!(Math.abs(v[i]) < 64)) throw new IOException("invalid model parameter");
        }
        return v;
    }

    static float[] matrix(DataInputStream in, int rows, int cols) throws IOException {
        float[] scale = vector(in, rows);
        float[] values = new float[rows * cols];
        byte[] bytes = new byte[cols];
        int p = 0;
        for (float s : scale) {
            if (!(s > 0 && s < .25f)) throw new IOException("invalid model scale");
            in.readFully(bytes);
            for (byte value : bytes) values[p++] = value * s;
        }
        return values;
    }

    // All fixed inner dimensions are multiples of four. Independent partial sums
    // shorten the dependency chain on the vocabulary projection.
    static void linear(float[] x, int from, float[] w, int p, int d,
                               float[] b, float[] out, int start) {
        for (float bias : b) {
            float a = 0, c = 0, e = 0, f = 0;
            for (int i = from, end = from + d; i < end; i += 4, p += 4) {
                a += x[i] * w[p];
                c += x[i+1] * w[p+1];
                e += x[i+2] * w[p+2];
                f += x[i+3] * w[p+3];
            }
            out[start++] = bias + (a + c) + (e + f);
        }
    }

    private void step(int id) {
        if (id < 0 || id >= size) id = 1;
        if (keys) System.arraycopy(keyInputs, id * gates.length, gates, 0, gates.length);
        else linear(embedding, id * dim, input, 0, dim, inputBias, gates, 0);
        linear(h, 0, state, 0, hidden, stateBias, recurrent, 0);
        update(h, gates, recurrent);
    }

    static void update(float[] h, float[] gates, float[] recurrent) {
        int hidden = h.length;
        // PyTorch GRU order is reset/update/new. Reset applies after the recurrent affine map.
        for (int i = 0; i < hidden; i++) {
            int j = i + hidden, k = j + hidden;
            double r = 1 / (1 + Math.exp(-gates[i] - recurrent[i]));
            double z = 1 / (1 + Math.exp(-gates[j] - recurrent[j]));
            double n = Math.tanh(gates[k] + r * recurrent[k]);
            h[i] = (float) (n + z * (h[i] - n));
        }
    }

    synchronized void clear() {
        Arrays.fill(h,0);
        Arrays.fill(gates,0);
        Arrays.fill(recurrent,0);
        Arrays.fill(projected,0);
    }

    synchronized float[] next(int[] history) {
        Arrays.fill(h, 0);
        int start = Math.max(0, history.length - window);
        // A supplied BOS anywhere in the window also discards everything before it.
        for (int i = history.length - 1; i >= start; i--) {
            if (history[i] == 0) { start = i + 1; break; }
        }
        step(0);
        for (int i = start; i < history.length; i++) step(history[i]);
        linear(h, 0, projection, 0, hidden, projectionBias, projected, 0);
        float[] p = new float[size - 2];
        if (keys) System.arraycopy(projected, 0, p, 0, p.length);
        else {
            double mean = 0, sum = 0;
            for (float v : projected) mean += v;
            mean /= dim;
            for (float v : projected) sum += (v - mean) * (v - mean);
            double inv = 1 / Math.sqrt(sum / dim + 1e-5);
            for (int i = 0; i < dim; i++)
                projected[i] = (float) ((projected[i] - mean) * inv * norm[i] + shift[i]);
            linear(projected, 0, embedding, 2 * dim, dim, bias, p, 0);
        }
        float max = -Float.MAX_VALUE;
        for (float v : p) max = Math.max(v, max);
        double total = 0;
        for (int i = 0; i < p.length; i++) total += p[i] = (float) Math.exp(p[i] - max);
        for (int i = 0; i < p.length; i++) p[i] /= total;
        return p;
    }
}
