package com.shurufa.ime;

import static com.shurufa.ime.BundledData.MAX_FILE;
import static com.shurufa.ime.BundledData.check;
import static com.shurufa.ime.BundledData.take;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.Arrays;

/**
 * A raw LZMA1 stream, as written by Python's standard lzma module. The
 * output array is the dictionary, and its length is already known.
 * Bad distances and truncated input surface as index errors in BundledData.
 */
final class BundledLzma {
    private final byte[] in, out;
    private final int lc, literalMask, positionMask;
    private final short[] literal;
    private final short[] match = probs(12 << 4), rep = probs(12), rep0 = probs(12);
    private final short[] rep0Long = probs(12 << 4), rep1 = probs(12), rep2 = probs(12);
    private final short[] slots = probs(4 << 6), special = probs(128), align = probs(16);
    private final Lengths matchLengths = new Lengths(), repLengths = new Lengths();
    private int pos, range = -1, code;

    private final class Lengths {
        final short[] choice = probs(2), low = probs(16 << 3), middle = probs(16 << 3), high = probs(256);
        int next(int position) throws IOException {
            if (bit(choice, 0) == 0) return 2 + tree(low, position << 3, 3);
            if (bit(choice, 1) == 0) return 10 + tree(middle, position << 3, 3);
            return 18 + tree(high, 0, 8);
        }
    }

    BundledLzma(DataInputStream source, byte[] out) throws IOException {
        this.out = out;
        int properties = source.readUnsignedByte();
        check(properties < 9 * 5 * 5);
        lc = properties % 9;
        int lp = properties / 9 % 5;
        check(lc + lp <= 4);
        literalMask = (1 << lp) - 1;
        positionMask = (1 << properties / 45) - 1;
        literal = probs(0x300 << (lc + lp));
        in = take(source, MAX_FILE);
        check(in.length >= 5 && in[0] == 0);
        for (pos = 1; pos < 5;) code = code << 8 | (in[pos++] & 255);
    }

    private static short[] probs(int n) {
        short[] p = new short[n];
        Arrays.fill(p, (short)1024);
        return p;
    }

    private void normalize() {
        if ((range & 0xff000000) == 0) {
            range <<= 8;
            code = code << 8 | (in[pos++] & 255);
        }
    }

    private int bit(short[] p, int i) {
        int bound = (range >>> 11) * p[i], b;
        // Both sides are unsigned.
        if (code + Integer.MIN_VALUE < bound + Integer.MIN_VALUE) {
            range = bound;
            p[i] += (2048 - p[i]) >> 5;
            b = 0;
        } else {
            range -= bound;
            code -= bound;
            p[i] -= p[i] >> 5;
            b = 1;
        }
        normalize();
        return b;
    }

    private int tree(short[] p, int base, int bits) {
        int m = 1;
        for (int i = 0; i < bits; i++) m = m << 1 | bit(p, base + m);
        return m - (1 << bits);
    }

    private int reverse(short[] p, int base, int bits) {
        int m = 1, value = 0;
        for (int i = 0; i < bits; i++) {
            int b = bit(p, base + m);
            m = m << 1 | b;
            value |= b << i;
        }
        return value;
    }

    private int distance(int length) {
        int slot = tree(slots, Math.min(length - 2, 3) << 6, 6);
        if (slot < 4) return slot;
        int bits = (slot >> 1) - 1, value = (2 | slot & 1) << bits;
        if (slot < 14) return value + reverse(special, value - slot, bits);
        int direct = 0;
        for (int i = bits - 4; i > 0; i--) {
            range >>>= 1;
            int b = code + Integer.MIN_VALUE >= range + Integer.MIN_VALUE ? 1 : 0;
            if (b != 0) code -= range;
            direct = direct << 1 | b;
            normalize();
        }
        return value + (direct << 4) + reverse(align, 0, 4);
    }

    void decode() throws IOException {
        int at = 0, state = 0, d0 = 0, d1 = 0, d2 = 0, d3 = 0;
        while (true) {
            // The encoder closes the stream with an end marker.
            int position = at & positionMask;
            if (bit(match, (state << 4) + position) == 0) {
                int previous = at == 0 ? 0 : out[at-1] & 255;
                int base = 0x300 * (((at & literalMask) << lc) + (previous >> (8 - lc)));
                int m = 1;
                if (state >= 7) {
                    int guess = out[at - d0 - 1] & 255;
                    while (m < 256) {
                        int expected = guess >> 7 & 1;
                        guess <<= 1;
                        int b = bit(literal, base + ((1 + expected) << 8) + m);
                        m = m << 1 | b;
                        if (b != expected) break;
                    }
                }
                while (m < 256) m = m << 1 | bit(literal, base + m);
                out[at++] = (byte)m;
                state = state < 4 ? 0 : state < 10 ? state - 3 : state - 6;
                continue;
            }
            int length;
            if (bit(rep, state) == 0) {
                d3 = d2; d2 = d1; d1 = d0;
                length = matchLengths.next(position);
                d0 = distance(length);
                state = state < 7 ? 7 : 10;
                if (d0 == -1) break;
            } else {
                if (bit(rep0, state) == 0) {
                    if (bit(rep0Long, (state << 4) + position) == 0) {
                        state = state < 7 ? 9 : 11;
                        out[at] = out[at - d0 - 1];
                        at++;
                        continue;
                    }
                } else {
                    int d;
                    if (bit(rep1, state) == 0) d = d1;
                    else {
                        if (bit(rep2, state) == 0) d = d2;
                        else { d = d3; d3 = d2; }
                        d2 = d1;
                    }
                    d1 = d0;
                    d0 = d;
                }
                length = repLengths.next(position);
                state = state < 7 ? 8 : 11;
            }
            check(d0 >= 0 && d0 < at && length <= out.length - at);
            for (int end = at + length; at < end; at++) out[at] = out[at - d0 - 1];
        }
        check(at == out.length && pos == in.length && code == 0);
    }
}
