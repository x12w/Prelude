package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * A small character model for pruning, before the Transformer gets its shortlist.
 * Histories stop at unknown characters. No per-query trie, strings or boxed keys.
 */
final class SentencePrior {
    private final char[] id = new char[0xa000 - 0x4e00];
    private final byte[] single;
    private final Rows pairs, triples;

    private static final class Rows {
        final int[] starts, values;
        final byte[] backoff;
        Rows(int rows, int size) {
            starts = new int[rows+2];
            backoff = new byte[rows+1];
            values = new int[size+1];
        }
        void header(DataInputStream data, int r) throws IOException {
            if (r==1) starts[1] = 1;
            int end = starts[r] + data.readUnsignedShort();
            if (end > values.length || r+2==starts.length && end!=values.length)
                throw new IOException("长句索引长度错误");
            starts[r+1] = end;
            backoff[r] = data.readByte();
        }
        void read(DataInputStream data, int maxId, Rows next) throws IOException {
            for (int r=1; r<backoff.length; r++) {
                int prev = 0;
                for (int i=starts[r]; i<starts[r+1]; i++) {
                    int ch = data.readUnsignedShort();
                    if (ch <= prev || ch > maxId) throw new IOException("长句索引字符顺序错误");
                    prev = ch;
                    values[i] = ch << 8 | data.readUnsignedByte();
                    if (next!=null) next.header(data, i);
                }
            }
        }
        int find(int row, int ch) {
            int l=starts[row], r=starts[row+1]-1;
            while (l <= r) {
                int m=(l+r)>>>1, c=values[m]>>>8;
                if (c < ch) l=m+1;
                else if (c > ch) r=m-1;
                else return m;
            }
            return 0;
        }
    }

    // Dense bigram rows occur at every step of the beam. Mark successors
    // in 64-bit blocks and recover the original trigram-row ID by rank.
    // The sorted rows stay authoritative for all other lookups.
    private static final class PairIndex {
        private static final int MIN = 32;
        private static final int CAP = 1 << 17; // At most 1.5 MiB for masks and offsets.
        private final int[] start;
        private final long[] bits;
        private final int[] base;
        PairIndex(Rows pairs, int count) {
            int blocks = (count + 63) >>> 6, size = 0;
            start = new int[count + 1];
            for (int i = 1; i <= count; i++) {
                if (pairs.starts[i+1] - pairs.starts[i] < MIN || size + blocks > CAP) {
                    start[i] = -1;
                } else {
                    start[i] = size;
                    size += blocks;
                }
            }
            bits = new long[size];
            base = new int[size];
            for (int i = 1; i <= count; i++) {
                if (start[i] < 0) continue;
                int pos = pairs.starts[i];
                for (int j = pos; j < pairs.starts[i+1]; j++) {
                    int ch = (pairs.values[j] >>> 8) - 1;
                    bits[start[i] + (ch >>> 6)] |= 1L << (ch & 63);
                }
                for (int j = start[i]; j < start[i] + blocks; j++) {
                    base[j] = pos;
                    pos += Long.bitCount(bits[j]);
                }
            }
        }
        int find(Rows rows, int row, int ch) {
            int at = start[row];
            if (at < 0) return rows.find(row, ch);
            int slot = at + ((ch - 1) >>> 6);
            long mask = bits[slot], bit = 1L << ((ch - 1) & 63);
            return (mask & bit) == 0 ? 0 : base[slot] + Long.bitCount(mask & (bit - 1));
        }
    }
    private final PairIndex bigrams;

    SentencePrior(InputStream input) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(input, 32768));
        if (in.readInt()!=0x57583031) throw new IOException("长句索引版本不兼容");
        int n=in.readInt(), n2=in.readInt(), n3=in.readInt();
        if (n<1 || n>8191 || n2<1 || n2>500000 || n3<1 || n3>800000)
            throw new IOException("长句索引规模错误");
        single = new byte[n+1];
        pairs = new Rows(n, n2);
        triples = new Rows(n2, n3);
        for (int i=1; i<=n; i++) {
            int ch = in.readUnsignedShort() - 0x4e00;
            if (ch<0 || ch>=id.length || id[ch]!=0) throw new IOException("长句字表错误");
            id[ch]=(char)i;
            single[i]=in.readByte();
            pairs.header(in, i);
        }
        pairs.read(in, n, triples);
        triples.read(in, n, null);
        bigrams = new PairIndex(pairs, n);
        if (in.read()!=-1) throw new IOException("长句索引尾部错误");
    }

    private int index(char c) {
        return c >= '一' && c <= '鿿' ? id[c-0x4e00] : 0;
    }

    // Top 13 bits are the final character, low 19 bits the matching pair (0 if absent).
    int advance(int history, String word) {
        int n=word.length();
        if (n==0) return history;
        int ch=index(word.charAt(n-1));
        int prev=n==1 ? history>>>19 : index(word.charAt(n-2));
        return ch<<19 | (prev==0 || ch==0 ? 0 : bigrams.find(pairs, prev, ch));
    }

    // Center the character cost around six nats. Unseen characters carry
    // no evidence and extremely rare ones cannot earn an unlimited boost.
    double frequencyOverlap(String text) {
        double total = 0;
        for (int i = 0; i < text.length(); i++) {
            int ch = index(text.charAt(i));
            if (ch != 0) total += 6. - Math.min(10., (single[ch] & 255) / 16.);
        }
        return total;
    }

    double score(int history, String word) {
        int last=history>>>19, pair=history & 0x7ffff, cost=0;
        for (int i=0; i<word.length(); i++) {
            int ch=index(word.charAt(i));
            if (ch==0) {
                cost += 208;
                last = pair = 0;
                continue;
            }
            int tri=pair==0 ? 0 : triples.find(pair, ch);
            int bi=last==0 || tri!=0 && i+1==word.length() ? 0 : bigrams.find(pairs, last, ch);
            if (tri!=0) cost+=triples.values[tri]&255;
            else {
                cost+=triples.backoff[pair]&255;
                if (bi!=0) cost+=pairs.values[bi]&255;
                else cost+=(pairs.backoff[last]&255)+(single[ch]&255);
            }
            pair=bi;
            last=ch;
        }
        return -cost/16.0;
    }
}
