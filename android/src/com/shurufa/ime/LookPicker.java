package com.shurufa.ime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 外观页和首次引导共用。保留一张完整键盘预览，样式选择器仅渲染三枚示例键。 */
final class LookPicker {
    interface OnPick { void pick(Skin.Profile p); }

    private LookPicker() { }

    private static KeyboardView sample(Context c) {
        return new KeyboardView(c, new KeyboardView.Listener() {
            public void onKey(String code) { }
            public void onCandidate(int index) { }
            public void onTool(String tool) { }
            public void onClip(int index) { }
            public void onStrokes(java.util.List<float[]> strokes, float side) { }
            public float[] keyPrior() { return null; }
            public void onComposeTap(int index) { }
        });
    }

    static ImageView extension(PreludeUi ui, String mode, KeyboardExtension layout, KeyboardExtension style) {
        KeyboardView keys = sample(ui.ctx);
        keys.setStillPreview();
        keys.setMode("english".equals(mode) ? "qwerty" : mode);
        keys.setChinese(!"english".equals(mode));
        keys.useExtensions(layout, style);
        if (style == null) keys.reloadSkin();
        int width = Math.min(ui.px(520), ui.ctx.getResources().getDisplayMetrics().widthPixels - ui.px(44));
        return picture(ui, thumbnail(keys, Math.max(ui.px(260), width)), 16);
    }

