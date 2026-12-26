package com.shurufa.ime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 外观页和首次引导共用。保留一张完整键盘预览，样式选择器仅渲染三枚示例键。 */
final class LookPicker {
    interface OnPick { void pick(Skin.Profile p); }

    private LookPicker() { }

    static KeyboardView preview(Context c, Skin.Profile p) {
        KeyboardView v = new KeyboardView(c, new KeyboardView.Listener() {
            public void onKey(String code) { }
            public void onCandidate(int index) { }
            public void onTool(String tool) { }
            public void onClip(int index) { }
            public void onStrokes(java.util.List<float[]> strokes, float side) { }
            public float[] keyPrior() { return null; }
            public void onComposeTap(int index) { }
        });
        String mode = LanguagePacks.mode(c);
        boolean english = c.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("start_english",false);
        v.setMode(mode);
        v.setChinese(!english);
        LanguageProfile profile = LanguageProfile.get(mode);
        String letters, words;
        if (english) { letters="hel"; words="hello help helpful"; }
        else if (profile!=null) {
            switch (profile.code) {
                case "ja": letters="こんに"; words="こんにちは 今日 今月"; break;
                case "ko": letters="안"; words="안녕 안녕하세요 안내"; break;
                case "es": letters="hol"; words="hola holas"; break;
                case "fr": letters="bon"; words="bonjour bon bonne"; break;
                case "de": letters="hal"; words="hallo halt halten"; break;
                case "pt": letters="ol"; words="olá olha olho"; break;
                case "ru": letters="при"; words="привет пример принять"; break;
                default: letters=""; words="";
            }
        } else {
            letters=mode.equals("wubi") ? "wqvb" : mode.equals("stroke") ? "丿丨丿乛" : mode.equals("zhuyin") ? "ㄋㄧ'ㄏㄠ" : mode.equals("t9") ? "64'426" :
                    mode.endsWith("hand") ? "" : "ni'hao";
            words="你好 您好 你";
        }
        v.setState(letters, java.util.Arrays.asList(words.split(" ")));
        v.setPreview(p);
        return v;
    }

    static Bitmap thumbnail(Context c, Skin.Profile p, int width) {
        return thumbnail(preview(c, p), width);
    }

    private static Bitmap thumbnail(KeyboardView v, int width) {
        v.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        v.layout(0, 0, v.getMeasuredWidth(), v.getMeasuredHeight());
        Bitmap b = Bitmap.createBitmap(Math.max(1, v.getMeasuredWidth()), Math.max(1, v.getMeasuredHeight()), Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(b));
        return b;
    }

    private static ImageView picture(PreludeUi ui, Bitmap b, int radius) {
        ImageView image = new ImageView(ui.ctx);
        image.setImageBitmap(b);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setAdjustViewBounds(true);
        image.setBackground(ui.round(ui.card, radius));
        image.setClipToOutline(true);
        image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return image;
    }

    // 展示顺序与保存的样式编号无关。选颜色保留当前键形，选键形保留当前颜色。
    private static final int[] ORDER = {Skin.PORCELAIN, Skin.LETTER, Skin.BARE, Skin.GRID,
            Skin.BONBON, Skin.TYPEWRITER, Skin.PIXEL, Skin.NEON,
            Skin.FROSTED, Skin.LIQUID, Skin.MECHANICAL, Skin.CONTRAST, 0, 1, 2, 3, Skin.CLASSIC};

