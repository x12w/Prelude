package com.shurufa.ime;

import static com.shurufa.ime.BundledData.MAX_FILE;
import static com.shurufa.ime.BundledData.check;
import static com.shurufa.ime.BundledData.take;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/** Bodies of PBA1 types 1 to 5. Each call fills the whole output array.
 * BundledData checks the length limit, trailing input and checksum. */
final class BundledCodecs {
    private static final int BASE = 1 << 23;

    private BundledCodecs() {}

    private static int u16(byte[] a, int i) {
        return (a[i] & 255) << 8 | (a[i+1] & 255);
    }

    private static int little32(byte[] a, int i) {
        return (a[i] & 255) | (a[i+1] & 255) << 8 | (a[i+2] & 255) << 16 | a[i+3] << 24;
    }

    private static byte[] header(DataInputStream in) throws IOException {
        int n = in.readInt();
        check(n > 0 && n <= 256 * 1024);
        byte[] out = new byte[n];
        byte[] compressed = take(in, 300 * 1024);
        Inflater decoder = new Inflater();
        try {
            decoder.setInput(compressed);
            check(decoder.inflate(out) == n && decoder.finished() && decoder.getRemaining() == 0);
        } catch (DataFormatException e) {
            throw new IOException("bad bundled asset header", e);
        } finally {
            decoder.end();
        }
        return out;
    }

    /** One integer column, encoded as a byte rANS stream, with a static
     * probability table. The state stays positive and below 2^31. */
    private static final class Column {
        private final int bits, mask;
        private final char[] lookup;
        private final int[] offset, frequency;
        private final byte[] bytes;
        private int state, pos;

        Column(DataInputStream in) throws IOException {
            bits = in.readUnsignedByte();
            check(bits == 0 || bits >= 10 && bits <= 16);
            mask = (1 << bits) - 1;
            if (bits == 0) {
                lookup = new char[0];
                frequency = offset = new int[0];
                bytes = new byte[0];
                state = BASE;
                return;
            }
            byte[] raw = header(in);
            check((raw.length & 1) == 0 && raw.length <= 131072);
            lookup = new char[mask + 1];
            offset = new int[raw.length / 2];
            frequency = new int[offset.length];
            int end = 0;
            for (int i = 0; i < offset.length; i++) {
                offset[i] = end;
                int n = frequency[i] = u16(raw, i * 2);
                check(end + n <= lookup.length);
                if (n != 0) Arrays.fill(lookup, end, end+n, (char)i);
                end += n;
            }
            check(end == lookup.length);
            state = in.readInt();
            check(state >= BASE);
            bytes = take(in, 4 << 20);
        }

        int next() {
            int slot = state & mask;
            int id = lookup[slot];
            int x = (state >>> bits) * frequency[id] + slot - offset[id];
            while (x < BASE) x = (x << 8) | (bytes[pos++] & 255);
            state = x;
            return id;
        }

        void finish() throws IOException {
            check(pos == bytes.length && state == BASE);
        }
    }

    private static void finish(Column... columns) throws IOException {
        for (Column c : columns) c.finish();
    }