    static KeyboardView preview(Context c, Skin.Profile p) {
        KeyboardView v = sample(c);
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
        LinearLayout.LayoutParams top = new LinearLayout.LayoutParams(-1, -2);
        if (Skin.fixed(current)) top.bottomMargin = ui.px(10);
        list.addView(picture(ui, thumbnail(board, width), 16), top);
        int columns = width >= ui.px(292) ? 4 : 3;
        int perLine = width >= ui.px(288) ? 8 : 6;
        // 风格预设自带颜色，使用时不显示配色圆点。
        for (int start = 0; !Skin.fixed(current) && start < PreludeUi.COLORS.length; start += perLine) {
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
            card.setTag("appearance.style." + style);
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

    static int groupOf(int style) {
        return Skin.fixed(style) ? PresetLooks.SHAPES[style - Skin.FIRST_PRESET][PresetLooks.GROUP] : -1;
    }

    // Custom profiles store the same stable style ids as the gallery. Keep
    // the group selector independent of the order of future additions.
    static void chooseStyle(final PreludeUi ui, final int current, final PreludeUi.OnPick pick) {
        final String[] groups = new String[PresetLooks.GROUPS.length + 1];
        groups[0] = "配色与按键样式";
        System.arraycopy(PresetLooks.GROUPS, 0, groups, 1, PresetLooks.GROUPS.length);
        ui.choice(I18n.t("按键样式"), groups, groupOf(current) + 1, new PreludeUi.OnPick() {
            public void pick(int index) {
                final java.util.ArrayList<Integer> styles = new java.util.ArrayList<>();
                for (int i = 0; i < Skin.STYLES.length; i++)
                    if (groupOf(i) == index - 1) styles.add(i);
                String[] names = new String[styles.size()];
                for (int i = 0; i < names.length; i++) names[i] = Skin.STYLES[styles.get(i)];
                ui.choice(I18n.t(groups[index]), names, styles.indexOf(current), new PreludeUi.OnPick() {
                    public void pick(int i) { pick.pick(styles.get(i)); }
                }).show();
            }
        }).show();
    }

    /** 风格预设：一排分组，下面只列选中分组的键盘缩略图。切换分组不重建整页。 */
    static LinearLayout presetCards(final Context c, final PreludeUi ui, String activeId, final int width, int group,
                                    final OnPick pick, final PreludeUi.OnPick groupPick) {
        LinearLayout list = new LinearLayout(c);
        list.setOrientation(LinearLayout.VERTICAL);
        final Skin.Profile active = Skin.get(c, activeId);
        if (group < 0 || group >= PresetLooks.GROUPS.length)
            group = active == null ? 0 : Math.max(0, groupOf(active.style));
        final KeyboardView board = preview(c, active == null ? Skin.get(c, Skin.DEFAULT) : active);
        board.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        board.layout(0, 0, board.getMeasuredWidth(), board.getMeasuredHeight());

        final HorizontalScrollView strip = new HorizontalScrollView(c);
        strip.setHorizontalScrollBarEnabled(false);
        strip.setTag("appearance.presetGroups");
        final LinearLayout chips = new LinearLayout(c);
        strip.addView(chips);
        list.addView(strip, new LinearLayout.LayoutParams(-1, -2));
        final LinearLayout grid = new LinearLayout(c);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(0, ui.px(10), 0, 0);
        list.addView(grid, new LinearLayout.LayoutParams(-1, -2));
        for (int i = 0; i < PresetLooks.GROUPS.length; i++) {
            final int index = i;
            TextView chip = ui.label(I18n.t(PresetLooks.GROUPS[i]), 14, ui.dim, true);
            chip.setTag("appearance.presetGroup." + i);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(ui.px(14), 0, ui.px(14), 0);
            chip.setMinHeight(ui.px(46));
            LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(-2, -2);
            at.rightMargin = ui.px(8);
            chips.addView(chip, at);
            chip.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (v.isSelected()) return;
                    groupPick.pick(index);
                    mark(ui, chips, index);
                    strip.smoothScrollTo(v.getLeft() - (strip.getWidth() - v.getWidth()) / 2, 0);
                    fill(c, ui, grid, board, active, width, index, pick);
                }
            });
        }
        mark(ui, chips, group);
        fill(c, ui, grid, board, active, width, group, pick);
        final View chosen = chips.getChildAt(group);
        strip.post(new Runnable() { public void run() {
            strip.scrollTo(chosen.getLeft() - (strip.getWidth() - chosen.getWidth()) / 2, 0);
        } });
        return list;
    }

    private static void mark(PreludeUi ui, LinearLayout chips, int group) {
        for (int i = 0; i < chips.getChildCount(); i++) {
            TextView chip = (TextView) chips.getChildAt(i);
            boolean on = i == group;
            chip.setSelected(on);
            chip.setTextColor(on ? ui.onAccent : ui.text);
            chip.setBackground(ui.ripple(ui.round(on ? ui.accent : ui.card, 20)));
        }
    }

    private static void fill(Context c, final PreludeUi ui, final LinearLayout grid, final KeyboardView board,
                             Skin.Profile active, int width, int group, final OnPick pick) {
        grid.removeAllViews();
        final int columns = width >= ui.px(560) ? 3 : 2, gap = ui.px(8), edge = ui.px(5);
        final int cell = Math.max(edge * 2 + 1, (width - gap * (columns - 1)) / columns), wide = cell - edge * 2;
        final int high = Math.max(1, Math.round(board.getHeight() * (float) wide / Math.max(1, board.getWidth())));
        final java.util.List<ImageView> images = new java.util.ArrayList<>();
        final java.util.List<Skin.Profile> profiles = new java.util.ArrayList<>();
        LinearLayout row = null;
        int n = 0;
        for (int style = Skin.FIRST_PRESET; style < Skin.STYLES.length; style++) {
            if (groupOf(style) != group) continue;
            if (n % columns == 0) {
                row = new LinearLayout(c);
                LinearLayout.LayoutParams line = new LinearLayout.LayoutParams(-1, -2);
                line.bottomMargin = gap;
                grid.addView(row, line);
            }
            final Skin.Profile p = Skin.get(c, Skin.presetId(style, ui.palette));
            boolean on = active != null && active.builtin() && active.style == style;
            LinearLayout card = new LinearLayout(c);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(edge, edge, edge, ui.px(7));
            GradientDrawable bg = ui.round(on ? ui.tonal : ui.card, 16);
            if (on) bg.setStroke(ui.px(2), ui.accent);
            card.setBackground(ui.ripple(bg));
            card.setSelected(on);
            card.setTag("appearance.preset." + style);
            card.setContentDescription(p.name);
            card.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { pick.pick(p); } });
            ImageView image = new ImageView(c);
            image.setBackground(ui.round(PresetMaterial.palette(style, ui.dark)[EditionLooks.DECK], 11));
            image.setClipToOutline(true);
            image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            card.addView(image, new LinearLayout.LayoutParams(wide, high));
            images.add(image);
            profiles.add(p);
            TextView label = ui.label(p.name, 14, on ? ui.onTonal : ui.text, on);
            label.setGravity(Gravity.CENTER);
            label.setPadding(0, ui.px(6), 0, 0);
            ui.fitLines(label, 11, 14, 2);
            // Let the longest translated label set the height of the row.
            // Centre shorter captions without stretching their keyboard images.
            card.addView(label, new LinearLayout.LayoutParams(-1, -2, 1));
            LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(cell, -1);
            if (n % columns != columns - 1) at.rightMargin = gap;
            row.addView(card, at);
            n++;
        }
        // 逐张绘制，切换分组时先出现卡片，不等全部画完。
        final Object token = new Object();
        grid.setTag(token);
        grid.post(new Runnable() {
            int next;
            public void run() {
                if (grid.getTag() != token || next >= images.size()) return;
                board.setPreview(profiles.get(next));
                Bitmap b = Bitmap.createBitmap(wide, high, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(b);
                canvas.scale(wide / (float) Math.max(1, board.getWidth()), high / (float) Math.max(1, board.getHeight()));
                board.draw(canvas);
                images.get(next++).setImageBitmap(b);
                grid.post(this);
            }
        });
    }
}
