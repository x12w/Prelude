package com.shurufa.ime;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;

import static com.shurufa.ime.PreludeUi.blend;

/** 键盘和外观预览共用的材质。底图和着色器只随方案、深浅模式更新。 */
final class KeyMaterial {
    private final PreludeUi ui;
    private final int style;
    private final boolean reduced;
    final int baseColor;
    final EditionMaterial edition;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF bounds = new RectF();
    private final Bitmap backdrop;
    private final Shader gloss, rim;
    private final BitmapShader lens;
    private int lensWidth, lensHeight;

    static KeyMaterial create(PreludeUi ui, Skin skin) {
        if (skin == null || skin.style < Skin.FROSTED || skin.style >= Skin.STYLES.length) return null;
        return new KeyMaterial(ui, skin);
    }

    private KeyMaterial(PreludeUi ui, Skin skin) {
        this.ui = ui;
        style = skin.style;
        // A custom photo and its hand-picked key alpha remain independent.
        reduced = skin.reduceTransparency && skin.img[0] == null;
        edition = style >= Skin.FIRST_PRESET ? new PresetMaterial(ui,skin) : style >= Skin.PORCELAIN ? new EditionMaterial(ui,skin) : null;
        baseColor = edition != null ? edition.deck() : style == Skin.CONTRAST ? (ui.dark ? Color.BLACK : Color.WHITE)
                : style == Skin.MECHANICAL ? blend(ui.keyboard, ui.dim, .19f) : ui.keyboard;
        backdrop = Skin.glass(style) && !reduced && skin.img[0] == null ? waves() : null;
        boolean liquid = style == Skin.LIQUID;
        lens = liquid && backdrop != null ? new BitmapShader(backdrop, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) : null;
        gloss = liquid ? new LinearGradient(0, 0, 0, 1,
                new int[]{0x60FFFFFF, 0x12FFFFFF, 0x00FFFFFF, 0x0D244875, 0x35FFFFFF},
                new float[]{0, .18f, .46f, .86f, 1}, Shader.TileMode.CLAMP) : null;
        rim = liquid ? new LinearGradient(0, 0, .28f, 1,
                new int[]{0xFFFFFFFF, 0x61FFFFFF, 0x16FFFFFF, 0xAEFFFFFF},
                new float[]{0, .26f, .66f, 1}, Shader.TileMode.CLAMP) : null;
    }

    // 仅处理键盘自己的图片。先逐级缩小，再在小图上做两遍可分离盒式模糊。
    // 预览和 Android 8 起的真机走同一路径，不需要保存屏幕或修改原图。
    static Bitmap blur(Bitmap source, boolean frosted) {
        int w = source.getWidth(), h = source.getHeight();
        Bitmap small = source;
        while (Math.max(w, h) > (frosted ? 96 : 192)) {
            w = Math.max(1, w / 2);
            h = Math.max(1, h / 2);
            small = Bitmap.createScaledBitmap(small, w, h, true);
        }
        int[] pixels = new int[w * h], tmp = new int[w * h];
        small.getPixels(pixels, 0, w, 0, 0, w, h);
        int radius = frosted ? 3 : 1;
        for (int i = 0; i < 2; i++) {
            soften(pixels, tmp, w, h, radius);
            soften(tmp, pixels, h, w, radius);
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
    }

    // 转置输出，下一遍仍沿行扫描。按 alpha 加权，透明 PNG 的边缘不会发黑。
    private static void soften(int[] in, int[] out, int w, int h, int r) {
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int a = 0, red = 0, green = 0, blue = 0;
            for (int i = x - r; i <= x + r; i++) {
                int color = in[y * w + Math.max(0, Math.min(w - 1, i))];
                int weight = Color.alpha(color);
                a += weight;
                red += Color.red(color) * weight;
                green += Color.green(color) * weight;
                blue += Color.blue(color) * weight;
            }
            out[x * h + y] = a == 0 ? 0 : Color.argb(a / (r * 2 + 1), red / a, green / a, blue / a);
        }
    }

