package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

/**
 * 外观方案：每套方案一个目录 files/skins/&lt;id&gt;/，里面是 meta.properties（名称、配色、透明度、文字颜色）和图片。
 * 内置"默认"方案（id = default）没有图片、不能删除。当前方案 id 存在 settings 偏好 skin_active；
 * 任何改动都把 skin_ver 加一，键盘下次显示时按版本号重新读取。
 * 图片 slot：bg 键盘背景、key 字母键、func 功能键、space 空格、enter 回车。
 */
final class Skin {
    static final String[] SLOTS = {"bg", "key", "func", "space", "enter"};
    static final String[] SLOT_NAMES = {"键盘背景", "字母键", "功能键", "空格键", "回车键"};
    static final String DEFAULT = "default";

    /** 一套方案的设置 */
    static final class Profile {
        String id, name;
        int palette, keyAlpha = 80, textColor;   // keyAlpha 0–100；textColor 0 跟随主题 1 白 2 黑
        int style;                                // 按键样式的持久化编号见 STYLES
        long created;
        boolean builtin() { return DEFAULT.equals(id) || preset(); }
        boolean preset() { return id != null && id.startsWith(PRESET); }
    }

    // 编号同时用于预设 id、默认方案和自定义方案，只在末尾新增。
    static final int CLASSIC = 4, FROSTED = 5, LIQUID = 6, MECHANICAL = 7, CONTRAST = 8;
    static final int PORCELAIN = 9, LETTER = 10, BARE = 11, GRID = 12,
            BONBON = 13, TYPEWRITER = 14, PIXEL = 15, NEON = 16;
    /** 风格预设紧接在内置样式之后，自带颜色，不使用配色表。顺序见 presets.json，只在末尾新增。 */
    static final int FIRST_PRESET = 17;
    static boolean fixed(int style) { return style >= FIRST_PRESET && style < STYLES.length; }
    static final String QUIET = "skin_quiet_details";
    static final String REMEMBER = "skin_remember_palette";
    private static final String PALETTE_FOR = "skin_palette_for_";
    static final String[] STYLES = styles("标准", "扁平", "圆润", "小圆角", "经典",
            "磨砂透明", "液态玻璃", "机械键帽", "高对比",
            "青花瓷", "朱印信笺", "极简无框", "几何拼色", "奶油软糖", "复古打字机", "像素终端", "日落霓虹");
    private static String[] styles(String... names) {
        String[] all = java.util.Arrays.copyOf(names, names.length + PresetLooks.NAMES.length);
        System.arraycopy(PresetLooks.NAMES, 0, all, names.length, PresetLooks.NAMES.length);
        return all;
    }
    static boolean glass(int style) { return style == FROSTED || style == LIQUID; }
    static final String REDUCE_TRANSPARENCY = "skin_reduce_transparency";

    // New styles keep the global color unless the user opts into per-style palettes.
    static int suggestedPalette(int style) {
        if (style >= PORCELAIN && style <= NEON) return style - PORCELAIN + 8;
        switch (style) {
            case FROSTED: return 0;
            case LIQUID: return 2;
            case MECHANICAL: return 1;
            case CONTRAST: return 4;
            default: return -1;
        }
    }
    static final String PRESET = "preset_";
    /** 0.1.37 的预设 id → 样式、配色（已在用的不失效） */
    private static final Object[][] LEGACY = {
            {"bamboo", 0, 1}, {"wisteria", 0, 2}, {"coral", 0, 3}, {"graphite", 0, 4}, {"sakura", 2, 5},
            {"amber", 0, 6}, {"indigo", 2, 7}, {"minimal", 1, 0}, {"ink", 1, 4},
    };

    /** 内置预设 = 样式 × 配色，id 形如 preset_s1_p4 */
    static String presetId(int style, int palette) { return PRESET + "s" + style + "_p" + palette; }

    private static Profile preset(String id) {
        int style = -1, palette = -1;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("preset_s(\\d{1,2})_p(\\d{1,2})").matcher(id);
        if (m.matches()) { style = Integer.parseInt(m.group(1)); palette = Integer.parseInt(m.group(2)); }
        else for (Object[] r : LEGACY) if ((PRESET + r[0]).equals(id)) { style = (Integer) r[1]; palette = (Integer) r[2]; }
        if (style < 0 || style >= STYLES.length || palette < 0 || palette >= PreludeUi.COLORS.length) return null;
        Profile p = new Profile();
        p.id = id; p.style = style; p.palette = palette;
        p.name = fixed(style) ? I18n.t(STYLES[style]) : I18n.t(PreludeUi.COLORS[palette]) + (style == 0 ? "" : " · " + I18n.t(STYLES[style]));
        return p;
    }

