package com.shurufa.ime;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/** 设置页：卡片分组。说明文字只出现在对应设置项下面，不在页面顶部堆信息。 */
public final class SettingsActivity extends Activity {
    private float dp;
    private boolean dark;
    private int bg, card, text, dim, accent, tonal, divider;
    private LinearLayout setupCard;
    private TextView step1, step2, learnedValue;

    @Override
    protected void onCreate(Bundle b) {
        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        setTheme(dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        // Prelude 品牌色（与键盘主题一致：浅色蓝调、深色中性灰 + 蓝色点缀）
        bg = dark ? 0xFF000000 : 0xFFEEF2F8;
        card = dark ? 0xFF1C1C1E : 0xFFFFFFFF;
        text = dark ? 0xFFF2F2F2 : 0xFF13213F;
        dim = dark ? 0xFF9A9AA0 : 0xFF5E6B82;
        accent = dark ? 0xFF7FB2FF : 0xFF2F6BFF;
        tonal = dark ? 0xFF1E2A47 : 0xFFDCE6FF;
        divider = dark ? 0xFF2C2C2E : 0xFFE3E9F2;
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        if (!dark) getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | 0x10 /* LIGHT_NAVIGATION_BAR, API 26 */);

        final SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(px(16), px(28), px(16), px(32));

        TextView title = new TextView(this);
        title.setText("Prelude");
        title.setTextSize(34);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setTextColor(text);
        title.setPadding(px(4), px(8), 0, px(16));
        root.addView(title);

        // 开始使用：全部完成后自动隐藏
        setupCard = card();
        step1 = row(setupCard, "启用输入法", null, new View.OnClickListener() {
            public void onClick(View v) { startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)); }
        });
        divider(setupCard);
        step2 = row(setupCard, "切换为当前输入法", null, new View.OnClickListener() {
            public void onClick(View v) {
                ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE)).showInputMethodPicker();
            }
        });
        root.addView(header("开始使用"));
        root.addView(setupCard);

        // 试一试
        LinearLayout tryCard = card();
        EditText edit = new EditText(this);
        edit.setHint("试试输入 nihao");
        edit.setHintTextColor(dim);
        edit.setTextColor(text);
        edit.setTextSize(17);
        edit.setBackground(null);
        edit.setPadding(px(16), px(14), px(16), px(14));
        tryCard.addView(edit);
        root.addView(header("试一试"));
        root.addView(tryCard);

        LinearLayout input = card();
        modeValue = row(input, "输入方式", null, new View.OnClickListener() {
            public void onClick(View v) { pickMode(); }
        });
        divider(input);
        switchRow(input, "智能预测", "结合上下文重新排序候选词，更准确，略增耗电", prefs, "neural", true);
        root.addView(header("输入"));
        root.addView(input);

        LinearLayout privacy = card();
        switchRow(privacy, "隐私模式", "开启后不学习输入习惯、不记录剪贴板。密码框会自动开启", prefs, "privacy", false);
        divider(privacy);
        learnedValue = row(privacy, "清空学习数据", "学习数据只保存在本机", new View.OnClickListener() {
            public void onClick(View v) { confirmClear(); }
        });
        root.addView(header("隐私"));
        root.addView(privacy);

        LinearLayout about = card();
        TextView ver = row(about, "版本", null, null);
        ver.setText("0.1.4 测试版");
        root.addView(header("关于"));
        root.addView(about);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(bg);
        sv.addView(root);
        setContentView(sv);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) refresh(); // 输入法选择框关闭后刷新
    }

    private void refresh() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        boolean enabled = false;
        for (InputMethodInfo i : imm.getEnabledInputMethodList()) if (i.getPackageName().equals(getPackageName())) enabled = true;
        String cur = Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        boolean current = cur != null && cur.startsWith(getPackageName() + "/");
        pill(step1, enabled ? "已完成" : "去设置", !enabled);
        pill(step2, current ? "已完成" : "去切换", !current);
        View h = (View) setupCard.getTag();
        int vis = enabled && current ? View.GONE : View.VISIBLE;
        setupCard.setVisibility(vis);
        if (h != null) h.setVisibility(vis);
        Engine e = ShurufaIME.engine();
        learnedValue.setText(e == null ? "" : e.user.wordCount() + " 个词");
        modeValue.setText(modeName(getSharedPreferences("settings", MODE_PRIVATE).getString("mode", "qwerty")));
    }

    /** 胶囊状态标签：待办用色调容器 + 强调色，已完成为普通灰字 */
    private void pill(TextView v, String s, boolean todo) {
        v.setText(s);
        v.setTextColor(todo ? accent : dim);
        if (todo) {
            GradientDrawable g = new GradientDrawable();
            g.setColor(tonal);
            g.setCornerRadius(100 * dp);
            v.setBackground(g);
            v.setPadding(px(14), px(6), px(14), px(6));
        } else {
            v.setBackground(null);
            v.setPadding(0, 0, 0, 0);
        }
    }

    private TextView modeValue;

    private String modeName(String id) {
        for (String[] m : KeyboardView.MODES) if (m[0].equals(id)) return m[1];
        return KeyboardView.MODES[0][1];
    }

    private void pickMode() {
        final SharedPreferences p = getSharedPreferences("settings", MODE_PRIVATE);
        String cur = p.getString("mode", "qwerty");
        String[] names = new String[KeyboardView.MODES.length];
        int sel = 0;
        for (int i = 0; i < names.length; i++) { names[i] = KeyboardView.MODES[i][1]; if (KeyboardView.MODES[i][0].equals(cur)) sel = i; }
        new AlertDialog.Builder(this)
                .setTitle("输入方式")
                .setSingleChoiceItems(names, sel, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        p.edit().putString("mode", KeyboardView.MODES[w][0]).apply();
                        refresh();
                        d.dismiss();
                    }
                })
                .show();
    }

    private void confirmClear() {
        new AlertDialog.Builder(this)
                .setTitle("清空学习数据？")
                .setMessage("输入法会忘记你常用的词和自造词，剪贴板记录也会被清除。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        Engine e = ShurufaIME.engine();
                        if (e != null) e.user.clear();
                        ShurufaIME.userFile(SettingsActivity.this).delete();
                        new java.io.File(getFilesDir(), "clips.txt").delete();
                        refresh();
                    }
                })
                .show();
    }

    // ================= 组件 =================

    private int px(float v) { return (int) (v * dp); }

    private TextView lastHeader;

    private TextView header(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(13);
        t.setTextColor(dim);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setLetterSpacing(0.04f);
        t.setPadding(px(18), px(22), 0, px(8));
        if (s.equals("开始使用")) setupCard.setTag(t);
        lastHeader = t;
        return t;
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable();
        g.setColor(card);
        g.setCornerRadius(24 * dp);
        l.setBackground(g);
        l.setClipToOutline(true);
        return l;
    }

    private void divider(LinearLayout parent) {
        View v = new View(this);
        v.setBackgroundColor(divider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, px(0.6f)));
        lp.leftMargin = px(16);
        parent.addView(v, lp);
    }

    private LinearLayout textBlock(String title, String summary) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(16);
        t.setTextColor(text);
        col.addView(t);
        if (summary != null) {
            TextView s = new TextView(this);
            s.setText(summary);
            s.setTextSize(12.5f);
            s.setTextColor(dim);
            s.setPadding(0, px(3), px(8), 0);
            col.addView(s);
        }
        return col;
    }

    private LinearLayout rowContainer(View.OnClickListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(px(56));
        row.setPadding(px(16), px(12), px(16), px(12));
        if (l != null) {
            row.setOnClickListener(l);
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(dark ? 0x22FFFFFF : 0x14000000), null, null));
        }
        return row;
    }

    /** 标题 + 右侧值文本，返回值文本以便更新 */
    private TextView row(LinearLayout parent, String title, String summary, View.OnClickListener l) {
        LinearLayout row = rowContainer(l);
        row.addView(textBlock(title, summary), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView v = new TextView(this);
        v.setTextSize(15);
        v.setTextColor(dim);
        row.addView(v);
        parent.addView(row);
        return v;
    }

    private void switchRow(LinearLayout parent, String title, String summary, final SharedPreferences prefs, final String key, boolean def) {
        final Switch sw = new Switch(this);
        LinearLayout row = rowContainer(new View.OnClickListener() {
            public void onClick(View v) { sw.toggle(); }
        });
        row.addView(textBlock(title, summary), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        sw.setChecked(prefs.getBoolean(key, def));
        int[][] st = {{android.R.attr.state_checked}, {}};
        sw.setThumbTintList(new ColorStateList(st, new int[]{0xFFFFFFFF, dark ? 0xFF8A96AA : 0xFFFFFFFF}));
        sw.setTrackTintList(new ColorStateList(st, new int[]{0xFF2F6BFF, dark ? 0xFF3A3A3C : 0xFFCBD5E3}));
        sw.setTrackTintMode(android.graphics.PorterDuff.Mode.SRC);
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean on) {
                prefs.edit().putBoolean(key, on).apply();
                Engine e = ShurufaIME.engine();
                if (e != null) {
                    if (key.equals("privacy")) e.privacy = on;
                    if (key.equals("neural")) e.alpha = on ? 0.3 : 0.0;
                }
            }
        });
        row.addView(sw);
        parent.addView(row);
    }
}