    // 与配色相邻的两个色相，沿曲线铺开。顶边留给候选栏，底部渐隐到导航栏颜色。
    private Bitmap waves() {
        boolean frost = style == Skin.FROSTED;
        int w = 288, h = 192;
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        float[] hsv = new float[3];
        Color.colorToHSV(ui.accent, hsv);
        hsv[1] = ui.palette == 4 ? .14f : .58f;
        hsv[2] = ui.dark ? .67f : .98f;
        int middle = Color.HSVToColor(hsv);
        hsv[0] = (hsv[0] + 323) % 360;
        int left = Color.HSVToColor(hsv);
        hsv[0] = (hsv[0] + 83) % 360;
        int right = Color.HSVToColor(hsv);
        int base = ui.keyboard;
        float strength = frost ? .52f : .70f;
        paint.setShader(new LinearGradient(0, 0, w, h, blend(base, left, .48f),
                blend(base, right, .65f), Shader.TileMode.CLAMP));
        c.drawPaint(paint);
        Path wave = new Path();
        wave.moveTo(0, 64);
        wave.cubicTo(104, 184, 144, 18, w, 40);
        wave.lineTo(w, h);
        wave.lineTo(0, h);
        wave.close();
        paint.setShader(new LinearGradient(0, 120, w, 52, new int[]{left, middle, right}, null, Shader.TileMode.CLAMP));
        paint.setAlpha(Math.round(strength * 255));
        c.drawPath(wave, paint);
        wave.rewind();
        wave.moveTo(0, 152);
        wave.cubicTo(116, 8, 162, 212, w, 94);
        wave.lineTo(w, h);
        wave.lineTo(0, h);
        wave.close();
        paint.setShader(new LinearGradient(50, 80, 90, h, blend(base, left, .15f),
                blend(base, middle, .92f), Shader.TileMode.CLAMP));
        c.drawPath(wave, paint);
        paint.setAlpha(255);
        paint.setShader(new LinearGradient(0, 0, 0, h,
                new int[]{base, base & 0x00FFFFFF, base & 0x00FFFFFF, base},
                new float[]{0, .39f, .82f, 1}, Shader.TileMode.CLAMP));
        c.drawPaint(paint);
        paint.setShader(null);
        return frost ? blur(b, true) : b;
    }

    void background(Canvas c, int width, int height, boolean liveBlur) {
        if (edition != null) { edition.background(c,width,height); return; }
        if (backdrop == null) {
            c.drawColor(baseColor);
            return;
        }
        bounds.set(0, 0, width, height);
        paint.setAlpha(liveBlur ? (style == Skin.FROSTED ? 186 : 206) : 255);
        c.drawBitmap(backdrop, null, bounds, paint);
        paint.setAlpha(255);
        if (lens != null && (width != lensWidth || height != lensHeight)) {
            Matrix scale = new Matrix();
            scale.setScale((float) width / backdrop.getWidth(), (float) height / backdrop.getHeight());
            lens.setLocalMatrix(scale);
            lensWidth = width;
            lensHeight = height;
        }
    }

    float radius(RectF r) {
        if (edition != null) return edition.radius(r);
        float size = Math.min(r.width(), r.height());
        if (style == Skin.LIQUID) return Math.min(size * .48f, 22 * ui.dp);
        if (style == Skin.FROSTED) return Math.min(size * .32f, 13 * ui.dp);
        return Math.min(size * .22f, 7 * ui.dp);
    }

    int ink() { return ui.dark ? Color.WHITE : Color.BLACK; }