    static LinearLayout styleCards(Context c, PreludeUi ui, String activeId, int width, final OnPick pick) {
        LinearLayout list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        Skin.Profile active = Skin.get(c, activeId);
        if (active == null) active = Skin.get(c, Skin.DEFAULT);
        int current = active.style >= 0 && active.style < Skin.STYLES.length ? active.style : 0;
        KeyboardView board = preview(c, active);
        list.addView(picture(ui, thumbnail(board, width), 16), new LinearLayout.LayoutParams(-1, -2));
        int columns = width >= ui.px(292) ? 4 : 3;
        int perLine = width >= ui.px(288) ? 8 : 6;
        for (int start = 0; start < PreludeUi.COLORS.length; start += perLine) {
            list.addView(swatches(c, ui, current, active.builtin() ? ui.palette : -1, pick, start, perLine),
                    new LinearLayout.LayoutParams(-1, ui.px(43)));
        }

        LinearLayout row = null;
        for (int i = 0; i < ORDER.length; i++) {
            if (i % columns == 0) {
                row = new LinearLayout(c);
                LinearLayout.LayoutParams line = new LinearLayout.LayoutParams(-1, -2);
                line.bottomMargin = ui.px(8);
                list.addView(row, line);
            }
            int style = ORDER[i];
            boolean selected = active.builtin() && style == current;
            final Skin.Profile p = Skin.get(c, Skin.presetId(style, Skin.galleryPalette(c, style, ui.palette)));
            LinearLayout card = new LinearLayout(c);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            card.setPadding(ui.px(5), ui.px(5), ui.px(5), ui.px(6));
            GradientDrawable bg = ui.round(selected ? ui.tonal : ui.card, 16);
            if (selected) bg.setStroke(ui.px(2), ui.accent);
            card.setBackground(ui.ripple(bg));
            card.setSelected(selected);
            card.setContentDescription(I18n.t(Skin.STYLES[style]));
            card.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { pick.pick(p); }
            });
            ImageView sample = picture(ui, board.styleSample(p), 11);
            sample.setMaxWidth(ui.px(122));
            card.addView(sample, new LinearLayout.LayoutParams(-2, -2));
            TextView label = ui.label(I18n.t(Skin.STYLES[style]), 14, selected ? ui.onTonal : ui.text, selected);
            label.setGravity(Gravity.CENTER);
            label.setPadding(0, ui.px(4), 0, 0);
            ui.fitLines(label, 11, 14, 2);
            card.addView(label, new LinearLayout.LayoutParams(-1, -2, 1));
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, -1, 1);
            if (i % columns != columns-1) cell.rightMargin = ui.px(6);
            row.addView(card, cell);
            if (i == ORDER.length-1 && i%columns < columns-1) {
                // All cells must match the row height. A fixed-height spacer
                // can otherwise become the only height source on the last row.
                int missing = columns - 1 - i % columns;
                LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(0, -1, missing);
                gap.rightMargin = (missing - 1) * ui.px(6);
                row.addView(new android.widget.Space(c), gap);
            }
        }
        return list;
    }

    private static LinearLayout swatches(Context c, PreludeUi ui, int style, int selected,
                                          final OnPick pick, int start, int count) {
        LinearLayout dots = new LinearLayout(c);
        dots.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = start; i < Math.min(PreludeUi.COLORS.length, start+count); ++i) {
            final Skin.Profile p = Skin.get(c, Skin.presetId(style, i));
            boolean sel = p.palette == selected;
            FrameLayout cell = new FrameLayout(c);
            FrameLayout swatch = new FrameLayout(c);
            GradientDrawable ring = new GradientDrawable();
            ring.setShape(GradientDrawable.OVAL);
            ring.setColor(0);
            if (sel) ring.setStroke(ui.px(2), ui.text);
            swatch.setBackground(ring);
            cell.addView(swatch, new FrameLayout.LayoutParams(ui.px(30), ui.px(30), Gravity.CENTER));
            View dot = new View(c);
            GradientDrawable fill = new GradientDrawable();
            fill.setShape(GradientDrawable.OVAL);
            fill.setColor(ui.swatch(p.palette));
            dot.setBackground(fill);
            swatch.addView(dot, new FrameLayout.LayoutParams(ui.px(22), ui.px(22), Gravity.CENTER));
            cell.setSelected(sel);
            cell.setContentDescription(p.name);
            cell.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { pick.pick(p); } });
            dots.addView(cell, new LinearLayout.LayoutParams(0, ui.px(42), 1));
        }
        if (start+count > PreludeUi.COLORS.length)
            dots.addView(new android.widget.Space(c), new LinearLayout.LayoutParams(0, 1, start+count-PreludeUi.COLORS.length));
        return dots;
    }
}