    static void dictionary(DataInputStream in, byte[] out, boolean rare) throws IOException {
        byte[] table = header(in);
        int n = u16(table, 0), p = 2;
        check(n > 0 && n <= 1024);
        int[] sound = new int[n], base = new int[n];
        for (int i = 0; i < n; i++) {
            sound[i] = p;
            p += 1 + (table[p] & 255);
        }
        for (int i = 0; i < n; i++) {
            base[i] = p + 2;
            p += 2 + 3 * u16(table, p);
        }
        check(p == table.length);
        int rows = in.readInt();
        check(rows > 0 && rows <= out.length / 6);
        Column lengths = new Column(in), common = new Column(in), counts = new Column(in);
        Column lead = new Column(in), tail = new Column(in);
        Column first = new Column(in), others = new Column(in);
        Column low = new Column(in), high = new Column(in);
        int[] ids = new int[256];
        int prev = 0, at = 0;
        for (int i = 0; i < rows; i++) {
            int len = lengths.next(), shared = rare ? common.next() : 0;
            check(len > 0 && shared <= len && shared <= prev);
            int j = shared;
            if (rare && j < len) {
                ids[j] = lead.next() + (j < prev ? ids[j] : 0);
                j++;
            }
            for (; j < len; j++) ids[j] = tail.next();
            prev = len;
            int forms = rare ? counts.next() : 1;
            check(forms > 0);
            // Rare words use "pinyin TAB forms". Regular rows put the
            // word first and append a decimal usage count.
            for (int part = 0; part < 2; part++) {
                if (part == 1) out[at++] = '\t';
                if ((part == 0) == rare) {
                    for (int k = 0; k < len; k++) {
                        if (k != 0) out[at++] = ' ';
                        int from = sound[ids[k]], bytes = table[from] & 255;
                        System.arraycopy(table, from + 1, out, at, bytes);
                        at += bytes;
                    }
                } else {
                    for (int f = 0; f < forms; f++) {
                        if (f != 0) out[at++] = ' ';
                        Column c = f == 0 ? first : others;
                        for (int k = 0; k < len; k++) {
                            int from = base[ids[k]] + 3 * c.next();
                            out[at++] = table[from];
                            out[at++] = table[from+1];
                            out[at++] = table[from+2];
                        }
                    }
                }
            }
            if (!rare) {
                out[at++] = '\t';
                int x = (high.next() << 8) + low.next();
                int start = at;
                do {
                    out[at++] = (byte)('0' + x % 10);
                    x /= 10;
                } while (x > 0);
                for (int l = start, r = at - 1; l < r; l++, r--) {
                    byte tmp = out[l];
                    out[l] = out[r];
                    out[r] = tmp;
                }
            }
            out[at++] = '\n';
        }
        check(at == out.length);
        finish(lengths, common, counts, lead, tail, first, others, low, high);
    }

    static void handwriting(DataInputStream in, byte[] out) throws IOException {
        byte[] header = header(in);
        Column ids = new Column(in), high = new Column(in);
        int at = 12 + 4 * little32(header, 4);
        int rows = little32(header, at-4);
        System.arraycopy(header, 0, out, 0, at);
        // The low mantissa bytes are nearly uniform, so they remain literal.
        byte[] buffer = new byte[32768];
        int pos = 0, limit = 0;
        int from = at;
        for (int row = 0; row < rows; row++) {
            int size = (header[from] & 255) + 9;
            System.arraycopy(header, from, out, at, size);
            from += size;
            at += size;
            int count = little32(header, from-4);
            check(count >= 0 && count <= (out.length-at)/4);
            int id = 0;
            for (int i = 0; i < count; i++) {
                id += ids.next();
                out[at++] = (byte)id;
                out[at++] = (byte)(id >> 8);
            }
            for (int i = 0; i < count; i++) {
                if (pos == limit) {
                    limit = in.read(buffer);
                    check(limit > 0);
                    pos = 0;
                }
                out[at++] = buffer[pos++];
                out[at++] = (byte)high.next();
            }
        }
        check(from == header.length && at == out.length && pos == limit);
        finish(ids, high);
    }

    // Entries are stored alphabetically by character rank inside the APK.
    // Recreate the original T9 hash buckets and their exact order. Only the
    // original 14-bit reading IDs take part in ties, not later annotations.
    private static int priority(int tag, int weight) {
        return (weight << 8) | (tag & ((tag & 15) == 2 ? 48 : 240));
    }

    private static boolean before(int tag, int weight, int[] ids, byte[] out, int pos) {
        int other = out[pos] & 255;
        int diff = priority(tag, weight) - priority(other, out[pos+1] & 255);
        if (diff != 0) return diff > 0;
        int len = Math.min(tag & 15, other & 15);
        for (int i = 0; i < len; i++) {
            diff = ids[i] - (u16(out, pos + 2 + 2*i) & 16383);
            if (diff != 0) return diff < 0;
        }
        return (tag & 15) < (other & 15);
    }

