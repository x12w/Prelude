package com.shurufa.ime;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** 设置、弹窗与键盘共享色阶。只在配色变化时重新计算。 */
public final class PreludeUi {
    static final String[] COLORS = {"海洋蓝", "青竹绿", "紫藤", "珊瑚橙", "石墨灰", "樱粉", "琥珀", "靛青"};
    private static final int[] DAY = {0xFF195FA8, 0xFF006B60, 0xFF6850A5, 0xFFA74725, 0xFF4A5563, 0xFFA8406A, 0xFF8A5A00, 0xFF3949AB};
    private static final int[] NIGHT = {0xFF9BCCFF, 0xFF78DCC8, 0xFFCFB9FF, 0xFFFFB79C, 0xFFB9C3CF, 0xFFFFB0CC, 0xFFF5BF5A, 0xFFB8C3FF};
    static final String[] THEME_MODES = {"跟随系统", "浅色", "深色"};
    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    final Context ctx;
    final float dp;
    final boolean dark;
    final int palette;
    final int bg, card, text, dim, accent, onAccent, tonal, onTonal, field, surface, danger;
    final int keyboard, key, keyFunc, keyPressed, accentPressed;

    static int paletteOf(Context c) {
        int id = c.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("palette", 0);
        return id >= 0 && id < COLORS.length ? id : 0;
    }

    /** 设置"显示模式"：0 跟随系统 1 浅色 2 深色 */
    static int themeMode(Context c) {
        int m = c.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("theme_mode", 0);
        return m >= 0 && m <= 2 ? m : 0;
    }

