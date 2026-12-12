package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * 自定义皮肤：图片复制到 files/skin/ 下（选图时缩小，避免占内存），设置存在 settings 偏好里。
 * slot：bg 键盘背景、key 字母键、func 功能键、space 空格、enter 回车。
 */
final class Skin {
    static final String[] SLOTS = {"bg", "key", "func", "space", "enter"};
    static final String[] SLOT_NAMES = {"键盘背景", "字母键", "功能键", "空格键", "回车键"};

    final boolean on;
    final int version, keyAlpha, textColor;   // keyAlpha 0–100；textColor 0 跟随主题 1 白 2 黑
    final Bitmap[] img = new Bitmap[SLOTS.length];

    private Skin(boolean on, int version, int keyAlpha, int textColor) {
        this.on = on; this.version = version; this.keyAlpha = keyAlpha; this.textColor = textColor;
    }

    static int version(Context c) { return c.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("skin_ver", 0); }

    static void bump(Context c) {
        SharedPreferences p = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        p.edit().putInt("skin_ver", p.getInt("skin_ver", 0) + 1).apply();
    }

    static File file(Context c, String slot) {
        File d = new File(c.getFilesDir(), "skin");
        if (!d.exists()) d.mkdirs();
        return new File(d, slot + ".png");
    }

    static boolean has(Context c, String slot) { return file(c, slot).exists(); }

    /** 读当前皮肤；关闭时不读图片 */
    static Skin load(Context c) {
        SharedPreferences p = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        Skin s = new Skin(p.getBoolean("skin_on", false), p.getInt("skin_ver", 0), p.getInt("skin_key_alpha", 80), p.getInt("skin_text", 0));
        if (!s.on) return s;
        for (int i = 0; i < SLOTS.length; i++) {
            File f = file(c, SLOTS[i]);
            if (f.exists()) {
                try { s.img[i] = BitmapFactory.decodeFile(f.getPath()); } catch (Throwable ignored) { }
            }
        }
        return s;
    }

    /** 从相册/文件选的图片导入到 slot：背景长边最多 1600px，按键 400px；按键图保留透明度 */
    static void importImage(Context c, Uri uri, String slot) throws Exception {
        int max = slot.equals("bg") ? 1600 : 400;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = c.getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(in, null, o); }
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= max) sample *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        Bitmap b;
        try (InputStream in = c.getContentResolver().openInputStream(uri)) { b = BitmapFactory.decodeStream(in, null, o2); }
        if (b == null) throw new Exception("无法读取图片");
        float k = Math.min(1f, max / (float) Math.max(b.getWidth(), b.getHeight()));
        if (k < 1f) b = Bitmap.createScaledBitmap(b, Math.round(b.getWidth() * k), Math.round(b.getHeight() * k), true);
        try (FileOutputStream out = new FileOutputStream(file(c, slot))) { b.compress(Bitmap.CompressFormat.PNG, 100, out); }
        bump(c);
    }

    static void remove(Context c, String slot) { file(c, slot).delete(); bump(c); }
}
