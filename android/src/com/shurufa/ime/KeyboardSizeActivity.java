package com.shurufa.ime;

import android.app.Activity;
import android.app.Dialog;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 输入法设置和初始引导共用的键盘编辑器。输入法只读取已经验证并保存的布局。 */
public final class KeyboardSizeActivity extends Activity implements KeyboardTrial.Host, KeyboardCanvas.Host, KeyboardPalette.Host {
    static final String GUIDE_DRAFT = "guide_draft", GUIDE_MODE = "guide_mode";
    static final String EDIT_MODE = "edit_layout";
    static final String EXERCISE = "tutorial_exercise";
    private int exercise;
    static final String OPEN_LAYOUT = "keyboard_layout";
    static final String OPEN_SCHEMES = "keyboard_schemes";
    static final String OPEN_SYMBOLS = "keyboard_symbols";
    static final String OPEN_SPLIT = "keyboard_split_layout";
    private static final String[] SPLIT_TABS={"预设","布局","恢复自动"};
    private boolean splitEditor;
    private static final int SCHEME = 0, SIZE = 1, LAYOUT = 2, SYMBOL = 3, TOOLS = 4;
    private static final String[] TABS = {"预设", "尺寸", "布局", "符号", "工具栏"};
    private int selectedTool;
    private boolean closeGaps=true;
    private static final String[] POSITIONS = {"靠左", "居中", "靠右"};
    private static final String[] ITEMS = {"按键行高", "键盘宽度", "底部留白"};
    private static final int ROW = 0, WIDTH = 1, BOTTOM = 2;
    private PreludeUi ui;
    private SharedPreferences prefs;
    private KeyboardDrafts drafts;
    private KeyboardDrafts.Draft current;
    private KeyboardSize size;
    private KeyboardTrial trial;
    private KeyboardCanvas canvas;
    private KeyboardPalette palette;
    private boolean libraryOpen;
    private String librarySection;
    private LinearLayout workspace;
    private FrameLayout keyboard;
    private TextView boardHealth, quickHealth;
    private LinearLayout quickActions;
    private HandOverlay paper;
    private LinearLayout header, tabs, controls, alignment, editBar, field, schemeBar;
    private ScrollView scroll;
    private TextView restore;
    private TrialText output;
    private int tab, activePreset, minimumWidth, widthDp, heightDp;
    private boolean compact, dense, testing, modules, multiple, inline, shortScheme;
    private View spacer;
    private Dialog inspector;
    // 切换预设和撤销时复用同一组触控目标，保留滚动位置和无障碍焦点。
    private final ArrayList<Runnable> schemeBindings = new ArrayList<>();

    private KeyboardLayout page() { return current.page; }
    private boolean editTab() { return tab == LAYOUT || tab == SYMBOL; }
    private boolean editing() { return editTab() && !testing; }