    static boolean isDark(Context c) {
        int m = themeMode(c);
        if (m != 0) return m == 2;
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    public PreludeUi(Context c) { this(c, paletteOf(c)); }

    /** 指定配色（外观方案预览用） */
    public PreludeUi(Context c, int pal) {
        ctx = c;
        dp = c.getResources().getDisplayMetrics().density;
        dark = isDark(c);
        palette = pal >= 0 && pal < COLORS.length ? pal : 0;
        accent = swatch(palette);
        onAccent = dark ? blend(Color.BLACK, DAY[palette], .46f) : Color.WHITE;
        tonal = dark ? blend(0xFF0E141B, DAY[palette], .61f) : blend(Color.WHITE, NIGHT[palette], .46f);
        onTonal = dark ? blend(Color.WHITE, accent, .40f) : blend(0xFF101820, accent, .53f);
        text = dark ? 0xFFE7EBF2 : 0xFF18202B;
        dim = dark ? 0xFFB8C2D0 : 0xFF515E6E;
        danger = dark ? 0xFFFFB4AC : 0xFFB52C27;
        bg = dark ? blend(0xFF0F1114, accent, .022f) : blend(Color.WHITE, accent, .028f);
        card = dark ? blend(0xFF191C20, accent, .05f) : blend(0xFFF4F5F8, accent, .037f);
        surface = dark ? blend(0xFF17191D, accent, .07f) : Color.WHITE;
        field = dark ? blend(0xFF191C20, accent, .12f) : blend(0xFFF1F3F6, accent, .065f);
        keyboard = dark ? bg : blend(0xFFEFF1F5, accent, .048f);
        key = dark ? blend(0xFF282C32, accent, .043f) : Color.WHITE;
        keyFunc = dark ? blend(key, accent, .12f) : blend(keyboard, accent, .103f);
        keyPressed = blend(key, accent, dark ? .40f : .30f);
        accentPressed = blend(accent, onAccent, .19f);
    }

    private int swatch(int index) { return (dark ? NIGHT : DAY)[index]; }

    static int blend(int a, int b, float t) {
        return Color.rgb(Math.round(Color.red(a) * (1 - t) + Color.red(b) * t),
                Math.round(Color.green(a) * (1 - t) + Color.green(b) * t),
                Math.round(Color.blue(a) * (1 - t) + Color.blue(b) * t));
    }

    int px(float v) { return Math.round(v * dp); }

    GradientDrawable corners(int color, float topDp, float bottomDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        float t = topDp * dp, b = bottomDp * dp;
        g.setCornerRadii(new float[]{t,t, t,t, b,b, b,b});
        return g;
    }

    GradientDrawable round(int color, float radiusDp) { return corners(color, radiusDp, radiusDp); }

    RippleDrawable ripple(Drawable content) {
        return new RippleDrawable(ColorStateList.valueOf((accent & 0xffffff) | 0x24000000),
                content, content == null ? round(Color.WHITE, 16) : null);
    }

    Drawable glyph(int res, int color, int size) {
        Drawable d = ctx.getDrawable(res).mutate();
        d.setTint(color);
        d.setBounds(0, 0, px(size), px(size));
        return d;
    }

    ImageView icon(int res, int color, int size) {
        ImageView view = new ImageView(ctx);
        view.setImageDrawable(glyph(res, color, size));
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setLayoutParams(new LinearLayout.LayoutParams(px(size), px(size)));
        return view;
    }

    TextView label(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        if (bold) t.setTypeface(MEDIUM);
        return t;
    }

    TextView pillButton(String s, int style, View.OnClickListener l) {
        TextView b = label(s, 15, style == 1 ? onAccent : style == 2 ? accent : dim, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(px(16), px(10), px(16), px(10));
        b.setMinHeight(px(48));
        b.setMinWidth(px(60));
        b.setBackground(ripple(round(style == 1 ? accent : style == 2 ? tonal : Color.TRANSPARENT, 100)));
        b.setOnClickListener(l);
        return b;
    }

    EditText field(String hint, String value) {
        EditText e = new EditText(ctx);
        e.setHint(hint);
        e.setText(value);
        e.setTextColor(text);
        e.setHintTextColor(dim);
        e.setHighlightColor((accent & 0xffffff) | 0x4D000000);
        e.setTextSize(16);
        e.setBackground(round(field, 16));
        e.setMinHeight(px(50));
        e.setPadding(px(16), px(10), px(16), px(10));
        return e;
    }

    static final class Btn {
        final String text;
        final int style;
        final Runnable action;
        Btn(String t, int s, Runnable a) { text = t; style = s; action = a; }
    }

    private final java.util.ArrayList<Dialog> sensitive = new java.util.ArrayList<>();
    void dismissSensitive() {
        for (Dialog d : new java.util.ArrayList<>(sensitive)) d.dismiss();
        sensitive.clear();
    }

    /** 内容可滚动，底部操作在横屏或键盘弹出时仍可触达。 */
    Dialog dialog(String title, String message, View body, Btn... buttons) {
        final Dialog d = new Dialog(ctx);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(corners(surface, 30, 0));
        box.setPadding(px(22), px(12), px(22), px(18));
        View handle = new View(ctx);
        handle.setBackground(round(blend(surface, dim, .58f), 4));
        LinearLayout.LayoutParams grip = new LinearLayout.LayoutParams(px(36), px(4));
        grip.gravity = Gravity.CENTER_HORIZONTAL;
        grip.bottomMargin = px(20);
        box.addView(handle, grip);
        LinearLayout inner = new LinearLayout(ctx);
        inner.setOrientation(LinearLayout.VERTICAL);
        TextView t = label(title, 22, text, true);
        t.setPadding(px(2), 0, 0, px(16));
        inner.addView(t);
        if (message != null) {
            TextView m = label(message, 15, dim, false);
            m.setLineSpacing(0, 1.22f);
            m.setPadding(px(2), 0, 0, px(8));
            inner.addView(m);
        }
        if (body != null) inner.addView(body);
        ScrollView scroll = new ScrollView(ctx);
        scroll.addView(inner);
        box.addView(scroll, new LinearLayout.LayoutParams(-1, -2, 1));
        if (buttons.length > 0) {
            LinearLayout row = new LinearLayout(ctx);
            row.setPadding(0, px(14), 0, 0);
            row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            for (final Btn b : buttons) {
                TextView v = pillButton(b.text, b.style, new View.OnClickListener() {
                    public void onClick(View x) { d.dismiss(); if (b.action != null) b.action.run(); }
                });
                if (buttons.length > 2) v.setPadding(px(6), px(10), px(6), px(10));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(buttons.length > 2 ? 0 : -2, -2, buttons.length > 2 ? 1 : 0);
                lp.leftMargin = px(6);
                row.addView(v, lp);
            }
            box.addView(row);
        }
        d.setContentView(box);
        d.setCanceledOnTouchOutside(true);
        Window w = d.getWindow();
        if (w != null) {
            if (ctx instanceof android.app.Activity && (((android.app.Activity) ctx).getWindow().getAttributes().flags
                    & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
                w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                sensitive.add(d);
                d.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
                    public void onDismiss(android.content.DialogInterface dialog) { sensitive.remove(d); }
                });
            }
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(Math.min(ctx.getResources().getDisplayMetrics().widthPixels, px(560)), ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            w.setDimAmount(dark ? .56f : .32f);
        }
        return d;
    }

    interface OnPick { void pick(int index); }

    Dialog choice(String title, String[] items, int selected, final OnPick l) {
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        final Dialog[] holder = new Dialog[1];
        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            boolean active = i == selected;
            LinearLayout r = new LinearLayout(ctx);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setMinimumHeight(px(56));
            r.setPadding(px(18), px(12), px(18), px(12));
            r.setSelected(active);
            r.setBackground(ripple(corners(active ? tonal : card, i == 0 ? 22 : 5, i == items.length - 1 ? 22 : 5)));
            if (items == COLORS) {
                View dot = new View(ctx);
                dot.setBackground(round(swatch(i), 16));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px(24), px(24));
                lp.rightMargin = px(14);
                r.addView(dot, lp);
            }
            r.addView(label(items[i], 16, active ? onTonal : text, active), new LinearLayout.LayoutParams(0, -2, 1));
            if (active) r.addView(icon(R.drawable.ic_ok, accent, 22));
            r.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { holder[0].dismiss(); l.pick(idx); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = px(3);
            list.addView(r, lp);
        }
        holder[0] = dialog(title, null, list, new Btn("取消", 0, null));
        return holder[0];
    }

    Dialog textDialog(String title, String body) {
        TextView t = label(body, 14, dim, false);
        t.setLineSpacing(0, 1.25f);
        return dialog(title, null, t, new Btn("好", 1, null));
    }

    static String ellipsize(String s, int max) {
        s = s.replace('\n', ' ');
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