    void key(Canvas c, RectF r, int color, boolean function, boolean highlighted, boolean pressed, boolean preserveColor) {
        if (r.isEmpty()) return;
        float radius = radius(r), dp = ui.dp;
        int alpha = Color.alpha(color);
        if (edition != null) {
            // Symbol, handwriting and expanded panels use the standard
            // label colors. Keep their fill legible on the matching deck.
            // Presets already derive the panel colors from their own deck.
            if (!pressed && !preserveColor && !Skin.fixed(style)) color = edition.colors[EditionLooks.KEY];
            fill(c, r, Math.min(radius, 12*dp), color);
            if (!preserveColor && style != Skin.BARE)
                outline(c, r, Math.min(radius, 12*dp), dp, edition.colors[EditionLooks.EDGE]);
        } else if (style == Skin.CONTRAST) {
            if (!highlighted && !pressed && !preserveColor) color = function ? ui.tonal : (ui.dark ? Color.BLACK : Color.WHITE);
            fill(c, r, radius, color);
            outline(c, r, radius, 1.5f * dp, highlighted ? ui.accent : ink());
        } else if (style == Skin.MECHANICAL) {
            float depth = pressed ? .6f * dp : Math.min(3.6f * dp, r.height() * .10f);
            if (!highlighted && !pressed && !preserveColor) {
                if (function) color = blend(ui.keyFunc, ui.accent, .16f);
                else if (ui.dark) color = blend(ui.key, ui.dim, .14f);
            }
            int edge = ui.dark ? Color.BLACK : ui.onTonal;
            if (alpha == 255) fill(c, r, radius, blend(color, edge, ui.dark ? .62f : .45f));
            float inset = Math.min(1.4f * dp, r.width() * .06f);
            bounds.set(r.left + inset, r.top, r.right - inset, r.bottom - depth);
            fill(c, bounds, radius - inset, color);
            outline(c, bounds, radius - inset, .85f * dp, ui.dark ? 0x3DFFFFFF : 0xAEFFFFFF);
        } else {
            boolean liquid = style == Skin.LIQUID;
            if (!preserveColor && !highlighted && !pressed) {
                // 以键心为中心放大底图的一小块，让波纹在弧形键缘处折转。
                if (lens != null) {
                    float zoom = 1.32f, inset = (1 - 1 / zoom) * .5f;
                    c.save();
                    c.scale(zoom, zoom, r.centerX(), r.centerY());
                    bounds.set(r);
                    bounds.inset(r.width() * inset, r.height() * inset);
                    paint.setShader(lens);
                    fill(c, bounds, radius / zoom, 0xBCFFFFFF);
                    paint.setShader(null);
                    c.restore();
                }
                if (function) color = blend(ui.keyFunc, ui.accent, ui.dark ? .16f : .21f);
                else color = ui.dark ? 0xFF10182A : Color.WHITE;
                if (!reduced) color = opacity(color, function ? 211 : liquid ? 100 : 160);
            }
            if (liquid && !pressed) {
                // 只压暗下沿，保持透过键帽的背景明亮。
                bounds.set(r);
                bounds.offset(0, 1.25f * dp);
                outline(c, bounds, radius, 1.4f * dp, ui.dark ? 0x70000000 : 0x38203962);
            }
            fill(c, r, radius, color);
            if (liquid) {
                // 单位高度的渐变在各键复用，宽空格和窄屏上高光厚度相同。
                float h = r.height();
                c.save();
                c.translate(r.left, r.top);
                c.scale(h, h);
                bounds.set(0, 0, r.width() / h, 1);
                paint.setShader(gloss);
                fill(c, bounds, radius / h, highlighted ? 0x8AFFFFFF : Color.WHITE);
                paint.setShader(rim);
                outline(c, bounds, radius / h, 1.05f * dp / h, ui.dark ? 0xBDFFFFFF : Color.WHITE);
                paint.setShader(null);
                c.restore();
            } else {
                outline(c, r, radius, .7f * dp, ui.dark ? 0x36FFFFFF : 0x80FFFFFF);
            }
        }
    }

    private static int opacity(int color, int alpha) { return color & 0xFFFFFF | (alpha << 24); }

    private void fill(Canvas c, RectF r, float radius, int color) {
        paint.setColor(color);
        c.drawRoundRect(r, radius, radius, paint);
    }

    private void outline(Canvas c, RectF r, float radius, float width, int color) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(color);
        paint.setStrokeWidth(width);
        float d = width * .5f;
        c.drawRoundRect(r.left + d, r.top + d, r.right - d, r.bottom - d, radius - d, radius - d, paint);
        paint.setStyle(Paint.Style.FILL);
    }
}
