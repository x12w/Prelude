package com.shurufa.ime;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Prelude 统一界面组件：颜色、圆角卡片、胶囊按钮和对话框（替代系统 AlertDialog，保持与键盘一致的风格）。 */
public final class PreludeUi {
    public final Context ctx;
    public final float dp;
    public final boolean dark;
    public final int bg, card, text, dim, accent, onAccent, tonal, divider, field;

    public PreludeUi(Context c) {
        ctx = c;
        dp = c.getResources().getDisplayMetrics().density;
        dark = (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        bg = dark ? 0xFF000000 : 0xFFEEF2F8;
        card = dark ? 0xFF1C1C1E : 0xFFFFFFFF;
        text = dark ? 0xFFF2F2F2 : 0xFF13213F;
        dim = dark ? 0xFF9A9AA0 : 0xFF5E6B82;
        accent = dark ? 0xFF7FB2FF : 0xFF2F6BFF;
        onAccent = dark ? 0xFF0B1630 : 0xFFFFFFFF;
        tonal = dark ? 0xFF1E2A47 : 0xFFDCE6FF;
        divider = dark ? 0xFF2C2C2E : 0xFFE3E9F2;
        field = dark ? 0xFF2C2C2E : 0xFFEEF2F8;
    }

    public int px(float v) { return (int) (v * dp); }

    public GradientDrawable round(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusDp * dp);
        return g;
    }

    public RippleDrawable ripple(android.graphics.drawable.Drawable content) {
        return new RippleDrawable(ColorStateList.valueOf(dark ? 0x22FFFFFF : 0x14000000), content, content == null ? null : round(Color.WHITE, 100));
    }

    public TextView label(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    /** 胶囊按钮：primary 为实心强调色，否则为色调容器 / 纯文字 */
    public TextView pillButton(String s, int style, View.OnClickListener l) {
        TextView b = label(s, 15, style == 1 ? onAccent : style == 2 ? accent : dim, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(px(20), px(10), px(20), px(10));
        b.setMinWidth(px(64));
        if (style == 1) b.setBackground(ripple(round(accent, 100)));
        else if (style == 2) b.setBackground(ripple(round(tonal, 100)));
        else b.setBackground(ripple(round(Color.TRANSPARENT, 100)));
        b.setOnClickListener(l);
        return b;
    }

    public EditText field(String hint, String value) {
        EditText e = new EditText(ctx);
        e.setHint(hint);
        e.setText(value);
        e.setTextColor(text);
        e.setHintTextColor(dim);
        e.setTextSize(16);
        e.setBackground(round(field, 16));
        e.setPadding(px(16), px(12), px(16), px(12));
        return e;
    }

    // ================= 对话框 =================

    public static final class Btn {
        final String text; final int style; final Runnable action;
        public Btn(String t, int s, Runnable a) { text = t; style = s; action = a; }
    }

    /** 标题 + 说明 + 自定义内容 + 右下角按钮（style: 0 文字、1 主按钮、2 色调） */
    public Dialog dialog(String title, String message, View body, Btn... buttons) {
        final Dialog d = new Dialog(ctx);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(round(card, 28));
        box.setPadding(px(24), px(22), px(24), px(16));
        if (title != null) {
            TextView t = label(title, 20, text, true);
            t.setPadding(0, 0, 0, px(message != null || body != null ? 10 : 18));
            box.addView(t);
        }
        if (message != null) {
            TextView m = label(message, 14.5f, dim, false);
            m.setLineSpacing(0, 1.2f);
            m.setPadding(0, 0, 0, px(16));
            box.addView(m);
        }
        if (body != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = px(12);
            box.addView(body, lp);
        }
        if (buttons.length > 0) {
            LinearLayout row = new LinearLayout(ctx);
            row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            for (final Btn b : buttons) {
                TextView v = pillButton(b.text, b.style, new View.OnClickListener() {
                    public void onClick(View x) { d.dismiss(); if (b.action != null) b.action.run(); }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.leftMargin = px(8);
                row.addView(v, lp);
            }
            box.addView(row);
        }
        d.setContentView(box);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout((int) Math.min(ctx.getResources().getDisplayMetrics().widthPixels - px(40), px(420)), ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setDimAmount(dark ? 0.6f : 0.32f);
        }
        return d;
    }

    public interface OnPick { void pick(int index); }

    /** 单选：每行左侧圆形指示，点选即关闭 */
    public Dialog choice(String title, String[] items, int selected, final OnPick l) {
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        final Dialog[] holder = new Dialog[1];
        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            LinearLayout r = new LinearLayout(ctx);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(px(12), px(12), px(12), px(12));
            r.setBackground(ripple(i == selected ? round(tonal, 16) : round(Color.TRANSPARENT, 16)));
            View dot = new View(ctx);
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            if (i == selected) { g.setColor(accent); g.setStroke(px(5), tonal); }
            else { g.setColor(Color.TRANSPARENT); g.setStroke(px(2), dim); }
            dot.setBackground(g);
            r.addView(dot, new LinearLayout.LayoutParams(px(20), px(20)));
            TextView t = label(items[i], 16, i == selected ? accent : text, i == selected);
            t.setPadding(px(14), 0, 0, 0);
            r.addView(t);
            r.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { holder[0].dismiss(); l.pick(idx); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = px(4);
            list.addView(r, lp);
        }
        holder[0] = dialog(title, null, list, new Btn("取消", 0, null));
        return holder[0];
    }

    /** 长文本（可滚动） */
    public Dialog textDialog(String title, String body) {
        ScrollView sv = new ScrollView(ctx);
        TextView t = label(body, 14, dim, false);
        t.setLineSpacing(0, 1.25f);
        sv.addView(t);
        sv.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(360)));
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(360)));
        return dialog(title, null, wrap, new Btn("好", 1, null));
    }

    public static String ellipsize(String s, int max) {
        s = s.replace('\n', ' ');
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

}
