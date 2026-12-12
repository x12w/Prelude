package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.security.SecureRandom;

/** 输入记录访问密码：只存 PBKDF2 加盐哈希（独立的 lock 偏好文件，清空学习数据不影响）。 */
final class RecordLock {
    private static final int ITER = 20000;

    private static SharedPreferences p(Context c) { return c.getSharedPreferences("lock", Context.MODE_PRIVATE); }

    static boolean hasPassword(Context c) { return p(c).contains("hash"); }

    static void setPassword(Context c, String pw) {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        p(c).edit().putString("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString("hash", Base64.encodeToString(hash(pw, salt), Base64.NO_WRAP)).apply();
    }

    static boolean check(Context c, String pw) {
        String s = p(c).getString("salt", null), h = p(c).getString("hash", null);
        if (s == null || h == null) return false;
        byte[] want = Base64.decode(h, Base64.NO_WRAP), got = hash(pw, Base64.decode(s, Base64.NO_WRAP));
        return java.security.MessageDigest.isEqual(want, got);
    }

    private static byte[] hash(String pw, byte[] salt) {
        try {
            javax.crypto.SecretKeyFactory f = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1");
            return f.generateSecret(new javax.crypto.spec.PBEKeySpec(pw.toCharArray(), salt, ITER, 256)).getEncoded();
        } catch (Exception e) { throw new RuntimeException(e); }
    }
}