    @Override protected void onCreate(Bundle saved) {
        ui = new PreludeUi(this);
        setTheme(ui.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(saved);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        LanguagePacks.attach(this);
        String only = getIntent().hasExtra(GUIDE_DRAFT) ? null : getIntent().getStringExtra(EDIT_MODE);
        if (only != null && !KeyboardLayout.known(only)) { finish(); return; }
        splitEditor=getIntent().getBooleanExtra(OPEN_SPLIT,false);
        String[] initial=getIntent().getStringArrayExtra(GUIDE_DRAFT);
        if (splitEditor) {
            if (only==null) { finish(); return; }
            KeyboardLayout normal=KeyboardLayout.read(prefs,only);
            if (!normal.splitCapable()) { finish(); return; }
            KeyboardLayout custom=KeyboardSplit.custom(prefs,normal);
            if (custom!=null) initial=new String[]{custom.encode()};
        }
        drafts = new KeyboardDrafts(prefs,initial,only);
        exercise=getIntent().getIntExtra(EXERCISE,0);
        if (exercise!=0) {
            // The tutorial works on a disposable preset, never a saved draft.
            if (only==null || drafts.modes.length!=1) { finish(); return; }
            KeyboardLayout sample=new KeyboardLayout(only);
            sample.presetCells(KeyboardLayout.UNIFIED);
            drafts.restore(new String[]{sample.encode()});
            drafts.get(only).selection=sample.cells.containsKey("DOT")?"DOT":"NUM";
        }
        String mode = only != null ? only : getIntent().getStringExtra(GUIDE_MODE);
        if (mode == null) mode = prefs.getString("mode", "qwerty");
        tab = getIntent().getBooleanExtra(OPEN_SCHEMES, false) ? SCHEME
                : getIntent().getBooleanExtra(OPEN_SYMBOLS, false) ? SYMBOL
                : getIntent().hasExtra(GUIDE_DRAFT) || getIntent().getBooleanExtra(OPEN_LAYOUT,false) ? LAYOUT : SIZE;
        if (exercise!=0) tab=exercise==2 ? TOOLS : LAYOUT;
        if (saved != null) {
            mode = saved.getString("mode", mode);
            tab = KeyboardEdit.clamp(saved.getInt("tab"), SCHEME, TOOLS);
            selectedTool=saved.getInt("tool",0);
            closeGaps=saved.getBoolean("closeGaps",true);
            testing = saved.getBoolean("testing");
            libraryOpen=saved.getBoolean("library");
            librarySection=saved.getString("section");
            modules = saved.getBoolean("modules");
            multiple = saved.getBoolean("multiple");
            for (String key : drafts.modes) {
                KeyboardDrafts.Draft d = drafts.get(key);
                KeyboardLayout page = d.page.decodeDraft(saved.getString(key));
                if (page != null) d.page = page;
                d.selection = saved.getString(key + ".key");
                String[] batch = saved.getStringArray(key + ".batch");
                if (batch != null) Collections.addAll(d.batch, batch);
                String[] undo = saved.getStringArray(key + ".undo"), redo = saved.getStringArray(key + ".redo");
                if (undo != null) Collections.addAll(d.undo, undo);
                if (redo != null) Collections.addAll(d.redo, redo);
            }
        }
        if (splitEditor && (saved==null || tab!=SCHEME)) tab=LAYOUT;
        current = drafts.get(mode);
        readWindow(getResources().getConfiguration());
        setupEditor();
        if (exercise!=0 && saved==null) {
            ui.dialog(I18n.t("练习模式"),I18n.t(exercise==2 ?
                    "点按一个工具，用左右箭头移动它，或调节相对宽度。点完成退出，练习不会改变设置。" :
                    "点按移除按钮，观察同一行的按键如何填满空位。点完成退出，练习不会改变设置。"),
                    null,new PreludeUi.Btn(I18n.t("知道了"),1,new Runnable() {
                        public void run() { if (compact && tab==TOOLS) showInspector(); }
                    })).show();
        }
    }

    private void readWindow(Configuration config) {
        widthDp = config.screenWidthDp;
        heightDp = config.screenHeightDp;
        minimumWidth = KeyboardSize.minWidth(widthDp);
        compact = heightDp < 520;
        dense = heightDp < 760;
        inline = compact && widthDp >= 556;
        shortScheme = widthDp < 336 || config.fontScale > 1.15f;
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (trial == null || config.screenWidthDp == widthDp && config.screenHeightDp == heightDp) return;
        // 多窗口仅改变可用高度时，系统不一定会重建 Activity。沿用试打会话和所有草稿。
        boolean oldCompact = compact, oldInline = inline, oldDense = dense, wide = widthDp > 640;
        readWindow(config);
        if (oldCompact != compact || oldInline != inline || oldDense != dense || wide != (widthDp > 640)) {
            librarySection=palette.section();
            palette.cancel();
            canvas.cancel();
            ((LinearLayout) output.getParent()).removeView(output);
            ((FrameLayout) trial.dock.getParent()).removeView(trial.dock);
            setupEditor();
        } else {
            render();
        }
    }

    private void setupEditor() {
        getWindow().setStatusBarColor(ui.bg);
        getWindow().getDecorView().setSystemUiVisibility(ui.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | 0x10);
        LinearLayout page = column();
        page.setBackgroundColor(ui.bg);
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        if (trial == null) {
            output = new TrialText(ui);
            trial = new KeyboardTrial(ui, output, this);
            trial.keys.fixedTrial = drafts.modes.length == 1;
            trial.keys.splitTrial(splitEditor);
            canvas = new KeyboardCanvas(trial.keys, ui, this);
            getWindow().setNavigationBarColor(ui.keyboard);
        }
        header = line();
        header.setPadding(ui.px(3), ui.px(compact ? 1 : 5), ui.px(12), ui.px(compact ? 1 : 5));
        page.addView(header, contentWidth(widthDp));
        schemeBar = line();
        schemeBar.setPadding(ui.px(8), 0, ui.px(8), ui.px(4));
        page.addView(schemeBar, new LinearLayout.LayoutParams(-1, -2));
        field = field(output);
        if (!inline) {
            tabs = choices(splitEditor ? SPLIT_TABS : TABS, tabIndex(), new PreludeUi.OnPick() {
                public void pick(int index) { pickTab(index); }
            });
            if (splitEditor) tabs.getChildAt(2).setTag("layout.split.follow");
            LinearLayout tabBar = line();
            int margin=ui.px(compact && widthDp<360 ? 8 : 16);
            tabBar.setPadding(margin, 0, margin, ui.px(4));
            // Fill the bar when all labels fit. Large fonts and longer
            // translations can scroll without hiding the end of each label.
            android.widget.HorizontalScrollView strip=new android.widget.HorizontalScrollView(this);
            strip.setFillViewport(true);
            strip.setHorizontalScrollBarEnabled(false);
            strip.setHorizontalFadingEdgeEnabled(true);
            strip.setFadingEdgeLength(ui.px(10));
            strip.addView(tabs);
            tabBar.addView(strip, new LinearLayout.LayoutParams(0, -2, 1));
            if (compact) tabBar.addView(adjustButton());
            page.addView(tabBar, contentWidth(widthDp));
        }
        quickActions = column();
        quickActions.setPadding(ui.px(16), ui.px(3), ui.px(16), ui.px(5));
        page.addView(quickActions, contentWidth(widthDp));
        scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(ui.px(10));
        controls = column();
        controls.setPadding(ui.px(16), ui.px(dense ? 4 : 8), ui.px(16), ui.px(8));
        scroll.addView(controls);
        page.addView(scroll, new LinearLayout.LayoutParams(widthDp > 640 ? ui.px(640) : -1, 0, 1));
        paper = new HandOverlay(this, trial.keys);
        paper.setHint(I18n.t("在此区域试写"));
        paper.setBackground(ui.round(ui.card, 22));
        trial.keys.setInkListener(new Runnable() { public void run() { paper.invalidate(); } });
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(widthDp > 640 ? ui.px(608) : -1, 0, .65f);
        p.setMargins(ui.px(16), ui.px(4), ui.px(16), ui.px(4));
        page.addView(paper, p);
        spacer = new View(this);
        page.addView(spacer, new LinearLayout.LayoutParams(-1, 0, 1));
        if (!inline) page.addView(field, contentWidth(widthDp));
        workspace=new LinearLayout(this);
        workspace.setOrientation(inline?LinearLayout.HORIZONTAL:LinearLayout.VERTICAL);
        workspace.setGravity(Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        palette=new KeyboardPalette(ui,this,canvas);
        palette.restore(librarySection);
        workspace.addView(palette);
        keyboard = new FrameLayout(this);
        keyboard.setTag("layout.board");
        keyboard.addView(trial.dock, new FrameLayout.LayoutParams(-1, -2));
        editBar = line();
        editBar.setPadding(ui.px(10), 0, ui.px(6), 0);
        keyboard.addView(editBar, new FrameLayout.LayoutParams(-1, ui.px(KeyboardSize.BAR)));
        workspace.addView(keyboard);
        page.addView(workspace,new LinearLayout.LayoutParams(-1,-2));
        setContentView(page);
        render();
    }

    private int tabIndex() { return splitEditor && tab==LAYOUT ? 1 : tab; }

    private void pickTab(int index) {
        if (!splitEditor) { changeTab(index); return; }
        if (index<2) { changeTab(index==0 ? SCHEME : LAYOUT); return; }
        ui.dialog(I18n.t("恢复自动分体？"),
                I18n.t("移除此键盘的独立排布，分体时重新跟随普通键盘。未保存的修改也会丢弃。"),null,
                new PreludeUi.Btn(I18n.t("取消"),0,null),
                new PreludeUi.Btn(I18n.t("恢复自动"),1,new Runnable() {
                    public void run() {
                        prefs.edit().remove(KeyboardSplit.key(page().mode)).apply();
                        setResult(RESULT_OK);
                        finish();
                    }
                })).show();
    }

    private void changeTab(int index) {
        libraryOpen=false;
        tab = index;
        testing = false;
        render();
        if (compact && index==TOOLS) showInspector();
    }

    public void chooseKeyboard() {
        if (drafts.modes.length == 1) { hint(I18n.t("仅试打当前键盘")); return; }
        ui.choice(I18n.t("编辑键盘"), drafts.names(), drafts.index(page().mode), new PreludeUi.OnPick() {
            public void pick(int index) { switchKeyboard(drafts.modes[index]); }
        }).show();
    }

    public void switchKeyboard(String mode) {
        current = drafts.get(mode);
        render();
    }

    public void hint(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }

    private void showMissing(KeyboardDrafts.Draft invalid) {
        current = invalid;
        changeTab(LAYOUT);
        ui.dialog(I18n.t(page().name()) + " · " + I18n.t("还不能保存"), I18n.status(page().problem()) + I18n.t("。请先补回必需按键。"), null,
                new PreludeUi.Btn(I18n.t("继续编辑"), 0, null),
                new PreludeUi.Btn(I18n.t("补回按键"), 1, new Runnable() {
                    public void run() { addKeys(page().missing()); }
                })).show();
    }

    private void save() {
        if (exercise!=0) {
            KeyboardLayout sample=new KeyboardLayout(page().mode);
            sample.presetCells(KeyboardLayout.UNIFIED);
            boolean changed=exercise==2 ? !page().defaultToolbar() :
                    !page().cells.containsKey(sample.cells.containsKey("DOT")?"DOT":"NUM");
            setResult(changed?RESULT_OK:RESULT_CANCELED);
            finish();
            return;
        }
        if (!KeyboardLayout.known(page().mode)) { finish(); return; }
        KeyboardDrafts.Draft invalid = drafts.invalid();
        if (invalid != null) {
            showMissing(invalid);
            return;
        }
        KeyboardDrafts.Draft small=drafts.tooSmall(widthDp,heightDp,trial.dock.commonRows());
        if (small==null && !fit(page()).small(page()).isEmpty()) small=current;
        if (small!=null) {
            current=small;
            showFitProblem(true);
            return;
        }
        if (splitEditor) {
            if (!KeyboardSplit.save(prefs,page())) { showFitProblem(true); return; }
            setResult(RESULT_OK);
        } else if (getIntent().hasExtra(GUIDE_DRAFT))
            setResult(RESULT_OK, new android.content.Intent().putExtra(GUIDE_DRAFT, drafts.snapshot()));
        else {
            if (!drafts.save(prefs, null)) return;
            setResult(RESULT_OK);
        }
        finish();
    }

    @Override public void onBackPressed() {
        if (libraryOpen && !testing) { closePalette(); return; }
        if (testing) { testing = false; render(); return; }
        if (exercise!=0 || !drafts.dirty()) { finish(); return; }
        ui.dialog(I18n.t("放弃未保存的修改？"), drafts.modes.length==1 ? I18n.t(page().name()) : I18n.t("离开后，各键盘的草稿都会丢失。"), null,
                new PreludeUi.Btn(I18n.t("继续编辑"), 0, null),
                new PreludeUi.Btn(I18n.t("放弃修改"), 2, new Runnable() { public void run() { finish(); } })).show();
    }

    private TextView button(String label, int style, View.OnClickListener click) {
        TextView b = ui.pillButton(label, style, click);
        b.setPadding(ui.px(style == 1 ? 15 : 9), 0, ui.px(style == 1 ? 15 : 9), 0);
        b.setMinHeight(ui.px(40));
        b.setMinWidth(ui.px(46));
        ui.fit(b,11,14);
        return b;
    }

    private void drop(TextView v, int color) {
        v.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_layout_down, color, 17), null);
        v.setCompoundDrawablePadding(ui.px(3));
    }

    private View adjustButton() {
        return action(R.drawable.ic_tune, I18n.t("调节当前键盘"), new View.OnClickListener() {
            public void onClick(View v) { showInspector(); }
        });
    }