    static void exact(DataInputStream in, byte[] out) throws IOException {
        byte[] h = header(in);
        int sounds = u16(h, 12), pairs = u16(h, 14);
        check(sounds > 0 && sounds <= 512 && pairs > 0 && pairs <= 16384);
        int[] factor = new int[sounds], value = new int[sounds];
        int at = 18 + u16(h, 16) * 16;
        String digits = "22233344455566677778889999";
        for (int i = 0; i < sounds; i++) {
            int n = h[at++] & 255, hash = 0, scale = 1;
            for (int k = 0; k < n; k++) {
                hash = hash * 31 + digits.charAt(h[at++] - 'a');
                scale *= 31;
            }
            factor[i] = scale;
            value[i] = hash;
        }
        int[] syllable = new int[pairs], code = new int[pairs];
        for (int i = 0; i < pairs; i++, at += 4) syllable[i] = u16(h, at+2);
        check(h.length == at + pairs * 2);
        System.arraycopy(h, 0, out, 0, at);
        for (int i = 0; i < pairs; i++) code[i] = u16(h, at + 2*i);

        int words = in.readInt();
        check(words >= 0 && words <= out.length / 6);
        Column sizes = new Column(in);
        int start = at + 4 * 65537, end = start;
        int[] offsets = new int[65537];
        for (int i = 0; i <= 65536; i++) {
            int rel = end - start;
            offsets[i] = end;
            out[at++] = (byte)(rel >>> 24);
            out[at++] = (byte)(rel >>> 16);
            out[at++] = (byte)(rel >>> 8);
            out[at++] = (byte)rel;
            if (i < 65536) {
                int size = 2 * sizes.next();
                check(size <= 4096);
                end += size;
            }
        }
        sizes.finish();
        check(end == out.length);
        int[] cursor = offsets.clone();
        Column layout = new Column(in), first = new Column(in), delta = new Column(in);
        Column rest = new Column(in), scores = new Column(in), extra = new Column(in);
        int[] ids = new int[8], ranks = new int[8], hash = new int[9];
        int prev = 0;
        for (int i = 0; i < words; i++) {
            int kind = layout.next(), prefix = kind & 7, n = 2 + (kind >> 3);
            check(n <= 8 && prefix < n && prefix <= prev);
            ranks[prefix] = prefix == prev ? first.next() : ranks[prefix] + 1 + delta.next();
            for (int j = prefix + 1; j < n; j++) ranks[j] = rest.next();
            for (int j = prefix; j < n; j++) {
                int id = ids[j] = code[ranks[j]];
                int s = syllable[id];
                hash[j+1] = hash[j] * factor[s] + value[s];
            }
            prev = n;
            int bucket = (hash[n] * 0x9e3779b9) >>> 16;
            int pos = offsets[bucket], limit = cursor[bucket];
            int len = 2 + n * 2, score = scores.next();
            int tag = n | ((score & 15) << 4), weight = score >>> 4;
            int annotation = extra.next();
            check(limit + len <= offsets[bucket+1]);
            while (pos < limit && !before(tag, weight, ids, out, pos)) {
                pos += 2 + (out[pos] & 15) * 2;
            }
            if (limit != pos) System.arraycopy(out, pos, out, pos+len, limit-pos);
            cursor[bucket] += len;
            out[pos++] = (byte)tag;
            out[pos++] = (byte)weight;
            for (int j = 0; j < n; j++) {
                out[pos++] = (byte)((ids[j] >>> 8) | ((annotation & 3) << 6));
                out[pos++] = (byte)ids[j];
                annotation >>>= 2;
            }
        }
        for (int i = 0; i < 65536; i++) check(cursor[i] == offsets[i+1]);
        finish(layout, first, delta, rest, scores, extra);
    }

    /** Float32 tensors. Bytes of equal significance are stored together. */
    static void planes(DataInputStream in, byte[] out) throws IOException {
        Inflater decoder = new Inflater();
        byte[] buffer = new byte[32768];
        try {
            for (int plane = 0; plane < 4; plane++) {
                int left = in.readInt();
                check(left > 0 && left <= MAX_FILE);
                decoder.reset();
                int at = plane;
                byte[] chunk = new byte[32768];
                while (!decoder.finished()) {
                    if (decoder.needsInput()) {
                        int n = in.read(chunk, 0, Math.min(left, chunk.length));
                        check(n > 0);
                        left -= n;
                        decoder.setInput(chunk, 0, n);
                    }
                    int n = decoder.inflate(buffer);
                    check(n > 0 || decoder.finished() || decoder.needsInput() && !decoder.needsDictionary());
                    for (int i = 0; i < n; i++, at += 4) out[at] = buffer[i];
                }
                check(left == 0 && decoder.getRemaining() == 0 && at >= out.length && at < out.length + 4);
            }
        } catch (DataFormatException e) {
            throw new IOException("bad bundled asset plane", e);
        } finally {
            decoder.end();
        }
    }
}
