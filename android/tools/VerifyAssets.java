package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Host check. Use exactly the loader compiled into the app, on the final ZIP entries. */
public final class VerifyAssets {
    public static void main(String[] args) throws Exception {
        if (args.length < 3) throw new IllegalArgumentException("apk assets directory + packed names");
        Path root = Paths.get(args[1]);
        for (int i = 0; i < 4; i++) {
            byte[] plain = Arrays.copyOf(new byte[]{'P', 'B', 'A'}, i);
            verify(plain, plain, null);
        }
        try (ZipFile zip = new ZipFile(args[0])) {
            for (int i = 2; i < args.length; i++) {
                String name = args[i];
                ZipEntry entry = zip.getEntry("assets/" + name);
                if (entry == null || entry.getMethod() != ZipEntry.STORED)
                    throw new IOException("packed asset missing or recompressed: " + name);
                byte[] raw = Files.readAllBytes(root.resolve(name));
                byte[] encoded;
                try (InputStream in = zip.getInputStream(entry)) { encoded = in.readAllBytes(); }
                if (encoded.length >= raw.length || encoded[0]!='P' || encoded[1]!='B'
                        || encoded[2]!='A' || encoded[3]!='1') throw new IOException("packing skipped: " + name);
                try (InputStream in = BundledData.open(new ByteArrayInputStream(encoded))) {
                    if (!Arrays.equals(raw, in.readAllBytes())) throw new IOException("asset changed: " + name);
                }
                try (InputStream in = BundledData.open(new ByteArrayInputStream(raw))) {
                    if (!Arrays.equals(raw, in.readAllBytes())) throw new IOException("plain asset changed: " + name);
                }
                if (name.equals("exact-zh.bin")) verifyCache(raw, encoded);
                damaged(Arrays.copyOf(encoded, 28));
                byte[] badCrc = encoded.clone();
                badCrc[12] ^= 1;
                damaged(badCrc);
                encoded[5] = 127;
                damaged(encoded);
                System.out.printf("Verified %s (%d -> %d bytes)%n", name, raw.length, encoded.length);
            }
        }
    }

    private static void verify(byte[] raw, byte[] data, Path dir) throws Exception {
        try (InputStream in = BundledData.open(new ByteArrayInputStream(data), dir == null ? null : dir.toFile())) {
            if (!Arrays.equals(raw, in.readAllBytes())) throw new IOException("decoded bytes changed");
        }
    }

    private static void verifyCache(byte[] raw, byte[] data) throws Exception {
        Path dir = Files.createTempDirectory("prelude-asset-test");
        Path saved = dir.resolve("prelude-exact-zh.bin");
        try {
            verify(raw, data, dir);
            if (!Arrays.equals(raw, Files.readAllBytes(saved))) throw new IOException("cache write");
            // A valid hit needs only this APK's header.
            verify(raw, Arrays.copyOf(data, 13), dir);
            byte[] stale = raw.clone();
            stale[stale.length / 2] ^= 1;
            Files.write(saved, stale);
            verify(raw, data, dir);
            verify(raw, Arrays.copyOf(data, 13), dir);
            Files.write(saved, new byte[]{0});
            verify(raw, data, dir);
            // A regular file cannot contain a cache entry.
            verify(raw, data, saved);
        } finally {
            Files.deleteIfExists(saved);
            Files.deleteIfExists(dir);
        }
    }

    private static void damaged(byte[] data) throws Exception {
        try (InputStream in = BundledData.open(new ByteArrayInputStream(data))) {
            throw new AssertionError("accepted damaged asset");
        } catch (IOException expected) {
            // Invalid lengths and truncated blocks must fail as I/O errors.
        }
    }
}