    private void drawHeader() {
        header.removeAllViews();
        header.addView(action(R.drawable.ic_back, I18n.t("返回"), new View.OnClickListener() {
            public void onClick(View v) { onBackPressed(); }
        }));
        LanguageProfile profile=page().profile;
        String shortTitle=profile==null ? I18n.t(page().name()) :
                inline || (editTab() && (widthDp<345 || getResources().getConfiguration().fontScale>1.16f))
                        ? profile.tag() : I18n.t(profile.shortTitle());
        if (splitEditor) shortTitle=I18n.t("分体键位")+" · "+shortTitle;
        TextView name = ui.label(shortTitle, compact ? 16 : 20, ui.text, true);
        name.setContentDescription(splitEditor ? I18n.t("分体键位")+" · "+I18n.t(page().name()) : I18n.t(page().name()));
        ui.fitLines(name,11,compact ? 16 : 20,splitEditor && inline && "zh".equals(ui.language) ? 1 : 2);
        name.setGravity(Gravity.CENTER_VERTICAL);
        name.setMinHeight(ui.px(46));
        if (drafts.modes.length>1) {
            name.setBackground(ui.ripple(null));
            name.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { chooseKeyboard(); }
            });
            drop(name, ui.dim);
        }
        int maxName=inline ? 128 : 182;
        if (inline && splitEditor) maxName=Math.min(200,128+Math.max(0,widthDp-556));
        name.setMaxWidth(ui.px(maxName));
        FrameLayout title = new FrameLayout(this);
        if (inline && splitEditor) title.setPadding(0,0,ui.px(8),0);
        title.addView(name, new FrameLayout.LayoutParams(-2, -2));
        header.addView(title, inline ? new LinearLayout.LayoutParams(-2, -2) : new LinearLayout.LayoutParams(0, -2, 1));
        if (inline) {
            TextView mode = button(I18n.t(TABS[tab]), 2, new View.OnClickListener() {
                public void onClick(View v) {
                    ui.choice(I18n.t(splitEditor ? "分体键位" : "键盘自定义"),
                            splitEditor ? SPLIT_TABS : TABS,tabIndex(),new PreludeUi.OnPick() {
                        public void pick(int index) { pickTab(index); }
                    }).show();
                }
            });
            drop(mode, ui.accent);
            header.addView(mode);
            if (tab != SCHEME) header.addView(adjustButton());
            header.addView(editing() ? new View(this) : field, new LinearLayout.LayoutParams(0, editing() ? 0 : -2, 1));
        }
        boolean tightActions = editTab() && !inline && shortScheme;
        if (editTab()) {
            String label = testing ? I18n.t("编辑") : I18n.t("试打");
            View.OnClickListener toggle = new View.OnClickListener() {
                public void onClick(View v) { testing = !testing; render(); }
            };
            if (tightActions) {
                ImageView test = action(testing ? R.drawable.ic_edit : R.drawable.ic_keyboard, label, toggle);
                test.setTooltipText(label);
                header.addView(test);
            } else {
                TextView test = button(label, 0, toggle);
                test.setTextColor(ui.accent);
                header.addView(test);
            }
        }
        TextView save = button(getIntent().hasExtra(GUIDE_DRAFT) || exercise!=0 ? I18n.t("完成") : I18n.t("保存"), 1, new View.OnClickListener() {
            public void onClick(View v) { save(); }
        });
        if (tightActions) {
            save.setPadding(ui.px(10), 0, ui.px(10), 0);
            save.setMaxWidth(ui.px(108));
        }
        save.setTag("layout.save");
        header.addView(save);
    }

    private boolean showingLibrary() { return libraryOpen && tab==LAYOUT && editing(); }

    private int paletteWidth() {
        return inline ? Math.min(320,Math.max(208,(int)(widthDp*.36f))) : Math.min(640,widthDp-24);
    }

    private void render() {
        palette.cancel();
        canvas.cancel();
        schemeBindings.clear();
        if (inspector != null && inspector.isShowing()) inspector.dismiss();
        size = page().size;
        ensureSelection();
        trial.show(page());
        trial.keys.setEditor(editing() ? canvas : null);
        drawHeader();
        boolean writing = !editing() && page().mode.equals("fullhand");
        trial.setHint(compact ? I18n.t("试打") : tab == SCHEME && shortSchemeTip() ? I18n.t("试打，保存后生效") : I18n.t("在下方键盘试打"));
        field.setVisibility(editing() ? View.GONE : View.VISIBLE);
        paper.setVisibility(writing ? View.VISIBLE : View.GONE);
        boolean open=showingLibrary();
        // A short portrait window still has room for the report and the parts
        // library. Keep the complete set of sliders in the bottom sheet.
        boolean quick=compact && !inline && heightDp>=390 && editing() && tab==LAYOUT && !open;
        boardHealth=quickHealth=null;
        quickActions.removeAllViews();
        quickActions.setVisibility(quick ? View.VISIBLE : View.GONE);
        if (quick) quickHealth=healthRow(quickActions);
        palette.setVisibility(open ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams panel=inline ? new LinearLayout.LayoutParams(ui.px(paletteWidth()),-1)
                : new LinearLayout.LayoutParams(ui.px(paletteWidth()),0,1);
        panel.setMargins(0,ui.px(4),0,ui.px(6));
        palette.setLayoutParams(panel);
        keyboard.setLayoutParams(inline && open ? new LinearLayout.LayoutParams(0,-2,1) :
                new LinearLayout.LayoutParams(-1,-2));
        workspace.setLayoutParams(open ? new LinearLayout.LayoutParams(-1,0,1) : new LinearLayout.LayoutParams(-1,-2));
        spacer.setVisibility(compact && !writing && !open ? View.VISIBLE : View.GONE);
        editBar.setVisibility(editing() ? View.VISIBLE : View.GONE);
        scroll.setVisibility(compact || open ? View.GONE : View.VISIBLE);
        boolean strip = inline && tab == SCHEME;
        schemeBar.setVisibility(strip ? View.VISIBLE : View.GONE);
        int reserve = compact ? 52 + (strip ? 52 : inline ? 0 : editing() ? 52 : 100) :
                tab == SCHEME ? Math.min(426, heightDp - 185) :
                editing() && tab == LAYOUT ? 310 : editing() ? 190 : 242;
        if (quick) reserve+=56;
        if (open && !inline) reserve=heightDp<414 ? 216 : Math.min(320,Math.max(265,heightDp-310));
        trial.dock.setPreviewLimit(ui.px(Math.max(150, heightDp - reserve)));
        if (!inline) choose(tabs,tabIndex());
        updateEditor();
        scroll.scrollTo(0, 0);
    }

    private void showInspector() {
        if (!compact) return;
        // 矮窗口用底部面板调节，键盘仍能在主画面上拖动和试打。
        controls = column();
        drawControls();
        inspector = ui.dialog(I18n.t(TABS[tab]) + " · " + I18n.t(page().name()), null, controls,
                new PreludeUi.Btn(I18n.t("完成"), 2, null));
        inspector.show();
    }

    private void updateEditor() {
        if (tab==TOOLS && !page().tools.has(selectedTool))
            selectedTool=page().tools.size()==0 ? -1 : page().tools.id(0);
        trial.keys.previewTools(tab==TOOLS ? previewTool : null,tab==TOOLS ? selectedTool : -1);
        if (editing()) {
            if (inline) quickHealth=null;
            canvas.bind(page(), current.selection, modules, tab == SYMBOL, tab == LAYOUT && multiple ? selection() : null);
            drawEditBar();
        }
        if (showingLibrary() && (inspector==null || !inspector.isShowing()))
            palette.bind(page(),selection(),paletteWidth(),!inline && heightDp<414);
        else if (inline && tab == SCHEME) drawSchemeBar();
        else if (!compact || inspector != null && inspector.isShowing()) drawControls();
        else if (quickHealth!=null) updateBoardHealth(page());
        trial.keys.invalidate();
    }

    private void ensureSelection() {
        String id = current.selection;
        if (tab == SYMBOL) {
            if (id != null && ((page().cells.containsKey(id) && page().symbols.supports(id, KeyboardSymbols.UP)) ||
                    page().symbols.supports(id,KeyboardSymbols.TAP) && page().cells.containsKey(KeyboardLayout.RAIL))) return;
            current.selection = null;
            for (String key : page().cells.keySet()) if (page().symbols.supports(key, KeyboardSymbols.UP)) {
                current.selection = key;
                return;
            }
            if (page().cells.containsKey(KeyboardLayout.RAIL) && page().symbols.supports("R0",KeyboardSymbols.TAP)) current.selection = "R0";
        } else if (tab == LAYOUT) {
            if (multiple) { current.syncBatch(); return; }
            if (id != null && KeyboardSymbols.rail(id)) current.selection = KeyboardLayout.RAIL;
            if (!page().cells.containsKey(current.selection)) {
                current.selection = page().cells.isEmpty() ? null : page().cells.keySet().iterator().next();
            }
        }
    }

    public void selectCell(String id) {
        if (tab == SYMBOL && !page().symbols.supports(id, KeyboardSymbols.HOLD)
                && !page().symbols.supports(id, KeyboardSymbols.TAP)) {
            hint(I18n.status(page().label(id)) + I18n.t("是功能键，请选择字母、数字或标点键"));
            return;
        }
        if (tab == LAYOUT && multiple) current.toggle(id);
        else current.selection = id;
        updateEditor();
        if (compact && tab == SYMBOL) showInspector();
    }

    public void selectBatch(List<String> keys) {
        if (!keys.isEmpty()) current.selection = keys.get(keys.size() - 1);
        current.selectBatch(keys);
        updateEditor();
    }

    public void commitEdit(KeyboardLayout next) {
        if (next == null) { hint(I18n.t("空间不足，先缩小或移除其他按键")); return; }
        current.edit(next);
        refreshDraft();
    }

    private void refreshDraft() {
        ensureSelection();
        trial.show(page());
        if (tab == SCHEME && !schemeBindings.isEmpty()) { trial.keys.hidePanel(); refreshSchemes(); }
        else updateEditor();
    }

    private void bindScheme(Runnable update) {
        schemeBindings.add(update);
        update.run();
    }

    private void refreshSchemes() {
        activePreset = page().preset();
        for (Runnable update : schemeBindings) update.run();
    }

    private List<String> selection() {
        return tab == LAYOUT && multiple ? new ArrayList<>(current.batch)
                : KeyboardEdit.select(page(), current.selection, modules);
    }

    private void changeSelectionMode(int index) {
        if (index == 2 && !multiple) {
            // 单键页有默认焦点，直接带入会让用户的第一次滑选变成交换键位。
            // 从模块进入则保留整组，便于减选其中个别键。
            if (modules) current.selectBatch(selection());
            else current.batch.clear();
        }
        modules = index == 1;
        multiple = index == 2;
        ensureSelection();
        updateEditor();
    }

    private String selectionName() {
        String id = current.selection;
        if (tab == LAYOUT && multiple) return current.batch.isEmpty() ? I18n.t("选择按键") : I18n.t("已选 ") + current.batch.size() + I18n.t(" 键");
        if (id == null) return I18n.t("选择按键");
        if (tab == LAYOUT && modules) return I18n.t(KeyboardEdit.module(page(), id));
        if (KeyboardSymbols.rail(id)) return I18n.status(page().label(id)) + "  " + page().symbols.get(id, KeyboardSymbols.TAP);
        return I18n.status(page().label(id));
    }

    private void drawEditBar() {
        editBar.removeAllViews();
        editBar.setBackgroundColor(ui.keyboard);
        TextView selected = button(selectionName(), 2, new View.OnClickListener() {
            public void onClick(View v) { chooseCell(); }
        });
        drop(selected, ui.accent);
        int space = ui.px(widthDp-(showingLibrary() && inline ? paletteWidth() : 0)-16-4*48);
        selected.setMinWidth(Math.min(ui.px(72),space));
        if (tab == LAYOUT && multiple && selected.getPaint().measureText(selectionName()) +
                selected.getCompoundPaddingLeft() + selected.getCompoundPaddingRight() > space) {
            selected.setContentDescription(selectionName());
            selected.setText(current.batch.isEmpty() ? I18n.t("选择") : current.batch.size() + I18n.t(" 键"));
        }
        // The title below already gives the full action. Keep the selector readable next to the reset button.
        if (tab==SYMBOL && "T1".equals(current.selection) && (widthDp<360 || getResources().getConfiguration().fontScale>1.1f)) {
            selected.setContentDescription(selectionName());
            selected.setText("1");
        }
        if (tab==SYMBOL && ("COMMA".equals(current.selection) || "DOT".equals(current.selection))) {
            selected.setContentDescription(selectionName());
            selected.setText(page().symbols.get(current.selection,KeyboardSymbols.TAP));
        }
        ui.fitLines(selected,11,15,2);
        selected.setMaxWidth(Math.max(ui.px(72),Math.min(ui.px(170),space)));
        FrameLayout slot = new FrameLayout(this);
        slot.addView(selected, new FrameLayout.LayoutParams(-2, -2));
        editBar.addView(slot, new LinearLayout.LayoutParams(0, -2, 1));
        if (inline && tab==LAYOUT && !showingLibrary()) {
            quickHealth=healthLabel();
            quickHealth.setGravity(Gravity.CENTER);
            editBar.addView(quickHealth,new LinearLayout.LayoutParams(ui.px(158),-2));
        }
        drawHistory(editBar);
        if (tab == LAYOUT) {
            ImageView add=action(showingLibrary()?R.drawable.ic_close:R.drawable.ic_layout_add,
                    I18n.t(showingLibrary()?"关闭按键库":"添加按键或模块"),new View.OnClickListener() { public void onClick(View v) { addMenu(); } });
            add.setTag("layout.add");
            add.setTooltipText(add.getContentDescription());
            editBar.addView(add);
            ImageView remove = action(R.drawable.ic_delete, I18n.t("移除选中项"), new View.OnClickListener() {
                public void onClick(View v) { commitEdit(KeyboardFill.remove(page(), selection(),closeGaps)); }
            });
            remove.setTag("layout.remove");
            remove.setEnabled(!selection().isEmpty());
            if (!remove.isEnabled()) remove.setAlpha(.35f);
            editBar.addView(remove);
        } else {
            TextView reset = button(I18n.t("还原此键"), 0, new View.OnClickListener() {
                public void onClick(View v) {
                    KeyboardLayout next = new KeyboardLayout(page());
                    next.symbols.reset(current.selection);
                    commitEdit(next);
                }
            });
            reset.setEnabled(current.selection != null);
            editBar.addView(reset);
        }
    }

    private void chooseCell() {
        if (tab == LAYOUT && multiple && !current.batch.isEmpty()) {
            String[] options = {I18n.t("对齐与分布"), I18n.t("选择所在行"), I18n.t("选择所在列"), I18n.t("选择所在模块"), I18n.t("全选"), I18n.t("清空选择"), I18n.t("按名称选择")};
            ui.choice(selectionName(), options, -1, new PreludeUi.OnPick() {
                public void pick(int index) {
                    if (index == 0) showAlignment();
                    else if (index == 6) chooseByName();
                    else selectRange(index);
                }
            }).show();
            return;
        }
        chooseByName();
    }

    private void chooseByName() {
        final ArrayList<String> ids = new ArrayList<>();
        ArrayList<String> names = new ArrayList<>();
        for (String key : page().cells.keySet()) {
            if (tab == SYMBOL && key.equals(KeyboardLayout.RAIL) && page().symbols.supports("R0",KeyboardSymbols.TAP)) {
                for (int i = 0; i < 10; i++) {
                    ids.add("R" + i);
                    names.add(I18n.t("拼音栏  ") + (i + 1) + "    " + page().symbols.get("R" + i, KeyboardSymbols.TAP));
                }
            } else if (tab == LAYOUT && modules) {
                String name = I18n.t(KeyboardEdit.module(page(), key));
                if (!names.contains(name)) { ids.add(key); names.add(name); }
            } else if (tab == LAYOUT || page().symbols.supports(key, KeyboardSymbols.HOLD)) {
                ids.add(key);
                names.add((tab == LAYOUT && multiple && current.batch.contains(key) ? "✓  " : "") + I18n.status(page().label(key)));
            }
        }
        if (ids.isEmpty()) { addMenu(); return; }
        ui.choice(tab == LAYOUT && modules ? I18n.t("选择模块") : I18n.t("选择按键"), names.toArray(new String[0]),
                tab == LAYOUT && modules ? names.indexOf(selectionName()) : ids.indexOf(current.selection),
                new PreludeUi.OnPick() { public void pick(int i) { selectCell(ids.get(i)); } }).show();
    }

    private void addKeys(List<String> keys) {
        if (keys.isEmpty()) return;
        KeyboardLayout next = current.restoreOrAdd(keys,fit(page()));
        if (next == null) { hint(I18n.t("空间不足，先缩小或移除其他按键")); return; }
        current.edit(next);
        current.selection = keys.get(0);
        if (multiple) current.selectBatch(keys);
        refreshDraft();
    }

    private void addMenu() {
        libraryOpen=!libraryOpen;
        render();
    }

    @Override public void closePalette() {
        libraryOpen=false;
        render();
    }

    @Override public void usePart(KeyboardLibrary.Item item,KeyboardLayout drop) {
        KeyboardLayout next=drop==null ? item.add(current,fit(page())) : drop;
        if (next==null) { hint(I18n.t("此处空间不足")); return; }
        if (page()!=next) current.edit(next);
        if (item.blank()) {
            refreshDraft();
            return;
        }
        current.selection=item.keys.get(0);
        modules=item.module;
        multiple=false;
        if (modules && !new java.util.HashSet<>(selection()).equals(new java.util.HashSet<>(item.keys))) {
            // Custom keys can make a named group span more than the template.
            modules=false;
            multiple=true;
            current.selectBatch(item.keys);
        }
        refreshDraft();
    }

    @Override public KeyboardFit fit(KeyboardLayout page) {
        return new KeyboardFit(page,widthDp,heightDp,trial.dock.commonRows());
    }

    private String sizeReport(List<String> keys,KeyboardFit fit) {
        java.util.Map<String,StringBuilder> groups=new java.util.LinkedHashMap<>();
        for (String id:keys) {
            KeyboardLayout.Box box=page().cells.get(id);
            String size=fit.faceWidth(box)+" × "+fit.faceHeight(box)+" dp";
            StringBuilder names=groups.get(size);
            if (names==null) { names=new StringBuilder(); groups.put(size,names); }
            if (names.length()>0) names.append(" · ");
            if (KeyboardSymbols.shortcut(id)) names.append(page().symbols.get(id,KeyboardSymbols.TAP));
            else names.append(I18n.status(page().label(id)));
        }
        StringBuilder report=new StringBuilder(I18n.t("可见键面尺寸"));
        for (String size:groups.keySet()) report.append("\n\n").append(size).append("\n").append(groups.get(size));
        return report.toString();
    }

    private void showFitProblem(boolean saving) {
        KeyboardFit fit=fit(page());
        List<String> small=fit.small(page());
        if (small.isEmpty()) {
            if (!page().missing().isEmpty()) {
                showMissing(current);
                return;
            }
            List<String> keys=new ArrayList<>(page().cells.keySet());
            for (String id:new String[]{"DEL","SPACE","SEP","SHIFT"})
                if (keys.remove(id)) keys.add(0,id);
            ui.dialog(I18n.t("盘面检查通过"),sizeReport(keys,fit),null,
                    new PreludeUi.Btn(I18n.t("完成"),1,null)).show();
            return;
        }
        KeyboardLayout fixed=fit.repair(page());
        current.selection=small.get(0);
        modules=multiple=false;
        changeTab(LAYOUT);
        String details=sizeReport(small,fit)+"\n\n"+I18n.t(fixed==null ?
                "本行空间不足，请移走部分按键或增加一行" : "重新分配同一行列的空间，可撤销");
        String title=I18n.t(page().name())+" · "+I18n.t(saving?"还不能保存":"按键过小");
        PreludeUi.Btn edit=new PreludeUi.Btn(I18n.t("继续编辑"),0,null);
        if (fixed!=null) ui.dialog(title,details,null,edit,new PreludeUi.Btn(I18n.t("自动调整"),1,
                new Runnable() { public void run() { commitEdit(fixed); } })).show();
        else ui.dialog(title,details,null,edit).show();
    }

    private TextView healthLabel() {
        TextView label=ui.label("",13,ui.dim,true);
        label.setTag("layout.check");
        ui.fitLines(label,11,13,2);
        label.setPadding(ui.px(4),0,ui.px(5),0);
        label.setMinHeight(ui.px(43));
        label.setGravity(Gravity.CENTER_VERTICAL);
        label.setBackground(ui.ripple(null));
        label.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { showFitProblem(false); } });
        return label;
    }

    private TextView healthRow(LinearLayout card) {
        LinearLayout row=line();
        row.setMinimumHeight(ui.px(43));
        TextView label=healthLabel();
        row.addView(label,new LinearLayout.LayoutParams(0,-2,1));
        if (tab==LAYOUT) {
            TextView open=button(I18n.t("按键库"),2,new View.OnClickListener() { public void onClick(View v) { addMenu(); } });
            open.setTag("layout.open");
            open.setCompoundDrawables(ui.glyph(R.drawable.ic_layout_add,ui.onTonal,17),null,null,null);
            open.setCompoundDrawablePadding(ui.px(4));
            int space=ui.px(Math.min(widthDp,640)-(compact ? 32 : 64));
            if (open.getPaint().measureText(open.getText().toString())+
                    open.getCompoundPaddingLeft()+open.getCompoundPaddingRight()>space*.5f) {
                open.setContentDescription(I18n.t("按键库"));
                open.setText(I18n.t("按键"));
            }
            row.addView(open);
        }
        card.addView(row);
        return label;
    }

    private void showBoardHealth(LinearLayout card) {
        boardHealth=healthRow(card);
        updateBoardHealth(page());
    }

    private void updateBoardHealth(KeyboardLayout draft) {
        if (boardHealth==null && quickHealth==null) return;
        List<String> small=fit(draft).small(draft);
        boolean complete=draft.missing().isEmpty();
        String status=(small.isEmpty() ? I18n.t(complete?"盘面检查通过":"缺少必需按键")
                : I18n.t("按键过小")+" · "+small.size())+"\u00a0›";
        int color=small.isEmpty() && complete ? ui.dim : ui.danger;
        if (boardHealth!=null) { boardHealth.setText(status); boardHealth.setTextColor(color); }
        if (quickHealth!=null) { quickHealth.setText(status); quickHealth.setTextColor(color); }
    }

    private void drawControls() {
        schemeBindings.clear();
        controls.removeAllViews();
        boardHealth=null;
        restore = null;
        alignment = null;
        LinearLayout card = column();
        card.setBackground(ui.round(ui.card, 24));
        card.setPadding(ui.px(16), ui.px(dense ? 4 : 8), ui.px(16), ui.px(dense ? 6 : 12));
        controls.addView(card, new LinearLayout.LayoutParams(-1, -2));
        if (tab == SCHEME) drawSchemes(card);
        else if (tab == SIZE) {
            showBoardHealth(card);
            for (int item = ROW; item <= BOTTOM; item++) card.addView(slider(item));
            LinearLayout position = line();
            position.setMinimumHeight(ui.px(dense ? 44 : 52));
            position.addView(ui.label(widthDp<355 ? I18n.t("位置") : I18n.t("对齐方式"), 15, ui.text, true));
            alignment = alignmentChoices();
            LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(0, -2, 1);
            gap.leftMargin = ui.px(10);
            position.addView(alignment, gap);
            card.addView(position);
            resetRow(I18n.t("仅调整") + I18n.t(page().name()), I18n.t("恢复默认"), new View.OnClickListener() {
                public void onClick(View v) { page().size = size = KeyboardSize.DEFAULT; refreshSize(); drawControls(); }
            });
            refreshSize();
        } else if (tab == LAYOUT) drawLayout(card);
        else if (tab == TOOLS) drawTools(card);
        else drawSymbols(card);
    }

    private void resetRow(String hint, String label, View.OnClickListener click) {
        LinearLayout row = line();
        row.setPadding(ui.px(6), ui.px(4), 0, 0);
        row.addView(ui.label(hint, 13, ui.dim, false), new LinearLayout.LayoutParams(0, -2, 1));
        restore = button(label, 0, click);
        row.addView(restore);
        controls.addView(row);
    }

    private TextView tip(String text) {
        TextView desc = ui.label(text, 13, ui.dim, false);
        desc.setPadding(ui.px(7), ui.px(tab == SCHEME ? 6 : 11), ui.px(7), ui.px(4));
        desc.setLineSpacing(0, 1.18f);
        controls.addView(desc);
        return desc;
    }

    private void selectRange(int action) {
        String anchor = current.selection;
        switch (action) {
            case 1: case 2: current.selectBatch(KeyboardEdit.line(page(), anchor, action == 2)); break;
            case 3: current.selectBatch(KeyboardEdit.select(page(), anchor, true)); break;
            case 4: current.selectBatch(page().cells.keySet()); break;
            case 5: current.batch.clear(); current.syncBatch(); break;
        }
        updateEditor();
    }

    private LinearLayout batchActions(int count) {
        LinearLayout row = line();
        String[] titles = {I18n.t("整行"), I18n.t("整列"), I18n.t("全选"), I18n.t("清空"), I18n.t("对齐")};
        int[] actions = {1, 2, 4, 5, 0};
        for (int i = 0; i < titles.length; i++) {
            final int action = actions[i];
            TextView b = button(titles[i], action == 0 ? 2 : 0, new View.OnClickListener() {
                public void onClick(View v) {
                    if (action == 0) showAlignment(); else selectRange(action);
                }
            });
            b.setPadding(0, 0, 0, 0);
            b.setEnabled(action == 0 ? count >= 2 : action == 4 ? count < page().cells.size() : count > 0);
            if (!b.isEnabled()) b.setAlpha(.45f);
            row.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
        }
        return row;
    }

    private void showAlignment() {
        List<String> keys = selection();
        if (keys.size() < 2) { hint(I18n.t("先选中至少两个按键")); return; }
        KeyboardAlignment.show(ui, page(), keys, this);
    }

    private void separatorRow(LinearLayout card) {
        if (!SeparatorKey.supported(page().mode)) return;
        LinearLayout row=line();
        row.setMinimumHeight(ui.px(44));
        row.addView(ui.label(I18n.t("分词键"),15,ui.text,true),new LinearLayout.LayoutParams(0,-2,1));
        final TextView location=button("",0,new View.OnClickListener() {
            public void onClick(View v) {
                ui.choice(I18n.t("分词键"), SeparatorKey.choices(page()), SeparatorKey.position(page()), new PreludeUi.OnPick() {
                    public void pick(int position) {
                        KeyboardLayout next=new KeyboardLayout(page());
                        if (!SeparatorKey.place(next,position,fit(next))) {
                            hint(I18n.t("预设位置空间不足，可在布局中添加并拖动分词键"));
                            return;
                        }
                        if (position!=0 && tab==LAYOUT) {
                            multiple=modules=false;
                            current.selection=next.mode.equals("t9") && position==1 ? "T1" : "SEP";
                        }
                        commitEdit(next);
                    }
                }).show();
            }
        });
        location.setTextColor(ui.accent);
        Runnable update=new Runnable() { public void run() {
            String choice=I18n.t(SeparatorKey.summary(page()));
            location.setText(choice+"  ⌄");
            location.setContentDescription(I18n.t("分词键，")+choice);
        } };
        if (tab==SCHEME) bindScheme(update); else update.run();
        row.addView(location);
        card.addView(row);
    }

    private void drawFill(LinearLayout card,final List<String> keys) {
        LinearLayout row=line();
        row.addView(ui.label(I18n.t("移除后填满空位"),14,ui.text,true),new LinearLayout.LayoutParams(0,-2,1));
        android.widget.Switch toggle=new android.widget.Switch(this);
        toggle.setTag("layout.closeGaps");
        toggle.setContentDescription(I18n.t("移除后填满空位"));
        toggle.setChecked(closeGaps);
        toggle.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton view,boolean on) { closeGaps=on; }
        });
        row.addView(toggle,new LinearLayout.LayoutParams(-2,ui.px(44)));
        card.addView(row);
        LinearLayout actions=line();
        String[] names={"横向填满","纵向填满","填满键盘"};
        for (int i=0;i<names.length;i++) {
            final KeyboardLayout next=KeyboardFill.fill(page(),i==2?new ArrayList<>(page().cells.keySet()):keys,i!=1,i!=0);
            TextView fill=button(I18n.t(names[i]),2,new View.OnClickListener() {
                public void onClick(View v) { commitEdit(next); }
            });
            fill.setTag("layout.fill."+i);
            fill.setPadding(ui.px(3),0,ui.px(3),0);
            ui.fitLines(fill,10,14,2);
            boolean enabled=next!=null && !next.cells.equals(page().cells);
            fill.setEnabled(enabled);
            fill.setAlpha(enabled?1:.45f);
            actions.addView(fill,new LinearLayout.LayoutParams(0,-2,1));
        }
        card.addView(actions);
    }

    private final PreludeUi.OnPick previewTool=new PreludeUi.OnPick() {
        public void pick(int id) {
            if (tab!=TOOLS || !page().tools.has(id)) return;
            selectedTool=id;
            updateEditor();
            if (compact && (inspector==null || !inspector.isShowing())) showInspector();
        }
    };

    private void editTools(KeyboardTools tools,int selected) {
        KeyboardLayout next=new KeyboardLayout(page());
        next.tools=tools;
        selectedTool=selected;
        commitEdit(next);
    }

    private void drawTools(LinearLayout card) {
        final KeyboardTools tools=page().tools;
        final int id=selectedTool;
        final int position=tools.index(id);
        LinearLayout header=line();
        TextView add=button(I18n.t("添加工具"),2,new View.OnClickListener() { public void onClick(View v) {
            List<String> titles=new ArrayList<>();
            List<Integer> ids=new ArrayList<>();
            for (int i=0;i<KeyboardTools.IDS.length;i++) if (!tools.has(i) && (i!=KeyboardTools.SPLIT || page().splitCapable())) {
                titles.add(I18n.t(KeyboardTools.TITLES[i]));
                ids.add(i);
            }
            if (ids.isEmpty()) return;
            ui.choice(I18n.t("添加工具"),titles.toArray(new String[0]),-1,new PreludeUi.OnPick() {
                public void pick(int i) {
                    int added=ids.get(i);
                    editTools(tools.add(added),added);
                }
            }).show();
        }});
        add.setTag("tools.add");
        ui.fitLines(add,11,14,2);
        add.setCompoundDrawables(ui.glyph(R.drawable.ic_layout_add,ui.accent,20),null,null,null);
        add.setCompoundDrawablePadding(ui.px(5));
        add.setEnabled(tools.size()<KeyboardTools.IDS.length-(page().splitCapable()?0:1));
        if (!add.isEnabled()) add.setAlpha(.4f);
        header.addView(add,new LinearLayout.LayoutParams(0,-2,1));
        drawHistory(header);
        card.addView(header);

        if (position>=0) {
            final android.widget.HorizontalScrollView strip=new android.widget.HorizontalScrollView(this);
            strip.setHorizontalScrollBarEnabled(false);
            strip.setHorizontalFadingEdgeEnabled(true);
            strip.setFadingEdgeLength(ui.px(12));
            LinearLayout chips=line();
            for (int i=0;i<tools.size();i++) {
                final int key=tools.id(i), to=i;
                final TextView chip=button(I18n.t(KeyboardTools.TITLES[key]),key==id?1:0,new View.OnClickListener() {
                    public void onClick(View v) { previewTool.pick(key); }
                });
                chip.setTag("tools.slot."+KeyboardTools.IDS[key]);
                chip.setSelected(key==id);
                chip.setOnLongClickListener(new View.OnLongClickListener() {
                    public boolean onLongClick(View v) { return v.startDragAndDrop(
                            android.content.ClipData.newPlainText("",""),new View.DragShadowBuilder(v),v,0); }
                });
                chip.setOnDragListener(new View.OnDragListener() {
                    public boolean onDrag(View target,android.view.DragEvent event) {
                    if (!(event.getLocalState() instanceof View)) return false;
                    View source=(View)event.getLocalState();
                    if (source.getParent()!=chips) return false;
                    switch (event.getAction()) {
                        case android.view.DragEvent.ACTION_DRAG_ENTERED: target.setAlpha(.55f); break;
                        case android.view.DragEvent.ACTION_DRAG_EXITED:
                        case android.view.DragEvent.ACTION_DRAG_ENDED: target.setAlpha(1); break;
                        case android.view.DragEvent.ACTION_DROP:
                            int from=chips.indexOfChild(source);
                            if (from<0 || from>=tools.size()) return false;
                            int moving=tools.id(from);
                            editTools(tools.move(moving,to),moving);
                            break;
                    }
                    return true;
                }});
                LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,ui.px(42));
                lp.setMargins(ui.px(2),ui.px(4),ui.px(2),ui.px(4));
                chips.addView(chip,lp);
                if (key==id) strip.post(new Runnable() {
                    public void run() { strip.scrollTo(Math.max(0,chip.getLeft()-(strip.getWidth()-chip.getWidth())/2),0); }
                });
            }
            strip.addView(chips);
            card.addView(strip);
            LinearLayout row=line();
            for (int dir:new int[]{-1,1}) {
                int to=position+dir;
                ImageView move=action(dir<0?R.drawable.ic_back:R.drawable.ic_next,I18n.t(dir<0?"左移":"右移"),
                        new View.OnClickListener() { public void onClick(View v) { editTools(tools.move(id,to),id); } });
                move.setTag(dir<0?"tools.left":"tools.right");
                move.setEnabled(to>=0 && to<tools.size());
                if (!move.isEnabled()) move.setAlpha(.35f);
                row.addView(move);
                if (dir<0) {
                    TextView name=ui.label(I18n.t(KeyboardTools.TITLES[id]),15,ui.text,true);
                    ui.fitLines(name,11,15,2);
                    name.setGravity(Gravity.CENTER);
                    row.addView(name,new LinearLayout.LayoutParams(0,-2,1));
                }
            }
            ImageView remove=action(R.drawable.ic_delete,I18n.t("移除选中项"),new View.OnClickListener() { public void onClick(View v) {
                KeyboardTools out=tools.remove(id);
                editTools(out,out.size()==0 ? -1 : out.id(Math.min(position,out.size()-1)));
            }});
            remove.setTag("tools.remove");
            row.addView(remove);
            card.addView(row);
            LinearLayout widths=line();
            widths.addView(ui.label(I18n.t("相对宽度"),14,ui.text,true));
            TextView percent=ui.label(tools.weight(id)+"%",14,ui.accent,true);
            percent.setMinWidth((int)Math.ceil(percent.getPaint().measureText("250%")));
            percent.setGravity(Gravity.END);
            SeekBar slider=seek(I18n.t("相对宽度"),KeyboardTools.MAX-KeyboardTools.MIN,tools.weight(id)-KeyboardTools.MIN);
            slider.setTag("tools.width");
            slider.setEnabled(tools.size()>1);
            slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                boolean touching;
                public void onStartTrackingTouch(SeekBar view) { touching=true; }
                public void onProgressChanged(SeekBar view,int progress,boolean user) {
                    if (!user) return;
                    int weight=progress+KeyboardTools.MIN;
                    percent.setText(weight+"%");
                    KeyboardLayout sample=new KeyboardLayout(page());
                    sample.tools=tools.resize(id,weight);
                    trial.keys.showDraft(sample);
                    trial.keys.previewTools(previewTool,id);
                    if (!touching) editTools(sample.tools,id);
                }
                public void onStopTrackingTouch(SeekBar view) {
                    touching=false;
                    editTools(tools.resize(id,view.getProgress()+KeyboardTools.MIN),id);
                }
            });
            widths.addView(slider,new LinearLayout.LayoutParams(0,ui.px(48),1));
            widths.addView(percent);
            card.addView(widths);
        }
        resetRow(I18n.t("仅调整")+I18n.t(page().name()),I18n.t("恢复默认"),new View.OnClickListener() {
            public void onClick(View v) { editTools(page().defaultTools(),0); }
        });
        setRestoreEnabled(!page().defaultToolbar());
        if (page().problem()!=null) tip(I18n.status(page().problem()));
        tip(I18n.t("点按预览选中工具。长按名称拖动排序，也可用左右箭头移动。窄屏点省略号翻页。"));
    }


    private void drawLayout(LinearLayout card) {
        LinearLayout top = line();
        top.setPadding(0, ui.px(4), 0, ui.px(5));
        top.addView(choices(new String[]{I18n.t("按键"), I18n.t("模块"), I18n.t("多选")}, multiple ? 2 : modules ? 1 : 0, new PreludeUi.OnPick() {
            public void pick(int index) { changeSelectionMode(index); }
        }), new LinearLayout.LayoutParams(0, -2, 1));
        TextView reset = button(I18n.t("重置"), 0, new View.OnClickListener() {
            public void onClick(View v) {
                KeyboardLayout next = new KeyboardLayout(page());
                next.presetCells(KeyboardLayout.UNIFIED);
                commitEdit(next);
            }
        });
        reset.setContentDescription(I18n.t("重置布局"));
        reset.setTextColor(ui.accent);
        top.addView(reset);
        card.addView(top);
        showBoardHealth(card);
        separatorRow(card);
        List<String> keys = selection();
        if (multiple) card.addView(batchActions(keys.size()));
        KeyboardLayout.Box box = KeyboardEdit.bounds(page(), keys);
        if (box != null) {
            card.addView(cellSlider(keys, box, true));
            card.addView(cellSlider(keys, box, false));
        }
        drawFill(card,keys);
        String warning = I18n.status(page().problem());
        if (warning != null) {
            LinearLayout row = line();
            row.setPadding(ui.px(5), ui.px(6), 0, 0);
            row.addView(ui.label(warning, 14, ui.danger, true), new LinearLayout.LayoutParams(0, -2, 1));
            row.addView(button(I18n.t("补回"), 2, new View.OnClickListener() {
                public void onClick(View v) { addKeys(page().missing()); }
            }));
            controls.addView(row);
        } else if (testing) tip(I18n.t("正在试打") + I18n.t(page().name()) + I18n.t("，点右上角的“编辑”继续调整。"));
        else if (multiple) tip(I18n.t("点按可多选，从未选中的键滑过可连续选择。拖动已选键一起移动，滑块统一每个键的尺寸。"));
        else tip(I18n.t("拖动按键可移动或交换，拖圆点缩放。尺寸变化由所在行列的其他键共同分担。"));
    }

    private LinearLayout cellSlider(final List<String> keys, final KeyboardLayout.Box box, final boolean horizontal) {
        final KeyboardLayout original = page();
        final boolean each = multiple;
        final float scale = horizontal ? (widthDp * Math.max(minimumWidth, size.width) / 100f -
                KeyboardSize.PAD * 2) / KeyboardLayout.WIDTH : size.row / (float) KeyboardLayout.ROW;
        int initial = horizontal ? box.w : box.h;
        int min = 1, upper;
        boolean mixed = false;
        if (each) {
            min = KeyboardEdit.commonMin(keys, !horizontal);
            upper = KeyboardEdit.sizeLimit(original, keys, !horizontal);
            initial = KeyboardEdit.clamp(KeyboardEdit.average(original, keys, !horizontal), min, Math.max(min, upper));
            for (String id : keys) {
                KeyboardLayout.Box b = original.cells.get(id);
                if (Math.round((horizontal ? b.w : b.h) * scale) != Math.round(initial * scale)) mixed = true;
            }
        } else {
            for (String key : keys) {
                KeyboardLayout.Box b = original.cells.get(key);
                int child = horizontal ? b.w : b.h;
                int minChild = horizontal ? KeyboardLayout.minW(key) : KeyboardLayout.minH(key);
                min = Math.max(min, (minChild * initial + child - 1) / child);
            }
            int limit = horizontal ? KeyboardLayout.WIDTH : original.height();
            KeyboardLayout.Box largest = KeyboardEdit.bounds(KeyboardEdit.resizeToFit(original, keys,
                    horizontal ? limit : box.w, horizontal ? box.h : limit), keys);
            upper = horizontal ? largest.w : largest.h;
        }
        final int lower = Math.min(initial, min);
        final LinearLayout row = line();
        final String name = each ? horizontal ? I18n.t("键宽") : I18n.t("键高")
                : horizontal ? I18n.t("触区宽") : I18n.t("触区高");
        row.addView(ui.label(name, 15, ui.text, true));
        String sizeText = upper < lower ? I18n.t("不可统一") : mixed ? I18n.t("混合") : Math.round(initial * scale) + " dp";
        final TextView value = ui.label(sizeText, 14, upper < lower ? ui.dim : ui.accent, true);
        value.setGravity(Gravity.END);
        value.setMinWidth((int) Math.ceil(value.getPaint().measureText("100 dp")));
        SeekBar bar = seek(name, Math.max(0, upper - lower), initial - lower);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            KeyboardLayout pending;
            boolean touching;
            public void onStartTrackingTouch(SeekBar bar) { touching = true; }
            public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                if (!user) return;
                int n = lower + progress;
                pending = each ? KeyboardEdit.sizeEach(original, keys, n, !horizontal)
                        : KeyboardEdit.resize(original, keys, horizontal ? n : box.w, horizontal ? box.h : n);
                if (pending == null) return;
                value.setText(Math.round(n * scale) + " dp");
                trial.show(pending);
                updateBoardHealth(pending);
                if (editing()) canvas.bind(pending, current.selection, modules, false, each ? keys : null);
                if (!touching) commitEdit(pending);
            }
            public void onStopTrackingTouch(SeekBar bar) {
                touching = false;
                if (pending != null) commitEdit(pending); else refreshDraft();
            }
        });
        row.addView(bar, new LinearLayout.LayoutParams(0, ui.px(48), 1));
        row.addView(value);
        return row;
    }

    private SeekBar seek(String name, int max, int position) {
        SeekBar slider = new SeekBar(this);
        slider.setMax(max);
        slider.setProgress(position);
        slider.setEnabled(max > 0);
        slider.setProgressTintList(ColorStateList.valueOf(ui.accent));
        slider.setProgressBackgroundTintList(ColorStateList.valueOf(PreludeUi.blend(ui.card, ui.accent, .70f)));
        slider.setThumbTintList(ColorStateList.valueOf(ui.accent));
        slider.setContentDescription(name);
        return slider;
    }

    private void applyScheme(final int preset) {
        if (page().preset() == preset) return;
        Runnable apply = new Runnable() { public void run() {
            KeyboardLayout next = new KeyboardLayout(page());
            next.presetCells(preset);
            current.edit(next);
            refreshDraft();
        } };
        if (page().preset() >= 0) apply.run();
        else ui.dialog(I18n.t("替换自定义键位？"), I18n.format("将重排%s的按键并移除额外模块。尺寸、配色和符号映射保持原样，保存前可以撤销。",I18n.t(page().name())), null,
                new PreludeUi.Btn(I18n.t("取消"), 0, null), new PreludeUi.Btn(I18n.t("替换"), 1, apply)).show();
    }

    private void drawHistory(LinearLayout row) {
        for (int i = 0; i < 2; i++) {
            final boolean redo = i == 1;
            ImageView undo = action(redo ? R.drawable.ic_layout_redo : R.drawable.ic_layout_undo,
                    redo ? I18n.t("重做") : I18n.t("撤销"), new View.OnClickListener() {
                public void onClick(View v) {
                    current.step(redo);
                    refreshDraft();
                }
            });
            Runnable update = new Runnable() { public void run() {
                boolean enabled = !(redo ? current.redo : current.undo).isEmpty();
                undo.setEnabled(enabled);
                undo.setAlpha(enabled ? 1 : .35f);
            } };
            if (tab == SCHEME) bindScheme(update); else update.run();
            undo.setTag(redo?"layout.redo":"layout.undo");
            row.addView(undo);
        }
    }

    private void drawSchemeBar() {
        schemeBindings.clear();
        schemeBar.removeAllViews();
        activePreset = page().preset();
        for (int i = 0; i < KeyboardLayout.PRESETS.length; i++) {
            LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(0, ui.px(48), 1);
            slot.leftMargin = ui.px(4);
            schemeBar.addView(schemeTile(i, true), slot);
        }
        drawHistory(schemeBar);
    }

    private View schemeTile(final int preset, boolean strip) {
        LinearLayout tile = column();
        tile.setGravity(Gravity.CENTER);
        if (!strip) tile.setPadding(ui.px(9), ui.px(9), ui.px(9), ui.px(9));
        LinearLayout title = line();
        String caption = I18n.t(KeyboardLayout.PRESETS[preset]);
        if (strip || shortScheme) {
            if (preset == KeyboardLayout.BAIDU_KEYS) caption = I18n.t("百度");
            if (preset == KeyboardLayout.WECHAT_KEYS) caption = I18n.t("微信");
        }
        TextView name = ui.label(caption, strip ? 13 : 15, ui.text, true);
        name.setSingleLine(true);
        ui.fit(name,strip ? 9 : 10,strip ? 13 : 15);
        name.setGravity(strip ? Gravity.CENTER : Gravity.START);
        title.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView tick = ui.icon(R.drawable.ic_ok, ui.accent, strip ? 15 : 19);
        title.addView(tick);
        if (strip) title.setGravity(Gravity.CENTER);
        tile.addView(title);
        if (!strip) tile.addView(KeyboardKeyPreview.bottom(ui,page(),preset));
        tile.setContentDescription(I18n.t(KeyboardLayout.PRESETS[preset]) + " · " + I18n.t("布局"));
        bindScheme(new Runnable() { public void run() {
            boolean selected = preset == activePreset;
            tile.setSelected(selected);
            tile.setBackground(ui.ripple(ui.round(selected ? ui.tonal : ui.surface, 16)));
            boolean showTick=selected && (!strip || name.getText().length()<=5);
            tick.setVisibility(showTick ? View.VISIBLE : strip ? View.GONE : View.INVISIBLE);
            name.setTextColor(selected ? ui.onTonal : ui.text);
        } });
        tile.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { applyScheme(preset); }
        });
        return tile;
    }

    // 小屏放大字体后，卡片下方容不下整行说明。改用试打框提示，避免只露出半行。
    private boolean shortSchemeTip() {
        return !compact && heightDp < (shortScheme ? 670 : 610);
    }

    private void drawSchemes(LinearLayout card) {
        LinearLayout header = line();
        activePreset = page().preset();
        header.addView(ui.label(shortScheme ? I18n.t("键位") : I18n.t("键位预设"), 15, ui.text, true),
                new LinearLayout.LayoutParams(0, -2, 1));
        int width=Math.min(100, Math.max(78,getResources().getConfiguration().screenWidthDp-236));
        header.addView(schemeTile(KeyboardLayout.UNIFIED,true),new LinearLayout.LayoutParams(ui.px(width),ui.px(40)));
        LinearLayout.LayoutParams classic=new LinearLayout.LayoutParams(ui.px(60),ui.px(40));
        classic.leftMargin=ui.px(4);
        header.addView(schemeTile(KeyboardLayout.STOCK,true),classic);
        drawHistory(header);
        card.addView(header);
        for (int i = 1; i < KeyboardLayout.UNIFIED; i += 2) {
            LinearLayout row = line();
            row.setPadding(0, ui.px(8), 0, 0);
            for (int j = 0; j < 2; j++) {
                LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(0, -2, 1);
                slot.setMargins(j == 1 ? ui.px(4) : 0, 0, j == 0 ? ui.px(4) : 0, 0);
                row.addView(schemeTile(i + j, false), slot);
            }
            card.addView(row);
        }
        separatorRow(card);
        if (!shortSchemeTip()) tip(SeparatorKey.supported(page().mode)
                ? I18n.t("分词键可在布局中拖动。切换键位会保留配色、尺寸和符号映射。")
                : I18n.t("只换键位，保留配色、尺寸和符号映射。"));
    }

    private void drawSymbols(LinearLayout card) {
        LinearLayout row = line();
        row.setMinimumHeight(ui.px(52));
        row.addView(ui.label(I18n.t("符号预设"), 15, ui.text, true), new LinearLayout.LayoutParams(0, -2, 1));
        KeyboardSymbols map = page().symbols;
        TextView preset = button(I18n.t(KeyboardSymbols.NAMES[map.preset()]) + (map.customized() ? I18n.t(" · 已改") : ""), 2,
                new View.OnClickListener() {
                    public void onClick(View v) {
                        KeyboardSymbolPicker.presets(ui, page(), new PreludeUi.OnPick() {
                            public void pick(int index) {
                                KeyboardLayout edited = new KeyboardLayout(page());
                                edited.symbols.apply(index);
                                commitEdit(edited);
                            }
                        });
                    }
                });
        drop(preset, ui.accent);
        row.addView(preset);
        card.addView(row);
        TextView subtitle = ui.label(I18n.t("批量启用手势 · ") + I18n.t(page().name()), 13, ui.dim, true);
        subtitle.setPadding(0, ui.px(6), 0, ui.px(7));
        card.addView(subtitle);
        card.addView(choices(KeyboardSymbols.BATCH, map.gestures(), new PreludeUi.OnPick() {
            public void pick(int index) {
                KeyboardLayout next = new KeyboardLayout(page());
                next.symbols.gestures(index);
                commitEdit(next);
            }
        }));
        if (testing) {
            tip(I18n.t("在下方试用符号手势，点“编辑”调整单个按键。"));
            return;
        }
        final String id = current.selection;
        if (id == null) { tip(I18n.t("先在布局中添加字母、数字或快捷符号键。")); return; }
        TextView title = ui.label(selectionName() + I18n.t("  ·  符号映射"), 14, ui.dim, true);
        title.setPadding(0, ui.px(12), 0, ui.px(8));
        card.addView(title);
        LinearLayout slots = line();
        for (int g = 0; g <= KeyboardSymbols.UP; g++) {
            if (!map.supports(id, g)) continue;
            final int gesture = g;
            String symbol = map.get(id, gesture);
            LinearLayout cell = column();
            cell.setGravity(Gravity.CENTER);
            cell.setPadding(0, ui.px(9), 0, ui.px(9));
            cell.setBackground(ui.ripple(ui.round(ui.dark ? ui.field : ui.surface, 16)));
            TextView gestureName = ui.label(I18n.t(KeyboardSymbols.GESTURES[gesture]), 13, ui.dim, false);
            gestureName.setGravity(Gravity.CENTER);
            cell.addView(gestureName);
            TextView label = ui.label(symbol.isEmpty() ? I18n.t("关闭") : symbol, symbol.isEmpty() ? 14 : 23, ui.accent, true);
            label.setMinHeight(ui.px(34));
            label.setGravity(Gravity.CENTER);
            cell.addView(label);
            if (!map.enabled(gesture)) {
                cell.setAlpha(.56f);
                gestureName.setText(I18n.t(KeyboardSymbols.GESTURES[gesture]) + I18n.t(" · 停用"));
            }
            cell.setContentDescription(selectionName() + " · " + I18n.t(KeyboardSymbols.GESTURES[gesture]) +
                    I18n.t("符号，") + (symbol.isEmpty() ? I18n.t("已关闭") : symbol));
            cell.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    new KeyboardSymbolPicker(ui, page(), id, gesture, KeyboardSizeActivity.this).show();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            if (slots.getChildCount() > 0) lp.leftMargin = ui.px(8);
            slots.addView(cell, lp);
        }
        card.addView(slots);
        tip(map.gestures() != KeyboardSymbols.BOTH ? I18n.t("停用手势会保留映射，轻点和功能键不受影响。") :
                I18n.t("先选按键，再点符号修改。↑ 表示上滑。"));
    }

    private LinearLayout.LayoutParams contentWidth(int w) {
        return new LinearLayout.LayoutParams(w > 640 ? ui.px(640) : -1, -2);
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private LinearLayout line() {
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        return line;
    }

    private ImageView action(int icon, String label, View.OnClickListener onClick) {
        ImageView v = ui.icon(icon, ui.dim, 22);
        int pad = ui.px(13);
        v.setPadding(pad, pad, pad, pad);
        v.setLayoutParams(new LinearLayout.LayoutParams(ui.px(48), ui.px(48)));
        v.setContentDescription(label);
        v.setBackground(ui.ripple(null));
        v.setOnClickListener(onClick);
        return v;
    }


    private LinearLayout field(TextView output) {
        LinearLayout shell = line();
        if (compact) shell.setPadding(ui.px(8), 0, ui.px(8), 0);
        else shell.setPadding(ui.px(16), ui.px(dense ? 3 : 6), ui.px(16), ui.px(dense ? 5 : 10));
        LinearLayout field = line();
        field.setBackground(ui.round(ui.field, 20));
        output.setSingleLine(true);
        output.setEllipsize(null);
        output.setSaveEnabled(false);
        output.setHintTextColor(ui.dim);
        output.setGravity(Gravity.CENTER_VERTICAL);
        output.setPadding(ui.px(16), ui.px(8), 0, ui.px(8));
        output.setMinHeight(ui.px(48));
        field.addView(output, new LinearLayout.LayoutParams(0, -2, 1));
        field.addView(action(R.drawable.ic_close, I18n.t("清空试打内容"), new View.OnClickListener() {
            public void onClick(View v) { trial.clear(); }
        }));
        shell.addView(field, new LinearLayout.LayoutParams(-1, -2));
        return shell;
    }

    private LinearLayout choices(String[] names, int selected, final PreludeUi.OnPick listener) {
        LinearLayout options = line();
        options.setBackground(ui.round(ui.field, 22));
        int p = ui.px(3);
        options.setPadding(p, p, p, p);
        for (int i = 0; i < names.length; i++) {
            final int index = i;
            TextView option = ui.label(I18n.t(names[i]), 14, ui.dim, true);
            if (names==KeyboardSymbols.BATCH && (widthDp<360 || getResources().getConfiguration().fontScale>1.18f)) {
                option.setContentDescription(I18n.t(names[i]));
                option.setText(ui.gesture(i));
            }
            ui.fitLines(option,10,14,names==TABS ? 1 : 2);
            option.setGravity(Gravity.CENTER);
            option.setMinHeight(ui.px(38));
            option.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { listener.pick(index); }
            });
            // Short labels stay balanced, longer translations get enough
            // width to avoid breaking a single tab name in the middle of a word.
            int minimum=0;
            float weight=1;
            if (names==TABS) {
                float em=option.getPaint().measureText(option.getText().toString())/option.getTextSize();
                weight=Math.max(3.1f,em+.72f);
                minimum=Math.max(ui.px(44),(int)Math.ceil(em*(option.getAutoSizeMinTextSize()+ui.px(1)))+ui.px(10));
                option.setPadding(ui.px(3),0,ui.px(3),0);
            }
            options.addView(option, new LinearLayout.LayoutParams(minimum, -2, weight));
        }
        choose(options, selected);
        return options;
    }

    private void choose(LinearLayout group, int index) {
        for (int i = 0; i < group.getChildCount(); i++) {
            TextView option = (TextView) group.getChildAt(i);
            boolean selected = i == index;
            option.setSelected(selected);
            option.setTextColor(selected ? ui.accent : ui.dim);
            option.setBackground(ui.ripple(selected ? ui.round(ui.surface, 20) : null));
            if (selected && group==tabs) option.post(new Runnable() {
                public void run() {
                    if (option.isSelected() && option.isShown())
                        option.requestRectangleOnScreen(new android.graphics.Rect(0,0,option.getWidth(),option.getHeight()),true);
                }
            });
        }
    }


    private LinearLayout alignmentChoices() {
        return choices(POSITIONS, size.align, new PreludeUi.OnPick() {
            public void pick(int align) {
                size = new KeyboardSize(size.row, size.width, size.bottom, align);
                choose(alignment, align);
                refreshSize();
            }
        });
    }

    private LinearLayout slider(final int item) {
        final String name = I18n.t(ITEMS[item]);
        final int min = item == ROW ? KeyboardSize.MIN_ROW : item == WIDTH ? minimumWidth : 0;
        int max = item == ROW ? KeyboardSize.MAX_ROW : item == WIDTH ? 100 : KeyboardSize.MAX_BOTTOM;
        int value = item == ROW ? size.row : item == WIDTH ? Math.max(size.width, minimumWidth) : size.bottom;
        LinearLayout block = line();
        block.setMinimumHeight(ui.px(dense ? 48 : 56));
        block.addView(ui.label(name, 15, ui.text, true));
        final TextView number = ui.label("", 14, ui.accent, true);
        number.setGravity(Gravity.END);
        number.setFontFeatureSettings("tnum");
        number.setMinWidth((int) Math.ceil(number.getPaint().measureText("100 dp")));
        final String unit = item == WIDTH ? "%" : " dp";
        number.setText(value + unit);
        SeekBar slider = seek(name + " " + value + unit, max - min, value - min);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar bar) { }
            public void onStopTrackingTouch(SeekBar bar) { }
            public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                int v = progress + min;
                number.setText(v + unit);
                bar.setContentDescription(name + " " + v + unit);
                size = new KeyboardSize(item == ROW ? v : size.row, item == WIDTH ? v : size.width,
                        item == BOTTOM ? v : size.bottom, size.align);
                refreshSize();
            }
        });
        block.addView(slider, new LinearLayout.LayoutParams(0, ui.px(48), 1));
        block.addView(number);
        return block;
    }

    private void refreshSize() {
        page().size = size;
        trial.dock.setSize(size);
        updateBoardHealth(page());
        boolean movable = Math.max(minimumWidth, size.width) < 100;
        if (alignment != null) {
            alignment.setAlpha(movable ? 1 : .46f);
            for (int i = 0; i < alignment.getChildCount(); i++) alignment.getChildAt(i).setEnabled(movable);
        }
        if (restore != null) setRestoreEnabled(!size.isDefault() || size.align != KeyboardSize.CENTER);
    }

    private void setRestoreEnabled(boolean enabled) {
        restore.setEnabled(enabled);
        restore.setTextColor(enabled ? ui.accent : ui.dim);
        restore.setAlpha(enabled ? 1 : .58f);
    }

    @Override protected void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        if (current == null) return;
        b.putString("mode", page().mode);
        b.putInt("tab", tab);
        b.putBoolean("modules", modules);
        b.putBoolean("multiple", multiple);
        b.putBoolean("testing", testing);
        b.putInt("tool",selectedTool);
        b.putBoolean("closeGaps",closeGaps);
        b.putBoolean("library",libraryOpen);
        b.putString("section",palette.section());
        for (String key : drafts.modes) {
            KeyboardDrafts.Draft draft = drafts.get(key);
            b.putString(key, draft.page.encode());
            b.putString(key + ".key", draft.selection);
            b.putStringArray(key + ".batch", draft.batch.toArray(new String[0]));
            b.putStringArray(key + ".undo", draft.undo.toArray(new String[0]));
            b.putStringArray(key + ".redo", draft.redo.toArray(new String[0]));
        }
    }

    @Override protected void onDestroy() {
        if (palette!=null) palette.cancel();
        if (trial != null) trial.close();
        super.onDestroy();
    }
}
