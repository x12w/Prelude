package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.zip.GZIPInputStream;

/** PLP1 has a fixed order and explicit bounds. No member names or extraction to disk. */
final class LanguageArchive {
    static final int MAX_BYTES = 5 << 20;
    final String code, layout, alphabet, notice;
    final byte[] words, pairs, emoji, candidates, keys;
    final List<LanguageProfile> profiles;

    static String digest(byte[] bytes) throws IOException {
        try {
            StringBuilder out = new StringBuilder(64);
            for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) {
                out.append(Character.forDigit((b & 255) >>> 4, 16));
                out.append(Character.forDigit(b & 15, 16));
            }
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    LanguageArchive(String code, int version, String sha, byte[] bytes) throws IOException {
        this.code = code;
        if (bytes.length > MAX_BYTES || !digest(bytes).equals(sha)
                || !LanguageProfile.validCode(code) || version < 1) throw new IOException("pack digest");
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(bytes)))) {
            if (in.readInt() != 0x504c5031 || in.readInt() != version || in.readUnsignedByte() != code.length())
                throw new IOException("PLP1 header");
            for (int i=0; i<code.length(); i++)
                if (in.readUnsignedByte() != code.charAt(i)) throw new IOException("PLP1 language");
            layout = utf8(part(in, 4096));
            profiles = LanguageProfile.parse(code, layout);
            alphabet = utf8(part(in, 256));
            if (!LanguageProfile.safe(alphabet, 64)) throw new IOException("PLP1 alphabet");
            for (int i=0; i<alphabet.length(); i++)
                if (alphabet.indexOf(alphabet.charAt(i)) != i) throw new IOException("PLP1 duplicate key");
            words = part(in, 3 << 20);
            pairs = part(in, 2 << 20);
            emoji = part(in, 768 << 10);
            candidates = part(in, 1 << 20);
            keys = part(in, 64 << 10);
            notice = utf8(part(in, 192 << 10));
            if (in.read() != -1) throw new IOException("PLP1 trailing data");
        }
    }

    private static byte[] part(DataInputStream in, int max) throws IOException {
        int n = in.readInt();
        if (n < 1 || n > max) throw new IOException("PLP1 size");
        byte[] a = new byte[n];
        in.readFully(a);
        return a;
    }
    private static String utf8(byte[] data) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
    }
}
