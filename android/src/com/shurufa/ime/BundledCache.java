package com.shurufa.ime;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.CRC32;

/** Optional private copy of a reconstructed asset. Every failure here means
 * decoding from the APK again, never a loading error. */
final class BundledCache {
    private BundledCache() {}

    // Validate against this APK's length and checksum and rewind the same
    // descriptor. Do not retain another 12 MiB copy on a cache hit.
    static InputStream open(File file, int size, int expected) {
        FileInputStream stream = null;
        try {
            if (file.length() != size) return null;
            stream = new FileInputStream(file);
            CRC32 crc = new CRC32();
            byte[] buffer = new byte[32768];
            for (int n; (n = stream.read(buffer)) != -1;) crc.update(buffer, 0, n);
            if ((int)crc.getValue() == expected && stream.getChannel().position() == size) {
                stream.getChannel().position(0);
                return stream;
            }
        } catch (IOException | SecurityException ignored) {
            // Missing, stale, evicted or unreadable. Decode from the APK.
        }
        if (stream != null) try { stream.close(); } catch (IOException ignored) {}
        return null;
    }

    static void save(File file, byte[] bytes) {
        try {
            File tmp = File.createTempFile("prelude-exact-", ".tmp", file.getParentFile());
            try {
                try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(bytes); }
                // Private cache and temporary file are on the same filesystem.
                if (tmp.renameTo(file)) return;
            } finally {
                tmp.delete();
            }
        } catch (IOException | SecurityException ignored) {
            // Cache space is optional, including on a full device.
        }
    }
}
