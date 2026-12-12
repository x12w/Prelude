package com.shurufa.ime;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** 设置：顶部分页（常用 / 输入 / 记录 / 隐私 / 关于），卡片分组；说明只写在具体设置项下。弹窗统一用 PreludeUi。 */
public final class SettingsActivity extends Activity {
    private PreludeUi ui;
    private SharedPreferences prefs;
    private static final String[] TABS = {"设置", "输入法", "输入记录", "关于"};
    private String subMode = null;   // 输入法页里打开的某个输入法
    private int tab = 0;
    private LinearLayout tabBar;
    private FrameLayout content;

    @Override
    protected void onCreate(Bundle b) {
        ui = new PreludeUi(this);
        setTheme(ui.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(b);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        getWindow().setStatusBarColor(ui.bg);
        getWindow().setNavigationBarColor(ui.bg);
        if (!ui.dark) getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | 0x10 /* LIGHT_NAVIGATION_BAR, API 26 */);
        if (b != null) { tab = b.getInt("tab", 0); subMode = b.getString("sub"); }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        LinearLayout tl = new LinearLayout(this);
        tl.setGravity(Gravity.BOTTOM);
        tl.setPadding(ui.px(20), ui.px(28), 0, ui.px(12));
        tl.addView(ui.label("Prelude", 34, ui.text, true));
        TextView ver = ui.label(versionText(), 13, ui.dim, false);
        ver.setPadding(ui.px(10), 0, 0, ui.px(8));
        tl.addView(ver);
        root.addView(tl);

        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        tabBar = new LinearLayout(this);
        tabBar.setPadding(ui.px(14), 0, ui.px(14), ui.px(8));
        hs.addView(tabBar);
        root.addView(hs);

        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        showTab(tab);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); out.putInt("tab", tab); out.putString("sub", subMode); }

    @Override
    public void onBackPressed() {
        if (subMode != null) { subMode = null; showTab(1); } else super.onBackPressed();
    }

    @Override
    protected void onResume() { super.onResume(); showTab(tab); }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && tab == 0) showTab(0); // 输入法选择框关闭后刷新权限状态
    }

    private void showTab(int t) {
        tab = t;
        tabBar.removeAllViews();
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            boolean sel = i == t;
            TextView v = ui.label(TABS[i], 15, sel ? ui.accent : ui.dim, sel);
            v.setGravity(Gravity.CENTER);
            v.setPadding(ui.px(18), ui.px(9), ui.px(18), ui.px(9));
            v.setBackground(ui.ripple(sel ? ui.round(ui.tonal, 100) : ui.round(Color.TRANSPARENT, 100)));
            v.setOnClickListener(new View.OnClickListener() { public void onClick(View x) { if (idx != tab || subMode != null) { subMode = null; showTab(idx); } } });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = ui.px(6);
            tabBar.addView(v, lp);
        }
        content.removeAllViews();
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(ui.px(16), ui.px(4), ui.px(16), ui.px(32));
        switch (t) {
            case 0: buildSettings(page); break;
            case 1: if (subMode == null) buildMethods(page); else buildMethod(page, subMode); break;
            case 2: buildRecords(page); break;
            default: buildAbout(page); break;
        }
        ScrollView sv = new ScrollView(this);
        sv.addView(page);
        content.addView(sv);
    }

    // ================= 页面 =================

    /** 设置：权限 + 全局功能（预测、隐私、按键反馈、数据） */
    private void buildSettings(LinearLayout page) {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        boolean enabled = false;
        for (InputMethodInfo i : imm.getEnabledInputMethodList()) if (i.getPackageName().equals(getPackageName())) enabled = true;
        String cur = Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        boolean current = cur != null && cur.startsWith(getPackageName() + "/");
        page.addView(header("权限"));
        LinearLayout c = card();
        pill(row(c, "启用输入法", null, new View.OnClickListener() {
            public void onClick(View v) { startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)); }
        }), enabled ? "已启用" : "去设置", !enabled);
        divider(c);
        pill(row(c, "设为当前输入法", null, new View.OnClickListener() {
            public void onClick(View v) { ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE)).showInputMethodPicker(); }
        }), current ? "已是当前" : "去切换", !current);
        divider(c);
        EditText edit = new EditText(this);
        edit.setHint("在这里试一试");
        edit.setHintTextColor(ui.dim);
        edit.setTextColor(ui.text);
        edit.setTextSize(16);
        edit.setBackground(null);
        edit.setPadding(ui.px(16), ui.px(14), ui.px(16), ui.px(14));
        c.addView(edit);
        page.addView(c);

        page.addView(header("预测"));
        LinearLayout p = card();
        switchRow(p, "智能预测", "结合上下文重新排序候选词，手写也会参考上文；略增耗电", "neural", true);
        String nnStatus = ShurufaIME.neuralStatus();
        if (nnStatus != null) { divider(p); row(p, "模型状态", nnStatus, null); }
        divider(p);
        switchRow(p, "自动纠错", "按错、漏打、多打时仍给出想要的候选", "correction", true);
        page.addView(p);

        page.addView(header("按键反馈"));
        LinearLayout f = card();
        final String[] vibs = {"关闭", "轻", "中", "强"};
        final TextView vibV = row(f, "振动", null, null);
        vibV.setText(vibs[prefs.getInt("vib", 2)]);
        ((View) vibV.getParent()).setBackground(ui.ripple(null));
        ((View) vibV.getParent()).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                ui.choice("振动", vibs, prefs.getInt("vib", 2), new PreludeUi.OnPick() {
                    public void pick(int i) { prefs.edit().putInt("vib", i).apply(); vibV.setText(vibs[i]); }
                }).show();
            }
        });
        divider(f);
        switchRow(f, "按键音", null, "key_sound", false);
        page.addView(f);

        page.addView(header("隐私"));
        LinearLayout d = card();
        switchRow(d, "隐私模式", "开启后不学习输入习惯、不记录剪贴板。密码框会自动开启", "privacy", false);
        divider(d);
        switchRow(d, "记录剪贴板", "最多 30 条，1 小时后自动删除；密码框和敏感内容不记录", "clip_record", false);
        divider(d);
        final TextView learned = row(d, "清空学习数据", "学习数据只保存在本机", null);
        learned.setText(userModel().wordCount() + enModel().userWords().size() + " 个词");
        ((View) learned.getParent()).setBackground(ui.ripple(null));
        ((View) learned.getParent()).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                ui.dialog("清空学习数据？", "输入法会忘记你常用的中英文词、自造词和输入历史，剪贴板记录也会清除。", null,
                        new PreludeUi.Btn("取消", 0, null),
                        new PreludeUi.Btn("清空", 1, new Runnable() {
                            public void run() {
                                userModel().clear();
                                enModel().clearUser();
                                ShurufaIME.userFile(SettingsActivity.this).delete();
                                ShurufaIME.enUserFile(SettingsActivity.this).delete();
                                new File(getFilesDir(), "clips.txt").delete();
                                showTab(0);
                            }
                        })).show();
            }
        });
        page.addView(d);
    }

    /** 输入法列表：每种输入方式一个条目，点进去是它自己的设置 */
    static final String[][] METHODS = {
            {"qwerty", "全键拼音", "26 键"}, {"t9", "九键拼音", "3×4 数字键"}, {"wubi", "五笔", "86 版"},
            {"hand", "手写", "单字识别"}, {"en", "英文", "中英切换键进入"}};

    private void buildMethods(LinearLayout page) {
        page.addView(header("输入法"));
        LinearLayout c = card();
        String cur = prefs.getString("mode", "qwerty");
        for (int i = 0; i < METHODS.length; i++) {
            if (i > 0) divider(c);
            final String id = METHODS[i][0];
            TextView v = row(c, METHODS[i][1], METHODS[i][2], new View.OnClickListener() {
                public void onClick(View x) { subMode = id; showTab(1); }
            });
            if (id.equals(cur)) pill(v, "当前", true); else v.setText("›");
        }
        page.addView(c);
    }

    private String delayName(String[] names, int[] ms) {
        int cur = prefs.getInt("hw_delay", 800);
        for (int i = 0; i < ms.length; i++) if (ms[i] == cur) return names[i];
        return names[1];
    }

    private void buildMethod(LinearLayout page, final String id) {
        String name = id;
        for (String[] m : METHODS) if (m[0].equals(id)) name = m[1];
        TextView back = ui.label("‹  " + name, 20, ui.text, true);
        back.setPadding(ui.px(8), ui.px(14), 0, ui.px(6));
        back.setBackground(ui.ripple(null));
        back.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { subMode = null; showTab(1); } });
        page.addView(back);
        if (!id.equals("en")) {
            page.addView(header("使用"));
            LinearLayout c = card();
            final boolean isCur = prefs.getString("mode", "qwerty").equals(id);
            TextView v = row(c, "设为中文输入方式", null, isCur ? null : new View.OnClickListener() {
                public void onClick(View x) { prefs.edit().putString("mode", id).apply(); showTab(1); }
            });
            pill(v, isCur ? "当前" : "使用", !isCur);
            page.addView(c);
        }
        LinearLayout o = card();
        switch (id) {
            case "qwerty":
                switchRow(o, "触摸纠错", "按键落在两个键之间时，按拼音规律判断更可能按的键", "touch_prior", true);
                divider(o);
                row(o, "大写", "单击大写键下一个字母大写直接上屏，双击锁定", null);
                divider(o);
                row(o, "分隔符", "长按或上划大写键插入，平时会自动分词", null);
                break;
            case "t9":
                row(o, "选定拼音", "左侧拼音栏点一下，把对应的数字定为这个拼音", null);
                divider(o);
                row(o, "分隔", "数字 1 键插入分隔符", null);
                break;
            case "wubi":
                switchRow(o, "四码唯一自动上屏", null, "wubi_auto4", true);
                divider(o);
                switchRow(o, "显示编码提示", "候选后面显示还要打的编码", "wubi_hint", true);
                break;
            case "hand": {
                final String[] delays = {"0.5 秒", "0.8 秒", "1.2 秒", "1.6 秒"};
                final int[] ms = {500, 800, 1200, 1600};
                final TextView hwV = row(o, "判定延时", "停笔后等待多久把首选上屏", null);
                hwV.setText(delayName(delays, ms));
                ((View) hwV.getParent()).setBackground(ui.ripple(null));
                ((View) hwV.getParent()).setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        int cur = prefs.getInt("hw_delay", 800), sel = 1;
                        for (int i = 0; i < ms.length; i++) if (ms[i] == cur) sel = i;
                        ui.choice("判定延时", delays, sel, new PreludeUi.OnPick() {
                            public void pick(int i) { prefs.edit().putInt("hw_delay", ms[i]).apply(); hwV.setText(delays[i]); }
                        }).show();
                    }
                });
                break;
            }
            case "en":
                switchRow(o, "空格自动改正", "只改明显的拼写错误，你用过的词不改", "en_autocorrect", true);
                divider(o);
                switchRow(o, "句首自动大写", null, "en_autocap", true);
                divider(o);
                switchRow(o, "下一词联想", null, "en_predict", true);
                break;
        }
        page.addView(header("选项"));
        page.addView(o);
    }

    // —— 记录 ——
    private int recTab = 0;
    private String recQuery = "";
    private int recLimit = 100;
    private UserModel fileUser;          // 输入法还没启动时直接读写文件
    private EnglishEngine fileEn;

    /** 忘掉中文词：用户模型计数与引擎里的自造词条一起删除 */
    private void forgetCn(String w) {
        userModel().forgetWord(w);   // 引擎通过 UserModel.Listener 同步删除自造词条
    }

    private UserModel userModel() {
        Engine e = ShurufaIME.engine();
        if (e != null) return e.user;
        if (fileUser == null) {
            fileUser = new UserModel();
            try { fileUser.load(ShurufaIME.userFile(this)); } catch (Exception ignored) { }
        }
        return fileUser;
    }

    private EnglishEngine enModel() {
        EnglishEngine g = ShurufaIME.english();
        if (g != null) return g;
        if (fileEn == null) { fileEn = new EnglishEngine(); fileEn.loadUser(ShurufaIME.enUserFile(this)); }
        return fileEn;
    }

    private void saveRecords() {
        final UserModel u = userModel();
        final EnglishEngine g = enModel();
        new Thread(new Runnable() {
            public void run() {
                try { u.save(ShurufaIME.userFile(SettingsActivity.this)); } catch (Exception ignored) { }
                try { g.save(ShurufaIME.enUserFile(SettingsActivity.this)); } catch (Exception ignored) { }
            }
        }).start();
    }

    private LinearLayout recList;

    private void buildRecords(LinearLayout page) {
        LinearLayout seg = new LinearLayout(this);
        seg.setPadding(0, ui.px(8), 0, ui.px(10));
        String[] names = {"输入历史", "中文词", "英文词"};
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            boolean sel = i == recTab;
            TextView v = ui.label(names[i], 14, sel ? ui.onAccent : ui.text, sel);
            v.setGravity(Gravity.CENTER);
            v.setPadding(0, ui.px(9), 0, ui.px(9));
            v.setBackground(ui.ripple(ui.round(sel ? ui.accent : ui.card, 100)));
            v.setOnClickListener(new View.OnClickListener() {
                public void onClick(View x) { recTab = idx; recLimit = 100; showTab(2); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            lp.rightMargin = i < names.length - 1 ? ui.px(8) : 0;
            seg.addView(v, lp);
        }
        page.addView(seg);
        EditText search = ui.field("搜索", recQuery);
        search.setSingleLine(true);
        search.setBackground(ui.round(ui.card, 100));
        search.setPadding(ui.px(18), ui.px(11), ui.px(18), ui.px(11));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            public void onTextChanged(CharSequence s, int a, int b, int c) { }
            public void afterTextChanged(Editable s) { recQuery = s.toString().trim(); recLimit = 100; fillRecords(); }
        });
        page.addView(search);
        recList = new LinearLayout(this);
        recList.setOrientation(LinearLayout.VERTICAL);
        page.addView(recList);
        fillRecords();
    }

    private void fillRecords() {
        recList.removeAllViews();
        final List<String> labels = new ArrayList<>();
        final List<String> subs = new ArrayList<>();
        final List<Integer> ids = new ArrayList<>();
        if (recTab == 0) {
            List<String> h = userModel().historyNewestFirst();
            for (int i = 0; i < h.size(); i++) if (recQuery.isEmpty() || h.get(i).contains(recQuery)) { labels.add(h.get(i)); subs.add(null); ids.add(i); }
        } else {
            List<Object[]> w = recTab == 1 ? userModel().wordsByCount() : enModel().userWords();
            for (int i = 0; i < w.size(); i++) {
                String s = (String) w.get(i)[0];
                if (!recQuery.isEmpty() && !s.contains(recQuery)) continue;
                double n = (Double) w.get(i)[1];
                labels.add(s);
                subs.add(recTab == 1 && userModel().isPhrase(s) ? "自造词 · " + fmt(n) : fmt(n));
                ids.add(i);
            }
        }
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(ui.px(4), ui.px(14), 0, ui.px(8));
        TextView cnt = ui.label(labels.size() + (recTab == 0 ? " 条" : " 个"), 13, ui.dim, true);
        head.addView(cnt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (!labels.isEmpty() && recQuery.isEmpty()) {
            head.addView(ui.pillButton("全部清空", 2, new View.OnClickListener() {
                public void onClick(View v) {
                    ui.dialog(recTab == 0 ? "清空输入历史？" : "清空学到的词？", recTab == 0 ? "只删除历史记录，不影响常用词排序。" : "这些词不会再被优先推荐。", null,
                            new PreludeUi.Btn("取消", 0, null),
                            new PreludeUi.Btn("清空", 1, new Runnable() {
                                public void run() {
                                    if (recTab == 0) userModel().clearHistory();
                                    else if (recTab == 1) {
                                        for (Object[] w : userModel().wordsByCount()) forgetCn((String) w[0]);
                                        for (String w : new java.util.ArrayList<>(userModel().phrases.keySet())) forgetCn(w);
                                    }
                                    else enModel().clearUser();
                                    saveRecords();
                                    fillRecords();
                                }
                            })).show();
                }
            }));
        }
        recList.addView(head);
        if (labels.isEmpty()) {
            TextView e = ui.label(recQuery.isEmpty() ? (recTab == 0 ? "还没有输入历史" : "还没有学到的词") : "没有匹配的记录", 14, ui.dim, false);
            e.setGravity(Gravity.CENTER);
            e.setPadding(0, ui.px(48), 0, 0);
            recList.addView(e);
            return;
        }
        LinearLayout c = card();
        int shown = Math.min(recLimit, labels.size());
        for (int i = 0; i < shown; i++) {
            if (i > 0) divider(c);
            final int pos = i;
            TextView v = row(c, PreludeUi.ellipsize(labels.get(i), 60), subs.get(i), new View.OnClickListener() {
                public void onClick(View x) { editRecord(labels.get(pos), ids.get(pos)); }
            });
            v.setText(recTab == 0 ? "编辑" : "忘掉");
            v.setTextColor(ui.accent);
            v.setTextSize(14);
        }
        recList.addView(c);
        if (labels.size() > shown) {
            TextView more = ui.pillButton("显示更多", 2, new View.OnClickListener() {
                public void onClick(View v) { recLimit += 200; fillRecords(); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            lp.topMargin = ui.px(12);
            recList.addView(more, lp);
        }
    }

    private static String fmt(double n) { return n >= 10 ? String.valueOf(Math.round(n)) + " 次" : String.format("%.1f 次", n); }

    private void editRecord(final String text, final int id) {
        if (recTab == 0) {
            final EditText f = ui.field("", text);
            f.setMinLines(2);
            ui.dialog("编辑记录", null, f,
                    new PreludeUi.Btn("删除", 0, new Runnable() {
                        public void run() { userModel().removeHistory(id); saveRecords(); fillRecords(); }
                    }),
                    new PreludeUi.Btn("取消", 0, null),
                    new PreludeUi.Btn("保存", 1, new Runnable() {
                        public void run() { userModel().editHistory(id, f.getText().toString()); saveRecords(); fillRecords(); }
                    })).show();
        } else {
            ui.dialog("忘掉「" + PreludeUi.ellipsize(text, 16) + "」？", "它不会再被优先推荐，相关的联想也会删除。", null,
                    new PreludeUi.Btn("取消", 0, null),
                    new PreludeUi.Btn("忘掉", 1, new Runnable() {
                        public void run() {
                            if (recTab == 1) forgetCn(text); else enModel().forget(text);
                            saveRecords();
                            fillRecords();
                        }
                    })).show();
        }
    }

    private void buildAbout(LinearLayout page) {
        page.addView(header("关于"));
        LinearLayout c = card();
        row(c, "版本", null, null).setText(versionText());
        divider(c);
        row(c, "开源组件与数据", null, new View.OnClickListener() {
            public void onClick(View v) {
                ui.textDialog("开源组件与数据",
                        "Prelude 引擎与安卓应用：Apache-2.0\n\n"
                        + "ONNX Runtime 1.22：MIT\n"
                        + "jieba 词典、pypinyin 注音：MIT\n"
                        + "中文评论语料（训练用）：SophonPlus/ChineseNlpCorpus，授权待核实\n"
                        + "五笔 86 码表 rime-wubi：LGPL-3.0\n"
                        + "Zinnia 手写识别算法：BSD\n"
                        + "Tegaki 手写模型 handwriting-zh_CN：LGPL-2.1+\n"
                        + "英文词频 wordfreq：数据 CC BY-SA 4.0（Robyn Speer 等）\n"
                        + "英文二元组：Project Gutenberg 公有领域文本（经 NLTK）\n\n"
                        + "所有输入数据只保存在本机，不上传。").show();
            }
        }).setText("›");
        page.addView(c);
    }

    // ================= 组件 =================

    /** 从安装包读取版本号，便于核对装上的是不是最新包 */
    private String versionText() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName + "（" + pi.versionCode + "）";
        } catch (Exception e) { return ""; }
    }

    private String modeName() {
        String id = prefs.getString("mode", "qwerty");
        for (String[] m : KeyboardView.MODES) if (m[0].equals(id)) return m[1];
        return KeyboardView.MODES[0][1];
    }

    private TextView header(String s) {
        TextView t = ui.label(s, 13, ui.dim, true);
        t.setLetterSpacing(0.04f);
        t.setPadding(ui.px(18), ui.px(20), 0, ui.px(8));
        return t;
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(ui.round(ui.card, 24));
        l.setClipToOutline(true);
        return l;
    }

    private void divider(LinearLayout parent) {
        View v = new View(this);
        v.setBackgroundColor(ui.divider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, ui.px(0.6f)));
        lp.leftMargin = ui.px(16);
        parent.addView(v, lp);
    }

    private LinearLayout textBlock(String title, String summary) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = ui.label(title, 16, ui.text, false);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(t);
        if (summary != null) {
            TextView s = ui.label(summary, 12.5f, ui.dim, false);
            s.setPadding(0, ui.px(3), ui.px(8), 0);
            col.addView(s);
        }
        return col;
    }

    private LinearLayout rowContainer(View.OnClickListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.px(56));
        row.setPadding(ui.px(16), ui.px(12), ui.px(16), ui.px(12));
        if (l != null) {
            row.setOnClickListener(l);
            row.setBackground(ui.ripple(null));
        }
        return row;
    }

    /** 标题 + 右侧值文本，返回值文本以便更新 */
    private TextView row(LinearLayout parent, String title, String summary, View.OnClickListener l) {
        LinearLayout row = rowContainer(l);
        row.addView(textBlock(title, summary), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView v = ui.label("", 15, ui.dim, false);
        row.addView(v);
        parent.addView(row);
        return v;
    }

    /** 胶囊状态标签：待办用色调容器 + 强调色，已完成为普通灰字 */
    private void pill(TextView v, String s, boolean todo) {
        v.setText(s);
        v.setTextColor(todo ? ui.accent : ui.dim);
        if (todo) {
            v.setBackground(ui.round(ui.tonal, 100));
            v.setPadding(ui.px(14), ui.px(6), ui.px(14), ui.px(6));
        }
    }

    private void switchRow(LinearLayout parent, String title, String summary, final String key, boolean def) {
        final Switch sw = new Switch(this);
        LinearLayout row = rowContainer(new View.OnClickListener() {
            public void onClick(View v) { sw.toggle(); }
        });
        row.addView(textBlock(title, summary), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        sw.setChecked(prefs.getBoolean(key, def));
        int[][] st = {{android.R.attr.state_checked}, {}};
        sw.setThumbTintList(new ColorStateList(st, new int[]{0xFFFFFFFF, ui.dark ? 0xFF8A96AA : 0xFFFFFFFF}));
        sw.setTrackTintList(new ColorStateList(st, new int[]{0xFF2F6BFF, ui.dark ? 0xFF3A3A3C : 0xFFCBD5E3}));
        sw.setTrackTintMode(android.graphics.PorterDuff.Mode.SRC);
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean on) {
                prefs.edit().putBoolean(key, on).apply();
                Engine e = ShurufaIME.engine();
                EnglishEngine g = ShurufaIME.english();
                if (key.equals("privacy")) { if (e != null) e.privacy = on; if (g != null) g.privacy = on; }
                if (key.equals("neural") && e != null) e.alpha = on ? 0.3 : 0.0;
                if (key.equals("correction")) { if (e != null) e.correction = on; if (g != null) g.correction = on; }
            }
        });
        row.addView(sw);
        parent.addView(row);
    }

}