    /** 某个样式下所有配色的预设 */
    static List<Profile> presets(int style) {
        ArrayList<Profile> out = new ArrayList<>();
        for (int i = 0; i < PreludeUi.COLORS.length; i++) out.add(preset(presetId(style, i)));
        return out;
    }

    static List<Profile> presets() {
        ArrayList<Profile> out = new ArrayList<>();
        for (int s = 0; s < FIRST_PRESET; s++) out.addAll(presets(s));
        return out;
    }

    final boolean on, reduceTransparency, quiet;
    final int version, keyAlpha, textColor, palette, style;
    final Bitmap[] img = new Bitmap[SLOTS.length];
    /** 图片亮度 0–1（-1 表示没有图）：lum[0] 背景整体，barLum 背景顶部候选栏那一条 */
    final float[] lum = {-1, -1, -1, -1, -1};
    float barLum = -1;

    /** 平均相对亮度：缩到 12×12 取均值（只看不透明像素） */
    static float luminance(Bitmap b, float top, float bottom) {
        if (b == null) return -1;
        int y0 = Math.round(b.getHeight() * top), y1 = Math.max(y0 + 1, Math.round(b.getHeight() * bottom));
        Bitmap part = Bitmap.createBitmap(b, 0, y0, b.getWidth(), Math.min(b.getHeight(), y1) - y0);
        Bitmap small = Bitmap.createScaledBitmap(part, 12, 12, true);
        double sum = 0, n = 0;
        for (int y = 0; y < 12; y++) for (int x = 0; x < 12; x++) {
            int c = small.getPixel(x, y);
            int a = c >>> 24;
            if (a < 40) continue;
            double r = ((c >> 16) & 255) / 255.0, g = ((c >> 8) & 255) / 255.0, bl = (c & 255) / 255.0;
            sum += 0.2126 * r + 0.7152 * g + 0.0722 * bl;
            n++;
        }
        return n == 0 ? -1 : (float) (sum / n);
    }

