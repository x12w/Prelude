package com.shurufa.ime;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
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

/** 首次启动引导。用户也可以从“帮助与反馈”重新试键盘。 */
public class OnboardingActivity extends Activity implements KeyboardGuide.Host {
    static final String DONE = "onboarded";
    private static final int LANGUAGES = 1, ENABLE = 2, SETUP = 4, PRACTICE = 5, LOCK = 6, PAGES = LOCK + 1;
    private static final int EDIT_KEYS = 1;
    private KeyboardGuideState keys;
    private KeyboardGuide guide;
    private int inset;
    private TextView title, skip;
    private PreludeUi ui;
    private SharedPreferences prefs;
    private InputMethodManager imm;
    private int page;
    private int lookGroup = -1;
    private LinearLayout body, dots, stage, keyboard, main, top, bar;
    private ScrollView scroll;
    private TextView back, next;

    static boolean needed(Context c) {
        LanguagePacks.prepare(c);
        SharedPreferences p=c.getSharedPreferences("settings", MODE_PRIVATE);
        return !p.getBoolean(DONE,false) || InputChoices.primary(p).isEmpty();
    }

    @Override protected void onCreate(Bundle b) {
        ui = new PreludeUi(this);
        setTheme(ui.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(b);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        LanguagePacks.prepare(this);
        resetKeyboards();
        if (b != null) {
            page = b.getInt("page", 0);
            lookGroup = b.getInt("lookGroup", -1);
            if (keys!=null) {
                keys.restore(b.getStringArray("keyboards"));
                keys.practice(b.getInt("exercise",0),b.getLong("completed",0));
            }
        }
        render(b == null ? 0 : b.getInt("scrollY", 0));
        if (page==LANGUAGES) InputSetup.restore(ui,b,null,selectionChanged);
    }

    private final Runnable selectionChanged=new Runnable() {
        public void run() {
            resetKeyboards();
            if (page==LANGUAGES) {
                int y=scroll.getScrollY();
                go(LANGUAGES);
                PreludeUi.restoreScroll(scroll,y);
            }
        }
    };

    private void resetKeyboards() {
        keys=InputChoices.primary(prefs).isEmpty() ? null : new KeyboardGuideState(prefs);
    }

    private void refreshLook() {
        ui = new PreludeUi(this);
        setTheme(ui.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        render(scroll.getScrollY());
    }

    private void render(int y) {
        getWindow().setStatusBarColor(ui.bg);
        getWindow().setNavigationBarColor(ui.bg);
        getWindow().getDecorView().setSystemUiVisibility(ui.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | 0x10);

        stage = new LinearLayout(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                // 刚旋转或切换系统栏时，Configuration 可能还包含导航栏的高度。
                if (guide != null && MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED)
                    guide.fitHeight(MeasureSpec.getSize(heightSpec));
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        stage.setBackgroundColor(ui.bg);
        main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);
        stage.addView(main, new LinearLayout.LayoutParams(0, -1, 4));
        top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        inset = Math.max(ui.px(24), (getResources().getDisplayMetrics().widthPixels - ui.px(600)) / 2);
        title = ui.label("", 23, ui.text, true);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        skip = ui.pillButton(I18n.t("跳过"), 0, new View.OnClickListener() {
            public void onClick(View v) {
                if (page == SETUP) { resetKeyboards(); go(PRACTICE); }
                else if (page == LANGUAGES || page == ENABLE) go(page+1);
                else if (keys == null) go(LANGUAGES);
                else if (page == PRACTICE) go(LOCK);
                else finishGuide();
            }
        });
        top.addView(skip);
        main.addView(top);
        scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body);
        main.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        keyboard = new LinearLayout(this);
        keyboard.setOrientation(LinearLayout.VERTICAL);
        keyboard.setGravity(Gravity.BOTTOM);
        bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        back = ui.pillButton(I18n.t("上一步"), 0, new View.OnClickListener() { public void onClick(View v) { go(page - 1); } });
        back.setPadding(ui.px(6), ui.px(8), ui.px(6), ui.px(8));
        bar.addView(back, new LinearLayout.LayoutParams(-2, -2));
        dots = new LinearLayout(this);
        dots.setGravity(Gravity.CENTER);
        bar.addView(dots, new LinearLayout.LayoutParams(0, -2, 1));
        next = ui.pillButton(I18n.t("下一步"), 1, new View.OnClickListener() {
            public void onClick(View v) {
                if (page == LOCK) { finishGuide(); return; }
                if (page == SETUP) {
                    android.content.res.Configuration config=getResources().getConfiguration();
                    KeyboardDrafts.Draft small=keys.drafts.tooSmall(config.screenWidthDp,config.screenHeightDp,
                            KeyboardLayout.commonRows(prefs));
                    if (small!=null) {
                        ui.dialog(I18n.t("按键过小"),I18n.t(small.page.name())+" · "+I18n.t("请调整标出的按键后再保存"),null,
                                new PreludeUi.Btn(I18n.t("取消"),0,null),
                                new PreludeUi.Btn(I18n.t("调整布局"),1,new Runnable() { public void run() { editKeyboard(small.page.mode); } })).show();
                        return;
                    }
                    if (!keys.save(prefs)) {
                        ui.dialog(I18n.t("键盘设置不完整"), I18n.t("请检查布局并补回必需按键。"), null,
                                new PreludeUi.Btn(I18n.t("知道了"), 1, null)).show();
                        return;
                    }
                    keys.practice(0, 0);
                } else if (page == PRACTICE && keys.next() >= 0) {
                    guide.exercise(keys.next());
                    return;
                }
                go(page + 1);
            }
        });
        next.setPadding(ui.px(6), ui.px(8), ui.px(6), ui.px(8));
        bar.addView(next, new LinearLayout.LayoutParams(-2, -2));
        main.addView(bar);
        setContentView(stage);
        go(page);
        PreludeUi.restoreScroll(scroll, y);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        InputSetup.snapshot(ui,out);
        out.putInt("page", page);
        out.putInt("lookGroup", lookGroup);
        if (page != LOCK) out.putInt("scrollY", scroll.getScrollY());
        if (keys==null) return;
        out.putStringArray("keyboards", keys.snapshot());
        out.putInt("exercise", keys.task());
        out.putLong("completed", keys.passed());
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus && page == ENABLE) go(ENABLE);   // 从系统设置或输入法切换框回来：刷新状态
    }

