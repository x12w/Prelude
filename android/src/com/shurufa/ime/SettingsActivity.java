package com.shurufa.ime;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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
import android.widget.SeekBar;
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
    private String language, subMode;
    private boolean switching;
    private KeyboardPresets presetSheet;
    private int languageListY, methodsY, reviewY;
    private String reviewLanguage;
    private int tab;
    private LinearLayout top, tabBar;
    private ScrollView content;
    private EditText homeTrial;
    private boolean keyboardVisible;
    private int setupState = -1;
    private boolean showNews;
    private TextView modeTitle;
    private TextView lastUpdateCheck;
    private int lookListY;
    private KeyboardArt art;
    private boolean reviewOpen;
    private int reviewReturn = 2;   // 从预测引擎页进入审阅时，返回预测引擎页
    static final int TAB_PREDICTION = 4;
    private boolean chineseResources;
    private int resourcesY;
    private PredictionSettings predictions;
    private ReviewPage review;
    private RecordTransferUi recordTransfer;
    private boolean foreground;

    boolean showingPrediction() {
        return (tab==TAB_PREDICTION || tab==1 && chineseResources) && "zh".equals(language)
                && foreground && !isFinishing();
    }
    boolean showingResources() { return showingPrediction() && chineseResources; }
    void openChineseResources() {
        if (!"zh".equals(language) || (tab!=1 && tab!=TAB_PREDICTION)) return;
        resourcesY=content.getScrollY();
        chineseResources=true;
        showTab(tab);
        predictions.resume();
    }
    void interestLink(LinearLayout group,final String code) {
        TextView link=row(group,R.drawable.ic_interests,I18n.t("兴趣词库"),InterestActivity.summary(this,code),
                new View.OnClickListener() {
                    public void onClick(View v) { InterestActivity.open(SettingsActivity.this,code); }
                });
        ((View)link.getParent()).setTag("interests.open");
        link.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,ui.dim,19),null);
    }
    boolean showingReview(ReviewPage page) { return review == page && tab == 2 && reviewOpen && recordsUnlocked && foreground && !isFinishing(); }
    boolean showingRecords() {
        return tab==2 && !reviewOpen && foreground && recordsUnlocked && !isFinishing() && !isDestroyed();
    }
    void refreshRecords(int sections) {
        if (!showingRecords()) return;
        recQuery="";
        recLimit=100;
        recTab=Integer.numberOfTrailingZeros(sections);
        recordPack=null;
        showTab(2);
    }

    @Override public Object onRetainNonConfigurationInstance() {
        return recordTransfer==null ? null : recordTransfer.retained();
    }

    void openReview() {
        reviewReturn = tab == TAB_PREDICTION ? TAB_PREDICTION : 2;
        reviewLanguage = language;
        reviewY = content.getScrollY();
        reviewOpen = true;
        showTab(2);
    }

    void openLanguage(String code) {
        if (tab!=1 && tab!=TAB_PREDICTION) return;
        languageListY = content.getScrollY();
        language = code;
        subMode = null;
        showTab(tab);
        if (showingPrediction()) predictions.resume();
    }

    private void openMethod(String mode) {
        methodsY = content.getScrollY();
        subMode = mode;
        showTab(1);
    }

    private void intentPage(Intent intent) {
        tab = intent.getIntExtra("tab",0);
        language = intent.getStringExtra("language");
        switching=false;
        chineseResources=false;
        subMode = null;
        languageListY = methodsY = 0;
        reviewOpen = false;
        lookEdit = null;
    }
    void refreshPrediction() {
        if (showingPrediction()) showTab(tab, content.getScrollY());
    }

    @Override protected void onCreate(Bundle b) {
        ui = new PreludeUi(this);
        setTheme(ui.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(b);
        if (OnboardingActivity.needed(this)) {
            startActivity(new Intent(this, OnboardingActivity.class));
            finish();
            return;
        }
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        LanguagePacks.attach(this);
        // 旧版“句首建议”同时控制空白输入框。迁移一次，之后两个开关各自生效。
        if (!prefs.contains("predict_empty"))
            prefs.edit().putBoolean("predict_empty", prefs.getBoolean("predict_start", true)).apply();
        PredictionPrefs.migrate(prefs);
        predictions = new PredictionSettings(this, ui);
        presetSheet = new KeyboardPresets(this,ui,prefs);
        recordTransfer = new RecordTransferUi(this,getLastNonConfigurationInstance());
        PredictionUpdates.onUse(this);
        imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        applyWindowColors();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        if (b == null && getIntent() != null && getIntent().hasExtra("tab")) {
            intentPage(getIntent());
        }
        if (b != null) {
            tab = b.getInt("tab", 0);
            subMode = b.getString("sub");
            switching = b.getBoolean("switching");
            language = b.getString("language");
            languageListY = b.getInt("languagesY");
            methodsY = b.getInt("methodsY");
            resourcesY=b.getInt("resourcesY");
            chineseResources=b.getBoolean("chineseResources");
            reviewY = b.getInt("reviewY");
            reviewLanguage = b.getString("reviewLanguage");
            recTab = b.getInt("records", 0);
            recordPack=b.getString("recordPack");
            if (recTab<0 || recTab>3 || recTab==3 && !LanguageProfile.validCode(recordPack)) recTab=0;
            lookEdit = b.getString("look");
            lookGroup = b.getInt("lookGroup", -1);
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
        Intent launch=getIntent();
        if (b!=null) showNews=b.getBoolean("showNews") && prefs.getBoolean(UpdateBulletin.ENABLED,true);
        else if (tab==0 && (launch==null || !launch.hasExtra("tab") &&
                (launch.getAction()==null || Intent.ACTION_MAIN.equals(launch.getAction())))) {
            try {
                int version=getPackageManager().getPackageInfo(getPackageName(),0).versionCode;
                showNews=UpdateBulletin.visit(prefs,version);
            } catch (android.content.pm.PackageManager.NameNotFoundException ignored) { }
        }
        showTab(tab, b == null || tab == 2 ? 0 : b.getInt("scrollY", 0));
        if (language!=null) InputSetup.restore(ui,b,language,null);
        if (b!=null && tab==1 && b.containsKey("presetChoice")) presetSheet.open(b);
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
            intentPage(i);
            showTab(tab);
        }
    }

    @Override protected void onDestroy() {
        if (presetSheet!=null) presetSheet.close();
        InputSetup.close(ui);
        AppDownloadService.detach(this);
        dismissDownloadProgress();
        if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(this);
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        InputSetup.snapshot(ui,out);
        if (presetSheet!=null) presetSheet.snapshot(out);
        out.putInt("tab", tab);
        out.putString("sub", subMode);
        out.putBoolean("switching",switching);
        out.putString("language",language);
        out.putBoolean("showNews",showNews);
        out.putInt("languagesY",languageListY);
        out.putInt("methodsY",methodsY);
        out.putInt("resourcesY",resourcesY);
        out.putBoolean("chineseResources",chineseResources);
        out.putInt("reviewY",reviewY);
        out.putString("reviewLanguage",reviewLanguage);
        out.putInt("records", recTab);
        out.putString("recordPack",recordPack);
        out.putString("look", lookEdit);
        out.putInt("lookGroup", lookGroup);
        out.putInt("lookListY", lookListY);
        if (content != null && tab != 2) out.putInt("scrollY", content.getScrollY());
        out.putInt("reviewReturn", reviewReturn);
        out.putBoolean("review", reviewOpen);
    }

    @Override public void onBackPressed() {
        if (reviewOpen) {
            reviewOpen = false;
            language = reviewLanguage;
            showTab(reviewReturn,reviewY);
        } else if (chineseResources) { chineseResources=false; showTab(tab,resourcesY); }
        else if (switching) { switching=false; showTab(1,languageListY); }
        else if (subMode != null) { subMode = null; showTab(1, methodsY); }
        else if (language != null) { language = null; showTab(tab, languageListY); }
        else if (tab == 3 && lookEdit != null) { lookEdit = null; showTab(3, lookListY); }
        else super.onBackPressed();
    }

    @Override protected void onResume() {
        super.onResume();
        if (content == null) return;  // 首次启动已转到引导页
        foreground = true;
        AppDownloadService.attach(this);
        // 从设置重看引导时复用原 Activity，颜色可能已在引导里改变。
        I18n.load(this);
        if (!ui.language.equals(I18n.current()) || ui.dark != PreludeUi.isDark(this) || ui.palette != PreludeUi.paletteOf(this)) repaintPage();
        if (tab == 0) refreshSetup();
        if (showingPrediction()) predictions.resume();
        if (Feedback.pending(this) > 0) sendFeedback(false);   // 有待发反馈：按退避时间补发
        if (tab == 2) {
            if (!recordsUnlocked) showTab(2);
            else if (recList != null) fillRecords();
            recordTransfer.resume();
        }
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
        if (recordTransfer!=null) recordTransfer.lock();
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
        Intent i = km == null ? null : km.createConfirmDeviceCredentialIntent(I18n.t("验证身份"), I18n.t("用指纹、人脸或锁屏密码查看输入记录"));
        if (i == null) { android.widget.Toast.makeText(this, I18n.t("手机未设置锁屏，无法使用指纹/人脸"), android.widget.Toast.LENGTH_SHORT).show(); return; }
        authPending = true;
        startActivityForResult(i, req);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req==InterestActivity.REQUEST) {
            if (res==RESULT_OK && content!=null) showTab(tab,content.getScrollY());
            return;
        }
        if (recordTransfer!=null && recordTransfer.result(req,res,data,tab==2 && !reviewOpen)) return;
        if (req == REQ_SIZE) {
            if (res == RESULT_OK && tab == 1) showTab(tab,content.getScrollY());
            return;
        }
        if (req == PredictionSettings.PICK || req == PredictionSettings.PICK_DIRECTORY) {
            if (res == RESULT_OK && data != null && data.getData() != null && chineseResources && "zh".equals(language))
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
        final EditText a = ui.passwordField(I18n.t("新密码（至少 4 位）")), b = ui.passwordField(I18n.t("再输一次"));
        body.addView(a);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = ui.px(10);
        body.addView(b, lp);
        ui.dialog(reset ? I18n.t("重设记录密码") : I18n.t("设置记录密码"), null, body,
                new PreludeUi.Btn(I18n.t("取消"), 0, null),
                new PreludeUi.Btn(I18n.t("确定"), 1, new Runnable() {
                    public void run() {
                        String x = a.getText().toString(), y = b.getText().toString();
                        if (x.length() < 4) { toast(I18n.t("密码至少 4 位")); passwordDialog(reset); return; }
                        if (!x.equals(y)) { toast(I18n.t("两次输入不一致")); passwordDialog(reset); return; }
                        RecordLock.setPassword(SettingsActivity.this, x);
                        recordsUnlocked = true;
                        toast(I18n.t("已设置记录密码"));
                        showTab(2);
                    }
                })).show();
    }

    private void unlockDialog() {
        final EditText a = ui.passwordField(I18n.t("记录密码"));
        ui.dialog(I18n.t("输入记录密码"), null, a,
                new PreludeUi.Btn(I18n.t("取消"), 0, null),
                new PreludeUi.Btn(I18n.t("解锁"), 1, new Runnable() {
                    public void run() {
                        if (RecordLock.check(SettingsActivity.this, a.getText().toString())) { recordsUnlocked = true; showTab(2); }
                        else { toast(I18n.t("密码不对")); unlockDialog(); }
                    }
                })).show();
    }

    // —— 快速输入 ——
    private void buildQuick(LinearLayout page) {
        page.addView(header(I18n.t("快速输入")));
        LinearLayout c = card();
        final List<String> items = QuickText.list(this);
        for (int i = 0; i < items.size(); i++) {
            final int idx = i;
            row(c, R.drawable.ic_text, items.get(i).replace('\n', ' '), null, new View.OnClickListener() {
                public void onClick(View v) { quickDialog(idx); }
            });
        }
        row(c, R.drawable.ic_edit, I18n.t("添加常用文本"), items.isEmpty() ? I18n.t("邮箱、手机号、地址等，在键盘顶栏一键输入") : null, new View.OnClickListener() {
            public void onClick(View v) { quickDialog(-1); }
        });
        page.addView(c);
    }

    /** 新增（idx < 0）或编辑一条快速输入 */
    private void quickDialog(final int idx) {
        final List<String> items = QuickText.list(this);
        final EditText f = ui.field(I18n.t("例如 name@example.com"), idx >= 0 ? items.get(idx) : "");
        f.setMinLines(1);
        f.setMaxLines(4);
        PreludeUi.Btn ok = new PreludeUi.Btn(I18n.t("保存"), 1, new Runnable() {
            public void run() {
                String t = f.getText().toString().trim();
                if (t.isEmpty()) return;
                if (idx >= 0) items.set(idx, t); else items.add(t);
                QuickText.save(SettingsActivity.this, items);
                showTab(0);
            }
        });
        if (idx < 0) ui.dialog(I18n.t("添加快速输入"), null, f, new PreludeUi.Btn(I18n.t("取消"), 0, null), ok).show();
        else ui.dialog(I18n.t("编辑快速输入"), null, f, new PreludeUi.Btn(I18n.t("删除"), 0, new Runnable() {
            public void run() { items.remove(idx); QuickText.save(SettingsActivity.this, items); showTab(0); }
        }), new PreludeUi.Btn(I18n.t("取消"), 0, null), ok).show();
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

    private int lookGroup = -1;
    private void buildLook(LinearLayout page) {
        if (lookEdit != null) {
            Skin.Profile p = Skin.get(this, lookEdit);
            if (p != null) { buildLookEdit(page, p); return; }
            lookEdit = null;
        }
        page.addView(header(I18n.t("显示")));
        LinearLayout disp = card();
        choiceRow(disp, R.drawable.ic_palette, I18n.t("显示模式"), null, PreludeUi.THEME_MODES, PreludeUi.themeMode(this), new PreludeUi.OnPick() {
            public void pick(int i) {
                if (i == PreludeUi.themeMode(SettingsActivity.this)) return;
                prefs.edit().putInt("theme_mode", i).apply();
                refreshLook();
            }
        });
        switchRow(disp, R.drawable.ic_shield, I18n.t("减少透明度"),
                I18n.t("磨砂和玻璃样式使用实色底，保留自选图片。"), Skin.REDUCE_TRANSPARENCY, false);
        switchRow(disp, R.drawable.ic_tune, I18n.t("简化装饰"),
                I18n.t("减少键盘上的纹样、光效和装饰线。"), Skin.QUIET, false);
        switchRow(disp, R.drawable.ic_palette, I18n.t("按样式记住颜色"),
                I18n.t("首次使用新样式时优先用推荐色，之后恢复上次选择的颜色。"), Skin.REMEMBER, false);
        page.addView(disp);

        String active = Skin.activeId(this);
        int w = Math.min(ui.px(640), getResources().getDisplayMetrics().widthPixels - ui.px(32));
        LinearLayout title = new LinearLayout(this);
        title.addView(header(I18n.t("配色与按键样式")), new LinearLayout.LayoutParams(0, -2, 1));
        TextView color = header(I18n.t(PreludeUi.COLORS[ui.palette]));
        color.setTextColor(ui.dim);
        color.setPadding(ui.px(6), ui.px(20), ui.px(12), ui.px(9));
        Skin.Profile current = Skin.get(this, active);
        if (current != null && Skin.fixed(current.style)) color.setVisibility(View.GONE);
        final int suggested = current != null && current.builtin() ? Skin.suggestedPalette(current.style) : -1;
        if (suggested >= 0 && suggested != ui.palette) {
            String reset = I18n.format("恢复推荐色 · %s", I18n.t(PreludeUi.COLORS[suggested]));
            color.setCompoundDrawablesRelative(null, null, ui.glyph(R.drawable.ic_layout_undo, ui.accent, 18), null);
            color.setCompoundDrawablePadding(ui.px(6));
            color.setTooltipText(reset);
            color.setContentDescription(color.getText() + " · " + reset);
            color.setTag("appearance.resetColor");
            color.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { applyProfile(Skin.presetId(current.style, suggested)); }
            });
        }
        color.setMaxWidth(w * 2 / 5);
        ui.fitLines(color, 11, 14, 1);
        title.addView(color);
        page.addView(title);
        page.addView(LookPicker.styleCards(this, ui, active, w, new LookPicker.OnPick() {
            public void pick(Skin.Profile p) { if (!p.id.equals(Skin.activeId(SettingsActivity.this))) applyProfile(p.id); }
        }));
        TextView tip = ui.label(I18n.t("点按圆点切换配色。新建方案可自选背景和按键样式。"), 13, ui.dim, false);
        tip.setPadding(ui.px(6), 0, 0, ui.px(4));
        if (current == null || !Skin.fixed(current.style)) page.addView(tip);

        page.addView(header(I18n.t("风格预设")));
        page.addView(LookPicker.presetCards(this, ui, active, w, lookGroup, new LookPicker.OnPick() {
            public void pick(Skin.Profile p) { if (!p.id.equals(Skin.activeId(SettingsActivity.this))) applyProfile(p.id); }
        }, new PreludeUi.OnPick() {
            public void pick(int group) { lookGroup = group; }
        }));

        page.addView(header(I18n.t("我的方案")));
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
                TextView cur = ui.label(I18n.t("使用中"), 13, ui.onTonal, true);
                cur.setBackground(ui.round(ui.tonal, 16));
                cur.setPadding(ui.px(11), ui.px(5), ui.px(11), ui.px(5));
                bar.addView(cur);
            } else {
                bar.addView(ui.pillButton(I18n.t("使用"), 1, new View.OnClickListener() {
                    public void onClick(View v) { applyProfile(p.id); }
                }));
            }
            LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(-2, -2);
            gap.leftMargin = ui.px(6);
            bar.addView(ui.pillButton(I18n.t("更多"), 0, new View.OnClickListener() {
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
        page.addView(ui.pillButton(I18n.t("新建方案"), 1, new View.OnClickListener() {
            public void onClick(View v) {
                Skin.Profile source = Skin.get(SettingsActivity.this, active);
                nameDialog(I18n.t("新建方案"), I18n.t("我的方案 ") + (Skin.all(SettingsActivity.this).size() - Skin.presets().size()),
                        source != null && source.builtin() ? source : null, false);
            }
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
                    case "复制": nameDialog(I18n.t("复制方案"), p.name + I18n.t(" 副本"), p, false); break;
                    case "重命名": nameDialog(I18n.t("重命名"), p.name, p, true); break;
                    case "删除": confirmDelete(p); break;
                }
            }
        }).show();
    }

    /** 新建 / 复制（from 为来源）/ 重命名（rename = true） */
    private void nameDialog(String title, String def, final Skin.Profile from, final boolean rename) {
        final EditText f = ui.field(I18n.t("方案名称"), def);
        f.setSingleLine(true);
        ui.dialog(title, null, f, new PreludeUi.Btn(I18n.t("取消"), 0, null), new PreludeUi.Btn(I18n.t("确定"), 1, new Runnable() {
            public void run() {
                String n = f.getText().toString().trim();
                if (n.isEmpty()) n = I18n.t("未命名");
                if (rename) { from.name = n; Skin.save(SettingsActivity.this, from); refreshLook(); return; }
                Skin.Profile p = Skin.create(SettingsActivity.this, n, from);
                editLook(p.id);
            }
        })).show();
    }

    private void confirmDelete(final Skin.Profile p) {
        ui.dialog(I18n.format("删除“%s”？",p.name), I18n.t("方案里的图片会一起删除。正在使用时会切回默认方案。"), null,
                new PreludeUi.Btn(I18n.t("取消"), 0, null),
                new PreludeUi.Btn(I18n.t("删除"), 1, new Runnable() {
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
        final TextView value = ui.label(I18n.t(labels[Math.max(0, Math.min(index, labels.length - 1))]), 15, ui.dim, false);
        value.setTag(index);
        limitValue(value);
        line.addView(value);
        line.addView(ui.icon(R.drawable.ic_next, ui.dim, 19));
        line.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String[] hints=labels==CompositionExit.MOVE_LABELS ? CompositionExit.MOVE_HINTS : null;
                ui.choice(title, labels,hints, (Integer) value.getTag(), new PreludeUi.OnPick() {
                    public void pick(int i) { value.setTag(i); value.setText(I18n.t(labels[i])); pick.pick(i); }
                }).show();
            }
        });
        group.addView(line);
    }

    private static final int[] ALPHAS = {100, 80, 60, 40, 0};

    private void buildLookEdit(LinearLayout page, final Skin.Profile p) {
        final boolean on = p.id.equals(Skin.activeId(this));
        page.addView(header(I18n.t("预览")));
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setBackground(ui.round(ui.card, 24));
        box.setPadding(ui.px(6), ui.px(6), ui.px(6), ui.px(6));
        preview = LookPicker.preview(this, p);
        box.addView(preview, new android.widget.FrameLayout.LayoutParams(-1, -2));
        View shield = new View(this);   // 预览只看不点
        shield.setOnTouchListener(new View.OnTouchListener() { public boolean onTouch(View v, android.view.MotionEvent e) { return true; } });
        box.addView(shield, new android.widget.FrameLayout.LayoutParams(-1, -1));
        page.addView(box);

        page.addView(header(I18n.t("方案")));
        LinearLayout b = card();
        TextView nm = row(b, R.drawable.ic_edit, I18n.t("名称"), null, p.builtin() ? null : new View.OnClickListener() {
            public void onClick(View v) { nameDialog(I18n.t("重命名"), p.name, p, true); }
        });
        nm.setText(p.name);
        if (!Skin.fixed(p.style)) choiceRow(b, R.drawable.ic_palette, I18n.t("主题配色"), null, PreludeUi.COLORS, p.palette, new PreludeUi.OnPick() {
            public void pick(int i) {
                p.palette = i;
                Skin.save(SettingsActivity.this, p);
                if (on) refreshLook(); else preview.setPreview(p);
            }
        });
        TextView style = row(b, R.drawable.ic_tune, I18n.t("按键样式"), null, new View.OnClickListener() {
            public void onClick(View v) {
                LookPicker.chooseStyle(ui, p.style, new PreludeUi.OnPick() {
                    public void pick(int i) {
                        if (p.style == i) return;
                        p.style = i;
                        Skin.save(SettingsActivity.this, p);
                        refreshLook();
                    }
                });
            }
        });
        style.setText(I18n.t(Skin.STYLES[p.style]));
        style.setCompoundDrawablesRelative(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        TextView use = row(b, R.drawable.ic_active, on ? I18n.t("正在使用") : I18n.t("使用此方案"), null, on ? null : new View.OnClickListener() {
            public void onClick(View v) { applyProfile(p.id); }
        });
        if (!on) {
            use.setText(I18n.t("使用"));
            use.setTextColor(ui.onAccent);
            use.setPadding(ui.px(14), ui.px(7), ui.px(14), ui.px(7));
            use.setBackground(ui.round(ui.accent, 20));
        }
        page.addView(b);

        if (p.builtin()) {
            LinearLayout d = card();
            row(d, R.drawable.ic_about, I18n.t("内置方案不能设置图片"), I18n.t("复制一份后可以自定义背景和按键"), new View.OnClickListener() {
                public void onClick(View v) { nameDialog(I18n.t("复制方案"), p.name + I18n.t(" 副本"), p, false); }
            });
            page.addView(d);
            return;
        }
        page.addView(header(I18n.t("图片")));
        LinearLayout k = card();
        for (int i = 0; i < Skin.SLOTS.length; i++) {
            final int slot = i;
            TextView v = row(k, R.drawable.ic_edit, I18n.t(Skin.SLOT_NAMES[i]), null, new View.OnClickListener() {
                public void onClick(View x) { skinSlotMenu(p, slot); }
            });
            v.setText(Skin.has(this, p.id, Skin.SLOTS[i]) ? I18n.t("已设置") : I18n.t("未设置"));
        }
        page.addView(k);

        page.addView(header(I18n.t("按键")));
        LinearLayout t = card();
        int ai = 1;
        for (int i = 0; i < ALPHAS.length; i++) if (ALPHAS[i] == p.keyAlpha) ai = i;
        choiceRow(t, R.drawable.ic_tune, I18n.t("按键透明度"), I18n.t("有背景图、按键没有单独图片时生效"),
                new String[]{I18n.t("不透明"), "80%", "60%", "40%", I18n.t("全透明")}, ai, new PreludeUi.OnPick() {
                    public void pick(int i) { p.keyAlpha = ALPHAS[i]; Skin.save(SettingsActivity.this, p); preview.setPreview(p); }
                });
        choiceRow(t, R.drawable.ic_text, I18n.t("按键文字颜色"), null, new String[]{I18n.t("自动（按背景亮度）"), I18n.t("白色"), I18n.t("黑色")}, p.textColor, new PreludeUi.OnPick() {
            public void pick(int i) { p.textColor = i; Skin.save(SettingsActivity.this, p); preview.setPreview(p); }
        });
        page.addView(t);
    }

    private void skinSlotMenu(final Skin.Profile p, final int slot) {
        final String id = Skin.SLOTS[slot];
        String[] opts = Skin.has(this, p.id, id) ? new String[]{I18n.t("选择图片"), I18n.t("移除图片")} : new String[]{I18n.t("选择图片")};
        ui.choice(I18n.t(Skin.SLOT_NAMES[slot]), opts, -1, new PreludeUi.OnPick() {
            public void pick(int i) {
                if (i == 0) {
                    Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    pick.addCategory(Intent.CATEGORY_OPENABLE);
                    pick.setType("image/*");
                    try { startActivityForResult(pick, REQ_IMG + slot); } catch (Exception e) { toast(I18n.t("没有可用的图片选择器")); }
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
                        if (msg != null) toast(I18n.t("导入失败：") + msg);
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
        TextView t = ui.label(has ? I18n.t("输入记录已加锁") : I18n.t("设置记录密码"), 22, ui.text, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, ui.px(18), 0, ui.px(8));
        c.addView(t);
        TextView sub = ui.label(recordTransfer.waiting() ? I18n.t("解锁后继续导入备份") : has ? I18n.t("验证后查看输入历史和训练数据") : I18n.t("查看输入历史和训练数据前需要验证"), 14, ui.dim, false);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, 0, 0, ui.px(24));
        c.addView(sub);

        final EditText a = ui.passwordField(has ? I18n.t("记录密码") : I18n.t("新密码（至少 4 位）"));
        a.setGravity(Gravity.CENTER);
        c.addView(a, new LinearLayout.LayoutParams(-1, -2));
        final EditText b = has ? null : ui.passwordField(I18n.t("再输一次"));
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
                    err.setText(I18n.t("密码不对，请重试"));
                } else {
                    if (x.length() < 4) err.setText(I18n.t("密码至少 4 位"));
                    else if (!x.equals(b.getText().toString())) err.setText(I18n.t("两次输入不一致"));
                    else {
                        RecordLock.setPassword(SettingsActivity.this, x);
                        recordsUnlocked = true;
                        toast(I18n.t("已设置记录密码"));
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
        c.addView(ui.pillButton(has ? I18n.t("解锁") : I18n.t("设置密码"), 1, new View.OnClickListener() {
            public void onClick(View v) { submit.run(); }
        }), lp);
        if (bio) {
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(-1, -2);
            bl.topMargin = ui.px(10);
            c.addView(ui.pillButton(I18n.t("使用指纹 / 人脸"), 2, new View.OnClickListener() {
                public void onClick(View v) { systemAuth(REQ_UNLOCK); }
            }), bl);
        }
        if (has) {
            LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(-2, -2);
            fl.topMargin = ui.px(6);
            c.addView(ui.pillButton(I18n.t("忘记密码"), 0, new View.OnClickListener() {
                public void onClick(View v) { forgotPassword(); }
            }), fl);
        }
        page.addView(c);
        if (bio && foreground && !autoBioTried) { autoBioTried = true; systemAuth(REQ_UNLOCK); }
    }

    /** 忘记密码：手机有锁屏就用锁屏验证后重设；否则只能清空记录后重设 */
    private void forgotPassword() {
        if (deviceSecure()) { systemAuth(REQ_RESET); return; }
        ui.dialog(I18n.t("忘记记录密码"), I18n.t("手机没有设置锁屏，无法验证身份。可以清空全部输入记录后重新设置密码。"), null,
                new PreludeUi.Btn(I18n.t("取消"), 0, null),
                new PreludeUi.Btn(I18n.t("清空并重设"), 1, new Runnable() {
                    public void run() {
                        userModel().clear();
                        enModel().clearUser();
                        ShurufaIME.userFile(SettingsActivity.this).delete();
                        ShurufaIME.enUserFile(SettingsActivity.this).delete();
                        clearLanguageCounts();
                        clearRecordedClips();
                        PredictionUpdates.onUse(SettingsActivity.this);
                        passwordDialog(true);
                    }
                })).show();
    }

    /** 已解锁的记录页底部：锁的设置 */
    private void buildLockOptions(LinearLayout page) {
        page.addView(header(I18n.t("记录锁")));
        LinearLayout c = card();
        if (deviceSecure()) switchRow(c, R.drawable.ic_shield, I18n.t("指纹 / 人脸解锁"), I18n.t("也可用锁屏密码验证"), "lock_bio", true);
        row(c, R.drawable.ic_edit, I18n.t("更改记录密码"), null, new View.OnClickListener() {
            public void onClick(View v) { passwordDialog(true); }
        });
        row(c, R.drawable.ic_shield, I18n.t("立即锁定"), null, new View.OnClickListener() {
            public void onClick(View v) { recordsUnlocked = false; showTab(2); }
        });
        page.addView(c);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && tab == 0) refreshSetup();
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences p, String key) {
        if (DeleteSwipe.preference(key)) refreshDeleteRow(getWindow().getDecorView());
        if (UpdateBulletin.ENABLED.equals(key) && !p.getBoolean(key,true)) {
            showNews=false;
            View news=content.findViewWithTag("news.card");
            if (news!=null) news.setVisibility(View.GONE);
        }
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
        } else if (tab==TAB_PREDICTION && language!=null && (PredictionPrefs.key(language,"touch_prior").equals(key)
                || "en".equals(language) && (PredictionPrefs.key("en","correction").equals(key) || "en_predict".equals(key)))) {
            showTab(tab,content.getScrollY());
        } else if ("neural".equals(key) || "incomplete_rank".equals(key) || "habit_adapt".equals(key)) {
            refreshPrediction();
        } else if (LanguageDownloads.AUTO.equals(key) || InterestStore.AUTO.equals(key)) {
            if (p.getBoolean(key,false)) LanguageDownloads.onList(this);
        } else if (AppUpdate.BETA.equals(key)) {
            AppDownloadService.clearResult(this);
            refreshLastCheck();
        } else if (InputChoices.REVISION.equals(key)) {
            if (subMode!=null && !KeyboardLayout.known(subMode)) subMode=null;
            if (tab==1 || tab==0 || tab==TAB_PREDICTION) showTab(tab,content.getScrollY());
        } else if ("mode".equals(key) || "start_english".equals(key) || LanguagePacks.REVISION.equals(key)) {
            if (tab == 0 && modeTitle != null) {
                modeTitle.setText(modeName());
                art.setMode(displayMode());
            } else if (tab == 1 || tab == TAB_PREDICTION && (language==null || LanguagePacks.REVISION.equals(key)))
                showTab(tab,content.getScrollY());
        } else if ("privacy".equals(key) && privacySwitch != null) {
            privacySwitch.setChecked(p.getBoolean("privacy", false));
        }
    }

    private void showTab(int t) { showTab(t, 0); }

    private void showTab(int t, int scrollY) {
        if (t < 0 || t >= TABS.length) t = 0;
        if (t!=0) showNews=false;
        if (t != 1 && t != TAB_PREDICTION) language=null;
        if (language!=null && !"zh".equals(language) && !"en".equals(language)
                && !LanguagePacks.codes().contains(language)) language=null;
        if (t!=1 || language==null || subMode!=null && (!belongsToLanguage(subMode,language) || !KeyboardLayout.known(subMode))) subMode=null;
        if (t!=1 || language!=null) switching=false;
        if (!"zh".equals(language) || subMode!=null) chineseResources=false;
        if (t != 2) { recordsUnlocked = false; reviewOpen = false; }
        if (t!=2 || reviewOpen) recordTransfer.leave();
        else if (!recordsUnlocked) recordTransfer.lock();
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
            item.setContentDescription(I18n.t(TABS[i]));
            item.setSelected(selected);
            item.setBackground(ui.ripple(null));
            ImageView icon = ui.icon(TAB_ICONS[i], selected ? ui.onTonal : ui.dim, 23);
            icon.setPadding(0, ui.px(5), 0, ui.px(5));
            if (selected) icon.setBackground(ui.round(ui.tonal, 20));
            item.addView(icon, new LinearLayout.LayoutParams(Math.min(ui.px(60), Math.max(ui.px(32), slot - ui.px(8))), ui.px(33)));
            TextView title = ui.label(I18n.t(TABS[i]), 12, selected ? ui.text : ui.dim, selected);
            if (title.getPaint().measureText(I18n.t(TABS[i])) > slot - ui.px(8)) {
                if (i == 0) title.setText(I18n.t("首页"));
                if (i == 1) title.setText(I18n.t("输入"));
                if (i == 2) title.setText(I18n.t("记录"));
                if (i == TAB_PREDICTION) title.setText(I18n.t("预测"));
                if (i == 2 && title.getPaint().measureText(title.getText().toString()) > slot - ui.px(5))
                    title.setText(I18n.t("往期"));
            }
            title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            title.setGravity(Gravity.CENTER);
            title.setPadding(0, ui.px(4), 0, 0);
            ui.fit(title,10,12);
            item.addView(title, new LinearLayout.LayoutParams(-1, -2));
            item.setOnClickListener(new View.OnClickListener() {
                public void onClick(View x) {
                    if (idx == tab && language == null && !switching && !reviewOpen && lookEdit == null) content.smoothScrollTo(0, 0);
                    else { language = subMode = lookEdit = null; switching=false; reviewOpen = false; showTab(idx); }
                }
            });
            tabBar.addView(item, new LinearLayout.LayoutParams(0, -2, 1));
        }
        LinearLayout page = column();
        int inset = Math.max(ui.px(16), (getResources().getDisplayMetrics().widthPixels - ui.px(640)) / 2);
        page.setPadding(inset, 0, inset, ui.px(24));
        if (chineseResources) predictions.resources(page);
        else switch (t) {
            case 0: buildSettings(page); break;
            case 1: {
                KeyboardConsistency check=new KeyboardConsistency(prefs);
                boolean notice=!check.differences.isEmpty() && !check.kept(prefs);
                KeyboardCheckPanel panel=new KeyboardCheckPanel(this,ui,prefs,check,language==null,language,subMode);
                if (switching) {
                    page.addView(new SwitchList(this,ui,prefs,panel));
                    break;
                }
                if (notice) page.addView(panel);
                if (subMode==null) buildMethods(page); else buildMethod(page,subMode);
                if (!notice) page.addView(panel);
                break;
            }
            case 2:
                if (!recordsUnlocked) buildLocked(page);
                else if (reviewOpen) {
                    review = new ReviewPage(this, ui, userModel());
                    review.build(page);
                } else buildRecords(page);
                break;
            case 3: buildLook(page); break;
            default: predictions.build(page,language); break;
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
        top.setPadding(ui.px(language == null && !switching ? 21 : 6), ui.px(10), ui.px(16), ui.px(12));
        String title = tab == 0 ? "Prelude" : I18n.t(TABS[tab]);
        if (reviewOpen || (tab == 3 && lookEdit != null)) {
            top.setPadding(ui.px(6), ui.px(10), ui.px(16), ui.px(12));
            top.addView(action(R.drawable.ic_back, reviewOpen ? (reviewReturn == TAB_PREDICTION ? I18n.t("返回预测引擎") : I18n.t("返回输入记录")) : I18n.t("返回方案列表"), new View.OnClickListener() {
                public void onClick(View v) { onBackPressed(); }
            }));
            TextView t = ui.label(reviewOpen ? I18n.t("审阅训练数据") : I18n.t("编辑方案"), 22, ui.text, true);
            t.setMinHeight(ui.px(48));
            t.setGravity(Gravity.CENTER_VERTICAL);
            top.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
            return;
        }
        if (language != null || switching) {
            title = switching ? I18n.t("切换列表") : chineseResources ? I18n.t("词库与模型") : subMode==null ? I18n.name(language) : methodName(subMode);
            top.addView(action(R.drawable.ic_back, I18n.t("返回"),new View.OnClickListener() {
                public void onClick(View v) { onBackPressed(); }
            }));
        }
        TextView name = ui.label(title,language == null && !switching ? 29 : 22,ui.text,true);
        if (language!=null || switching) ui.fitLines(name,15,22,2);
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
        View tutorial=action(R.drawable.ic_book,I18n.t("互动教程"),new View.OnClickListener() {
            public void onClick(View v) { openTour(); }
        });
        tutorial.setTag("news.shortcut");
        actions.addView(tutorial);
        actions.addView(action(R.drawable.ic_switch_ime, I18n.t("管理系统输入法"), new View.OnClickListener() {
            public void onClick(View v) {
                ui.choice(I18n.t("管理输入法"), new String[]{I18n.t("系统输入法设置"), I18n.t("切换当前输入法")}, -1, new PreludeUi.OnPick() {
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
        TextView name = ui.label(ready ? modeName() : enable ? I18n.t("启用输入法") : I18n.t("切换输入法"), 23, ui.onTonal, true);
        name.setGravity(Gravity.CENTER_VERTICAL);
        if (ready) {
            modeTitle = name;
            name.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.onTonal, 18), null);
            name.setCompoundDrawablePadding(ui.px(4));
        }
        copy.addView(name, new LinearLayout.LayoutParams(-2, -2));
        TextView state = ui.label(ready ? I18n.t("当前正在使用") : enable ? I18n.t("在系统中开启 Prelude") : I18n.t("选择 Prelude 开始试打"), 13, ui.onTonal, false);
        state.setPadding(0, ui.px(5), 0, 0);
        if (ready) {
            state.setCompoundDrawables(ui.glyph(R.drawable.ic_active, ui.accent, 16), null, null, null);
            state.setCompoundDrawablePadding(ui.px(5));
        }
        copy.addView(state);
        intro.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        art = new KeyboardArt(ui, displayMode(), true);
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
            final EditText edit = homeTrial = ui.field(I18n.t("点此试打"), "");
            TrialText.attach(edit,new TrialText.Pick() {
                public void at(int index) { edit.setSelection(index); edit.setCursorVisible(true); }
            });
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
            panel.addView(clearable(edit, I18n.t("清空试打文字"), ui.surface, 18));
        } else {
            panel.addView(ui.pillButton(enable ? I18n.t("前往系统设置") : I18n.t("选择输入法"), 1, new View.OnClickListener() {
                public void onClick(View v) { openSetup(enable); }
            }));
        }
        LinearLayout.LayoutParams spacing=new LinearLayout.LayoutParams(-1,-2);
        spacing.bottomMargin=ui.px(12);
        page.addView(panel,spacing);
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

    private void clearLanguageCounts() {
        SharedPreferences.Editor edit=prefs.edit();
        for (String k:prefs.getAll().keySet()) {
            if (k.startsWith("language_counts_") || k.startsWith("emoji_recent") || k.startsWith("kaomoji_recent")
                    || k.startsWith("touch_ox") || k.startsWith("touch_oy")) edit.remove(k);
        }
        for (String code:I18n.CODES) ExpressionHistory.clear(prefs,code);
        ShurufaIME.clearLanguageHabits(this,false);
        ShurufaIME.clearLanguageHabits(this,true);
        edit.putLong("language_memory_epoch",System.currentTimeMillis()).apply();
    }

    private void clearRecordedClips() {
        prefs.edit().putInt("clip_clear_epoch", prefs.getInt("clip_clear_epoch", 0) + 1)
                .putLong("clip_after", System.currentTimeMillis()).apply();
        new File(getFilesDir(), "clips.txt").delete();
    }

    private void openTour() {
        showNews=false;
        View news=content.findViewWithTag("news.card");
        if (news!=null) news.setVisibility(View.GONE);
        startActivity(new Intent(this,FeatureTourActivity.class));
    }

    private void versionNews(LinearLayout page) {
        final LinearLayout box=column();
        box.setTag("news.card");
        box.setBackground(ui.ripple(ui.round(ui.card,24)));
        box.setPadding(ui.px(17),ui.px(8),ui.px(12),ui.px(12));
        LinearLayout line=new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        TextView title=ui.label(I18n.t("本版更新"),18,ui.text,true);
        line.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        ImageView close=ui.icon(R.drawable.ic_close,ui.dim,19);
        close.setPadding(ui.px(12),ui.px(12),ui.px(12),ui.px(12));
        close.setContentDescription(I18n.t("知道了"));
        close.setTag("news.close");
        close.setBackground(ui.ripple(null));
        close.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showNews=false; box.setVisibility(View.GONE); }
        });
        line.addView(close,new LinearLayout.LayoutParams(ui.px(44),ui.px(44)));
        box.addView(line);
        TextView body=ui.label(UpdateBulletin.summary(),14,ui.dim,false);
        body.setPadding(0,0,ui.px(6),ui.px(12));
        body.setLineSpacing(0,1.13f);
        box.addView(body);
        View.OnClickListener open=new View.OnClickListener() {
            public void onClick(View v) { openTour(); }
        };
        box.setOnClickListener(open);
        box.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        TextView visit=ui.pillButton(I18n.t("试试新功能"),2,open);
        visit.setTag("news.try");
        box.addView(visit,new LinearLayout.LayoutParams(-2,-2));
        LinearLayout.LayoutParams space=new LinearLayout.LayoutParams(-1,-2);
        space.bottomMargin=ui.px(12);
        page.addView(box,space);
    }

    private void refreshDeleteRow(View root) {
        TextView value=root.findViewWithTag("delete.value"),summary=root.findViewWithTag("delete.summary");
        if (value==null || summary==null) return;
        ArrayList<String> enabled=new ArrayList<>();
        if (DeleteSwipe.allowed(prefs,DeleteSwipe.LEFT)) enabled.add(I18n.t("左划删除"));
        if (DeleteSwipe.allowed(prefs,DeleteSwipe.RESTORE)) enabled.add(I18n.t("右划撤销"));
        if (DeleteSwipe.allowed(prefs,DeleteSwipe.ALL)) enabled.add(I18n.t("上划清空"));
        summary.setText(enabled.isEmpty()?I18n.t("点按删除，长按连删"):TextUtils.join(" · ",enabled));
        value.setText(enabled.isEmpty()?I18n.t("关闭"):DeleteSwipe.speed(prefs)+"%");
    }

    private void deleteSettings() {
        LinearLayout body=new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        final LinearLayout controls=new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        final Switch master=makeSwitch();
        master.setTag("preference."+DeleteSwipe.ENABLED);
        master.setContentDescription(I18n.t("启用删除键手势"));
        master.setChecked(prefs.getBoolean(DeleteSwipe.ENABLED,true));
        LinearLayout enable=rowContainer(new View.OnClickListener() {
            public void onClick(View v) { master.toggle(); }
        });
        startRow(enable,0,I18n.t("启用删除键手势"),null);
        enable.addView(master);
        body.addView(enable);
        controls.setVisibility(master.isChecked() ? View.VISIBLE : View.GONE);
        master.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b,boolean on) {
                prefs.edit().putBoolean(DeleteSwipe.ENABLED,on).apply();
                controls.setVisibility(on ? View.VISIBLE : View.GONE);
            }
        });
        body.addView(controls);
        LinearLayout directions=card();
        switchRow(directions,0,I18n.t("左划删除"),I18n.t("按住左右滑动调整范围，松手确认。滑回起点取消。"),DeleteSwipe.SWIPE_LEFT,true);
        switchRow(directions,0,I18n.t("右划撤销"),I18n.t("在同一输入框内，30 秒内恢复上一次删除。隐私输入除外。"),DeleteSwipe.SWIPE_RIGHT,true);
        switchRow(directions,0,I18n.t("上划清空"),I18n.t("上划清空正在输入的内容，没有待输入内容时清空整个文本框。"),DeleteSwipe.SWIPE_UP,true);
        controls.addView(directions);
        LinearLayout label=rowContainer(null);
        startRow(label,0,I18n.t("滑动灵敏度"),null);
        final TextView percent=ui.label(DeleteSwipe.speed(prefs)+"%",15,ui.accent,true);
        label.addView(percent);
        controls.addView(label);
        final SeekBar speed=new SeekBar(this);
        speed.setTag(DeleteSwipe.SENSITIVITY);
        speed.setMax(DeleteSwipe.MAX_SPEED-DeleteSwipe.MIN_SPEED);
        speed.setProgress(DeleteSwipe.speed(prefs)-DeleteSwipe.MIN_SPEED);
        speed.setThumbTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        speed.setProgressTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        speed.setContentDescription(I18n.t("滑动灵敏度"));
        speed.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            private boolean tracking;
            public void onStartTrackingTouch(SeekBar bar) { tracking=true; }
            public void onProgressChanged(SeekBar bar,int progress,boolean user) {
                percent.setText((progress+DeleteSwipe.MIN_SPEED)+"%");
                if (!tracking) save();
            }
            public void onStopTrackingTouch(SeekBar bar) { tracking=false; save(); }
            private void save() {
                prefs.edit().putInt(DeleteSwipe.SENSITIVITY,speed.getProgress()+DeleteSwipe.MIN_SPEED).apply();
            }
        });
        controls.addView(speed,new LinearLayout.LayoutParams(-1,ui.px(42)));
        TextView hint=ui.label(I18n.t("数值越高，需要滑动的距离越短。"),13,ui.dim,false);
        hint.setPadding(ui.px(14),0,ui.px(14),ui.px(6));
        controls.addView(hint);
        ui.dialog(I18n.t("删除键手势"),null,body,
                new PreludeUi.Btn(I18n.t("恢复默认"),0,new Runnable() {
                    public void run() {
                        master.setChecked(true);
                        for (String key:new String[]{DeleteSwipe.SWIPE_LEFT,DeleteSwipe.SWIPE_RIGHT,DeleteSwipe.SWIPE_UP})
                            ((Switch)controls.findViewWithTag("preference."+key)).setChecked(true);
                        speed.setProgress(DeleteSwipe.DEFAULT_SPEED-DeleteSwipe.MIN_SPEED);
                    }
                },false),new PreludeUi.Btn(I18n.t("完成"),1,null)).show();
    }

    private void buildSettings(LinearLayout page) {
        setupPanel(page);
        if (showNews && prefs.getBoolean(UpdateBulletin.ENABLED,true)) versionNews(page);
        page.addView(new KeyboardCheckPanel(this,ui,prefs,new KeyboardConsistency(prefs),false,null,null));
        page.addView(LanguagePanel.displayLanguage(ui,new Runnable() {
            public void run() { repaintPage(); }
        }));
        page.addView(header(I18n.t("键盘")));
        LinearLayout p = card();
        switchRow(p,R.drawable.ic_text,I18n.t("自动补全成对符号"),I18n.t("输入左括号或引号时补齐另一半，光标两侧都有文字时除外"),TextEditing.PAIRS,true);
        switchRow(p,R.drawable.ic_edit,I18n.t("滑动移动光标"),I18n.t("在空格键或输入行上左右滑动"),TextEditing.SWIPE,true);
        TextView delete=ui.label("",15,ui.dim,false);
        delete.setTag("delete.value");
        limitValue(delete);
        LinearLayout gestures=rowContainer(new View.OnClickListener() {
            public void onClick(View v) { deleteSettings(); }
        });
        gestures.setTag(DeleteSwipe.ENABLED);
        startRow(gestures,R.drawable.ic_backspace,I18n.t("删除键手势"),"","delete.summary");
        gestures.addView(delete);
        refreshDeleteRow(gestures);
        gestures.addView(ui.icon(R.drawable.ic_next,ui.dim,19));
        p.addView(gestures);
        switchRow(p, R.drawable.ic_keyboard, I18n.t("输入时显示收起键"), I18n.t("在候选栏右侧显示收起键盘按钮"), "show_hide_key", true);
        page.addView(p);

        page.addView(header(I18n.t("未完成的输入")));
        LinearLayout unfinished=card();
        switchRow(unfinished,R.drawable.ic_backspace,I18n.t("退格撤销选词"),
                I18n.t("拼音还没选完时，按删除键先撤销上一次选词"),CompositionExit.UNDO_PICK,true);
        for (final String event:new String[]{CompositionExit.SWITCH,CompositionExit.HIDE,CompositionExit.MOVE}) {
            boolean switching=CompositionExit.SWITCH.equals(event), moving=CompositionExit.MOVE.equals(event);
            choiceRow(unfinished,moving ? R.drawable.ic_edit : switching ? R.drawable.ic_keyboard : R.drawable.ic_layout_down,
                    I18n.t(moving ? "点击输入框移动光标时" : switching ? "切换输入法时" : "收起键盘时"),
                    null,moving ? CompositionExit.MOVE_LABELS : CompositionExit.LABELS,
                    CompositionExit.read(prefs,event),new PreludeUi.OnPick() {
                public void pick(int i) { prefs.edit().putInt(event,i).apply(); }
            });
            unfinished.getChildAt(unfinished.getChildCount()-1).setTag(event);
        }
        page.addView(unfinished);
        TextView explanation=ui.label(I18n.t("切换、收起或移动光标时，保留已选的词。英文直接输入，不受这些设置影响。"),13,ui.dim,false);
        explanation.setPadding(ui.px(14),ui.px(6),ui.px(14),0);
        page.addView(explanation);

        page.addView(header(I18n.t("按键反馈")));
        LinearLayout f = card();
        final String[] vibs = {I18n.t("关闭"), I18n.t("轻"), I18n.t("中"), I18n.t("强")};
        valueRow(f, R.drawable.ic_vibrate, I18n.t("振动强度"), null, vibs, null, "vib", 2);
        valueRow(f, R.drawable.ic_vibrate, I18n.t("振动方式"), I18n.t("自动模式优先使用马达"), new String[]{I18n.t("自动"), I18n.t("系统触感"), I18n.t("马达直驱")}, null, "vib_mode", 0);
        row(f, R.drawable.ic_vibrate, I18n.t("测试振动"), null, new View.OnClickListener() {
            public void onClick(View v) { vibTest(); }
        });
        switchRow(f, R.drawable.ic_audio, I18n.t("按键音"), null, "key_sound", false);
        page.addView(f);

        page.addView(header(I18n.t("悬浮与横屏")));
        LinearLayout fl = card();
        switchRow(fl, R.drawable.ic_window_float, I18n.t("悬浮键盘"), I18n.t("拖动顶部横条移动，拖动斜箭头调整大小，双击箭头还原"), "float_on", false);
        switchRow(fl, R.drawable.ic_keyboard, I18n.t("横屏时自动悬浮"), I18n.t("竖屏时保持常规布局"), "float_landscape", false);
        switchRow(fl, R.drawable.ic_window_preview, I18n.t("输入预览"),
                I18n.t("轻点悬浮或横屏键盘上方的预览文字可移动光标。隐私模式下隐藏预览"), "float_preview", true);
        valueRow(fl, R.drawable.ic_palette, I18n.t("不透明度"), null,
                new String[]{"100%", "90%", "80%", "70%", "60%", "50%"}, new int[]{100, 90, 80, 70, 60, 50}, "float_alpha", 1);
        page.addView(fl);

        page.addView(header(I18n.t("分体键盘")));
        LinearLayout split=card();
        switchRow(split,R.drawable.ic_window_split,I18n.t("横屏分体"),
                I18n.t("将全键键盘分到两侧，滑动任一侧可浏览全部候选"),KeyboardSplit.ENABLED,false);
        valueRow(split,R.drawable.ic_window_position,I18n.t("键盘位置"),I18n.t("悬浮时分别移动两侧，拖动任一斜箭头同步缩放"),
                new String[]{I18n.t("贴靠底部两侧"),I18n.t("独立悬浮")},null,KeyboardSplit.POSITION,0);
        valueRow(split,R.drawable.ic_window_spacing,I18n.t("分体间距"),I18n.t("空间不足时自动缩小间距"),
                new String[]{"12%","20%","28%","36%","44%"},KeyboardSplit.GAPS,KeyboardSplit.GAP,2);
        valueRow(split,R.drawable.ic_window_side,I18n.t("输入预览位置"),I18n.t("同时决定数字、符号等面板的显示位置"),
                new String[]{I18n.t("左侧"),I18n.t("右侧")},null,KeyboardSplit.HEADER,0);
        final ArrayList<String> modes=new ArrayList<>();
        for (String mode:InputChoices.modes(prefs)) if (KeyboardLayout.read(prefs,mode).splitCapable()) modes.add(mode);
        if (!modes.isEmpty()) {
            TextView edit=row(split,R.drawable.ic_edit,I18n.t("分体键位"),I18n.t("为每种全键键盘单独排布左右两侧的按键"),
                    new View.OnClickListener() {
                        public void onClick(View v) {
                            if (modes.size()==1) { openKeyboardEditor(modes.get(0),KeyboardSizeActivity.OPEN_SPLIT); return; }
                            String[] names=new String[modes.size()];
                            for (int i=0;i<names.length;i++) names[i]=methodName(modes.get(i));
                            ui.choice(I18n.t("分体键位"),names,-1,new PreludeUi.OnPick() {
                                public void pick(int i) { openKeyboardEditor(modes.get(i),KeyboardSizeActivity.OPEN_SPLIT); }
                            }).show();
                        }
                    });
            edit.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,ui.dim,19),null);
            ((View)edit.getParent()).setTag("split.edit");
        }
        page.addView(split);

        buildQuick(page);

        page.addView(header(I18n.t("隐私与数据")));
        LinearLayout d = card();
        switchRow(d, R.drawable.ic_shield, I18n.t("隐私模式"), I18n.t("暂停学习和剪贴板记录，密码框自动开启"), "privacy", false);
        info(I18n.t("键盘打开时，在顶栏预览两分钟内刚复制的普通文本，轻点粘贴。关闭记录也能用，快捷项本身不会写入历史。密码框、隐私模式和标为敏感的内容不显示。"))
                .switchRow(d, R.drawable.ic_clip, I18n.t("快捷粘贴"), I18n.t("在顶栏显示刚复制的文本"), "clip_quick", true);
        if (android.os.Build.VERSION.SDK_INT>=30)
            info(I18n.t("在键盘顶栏显示系统自动填充服务提供的建议。可用内容取决于当前应用和系统服务，点按后由系统填入。关闭此项只影响键盘内的建议。"))
                    .switchRow(d, R.drawable.ic_shield, I18n.t("系统自动填充建议"), I18n.t("优先显示系统提供的填充项"), "inline_autofill", true);
        info(I18n.t("仅在键盘打开时识别两分钟内主动复制的短信，点按才填入。不会读取短信或通知，不记录验证码。跳过密码框、隐私模式和标为敏感的内容。"))
                .switchRow(d, R.drawable.ic_clip, I18n.t("识别剪贴板验证码"), I18n.t("从刚复制的短信中提取，点按填入"), "clip_verification", false);
        switchRow(d, R.drawable.ic_clip, I18n.t("记录剪贴板"), I18n.t("只记录开启后的新复制，跳过敏感内容和 4 至 8 位短数字"), "clip_record", false);
        valueRow(d, R.drawable.ic_clip, I18n.t("剪贴板容量"), I18n.t("超出后删除最早的记录"),
                new String[]{I18n.t("10 条"), I18n.t("30 条"), I18n.t("50 条"), I18n.t("100 条")}, new int[]{10, 30, 50, 100}, "clip_max", 1, new Guard() {
                    public String warn(int max) {
                        int drop = ShurufaIME.clipTimesOnDisk(SettingsActivity.this).size() - max;
                        return drop > 0 ? I18n.format("现有记录超出新容量，将永久删除最早的 %d 条剪贴板记录。",drop) : null;
                    }
                });
        valueRow(d, R.drawable.ic_delay, I18n.t("过期时间"), I18n.t("到期自动删除"),
                new String[]{I18n.t("10 分钟"), I18n.t("1 小时"), I18n.t("1 天"), I18n.t("7 天"), I18n.t("永不过期")}, new int[]{10, 60, 1440, 10080, 0}, "clip_ttl", 1, new Guard() {
                    public String warn(int minutes) {
                        if (minutes <= 0) return null;
                        long now = System.currentTimeMillis();
                        int drop = 0;
                        for (long t : ShurufaIME.clipTimesOnDisk(SettingsActivity.this)) if (now - t >= minutes * 60000L) drop++;
                        return drop > 0 ? I18n.format("有 %d 条剪贴板记录超过新期限，将立即永久删除。",drop) : null;
                    }
                });
        TextView learned = row(d, R.drawable.ic_delete, I18n.t("清空学习数据"), null, new View.OnClickListener() {
            public void onClick(View v) {
                ui.dialog(I18n.t("清空学习数据？"), I18n.t("清空所有语言的学习记录、按键习惯、最近表情和剪贴板记录，无法撤销。"), null,
                        new PreludeUi.Btn(I18n.t("取消"), 0, null),
                        new PreludeUi.Btn(I18n.t("清空"), 1, new Runnable() {
                            public void run() {
                                userModel().clear();
                                enModel().clearUser();
                                ShurufaIME.userFile(SettingsActivity.this).delete();
                                ShurufaIME.enUserFile(SettingsActivity.this).delete();
                                clearLanguageCounts();
                                clearRecordedClips();
                                PredictionUpdates.onUse(SettingsActivity.this);
                                showTab(0);
                            }
                        })).show();
            }
        });
        learned.setText((userModel().wordCount() + enModel().userWords().size()) + I18n.t(" 个词"));
        page.addView(d);

        buildAbout(page);
    }

    private static boolean belongsToLanguage(String mode,String code) {
        if (!KeyboardLayout.known(mode)) return false;
        LanguageProfile p = LanguageProfile.get(mode);
        return code.equals(p!=null ? p.code : "english".equals(mode) ? "en" : "zh");
    }

    void refreshKeyboardLayouts() {
        if (tab==1) showTab(tab,content.getScrollY());
        else if (tab==0 && art!=null) art.setMode(displayMode());
    }

    static String methodName(String mode) {
        LanguageProfile p = LanguageProfile.get(mode);
        if (p!=null) return I18n.t(p.title);
        return mode.equals("english") ? "QWERTY" : I18n.t(KeyboardLayout.NAMES[KeyboardLayout.index(mode)]);
    }

    private boolean currentMethod(String mode) {
        return InputChoices.primary(prefs).equals(mode);
    }

    private void buildMethods(LinearLayout page) {
        if (language==null) {
            LinearLayout shortcuts=card();
            TextView link=row(shortcuts,R.drawable.ic_switch_ime,I18n.t("切换列表"),SwitchList.summary(prefs),
                    new View.OnClickListener() { public void onClick(View v) {
                        languageListY=content.getScrollY();
                        switching=true;
                        showTab(1);
                    } });
            link.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,ui.dim,19),null);
            ((View)link.getParent()).setTag("switch.list");
            presetSheet.link(shortcuts);
            page.addView(shortcuts);
            page.addView(new LanguagePanel(this,ui,false,null));
            voiceOptions(page);
            return;
        }
        if (!LanguageProfile.validCode(language) || !LanguageProfile.forCode(language).isEmpty())
            page.addView(InputSetup.manage(this,ui,language));
        LinearLayout layouts = card();
        for (final String mode:KeyboardLayout.modes()) {
            if (!belongsToLanguage(mode,language)) continue;
            final KeyboardLayout keys=KeyboardLayout.read(prefs,mode);
            LinearLayout line=rowContainer(new View.OnClickListener() {
                public void onClick(View x) { openMethod(mode); }
            });
            line.setTag("method."+mode);
            line.setPadding(line.getPaddingLeft(),ui.px(12),ui.px(8),ui.px(12));
            line.setBackground(ui.ripple(ui.round(0,18)));
            LinearLayout.LayoutParams artSize=new LinearLayout.LayoutParams(ui.px(compactRows() ? 44 : 56),ui.px(38));
            artSize.rightMargin=ui.px(compactRows() ? 10 : 16);
            line.addView(new KeyboardArt(ui,mode,false),artSize);
            String detail=I18n.t(keys.presetName())+" · "+keys.size.row+" dp";
            if (keys.size.width!=100) detail+=" · "+keys.size.width+"%";
            if (mode.equals("hand")) detail=I18n.t("单字识别");
            if (mode.equals("fullhand")) detail=I18n.t("在整个屏幕上书写");
            if (mode.equals("double")) detail=I18n.t(DoublePinyin.names()[DoublePinyin.selected(prefs)])+" · "+I18n.t(keys.presetName());
            if (mode.equals("wubi")) detail=I18n.t("86 版")+" · "+I18n.t(keys.presetName());
            if (currentMethod(mode)) {
                line.setSelected(true);
                detail=I18n.t("当前")+" · "+detail;
            }
            line.addView(textBlock(methodName(mode),detail,null),new LinearLayout.LayoutParams(0,-2,1));
            line.addView(ui.icon(R.drawable.ic_next,ui.dim,19));
            LinearLayout item=new LinearLayout(this);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.addView(line,new LinearLayout.LayoutParams(0,-2,1));
            View divider=new View(this);
            divider.setBackgroundColor(ui.dim);
            divider.setAlpha(.24f);
            item.addView(divider,new LinearLayout.LayoutParams(ui.px(1),ui.px(30)));
            Switch toggle=InputSetup.toggle(this,ui,language,mode);
            int gap=ui.px(compactRows() ? 12 : 16);
            toggle.setPadding(gap,0,gap,0);
            item.addView(toggle);
            layouts.addView(item);
        }
        if (layouts.getChildCount()>0) {
            page.addView(header(I18n.t("输入方式")));
            page.addView(layouts);
        }
        page.addView(new LanguagePanel(this,ui,false,language));
    }

    void openKeyboardEditor(String mode,String start) {
        Intent edit=new Intent(this,KeyboardSizeActivity.class).putExtra(KeyboardSizeActivity.EDIT_MODE,mode);
        if (start!=null) edit.putExtra(start,true);
        startActivityForResult(edit,REQ_SIZE);
    }

    private void editKeyboard(LinearLayout group,int icon,String title,String detail,final String mode,
                              final String start) {
        TextView link=row(group,icon,title,detail,new View.OnClickListener() {
            public void onClick(View v) {
                openKeyboardEditor(mode,start);
            }
        });
        link.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,ui.dim,19),null);
    }

    private KeyboardFit keyboardFit(KeyboardLayout page) {
        android.content.res.Configuration config=getResources().getConfiguration();
        return new KeyboardFit(page,config.screenWidthDp,config.screenHeightDp,KeyboardLayout.commonRows(prefs));
    }

    private void keyboardOptions(LinearLayout page,final String mode) {
        KeyboardLayout keys=KeyboardLayout.read(prefs,mode);
        page.addView(header(I18n.t("键盘")));
        LinearLayout box=card();
        editKeyboard(box,R.drawable.ic_spark,I18n.t("键位预设"),I18n.t(keys.presetName()),
                mode,KeyboardSizeActivity.OPEN_SCHEMES);
        String size=I18n.t("尺寸、布局与试打")+" · "+keys.size.row+" dp · "+keys.size.width+"%";
        boolean crowded=!keyboardFit(keys).small(keys).isEmpty();
        editKeyboard(box,R.drawable.ic_keyboard,I18n.t("键盘自定义"),
                crowded ? I18n.t("按键过小")+" · "+I18n.t("调整布局") : size,
                mode,crowded ? KeyboardSizeActivity.OPEN_LAYOUT : null);
        if (keys.splitCapable()) editKeyboard(box,R.drawable.ic_window_split,I18n.t("分体键位"),
                KeyboardSplit.custom(prefs,keys)==null ? I18n.t("跟随普通键盘") : I18n.t("独立布局"),
                mode,KeyboardSizeActivity.OPEN_SPLIT);
        editKeyboard(box,R.drawable.ic_layout_add,I18n.t("符号映射"),I18n.status(keys.symbols.summary()),
                mode,KeyboardSizeActivity.OPEN_SYMBOLS);
        if (TouchCalibration.supported(mode)) {
            row(box,R.drawable.ic_delete,I18n.t("重置按键偏移"),String.format(java.util.Locale.ROOT,
                    I18n.t("当前偏移：横向 %+.2f、纵向 %+.2f 键"),
                    TouchCalibration.offset(prefs,mode,true),TouchCalibration.offset(prefs,mode,false)),
                    new View.OnClickListener() { public void onClick(View v) {
                TouchCalibration.reset(prefs,mode);
                toast(I18n.t("已重置"));
                showTab(tab,content.getScrollY());
            } });
        }
        if (KeyboardLayout.canStyleLetters(mode)) {
            choiceRow(box,R.drawable.ic_tune,I18n.t("按键字母"),null,new String[]{I18n.t("小写"),I18n.t("大写")},
                    KeyboardLayout.upperLabels(prefs,mode) ? 1 : 0,new PreludeUi.OnPick() {
                public void pick(int i) { prefs.edit().putBoolean(KeyboardLayout.labelKey(mode),i==1).apply(); }
            });
        }
        page.addView(box);
    }

    private void separatorSetting(LinearLayout parent, final String id) {
        final KeyboardLayout page=KeyboardLayout.read(prefs,id);
        String help=id.equals("qwerty") ? I18n.t("长按或上划大写键也能分词") : I18n.t("关闭后轻点 1 键输入数字");
        row(parent,R.drawable.ic_text,I18n.t("分词键"),I18n.t(SeparatorKey.summary(page))+" · "+help,new View.OnClickListener() {
            public void onClick(View v) {
                ui.choice(I18n.t("分词键"),SeparatorKey.choices(page),SeparatorKey.position(page),new PreludeUi.OnPick() {
                    public void pick(int index) {
                        KeyboardLayout next=new KeyboardLayout(page);
                        KeyboardFit fit=keyboardFit(next);
                        if (!SeparatorKey.place(next,index,fit) || next.problem()!=null || !fit.small(next).isEmpty()) {
                            toast(I18n.t("预设位置空间不足，可在布局中添加并拖动分词键"));
                            return;
                        }
                        prefs.edit().putString(KeyboardLayout.key(id),next.encode()).apply();
                        showTab(tab,content.getScrollY());
                    }
                }).show();
            }
        });
    }

    private void voiceOptions(LinearLayout page) {
        page.addView(header(I18n.t("语音输入")));
        LinearLayout box=card();
        SpeechPacks.attach();
        boolean ready=SpeechModels.any(this);
        StringBuilder names=new StringBuilder();
        for (String code:SpeechModels.LANGUAGES) if (SpeechModels.installed(this,code))
            names.append(names.length()==0 ? "" : "、").append(I18n.name(code));
        row(box,R.drawable.ic_download,I18n.t("语音模型"),ready ? names.toString() : I18n.t("尚未安装"),null);
        if (ready && !MicSource.allowed(this))
            row(box,R.drawable.ic_shield,I18n.t("麦克风权限"),I18n.t("未允许"),new View.OnClickListener() {
                public void onClick(View v) {
                    // Android stops asking after two refusals. Its own page can still grant it.
                    if (prefs.getBoolean("voice_asked",false)
                            && !shouldShowRequestPermissionRationale(android.Manifest.permission.RECORD_AUDIO))
                        startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.fromParts("package",getPackageName(),null)));
                    else requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO},REQ_MICROPHONE);
                }
            });
        switchRow(box,R.drawable.ic_audio,I18n.t("长按空格说话"),I18n.t("松手上屏，上划取消"),ShurufaIME.VOICE_SPACE,true);
        page.addView(box);
    }

    /** The scheme decides what every key means, so the first use asks instead of assuming one. */
    void chooseScheme(boolean first) {
        if (first && prefs.contains(DoublePinyin.SCHEME)) return;
        final int selected=DoublePinyin.selected(prefs);
        String[] names=DoublePinyin.names();
        for (int i=0;i<names.length;i++) names[i]=I18n.t(names[i]);
        ui.choice(I18n.t("双拼方案"),names,selected,new PreludeUi.OnPick() {
            public void pick(int index) {
                prefs.edit().putString(DoublePinyin.SCHEME,DoublePinyin.get(index).id).apply();
                showTab(tab,content.getScrollY());
            }
        }).show();
    }

    private void buildMethod(LinearLayout page, final String id) {
        final boolean current=currentMethod(id);
        LinearLayout use=card();
        if (!InputChoices.enabled(prefs,id)) {
            Switch enable=InputSetup.toggle(this,ui,language,id);
            TextView status=row(use,R.drawable.ic_keyboard,I18n.t("启用键盘"),methodName(id),new View.OnClickListener() {
                public void onClick(View v) { enable.toggle(); }
            });
            ((LinearLayout)status.getParent()).addView(enable);
            page.addView(use);
            keyboardOptions(page,id);
            return;
        }
        TextView value=row(use,R.drawable.ic_keyboard,current ? I18n.t("当前正在使用") : I18n.t("使用此键盘"),
                I18n.name(language)+" · "+methodName(id),current ? null : new View.OnClickListener() {
            public void onClick(View x) {
                InputChoices.activate(prefs,id);
            }
        });
        if (current) value.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_active,ui.accent,22),null);
        else {
            value.setText(I18n.t("使用"));
            value.setTextColor(ui.onAccent);
            value.setPadding(ui.px(14),ui.px(7),ui.px(14),ui.px(7));
            value.setBackground(ui.round(ui.accent,20));
        }
        page.addView(use);
        keyboardOptions(page,id);
        LinearLayout o=card();
        switch (id) {
            case "qwerty":
                if (InputChoices.uses(prefs,"en",InputChoices.DICTIONARY))
                    switchRow(o, R.drawable.ic_text, I18n.t("英文单词候选"), I18n.t("输入的字母组成英文单词时，在候选栏中同时提供该单词及其补全"), "zh_en_cand", true);
                else row(o,R.drawable.ic_text,I18n.t("英文单词候选"),I18n.t("启用英文键盘和基础词库后可用"),null);
                row(o, R.drawable.ic_keyboard, I18n.t("大写"), I18n.t("点一次大写一个字母，连点两次锁定，再点解除"), null);
                separatorSetting(o,id);
                break;
            case "t9":
                row(o, R.drawable.ic_keyboard, I18n.t("选定拼音"), I18n.t("轻点左侧拼音栏，指定数字对应的拼音"), null);
                separatorSetting(o,id);
                break;
            case "double":
                row(o,R.drawable.ic_keyboard,I18n.t("双拼方案"),I18n.t(DoublePinyin.names()[DoublePinyin.selected(prefs)]),
                        new View.OnClickListener() { public void onClick(View v) { chooseScheme(false); } });
                choiceRow(o,R.drawable.ic_text,I18n.t("键位提示"),null,
                        new String[]{I18n.t("关闭"),I18n.t("始终显示"),I18n.t("跟随输入")},
                        prefs.getInt(DoublePinyin.HINT,DoublePinyin.HINT_ALWAYS),new PreludeUi.OnPick() {
                    public void pick(int i) { prefs.edit().putInt(DoublePinyin.HINT,i).apply(); }
                });
                break;
            case "wubi":
                switchRow(o, R.drawable.ic_keyboard, I18n.t("四码唯一自动上屏"), null, "wubi_auto4", true);
                switchRow(o, R.drawable.ic_text, I18n.t("显示编码提示"), I18n.t("在候选字后提示剩余编码"), "wubi_hint", true);
                break;
            case "hand":
            case "fullhand":
                int[] delays={500,800,1200,1600};
                int selected=1;
                for (int i=0;i<delays.length;i++) if (delays[i]==KeyboardLayout.handwritingDelay(prefs,id)) selected=i;
                valueRow(o, R.drawable.ic_delay, I18n.t("判定延时"), I18n.t("停笔多久后自动上屏首选字"),
                        new String[]{I18n.t("0.5 秒"), I18n.t("0.8 秒"), I18n.t("1.2 秒"), I18n.t("1.6 秒")}, delays, KeyboardLayout.delayKey(id), selected);
                break;
            case "english":
                switchRow(o, R.drawable.ic_text, I18n.t("句首自动大写"), null, "en_autocap", true);
                break;
        }
        if (o.getChildCount()>0) {
            page.addView(header(I18n.t("输入选项")));
            page.addView(o);
        }
    }

    // —— 记录 ——
    private int recTab = 0;
    private String recordPack;

    String recordLanguage() { return recTab==3 ? recordPack : recTab==2 ? "en" : "zh"; }

    private void recordLanguage(String code) {
        if (!showingRecords()) return;
        recordPack=LanguageProfile.validCode(code) ? code : null;
        recTab=recordPack!=null ? 3 : code.equals("en") ? 2 : 0;
        recQuery="";
        recLimit=100;
        showTab(2);
    }
    private String recQuery = "";
    private int recLimit = 100;

    /** 忘掉中文词：用户模型计数与引擎里的自造词条一起删除 */
    private void forgetCn(String w) {
        userModel().forgetWord(w);   // 引擎通过 UserModel.Listener 同步删除自造词条
    }

    private UserModel userModel() { return ShurufaIME.userStore(this); }

    private EnglishEngine enModel() { return ShurufaIME.englishStore(this); }

    private void changeHistory(final ReviewHistory.Row row, final String text) {
        if (!recordsUnlocked) return;
        final UserModel user = userModel();
        PredictionUpdates.REVIEW.execute(new Runnable() {
            public void run() {
                String error = null;
                try {
                    if (!user.changeHistory(ShurufaIME.userFile(SettingsActivity.this), row, text))
                        error = I18n.t("这条记录已经变化，请重新选择");
                    PredictionUpdates.schedule(SettingsActivity.this);
                } catch (java.io.IOException failed) {
                    error = I18n.t("保存失败，记录和学习授权均未变更");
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
        final boolean english=recTab==2;
        new Thread(new Runnable() {
            public void run() {
                try {
                    if (english) enModel().save(ShurufaIME.enUserFile(SettingsActivity.this));
                    else {
                        userModel().save(ShurufaIME.userFile(SettingsActivity.this));
                        PredictionUpdates.onUse(SettingsActivity.this);
                    }
                } catch (Exception failed) {
                    runOnUiThread(new Runnable() { public void run() { toast(I18n.t("输入记录保存失败，请检查存储空间")); } });
                }
            }
        }).start();
    }

    private void recordsMenu(LinearLayout page) {
        final String code=recordLanguage();
        final ArrayList<String> codes=new ArrayList<>(), labels=new ArrayList<>();
        for (String item:I18n.CODES) {
            if (LanguageProfile.validCode(item) && LanguageProfile.forCode(item).isEmpty()
                    && !item.equals(code) && prefs.getString("language_counts_"+item,"").isEmpty()
                    && ExpressionHistory.read(prefs,item,false).isEmpty() && ExpressionHistory.read(prefs,item,true).isEmpty()) continue;
            codes.add(item);
            labels.add(I18n.name(item));
        }
        LinearLayout menu=card();
        choiceRow(menu,R.drawable.ic_keyboard,I18n.t("记录语言"),null,labels.toArray(new String[0]),
                codes.indexOf(code),new PreludeUi.OnPick() {
            public void pick(int i) { recordLanguage(codes.get(i)); }
        });
        menu.getChildAt(0).setTag("records.language");
        if ("zh".equals(code)) {
            TextView reviewButton=row(menu,R.drawable.ic_spark,I18n.t("审阅训练数据"),
                    I18n.t("选择允许用于训练个人预测模型的记录，随时可撤销"),new View.OnClickListener() {
                public void onClick(View v) { openReview(); }
            });
            reviewButton.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,ui.dim,19),null);
        }
        int n=ExpressionHistory.read(prefs,code,false).size()+ExpressionHistory.read(prefs,code,true).size();
        if (n>0) {
            TextView action=row(menu,R.drawable.ic_delete,I18n.t("清除最近表情和颜文字"),null,new View.OnClickListener() {
                public void onClick(View v) {
                    ui.dialog(I18n.t("清除最近表情和颜文字"),I18n.format("只清除%s键盘的最近使用列表。",I18n.name(code)),null,
                            new PreludeUi.Btn(I18n.t("取消"),0,null),
                            new PreludeUi.Btn(I18n.t("清除"),1,new Runnable() { public void run() {
                                if (!showingRecords() || !code.equals(recordLanguage())) return;
                                ExpressionHistory.clear(prefs,code);
                                showTab(2,content.getScrollY());
                            } })).show();
                }
            });
            action.setText(n+I18n.t(" 个"));
        }
        page.addView(menu);
    }

    private LinearLayout recList;

    private void buildRecords(LinearLayout page) {
        recordsMenu(page);
        if (recTab!=3 || recordTransfer.waiting()) recordTransfer.bind(page,ui);
        page.addView(header(I18n.t("本机记录")+" · "+I18n.name(recordLanguage())));
        String[] names={I18n.t("输入历史"),I18n.t("中文词"),I18n.t("英文词"),I18n.t("选词偏好")};
        if (recTab<2) recordTabs(page,names);
        if (recTab==3) {
            TextView note=ui.label(I18n.t("只在本机统计你主动选择的词和表情，最多保留 96 项。隐私模式下暂停。"),13,ui.dim,false);
            note.setPadding(ui.px(4),0,ui.px(4),ui.px(6));
            page.addView(note);
        }
        recordSearch(page,names[recTab]);
    }

    private void recordTabs(LinearLayout page,String[] names) {
        LinearLayout seg = new LinearLayout(this);
        seg.setBackground(ui.round(ui.card, 28));
        seg.setPadding(ui.px(4), ui.px(4), ui.px(4), ui.px(4));
        for (int i=0;i<2;i++) {
            final int idx = i;
            boolean sel = i == recTab;
            TextView v = ui.label(names[i], 14, sel ? ui.onAccent : ui.dim, sel);
            ui.fit(v,10,14);
            v.setGravity(Gravity.CENTER);
            v.setPadding(0, ui.px(10), 0, ui.px(10));
            v.setSelected(sel);
            v.setMinHeight(ui.px(42));
            v.setBackground(ui.ripple(ui.round(sel ? ui.accent : ui.card, 100)));
            v.setOnClickListener(new View.OnClickListener() {
                public void onClick(View x) { recTab = idx; recQuery=""; recLimit = 100; showTab(2); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            lp.rightMargin = i < names.length - 1 ? ui.px(2) : 0;
            seg.addView(v, lp);
        }
        page.addView(seg);
    }

    private void recordSearch(LinearLayout page,String title) {
        EditText search = ui.field(I18n.t("搜索") + title, recQuery);
        search.setTag("records.search");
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
        page.addView(clearable(search, I18n.t("清空搜索"), ui.card, 28), searchSize);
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
                subs.add(row.approved() ? I18n.t("用于个人预测") : null);
                ids.add(row);
            }
        } else if (recTab==3) {
            for (java.util.Map.Entry<String,Integer> item:LanguageSession.savedCounts(prefs,recordPack).entrySet()) {
                String label=item.getKey();
                if (!recQuery.isEmpty() && !label.contains(recQuery)) continue;
                labels.add(0,label);
                subs.add(0,item.getValue()+I18n.t(" 次"));
                ids.add(null);
            }
        } else {
            List<Object[]> w = recTab == 1 ? userModel().wordsByCount() : enModel().userWords();
            for (int i = 0; i < w.size(); i++) {
                String s = (String) w.get(i)[0];
                if (!recQuery.isEmpty() && !s.contains(recQuery)) continue;
                double n = (Double) w.get(i)[1];
                labels.add(s);
                subs.add(recTab == 1 && userModel().isPhrase(s) ? I18n.t("自造词 · ") + fmt(n) : fmt(n));
                ids.add(null);
            }
        }
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(ui.px(4), ui.px(14), 0, ui.px(8));
        TextView cnt = ui.label(labels.size() + (recTab == 0 ? I18n.t(" 条") : I18n.t(" 个")), 13, ui.dim, true);
        head.addView(cnt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (!labels.isEmpty() && recQuery.isEmpty()) {
            final String owner=recordLanguage();
            final int section=recTab;
            head.addView(ui.pillButton(I18n.t("全部清空"), 2, new View.OnClickListener() {
                public void onClick(View v) {
                    ui.dialog(recTab == 0 ? I18n.t("清空输入历史？") : I18n.t("清空学到的词？"), recTab == 0 ? I18n.t("同时撤销基于这些记录的个人预测，保留即时调频数据。") : I18n.t("这些词不会再被优先推荐。"), null,
                            new PreludeUi.Btn(I18n.t("取消"), 0, null),
                            new PreludeUi.Btn(I18n.t("清空"), 1, new Runnable() {
                                public void run() {
                                    if (!showingRecords() || !owner.equals(recordLanguage()) || section!=recTab) return;
                                    if (recTab==3) {
                                        PredictionPrefs.clearPack(prefs,owner);
                                        fillRecords();
                                        return;
                                    }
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
            TextView e = ui.label(recQuery.isEmpty() ? (recTab == 0 ? I18n.t("还没有输入历史") : I18n.t("还没有学到的词")) : I18n.t("没有匹配的记录"), 17, ui.text, true);
            e.setCompoundDrawables(null, ui.glyph(recQuery.isEmpty() ? R.drawable.ic_history : R.drawable.ic_search, ui.accent, 46), null, null);
            e.setCompoundDrawablePadding(ui.px(18));
            e.setGravity(Gravity.CENTER);
            e.setPadding(0, ui.px(80), 0, 0);
            recList.addView(e);
            TextView hint = ui.label(recQuery.isEmpty() ? I18n.t("可在设置页试打，或检查隐私模式是否开启") : I18n.t("试试其他关键词"), 13, ui.dim, false);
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
            v.setText(recTab == 0 ? I18n.t("编辑") : I18n.t("忘掉"));
            v.setTextColor(ui.accent);
            v.setTextSize(14);
        }
        recList.addView(c);
        if (labels.size() > shown) {
            TextView more = ui.pillButton(I18n.t("显示更多"), 2, new View.OnClickListener() {
                public void onClick(View v) { recLimit += 200; fillRecords(); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            lp.topMargin = ui.px(12);
            recList.addView(more, lp);
        }
    }

    private static String fmt(double n) { return n >= 10 ? String.valueOf(Math.round(n)) + I18n.t(" 次") : String.format(I18n.t("%.1f 次"), n); }

    static void protectInput(EditText field) {
        field.setImeOptions(field.getImeOptions() | 0x01000000);
        field.setSaveEnabled(false);
    }

    private void editRecord(final String text, final ReviewHistory.Row id) {
        if (!recordsUnlocked) return;
        final String owner=recordLanguage();
        final int section=recTab;
        if (recTab == 0) {
            final EditText f = ui.field("", text);
            f.setMinLines(2);
            protectInput(f);
            ui.dialog(I18n.t("编辑记录"), id.approved() ? I18n.t("修改或删除这条记录会撤销它的学习授权。") : null, f,
                    new PreludeUi.Btn(I18n.t("删除"), 0, new Runnable() {
                        public void run() { changeHistory(id, null); }
                    }),
                    new PreludeUi.Btn(I18n.t("取消"), 0, null),
                    new PreludeUi.Btn(I18n.t("保存"), 1, new Runnable() {
                        public void run() { changeHistory(id, f.getText().toString()); }
                    })).show();
        } else {
            ui.dialog(I18n.format("忘掉「%s」？",PreludeUi.ellipsize(text, 16)), I18n.t("它不会再被优先推荐，相关的联想也会删除。"), null,
                    new PreludeUi.Btn(I18n.t("取消"), 0, null),
                    new PreludeUi.Btn(I18n.t("忘掉"), 1, new Runnable() {
                        public void run() {
                            if (!showingRecords() || !owner.equals(recordLanguage()) || section!=recTab) return;
                            if (recTab==3) {
                                LanguageSession.forget(prefs,owner,text);
                                fillRecords();
                                return;
                            }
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
            lastUpdateCheck.setText(I18n.t("离线预览版，不联网检查更新"));
            return;
        }
        if (AppDownloadService.running()) {
            lastUpdateCheck.setText(AppDownloadService.progress());
            return;
        }
        String result = AppDownloadService.result(this);
        if (!result.isEmpty()) {
            lastUpdateCheck.setText("failed".equals(result) ? I18n.t("下载未完成，点检查更新重试") : I18n.t("已下载，点检查更新继续安装"));
            return;
        }
        long checked = getSharedPreferences("app_update", MODE_PRIVATE).getLong("checked", 0);
        lastUpdateCheck.setText(checked > 0 ? I18n.t("上次检查 ") + PredictionSettings.date(checked) : I18n.t("尚未检查更新"));
    }

    private void buildAbout(LinearLayout page) {
        page.addView(header(I18n.t("关于")));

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
        TextView ver = ui.label(I18n.t("版本 ") + versionText(), 13, ui.dim, false);
        ver.setPadding(0, ui.px(3), 0, 0);
        names.addView(ver);
        lastUpdateCheck = ui.label("", 12, ui.dim, false);
        refreshLastCheck();
        names.addView(lastUpdateCheck);
        hero.addView(names, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        id.addView(hero);
        page.addView(id);

        page.addView(header(I18n.t("功能教程")));
        LinearLayout guide=card();
        row(guide,R.drawable.ic_keyboard,I18n.t("互动教程"),I18n.t("查看本版更新，练习输入和键盘编辑"),new View.OnClickListener() {
            public void onClick(View v) { openTour(); }
        });
        guide.getChildAt(0).setTag("news.open");
        switchRow(guide,R.drawable.ic_spark,I18n.t("更新公告"),I18n.t("安装或升级后首次打开时在首页显示"),UpdateBulletin.ENABLED,true);
        page.addView(guide);

        if (!Endpoints.HOST.isEmpty()) {
            page.addView(header(I18n.t("更新")));
            LinearLayout up = card();
            info(I18n.t("从 Prelude 服务器检查新版本。选择后台下载后可在通知栏查看进度，或再点这里返回下载。安装包经过签名、摘要和证书校验后，由系统请你确认安装。")).row(up, R.drawable.ic_spark, I18n.t("检查更新"), null, new View.OnClickListener() {
                public void onClick(View v) { checkAppUpdate(); }
            }).setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
            info(I18n.t("提前收到测试版本，可能不稳定。")).switchRow(up, R.drawable.ic_tune, I18n.t("接收测试版"), null, AppUpdate.BETA, false);
            page.addView(up);
        }

        page.addView(header(I18n.t("帮助与反馈")));
        LinearLayout help = card();
        row(help, R.drawable.ic_book, I18n.t("功能介绍与初始设置"), null, new View.OnClickListener() {
            public void onClick(View v) { startActivity(new Intent(SettingsActivity.this, OnboardingActivity.class)); }
        }).setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        int waiting = Feedback.pending(this);
        row(help, R.drawable.ic_edit, I18n.t("使用反馈"), waiting > 0 ? waiting + I18n.t(" 条反馈待发送") : null, new View.OnClickListener() {
            public void onClick(View v) { feedbackDialog("", "", true); }
        }).setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        page.addView(help);

        page.addView(header(I18n.t("开源")));
        LinearLayout os = card();
        row(os, R.drawable.ic_link, I18n.t("项目仓库"), "github.com/x12w/Prelude", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(REPO_URL)));
                } catch (Exception ex) {
                    toast(I18n.t("没有可打开链接的应用"));
                }
            }
        }).setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        row(os, R.drawable.ic_about, I18n.t("开源组件与数据"), "Apache-2.0", new View.OnClickListener() {
            public void onClick(View v) {
                ui.textDialog(I18n.t("开源组件与数据"),
                        I18n.t("Prelude 引擎与安卓应用：Apache-2.0\n") + REPO_URL + "\n\n"
                        + "ONNX Runtime 1.22 · MIT\n"
                        + "Catppuccin, Nord, Gruvbox, Rosé Pine, Everforest · MIT\nTokyo Night · Apache-2.0\n"
                        + I18n.t("万象词库 amzxyz/rime-wanxiang-data：CC BY 4.0\n")
                        + I18n.t("THUOCL 清华大学开放中文词库：MIT\n")
                        + I18n.t("jieba 词典、pypinyin 注音：MIT\n")
                        + I18n.t("基础训练语料 Common Voice 中文句子、cc0-sentences（CC0）\n")
                        + I18n.t("候选与按键模型、聊天词频和接续统计使用清华 CoAI LCCC-base 训练集（Wang 等，2020）。原始对话未随包分发。\n")
                        + I18n.t("成语与古诗文来自码谱 chinese-dictionary、JackeyGao 等维护的 chinese-poetry（MIT）\n")
                        + I18n.t("拆字数据改编自 © 2015 開放詞典《漢語拆字字典》。部件已转拼音并增加别名。\n")
                        + "https://github.com/kfcd/chaizi\nhttps://creativecommons.org/licenses/by/3.0/\n"
                        + I18n.t("笔顺数据来自 takushun-wu/han-ideographs-stroke-order（CC0）\n")
                        + I18n.t("五笔 86 码表 rime-wubi：LGPL-3.0\n")
                        + I18n.t("Zinnia 手写识别算法：BSD\n")
                        + I18n.t("Tegaki 手写模型 handwriting-zh_CN：LGPL-2.1+\n")
                        + I18n.t("英文词频 wordfreq：数据 CC BY-SA 4.0（Robyn Speer 等）\n")
                        + I18n.t("英文二元组：Project Gutenberg 公有领域文本（经 NLTK）\n")
                        + I18n.t("生僻词读音 phrase-pinyin-data：MIT\n")
                        + I18n.t("表情注释 Unicode CLDR：Unicode License V3\n\n")
                        + I18n.t("下载语言包中的数据来源和许可可在输入法页分别查看。") + "\n\n"
                        + I18n.t("所有输入数据只保存在本机，不上传。")).show();
            }
        }).setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
        page.addView(os);
    }

    // —— 应用更新 ——
    private boolean updateBusy;
    private static final int REQ_DOWNLOAD_NOTICE = 62, REQ_MICROPHONE = 63;
    private android.app.Dialog downloadDialog;
    private TextView downloadText;

    void checkAppUpdate() { checkAppUpdate(""); }

    private void checkAppUpdate(final String downloaded) {
        if (AppDownloadService.running()) { showDownloadProgress(); return; }
        if (updateBusy) return;
        final int from=tab;
        final String owner=language;
        updateBusy = true;
        toast(I18n.t("正在检查更新…"));
        new Thread(new Runnable() { public void run() {
            AppUpdate.Info found = null; String err = null;
            try { found = AppUpdate.check(SettingsActivity.this); }
            catch (java.io.IOException e) { err = e.getMessage(); }
            catch (RuntimeException e) { err = I18n.t("检查失败"); }
            final AppUpdate.Info f = found; final String msg = I18n.updateMessage(err);
            runOnUiThread(new Runnable() { public void run() {
                updateBusy = false;
                if (isFinishing() || isDestroyed()) return;
                if (AppDownloadService.running()) { showDownloadProgress(); return; }
                if (msg == null) AppDownloadService.clearResult(SettingsActivity.this);
                refreshLastCheck();
                LanguageDownloads.appChecked();
                if (msg != null) { toast(msg); return; }
                if (f == null) { toast(I18n.t("已是最新版本")); return; }
                if (tab!=from || !java.util.Objects.equals(owner,language)
                        || !foreground || subMode!=null || chineseResources) return;
                if (f.sha256.equals(downloaded)) { downloadUpdate(f); return; }
                String body = I18n.t("版本 ") + f.versionName + " · " + String.format(java.util.Locale.ROOT, "%.1f MB", f.size / 1048576.0)
                        + (f.notes.isEmpty() ? "" : "\n\n" + f.notes);
                ui.dialog(I18n.t("发现新版本"), body, null, new PreludeUi.Btn(I18n.t("稍后"), 0, null),
                        new PreludeUi.Btn(I18n.t("下载并安装"), 1, new Runnable() { public void run() { downloadUpdate(f); } })).show();
            } });
        } }).start();
    }

    private void downloadUpdate(final AppUpdate.Info f) {
        if (!AppUpdate.canInstall(this)) {
            ui.dialog(I18n.t("允许安装更新"), I18n.t("需要在系统设置里允许 Prelude 安装应用，之后回到这里再点一次“检查更新”。"), null,
                    new PreludeUi.Btn(I18n.t("取消"), 0, null),
                    new PreludeUi.Btn(I18n.t("去设置"), 1, new Runnable() { public void run() {
                        try { startActivity(AppUpdate.unknownSourcesSettings(SettingsActivity.this)); } catch (RuntimeException e) { toast(I18n.t("无法打开系统设置")); }
                    } })).show();
            return;
        }
        if (updateBusy || !foreground) return;
        if (!AppUpdate.channel(this).equals(f.channel)) { toast(I18n.t("更新频道已改变，请重新检查")); return; }
        try { AppDownloadService.start(this, f); }
        catch (RuntimeException err) { toast(I18n.t("无法启动下载，请稍后重试")); return; }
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
        ui.dialog(ready ? I18n.t("更新已下载") : I18n.t("下载未完成"), ready
                        ? I18n.t("继续后会核对最新版本和本地安装包，再由系统确认安装。")
                        : I18n.t("重新检查更新后，可以从上次中断的位置继续下载。"), null,
                new PreludeUi.Btn(I18n.t("稍后"), 0, null), new PreludeUi.Btn(ready ? I18n.t("继续安装") : I18n.t("检查更新"), 1,
                        new Runnable() { public void run() { checkAppUpdate(result); } })).show();
    }

    private void showDownloadProgress() {
        if (!foreground || !AppDownloadService.running()) return;
        if (downloadDialog == null || !downloadDialog.isShowing()) {
            downloadText = ui.label(AppDownloadService.progress(), 15, ui.dim, false);
            downloadDialog = ui.dialog(I18n.t("正在下载更新"), null, downloadText,
                    new PreludeUi.Btn(I18n.t("后台下载"), 0, new Runnable() {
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
            toast(I18n.t("通知已关闭，可点“检查更新”看进度"));
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == REQ_MICROPHONE) {
            if (results.length>0) prefs.edit().putBoolean("voice_asked",true).apply();
            showTab(tab,content.getScrollY());
            return;
        }
        if (code != REQ_DOWNLOAD_NOTICE) return;
        if (results.length > 0)
            getSharedPreferences("app_update", MODE_PRIVATE).edit().putBoolean("asked_download_notice", true).apply();
        if (AppDownloadService.notificationsOn(this)) AppDownloadService.refreshNotification(this);
        else toast(I18n.t("通知未开启，可点“检查更新”看进度"));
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
        if (apk == null) { toast(error == null ? I18n.t("更新下载未完成") : I18n.updateMessage(error)); return showing; }
        if (!showing) { toast(I18n.t("更新已下载，可点“检查更新”继续安装")); return false; }
        updateBusy = true;
        final Context app = getApplicationContext();
        new Thread(new Runnable() { public void run() {
            String err = null;
            try {
                AppUpdate.install(app, apk);
            } catch (java.io.IOException e) { err = e.getMessage(); }
            catch (RuntimeException e) { err = I18n.t("更新失败"); }
            final String msg = I18n.t(err);
            runOnUiThread(new Runnable() { public void run() {
                updateBusy = false;
                if (isFinishing() || isDestroyed()) return;
                if (msg != null) toast(msg); else toast(I18n.t("校验通过，请在系统安装界面确认"));
            } });
        } }).start();
        return true;
    }

    // —— 使用反馈：填写 → 确认上传清单 → 保存/发送 ——
    private void feedbackDialog(String text0, String contact0, boolean device0) {
        LinearLayout body = column();
        final EditText text = ui.field(I18n.t("遇到的问题或建议"), text0);
        text.setMinLines(4);
        text.setMaxLines(8);
        text.setGravity(Gravity.TOP | Gravity.START);
        text.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        text.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(Feedback.MAX_TEXT)});
        body.addView(text);
        final EditText contact = ui.field(I18n.t("联系方式（选填）"), contact0);
        contact.setSingleLine(true);
        contact.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(Feedback.MAX_CONTACT)});
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(-1, -2);
        gap.topMargin = ui.px(10);
        body.addView(contact, gap);
        final android.widget.CheckBox device = new android.widget.CheckBox(this);
        device.setText(I18n.t("附带机型和系统版本"));
        device.setTextColor(ui.text);
        device.setTextSize(15);
        device.setChecked(device0);
        if (android.os.Build.VERSION.SDK_INT >= 21) device.setButtonTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        LinearLayout.LayoutParams gap2 = new LinearLayout.LayoutParams(-1, -2);
        gap2.topMargin = ui.px(8);
        body.addView(device, gap2);
        ui.dialog(I18n.t("使用反馈"), null, body,
                new PreludeUi.Btn(I18n.t("取消"), 0, null),
                new PreludeUi.Btn(I18n.t("下一步"), 1, new Runnable() { public void run() {
                    String t = text.getText().toString().trim(), ct = contact.getText().toString().trim();
                    if (t.isEmpty()) { toast(I18n.t("请先填写反馈内容")); feedbackDialog(t, ct, device.isChecked()); return; }
                    feedbackConfirm(new Feedback.Item(t, ct, device.isChecked(), System.currentTimeMillis()));
                } })).show();
    }

    /** 发送待发反馈；manual=true 时提示结果 */
    private void sendFeedback(final boolean manual) {
        final android.content.Context app = getApplicationContext();
        Feedback.NET.execute(new Runnable() { public void run() {
            final int r = Feedback.flush(app, manual);
            runOnUiThread(new Runnable() { public void run() {
                if (manual) toast(r == Feedback.SENT ? I18n.t("已提交，谢谢反馈") : r == Feedback.REJECTED ? I18n.t("反馈未被服务器接受，请修改后重试")
                        : I18n.t("暂时无法连接反馈服务，已保存，稍后自动重试"));
                if (tab == 0 && foreground) {
                    showTab(0, content.getScrollY());
                }
            } });
        } });
    }

    private void feedbackConfirm(final Feedback.Item it) {
        String msg = Feedback.summary(this, it);
        if (ReviewHistory.sensitive(it.text)) msg = I18n.t("内容里似乎有密码、证件号、手机号等敏感信息，请确认后再上传。\n\n") + msg;
        ui.dialog(I18n.t("确认上传以下内容"), msg, null,
                new PreludeUi.Btn(I18n.t("返回修改"), 0, new Runnable() { public void run() { feedbackDialog(it.text, it.contact, it.device); } }),
                new PreludeUi.Btn(I18n.t("确认上传"), 1, new Runnable() { public void run() {
                    try { Feedback.submit(SettingsActivity.this, it); }
                    catch (java.io.IOException e) { toast(I18n.t("保存失败，请检查存储空间")); return; }
                    sendFeedback(true);
                } })).show();
    }

    String versionText() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName + "（" + pi.versionCode + "）";
        } catch (Exception e) { return ""; }
    }

    private String displayMode() {
        String current=InputChoices.primary(prefs);
        return current.equals("english") ? "en" : current;
    }

    private String modeName() {
        String id=InputChoices.primary(prefs);
        if (id.equals("english")) return "English";
        if (id.isEmpty()) return I18n.t("完成输入设置");
        LanguageProfile profile=LanguageProfile.get(id);
        if (profile!=null) return I18n.name(profile.code);
        for (String[] m : KeyboardView.MODES) if (m[0].equals(id)) return I18n.t(m[1]);
        return I18n.t(KeyboardView.MODES[0][1]);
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

    private LinearLayout textBlock(String title,String summary,String summaryTag) {
        LinearLayout col = column();
        col.setPadding(0, 0, ui.px(compactRows() ? 4 : 8), 0);
        TextView t = ui.label(title, 16, ui.text, true);
        t.setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NORMAL);
        col.addView(t);
        if (summary != null) {
            TextView s = ui.label(summary, 13, ui.dim, false);
            s.setTag(summaryTag);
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

    private void limitValue(TextView value) {
        int width=getResources().getConfiguration().screenWidthDp;
        value.setMaxWidth(ui.px(Math.min(180,Math.round(width*.32f))));
        value.setMaxLines(3);
        value.setEllipsize(android.text.TextUtils.TruncateAt.END);
        value.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
    }

    private String pendingInfo;

    /** 下一个条目在标题后面加 ⓘ 提示按钮，点开显示说明（条目本身不放说明文字） */
    SettingsActivity info(String text) { pendingInfo = text; return this; }

    private void startRow(LinearLayout row, int icon, final String title, String summary) {
        startRow(row,icon,title,summary,null);
    }

    private void startRow(LinearLayout row,int icon,String title,String summary,String summaryTag) {
        if (icon != 0) {
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(ui.px(23), ui.px(23));
            size.rightMargin = ui.px(compactRows() ? 8 : 15);
            row.addView(ui.icon(icon, icon == R.drawable.ic_delete ? ui.danger : ui.accent, 23), size);
        }
        final String tip = pendingInfo;
        pendingInfo = null;
        View text = textBlock(title,summary,summaryTag);
        if (tip == null) { row.addView(text, new LinearLayout.LayoutParams(0, -2, 1)); return; }
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView i = ui.icon(R.drawable.ic_about, ui.dim, 18);
        i.setPadding(ui.px(6), ui.px(6), ui.px(6), ui.px(6));
        i.setContentDescription(title + I18n.t("说明"));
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
        limitValue(value);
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
        final TextView value = ui.label(I18n.t(labels[index]), 15, ui.dim, false);
        limitValue(value);
        value.setTag(index);
        line.addView(value);
        line.addView(ui.icon(R.drawable.ic_next, ui.dim, 19));
        line.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                ui.choice(title, labels, (Integer) value.getTag(), new PreludeUi.OnPick() {
                    public void pick(final int i) {
                        final int v = values == null ? i : values[i];
                        final Runnable apply = new Runnable() { public void run() {
                            SharedPreferences.Editor change=prefs.edit().putInt(key,v);
                            if (KeyboardSplit.GAP.equals(key)) change.remove(FloatingSize.WIDTH+FloatingSize.SPLIT);
                            change.apply();
                            value.setTag(i);
                            value.setText(I18n.t(labels[i]));
                        } };
                        String w = guard == null ? null : guard.warn(v);
                        if (w == null) { apply.run(); return; }
                        ui.dialog(I18n.format("改为%s？",I18n.t(labels[i])), w, null,
                                new PreludeUi.Btn(I18n.t("取消"), 0, null),
                                new PreludeUi.Btn(I18n.t("删除并更改"), 1, apply)).show();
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
                info.setText(I18n.t("振动马达：") + (h.hasVibrator() ? I18n.t("有") : I18n.t("未检测到"))
                        + I18n.t("\n强度可调：") + (h.hasAmplitude() ? I18n.t("是") : I18n.t("否（用系统预设效果）"))
                        + I18n.t("\n系统版本：Android ") + android.os.Build.VERSION.RELEASE + "（API " + android.os.Build.VERSION.SDK_INT + "）"
                        + I18n.t("\n机型：") + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                        + I18n.t("\n系统开关：") + Haptics.systemSwitches(SettingsActivity.this)
                        + I18n.t("\n振动方式：") + new String[]{I18n.t("自动"), I18n.t("系统触感"), I18n.t("马达直驱")}[Math.max(0, Math.min(2, prefs.getInt("vib_mode", 0)))]
                        + I18n.t("，强度 ") + prefs.getInt("vib", 2)
                        + I18n.t("\n键盘最近一次：") + (Haptics.lastTap != null ? Haptics.lastTap : I18n.t("还没有记录（先在键盘上按几个键）"))
                        + (err != null ? I18n.t("\n最近错误：") + err : ""));
            }
        };
        show.run();
        body.addView(info);
        LinearLayout btns = new LinearLayout(this);
        btns.setPadding(0, ui.px(14), 0, 0);
        TextView sys = ui.pillButton(I18n.t("系统触感"), 0, new View.OnClickListener() {
            public void onClick(View v) {
                boolean ok = h.system(v, level);
                if (!ok) Haptics.lastError = I18n.t("系统触感被拒绝（可能关闭了系统触摸反馈）");
                show.run();
            }
        });
        TextView mot = ui.pillButton(I18n.t("马达直驱"), 1, new View.OnClickListener() {
            public void onClick(View v) { h.motor(level); show.run(); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.rightMargin = ui.px(8);
        btns.addView(sys, lp);
        btns.addView(mot, new LinearLayout.LayoutParams(0, -2, 1));
        body.addView(btns);
        TextView tip = ui.label(I18n.t("哪个按钮有振动，就在\u201c振动方式\u201d里选它。都没有：打开系统设置里的触摸反馈/键盘振动，关闭省电和勿扰后再试。"), 13, ui.dim, false);
        tip.setPadding(0, ui.px(14), 0, 0);
        body.addView(tip);
        ui.dialog(I18n.t("测试振动"), null, body, new PreludeUi.Btn(I18n.t("完成"), 1, null)).show();
    }

    private Switch privacySwitch;

    Switch makeSwitch() { return ui.makeSwitch(); }

    void switchRow(LinearLayout parent, int icon, String title, String summary, final String key, boolean def) {
        final Switch sw = makeSwitch();
        if ("privacy".equals(key)) privacySwitch = sw;
        LinearLayout row = rowContainer(new View.OnClickListener() {
            public void onClick(View v) { sw.toggle(); }
        });
        startRow(row, icon, title, summary);
        sw.setTag("preference."+key);
        sw.setContentDescription(title);
        sw.setChecked(prefs.getBoolean(key, def));
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean on) {
                if (prefs.getBoolean(key, !on) == on) return;
                if (Skin.REMEMBER.equals(key)) {
                    Skin.rememberColors(SettingsActivity.this, on);
                    refreshLook();
                    return;
                }
                SharedPreferences.Editor edit = prefs.edit().putBoolean(key, on);
                if (key.equals("clip_verification") || key.equals("privacy"))
                    edit.putLong("verification_after", System.currentTimeMillis());
                edit.apply();
                if (Skin.REDUCE_TRANSPARENCY.equals(key) || Skin.QUIET.equals(key)) {
                    Skin.bump(SettingsActivity.this);
                    refreshLook();
                    return;
                }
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
                if (key.equals("correction") && e != null) e.correction = on;
                if (PredictionPrefs.key("en","correction").equals(key) && g != null) g.correction = on;
            }
        });
        row.addView(sw);
        parent.addView(row);
    }
}