    private Skin(boolean on, int version, Profile p, boolean reduce, boolean quiet) {
        this.quiet = quiet;
        reduceTransparency = reduce && glass(p.style);
        this.on = on; this.version = version;
        keyAlpha = p.keyAlpha; textColor = p.textColor; palette = p.palette; style = p.style;
    }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("settings", Context.MODE_PRIVATE); }
    static int version(Context c) { return prefs(c).getInt("skin_ver", 0); }
    static void bump(Context c) { prefs(c).edit().putInt("skin_ver", version(c) + 1).apply(); }

    private static File root(Context c) { File d = new File(c.getFilesDir(), "skins"); if (!d.exists()) d.mkdirs(); return d; }
    private static File dir(Context c, String id) { File d = new File(root(c), id); if (!d.exists()) d.mkdirs(); return d; }
    static File file(Context c, String id, String slot) { return new File(dir(c, id), slot + ".png"); }
    static boolean has(Context c, String id, String slot) { return !DEFAULT.equals(id) && !id.startsWith(PRESET) && file(c, id, slot).exists(); }

    // —— 方案读写 ——
    private static int styleId(int id) { return id >= 0 && id < STYLES.length ? id : 0; }
    private static int paletteId(int id) { return id >= 0 && id < PreludeUi.COLORS.length ? id : 0; }

    static Profile get(Context c, String id) {
        if (id == null) return null;
        Profile p = new Profile();
        p.id = id;
        if (DEFAULT.equals(id)) {
            p.name = I18n.t("默认"); p.palette = paletteId(prefs(c).getInt("default_palette", PreludeUi.paletteOf(c)));
            p.style = styleId(prefs(c).getInt("default_style", 0));
            return p;
        }
        if (id.startsWith(PRESET)) return preset(id);
        File f = new File(dir(c, id), "meta.properties");
        if (!f.exists()) return null;
        Properties m = new Properties();
        try (InputStream in = new FileInputStream(f)) { m.load(new java.io.InputStreamReader(in, "UTF-8")); } catch (Exception e) { return null; }
        p.name = m.getProperty("name", I18n.t("未命名"));
        p.palette = paletteId(parse(m.getProperty("palette"), 0));
        p.keyAlpha = parse(m.getProperty("keyAlpha"), 80);
        p.textColor = parse(m.getProperty("textColor"), 0);
        p.style = styleId(parse(m.getProperty("style"), 0));
        p.created = parse(m.getProperty("created"), 0);
        return p;
    }

    private static int parse(String s, int d) { try { return s == null ? d : Integer.parseInt(s); } catch (Exception e) { return d; } }

    static void save(Context c, Profile p) {
        if (p.preset()) return;   // 预设不可改，复制后再编辑
        if (p.builtin()) { prefs(c).edit().putInt("default_palette", p.palette).putInt("default_style", p.style).apply(); }
        else {
            Properties m = new Properties();
            m.setProperty("name", p.name);
            m.setProperty("palette", String.valueOf(p.palette));
            m.setProperty("keyAlpha", String.valueOf(p.keyAlpha));
            m.setProperty("textColor", String.valueOf(p.textColor));
            m.setProperty("style", String.valueOf(p.style));
            m.setProperty("created", String.valueOf(p.created));
            try (FileOutputStream out = new FileOutputStream(new File(dir(c, p.id), "meta.properties"))) {
                m.store(new java.io.OutputStreamWriter(out, "UTF-8"), null);
            } catch (Exception ignored) { }
        }
        if (p.id.equals(activeId(c))) prefs(c).edit().putInt("palette", p.palette).apply();
        bump(c);
    }

    /** 所有方案：默认在前，其余按创建时间 */
    static List<Profile> all(Context c) {
        migrate(c);
        ArrayList<Profile> out = new ArrayList<>();
        File[] ds = root(c).listFiles();
        if (ds != null) for (File d : ds) {
            if (!d.isDirectory() || DEFAULT.equals(d.getName())) continue;
            Profile p = get(c, d.getName());
            if (p != null) out.add(p);
        }
        Collections.sort(out, new java.util.Comparator<Profile>() {
            public int compare(Profile a, Profile b) { return Long.compare(a.created, b.created); }
        });
        out.addAll(0, presets());
        out.add(0, get(c, DEFAULT));
        return out;
    }

    static String activeId(Context c) {
        String id = prefs(c).getString("skin_active", DEFAULT);
        if (id.startsWith(PRESET)) return preset(id) != null ? id : DEFAULT;
        return DEFAULT.equals(id) || new File(new File(root(c), id), "meta.properties").exists() ? id : DEFAULT;
    }

    /** The gallery and onboarding share the same color on both preview and click.
     * Image-based user profiles own their colors and never overwrite the built-in presets. */
    static int galleryPalette(Context c, int style, int current) {
        SharedPreferences settings = prefs(c);
        if (!settings.getBoolean(REMEMBER, false)) return current;
        int suggested = suggestedPalette(style);
        int color = settings.getInt(PALETTE_FOR + style, suggested);
        return color >= 0 && color < PreludeUi.COLORS.length ? color : current;
    }

    static void rememberColors(Context c, boolean on) {
        SharedPreferences.Editor edit = prefs(c).edit().putBoolean(REMEMBER, on);
        Profile p = get(c, activeId(c));
        if (on && p != null && p.builtin()) edit.putInt(PALETTE_FOR + p.style, p.palette);
        edit.apply();
    }

    /** 使用某套方案：配色同步到全局（设置页也跟着变） */
    static void activate(Context c, String id) {
        Profile p = get(c, id);
        if (p == null) return;
        SharedPreferences settings = prefs(c);
        SharedPreferences.Editor editor = settings.edit();
        // 老版本未单独保存默认配色。首次切换前先记住它，之后可以原样切回。
        if (!settings.contains("default_palette"))
            editor.putInt("default_palette", PreludeUi.paletteOf(c));
        if (p.builtin() && settings.getBoolean(REMEMBER, false))
            editor.putInt(PALETTE_FOR + p.style, p.palette);
        editor.putString("skin_active", id).putInt("palette", p.palette).apply();
        bump(c);
    }

    /** 新建：从 from 复制设置和图片（from 为 null 时用默认配色、无图片） */
    static Profile create(Context c, String name, Profile from) {
        Profile p = new Profile();
        p.id = "s" + System.currentTimeMillis();
        p.name = name;
        p.created = System.currentTimeMillis();
        if (from != null) {
            p.palette = from.palette; p.keyAlpha = from.keyAlpha; p.textColor = from.textColor; p.style = from.style;
            if (!from.builtin()) for (String s : SLOTS) {
                File src = file(c, from.id, s);
                if (src.exists()) copyFile(src, file(c, p.id, s));
            }
        } else p.palette = PreludeUi.paletteOf(c);
        save(c, p);
        return p;
    }

    static void delete(Context c, String id) {
        if (DEFAULT.equals(id) || id.startsWith(PRESET)) return;
        boolean wasActive = id.equals(activeId(c));
        File d = new File(root(c), id);
        File[] fs = d.listFiles();
        if (fs != null) for (File f : fs) f.delete();
        d.delete();
        if (wasActive) activate(c, DEFAULT); else bump(c);
    }

    private static void copyFile(File a, File b) {
        try (InputStream in = new FileInputStream(a); FileOutputStream out = new FileOutputStream(b)) {
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        } catch (Exception ignored) { }
    }

    /** 0.1.18 的单套皮肤（files/skin/ + skin_on 等偏好）迁移成方案"我的皮肤" */
    private static void migrate(Context c) {
        SharedPreferences p = prefs(c);
        if (p.getBoolean("skin_migrated", false)) return;
        File old = new File(c.getFilesDir(), "skin");
        File[] fs = old.listFiles();
        if (fs != null && fs.length > 0) {
            Profile n = new Profile();
            n.id = "s" + System.currentTimeMillis();
            n.name = I18n.t("我的皮肤");
            n.created = System.currentTimeMillis();
            n.palette = PreludeUi.paletteOf(c);
            n.keyAlpha = p.getInt("skin_key_alpha", 80);
            n.textColor = p.getInt("skin_text", 0);
            for (File f : fs) copyFile(f, new File(dir(c, n.id), f.getName()));
            save(c, n);
            if (p.getBoolean("skin_on", false)) p.edit().putString("skin_active", n.id).apply();
        }
        p.edit().putBoolean("skin_migrated", true).apply();
    }

    // —— 键盘读取 ——
    static Skin load(Context c) { migrate(c); return load(c, get(c, activeId(c))); }

    // A portable theme suspends the base skin, including any photos, without
    // rewriting its preferences or decoding unused bitmaps.
    static Skin unstyled(Context c) {
        return new Skin(false, version(c), new Profile(), false, true);
    }

    static Skin load(Context c, Profile p) {
        if (p == null) p = get(c, DEFAULT);
        Skin s = new Skin(!p.builtin(), version(c), p, prefs(c).getBoolean(REDUCE_TRANSPARENCY, false),
                prefs(c).getBoolean(QUIET, false));
        if (!s.on) return s;
        for (int i = 0; i < SLOTS.length; i++) {
            File f = file(c, p.id, SLOTS[i]);
            if (f.exists()) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 1;
                try { s.img[i] = BitmapFactory.decodeFile(f.getPath(), o); } catch (Throwable ignored) { }
                if (i == 0 && s.img[i] != null && glass(s.style))
                    s.img[i] = KeyMaterial.blur(s.img[i], s.style == FROSTED);
                try { s.lum[i] = luminance(s.img[i], 0, 1); } catch (Throwable ignored) { }
            }
        }
        // 背景图按"居中裁剪"铺满，顶部约 18% 是候选栏/工具栏
        try { if (s.img[0] != null) s.barLum = luminance(s.img[0], 0.05f, 0.25f); } catch (Throwable ignored) { }
        return s;
    }

    /** 选的图片导入到方案的 slot：背景长边最多 1600px，按键 400px；PNG 保留透明度 */
    static void importImage(Context c, Uri uri, String id, String slot) throws Exception {
        if (DEFAULT.equals(id) || id.startsWith(PRESET)) throw new Exception(I18n.t("内置方案不能设置图片，请先复制"));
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
        if (b == null) throw new Exception(I18n.t("无法读取图片"));
        float k = Math.min(1f, max / (float) Math.max(b.getWidth(), b.getHeight()));
        if (k < 1f) b = Bitmap.createScaledBitmap(b, Math.round(b.getWidth() * k), Math.round(b.getHeight() * k), true);
        try (FileOutputStream out = new FileOutputStream(file(c, id, slot))) { b.compress(Bitmap.CompressFormat.PNG, 100, out); }
        bump(c);
    }

    static void remove(Context c, String id, String slot) { file(c, id, slot).delete(); bump(c); }
}