    @Override public void onBackPressed() {
        if (page > 0) go(page - 1); else super.onBackPressed();
    }

    private void closeTrial() {
        if (guide != null) guide.close();
        guide = null;
    }

    @Override protected void onDestroy() {
        InputSetup.close(ui);
        closeTrial();
        super.onDestroy();
    }

    public void editKeyboard() { editKeyboard(keys.page().mode); }

    private void editKeyboard(String mode) {
        startActivityForResult(new Intent(this, KeyboardSizeActivity.class)
                .putExtra(KeyboardSizeActivity.GUIDE_DRAFT, keys.drafts.snapshot())
                .putExtra(KeyboardSizeActivity.GUIDE_MODE, mode), EDIT_KEYS);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request==SettingsRequest.INTERESTS && result==RESULT_OK && page==LOCK) {
            LinearLayout box=body.findViewWithTag("onboarding.words");
            if (box!=null) fillWords(box);
            return;
        }
        if (request != EDIT_KEYS || page != SETUP || result != RESULT_OK || data == null) return;
        if (!keys.drafts.restore(data.getStringArrayExtra(KeyboardSizeActivity.GUIDE_DRAFT))) return;
        int y = scroll.getScrollY();
        go(SETUP);
        PreludeUi.restoreScroll(scroll, y);
    }

    public void practiceProgress() {
        next.setText(keys.next() < 0 ? I18n.t("下一步") : I18n.t("下一项"));
    }

    private void go(int p) {
        closeTrial();
        if (page != p) scroll.scrollTo(0, 0);
        page = Math.max(0, Math.min(PAGES - 1, p));
        if (page>LANGUAGES && (keys==null || InputChoices.primary(prefs).isEmpty())) page=LANGUAGES;
        boolean missing=page==LANGUAGES && keys==null;
        boolean optional=page!=LANGUAGES && (page!=0 || keys!=null);
        top.setVisibility(optional ? View.VISIBLE : View.GONE);
        next.setEnabled(!missing);
        next.setAlpha(missing ? .45f : 1f);
        next.setTag("guide.next");
        skip.setTag("guide.skip");
        body.setTag("guide.page."+page);
        if (page == LOCK) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        body.removeAllViews();
        boolean typing = page == SETUP || page == PRACTICE;
        title.setText(typing ? page == SETUP ? I18n.t("调整键盘") : I18n.t("试试手感") : "");
        skip.setText(page == SETUP || page == ENABLE ? I18n.t("跳过这步") : page == PRACTICE ? I18n.t("结束试打") : I18n.t("跳过"));
        keyboard.removeAllViews();
        android.content.res.Configuration size = getResources().getConfiguration();
        boolean split = typing && KeyboardGuideState.split(size.screenWidthDp, size.screenHeightDp);
        boolean shortPage = typing && size.screenHeightDp < 580;
        boolean tight = split && size.screenWidthDp < 660;
        ui.fit(title, tight ? 12 : 15, tight ? 17 : 23);
        skip.setTextSize(tight ? 13 : 15);
        int pad = ui.px(tight ? 6 : 16);
        skip.setPadding(pad, ui.px(10), pad, ui.px(10));
        // 横屏把导航放到选项一侧，给试打区留出足够行高。
        if (keyboard.getParent() != null) ((LinearLayout) keyboard.getParent()).removeView(keyboard);
        if (split) stage.addView(keyboard, new LinearLayout.LayoutParams(0, -1, 6));
        else if (typing) main.addView(keyboard, 2, new LinearLayout.LayoutParams(-1, -2));
        int margin = split ? ui.px(12) : inset;
        top.setPadding(margin, ui.px(shortPage ? 2 : 8), margin - ui.px(12), 0);
        bar.setPadding(margin - ui.px(8), ui.px(shortPage ? 2 : 8), margin - ui.px(8), ui.px(shortPage ? 4 : 16));
        int width = split ? size.screenWidthDp*4/10-8 : size.screenWidthDp-32;
        int button = ui.px(Math.max(64, Math.min(96, (width - (tight ? 44 : 96)) / 2)));
        ui.fit(next, 11, tight ? 13 : 15);
        ui.fit(back, 11, tight ? 13 : 15);
        next.getLayoutParams().width = back.getLayoutParams().width = button;
        scroll.setVerticalFadingEdgeEnabled(typing);
        scroll.setFadingEdgeLength(ui.px(8));
        if (typing) body.setPadding(0, 0, 0, 0);
        else body.setPadding(inset, ui.px(optional ? 4 : 22), inset, ui.px(20));
        next.setText(page == LOCK ? I18n.t("完成") : I18n.t("下一步"));
        switch (page) {
            case 0: welcome(); break;
            case ENABLE: enable(); break;
            case LANGUAGES:
                title(I18n.t("选择输入语言"),I18n.t("选择一种或多种语言，再为每种语言选择键盘、词库和模型。"));
                body.addView(new LanguagePanel(ui,selectionChanged));
                break;
            case 3: look(); break;
            case SETUP:
            case PRACTICE:
                guide = new KeyboardGuide(ui, this, keys, page == PRACTICE, body, scroll, keyboard, split);
                break;
            default: lock(); break;
        }
        back.setVisibility(page == 0 ? View.INVISIBLE : View.VISIBLE);
        dots.removeAllViews();
        if (tight || width-2*button/ui.dp < PAGES*14+10) {
            dots.addView(ui.label((page+1) + " / " + PAGES, 12, ui.dim, true));
            return;
        }
        for (int i = 0; i < PAGES; i++) {
            View d = new View(this);
            d.setBackground(ui.round(i == page ? ui.accent : ui.field, 4));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ui.px(i == page ? 18 : 8), ui.px(8));
            lp.leftMargin = lp.rightMargin = ui.px(3);
            dots.addView(d, lp);
        }
    }

    private void finishGuide() {
        if (InputChoices.primary(prefs).isEmpty()) { resetKeyboards(); go(LANGUAGES); return; }
        prefs.edit().putBoolean(DONE, true).apply();
        startActivity(new Intent(this, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    // —— 通用块 ——
    private void title(String t, String sub) {
        TextView a = ui.label(t, 28, ui.text, true);
        a.setPadding(0, ui.px(12), 0, ui.px(4));
        body.addView(a);
        if (sub != null) {
            TextView s = ui.label(sub, 15, ui.dim, false);
            s.setLineSpacing(0, 1.25f);
            s.setPadding(0, 0, 0, ui.px(12));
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
        text.setPadding(ui.px(12), 0, ui.px(4), 0);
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
        LinearLayout brand = new LinearLayout(this);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        brand.setPadding(0, ui.px(12), 0, ui.px(24));
        ImageView logo = new ImageView(this);
        logo.setImageDrawable(getDrawable(R.mipmap.ic_launcher));
        brand.addView(logo, new LinearLayout.LayoutParams(ui.px(58), ui.px(58)));
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        names.setPadding(ui.px(16), 0, 0, 0);
        TextView name = ui.label("Prelude", 28, ui.text, true);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setLetterSpacing(-.025f);
        names.addView(name);
        names.addView(ui.label(I18n.t("闻弦输入法"), 15, ui.dim, false));
        brand.addView(names);
        body.addView(brand);
        View language = LanguagePanel.displayLanguage(ui,new Runnable() { public void run() { refreshLook(); } });
        LinearLayout.LayoutParams langParams=new LinearLayout.LayoutParams(-1,-2);
        langParams.bottomMargin=ui.px(12);
        body.addView(language,langParams);
        LinearLayout c = card();
        item(c, R.drawable.ic_keyboard, I18n.t("多种输入方式"), I18n.t("选择键盘、词库和预测模型"));
        item(c, R.drawable.ic_spark, I18n.t("离线预测"), I18n.t("整句候选和下一词联想都在本机完成"));
        item(c, R.drawable.ic_history, I18n.t("个人预测"), I18n.t("选择哪些输入记录用于训练"));
        item(c, R.drawable.ic_shield, I18n.t("隐私保护"), I18n.t("隐私模式暂停学习，输入记录可加锁"));
        item(c, R.drawable.ic_book, I18n.t("词库与模型"), Endpoints.HOST.isEmpty() ?
                I18n.t("使用内置词库与模型，预览版离线运行") : I18n.t("可分别开启更新，不上传输入记录"));
        item(c, R.drawable.ic_palette, I18n.t("键盘外观"), I18n.t("自选配色、键位和符号，边试打边调整"));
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
        title(I18n.t("启用 Prelude"), s == 2 ? I18n.t("已完成设置，可以开始输入。") :
                I18n.t("请先在 Android 设置中启用，再切换到 Prelude。系统会提示输入法可能收集内容，学习数据只保存在本机。"));
        LinearLayout c = card();
        LinearLayout a = item(c, s >= 1 ? R.drawable.ic_ok : R.drawable.ic_switch_ime, s >= 1 ? I18n.t("已启用") : I18n.t("启用键盘"), null);
        if (s < 1) a.addView(ui.pillButton(I18n.t("去设置"), 1, new View.OnClickListener() {
            public void onClick(View v) { startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)); }
        }));
        LinearLayout b = item(c, s == 2 ? R.drawable.ic_ok : R.drawable.ic_keyboard, s == 2 ? I18n.t("已设为当前输入法") : I18n.t("选择输入法"), null);
        if (s < 2) b.addView(ui.pillButton(I18n.t("切换"), s >= 1 ? 1 : 0, new View.OnClickListener() {
            public void onClick(View v) { imm.showInputMethodPicker(); }
        }));
        body.addView(c);
    }

    // —— 3 外观 ——
    private void look() {
        title(I18n.t("选择外观"), I18n.t("点按样式或配色预览键盘。风格预设自带配色。"));
        LinearLayout modes = new LinearLayout(this);
        int mode = PreludeUi.themeMode(this);
        for (int i = 0; i < PreludeUi.THEME_MODES.length; i++) {
            final int m = i;
            TextView chip = ui.pillButton(I18n.t(PreludeUi.THEME_MODES[i]), i == mode ? 1 : 2, new View.OnClickListener() {
                public void onClick(View v) {
                    if (m == PreludeUi.themeMode(OnboardingActivity.this)) return;
                    prefs.edit().putInt("theme_mode", m).apply();
                    refreshLook();
                }
            });
            chip.setSelected(i == mode);
            chip.setPadding(ui.px(6), ui.px(8), ui.px(6), ui.px(8));
            chip.setMinWidth(0);
            ui.fit(chip,11,15);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.rightMargin = i + 1 < PreludeUi.THEME_MODES.length ? ui.px(8) : 0;
            modes.addView(chip, lp);
        }
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-1, -2);
        mp.bottomMargin = ui.px(12);
        body.addView(modes, mp);

        int w = getResources().getDisplayMetrics().widthPixels - body.getPaddingLeft() - body.getPaddingRight();
        String active = Skin.activeId(this);
        LookPicker.OnPick choose = new LookPicker.OnPick() {
            public void pick(Skin.Profile p) {
                if (p.id.equals(Skin.activeId(OnboardingActivity.this))) return;
                Skin.activate(OnboardingActivity.this, p.id);
                refreshLook();
            }
        };
        body.addView(LookPicker.styleCards(this, ui, active, w, choose));
        TextView heading = ui.label(I18n.t("风格预设"), 16, ui.text, true);
        heading.setPadding(0, ui.px(12), 0, ui.px(10));
        body.addView(heading);
        body.addView(LookPicker.presetCards(this, ui, active, w, lookGroup, choose, new PreludeUi.OnPick() {
            public void pick(int group) { lookGroup = group; }
        }));
    }

    // —— 6 输入记录锁 + 官方新词 ——
    private void words() {
        LinearLayout c = card();
        c.setTag("onboarding.words");
        fillWords(c);
        body.addView(c);
    }

    private void fillWords(final LinearLayout c) {
        c.removeAllViews();
        for (final String code:InputChoices.codes(prefs)) if (InterestActivity.available(prefs,code)) {
            LinearLayout picker=item(c,R.drawable.ic_interests,I18n.name(code)+" · "+I18n.t("兴趣词库"),
                    InterestActivity.summary(this,code));
            picker.addView(ui.icon(R.drawable.ic_next,ui.dim,19));
            picker.setBackground(ui.ripple(ui.round(0,16)));
            picker.setTag("zh".equals(code) ? "interests.open" : "interests.open."+code);
            picker.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { InterestActivity.open(OnboardingActivity.this,code); }
            });
        }
        final boolean on = OfficialWords.enabled(this);
        LinearLayout r = item(c, on ? R.drawable.ic_ok : R.drawable.ic_book, on ? I18n.t("官方新词已开启") : I18n.t("官方新词"), null);
        if (!on && !Endpoints.HOST.isEmpty()) r.addView(ui.pillButton(I18n.t("开启"), 2, new View.OnClickListener() {
            public void onClick(View v) {
                if (Endpoints.HOST.isEmpty()) return;
                final Context app = getApplicationContext();
                OfficialWords.enable(app);
                PredictionUpdates.IO.execute(new Runnable() { public void run() {
                    PredictionUpdates.schedule(app);
                    OfficialWords.check(app, false);
                } });
                fillWords(c);  // 只刷新词库卡片，保留已填的记录锁密码和滚动位置
            }
        }));
        TextView note = ui.label(Endpoints.HOST.isEmpty() ? I18n.t("已随应用内置官方词库和拼音适配规则。离线预览版不联网更新。") :
                I18n.format("已内置词库和拼音适配规则。开启后从 %s 下载新版签名词包（≤512 KB）。默认只用不计费网络，不上传记录或设备标识。模型更新在“预测引擎”中另行开启。", Endpoints.HOST), 13, ui.dim, false);
        note.setPadding(0, 0, 0, ui.px(10));
        note.setLineSpacing(0, 1.18f);
        c.addView(note);
    }

    private void lock() {
        title(I18n.t("隐私与词库"), I18n.t("输入记录和个人训练数据保存在本机。设置记录锁后，查看和审阅前需要验证身份。"));
        LinearLayout c = card();
        if (RecordLock.hasPassword(this)) {
            item(c, R.drawable.ic_ok, I18n.t("已设置记录锁密码"), I18n.t("可以在“输入记录”页修改或关闭"));
            body.addView(c);
            words();
            return;
        }
        final EditText pw = ui.passwordField(I18n.t("密码（至少 4 位）"));
        final EditText again = ui.passwordField(I18n.t("再输入一次"));
        for (EditText e : new EditText[]{pw, again}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = ui.px(8);
            c.addView(e, lp);
        }
        final TextView hint = ui.label("", 13, ui.danger, false);
        hint.setVisibility(View.GONE);
        hint.setPadding(ui.px(4), ui.px(8), 0, ui.px(4));
        c.addView(hint);
        TextView set = ui.pillButton(I18n.t("设置记录锁"), 2, new View.OnClickListener() {
            public void onClick(View v) {
                String a = pw.getText().toString(), b = again.getText().toString();
                hint.setVisibility(View.VISIBLE);
                if (a.length() < 4) { hint.setText(I18n.t("密码至少 4 位")); return; }
                if (!a.equals(b)) { hint.setText(I18n.t("两次输入不一致")); return; }
                RecordLock.setPassword(OnboardingActivity.this, a);
                go(LOCK);
            }
        });
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
        sp.topMargin = ui.px(12);
        sp.bottomMargin = ui.px(8);
        c.addView(set, sp);
        body.addView(c);
        words();
        TextView skip = ui.label(Endpoints.HOST.isEmpty() || OfficialWords.enabled(this)
                ? I18n.t("稍后也可以在“输入记录”中设置记录锁。")
                : I18n.t("可稍后在“输入记录”中设置记录锁，在“预测引擎”中管理词库更新。"), 13, ui.dim, false);
        skip.setPadding(ui.px(4), 0, 0, 0);
        body.addView(skip);
    }
}
