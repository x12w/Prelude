package com.shurufa.ime;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/** 设置页：分"开始使用 / 常用 / 学习与隐私"三层，界面全部代码构建。 */
public final class SettingsActivity extends Activity {
    private TextView status, learned;
    private float dp;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        final SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = (int) (20 * dp);
        root.setPadding(p, p, p, p);

        TextView title = text("智能拼音 · 测试版", 24);
        root.addView(title);
        root.addView(text("离线预测：n-gram + 用户习惯学习 + 小型 Transformer 重排", 13));

        root.addView(section("开始使用"));
        status = text("", 14);
        root.addView(status);
        root.addView(button("1. 在系统设置中启用输入法", new View.OnClickListener() {
            public void onClick(View v) { startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)); }
        }));
        root.addView(button("2. 切换到本输入法", new View.OnClickListener() {
            public void onClick(View v) {
                ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE)).showInputMethodPicker();
            }
        }));
        EditText test = new EditText(this);
        test.setHint("在这里试打字，例如 fuwutaidufeichanghao");
        root.addView(test);

        root.addView(section("常用"));
        root.addView(toggle("神经网络重排（更准，稍慢）", prefs, "neural", true));

        root.addView(section("学习与隐私"));
        root.addView(toggle("隐私模式（不学习、不记录）", prefs, "privacy", false));
        root.addView(text("密码框和要求不学习的应用（如无痕浏览）会自动进入隐私模式。学习数据只保存在本机。", 12));
        learned = text("", 13);
        root.addView(learned);
        root.addView(button("清空学习数据", new View.OnClickListener() {
            public void onClick(View v) {
                Engine e = ShurufaIME.engine();
                if (e != null) e.user.clear();
                ShurufaIME.userFile(SettingsActivity.this).delete();
                refresh();
            }
        }));

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        boolean enabled = false;
        for (InputMethodInfo i : imm.getEnabledInputMethodList()) {
            if (i.getPackageName().equals(getPackageName())) enabled = true;
        }
        status.setText(enabled ? "✓ 已启用" : "尚未启用：请先完成第 1 步");
        Engine e = ShurufaIME.engine();
        learned.setText(e == null ? "学习数据：输入法尚未加载" : "已学习词语：" + e.user.wordCount() + "，造词：" + e.user.phrases.size());
    }

    private TextView text(String s, int sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setPadding(0, (int) (4 * dp), 0, (int) (4 * dp));
        return t;
    }

    private TextView section(String s) {
        TextView t = text(s, 15);
        t.setPadding(0, (int) (20 * dp), 0, (int) (6 * dp));
        t.setTextColor(0xFF2F6FED);
        return t;
    }

    private Button button(String s, View.OnClickListener l) {
        Button btn = new Button(this);
        btn.setText(s);
        btn.setAllCaps(false);
        btn.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        btn.setOnClickListener(l);
        return btn;
    }

    private Switch toggle(String s, final SharedPreferences prefs, final String key, boolean def) {
        Switch sw = new Switch(this);
        sw.setText(s);
        sw.setTextSize(15);
        sw.setPadding(0, (int) (8 * dp), 0, (int) (8 * dp));
        sw.setChecked(prefs.getBoolean(key, def));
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
        return sw;
    }
}
