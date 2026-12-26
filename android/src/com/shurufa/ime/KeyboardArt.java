package com.shurufa.ime;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.view.View;

/** 按当前布局绘制示意图，设置、布局列表和键盘切换面板复用。 */
final class KeyboardArt extends View {
    private final PreludeUi ui;
    private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean large;
    private String mode;

    KeyboardArt(PreludeUi ui, String mode, boolean large) {
        super(ui.ctx);
        this.ui = ui;
        this.mode = mode;
        this.large = large;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setMode(String value) {
        mode = value;
        invalidate();
    }

    @Override protected void onDraw(Canvas c) {
        super.onDraw(c);
        draw(c, brush, ui, mode, getWidth() * .5f, getHeight() * .5f,
                Math.min(getWidth(), getHeight() * 1.6f), large);
    }

    // 100 × 60 的键盘，放大的插画保留左右空间画音符般的波线。
    static void draw(Canvas c, Paint p, PreludeUi ui, String mode, float x, float y, float width, boolean large) {
        c.save();
        c.translate(x, y);
        float scale = width / (large ? 154 : 100);
        c.scale(scale, scale);
        p.setStyle(Paint.Style.FILL);
        if (large) {
            int shimmer = PreludeUi.blend(ui.accent, ui.tonal, .28f);
            p.setColor(shimmer);
            star(c, p, -57, -25, 9);
            star(c, p, 57, 18, 7);
            c.drawCircle(60, -21, 2.4f, p);
            c.drawCircle(-62, 13, 2.6f, p);
            c.rotate(-10);
        }
        c.translate(-50, -30);
        int base = large ? ui.accent : PreludeUi.blend(ui.tonal, ui.accent, .34f);
        int cap = large ? ui.onAccent : ui.surface;
        int soft = PreludeUi.blend(base, cap, .66f);
        if (large) {
            p.setColor(PreludeUi.blend(ui.accent, ui.tonal, .58f));
            c.drawRoundRect(0, 5, 100, 65, 13, 13, p);
        }
        p.setColor(base);
        c.drawRoundRect(0, 0, 100, 60, 12, 12, p);
        LanguageProfile profile=LanguageProfile.get(mode);
        if (profile!=null) {
            int length=0;
            for (String row:profile.rows) length=Math.max(length,row.length());
            float cell=86f/length, height=36f/profile.rows.length;
            p.setColor(cap);
            for (int j=0;j<profile.rows.length;j++) {
                int count=profile.rows[j].length();
                for (int i=0;i<count;i++) {
                    float left=50+(i-count/2f)*cell, top=7+j*height;
                    c.drawRoundRect(left+1,top,left+cell-1,top+height-2,2,2,p);
                }
            }
            p.setColor(soft);
            c.drawRoundRect(7,43,25,53,3,3,p);
            c.drawRoundRect(75,43,93,53,3,3,p);
            p.setColor(cap);
            c.drawRoundRect(28,43,72,53,4,4,p);
        } else if ("zhuyin".equals(mode)) {
            for (int j=0;j<4;j++) {
                int count=j==0 ? 9 : 8;
                for (int i=0;i<count;i++) {
                    p.setColor(cap);
                    c.drawRoundRect(7+i*9.6f,7+j*9,15+i*9.6f,14.5f+j*9,2,2,p);
                }
            }
            p.setColor(soft);
            c.drawRoundRect(84,16,93,41,2,2,p);
            c.drawRoundRect(7,44,25,53,3,3,p);
            c.drawRoundRect(75,44,93,53,3,3,p);
            p.setColor(cap);
            c.drawRoundRect(28,44,72,53,4,4,p);
        } else if ("stroke".equals(mode)) {
            p.setColor(soft);
            c.drawRoundRect(7,7,23,53,5,5,p);
            c.drawRoundRect(77,7,93,28,5,5,p);
            c.drawRoundRect(77,32,93,53,5,5,p);
            p.setColor(cap);
            for (int j=0;j<2;j++) for (int i=0;i<3;i++)
                c.drawRoundRect(27+16*i,7+24*j,41+16*i,29+24*j,4,4,p);
        } else if ("t9".equals(mode)) {
            p.setColor(soft);
            c.drawRoundRect(7, 7, 23, 53, 5, 5, p);
            c.drawRoundRect(77, 7, 93, 28, 5, 5, p);
            c.drawRoundRect(77, 32, 93, 53, 5, 5, p);
            p.setColor(cap);
            for (int j = 0; j < 3; j++) for (int i = 0; i < 3; i++)
                c.drawRoundRect(27 + 16 * i, 7 + 16 * j, 41 + 16 * i, 21 + 16 * j, 3, 3, p);
        } else if ("fullhand".equals(mode)) {
            // 整块都是书写区，笔迹跨出键盘上沿
            p.setColor(cap);
            c.drawRoundRect(7, 7, 93, 53, 7, 7, p);
            p.setColor(ui.accent);
            wave(c, p, 18, 28, 64, 18);
        } else if ("hand".equals(mode)) {
            p.setColor(cap);
            c.drawRoundRect(7, 7, 72, 53, 7, 7, p);
            p.setColor(soft);
            c.drawRoundRect(76, 7, 93, 28, 5, 5, p);
            c.drawRoundRect(76, 32, 93, 53, 5, 5, p);
            p.setColor(ui.accent);
            wave(c, p, 15, 33, 48, 15);
        } else {
            for (int j = 0; j < 3; j++) {
                int count = j == 1 ? 7 : 8;
                for (int i = 0; i < count; i++) {
                    float left = 7 + (i + (j == 1 ? .5f : 0)) * 11;
                    p.setColor(j == 2 && (i == 0 || i == 7) ? soft : cap);
                    c.drawRoundRect(left, 7 + j * 12, left + 9, 16 + j * 12, 2.5f, 2.5f, p);
                }
            }
            p.setColor(soft);
            c.drawRoundRect(7, 43, 25, 53, 3, 3, p);
            c.drawRoundRect(75, 43, 93, 53, 3, 3, p);
            p.setColor(cap);
            c.drawRoundRect(28, 43, 72, 53, 4, 4, p);
            if ("wubi".equals(mode) || "double".equals(mode) || "en".equals(mode) || "english".equals(mode)) {
                p.setColor(large ? ui.onTonal : ui.accent);
                c.drawRoundRect(53, 17, 99, 58, 9, 9, p);
                String tag = "wubi".equals(mode) ? "五" : "double".equals(mode) ? "双" : "Aa";
                p.setColor(large ? ui.tonal : ui.onAccent);
                p.setTextSize(27);
                p.setTypeface(Typeface.DEFAULT_BOLD);
                c.drawText(tag, 76 - p.measureText(tag) / 2, 37 - (p.descent() + p.ascent()) / 2, p);
            }
        }
        if (large) {
            p.setColor(ui.accent);
            wave(c, p, -20, 55, 30, 6);
        }
        c.restore();
    }

    private static void wave(Canvas c, Paint p, float x, float y, float w, float h) {
        Path line = new Path();
        line.moveTo(x, y);
        line.cubicTo(x + w * .32f, y - h * 1.7f, x + w * .22f, y + h * 1.7f, x + w * .55f, y);
        line.cubicTo(x + w * .8f, y - h * 1.35f, x + w * .76f, y + h * 1.4f, x + w, y);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(4);
        p.setStrokeCap(Paint.Cap.ROUND);
        c.drawPath(line, p);
        p.setStyle(Paint.Style.FILL);
    }

    private static void star(Canvas c, Paint p, float x, float y, float r) {
        Path star = new Path();
        star.moveTo(x, y - r);
        star.quadTo(x + r * .14f, y - r * .14f, x + r, y);
        star.quadTo(x + r * .14f, y + r * .14f, x, y + r);
        star.quadTo(x - r * .14f, y + r * .14f, x - r, y);
        star.quadTo(x - r * .14f, y - r * .14f, x, y - r);
        c.drawPath(star, p);
    }
}
