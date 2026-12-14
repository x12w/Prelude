package com.shurufa.ime;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** 主导航、输入方式子页和本地记录。 */
public final class SettingsActivity extends Activity implements SharedPreferences.OnSharedPreferenceChangeListener {
    private PreludeUi ui;
    private SharedPreferences prefs;
    private InputMethodManager imm;
    private static final String[] TABS = {"设置", "输入法", "输入记录", "外观", "预测引擎"};
    private static final int[] TAB_ICONS = {R.drawable.ic_tune, R.drawable.ic_keyboard, R.drawable.ic_history, R.drawable.ic_palette, R.drawable.ic_spark};
    private String subMode;
    private int tab;
    private LinearLayout top, tabBar;
    private ScrollView content;
    private EditText homeTrial;
    private boolean keyboardVisible;
    private int setupState = -1;
    private TextView modeTitle;
    private TextView lastUpdateCheck;
    private int lookListY;
    private KeyboardArt art;
    private boolean reviewOpen;
    private int reviewReturn = 2;   // 从预测引擎页进入审阅时，返回预测引擎页
    static final int TAB_PREDICTION = 4;
    private PredictionSettings predictions;
    private ReviewPage review;
    private boolean foreground;

    boolean showingPrediction() { return tab == TAB_PREDICTION && foreground && !isFinishing(); }
    boolean showingReview(ReviewPage page) { return review == page && tab == 2 && reviewOpen && recordsUnlocked && foreground && !isFinishing(); }
    void openReview() { reviewReturn = tab == TAB_PREDICTION ? TAB_PREDICTION : 2; reviewOpen = true; showTab(2); }
    void refreshPrediction() {
        if (showingPrediction()) showTab(TAB_PREDICTION, content.getScrollY());
    }

