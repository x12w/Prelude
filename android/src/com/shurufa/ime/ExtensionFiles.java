package com.shurufa.ime;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Bounded local data files. Callers serialize changes for each target. */
final class ExtensionFiles {
    private ExtensionFiles() {}

    static byte[] read(InputStream in, int limit) throws IOException {
        if (in == null) throw new IOException("无法打开文件");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[Math.min(limit, 32768)];
        for (int n; (n = in.read(buffer)) != -1;) {
            if (n == 0 || n > limit - bytes.size()) throw new IOException("文件过大或读取中断");
            bytes.write(buffer, 0, n);
        }
        return bytes.toByteArray();
    }

    static String hash(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest) out.append(Integer.toHexString(256 + (b & 255)), 1, 3);
            return out.toString();
        } catch (NoSuchAlgorithmException missing) { throw new AssertionError(missing); }
    }

    static void replace(File file, String digest, byte[] payload) throws IOException {
        File temp = new File(file.getPath() + ".tmp");
        try {
            try (FileOutputStream stream = new FileOutputStream(temp);
                 DataOutputStream output = new DataOutputStream(stream)) {
                // Retain the existing sentence.local envelope on upgrade.
                if (digest != null) output.writeUTF(digest);
                output.write(payload);
                output.flush();
                stream.getFD().sync();
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | SecurityException failure) {
            throw new IOException("操作失败，请检查文件和存储空间", failure);
        } finally { if (temp.isFile()) temp.delete(); }
    }
}
