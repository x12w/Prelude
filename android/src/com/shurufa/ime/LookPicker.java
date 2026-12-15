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

/** 内置预设：每种按键样式一张卡（缩略图 + 一排配色圆点），同样式的不同配色不再平铺。设置页和首次引导共用。 */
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
            letters=mode.equals("wubi") ? "wqvb" : mode.equals("t9") ? "64'426" :
                    mode.endsWith("hand") ? "" : "ni'hao";
            words="你好 您好 你";
        }
        v.setState(letters, java.util.Arrays.asList(words.split(" ")));
        v.setPreview(p);
        return v;
    }

    static Bitmap thumbnail(Context c, Skin.Profile p, int width) {
        KeyboardView v = preview(c, p);
        v.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        v.layout(0, 0, v.getMeasuredWidth(), v.getMeasuredHeight());
        Bitmap b = Bitmap.createBitmap(Math.max(1, v.getMeasuredWidth()), Math.max(1, v.getMeasuredHeight()), Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(b));
        return b;
    }

    /** width：卡片内容宽度（像素） */
    static LinearLayout styleCards(final Context c, final PreludeUi ui, String activeId, int width, final OnPick pick) {
        LinearLayout list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        Skin.Profile active = Skin.get(c, activeId);
        for (int style = 0; style < Skin.STYLES.length; style++) {
            boolean here = active != null && active.builtin() && active.style == style
                    && active.palette >= 0 && active.palette < PreludeUi.COLORS.length;
            int shownPalette = here ? active.palette : ui.palette;
            final Skin.Profile rep = Skin.get(c, Skin.presetId(style, shownPalette));
            LinearLayout card = new LinearLayout(c);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(ui.px(12), ui.px(12), ui.px(12), ui.px(12));
            GradientDrawable bg = ui.round(ui.card, 24);
            if (here) bg.setStroke(ui.px(2), ui.accent);
            card.setBackground(ui.ripple(bg));
            ImageView img = new ImageView(c);
            img.setImageBitmap(thumbnail(c, rep, width - ui.px(24)));
            img.setAdjustViewBounds(true);
            img.setScaleType(ImageView.ScaleType.FIT_CENTER);
            img.setBackground(ui.round(ui.card, 16));
            img.setClipToOutline(true);
            LinearLayout head = new LinearLayout(c);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.setPadding(ui.px(4), 0, 0, ui.px(2));
            head.addView(ui.label(I18n.t(Skin.STYLES[style]) + (ui.language.equals("zh") ? I18n.t("样式") : ""), 16, ui.text, true), new LinearLayout.LayoutParams(0, -2, 1));
            // 每张卡预留同样的标记高度，换配色时圆点不会跟着跳动。
            TextView cur = ui.label(I18n.t(PreludeUi.COLORS[shownPalette]), 13, ui.onTonal, true);
            cur.setCompoundDrawables(ui.glyph(R.drawable.ic_ok, ui.onTonal, 16), null, null, null);
            cur.setCompoundDrawablePadding(ui.px(4));
            cur.setContentDescription(I18n.t("使用中，") + rep.name);
            cur.setBackground(ui.round(ui.tonal, 16));
            cur.setPadding(ui.px(10), ui.px(5), ui.px(10), ui.px(5));
            cur.setVisibility(here ? View.VISIBLE : View.INVISIBLE);
            head.addView(cur);
            card.addView(head);
            LinearLayout dots = swatches(c, ui, style, here ? active.palette : -1, pick);
            card.addView(dots, new LinearLayout.LayoutParams(-1, -2));
            // 小屏也先看到可操作的样式和色点，预览随卡片向下展开。
            LinearLayout.LayoutParams preview = new LinearLayout.LayoutParams(-1, -2);
            preview.topMargin = ui.px(8);
            card.addView(img, preview);
            card.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { pick.pick(rep); } });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = ui.px(12);
            list.addView(card, lp);
        }
        return list;
    }

    static LinearLayout swatches(Context c, PreludeUi ui, int style, int selected, final OnPick pick) {
        LinearLayout dots = new LinearLayout(c);
        dots.setGravity(Gravity.CENTER_VERTICAL);
        for (final Skin.Profile p : Skin.presets(style)) {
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
            fill.setColor(new PreludeUi(c, p.palette).accent);
            dot.setBackground(fill);
            swatch.addView(dot, new FrameLayout.LayoutParams(ui.px(22), ui.px(22), Gravity.CENTER));
            cell.setSelected(sel);
            cell.setContentDescription(p.name);
            cell.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { pick.pick(p); } });
            dots.addView(cell, new LinearLayout.LayoutParams(0, ui.px(42), 1));
        }
        return dots;
    }
}