    @Override protected void onCreate(Bundle b) {
        ui = new PreludeUi(this);
        setTheme(ui.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(b);
        if (b == null && OnboardingActivity.needed(this)) {
            startActivity(new Intent(this, OnboardingActivity.class));
            finish();
            return;
        }
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        // 旧版“句首建议”同时控制空白输入框。迁移一次，之后两个开关各自生效。
        if (!prefs.contains("predict_empty"))
            prefs.edit().putBoolean("predict_empty", prefs.getBoolean("predict_start", true)).apply();
        predictions = new PredictionSettings(this, ui);
        PredictionUpdates.onUse(this);
        imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        applyWindowColors();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        if (b == null && getIntent() != null && getIntent().hasExtra("tab")) tab = getIntent().getIntExtra("tab", 0);
        if (b != null) {
            tab = b.getInt("tab", 0);
            subMode = b.getString("sub");
            recTab = b.getInt("records", 0);
            lookEdit = b.getString("look");
            lookListY = b.getInt("lookListY", 0);
            reviewReturn = b.getInt("reviewReturn", 2);
            reviewOpen = tab == 2 && b.getBoolean("review", false);
        }

        if (tab < 0 || tab >= TABS.length) tab = 0;
        final LinearLayout root = column();
        root.setBackgroundColor(ui.bg);
        root.setFocusableInTouchMode(true);
        root.requestFocus();
        top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(top);
        content = new ScrollView(this);
        content.setVerticalScrollBarEnabled(false);
        content.setVerticalFadingEdgeEnabled(true);
        content.setFadingEdgeLength(ui.px(14));
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        tabBar = new LinearLayout(this);
        tabBar.setGravity(Gravity.CENTER_VERTICAL);
        tabBar.setPadding(ui.px(8), ui.px(8), ui.px(8), ui.px(10));
        root.addView(tabBar);
        watchKeyboard(root);
        setContentView(root);
        prefs.registerOnSharedPreferenceChangeListener(this);
        showTab(tab, b == null || tab == 2 ? 0 : b.getInt("scrollY", 0));
    }

    private void watchKeyboard(final View root) {
        // 在系统分发最终边距时就决定底栏的占位，避免收起动画中途再改变 ScrollView 的高度。
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            // adjustResize 可能在 DecorView 消耗 IME 边距，内容视图拿到的高度已经扣除了键盘。
            getWindow().getDecorView().setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    keyboardChanged(root, insets.isVisible(WindowInsets.Type.ime()));
                    return v.onApplyWindowInsets(insets);
                }
            });
        } else {
            root.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
                final Rect visible = new Rect();
                public void onGlobalLayout() {
                    root.getWindowVisibleDisplayFrame(visible);
                    keyboardChanged(root, root.getRootView().getHeight() - visible.bottom > ui.px(140));
                }
            });
        }
    }

    private void keyboardChanged(View root, boolean shown) {
        if (keyboardVisible == shown) return;
        keyboardVisible = shown;
        // 不重建输入框或重置选区。软键盘退出后停止试打光标闪烁，搜索框不受影响。
        if (homeTrial != null && (shown || (homeTrial.hasFocus() && root.isInTouchMode())))
            homeTrial.setCursorVisible(shown);
        tabBar.setVisibility(shown ? View.GONE : View.VISIBLE);
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i != null && AppDownloadService.OPEN.equals(i.getAction())) {
            setIntent(i);
            if (foreground) openDownloadNotice();
            return;
        }
        if (i != null && i.hasExtra("tab")) {
            subMode = null; reviewOpen = false; showTab(i.getIntExtra("tab", 0));
        }
    }

    @Override protected void onDestroy() {
        AppDownloadService.detach(this);
        dismissDownloadProgress();
        if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(this);
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("tab", tab);
        out.putString("sub", subMode);
        out.putInt("records", recTab);
        out.putString("look", lookEdit);
        out.putInt("lookListY", lookListY);
        if (content != null && tab != 2) out.putInt("scrollY", content.getScrollY());
        out.putInt("reviewReturn", reviewReturn);
        out.putBoolean("review", reviewOpen);
    }

    @Override public void onBackPressed() {
        if (reviewOpen) { reviewOpen = false; showTab(reviewReturn); }
        else if (subMode != null) { subMode = null; showTab(1); }
        else if (tab == 3 && lookEdit != null) { lookEdit = null; showTab(3, lookListY); }
        else super.onBackPressed();
    }

    @Override protected void onResume() {
        super.onResume();
        if (content == null) return;  // 首次启动已转到引导页
        foreground = true;
        AppDownloadService.attach(this);
        // 从设置重看引导时复用原 Activity，颜色可能已在引导里改变。
        if (ui.dark != PreludeUi.isDark(this) || ui.palette != PreludeUi.paletteOf(this)) repaintPage();
        if (tab == 0) refreshSetup();
        if (tab == TAB_PREDICTION) predictions.resume();
        if (Feedback.pending(this) > 0) sendFeedback(false);   // 有待发反馈：按退避时间补发
        if (tab == 2) { if (!recordsUnlocked) showTab(2); else if (recList != null) fillRecords(); }
        if (!AppDownloadService.running()) dismissDownloadProgress();
        updateDownloadProgress();
        openDownloadNotice();
    }

    // —— 输入记录锁 ——
    private boolean recordsUnlocked = false;   // 只在本次打开期间有效，离开设置页即重新上锁
    private boolean authPending = false;
    private boolean autoBioTried = false;
    private static final int REQ_UNLOCK = 41, REQ_RESET = 42;

    /** 像认证类应用一样：只要页面失去前台（切到别的应用、下拉通知栏打开别的页面、锁屏），就重新上锁 */
    @Override protected void onPause() {
        super.onPause();
        foreground = false;
        AppDownloadService.detach(this);
        ui.dismissSensitive();
        if (authPending) return;
        autoBioTried = false;
        if (recordsUnlocked) { recordsUnlocked = false; if (tab == 2) showTab(2); }
    }

    private boolean deviceSecure() {
        android.app.KeyguardManager km = (android.app.KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isDeviceSecure();
    }

    /** 系统验证界面：已录入指纹/人脸时优先用生物识别，也可改用锁屏密码 */
    @SuppressWarnings("deprecation")
    private void systemAuth(int req) {
        android.app.KeyguardManager km = (android.app.KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        Intent i = km == null ? null : km.createConfirmDeviceCredentialIntent("验证身份", "用指纹、人脸或锁屏密码查看输入记录");
        if (i == null) { android.widget.Toast.makeText(this, "手机未设置锁屏，无法使用指纹/人脸", android.widget.Toast.LENGTH_SHORT).show(); return; }
        authPending = true;
        startActivityForResult(i, req);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_SIZE) {
            if (res == RESULT_OK) refreshLook();
            return;
        }
        if (req == PredictionSettings.PICK || req == PredictionSettings.PICK_DIRECTORY) {
            if (res == RESULT_OK && data != null && data.getData() != null && tab == TAB_PREDICTION)
                predictions.picked(data.getData(), req == PredictionSettings.PICK_DIRECTORY);
            return;
        }
        if (req >= REQ_IMG && req < REQ_IMG + Skin.SLOTS.length) {
            if (res == RESULT_OK && data != null && data.getData() != null) importSkin(data.getData(), Skin.SLOTS[req - REQ_IMG]);
            return;
        }
        authPending = false;
        if (res != RESULT_OK) return;
        if (req == REQ_UNLOCK) { recordsUnlocked = true; showTab(2); }
        else if (req == REQ_RESET) passwordDialog(true);
    }

    void toast(String s) { android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show(); }

    /** 设置（或重设）记录密码：输两次，至少 4 位 */
    private void passwordDialog(final boolean reset) {
        LinearLayout body = column();
        final EditText a = ui.passwordField("新密码（至少 4 位）"), b = ui.passwordField("再输一次");
        body.addView(a);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = ui.px(10);
        body.addView(b, lp);
        ui.dialog(reset ? "重设记录密码" : "设置记录密码", null, body,
                new PreludeUi.Btn("取消", 0, null),
                new PreludeUi.Btn("确定", 1, new Runnable() {
                    public void run() {
                        String x = a.getText().toString(), y = b.getText().toString();
                        if (x.length() < 4) { toast("密码至少 4 位"); passwordDialog(reset); return; }
                        if (!x.equals(y)) { toast("两次输入不一致"); passwordDialog(reset); return; }
                        RecordLock.setPassword(SettingsActivity.this, x);
                        recordsUnlocked = true;
                        toast("已设置记录密码");
                        showTab(2);
                    }
                })).show();
    }

    private void unlockDialog() {
        final EditText a = ui.passwordField("记录密码");
        ui.dialog("输入记录密码", null, a,
                new PreludeUi.Btn("取消", 0, null),
                new PreludeUi.Btn("解锁", 1, new Runnable() {
                    public void run() {
                        if (RecordLock.check(SettingsActivity.this, a.getText().toString())) { recordsUnlocked = true; showTab(2); }
                        else { toast("密码不对"); unlockDialog(); }
                    }
                })).show();
    }

    // —— 快速输入 ——
    private void buildQuick(LinearLayout page) {
        page.addView(header("快速输入"));
        LinearLayout c = card();
        final List<String> items = QuickText.list(this);
        for (int i = 0; i < items.size(); i++) {
            final int idx = i;
            row(c, R.drawable.ic_text, items.get(i).replace('\n', ' '), null, new View.OnClickListener() {
                public void onClick(View v) { quickDialog(idx); }
            });
        }
        row(c, R.drawable.ic_edit, "添加常用文本", items.isEmpty() ? "邮箱、手机号、地址等，在键盘顶栏一键输入" : null, new View.OnClickListener() {
            public void onClick(View v) { quickDialog(-1); }
        });
        page.addView(c);
    }

    /** 新增（idx < 0）或编辑一条快速输入 */
    private void quickDialog(final int idx) {
        final List<String> items = QuickText.list(this);
        final EditText f = ui.field("例如 name@example.com", idx >= 0 ? items.get(idx) : "");
        f.setMinLines(1);
        f.setMaxLines(4);
        PreludeUi.Btn ok = new PreludeUi.Btn("保存", 1, new Runnable() {
            public void run() {
                String t = f.getText().toString().trim();
                if (t.isEmpty()) return;
                if (idx >= 0) items.set(idx, t); else items.add(t);
                QuickText.save(SettingsActivity.this, items);
                showTab(0);
            }
        });
        if (idx < 0) ui.dialog("添加快速输入", null, f, new PreludeUi.Btn("取消", 0, null), ok).show();
        else ui.dialog("编辑快速输入", null, f, new PreludeUi.Btn("删除", 0, new Runnable() {
            public void run() { items.remove(idx); QuickText.save(SettingsActivity.this, items); showTab(0); }
        }), new PreludeUi.Btn("取消", 0, null), ok).show();
    }

    // —— 外观：多套方案 ——
    private static final int REQ_IMG = 60, REQ_SIZE = 70;
    private KeyboardView preview;
    private String lookEdit;   // 正在编辑的方案 id；null 表示方案列表

    private void applyWindowColors() {
        getWindow().setStatusBarColor(ui.bg);
        getWindow().setNavigationBarColor(ui.bg);
        View decor = getWindow().getDecorView();
        int lights = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | 0x10;
        decor.setSystemUiVisibility((decor.getSystemUiVisibility() & ~lights) | (ui.dark ? 0 : lights));
    }

    private void refreshLook() {
        if (tab != 3 || isFinishing() || isDestroyed()) return;
        repaintPage();
    }

    private void repaintPage() {
        int y = content.getScrollY();
        ui = new PreludeUi(this);
        setTheme(ui.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        applyWindowColors();
        ((View) content.getParent()).setBackgroundColor(ui.bg);
        predictions.setStyle(ui);
        showTab(tab, y);
    }

    private void editLook(String id) {
        if (lookEdit == null) lookListY = content.getScrollY();
        lookEdit = id;
        showTab(3);
    }

    private void buildLook(LinearLayout page) {
        if (lookEdit != null) {
            Skin.Profile p = Skin.get(this, lookEdit);
            if (p != null) { buildLookEdit(page, p); return; }
            lookEdit = null;
        }
        page.addView(header("键盘"));
        LinearLayout disp = card();
        KeyboardLayout keys = KeyboardLayout.read(prefs, prefs.getString("mode", "qwerty"));
        TextView schemes = row(disp, R.drawable.ic_spark, "键位预设", "微信、搜狗、百度、Gboard", new View.OnClickListener() {
            public void onClick(View v) {
                startActivityForResult(new Intent(SettingsActivity.this, KeyboardSizeActivity.class)
                        .putExtra(KeyboardSizeActivity.OPEN_SCHEMES, true), REQ_SIZE);
            }
        });
        schemes.setText(keys.presetName());
        schemes.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        TextView symbols = row(disp, R.drawable.ic_layout_add, "符号映射", keys.symbols.summary(), new View.OnClickListener() {
            public void onClick(View v) {
                startActivityForResult(new Intent(SettingsActivity.this, KeyboardSizeActivity.class)
                        .putExtra(KeyboardSizeActivity.OPEN_SYMBOLS, true), REQ_SIZE);
            }
        });
        symbols.setText("设置");
        symbols.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        TextView dimensions = row(disp, R.drawable.ic_keyboard, "键盘自定义", "尺寸、布局与试打", new View.OnClickListener() {
            public void onClick(View v) {
                startActivityForResult(new Intent(SettingsActivity.this, KeyboardSizeActivity.class), REQ_SIZE);
            }
        });
        dimensions.setText(KeyboardLayout.customized(prefs) ? "自定" : "默认");
        dimensions.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        page.addView(disp);
        page.addView(header("显示"));
        disp = card();
        choiceRow(disp, R.drawable.ic_palette, "显示模式", null, PreludeUi.THEME_MODES, PreludeUi.themeMode(this), new PreludeUi.OnPick() {
            public void pick(int i) {
                if (i == PreludeUi.themeMode(SettingsActivity.this)) return;
                prefs.edit().putInt("theme_mode", i).apply();
                refreshLook();
            }
        });
        choiceRow(disp, R.drawable.ic_tune, "按键字母", null, new String[]{"小写", "大写"},
                prefs.getBoolean("key_upper", false) ? 1 : 0, new PreludeUi.OnPick() {
            public void pick(int i) { prefs.edit().putBoolean("key_upper", i == 1).apply(); }
        });
        page.addView(disp);

        String active = Skin.activeId(this);
        int w = Math.min(ui.px(640), getResources().getDisplayMetrics().widthPixels - ui.px(32));
        page.addView(header("配色与按键样式"));
        page.addView(LookPicker.styleCards(this, ui, active, w, new LookPicker.OnPick() {
            public void pick(Skin.Profile p) { if (!p.id.equals(Skin.activeId(SettingsActivity.this))) applyProfile(p.id); }
        }));
        TextView tip = ui.label("点按圆点切换配色。新建方案可自选背景和按键样式。", 13, ui.dim, false);
        tip.setPadding(ui.px(6), 0, 0, ui.px(4));
        page.addView(tip);

        page.addView(header("我的方案"));
        for (final Skin.Profile p : Skin.all(this)) {
            if (p.preset()) continue;
            final boolean on = p.id.equals(active);
            LinearLayout c = card();
            c.setPadding(ui.px(12), ui.px(12), ui.px(12), ui.px(8));
            ImageView img = new ImageView(this);
            img.setImageBitmap(LookPicker.thumbnail(this, p, w - ui.px(24)));
            img.setAdjustViewBounds(true);
            img.setScaleType(ImageView.ScaleType.FIT_CENTER);
            img.setBackground(ui.round(ui.card, 16));
            img.setClipToOutline(true);
            c.addView(img, new LinearLayout.LayoutParams(-1, -2));
            LinearLayout bar = new LinearLayout(this);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setPadding(ui.px(4), ui.px(10), 0, ui.px(4));
            TextView name = ui.label(p.name, 16, ui.text, true);
            bar.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            if (on) {
                TextView cur = ui.label("使用中", 13, ui.onTonal, true);
                cur.setBackground(ui.round(ui.tonal, 16));
                cur.setPadding(ui.px(11), ui.px(5), ui.px(11), ui.px(5));
                bar.addView(cur);
            } else {
                bar.addView(ui.pillButton("使用", 1, new View.OnClickListener() {
                    public void onClick(View v) { applyProfile(p.id); }
                }));
            }
            LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(-2, -2);
            gap.leftMargin = ui.px(6);
            bar.addView(ui.pillButton("更多", 0, new View.OnClickListener() {
                public void onClick(View v) { profileMenu(p, on); }
            }), gap);
            c.addView(bar);
            c.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { editLook(p.id); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = ui.px(12);
            page.addView(c, lp);
        }
        page.addView(ui.pillButton("新建方案", 1, new View.OnClickListener() {
            public void onClick(View v) { nameDialog("新建方案", "我的方案 " + (Skin.all(SettingsActivity.this).size() - Skin.presets().size()), null, false); }
        }), new LinearLayout.LayoutParams(-1, -2));
    }

    private void applyProfile(String id) {
        Skin.activate(this, id);
        refreshLook();
    }

    private void profileMenu(final Skin.Profile p, boolean on) {
        final java.util.ArrayList<String> opts = new java.util.ArrayList<>();
        if (!on) opts.add("使用");
        if (!p.preset()) opts.add("编辑");
        opts.add("复制");
        if (!p.builtin()) { opts.add("重命名"); opts.add("删除"); }
        ui.choice(p.name, opts.toArray(new String[0]), -1, new PreludeUi.OnPick() {
            public void pick(int i) {
                switch (opts.get(i)) {
                    case "使用": applyProfile(p.id); break;
                    case "编辑": editLook(p.id); break;
                    case "复制": nameDialog("复制方案", p.name + " 副本", p, false); break;
                    case "重命名": nameDialog("重命名", p.name, p, true); break;
                    case "删除": confirmDelete(p); break;
                }
            }
        }).show();
    }

    /** 新建 / 复制（from 为来源）/ 重命名（rename = true） */
    private void nameDialog(String title, String def, final Skin.Profile from, final boolean rename) {
        final EditText f = ui.field("方案名称", def);
        f.setSingleLine(true);
        ui.dialog(title, null, f, new PreludeUi.Btn("取消", 0, null), new PreludeUi.Btn("确定", 1, new Runnable() {
            public void run() {
                String n = f.getText().toString().trim();
                if (n.isEmpty()) n = "未命名";
                if (rename) { from.name = n; Skin.save(SettingsActivity.this, from); refreshLook(); return; }
                Skin.Profile p = Skin.create(SettingsActivity.this, n, from);
                editLook(p.id);
            }
        })).show();
    }

    private void confirmDelete(final Skin.Profile p) {
        ui.dialog("删除\u201c" + p.name + "\u201d？", "方案里的图片会一起删除。正在使用时会切回默认方案。", null,
                new PreludeUi.Btn("取消", 0, null),
                new PreludeUi.Btn("删除", 1, new Runnable() {
                    public void run() {
                        Skin.delete(SettingsActivity.this, p.id);
                        if (lookEdit != null && lookEdit.equals(p.id)) lookEdit = null;
                        refreshLook();
                    }
                })).show();
    }

    /** 选择项：显示当前值，点开单选 */
    private void choiceRow(LinearLayout group, int icon, final String title, String summary, final String[] labels, int index, final PreludeUi.OnPick pick) {
        LinearLayout line = rowContainer(null);
        startRow(line, icon, title, summary);
        final TextView value = ui.label(labels[Math.max(0, Math.min(index, labels.length - 1))], 15, ui.dim, false);
        value.setTag(index);
        line.addView(value);
        line.addView(ui.icon(R.drawable.ic_next, ui.dim, 19));
        line.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                ui.choice(title, labels, (Integer) value.getTag(), new PreludeUi.OnPick() {
                    public void pick(int i) { value.setTag(i); value.setText(labels[i]); pick.pick(i); }
                }).show();
            }
        });
        group.addView(line);
    }

    private static final int[] ALPHAS = {100, 80, 60, 40, 0};

    private void buildLookEdit(LinearLayout page, final Skin.Profile p) {
        final boolean on = p.id.equals(Skin.activeId(this));
        page.addView(header("预览"));
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setBackground(ui.round(ui.card, 24));
        box.setPadding(ui.px(6), ui.px(6), ui.px(6), ui.px(6));
        preview = LookPicker.preview(this, p);
        box.addView(preview, new android.widget.FrameLayout.LayoutParams(-1, -2));
        View shield = new View(this);   // 预览只看不点
        shield.setOnTouchListener(new View.OnTouchListener() { public boolean onTouch(View v, android.view.MotionEvent e) { return true; } });
        box.addView(shield, new android.widget.FrameLayout.LayoutParams(-1, -1));
        page.addView(box);

        page.addView(header("方案"));
        LinearLayout b = card();
        TextView nm = row(b, R.drawable.ic_edit, "名称", null, p.builtin() ? null : new View.OnClickListener() {
            public void onClick(View v) { nameDialog("重命名", p.name, p, true); }
        });
        nm.setText(p.name);
        choiceRow(b, R.drawable.ic_palette, "主题配色", null, PreludeUi.COLORS, p.palette, new PreludeUi.OnPick() {
            public void pick(int i) {
                p.palette = i;
                Skin.save(SettingsActivity.this, p);
                if (on) refreshLook(); else preview.setPreview(p);
            }
        });
        choiceRow(b, R.drawable.ic_tune, "按键样式", null, Skin.STYLES, p.style, new PreludeUi.OnPick() {
            public void pick(int i) {
                p.style = i;
                Skin.save(SettingsActivity.this, p);
                preview.setPreview(p);
            }
        });
        TextView use = row(b, R.drawable.ic_active, on ? "正在使用" : "使用此方案", null, on ? null : new View.OnClickListener() {
            public void onClick(View v) { applyProfile(p.id); }
        });
        if (!on) {
            use.setText("使用");
            use.setTextColor(ui.onAccent);
            use.setPadding(ui.px(14), ui.px(7), ui.px(14), ui.px(7));
            use.setBackground(ui.round(ui.accent, 20));
        }
        page.addView(b);

        if (p.builtin()) {
            LinearLayout d = card();
            row(d, R.drawable.ic_about, "内置方案不能设置图片", "复制一份后可以自定义背景和按键", new View.OnClickListener() {
                public void onClick(View v) { nameDialog("复制方案", p.name + " 副本", p, false); }
            });
            page.addView(d);
            return;
        }
        page.addView(header("图片"));
        LinearLayout k = card();
        for (int i = 0; i < Skin.SLOTS.length; i++) {
            final int slot = i;
            TextView v = row(k, R.drawable.ic_edit, Skin.SLOT_NAMES[i], null, new View.OnClickListener() {
                public void onClick(View x) { skinSlotMenu(p, slot); }
            });
            v.setText(Skin.has(this, p.id, Skin.SLOTS[i]) ? "已设置" : "未设置");
        }
        page.addView(k);

        page.addView(header("按键"));
        LinearLayout t = card();
        int ai = 1;
        for (int i = 0; i < ALPHAS.length; i++) if (ALPHAS[i] == p.keyAlpha) ai = i;
        choiceRow(t, R.drawable.ic_tune, "按键透明度", "有背景图、按键没有单独图片时生效",
                new String[]{"不透明", "80%", "60%", "40%", "全透明"}, ai, new PreludeUi.OnPick() {
                    public void pick(int i) { p.keyAlpha = ALPHAS[i]; Skin.save(SettingsActivity.this, p); preview.setPreview(p); }
                });
        choiceRow(t, R.drawable.ic_text, "按键文字颜色", null, new String[]{"自动（按背景亮度）", "白色", "黑色"}, p.textColor, new PreludeUi.OnPick() {
            public void pick(int i) { p.textColor = i; Skin.save(SettingsActivity.this, p); preview.setPreview(p); }
        });
        page.addView(t);
    }

    private void skinSlotMenu(final Skin.Profile p, final int slot) {
        final String id = Skin.SLOTS[slot];
        String[] opts = Skin.has(this, p.id, id) ? new String[]{"选择图片", "移除图片"} : new String[]{"选择图片"};
        ui.choice(Skin.SLOT_NAMES[slot], opts, -1, new PreludeUi.OnPick() {
            public void pick(int i) {
                if (i == 0) {
                    Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    pick.addCategory(Intent.CATEGORY_OPENABLE);
                    pick.setType("image/*");
                    try { startActivityForResult(pick, REQ_IMG + slot); } catch (Exception e) { toast("没有可用的图片选择器"); }
                } else { Skin.remove(SettingsActivity.this, p.id, id); refreshLook(); }
            }
        }).show();
    }

    private void importSkin(final android.net.Uri uri, final String slot) {
        final String id = lookEdit;
        if (id == null) return;
        new Thread(new Runnable() {
            public void run() {
                String err = null;
                try { Skin.importImage(SettingsActivity.this, uri, id, slot); } catch (Exception e) { err = e.getMessage(); }
                final String msg = err;
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (msg != null) toast("导入失败：" + msg);
                        if (id.equals(lookEdit)) refreshLook();
                    }
                });
            }
        }).start();
    }

    private void buildLocked(LinearLayout page) {
        final boolean has = RecordLock.hasPassword(this);
        final boolean bio = has && prefs.getBoolean("lock_bio", true) && deviceSecure();
        LinearLayout c = card();
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.setPadding(ui.px(24), ui.px(36), ui.px(24), ui.px(24));
        // 徽章：浅色调圆底 + 盾牌
        android.widget.FrameLayout badge = new android.widget.FrameLayout(this);
        android.graphics.drawable.GradientDrawable circle = new android.graphics.drawable.GradientDrawable();
        circle.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        circle.setColor(ui.tonal);
        badge.setBackground(circle);
        badge.addView(ui.icon(R.drawable.ic_shield, ui.onTonal, 38),
                new android.widget.FrameLayout.LayoutParams(ui.px(38), ui.px(38), Gravity.CENTER));
        c.addView(badge, new LinearLayout.LayoutParams(ui.px(84), ui.px(84)));
        TextView t = ui.label(has ? "输入记录已加锁" : "设置记录密码", 22, ui.text, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, ui.px(18), 0, ui.px(8));
        c.addView(t);
        TextView sub = ui.label(has ? "验证后查看输入历史和训练数据" : "查看输入历史和训练数据前需要验证", 14, ui.dim, false);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, 0, 0, ui.px(24));
        c.addView(sub);

        final EditText a = ui.passwordField(has ? "记录密码" : "新密码（至少 4 位）");
        a.setGravity(Gravity.CENTER);
        c.addView(a, new LinearLayout.LayoutParams(-1, -2));
        final EditText b = has ? null : ui.passwordField("再输一次");
        if (b != null) {
            b.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, -2);
            bp.topMargin = ui.px(10);
            c.addView(b, bp);
        }
        final TextView err = ui.label("", 13, ui.danger, false);
        err.setGravity(Gravity.CENTER);
        err.setPadding(0, ui.px(8), 0, ui.px(4));
        err.setVisibility(View.GONE);
        c.addView(err);
        final Runnable submit = new Runnable() {
            public void run() {
                String x = a.getText().toString();
                if (has) {
                    if (RecordLock.check(SettingsActivity.this, x)) { recordsUnlocked = true; showTab(2); return; }
                    a.setText("");
                    err.setText("密码不对，请重试");
                } else {
                    if (x.length() < 4) err.setText("密码至少 4 位");
                    else if (!x.equals(b.getText().toString())) err.setText("两次输入不一致");
                    else {
                        RecordLock.setPassword(SettingsActivity.this, x);
                        recordsUnlocked = true;
                        toast("已设置记录密码");
                        showTab(2);
                        return;
                    }
                }
                err.setVisibility(View.VISIBLE);
            }
        };
        (b != null ? b : a).setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        (b != null ? b : a).setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int id, android.view.KeyEvent e) { submit.run(); return true; }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = ui.px(12);
        c.addView(ui.pillButton(has ? "解锁" : "设置密码", 1, new View.OnClickListener() {
            public void onClick(View v) { submit.run(); }
        }), lp);
        if (bio) {
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(-1, -2);
            bl.topMargin = ui.px(10);
            c.addView(ui.pillButton("使用指纹 / 人脸", 2, new View.OnClickListener() {
                public void onClick(View v) { systemAuth(REQ_UNLOCK); }
            }), bl);
        }
        if (has) {
            LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(-2, -2);
            fl.topMargin = ui.px(6);
            c.addView(ui.pillButton("忘记密码", 0, new View.OnClickListener() {
                public void onClick(View v) { forgotPassword(); }
            }), fl);
        }
        page.addView(c);
        if (bio && !autoBioTried) { autoBioTried = true; systemAuth(REQ_UNLOCK); }
    }

    /** 忘记密码：手机有锁屏就用锁屏验证后重设；否则只能清空记录后重设 */
    private void forgotPassword() {
        if (deviceSecure()) { systemAuth(REQ_RESET); return; }
        ui.dialog("忘记记录密码", "手机没有设置锁屏，无法验证身份。可以清空全部输入记录后重新设置密码。", null,
                new PreludeUi.Btn("取消", 0, null),
                new PreludeUi.Btn("清空并重设", 1, new Runnable() {
                    public void run() {
                        userModel().clear();
                        enModel().clearUser();
                        ShurufaIME.userFile(SettingsActivity.this).delete();
                        ShurufaIME.enUserFile(SettingsActivity.this).delete();
                        clearRecordedClips();
                        PredictionUpdates.onUse(SettingsActivity.this);
                        passwordDialog(true);
                    }
                })).show();
    }

    /** 已解锁的记录页底部：锁的设置 */
    private void buildLockOptions(LinearLayout page) {
        page.addView(header("记录锁"));
        LinearLayout c = card();
        if (deviceSecure()) switchRow(c, R.drawable.ic_shield, "指纹 / 人脸解锁", "也可用锁屏密码验证", "lock_bio", true);
        row(c, R.drawable.ic_edit, "更改记录密码", null, new View.OnClickListener() {
            public void onClick(View v) { passwordDialog(true); }
        });
        row(c, R.drawable.ic_shield, "立即锁定", null, new View.OnClickListener() {
            public void onClick(View v) { recordsUnlocked = false; showTab(2); }
        });
        page.addView(c);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && tab == 0) refreshSetup();
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences p, String key) {
        if (PredictionUpdates.MODEL_DAYS.equals(key) || PredictionUpdates.WORD_DAYS.equals(key)) {
            PredictionUpdates.onUse(this);
            refreshPrediction();   // 更新"下次自动训练"时间
        } else if (ModelUpdates.CHANNEL.equals(key) || OfficialWords.CHANNEL.equals(key)
                || ModelUpdates.DAYS.equals(key) || OfficialWords.DAYS.equals(key)) {
            final boolean model = ModelUpdates.CHANNEL.equals(key) || ModelUpdates.DAYS.equals(key);
            final boolean changedChannel = ModelUpdates.CHANNEL.equals(key) || OfficialWords.CHANNEL.equals(key);
            final Context app = getApplicationContext();
            PredictionUpdates.IO.execute(new Runnable() { public void run() {
                if (changedChannel) {
                    SharedPreferences s = model ? ModelUpdates.state(app) : OfficialWords.state(app);
                    UpdateChecks.clearPending(s.edit()).remove("ok").remove("issue").remove("wait")
                            .remove("wait_baseline").remove("tried").apply();
                }
                PredictionUpdates.schedule(app);
                if (model) ModelUpdates.check(app, false); else OfficialWords.check(app, false);
                runOnUiThread(new Runnable() { public void run() { refreshPrediction(); } });
            } });
        } else if ("neural".equals(key) || "incomplete_rank".equals(key)) {
            refreshPrediction();
        } else if (AppUpdate.BETA.equals(key)) {
            AppDownloadService.clearResult(this);
            refreshLastCheck();
        } else if ("mode".equals(key)) {
            if (tab == 0 && modeTitle != null) {
                modeTitle.setText(modeName());
                art.setMode(prefs.getString("mode", "qwerty"));
            } else if (tab == 1) showTab(1);
        } else if ("privacy".equals(key) && privacySwitch != null) {
            privacySwitch.setChecked(p.getBoolean("privacy", false));
        }
    }

    private void showTab(int t) { showTab(t, 0); }

    private void showTab(int t, int scrollY) {
        if (t < 0 || t >= TABS.length) t = 0;
        if (t != 2) { recordsUnlocked = false; reviewOpen = false; }
        if (!recordsUnlocked || !reviewOpen) review = null;
        if (!recordsUnlocked) {
            ui.dismissSensitive();
            recQuery = "";
            recLimit = 100;
        }
        // 输入记录页禁止截屏、录屏，最近任务里也不显示内容
        if (t == 2) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        tab = t;
        homeTrial = null;
        modeTitle = null;
        lastUpdateCheck = null;
        privacySwitch = null;
        recList = null;
        preview = null;
        top.removeAllViews();
        tabBar.removeAllViews();
        content.removeAllViews();
        buildTopBar();
        int slot = (getResources().getDisplayMetrics().widthPixels - tabBar.getPaddingLeft() - tabBar.getPaddingRight()) / TABS.length;
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            boolean selected = i == t;
            LinearLayout item = column();
            item.setGravity(Gravity.CENTER);
            item.setContentDescription(TABS[i]);
            item.setSelected(selected);
            item.setBackground(ui.ripple(null));
            ImageView icon = ui.icon(TAB_ICONS[i], selected ? ui.onTonal : ui.dim, 23);
            icon.setPadding(0, ui.px(5), 0, ui.px(5));
            if (selected) icon.setBackground(ui.round(ui.tonal, 20));
            item.addView(icon, new LinearLayout.LayoutParams(Math.min(ui.px(60), Math.max(ui.px(32), slot - ui.px(8))), ui.px(33)));
            TextView title = ui.label(TABS[i], 12, selected ? ui.text : ui.dim, selected);
            if (title.getPaint().measureText(TABS[i]) > slot - ui.px(8)) {
                if (i == 2) title.setText("记录");
                if (i == TAB_PREDICTION) title.setText("预测");
            }
            title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            title.setGravity(Gravity.CENTER);
            title.setPadding(0, ui.px(4), 0, 0);
            title.setMaxLines(1);
            item.addView(title);
            item.setOnClickListener(new View.OnClickListener() {
                public void onClick(View x) {
                    if (idx == tab && subMode == null && !reviewOpen) content.smoothScrollTo(0, 0);
                    else { subMode = null; reviewOpen = false; showTab(idx); }
                }
            });
            tabBar.addView(item, new LinearLayout.LayoutParams(0, -2, 1));
        }
        LinearLayout page = column();
        int inset = Math.max(ui.px(16), (getResources().getDisplayMetrics().widthPixels - ui.px(640)) / 2);
        page.setPadding(inset, 0, inset, ui.px(24));
        switch (t) {
            case 0: buildSettings(page); break;
            case 1: if (subMode == null) buildMethods(page); else buildMethod(page, subMode); break;
            case 2:
                if (!recordsUnlocked) buildLocked(page);
                else if (reviewOpen) {
                    review = new ReviewPage(this, ui, userModel());
                    review.build(page);
                } else buildRecords(page);
                break;
            case 3: buildLook(page); break;
            default: predictions.build(page); break;
        }
        content.addView(page);
        PreludeUi.restoreScroll(content, scrollY);
    }

    private ImageView action(int res, String name, View.OnClickListener l) {
        ImageView icon = ui.icon(res, ui.text, 48);
        icon.setContentDescription(name);
        icon.setPadding(ui.px(12), ui.px(12), ui.px(12), ui.px(12));
        icon.setBackground(ui.ripple(ui.round(Color.TRANSPARENT, 26)));
        icon.setOnClickListener(l);
        return icon;
    }

    private void buildTopBar() {
        top.setPadding(ui.px(subMode == null ? 21 : 6), ui.px(10), ui.px(16), ui.px(12));
        String title = tab == 0 ? "Prelude" : TABS[tab];
        if (reviewOpen || (tab == 3 && lookEdit != null)) {
            top.setPadding(ui.px(6), ui.px(10), ui.px(16), ui.px(12));
            top.addView(action(R.drawable.ic_back, reviewOpen ? (reviewReturn == TAB_PREDICTION ? "返回预测引擎" : "返回输入记录") : "返回方案列表", new View.OnClickListener() {
                public void onClick(View v) { onBackPressed(); }
            }));
            TextView t = ui.label(reviewOpen ? "审阅训练数据" : "编辑方案", 22, ui.text, true);
            t.setMinHeight(ui.px(48));
            t.setGravity(Gravity.CENTER_VERTICAL);
            top.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
            return;
        }
        if (subMode != null) {
            for (String[] m : METHODS) if (m[0].equals(subMode)) title = m[1];
            top.addView(action(R.drawable.ic_back, "返回输入法列表", new View.OnClickListener() {
                public void onClick(View v) { onBackPressed(); }
            }));
        }
        TextView name = ui.label(title, subMode == null ? 29 : 22, ui.text, true);
        name.setMinHeight(ui.px(48));
        name.setGravity(Gravity.CENTER_VERTICAL);
        if (tab == 0) {
            name.setTypeface(Typeface.DEFAULT_BOLD);
            name.setLetterSpacing(-.025f);
        }
        if (tab != 0) {
            top.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            return;
        }
        boolean compact = getResources().getConfiguration().screenWidthDp < 360
                || getResources().getConfiguration().fontScale > 1.1f;
        LinearLayout brand = new LinearLayout(this);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        TextView version = ui.label(versionText(), 12, ui.dim, false);
        if (compact) {
            brand.setOrientation(LinearLayout.VERTICAL);
            name.setMinHeight(0);
            name.setTextSize(25);
        } else {
            version.setPadding(ui.px(10), ui.px(9), 0, 0);
        }
        brand.addView(name, new LinearLayout.LayoutParams(-2, -2));
        brand.addView(version);
        top.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout actions = new LinearLayout(this);
        actions.setBackground(ui.round(ui.card, 30));
        actions.addView(action(R.drawable.ic_switch_ime, "管理系统输入法", new View.OnClickListener() {
            public void onClick(View v) {
                ui.choice("管理输入法", new String[]{"系统输入法设置", "切换当前输入法"}, -1, new PreludeUi.OnPick() {
                    public void pick(int i) { openSetup(i == 0); }
                }).show();
            }
        }));
        top.addView(actions);
    }

    private void openSetup(boolean enable) {
        if (enable) startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
        else imm.showInputMethodPicker();
    }

    /** 只在系统输入法状态变化时重建，避免关闭弹窗就丢失试打文本和滚动位置。 */
    private int keyboardStatus() {
        String cur = Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        if (cur != null && cur.startsWith(getPackageName() + "/")) return 2;
        for (InputMethodInfo i : imm.getEnabledInputMethodList())
            if (i.getPackageName().equals(getPackageName())) return 1;
        return 0;
    }

    private void refreshSetup() {
        if (setupState != keyboardStatus()) showTab(0);
    }

    private void setupPanel(LinearLayout page) {
        setupState = keyboardStatus();
        final boolean ready = setupState == 2, enable = setupState == 0;
        LinearLayout panel = column();
        panel.setBackground(ui.round(ui.tonal, 28));
        panel.setPadding(ui.px(14), ui.px(10), ui.px(14), ui.px(14));
        LinearLayout intro = new LinearLayout(this);
        intro.setGravity(Gravity.CENTER_VERTICAL);
        intro.setPadding(ui.px(6), 0, 0, ui.px(4));
        LinearLayout copy = column();
        TextView name = ui.label(ready ? modeName() : enable ? "启用输入法" : "切换输入法", 23, ui.onTonal, true);
        name.setGravity(Gravity.CENTER_VERTICAL);
        if (ready) {
            modeTitle = name;
            name.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.onTonal, 18), null);
            name.setCompoundDrawablePadding(ui.px(4));
        }
        copy.addView(name, new LinearLayout.LayoutParams(-2, -2));
        TextView state = ui.label(ready ? "当前正在使用" : enable ? "在系统中开启 Prelude" : "选择 Prelude 开始试打", 13, ui.onTonal, false);
        state.setPadding(0, ui.px(5), 0, 0);
        if (ready) {
            state.setCompoundDrawables(ui.glyph(R.drawable.ic_active, ui.accent, 16), null, null, null);
            state.setCompoundDrawablePadding(ui.px(5));
        }
        copy.addView(state);
        intro.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        art = new KeyboardArt(ui, prefs.getString("mode", "qwerty"), true);
        int width = getResources().getConfiguration().screenWidthDp;
        float font = getResources().getConfiguration().fontScale;
        int artWidth = Math.min(136, Math.round(width - 73 - 119 * font));
        if (artWidth >= 76) intro.addView(art, new LinearLayout.LayoutParams(ui.px(artWidth), ui.px(90)));
        else intro.setMinimumHeight(ui.px(90));
        intro.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (ready) { imm.hideSoftInputFromWindow(v.getWindowToken(), 0); showTab(1); }
                else openSetup(enable);
            }
        });
        intro.setBackground(ui.ripple(null));
        panel.addView(intro);
        if (ready) {
            final EditText edit = homeTrial = ui.field("点此试打", "");
            edit.setOnKeyListener(new View.OnKeyListener() {
                @Override public boolean onKey(View v, int key, android.view.KeyEvent e) {
                    if (e.getAction() == android.view.KeyEvent.ACTION_DOWN
                            && key != android.view.KeyEvent.KEYCODE_BACK) edit.setCursorVisible(true);
                    return false;
                }
            });
            edit.setCompoundDrawables(ui.glyph(R.drawable.ic_edit, ui.accent, 21), null, null, null);
            edit.setCompoundDrawablePadding(ui.px(12));
            edit.setMaxLines(3);
            panel.addView(clearable(edit, "清空试打文字", ui.surface, 18));
        } else {
            panel.addView(ui.pillButton(enable ? "前往系统设置" : "选择输入法", 1, new View.OnClickListener() {
                public void onClick(View v) { openSetup(enable); }
            }));
        }
        page.addView(panel);
    }

    View clearable(final EditText field, String description, int background, int radius) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setGravity(Gravity.CENTER_VERTICAL);
        wrap.setBackground(ui.round(background, radius));
        field.setBackground(null);
        wrap.addView(field, new LinearLayout.LayoutParams(0, -2, 1));
        final ImageView clear = action(R.drawable.ic_close, description, new View.OnClickListener() {
            public void onClick(View v) { field.setText(""); field.requestFocus(); }
        });
        clear.setVisibility(field.length() == 0 ? View.GONE : View.VISIBLE);
        field.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            public void onTextChanged(CharSequence s, int a, int b, int c) { }
            public void afterTextChanged(Editable text) {
                clear.setVisibility(text.length() == 0 ? View.GONE : View.VISIBLE);
            }
        });
        wrap.addView(clear);
        return wrap;
    }

    private void clearRecordedClips() {
        prefs.edit().putInt("clip_clear_epoch", prefs.getInt("clip_clear_epoch", 0) + 1)
                .putLong("clip_after", System.currentTimeMillis()).apply();
        new File(getFilesDir(), "clips.txt").delete();
    }

    private void buildSettings(LinearLayout page) {
        setupPanel(page);
        page.addView(header("智能输入"));
        LinearLayout p = card();
        switchRow(p, R.drawable.ic_correct, "自动纠错", "兼容常用拼写，纠正错按和漏按", "correction", true);
        switchRow(p, R.drawable.ic_text, "中文输入时显示英文候选", "全键拼音中推荐英文单词和补全", "zh_en_cand", true);
        switchRow(p, R.drawable.ic_spark, "空白输入框预测", "关闭后，空白时显示工具栏，打字后照常显示候选", "predict_empty", true);
        switchRow(p, R.drawable.ic_keyboard, "输入时显示收起键", "在候选栏右侧显示收起键盘按钮", "show_hide_key", true);
        switchRow(p, R.drawable.ic_layout_add, "符号候选", "输入加号、等于等读音时，候选栏显示 +、= 等符号", "symbol_cand", true);
        switchRow(p, R.drawable.ic_spark, "表情候选", "按输入内容推荐表情", "emoji_cand", true);
        page.addView(p);

        page.addView(header("按键反馈"));
        LinearLayout f = card();
        final String[] vibs = {"关闭", "轻", "中", "强"};
        valueRow(f, R.drawable.ic_vibrate, "振动强度", null, vibs, null, "vib", 2);
        valueRow(f, R.drawable.ic_vibrate, "振动方式", "自动模式优先使用马达", new String[]{"自动", "系统触感", "马达直驱"}, null, "vib_mode", 0);
        row(f, R.drawable.ic_vibrate, "测试振动", null, new View.OnClickListener() {
            public void onClick(View v) { vibTest(); }
        });
        switchRow(f, R.drawable.ic_audio, "按键音", null, "key_sound", false);
        page.addView(f);

        page.addView(header("悬浮键盘"));
        LinearLayout fl = card();
        switchRow(fl, R.drawable.ic_keyboard, "悬浮键盘", "拖动顶部横条移动键盘", "float_on", false);
        switchRow(fl, R.drawable.ic_keyboard, "横屏时自动悬浮", "竖屏时保持常规布局", "float_landscape", false);
        valueRow(fl, R.drawable.ic_palette, "不透明度", null,
                new String[]{"100%", "90%", "80%", "70%", "60%", "50%"}, new int[]{100, 90, 80, 70, 60, 50}, "float_alpha", 1);
        page.addView(fl);

        buildQuick(page);

        page.addView(header("隐私与数据"));
        LinearLayout d = card();
        switchRow(d, R.drawable.ic_shield, "隐私模式", "暂停学习和剪贴板记录，密码框自动开启", "privacy", false);
        info("键盘打开时，在顶栏预览两分钟内刚复制的普通文本，轻点粘贴。关闭记录也能用，快捷项本身不会写入历史。密码框、隐私模式和标为敏感的内容不显示。")
                .switchRow(d, R.drawable.ic_clip, "快捷粘贴", "在顶栏显示刚复制的文本", "clip_quick", true);
        if (android.os.Build.VERSION.SDK_INT>=30)
            info("在键盘顶栏显示系统自动填充服务提供的建议。可用内容取决于当前应用和系统服务，点按后由系统填入。关闭此项只影响键盘内的建议。")
                    .switchRow(d, R.drawable.ic_shield, "系统自动填充建议", "优先显示系统提供的填充项", "inline_autofill", true);
        info("仅在键盘打开时识别两分钟内主动复制的短信，点按才填入。不会读取短信或通知，不记录验证码。跳过密码框、隐私模式和标为敏感的内容。")
                .switchRow(d, R.drawable.ic_clip, "识别剪贴板验证码", "从刚复制的短信中提取，点按填入", "clip_verification", false);
        switchRow(d, R.drawable.ic_clip, "记录剪贴板", "只记录开启后的新复制，跳过敏感内容和 4 至 8 位短数字", "clip_record", false);
        valueRow(d, R.drawable.ic_clip, "剪贴板容量", "超出后删除最早的记录",
                new String[]{"10 条", "30 条", "50 条", "100 条"}, new int[]{10, 30, 50, 100}, "clip_max", 1, new Guard() {
                    public String warn(int max) {
                        int drop = ShurufaIME.clipTimesOnDisk(SettingsActivity.this).size() - max;
                        return drop > 0 ? "现有记录超出新容量，将删除最早的 " + drop + " 条剪贴板记录，无法恢复。" : null;
                    }
                });
        valueRow(d, R.drawable.ic_delay, "过期时间", "到期自动删除",
                new String[]{"10 分钟", "1 小时", "1 天", "7 天", "永不过期"}, new int[]{10, 60, 1440, 10080, 0}, "clip_ttl", 1, new Guard() {
                    public String warn(int minutes) {
                        if (minutes <= 0) return null;
                        long now = System.currentTimeMillis();
                        int drop = 0;
                        for (long t : ShurufaIME.clipTimesOnDisk(SettingsActivity.this)) if (now - t >= minutes * 60000L) drop++;
                        return drop > 0 ? "有 " + drop + " 条剪贴板记录已超过新的过期时间，将立即删除，无法恢复。" : null;
                    }
                });
        TextView learned = row(d, R.drawable.ic_delete, "清空学习数据", null, new View.OnClickListener() {
            public void onClick(View v) {
                ui.dialog("清空学习数据？", "将删除常用词、自造词、输入历史和剪贴板记录。此操作无法撤销。", null,
                        new PreludeUi.Btn("取消", 0, null),
                        new PreludeUi.Btn("清空", 1, new Runnable() {
                            public void run() {
                                userModel().clear();
                                enModel().clearUser();
                                ShurufaIME.userFile(SettingsActivity.this).delete();
                                ShurufaIME.enUserFile(SettingsActivity.this).delete();
                                clearRecordedClips();
                                PredictionUpdates.onUse(SettingsActivity.this);
                                showTab(0);
                            }
                        })).show();
            }
        });
        learned.setText((userModel().wordCount() + enModel().userWords().size()) + " 个词");
        page.addView(d);

        buildAbout(page);
    }

    private static final String[][] METHODS = {
            {"qwerty", "全键拼音", "26 键"}, {"t9", "九键拼音", "3 × 4 数字键"}, {"wubi", "五笔", "86 版"},
            {"hand", "手写", "单字识别"}, {"fullhand", "全屏手写", "在整个屏幕上书写"}, {"en", "英文", "轻点键盘左下角切换中英文"}};

    private void buildMethods(LinearLayout page) {
        page.addView(header("中文输入方式"));
        LinearLayout c = card();
        page.addView(c);
        String cur = prefs.getString("mode", "qwerty");
        for (String[] method : METHODS) {
            final String id = method[0];
            if ("en".equals(id)) {
                page.addView(header("英文输入"));
                c = card();
                page.addView(c);
            }
            LinearLayout line = rowContainer(new View.OnClickListener() {
                public void onClick(View x) { subMode = id; showTab(1); }
            });
            LinearLayout.LayoutParams artSize = new LinearLayout.LayoutParams(ui.px(56), ui.px(38));
            artSize.rightMargin = ui.px(16);
            line.addView(new KeyboardArt(ui, id, false), artSize);
            line.addView(textBlock(method[1], method[2]), new LinearLayout.LayoutParams(0, -2, 1));
            if (id.equals(cur)) {
                TextView current = ui.label("当前", 13, ui.onTonal, true);
                current.setBackground(ui.round(ui.tonal, 16));
                current.setPadding(ui.px(11), ui.px(5), ui.px(11), ui.px(5));
                line.addView(current);
            }
            line.addView(ui.icon(R.drawable.ic_next, ui.dim, 19));
            c.addView(line);
        }
    }

    private void separatorSetting(LinearLayout parent, final String id) {
        final KeyboardLayout page=KeyboardLayout.read(prefs,id);
        String help=id.equals("qwerty") ? "长按或上划大写键也能分词" : "关闭后轻点 1 键输入数字";
        row(parent,R.drawable.ic_text,"分词键",SeparatorKey.summary(page)+" · "+help,new View.OnClickListener() {
            public void onClick(View v) {
                ui.choice("分词键",SeparatorKey.choices(page),SeparatorKey.position(page),new PreludeUi.OnPick() {
                    public void pick(int index) {
                        KeyboardLayout next=new KeyboardLayout(page);
                        if (!SeparatorKey.place(next,index) || next.problem()!=null) {
                            toast("预设位置空间不足，请在外观的键盘自定义中调整");
                            return;
                        }
                        prefs.edit().putString(KeyboardLayout.key(id),next.encode()).apply();
                        showTab(tab,content.getScrollY());
                    }
                }).show();
            }
        });
    }

    private void buildMethod(LinearLayout page, final String id) {
        if (!id.equals("en")) {
            LinearLayout c = card();
            final boolean current = prefs.getString("mode", "qwerty").equals(id);
            TextView v = row(c, R.drawable.ic_keyboard, current ? "当前中文输入方式" : "设为中文输入方式",
                    null, current ? null : new View.OnClickListener() {
                        public void onClick(View x) { prefs.edit().putString("mode", id).apply(); }
                    });
            if (current) v.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_active, ui.accent, 22), null);
            else {
                v.setText("使用");
                v.setTextColor(ui.onAccent);
                v.setPadding(ui.px(14), ui.px(7), ui.px(14), ui.px(7));
                v.setBackground(ui.round(ui.accent, 20));
            }
            page.addView(c);
        }
        LinearLayout o = card();
        if (id.equals("qwerty") || id.equals("t9") || id.equals("en") || id.equals("wubi")) {
            switchRow(o, R.drawable.ic_correct, "智能按键识别", "全键、九键、英文和五笔共用此开关。根据当前键盘的输入内容微调相邻按键的触发范围。开启习惯自适应和即时学习后，还会参考已确认的按键组合与触点偏移", "touch_prior", true);
            row(o, R.drawable.ic_delete, "重置按键偏移", String.format(java.util.Locale.ROOT, "当前偏移：横向 %+.2f、纵向 %+.2f 键", prefs.getFloat("touch_ox", 0f), prefs.getFloat("touch_oy", 0f)), new View.OnClickListener() {
                public void onClick(View v) {
                    TouchModel.offsetX = 0; TouchModel.offsetY = 0;
                    prefs.edit().putFloat("touch_ox", 0f).putFloat("touch_oy", 0f).apply();
                    toast("已重置");
                    showTab(tab);
                }
            });
        }
        switch (id) {
            case "qwerty":
                switchRow(o, R.drawable.ic_text, "英文单词候选", "输入的字母组成英文单词时，在候选栏中同时提供该单词及其补全", "zh_en_cand", true);
                row(o, R.drawable.ic_keyboard, "大写", "点一次大写一个字母，连点两次锁定，再点解除", null);
                separatorSetting(o,id);
                break;
            case "t9":
                row(o, R.drawable.ic_keyboard, "选定拼音", "轻点左侧拼音栏，指定数字对应的拼音", null);
                separatorSetting(o,id);
                break;
            case "wubi":
                switchRow(o, R.drawable.ic_keyboard, "四码唯一自动上屏", null, "wubi_auto4", true);
                switchRow(o, R.drawable.ic_text, "显示编码提示", "在候选字后提示剩余编码", "wubi_hint", true);
                break;
            case "hand":
            case "fullhand":
                valueRow(o, R.drawable.ic_delay, "判定延时", "停笔多久后自动上屏首选字",
                        new String[]{"0.5 秒", "0.8 秒", "1.2 秒", "1.6 秒"}, new int[]{500, 800, 1200, 1600}, "hw_delay", 1);
                break;
            case "en":
                switchRow(o, R.drawable.ic_correct, "空格自动改正", "仅纠正明显的拼写错误，保留用过的词", "en_autocorrect", true);
                switchRow(o, R.drawable.ic_text, "句首自动大写", null, "en_autocap", true);
                switchRow(o, R.drawable.ic_spark, "下一词联想", null, "en_predict", true);
                break;
        }
        page.addView(header("输入选项"));
        page.addView(o);
    }

    // —— 记录 ——
    private int recTab = 0;
    private String recQuery = "";
    private int recLimit = 100;
    private EnglishEngine fileEn;

    /** 忘掉中文词：用户模型计数与引擎里的自造词条一起删除 */
    private void forgetCn(String w) {
        userModel().forgetWord(w);   // 引擎通过 UserModel.Listener 同步删除自造词条
    }

    private UserModel userModel() { return ShurufaIME.userStore(this); }

    private EnglishEngine enModel() {
        EnglishEngine g = ShurufaIME.english();
        if (g != null) return g;
        if (fileEn == null) { fileEn = new EnglishEngine(); fileEn.loadUser(ShurufaIME.enUserFile(this)); }
        return fileEn;
    }

    private void changeHistory(final ReviewHistory.Row row, final String text) {
        if (!recordsUnlocked) return;
        final UserModel user = userModel();
        PredictionUpdates.REVIEW.execute(new Runnable() {
            public void run() {
                String error = null;
                try {
                    if (!user.changeHistory(ShurufaIME.userFile(SettingsActivity.this), row, text))
                        error = "这条记录已经变化，请重新选择";
                    PredictionUpdates.schedule(SettingsActivity.this);
                } catch (java.io.IOException failed) {
                    error = "保存失败，记录和学习授权均未变更";
                }
                final String message = error;
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (!recordsUnlocked || !foreground || tab != 2 || reviewOpen || isFinishing()) return;
                        if (message != null) toast(message);
                        fillRecords();
                    }
                });
            }
        });
    }

    private void saveRecords() {
        final UserModel u = userModel();
        final EnglishEngine g = enModel();
        new Thread(new Runnable() {
            public void run() {
                try {
                    u.save(ShurufaIME.userFile(SettingsActivity.this));
                    PredictionUpdates.onUse(SettingsActivity.this);
                } catch (Exception failed) {
                    runOnUiThread(new Runnable() { public void run() { toast("输入记录保存失败，请检查存储空间"); } });
                }
                try { g.save(ShurufaIME.enUserFile(SettingsActivity.this)); } catch (Exception ignored) { }
            }
        }).start();
    }

    private LinearLayout recList;

    private void buildRecords(LinearLayout page) {
        LinearLayout plan = card();
        TextView reviewButton = row(plan, R.drawable.ic_spark, "审阅训练数据", "选择允许用于训练个人预测模型的记录，随时可撤销", new View.OnClickListener() {
            public void onClick(View v) { openReview(); }
        });
        reviewButton.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        page.addView(plan);
        page.addView(header("本机记录"));
        LinearLayout seg = new LinearLayout(this);
        seg.setBackground(ui.round(ui.card, 28));
        seg.setPadding(ui.px(4), ui.px(4), ui.px(4), ui.px(4));
        String[] names = {"输入历史", "中文词", "英文词"};
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            boolean sel = i == recTab;
            TextView v = ui.label(names[i], 14, sel ? ui.onAccent : ui.dim, sel);
            v.setGravity(Gravity.CENTER);
            v.setPadding(0, ui.px(10), 0, ui.px(10));
            v.setSelected(sel);
            v.setMinHeight(ui.px(42));
            v.setBackground(ui.ripple(ui.round(sel ? ui.accent : ui.card, 100)));
            v.setOnClickListener(new View.OnClickListener() {
                public void onClick(View x) { recTab = idx; recLimit = 100; showTab(2); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            lp.rightMargin = i < names.length - 1 ? ui.px(2) : 0;
            seg.addView(v, lp);
        }
        page.addView(seg);
        EditText search = ui.field("搜索" + names[recTab], recQuery);
        search.setSingleLine(true);
        protectInput(search);
        search.setPadding(ui.px(18), ui.px(11), ui.px(18), ui.px(11));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            public void onTextChanged(CharSequence s, int a, int b, int c) { }
            public void afterTextChanged(Editable s) { recQuery = s.toString().trim(); recLimit = 100; fillRecords(); }
        });
        search.setCompoundDrawables(ui.glyph(R.drawable.ic_search, ui.dim, 22), null, null, null);
        search.setCompoundDrawablePadding(ui.px(11));
        search.setSelection(search.length());
        LinearLayout.LayoutParams searchSize = new LinearLayout.LayoutParams(-1, -2);
        searchSize.topMargin = ui.px(14);
        page.addView(clearable(search, "清空搜索", ui.card, 28), searchSize);
        recList = new LinearLayout(this);
        recList.setOrientation(LinearLayout.VERTICAL);
        page.addView(recList);
        fillRecords();
        buildLockOptions(page);
    }

    private void fillRecords() {
        recList.removeAllViews();
        final List<String> labels = new ArrayList<>();
        final List<String> subs = new ArrayList<>();
        final List<ReviewHistory.Row> ids = new ArrayList<>();
        if (recTab == 0) {
            for (ReviewHistory.Row row : userModel().records()) {
                if (!recQuery.isEmpty() && !row.text.contains(recQuery)) continue;
                labels.add(row.text);
                subs.add(row.approved() ? "用于个人预测" : null);
                ids.add(row);
            }
        } else {
            List<Object[]> w = recTab == 1 ? userModel().wordsByCount() : enModel().userWords();
            for (int i = 0; i < w.size(); i++) {
                String s = (String) w.get(i)[0];
                if (!recQuery.isEmpty() && !s.contains(recQuery)) continue;
                double n = (Double) w.get(i)[1];
                labels.add(s);
                subs.add(recTab == 1 && userModel().isPhrase(s) ? "自造词 · " + fmt(n) : fmt(n));
                ids.add(null);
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
                    ui.dialog(recTab == 0 ? "清空输入历史？" : "清空学到的词？", recTab == 0 ? "同时撤销基于这些记录的个人预测，保留即时调频数据。" : "这些词不会再被优先推荐。", null,
                            new PreludeUi.Btn("取消", 0, null),
                            new PreludeUi.Btn("清空", 1, new Runnable() {
                                public void run() {
                                    if (recTab == 0) { changeHistory(null, null); return; }
                                    else if (recTab == 1) {
                                        for (Object[] w : userModel().wordsByCount()) forgetCn((String) w[0]);
                                        for (String w : userModel().phraseSnapshot().keySet()) forgetCn(w);
                                    }
                                    else enModel().clearUser();
                                    saveRecords();
                                    fillRecords();
                                }
                            })).show();
                }
            }));
        }
        if (!labels.isEmpty()) recList.addView(head);
        if (labels.isEmpty()) {
            TextView e = ui.label(recQuery.isEmpty() ? (recTab == 0 ? "还没有输入历史" : "还没有学到的词") : "没有匹配的记录", 17, ui.text, true);
            e.setCompoundDrawables(null, ui.glyph(recQuery.isEmpty() ? R.drawable.ic_history : R.drawable.ic_search, ui.accent, 46), null, null);
            e.setCompoundDrawablePadding(ui.px(18));
            e.setGravity(Gravity.CENTER);
            e.setPadding(0, ui.px(80), 0, 0);
            recList.addView(e);
            TextView hint = ui.label(recQuery.isEmpty() ? "可在设置页试打，或检查隐私模式是否开启" : "试试其他关键词", 13, ui.dim, false);
            hint.setGravity(Gravity.CENTER);
            hint.setPadding(0, ui.px(8), 0, 0);
            recList.addView(hint);
            return;
        }
        LinearLayout c = card();
        int shown = Math.min(recLimit, labels.size());
        for (int i = 0; i < shown; i++) {
            final int pos = i;
            TextView v = row(c, 0, PreludeUi.ellipsize(labels.get(i), 60), subs.get(i), new View.OnClickListener() {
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

    static void protectInput(EditText field) {
        field.setImeOptions(field.getImeOptions() | 0x01000000);
        field.setSaveEnabled(false);
    }

    private void editRecord(final String text, final ReviewHistory.Row id) {
        if (!recordsUnlocked) return;
        if (recTab == 0) {
            final EditText f = ui.field("", text);
            f.setMinLines(2);
            protectInput(f);
            ui.dialog("编辑记录", id.approved() ? "修改或删除这条记录会撤销它的学习授权。" : null, f,
                    new PreludeUi.Btn("删除", 0, new Runnable() {
                        public void run() { changeHistory(id, null); }
                    }),
                    new PreludeUi.Btn("取消", 0, null),
                    new PreludeUi.Btn("保存", 1, new Runnable() {
                        public void run() { changeHistory(id, f.getText().toString()); }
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


    static final String REPO_URL = "https://github.com/x12w/Prelude";

    private void refreshLastCheck() {
        if (lastUpdateCheck == null) return;
        if (Endpoints.HOST.isEmpty()) {
            lastUpdateCheck.setText("离线预览版，不联网检查更新");
            return;
        }
        if (AppDownloadService.running()) {
            lastUpdateCheck.setText(AppDownloadService.progress());
            return;
        }
        String result = AppDownloadService.result(this);
        if (!result.isEmpty()) {
            lastUpdateCheck.setText("failed".equals(result) ? "下载未完成，点检查更新重试" : "已下载，点检查更新继续安装");
            return;
        }
        long checked = getSharedPreferences("app_update", MODE_PRIVATE).getLong("checked", 0);
        lastUpdateCheck.setText(checked > 0 ? "上次检查 " + PredictionSettings.date(checked) : "尚未检查更新");
    }

    private void buildAbout(LinearLayout page) {
        page.addView(header("关于"));

        // 应用信息：图标 + 名称 + 版本（不可点）
        LinearLayout id = card();
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPadding(ui.px(18), ui.px(18), ui.px(18), ui.px(18));
        ImageView icon = new ImageView(this);
        icon.setImageResource(getApplicationInfo().icon);
        hero.addView(icon, new LinearLayout.LayoutParams(ui.px(52), ui.px(52)));
        LinearLayout names = column();
        names.setPadding(ui.px(16), 0, 0, 0);
        names.addView(ui.label("Prelude", 20, ui.text, true));
        TextView ver = ui.label("版本 " + versionText(), 13, ui.dim, false);
        ver.setPadding(0, ui.px(3), 0, 0);
        names.addView(ver);
        lastUpdateCheck = ui.label("", 12, ui.dim, false);
        lastUpdateCheck.setSingleLine();
        lastUpdateCheck.setEllipsize(TextUtils.TruncateAt.END);
        refreshLastCheck();
        names.addView(lastUpdateCheck);
        hero.addView(names, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        id.addView(hero);
        page.addView(id);

        if (!Endpoints.HOST.isEmpty()) {
            page.addView(header("更新"));
            LinearLayout up = card();
            info("从 Prelude 服务器检查新版本。选择后台下载后可在通知栏查看进度，或再点这里返回下载。安装包经过签名、摘要和证书校验后，由系统请你确认安装。").row(up, R.drawable.ic_spark, "检查更新", null, new View.OnClickListener() {
                public void onClick(View v) { checkAppUpdate(); }
            }).setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
            info("提前收到测试版本，可能不稳定。").switchRow(up, R.drawable.ic_tune, "接收测试版", null, AppUpdate.BETA, false);
            page.addView(up);
        }

        page.addView(header("帮助与反馈"));
        LinearLayout help = card();
        row(help, R.drawable.ic_book, "功能介绍与初始设置", null, new View.OnClickListener() {
            public void onClick(View v) { startActivity(new Intent(SettingsActivity.this, OnboardingActivity.class)); }
        }).setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        int waiting = Feedback.pending(this);
        row(help, R.drawable.ic_edit, "使用反馈", waiting > 0 ? waiting + " 条反馈待发送" : null, new View.OnClickListener() {
            public void onClick(View v) { feedbackDialog("", "", true); }
        }).setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        page.addView(help);

        page.addView(header("开源"));
        LinearLayout os = card();
        row(os, R.drawable.ic_link, "项目仓库", "github.com/x12w/Prelude", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(REPO_URL)));
                } catch (Exception ex) {
                    toast("没有可打开链接的应用");
                }
            }
        }).setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        row(os, R.drawable.ic_about, "开源组件与数据", "Apache-2.0", new View.OnClickListener() {
            public void onClick(View v) {
                ui.textDialog("开源组件与数据",
                        "Prelude 引擎与安卓应用：Apache-2.0\n" + REPO_URL + "\n\n"
                        + "ONNX Runtime 1.22：MIT\n"
                        + "万象词库 amzxyz/rime-wanxiang-data：CC BY 4.0\n"
                        + "THUOCL 清华大学开放中文词库：MIT\n"
                        + "jieba 词典、pypinyin 注音：MIT\n"
                        + "基础训练语料 Common Voice 中文句子、cc0-sentences（CC0）\n"
                        + "候选与按键模型、聊天词频和接续统计使用清华 CoAI LCCC-base 训练集（Wang 等，2020）。原始对话未随包分发。\n"
                        + "成语与古诗文来自码谱 chinese-dictionary、JackeyGao 等维护的 chinese-poetry（MIT）\n"
                        + "拆字数据改编自 © 2015 開放詞典《漢語拆字字典》。部件已转拼音并增加别名。\n"
                        + "https://github.com/kfcd/chaizi\nhttps://creativecommons.org/licenses/by/3.0/\n"
                        + "笔顺数据来自 takushun-wu/han-ideographs-stroke-order（CC0）\n"
                        + "五笔 86 码表 rime-wubi：LGPL-3.0\n"
                        + "Zinnia 手写识别算法：BSD\n"
                        + "Tegaki 手写模型 handwriting-zh_CN：LGPL-2.1+\n"
                        + "英文词频 wordfreq：数据 CC BY-SA 4.0（Robyn Speer 等）\n"
                        + "英文二元组：Project Gutenberg 公有领域文本（经 NLTK）\n"
                        + "生僻词读音 phrase-pinyin-data：MIT\n"
                        + "表情注释 Unicode CLDR：Unicode License V3\n\n"
                        + "所有输入数据只保存在本机，不上传。").show();
            }
        }).setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        page.addView(os);
    }

    // —— 应用更新 ——
    private boolean updateBusy;
    private static final int REQ_DOWNLOAD_NOTICE = 62;
    private android.app.Dialog downloadDialog;
    private TextView downloadText;

    private void checkAppUpdate() { checkAppUpdate(""); }

    private void checkAppUpdate(final String downloaded) {
        if (AppDownloadService.running()) { showDownloadProgress(); return; }
        if (updateBusy) return;
        updateBusy = true;
        toast("正在检查更新…");
        new Thread(new Runnable() { public void run() {
            AppUpdate.Info found = null; String err = null;
            try { found = AppUpdate.check(SettingsActivity.this); }
            catch (java.io.IOException e) { err = e.getMessage(); }
            catch (RuntimeException e) { err = "检查失败"; }
            final AppUpdate.Info f = found; final String msg = err;
            runOnUiThread(new Runnable() { public void run() {
                updateBusy = false;
                if (isFinishing() || isDestroyed()) return;
                if (AppDownloadService.running()) { showDownloadProgress(); return; }
                if (msg == null) AppDownloadService.clearResult(SettingsActivity.this);
                refreshLastCheck();
                if (msg != null) { toast(msg); return; }
                if (f == null) { toast("已是最新版本"); return; }
                if (tab != 0 || !foreground) return;
                if (f.sha256.equals(downloaded)) { downloadUpdate(f); return; }
                String body = "版本 " + f.versionName + " · " + String.format(java.util.Locale.ROOT, "%.1f MB", f.size / 1048576.0)
                        + (f.notes.isEmpty() ? "" : "\n\n" + f.notes);
                ui.dialog("发现新版本", body, null, new PreludeUi.Btn("稍后", 0, null),
                        new PreludeUi.Btn("下载并安装", 1, new Runnable() { public void run() { downloadUpdate(f); } })).show();
            } });
        } }).start();
    }

    private void downloadUpdate(final AppUpdate.Info f) {
        if (!AppUpdate.canInstall(this)) {
            ui.dialog("允许安装更新", "需要在系统设置里允许 Prelude 安装应用，之后回到这里再点一次“检查更新”。", null,
                    new PreludeUi.Btn("取消", 0, null),
                    new PreludeUi.Btn("去设置", 1, new Runnable() { public void run() {
                        try { startActivity(AppUpdate.unknownSourcesSettings(SettingsActivity.this)); } catch (RuntimeException e) { toast("无法打开系统设置"); }
                    } })).show();
            return;
        }
        if (updateBusy || !foreground) return;
        if (!AppUpdate.channel(this).equals(f.channel)) { toast("更新频道已改变，请重新检查"); return; }
        try { AppDownloadService.start(this, f); }
        catch (RuntimeException err) { toast("无法启动下载，请稍后重试"); return; }
        showDownloadProgress();
    }

    private void openDownloadNotice() {
        Intent intent = getIntent();
        if (intent == null || !AppDownloadService.OPEN.equals(intent.getAction())) return;
        intent.setAction(null);
        if (AppDownloadService.running()) { showDownloadProgress(); return; }
        final String result = AppDownloadService.result(this);
        if (result.isEmpty()) return;
        if (tab != 0) showTab(0);
        boolean ready = !"failed".equals(result);
        // 入口只打开确认框。重新获取签名清单，核对当前频道、撤回和本地缓存后才能交给系统。
        ui.dialog(ready ? "更新已下载" : "下载未完成", ready
                        ? "继续后会核对最新版本和本地安装包，再由系统确认安装。"
                        : "重新检查更新后，可以从上次中断的位置继续下载。", null,
                new PreludeUi.Btn("稍后", 0, null), new PreludeUi.Btn(ready ? "继续安装" : "检查更新", 1,
                        new Runnable() { public void run() { checkAppUpdate(result); } })).show();
    }

    private void showDownloadProgress() {
        if (!foreground || !AppDownloadService.running()) return;
        if (downloadDialog == null || !downloadDialog.isShowing()) {
            downloadText = ui.label(AppDownloadService.progress(), 15, ui.dim, false);
            downloadDialog = ui.dialog("正在下载更新", null, downloadText,
                    new PreludeUi.Btn("后台下载", 0, new Runnable() {
                        public void run() { backgroundDownload(); }
                    }));
            downloadDialog.show();
        }
        updateDownloadProgress();
    }

    private void backgroundDownload() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(AppDownloadService.PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
                !getSharedPreferences("app_update", MODE_PRIVATE).getBoolean("asked_download_notice", false)) {
            requestPermissions(new String[]{AppDownloadService.PERMISSION}, REQ_DOWNLOAD_NOTICE);
        } else if (!AppDownloadService.notificationsOn(this)) {
            toast("通知已关闭，可点“检查更新”看进度");
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != REQ_DOWNLOAD_NOTICE) return;
        if (results.length > 0)
            getSharedPreferences("app_update", MODE_PRIVATE).edit().putBoolean("asked_download_notice", true).apply();
        if (AppDownloadService.notificationsOn(this)) AppDownloadService.refreshNotification(this);
        else toast("通知未开启，可点“检查更新”看进度");
    }

    void updateDownloadProgress() {
        if (tab == 0) refreshLastCheck();
        if (downloadText != null && AppDownloadService.running()) downloadText.setText(AppDownloadService.progress());
    }

    private void dismissDownloadProgress() {
        if (downloadDialog != null) downloadDialog.dismiss();
        downloadDialog = null;
        downloadText = null;
    }

    boolean handleDownloadResult(final File apk, String error) {
        boolean showing = downloadDialog != null && downloadDialog.isShowing();
        dismissDownloadProgress();
        updateDownloadProgress();
        if (!foreground || isFinishing() || isDestroyed()) return false;
        if (apk == null) { toast(error == null ? "更新下载未完成" : error); return showing; }
        if (!showing) { toast("更新已下载，可点“检查更新”继续安装"); return false; }
        updateBusy = true;
        final Context app = getApplicationContext();
        new Thread(new Runnable() { public void run() {
            String err = null;
            try {
                AppUpdate.install(app, apk);
            } catch (java.io.IOException e) { err = e.getMessage(); }
            catch (RuntimeException e) { err = "更新失败"; }
            final String msg = err;
            runOnUiThread(new Runnable() { public void run() {
                updateBusy = false;
                if (isFinishing() || isDestroyed()) return;
                if (msg != null) toast(msg); else toast("校验通过，请在系统安装界面确认");
            } });
        } }).start();
        return true;
    }

    // —— 使用反馈：填写 → 确认上传清单 → 保存/发送 ——
    private void feedbackDialog(String text0, String contact0, boolean device0) {
        LinearLayout body = column();
        final EditText text = ui.field("遇到的问题或建议", text0);
        text.setMinLines(4);
        text.setMaxLines(8);
        text.setGravity(Gravity.TOP | Gravity.START);
        text.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        text.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(Feedback.MAX_TEXT)});
        body.addView(text);
        final EditText contact = ui.field("联系方式（选填）", contact0);
        contact.setSingleLine(true);
        contact.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(Feedback.MAX_CONTACT)});
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(-1, -2);
        gap.topMargin = ui.px(10);
        body.addView(contact, gap);
        final android.widget.CheckBox device = new android.widget.CheckBox(this);
        device.setText("附带机型和系统版本");
        device.setTextColor(ui.text);
        device.setTextSize(15);
        device.setChecked(device0);
        if (android.os.Build.VERSION.SDK_INT >= 21) device.setButtonTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        LinearLayout.LayoutParams gap2 = new LinearLayout.LayoutParams(-1, -2);
        gap2.topMargin = ui.px(8);
        body.addView(device, gap2);
        ui.dialog("使用反馈", null, body,
                new PreludeUi.Btn("取消", 0, null),
                new PreludeUi.Btn("下一步", 1, new Runnable() { public void run() {
                    String t = text.getText().toString().trim(), ct = contact.getText().toString().trim();
                    if (t.isEmpty()) { toast("请先填写反馈内容"); feedbackDialog(t, ct, device.isChecked()); return; }
                    feedbackConfirm(new Feedback.Item(t, ct, device.isChecked(), System.currentTimeMillis()));
                } })).show();
    }

    /** 发送待发反馈；manual=true 时提示结果 */
    private void sendFeedback(final boolean manual) {
        final android.content.Context app = getApplicationContext();
        Feedback.NET.execute(new Runnable() { public void run() {
            final int r = Feedback.flush(app, manual);
            runOnUiThread(new Runnable() { public void run() {
                if (manual) toast(r == Feedback.SENT ? "已提交，谢谢反馈" : r == Feedback.REJECTED ? "反馈未被服务器接受，请修改后重试"
                        : "暂时无法连接反馈服务，已保存，稍后自动重试");
                if (tab == 0 && foreground) {
                    showTab(0, content.getScrollY());
                }
            } });
        } });
    }

    private void feedbackConfirm(final Feedback.Item it) {
        String msg = Feedback.summary(this, it);
        if (ReviewHistory.sensitive(it.text)) msg = "内容里似乎有密码、证件号、手机号等敏感信息，请确认后再上传。\n\n" + msg;
        ui.dialog("确认上传以下内容", msg, null,
                new PreludeUi.Btn("返回修改", 0, new Runnable() { public void run() { feedbackDialog(it.text, it.contact, it.device); } }),
                new PreludeUi.Btn("确认上传", 1, new Runnable() { public void run() {
                    try { Feedback.submit(SettingsActivity.this, it); }
                    catch (java.io.IOException e) { toast("保存失败，请检查存储空间"); return; }
                    sendFeedback(true);
                } })).show();
    }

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

    LinearLayout column() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    TextView header(String s) {
        TextView t = ui.label(s, 14, ui.accent, true);
        t.setPadding(ui.px(12), ui.px(20), 0, ui.px(9));
        return t;
    }

    /** 相邻设置项之间留 2dp，只有整组的外侧使用大圆角。 */
    LinearLayout card() {
        LinearLayout group = new LinearLayout(this) {
            @Override public void onViewAdded(View child) {
                super.onViewAdded(child);
                int n = getChildCount();
                if (n > 1) {
                    style(getChildAt(n - 2), n == 2, false);
                    ((LayoutParams) child.getLayoutParams()).topMargin = ui.px(2);
                }
                style(child, n == 1, true);
            }
            private void style(View v, boolean first, boolean last) {
                GradientDrawable shape = ui.corners(ui.card, first ? 23 : 5, last ? 23 : 5);
                if (v.isClickable()) v.setBackground(ui.ripple(shape));
                else v.setBackground(shape);
            }
        };
        group.setOrientation(LinearLayout.VERTICAL);
        return group;
    }

    private boolean compactRows() {
        android.content.res.Configuration cfg = getResources().getConfiguration();
        return cfg.screenWidthDp < 360 || cfg.fontScale > 1.1f;
    }

    private LinearLayout textBlock(String title, String summary) {
        LinearLayout col = column();
        col.setPadding(0, 0, ui.px(compactRows() ? 4 : 8), 0);
        TextView t = ui.label(title, 16, ui.text, true);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(t);
        if (summary != null) {
            TextView s = ui.label(summary, 13, ui.dim, false);
            s.setPadding(0, ui.px(4), 0, 0);
            s.setLineSpacing(0, 1.1f);
            col.addView(s);
        }
        return col;
    }

    private LinearLayout rowContainer(View.OnClickListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.px(60));
        boolean compact = compactRows();
        row.setPadding(ui.px(compact ? 12 : 17), ui.px(14), ui.px(compact ? 12 : 16), ui.px(14));
        if (l != null) row.setOnClickListener(l);
        return row;
    }

    private String pendingInfo;

    /** 下一个条目在标题后面加 ⓘ 提示按钮，点开显示说明（条目本身不放说明文字） */
    SettingsActivity info(String text) { pendingInfo = text; return this; }

    private void startRow(LinearLayout row, int icon, final String title, String summary) {
        if (icon != 0) {
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(ui.px(23), ui.px(23));
            size.rightMargin = ui.px(compactRows() ? 8 : 15);
            row.addView(ui.icon(icon, icon == R.drawable.ic_delete ? ui.danger : ui.accent, 23), size);
        }
        final String tip = pendingInfo;
        pendingInfo = null;
        if (tip == null) { row.addView(textBlock(title, summary), new LinearLayout.LayoutParams(0, -2, 1)); return; }
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        View text = textBlock(title, summary);
        head.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView i = ui.icon(R.drawable.ic_about, ui.dim, 18);
        i.setPadding(ui.px(6), ui.px(6), ui.px(6), ui.px(6));
        i.setContentDescription(title + "说明");
        i.setBackground(ui.ripple(null));
        i.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { ui.textDialog(title, tip).show(); } });
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(ui.px(30), ui.px(30));
        ip.leftMargin = ui.px(2);
        head.addView(i, ip);
        row.addView(head, new LinearLayout.LayoutParams(0, -2, 1));
    }

    TextView row(LinearLayout parent, int icon, String title, String summary, View.OnClickListener l) {
        LinearLayout row = rowContainer(l);
        startRow(row, icon, title, summary);
        TextView value = ui.label("", 14, ui.dim, false);
        row.addView(value);
        parent.addView(row);
        return value;
    }

    /** 版本和检查时间允许独占一行，避开右侧说明按钮和开关。 */
    TextView updateRow(LinearLayout parent, int icon, String title, String summary, View.OnClickListener action) {
        // 词包的版本、词数和拼写规则数在常见手机宽度上需要完整一行。
        if (!compactRows() && getResources().getConfiguration().screenWidthDp >= 412 && summary.indexOf('\n') < 0)
            return row(parent, icon, title, summary, action);
        LinearLayout block = rowContainer(action);
        block.setOrientation(LinearLayout.VERTICAL);
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        startRow(line, icon, title, null);
        TextView value = ui.label("", 14, ui.dim, false);
        line.addView(value);
        block.addView(line, new LinearLayout.LayoutParams(-1, -2));
        TextView detail = ui.label(summary, 13, ui.dim, false);
        detail.setPadding(ui.px(compactRows() ? 31 : 38), ui.px(3), 0, 0);
        detail.setLineSpacing(0, 1.1f);
        block.addView(detail, new LinearLayout.LayoutParams(-1, -2));
        parent.addView(block);
        return value;
    }

    /** 简单枚举存下标，自定义数值（如手写延时）保留原设置单位。 */
    void valueRow(LinearLayout group, int icon, final String title, String summary, final String[] labels,
                          final int[] values, final String key, final int fallback) {
        valueRow(group, icon, title, summary, labels, values, key, fallback, null);
    }

    /** 改设置前的确认：返回提示文字则先弹窗，用户确认后才生效；返回 null 直接生效 */
    interface Guard { String warn(int newValue); }

    void valueRow(LinearLayout group, int icon, final String title, String summary, final String[] labels,
                          final int[] values, final String key, final int fallback, final Guard guard) {
        LinearLayout line = rowContainer(null);
        startRow(line, icon, title, summary);
        int saved = prefs.getInt(key, values == null ? fallback : values[fallback]);
        int index = fallback;
        for (int i = 0; i < labels.length; i++) if ((values == null ? i : values[i]) == saved) index = i;
        final TextView value = ui.label(labels[index], 15, ui.dim, false);
        value.setTag(index);
        line.addView(value);
        line.addView(ui.icon(R.drawable.ic_next, ui.dim, 19));
        line.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                ui.choice(title, labels, (Integer) value.getTag(), new PreludeUi.OnPick() {
                    public void pick(final int i) {
                        final int v = values == null ? i : values[i];
                        final Runnable apply = new Runnable() { public void run() {
                            prefs.edit().putInt(key, v).apply();
                            value.setTag(i);
                            value.setText(labels[i]);
                        } };
                        String w = guard == null ? null : guard.warn(v);
                        if (w == null) { apply.run(); return; }
                        ui.dialog("改为" + labels[i] + "？", w, null,
                                new PreludeUi.Btn("取消", 0, null),
                                new PreludeUi.Btn("删除并更改", 1, apply)).show();
                    }
                }).show();
            }
        });
        group.addView(line);
    }

    /** 测试振动：分别试两条通道，并显示设备信息，方便判断是哪一环没生效。 */
    private void vibTest() {
        final Haptics h = new Haptics(this);
        final int level = Math.max(1, prefs.getInt("vib", 2));
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        final TextView info = ui.label("", 14, ui.dim, false);
        info.setLineSpacing(0, 1.22f);
        final Runnable show = new Runnable() {
            public void run() {
                String err = Haptics.lastError;
                info.setText("振动马达：" + (h.hasVibrator() ? "有" : "未检测到")
                        + "\n强度可调：" + (h.hasAmplitude() ? "是" : "否（用系统预设效果）")
                        + "\n系统版本：Android " + android.os.Build.VERSION.RELEASE + "（API " + android.os.Build.VERSION.SDK_INT + "）"
                        + "\n机型：" + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                        + "\n系统开关：" + Haptics.systemSwitches(SettingsActivity.this)
                        + "\n振动方式：" + new String[]{"自动", "系统触感", "马达直驱"}[Math.max(0, Math.min(2, prefs.getInt("vib_mode", 0)))]
                        + "，强度 " + prefs.getInt("vib", 2)
                        + "\n键盘最近一次：" + (Haptics.lastTap != null ? Haptics.lastTap : "还没有记录（先在键盘上按几个键）")
                        + (err != null ? "\n最近错误：" + err : ""));
            }
        };
        show.run();
        body.addView(info);
        LinearLayout btns = new LinearLayout(this);
        btns.setPadding(0, ui.px(14), 0, 0);
        TextView sys = ui.pillButton("系统触感", 0, new View.OnClickListener() {
            public void onClick(View v) {
                boolean ok = h.system(v, level);
                if (!ok) Haptics.lastError = "系统触感被拒绝（可能关闭了系统触摸反馈）";
                show.run();
            }
        });
        TextView mot = ui.pillButton("马达直驱", 1, new View.OnClickListener() {
            public void onClick(View v) { h.motor(level); show.run(); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.rightMargin = ui.px(8);
        btns.addView(sys, lp);
        btns.addView(mot, new LinearLayout.LayoutParams(0, -2, 1));
        body.addView(btns);
        TextView tip = ui.label("哪个按钮有振动，就在\u201c振动方式\u201d里选它。都没有：打开系统设置里的触摸反馈/键盘振动，关闭省电和勿扰后再试。", 13, ui.dim, false);
        tip.setPadding(0, ui.px(14), 0, 0);
        body.addView(tip);
        ui.dialog("测试振动", null, body, new PreludeUi.Btn("完成", 1, null)).show();
    }

    private Switch privacySwitch;

    // 固定滑块占位宽度，避免系统根据圆点的大小改变开关轨道。
    private ShapeDrawable switchThumb(int color, final int radius) {
        ShapeDrawable thumb = new ShapeDrawable() {
            @Override public void draw(Canvas c) {
                Rect bounds = getBounds();
                float offset = (radius == 10 ? -2 : 2) * ui.dp;
                c.drawCircle(bounds.exactCenterX() + offset, bounds.exactCenterY(), ui.px(radius), getPaint());
            }
        };
        thumb.setIntrinsicWidth(ui.px(25));
        thumb.setIntrinsicHeight(ui.px(30));
        thumb.getPaint().setColor(color);
        return thumb;
    }

    private Switch makeSwitch() {
        Switch control = new Switch(this);
        int[] checked = {android.R.attr.state_checked};
        GradientDrawable off = ui.round(ui.field, 20);
        off.setStroke(ui.px(1.6f), ui.dim);
        off.setSize(ui.px(50), ui.px(30));
        GradientDrawable on = ui.round(ui.accent, 20);
        on.setSize(ui.px(50), ui.px(30));
        StateListDrawable track = new StateListDrawable();
        track.addState(checked, on);
        track.addState(new int[0], off);
        StateListDrawable thumb = new StateListDrawable();
        thumb.addState(checked, switchThumb(ui.onAccent, 10));
        thumb.addState(new int[0], switchThumb(ui.dim, 8));
        control.setShowText(false);
        control.setSwitchMinWidth(ui.px(50));
        control.setThumbDrawable(thumb);
        control.setTrackDrawable(track);
        control.setSplitTrack(false);
        control.setBackground(null);
        control.setMinHeight(ui.px(32));
        return control;
    }

    void switchRow(LinearLayout parent, int icon, String title, String summary, final String key, boolean def) {
        final Switch sw = makeSwitch();
        if ("privacy".equals(key)) privacySwitch = sw;
        LinearLayout row = rowContainer(new View.OnClickListener() {
            public void onClick(View v) { sw.toggle(); }
        });
        startRow(row, icon, title, summary);
        sw.setContentDescription(title);
        sw.setChecked(prefs.getBoolean(key, def));
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean on) {
                if (prefs.getBoolean(key, !on) == on) return;
                SharedPreferences.Editor edit = prefs.edit().putBoolean(key, on);
                if (key.equals("clip_verification") || key.equals("privacy"))
                    edit.putLong("verification_after", System.currentTimeMillis());
                edit.apply();
                Engine e = ShurufaIME.engine();
                EnglishEngine g = ShurufaIME.english();
                if (key.equals("clip_record")) {
                    if (on) prefs.edit().putLong("clip_after", System.currentTimeMillis()).apply();
                    else clearRecordedClips();
                }
                // The IME listener combines this preference with the active field's privacy flags.
                if (e != null) {
                    if (key.equals("instant_learning")) e.reviewFirst = !on;
                    if (key.equals("symbol_cand")) e.offerSymbols = on;
                    if (key.equals("incomplete_rank")) e.enhanceIncomplete = on;
                    if (key.equals("prefer_chat")) e.preferChat = on;
                    if (key.equals("predict_empty")) e.offerEmpty = on;
                    if (key.equals("predict_start")) e.offerStarters = on;
                    if (key.equals("predict_next")) e.offerNext = on;
                    if (key.equals("predict_complete")) e.offerCompletions = on;
                    if (key.equals("record_chinese")) e.recordHistory = on;
                }
                if (key.equals("neural") && e != null) e.alpha = on ? 0.3 : 0.0;
                if (key.equals("correction")) { if (e != null) e.correction = on; if (g != null) g.correction = on; }
            }
        });
        row.addView(sw);
        parent.addView(row);
    }
}
