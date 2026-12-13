package com.shurufa.ime;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/** 首次启动引导：功能介绍 → 启用输入法 → 外观 → 输入记录锁。设置页"关于"里可重新查看。 */
public class OnboardingActivity extends Activity {
    static final String DONE = "onboarded";
    private static final int PAGES = 4;
    private PreludeUi ui;
    private SharedPreferences prefs;
    private InputMethodManager imm;
    private int page;
    private LinearLayout body, dots;
    private TextView back, next;

    static boolean needed(Context c) {
        return !c.getSharedPreferences("settings", MODE_PRIVATE).getBoolean(DONE, false);
    }

    @Override protected void onCreate(Bundle b) {
        ui = new PreludeUi(this);
        setTheme(ui.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(b);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (b != null) page = b.getInt("page", 0);
        getWindow().setStatusBarColor(ui.bg);
        getWindow().setNavigationBarColor(ui.bg);
        if (!ui.dark) getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | 0x10);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        top.setPadding(ui.px(16), ui.px(12), ui.px(12), 0);
        top.addView(ui.pillButton("跳过", 0, new View.OnClickListener() { public void onClick(View v) { finishGuide(); } }));
        root.addView(top);
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(ui.px(24), ui.px(4), ui.px(24), ui.px(24));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.px(16), ui.px(8), ui.px(16), ui.px(16));
        back = ui.pillButton("上一步", 0, new View.OnClickListener() { public void onClick(View v) { go(page - 1); } });
        bar.addView(back, new LinearLayout.LayoutParams(ui.px(96), -2));
        dots = new LinearLayout(this);
        dots.setGravity(Gravity.CENTER);
        bar.addView(dots, new LinearLayout.LayoutParams(0, -2, 1));
        next = ui.pillButton("下一步", 1, new View.OnClickListener() {
            public void onClick(View v) { if (page == PAGES - 1) finishGuide(); else go(page + 1); }
        });
        bar.addView(next, new LinearLayout.LayoutParams(ui.px(96), -2));
        root.addView(bar);
        setContentView(root);
        go(page);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("page", page);
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus && page == 1) go(1);   // 从系统设置或输入法切换框回来：刷新状态
    }

    @Override public void onBackPressed() {
        if (page > 0) go(page - 1); else super.onBackPressed();
    }

    private void go(int p) {
        page = Math.max(0, Math.min(PAGES - 1, p));
        body.removeAllViews();
        switch (page) {
            case 0: welcome(); break;
            case 1: enable(); break;
            case 2: look(); break;
            default: lock(); break;
        }
        back.setVisibility(page == 0 ? View.INVISIBLE : View.VISIBLE);
        next.setText(page == PAGES - 1 ? "完成" : "下一步");
        dots.removeAllViews();
        for (int i = 0; i < PAGES; i++) {
            View d = new View(this);
            d.setBackground(ui.round(i == page ? ui.accent : ui.field, 4));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ui.px(i == page ? 18 : 8), ui.px(8));
            lp.leftMargin = lp.rightMargin = ui.px(3);
            dots.addView(d, lp);
        }
    }

    private void finishGuide() {
        prefs.edit().putBoolean(DONE, true).apply();
        startActivity(new Intent(this, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    // —— 通用块 ——
    private void title(String t, String sub) {
        TextView a = ui.label(t, 28, ui.text, true);
        a.setPadding(0, ui.px(16), 0, ui.px(8));
        body.addView(a);
        if (sub != null) {
            TextView s = ui.label(sub, 15, ui.dim, false);
            s.setLineSpacing(0, 1.25f);
            s.setPadding(0, 0, 0, ui.px(20));
            body.addView(s);
        }
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(ui.round(ui.card, 24));
        c.setPadding(ui.px(16), ui.px(8), ui.px(16), ui.px(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = ui.px(14);
        c.setLayoutParams(lp);
        return c;
    }

    private LinearLayout item(LinearLayout parent, int icon, String t, String sub) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, ui.px(12), 0, ui.px(12));
        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(ui.round(ui.tonal, 14));
        ImageView ic = ui.icon(icon, ui.onTonal, 22);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(ui.px(22), ui.px(22), Gravity.CENTER);
        badge.addView(ic, cp);
        row.addView(badge, new LinearLayout.LayoutParams(ui.px(44), ui.px(44)));
        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        text.setPadding(ui.px(14), 0, 0, 0);
        text.addView(ui.label(t, 16, ui.text, true));
        if (sub != null) {
            TextView s = ui.label(sub, 13, ui.dim, false);
            s.setPadding(0, ui.px(4), 0, 0);
            s.setLineSpacing(0, 1.2f);
            text.addView(s);
        }
        row.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        parent.addView(row);
        return row;
    }

    // —— 1 功能介绍 ——
    private void welcome() {
        ImageView logo = new ImageView(this);
        logo.setImageDrawable(getDrawable(R.mipmap.ic_launcher));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ui.px(72), ui.px(72));
        lp.topMargin = ui.px(12);
        body.addView(logo, lp);
        title("欢迎使用 Prelude", "离线运行的智能中文输入法。几步完成设置，之后都可以在设置里修改。");
        LinearLayout c = card();
        item(c, R.drawable.ic_spark, "智能预测", "整句预测和联想在手机上完成，越用越懂你的表达");
        item(c, R.drawable.ic_keyboard, "多种输入方式", "全键和九键拼音、五笔、手写、英文，表情随候选出现");
        item(c, R.drawable.ic_shield, "隐私优先", "密码框原样输入，隐私模式不记录，输入记录可以加锁");
        item(c, R.drawable.ic_palette, "外观随心", "浅色、深色、多套预设，也可以用自己的图片做皮肤");
        body.addView(c);
    }

    // —— 2 启用输入法 ——
    private int status() {
        String cur = Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        if (cur != null && cur.startsWith(getPackageName() + "/")) return 2;
        List<InputMethodInfo> list = imm.getEnabledInputMethodList();
        for (InputMethodInfo i : list) if (i.getPackageName().equals(getPackageName())) return 1;
        return 0;
    }

    private void enable() {
        int s = status();
        title("启用 Prelude", "Android 要求在系统设置里手动启用第三方输入法。系统会提示输入法可能收集输入内容；Prelude 的学习数据只保存在本机。");
        LinearLayout c = card();
        LinearLayout a = item(c, s >= 1 ? R.drawable.ic_ok : R.drawable.ic_switch_ime, s >= 1 ? "已启用" : "第 1 步：在系统设置中启用", null);
        if (s < 1) a.addView(ui.pillButton("去启用", 1, new View.OnClickListener() {
            public void onClick(View v) { startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)); }
        }));
        LinearLayout b = item(c, s == 2 ? R.drawable.ic_ok : R.drawable.ic_keyboard, s == 2 ? "已设为当前输入法" : "第 2 步：切换为 Prelude", null);
        if (s < 2) b.addView(ui.pillButton("切换", s >= 1 ? 1 : 0, new View.OnClickListener() {
            public void onClick(View v) { imm.showInputMethodPicker(); }
        }));
        body.addView(c);
        if (s == 2) {
            TextView ok = ui.label("设置完成，可以开始使用了。", 14, ui.dim, false);
            ok.setPadding(ui.px(4), 0, 0, 0);
            body.addView(ok);
        }
    }

    // —— 3 外观 ——
    private void look() {
        title("选择外观", "之后可以在“外观”页细调，或者用自己的图片。");
        LinearLayout modes = new LinearLayout(this);
        int mode = PreludeUi.themeMode(this);
        for (int i = 0; i < PreludeUi.THEME_MODES.length; i++) {
            final int m = i;
            TextView chip = ui.pillButton(PreludeUi.THEME_MODES[i], i == mode ? 1 : 2, new View.OnClickListener() {
                public void onClick(View v) {
                    if (m == PreludeUi.themeMode(OnboardingActivity.this)) return;
                    prefs.edit().putInt("theme_mode", m).apply();
                    recreate();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.rightMargin = i < 2 ? ui.px(8) : 0;
            modes.addView(chip, lp);
        }
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-1, -2);
        mp.bottomMargin = ui.px(18);
        body.addView(modes, mp);

        String active = Skin.activeId(this);
        java.util.ArrayList<Skin.Profile> list = new java.util.ArrayList<>();
        list.add(Skin.get(this, Skin.DEFAULT));
        list.addAll(Skin.presets());
        int w = (getResources().getDisplayMetrics().widthPixels - ui.px(48 + 12)) / 2;
        LinearLayout row = null;
        for (int i = 0; i < list.size(); i++) {
            final Skin.Profile p = list.get(i);
            if (i % 2 == 0) {
                row = new LinearLayout(this);
                LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
                rp.bottomMargin = ui.px(12);
                body.addView(row, rp);
            }
            boolean on = p.id.equals(active);
            LinearLayout c = new LinearLayout(this);
            c.setOrientation(LinearLayout.VERTICAL);
            c.setPadding(ui.px(6), ui.px(6), ui.px(6), ui.px(8));
            GradientDrawable bg = ui.round(on ? ui.tonal : ui.card, 18);
            if (on) bg.setStroke(ui.px(2), ui.accent);
            c.setBackground(ui.ripple(bg));
            ImageView img = new ImageView(this);
            img.setImageBitmap(thumbnail(p, w - ui.px(12)));
            img.setAdjustViewBounds(true);
            img.setBackground(ui.round(ui.card, 12));
            img.setClipToOutline(true);
            c.addView(img, new LinearLayout.LayoutParams(-1, -2));
            TextView name = ui.label(p.name, 14, on ? ui.onTonal : ui.text, true);
            name.setPadding(ui.px(4), ui.px(8), 0, 0);
            c.addView(name);
            c.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    int before = ui.palette;
                    Skin.activate(OnboardingActivity.this, p.id);
                    if (p.palette != before) recreate(); else go(2);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            if (i % 2 == 0) lp.rightMargin = ui.px(12);
            row.addView(c, lp);
        }
        if (list.size() % 2 == 1 && row != null) row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
    }

    private Bitmap thumbnail(Skin.Profile p, int width) {
        KeyboardView v = new KeyboardView(this, new KeyboardView.Listener() {
            public void onKey(String code) { }
            public void onCandidate(int index) { }
            public void onTool(String tool) { }
            public void onClip(int index) { }
            public void onStrokes(java.util.List<float[]> strokes, float side) { }
            public float[] keyPrior() { return null; }
            public void onComposeTap(int index) { }
        });
        v.setChinese(true);
        v.setMode("qwerty");
        java.util.ArrayList<String> demo = new java.util.ArrayList<>();
        for (String s : "你好 您好 拟好 你 呢".split(" ")) demo.add(s);
        v.setState("ni'hao", demo);
        v.setPreview(p);
        v.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        v.layout(0, 0, v.getMeasuredWidth(), v.getMeasuredHeight());
        Bitmap b = Bitmap.createBitmap(Math.max(1, v.getMeasuredWidth()), Math.max(1, v.getMeasuredHeight()), Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(b));
        return b;
    }

    // —— 4 输入记录锁 ——
    private void lock() {
        title("保护输入记录", "输入记录和训练数据只保存在本机。设置密码后，查看记录和审阅训练数据前需要验证；也可以用指纹或人脸（系统锁屏验证）。");
        LinearLayout c = card();
        if (RecordLock.hasPassword(this)) {
            item(c, R.drawable.ic_ok, "已设置记录锁密码", "可以在“输入记录”页修改或关闭");
            body.addView(c);
            return;
        }
        final EditText pw = ui.field("密码（至少 4 位）", "");
        final EditText again = ui.field("再输入一次", "");
        for (EditText e : new EditText[]{pw, again}) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            e.setSingleLine(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = ui.px(8);
            c.addView(e, lp);
        }
        final TextView hint = ui.label("", 13, ui.danger, false);
        hint.setPadding(ui.px(4), ui.px(8), 0, ui.px(4));
        c.addView(hint);
        TextView set = ui.pillButton("设置密码", 1, new View.OnClickListener() {
            public void onClick(View v) {
                String a = pw.getText().toString(), b = again.getText().toString();
                if (a.length() < 4) { hint.setText("密码至少 4 位"); return; }
                if (!a.equals(b)) { hint.setText("两次输入不一致"); return; }
                RecordLock.setPassword(OnboardingActivity.this, a);
                go(3);
            }
        });
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
        sp.topMargin = ui.px(4);
        sp.bottomMargin = ui.px(8);
        c.addView(set, sp);
        body.addView(c);
        TextView skip = ui.label("不想设置可以直接点“完成”，以后在“输入记录”页再开。", 13, ui.dim, false);
        skip.setPadding(ui.px(4), 0, 0, 0);
        body.addView(skip);
    }
}
