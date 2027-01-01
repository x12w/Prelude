package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.util.zip.CRC32;

/**
 * Inverse of android/tools/pack_assets.py, only for bundled APK assets.
 * Training inputs, desktop files and user-installed dictionaries stay in
 * their original formats. Do not run this on downloads or user imports.
 *
 * This class owns the PBA1 container. BundledCodecs and BundledLzma decode
 * the bodies, BundledCache keeps the exact-word index, and ModelAssets is
 * the only entry point that knows about Android.
 */
final class BundledData {
    private static final int MAGIC = 0x50424131; // PBA1
    static final int MAX_FILE = 16 << 20;

    private BundledData() {}

    /** A verified, complete asset. The array can leave the stream once. */
    private static final class Decoded extends ByteArrayInputStream {
        Decoded(byte[] bytes) { super(bytes); }

        synchronized byte[] claim() {
            if (pos != 0 || count == 0) return null;
            byte[] whole = buf;
            // The new owner may modify it. Leave an exhausted stream, even after reset().
            buf = new byte[0];
            count = mark = 0;
            return whole;
        }
    }

    /** The array behind a stream from open(), if the asset was decoded into
     * memory and nothing has been read. The caller then owns the array and the
     * stream is empty. Otherwise returns null and leaves the stream untouched:
     * plain assets and cache hits are never buffered here. Does not close it. */
    static byte[] claim(InputStream opened) {
        return opened instanceof Decoded ? ((Decoded)opened).claim() : null;
    }

    /** Takes ownership of the stream, including on malformed input. */
    static InputStream open(InputStream source) throws IOException {
        return open(source, null);
    }

    /** The whole asset in an array owned by the caller. Closes the source. */
    static byte[] bytes(InputStream source, File cacheDir) throws IOException {
        try (InputStream in = open(source, cacheDir)) {
            // The large models are already in memory at this point.
            byte[] whole = claim(in);
            if (whole != null) return whole;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[65536];
            for (int n; (n = in.read(buffer)) > 0;) out.write(buffer, 0, n);
            return out.toByteArray();
        }
    }

    static InputStream open(InputStream source, File cacheDir) throws IOException {
        PushbackInputStream push = new PushbackInputStream(source, 4);
        DataInputStream in = new DataInputStream(push);
        boolean plain = false;
        try {
            byte[] signature = new byte[4];
            for (int i = 0; i < signature.length; i++) {
                int c = in.read();
                if (c >= 0) signature[i] = (byte)c;
                if (c != (MAGIC >>> (24 - 8 * i) & 255)) {
                    // Also allow short, unpacked fixtures and older previews.
                    push.unread(signature, 0, c < 0 ? i : i + 1);
                    plain = true;
                    return push;
                }
            }
            int kind = in.readUnsignedByte(), size = in.readInt(), expected = in.readInt();
            check(size > 0 && size <= MAX_FILE);
            // Only the immutable exact-word index is expensive to reconstruct.
            File cache = kind == 1 && cacheDir != null ? new File(cacheDir, "prelude-exact-zh.bin") : null;
            if (cache != null) {
                InputStream hit = BundledCache.open(cache, size, expected);
                if (hit != null) return hit;
            }
            byte[] out = new byte[size];
            switch (kind) {
                case 1: BundledCodecs.exact(in, out); break;
                case 2: case 3: BundledCodecs.dictionary(in, out, kind == 2); break;
                case 4: BundledCodecs.handwriting(in, out); break;
                case 5: BundledCodecs.planes(in, out); break;
                case 6: new BundledLzma(in, out).decode(); break;
                default: throw new IOException("unknown bundled asset encoding");
            }
            check(in.read() == -1);
            CRC32 crc = new CRC32();
            crc.update(out);
            check((int) crc.getValue() == expected);
            if (cache != null) BundledCache.save(cache, out);
            return new Decoded(out);
        } catch (IndexOutOfBoundsException | NegativeArraySizeException e) {
            throw new IOException("invalid bundled asset index", e);
        } finally {
            if (!plain) in.close();
        }
    }

    static void check(boolean valid) throws IOException {
        if (!valid) throw new IOException("malformed bundled asset");
    }

    /** A length-prefixed block. The limit bounds the allocation. */
    static byte[] take(DataInputStream in, int limit) throws IOException {
        int n = in.readInt();
        check(n >= 0 && n <= limit);
        byte[] bytes = new byte[n];
        in.readFully(bytes);
        return bytes;
    }
}
