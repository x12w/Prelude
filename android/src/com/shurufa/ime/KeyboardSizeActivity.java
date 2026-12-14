package com.shurufa.ime;

import android.app.Activity;
import android.app.Dialog;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.os.Bundle;
import android.text.TextUtils;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 外观页的键盘编辑器。输入法只读取已经验证并保存的布局。 */
public final class KeyboardSizeActivity extends Activity implements KeyboardTrial.Host, KeyboardCanvas.Host {
    static final String OPEN_SCHEMES = "keyboard_schemes";
    private static final int SCHEME = 0, SIZE = 1, LAYOUT = 2, SYMBOL = 3, STYLE = 4;
    private static final String[] TABS = {"方案", "尺寸", "布局", "符号", "样式"};
    private static final String[] SCOPES = {"整套方案", "只改符号", "只改样式"};
    private static final String[] SHORT_SCOPES = {"整套", "符号", "样式"};
    private static final String[] POSITIONS = {"靠左", "居中", "靠右"};
    private static final String[] ITEMS = {"按键行高", "键盘宽度", "底部留白"};
    private static final int ROW = 0, WIDTH = 1, BOTTOM = 2;
    private PreludeUi ui;
    private SharedPreferences prefs;
    private KeyboardDrafts drafts;
    private KeyboardDrafts.Draft current;
    private KeyboardSize size;
    private Skin.Profile profile;
    private KeyboardTrial trial;
    private KeyboardCanvas canvas;
    private HandOverlay paper;
    private LinearLayout header, tabs, controls, alignment, editBar, field, schemeBar;
    private ScrollView scroll;
    private TextView restore, output;
    private int tab, scope, minimumWidth, widthDp, heightDp;
    private boolean compact, dense, testing, modules, multiple, inline, shortScheme;
    private View spacer;
    private Dialog inspector;
    // 套用、切换范围和撤销时复用同一组触控目标，保留滚动位置和无障碍焦点。
    private final ArrayList<Runnable> schemeBindings = new ArrayList<>();

    private KeyboardLayout page() { return current.page; }
    private boolean editTab() { return tab == LAYOUT || tab == SYMBOL; }
    private boolean editing() { return editTab() && !testing; }

    @Override protected void onCreate(Bundle saved) {
        ui = new PreludeUi(this);
        setTheme(ui.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(saved);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        drafts = new KeyboardDrafts(prefs);
        String mode = prefs.getString("mode", "qwerty");
        String id = Skin.activeId(this);
        tab = getIntent().getBooleanExtra(OPEN_SCHEMES, false) ? SCHEME : SIZE;
        if (saved != null) {
            mode = saved.getString("mode", mode);
            tab = saved.getInt("tab");
            scope = saved.getInt("scope");
            testing = saved.getBoolean("testing");
            modules = saved.getBoolean("modules");
            multiple = saved.getBoolean("multiple");
            id = saved.getString("profile", id);
            for (String key : KeyboardLayout.MODES) {
                KeyboardDrafts.Draft d = drafts.get(key);
                KeyboardLayout page = KeyboardLayout.decode(key, saved.getString(key), true);
                if (page != null) d.page = page;
                d.selection = saved.getString(key + ".key");
                String[] batch = saved.getStringArray(key + ".batch");
                if (batch != null) Collections.addAll(d.batch, batch);
                String[] undo = saved.getStringArray(key + ".undo"), redo = saved.getStringArray(key + ".redo");
                if (undo != null) Collections.addAll(d.undo, undo);
                if (redo != null) Collections.addAll(d.redo, redo);
            }
        }
        current = drafts.get(mode);
        profile = Skin.get(this, id);
        if (profile == null) profile = Skin.get(this, Skin.DEFAULT);
        readWindow(getResources().getConfiguration());
        setupEditor();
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
            output = ui.label("", 17, ui.text, false);
            trial = new KeyboardTrial(ui, output, this, profile);
            canvas = new KeyboardCanvas(trial.keys, ui, this);
            useProfile(profile, false);
        }
        header = line();
        header.setPadding(ui.px(3), ui.px(compact ? 1 : 5), ui.px(12), ui.px(compact ? 1 : 5));
        page.addView(header, contentWidth(widthDp));
        schemeBar = line();
        schemeBar.setPadding(ui.px(8), 0, ui.px(8), ui.px(4));
        page.addView(schemeBar, new LinearLayout.LayoutParams(-1, -2));
        field = field(output);
        if (!inline) {
            tabs = choices(TABS, tab, new PreludeUi.OnPick() {
                public void pick(int index) { changeTab(index); }
            });
            LinearLayout tabBar = line();
            tabBar.setPadding(ui.px(16), 0, ui.px(16), ui.px(4));
            tabBar.addView(tabs, new LinearLayout.LayoutParams(0, -2, 1));
            if (compact) tabBar.addView(adjustButton());
            page.addView(tabBar, contentWidth(widthDp));
        }
        scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(ui.px(10));
        controls = column();
        controls.setPadding(ui.px(16), ui.px(dense ? 4 : 8), ui.px(16), ui.px(8));
        scroll.addView(controls);
        page.addView(scroll, new LinearLayout.LayoutParams(widthDp > 640 ? ui.px(640) : -1, 0, 1));
        paper = new HandOverlay(this, trial.keys);
        paper.setHint("在此区域试写");
        paper.setBackground(ui.round(ui.card, 22));
        trial.keys.setInkListener(new Runnable() { public void run() { paper.invalidate(); } });
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(widthDp > 640 ? ui.px(608) : -1, 0, .65f);
        p.setMargins(ui.px(16), ui.px(4), ui.px(16), ui.px(4));
        page.addView(paper, p);
        spacer = new View(this);
        page.addView(spacer, new LinearLayout.LayoutParams(-1, 0, 1));
        if (!inline) page.addView(field, contentWidth(widthDp));
        FrameLayout keyboard = new FrameLayout(this);
        keyboard.addView(trial.dock, new FrameLayout.LayoutParams(-1, -2));
        editBar = line();
        editBar.setPadding(ui.px(10), 0, ui.px(6), 0);
        keyboard.addView(editBar, new FrameLayout.LayoutParams(-1, ui.px(KeyboardSize.BAR)));
        page.addView(keyboard, new LinearLayout.LayoutParams(-1, -2));
        setContentView(page);
        render();
    }

    private void changeTab(int index) {
        tab = index;
        testing = false;
        render();
    }

    public void chooseKeyboard() {
        ui.choice("编辑键盘", KeyboardLayout.NAMES, KeyboardLayout.index(page().mode), new PreludeUi.OnPick() {
            public void pick(int index) { switchKeyboard(KeyboardLayout.MODES[index]); }
        }).show();
    }

    public void switchKeyboard(String mode) {
        current = drafts.get(mode);
        render();
    }

    public void hint(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }

    private void save() {
        KeyboardDrafts.Draft invalid = drafts.invalid();
        if (invalid != null) {
            current = invalid;
            changeTab(LAYOUT);
            ui.dialog(page().name() + "还不能保存", page().problem() + "。请先补回必需按键。", null,
                    new PreludeUi.Btn("继续编辑", 0, null),
                    new PreludeUi.Btn("补回按键", 1, new Runnable() {
                        public void run() { addKeys(page().missing()); }
                    })).show();
            return;
        }
        SharedPreferences.Editor editor = prefs.edit();
        for (String key : KeyboardLayout.MODES) {
            KeyboardDrafts.Draft draft = drafts.get(key);
            if (draft.dirty()) editor.putString(KeyboardLayout.key(key), draft.page.encode());
        }
        editor.apply();
        if (!profile.id.equals(Skin.activeId(this))) Skin.activate(this, profile.id);
        setResult(RESULT_OK);
        finish();
    }

    @Override public void onBackPressed() {
        if (testing) { testing = false; render(); return; }
        if (!drafts.dirty() && profile.id.equals(Skin.activeId(this))) { finish(); return; }
        ui.dialog("放弃未保存的修改？", "离开后，各键盘的草稿都会丢失。", null,
                new PreludeUi.Btn("继续编辑", 0, null),
                new PreludeUi.Btn("放弃修改", 2, new Runnable() { public void run() { finish(); } })).show();
    }

    private TextView button(String label, int style, View.OnClickListener click) {
        TextView b = ui.pillButton(label, style, click);
        b.setPadding(ui.px(style == 1 ? 15 : 9), 0, ui.px(style == 1 ? 15 : 9), 0);
        b.setSingleLine(true);
        b.setMinHeight(ui.px(40));
        b.setMinWidth(ui.px(46));
        b.setTextSize(14);
        b.setEllipsize(TextUtils.TruncateAt.END);
        return b;
    }

    private void drop(TextView v, int color) {
        v.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_layout_down, color, 17), null);
        v.setCompoundDrawablePadding(ui.px(3));
    }

    private View adjustButton() {
        return action(R.drawable.ic_tune, "调节当前键盘", new View.OnClickListener() {
            public void onClick(View v) { showInspector(); }
        });
    }

    private void drawHeader() {
        header.removeAllViews();
        header.addView(action(R.drawable.ic_back, "返回", new View.OnClickListener() {
            public void onClick(View v) { onBackPressed(); }
        }));
        TextView name = ui.label(page().name(), compact ? 16 : 20, ui.text, true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setGravity(Gravity.CENTER_VERTICAL);
        name.setMinHeight(ui.px(46));
        name.setBackground(ui.ripple(null));
        name.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { chooseKeyboard(); }
        });
        drop(name, ui.dim);
        name.setMaxWidth(ui.px(inline ? 128 : 182));
        FrameLayout title = new FrameLayout(this);
        title.addView(name, new FrameLayout.LayoutParams(-2, -2));
        header.addView(title, inline ? new LinearLayout.LayoutParams(-2, -2) : new LinearLayout.LayoutParams(0, -2, 1));
        if (inline) {
            TextView mode = button(TABS[tab], 2, new View.OnClickListener() {
                public void onClick(View v) {
                    ui.choice("键盘自定义", TABS, tab, new PreludeUi.OnPick() {
                        public void pick(int index) { changeTab(index); }
                    }).show();
                }
            });
            drop(mode, ui.accent);
            header.addView(mode);
            if (tab != SCHEME) header.addView(adjustButton());
            header.addView(editing() ? new View(this) : field, new LinearLayout.LayoutParams(0, editing() ? 0 : -2, 1));
        }
        if (editTab()) {
            TextView test = button(testing ? "编辑" : "试打", 0, new View.OnClickListener() {
                public void onClick(View v) { testing = !testing; render(); }
            });
            test.setTextColor(ui.accent);
            header.addView(test);
        }
        header.addView(button("保存", 1, new View.OnClickListener() {
            public void onClick(View v) { save(); }
        }));
    }

    private void render() {
        schemeBindings.clear();
        if (inspector != null && inspector.isShowing()) inspector.dismiss();
        size = page().size;
        ensureSelection();
        trial.show(page());
        trial.keys.setEditor(editing() ? canvas : null);
        drawHeader();
        boolean writing = !editing() && page().mode.equals("fullhand");
        trial.setHint(compact ? "试打" : tab == SCHEME && shortSchemeTip() ? "试打，保存后生效" : "在下方键盘试打");
        field.setVisibility(editing() ? View.GONE : View.VISIBLE);
        paper.setVisibility(writing ? View.VISIBLE : View.GONE);
        spacer.setVisibility(compact && !writing ? View.VISIBLE : View.GONE);
        editBar.setVisibility(editing() ? View.VISIBLE : View.GONE);
        scroll.setVisibility(compact ? View.GONE : View.VISIBLE);
        boolean strip = inline && tab == SCHEME;
        schemeBar.setVisibility(strip ? View.VISIBLE : View.GONE);
        int reserve = compact ? 52 + (strip ? 52 : inline ? 0 : editing() ? 52 : 100) :
                tab == SCHEME ? Math.min(426, heightDp - 185) :
                editing() && tab == LAYOUT ? 310 : editing() ? 190 : 242;
        trial.dock.setPreviewLimit(ui.px(Math.max(150, heightDp - reserve)));
        if (!inline) choose(tabs, tab);
        updateEditor();
        scroll.scrollTo(0, 0);
    }

    private void showInspector() {
        if (!compact) return;
        // 矮窗口用底部面板调节，键盘仍能在主画面上拖动和试打。
        controls = column();
        drawControls();
        inspector = ui.dialog(TABS[tab] + " · " + page().name(), null, controls,
                new PreludeUi.Btn("完成", 2, null));
        inspector.show();
    }

    private void updateEditor() {
        if (editing()) {
            canvas.bind(page(), current.selection, modules, tab == SYMBOL, tab == LAYOUT && multiple ? selection() : null);
            drawEditBar();
        }
        if (inline && tab == SCHEME) drawSchemeBar();
        else if (!compact || inspector != null && inspector.isShowing()) drawControls();
        trial.keys.invalidate();
    }

    private void ensureSelection() {
        String id = current.selection;
        if (tab == SYMBOL) {
            if (id != null && ((page().cells.containsKey(id) && page().symbols.supports(id, KeyboardSymbols.UP)) ||
                    KeyboardSymbols.rail(id) && page().cells.containsKey(KeyboardLayout.RAIL))) return;
            current.selection = null;
            for (String key : page().cells.keySet()) if (page().symbols.supports(key, KeyboardSymbols.UP)) {
                current.selection = key;
                return;
            }
            if (page().cells.containsKey(KeyboardLayout.RAIL)) current.selection = "R0";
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
            hint(page().label(id) + "是功能键，请选择字母、数字或标点键");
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
        if (next == null) { hint("空间不足，先缩小或移除其他按键"); return; }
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
        for (Runnable update : schemeBindings) update.run();
    }

    private void changeScope(int value) {
        if (scope == value) return;
        scope = value;
        refreshSchemes();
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
        if (tab == LAYOUT && multiple) return current.batch.isEmpty() ? "选择按键" : "已选 " + current.batch.size() + " 键";
        if (id == null) return "选择按键";
        if (tab == LAYOUT && modules) return KeyboardEdit.module(page(), id);
        if (KeyboardSymbols.rail(id)) return page().label(id) + "  " + page().symbols.get(id, KeyboardSymbols.TAP);
        return page().label(id);
    }

    private void drawEditBar() {
        editBar.removeAllViews();
        editBar.setBackgroundColor(ui.keyboard);
        TextView selected = button(selectionName(), 2, new View.OnClickListener() {
            public void onClick(View v) { chooseCell(); }
        });
        drop(selected, ui.accent);
        int space = ui.px(widthDp - 16 - 4 * 48);
        if (tab == LAYOUT && multiple && selected.getPaint().measureText(selectionName()) +
                selected.getCompoundPaddingLeft() + selected.getCompoundPaddingRight() > space) {
            selected.setContentDescription(selectionName());
            selected.setText(current.batch.isEmpty() ? "选择" : current.batch.size() + " 键");
        }
        selected.setMaxWidth(ui.px(170));
        FrameLayout slot = new FrameLayout(this);
        slot.addView(selected, new FrameLayout.LayoutParams(-2, -2));
        editBar.addView(slot, new LinearLayout.LayoutParams(0, -2, 1));
        drawHistory(editBar);
        if (tab == LAYOUT) {
            editBar.addView(action(R.drawable.ic_layout_add, "添加按键或模块", new View.OnClickListener() {
                public void onClick(View v) { addMenu(); }
            }));
            ImageView remove = action(R.drawable.ic_delete, "移除选中项", new View.OnClickListener() {
                public void onClick(View v) { commitEdit(KeyboardEdit.remove(page(), selection())); }
            });
            remove.setEnabled(!selection().isEmpty());
            if (!remove.isEnabled()) remove.setAlpha(.35f);
            editBar.addView(remove);
        } else {
            TextView reset = button("还原此键", 0, new View.OnClickListener() {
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
            String[] options = {"对齐与分布", "选择所在行", "选择所在列", "选择所在模块", "全选", "清空选择", "按名称选择"};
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
            if (tab == SYMBOL && key.equals(KeyboardLayout.RAIL)) {
                for (int i = 0; i < 10; i++) {
                    ids.add("R" + i);
                    names.add("拼音栏  " + (i + 1) + "    " + page().symbols.get("R" + i, KeyboardSymbols.TAP));
                }
            } else if (tab == LAYOUT && modules) {
                String name = KeyboardEdit.module(page(), key);
                if (!names.contains(name)) { ids.add(key); names.add(name); }
            } else if (tab == LAYOUT || page().symbols.supports(key, KeyboardSymbols.HOLD)) {
                ids.add(key);
                names.add((tab == LAYOUT && multiple && current.batch.contains(key) ? "✓  " : "") + page().label(key));
            }
        }
        if (ids.isEmpty()) { addMenu(); return; }
        ui.choice(tab == LAYOUT && modules ? "选择模块" : "选择按键", names.toArray(new String[0]),
                tab == LAYOUT && modules ? names.indexOf(selectionName()) : ids.indexOf(current.selection),
                new PreludeUi.OnPick() { public void pick(int i) { selectCell(ids.get(i)); } }).show();
    }

    private void addKeys(List<String> keys) {
        if (keys.isEmpty()) return;
        KeyboardLayout next = current.restoreOrAdd(keys);
        if (next == null) { hint("空间不足，先缩小或移除其他按键"); return; }
        current.edit(next);
        current.selection = keys.get(0);
        if (multiple) current.selectBatch(keys);
        refreshDraft();
    }

    private void addMenu() {
        final ArrayList<String> names = new ArrayList<>();
        final ArrayList<Runnable> actions = new ArrayList<>();
        final List<String> required = page().missing();
        if (!required.isEmpty()) {
            names.add("补回全部必需键  ·  " + required.size());
            actions.add(new Runnable() { public void run() { addKeys(required); } });
        }
        final ArrayList<String> ids = new ArrayList<>(new KeyboardLayout(page().mode).cells.keySet());
        ids.addAll(Arrays.asList("COMMA", "DOT", "CLEAR", "NUM"));
        for (int i = 1; i <= 10; i++) ids.add("D" + (i % 10));
        for (int i = 1; i <= 8; i++) ids.add("K" + i);
        final ArrayList<String> missing = new ArrayList<>(), labels = new ArrayList<>();
        boolean digit = false, extra = false;
        for (String id : ids) if (page().allowed(id) && !page().cells.containsKey(id) && !missing.contains(id)) {
            missing.add(id);
            labels.add(page().label(id) + (KeyboardLayout.optional(id) ? "" : "  ·  必需"));
            digit |= KeyboardSymbols.digit(id);
            extra |= KeyboardSymbols.shortcut(id);
        }
        if (digit) {
            names.add("数字行  ·  1 – 0");
            actions.add(new Runnable() { public void run() { addStrip(true); } });
        }
        if (extra) {
            names.add("快捷符号行  ·  8 个键位");
            actions.add(new Runnable() { public void run() { addStrip(false); } });
        }
        if (!missing.isEmpty()) {
            names.add("选择单个按键");
            actions.add(new Runnable() {
                public void run() {
                    ui.choice("添加按键", labels.toArray(new String[0]), -1, new PreludeUi.OnPick() {
                        public void pick(int i) { modules = false; addKeys(Collections.singletonList(missing.get(i))); }
                    }).show();
                }
            });
        }
        if (names.isEmpty()) { hint("所有可用按键都已添加"); return; }
        ui.choice("添加按键或模块", names.toArray(new String[0]), -1, new PreludeUi.OnPick() {
            public void pick(int index) { actions.get(index).run(); }
        }).show();
    }

    private void addStrip(boolean digits) {
        KeyboardLayout next = KeyboardEdit.addStrip(page(), digits);
        if (next != null) {
            current.selection = digits ? "D1" : "K1";
            modules = true;
            multiple = false;
        }
        commitEdit(next);
    }

    private void drawControls() {
        schemeBindings.clear();
        controls.removeAllViews();
        restore = null;
        alignment = null;
        LinearLayout card = column();
        card.setBackground(ui.round(ui.card, 24));
        card.setPadding(ui.px(16), ui.px(dense ? 4 : 8), ui.px(16), ui.px(dense ? 6 : 12));
        controls.addView(card, new LinearLayout.LayoutParams(-1, -2));
        if (tab == SCHEME) drawSchemes(card);
        else if (tab == SIZE) {
            for (int item = ROW; item <= BOTTOM; item++) card.addView(slider(item));
            LinearLayout position = line();
            position.setMinimumHeight(ui.px(dense ? 44 : 52));
            position.addView(ui.label("对齐方式", 15, ui.text, true));
            alignment = alignmentChoices();
            LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(0, -2, 1);
            gap.leftMargin = ui.px(10);
            position.addView(alignment, gap);
            card.addView(position);
            resetRow("仅调整" + page().name(), "恢复默认", new View.OnClickListener() {
                public void onClick(View v) { page().size = size = KeyboardSize.DEFAULT; refreshSize(); drawControls(); }
            });
            refreshSize();
        } else if (tab == STYLE) {
            resetRow("所有键盘共用样式", "还原方案", new View.OnClickListener() {
                public void onClick(View v) {
                    useProfile(Skin.get(KeyboardSizeActivity.this, Skin.activeId(KeyboardSizeActivity.this)), true);
                    drawControls();
                }
            });
            drawStyles(card);
        } else if (tab == LAYOUT) drawLayout(card);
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
        String[] titles = {"整行", "整列", "全选", "清空", "对齐"};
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
        if (keys.size() < 2) { hint("先选中至少两个按键"); return; }
        KeyboardAlignment.show(ui, page(), keys, this);
    }

    private void drawLayout(LinearLayout card) {
        LinearLayout top = line();
        top.setPadding(0, ui.px(4), 0, ui.px(5));
        top.addView(choices(new String[]{"按键", "模块", "多选"}, multiple ? 2 : modules ? 1 : 0, new PreludeUi.OnPick() {
            public void pick(int index) { changeSelectionMode(index); }
        }), new LinearLayout.LayoutParams(0, -2, 1));
        TextView reset = button("重置", 0, new View.OnClickListener() {
            public void onClick(View v) {
                KeyboardLayout next = new KeyboardLayout(page());
                next.resetCells();
                commitEdit(next);
            }
        });
        reset.setContentDescription("重置布局");
        reset.setTextColor(ui.accent);
        top.addView(reset);
        card.addView(top);
        List<String> keys = selection();
        if (multiple) card.addView(batchActions(keys.size()));
        KeyboardLayout.Box box = KeyboardEdit.bounds(page(), keys);
        if (box != null) {
            card.addView(cellSlider(keys, box, true));
            card.addView(cellSlider(keys, box, false));
        }
        String warning = page().problem();
        if (warning != null) {
            LinearLayout row = line();
            row.setPadding(ui.px(5), ui.px(6), 0, 0);
            row.addView(ui.label(warning, 14, ui.danger, true), new LinearLayout.LayoutParams(0, -2, 1));
            row.addView(button("补回", 2, new View.OnClickListener() {
                public void onClick(View v) { addKeys(page().missing()); }
            }));
            controls.addView(row);
        } else if (testing) tip("正在试打" + page().name() + "，点右上角的“编辑”继续调整。");
        else if (multiple) tip("点按可多选，从未选中的键滑过可连续选择。拖动已选键一起移动，滑块统一每个键的尺寸。");
        else tip("拖动按键可移动或交换，拖圆点缩放。尺寸变化由所在行列的其他键共同分担。");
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
        final String name = each ? horizontal ? "键宽" : "键高" : horizontal ? "宽度" : "高度";
        row.addView(ui.label(name, 15, ui.text, true));
        String sizeText = upper < lower ? "不可统一" : mixed ? "混合" : Math.round(initial * scale) + " dp";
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

    // 沿用原有的配色、键形与映射编号。仅在整套应用且布局允许时切换经典版面。
    private static final class Scheme {
        final String name;
        final int style, palette, symbols;
        Scheme(String name, int style, int palette, int symbols) {
            this.name = name; this.style = style; this.palette = palette; this.symbols = symbols;
        }
    }

    private static final Scheme[] SCHEMES = {
            new Scheme("微信键盘", 0, 1, KeyboardSymbols.WECHAT),
            new Scheme("搜狗", 3, 3, KeyboardSymbols.SOGOU),
            new Scheme("百度输入法", Skin.CLASSIC, 7, KeyboardSymbols.BAIDU),
            new Scheme("Gboard", 2, 0, KeyboardSymbols.GBOARD),
            new Scheme("闻弦", 0, 0, KeyboardSymbols.DEFAULT)
    };

    private static final Scheme DEFAULT_SCHEME = SCHEMES[SCHEMES.length-1];

    private static boolean matches(Scheme scheme, Skin.Profile skin, KeyboardLayout page, int scope) {
        KeyboardSymbols symbols = page.symbols;
        if (scope == 0 && page.supportsClassic() && page.classic() != (scheme.symbols == KeyboardSymbols.BAIDU))
            return false;
        return (scope == 2 || scheme.symbols == symbols.preset() && !symbols.customized())
                && (scope == 1 || skin != null && skin.builtin()
                && scheme.style == skin.style && scheme.palette == skin.palette);
    }

    // 从当前样式和键盘实际映射推导，避免切换键盘或覆盖单键后仍显示上次点过的名称。
    static String activeScheme(Skin.Profile skin, KeyboardLayout page) {
        if (page.symbols.customized() || skin == null || !skin.builtin()) return "自定";
        for (Scheme scheme : SCHEMES) if (matches(scheme, skin, page, 0)) return scheme.name;
        return "混搭";
    }

    private void applyScheme(final Scheme scheme) {
        boolean classic = scope == 0 && scheme.symbols == KeyboardSymbols.BAIDU && page().supportsClassic();
        if (classic && !page().standard() && !page().classic()) {
            ui.dialog("保留自定义布局？", "百度版面会重排按键并移除额外模块，保留键盘尺寸。选“保留布局”只换样式和符号。保存前均可撤销。", null,
                    new PreludeUi.Btn("保留布局", 2, new Runnable() {
                        public void run() { applyScheme(scheme, false); }
                    }), new PreludeUi.Btn("用百度版面", 1, new Runnable() {
                        public void run() { applyScheme(scheme, true); }
                    })).show();
            return;
        }
        applyScheme(scheme, classic);
    }

    private void applyScheme(Scheme scheme, boolean classic) {
        KeyboardLayout next = new KeyboardLayout(page());
        if (classic) next.classicCells();
        else if (scope == 0 && next.classic()) next.resetCells();
        if (scope != 2) next.symbols.apply(scheme.symbols);
        Skin.Profile chosen = scope == 1 ? profile : Skin.get(this, Skin.presetId(scheme.style, scheme.palette));
        if (chosen == null) return;
        current.edit(next, profile.id, chosen.id);
        if (!profile.id.equals(chosen.id)) useProfile(chosen, true);
        refreshDraft();
    }

    private void drawHistory(LinearLayout row) {
        for (int i = 0; i < 2; i++) {
            final boolean redo = i == 1;
            ImageView undo = action(redo ? R.drawable.ic_layout_redo : R.drawable.ic_layout_undo,
                    redo ? "重做" : "撤销", new View.OnClickListener() {
                public void onClick(View v) {
                    String id = current.step(redo, profile.id);
                    if (!profile.id.equals(id)) useProfile(Skin.get(KeyboardSizeActivity.this, id), true);
                    refreshDraft();
                }
            });
            Runnable update = new Runnable() { public void run() {
                boolean enabled = !(redo ? current.redo : current.undo).isEmpty();
                undo.setEnabled(enabled);
                undo.setAlpha(enabled ? 1 : .35f);
            } };
            if (tab == SCHEME) bindScheme(update); else update.run();
            row.addView(undo);
        }
    }

    private String schemeHint(Scheme scheme) {
        if (scope == 2) return shortScheme ? Skin.STYLES[scheme.style] :
                PreludeUi.COLORS[scheme.palette] + " · " + Skin.STYLES[scheme.style];
        KeyboardSymbols map = new KeyboardSymbols(page().mode);
        map.apply(scheme.symbols);
        if (KeyboardLayout.alphabetic(page().mode)) {
            String gap = shortScheme ? "" : " ", space = shortScheme ? "  " : "    ";
            return "A" + gap + map.get("a", KeyboardSymbols.UP) + space + "S" + gap + map.get("s", KeyboardSymbols.UP)
                    + space + "D" + gap + map.get("d", KeyboardSymbols.UP);
        }
        StringBuilder s = new StringBuilder();
        if ("t9".equals(page().mode)) {
            for (int i = 0; i < 6; i++) s.append(map.get("R"+i, KeyboardSymbols.TAP));
        } else {
            for (String id : new String[]{"COMMA", "DOT"}) s.append(map.get(id, KeyboardSymbols.TAP));
            for (String id : new String[]{"COMMA", "DOT"}) s.append(map.get(id, KeyboardSymbols.UP));
        }
        return s.toString();
    }

    private TextView scopeButton() {
        TextView range = button(SCOPES[scope], 2, new View.OnClickListener() {
            public void onClick(View v) {
                ui.choice("套用范围", SCOPES, scope, new PreludeUi.OnPick() {
                    public void pick(int i) { changeScope(i); }
                }).show();
            }
        });
        bindScheme(new Runnable() { public void run() {
            range.setText(shortScheme || inline && widthDp < 620 ? SHORT_SCOPES[scope] : SCOPES[scope]);
            range.setContentDescription("套用范围，" + SCOPES[scope]);
        } });
        drop(range, ui.accent);
        return range;
    }

    // 矮而宽的横屏保留一行可直接操作的方案，不用在遮住键盘的底部面板中反复滚动。
    private void drawSchemeBar() {
        schemeBindings.clear();
        schemeBar.removeAllViews();
        schemeBar.addView(scopeButton());
        for (Scheme scheme : SCHEMES) {
            LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(0, ui.px(48), 1);
            slot.leftMargin = ui.px(4);
            schemeBar.addView(schemeTile(scheme, true), slot);
        }
        drawHistory(schemeBar);
    }

    private View schemeTile(final Scheme scheme, boolean strip) {
        PreludeUi sample = new PreludeUi(this, scheme.palette);
        LinearLayout tile = column();
        if (strip) tile.setGravity(Gravity.CENTER);
        else if (shortScheme) tile.setPadding(ui.px(8), ui.px(5), ui.px(6), ui.px(5));
        else tile.setPadding(ui.px(12), ui.px(8), ui.px(10), ui.px(8));
        LinearLayout title = line();
        int badge = strip ? 14 : 18;
        ImageView dot = ui.icon(R.drawable.ic_ok, sample.onAccent, badge);
        dot.setBackground(ui.round(sample.accent, 10));
        title.addView(dot);
        String titleText = scheme.name;
        if (strip || shortScheme) {
            if (scheme.symbols == KeyboardSymbols.BAIDU) titleText = "百度";
            else if (scheme.symbols == KeyboardSymbols.WECHAT) titleText = "微信";
        }
        if (scheme == DEFAULT_SCHEME && !inline && widthDp >= 356
                && getResources().getConfiguration().fontScale <= 1.15f) titleText = "闻弦默认";
        TextView name = ui.label(titleText, strip ? 13 : 15, ui.text, true);
        name.setPadding(ui.px(strip ? 4 : 7), 0, 0, 0);
        title.addView(name);
        if (strip) title.setGravity(Gravity.CENTER);
        tile.addView(title);
        TextView hint = strip ? null : ui.label("", 13, ui.dim, false);
        if (hint != null) {
            hint.setPadding(0, ui.px(shortScheme ? 2 : 4), 0, 0);
            tile.addView(hint);
        }
        bindScheme(new Runnable() { public void run() {
            boolean selected = matches(scheme, profile, page(), scope);
            if (tile.getBackground() == null || selected != tile.isSelected()) {
                tile.setSelected(selected);
                tile.setBackground(ui.ripple(ui.round(selected ? sample.tonal : ui.surface, 17)));
                dot.setImageAlpha(selected ? 255 : 0);
                name.setTextColor(selected ? sample.onTonal : ui.text);
                if (hint != null) hint.setTextColor(selected ? sample.onTonal : ui.dim);
            }
            String caption = schemeHint(scheme);
            if (hint != null && !caption.contentEquals(hint.getText())) hint.setText(caption);
            tile.setContentDescription(scheme.name + "，" + (scope == 2 ? "" : "符号 ") + caption);
        } });
        tile.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { applyScheme(scheme); }
        });
        return tile;
    }

    // 小屏放大字体后，卡片下方容不下整行说明。改用试打框提示，避免只露出半行。
    private boolean shortSchemeTip() {
        return !compact && heightDp < (shortScheme ? 670 : 610);
    }

    private void drawSchemes(LinearLayout card) {
        LinearLayout header = line();
        boolean dropdown = heightDp < 650 || shortScheme;
        boolean shortLabel = widthDp < 356 || shortScheme;
        header.addView(dropdown ? scopeButton() : ui.label("套用范围", 15, ui.text, true),
                new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(schemeTile(DEFAULT_SCHEME, true), new LinearLayout.LayoutParams(ui.px(shortLabel ? 56 : 92), ui.px(38)));
        drawHistory(header);
        card.addView(header);
        if (!dropdown) {
            LinearLayout picker = choices(SCOPES, scope, new PreludeUi.OnPick() {
                public void pick(int i) { changeScope(i); }
            });
            bindScheme(new Runnable() { public void run() { choose(picker, scope); } });
            card.addView(picker);
        }
        for (int i = 0; i + 1 < SCHEMES.length; i += 2) {
            LinearLayout row = line();
            row.setPadding(0, ui.px(8), 0, 0);
            for (int j = 0; j < 2; j++) {
                LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(0, -2, 1);
                slot.setMargins(j == 1 ? ui.px(4) : 0, 0, j == 0 ? ui.px(4) : 0, 0);
                row.addView(schemeTile(SCHEMES[i+j], false), slot);
            }
            card.addView(row);
        }
        if (shortSchemeTip()) return;
        TextView message = tip("");
        bindScheme(new Runnable() { public void run() {
            String target = scope == 2 ? "共用样式，保留各键盘的符号" : scope == 1 ? "只替换" + page().name() + "的符号"
                    : "共用样式，符号只改" + page().name();
            if (shortScheme) target = scope == 2 ? "共用样式" : scope == 1 ? "只换本键盘符号" : "共用样式，分开设符号";
            if (scope == 0 && page().classic()) target = shortScheme ? "123 打开数字面板" : "经典底栏，123 直达数字面板";
            else if (scope == 0 && page().symbols.preset() == KeyboardSymbols.BAIDU && page().supportsClassic()
                    && !page().standard()) target = "保留自定义布局";
            message.setText(target + "。保存后生效。");
        } });
    }

    private void drawSymbols(LinearLayout card) {
        LinearLayout row = line();
        row.setMinimumHeight(ui.px(52));
        row.addView(ui.label("符号预设", 15, ui.text, true), new LinearLayout.LayoutParams(0, -2, 1));
        KeyboardSymbols map = page().symbols;
        TextView preset = button(KeyboardSymbols.NAMES[map.preset()] + (map.customized() ? " · 已改" : ""), 2,
                new View.OnClickListener() {
                    public void onClick(View v) { KeyboardSymbolPicker.presets(ui, page(), KeyboardSizeActivity.this); }
                });
        drop(preset, ui.accent);
        row.addView(preset);
        card.addView(row);
        final String id = current.selection;
        if (id == null) { tip("先在布局中添加字母、数字或快捷符号键。"); return; }
        TextView title = ui.label(selectionName() + "  ·  符号映射", 14, ui.dim, true);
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
            TextView gestureName = ui.label(KeyboardSymbols.GESTURES[gesture], 13, ui.dim, false);
            gestureName.setGravity(Gravity.CENTER);
            cell.addView(gestureName);
            TextView label = ui.label(symbol.isEmpty() ? "关闭" : symbol, symbol.isEmpty() ? 14 : 23, ui.accent, true);
            label.setMinHeight(ui.px(34));
            label.setGravity(Gravity.CENTER);
            cell.addView(label);
            cell.setContentDescription(selectionName() + "的" + KeyboardSymbols.GESTURES[gesture] +
                    "符号，" + (symbol.isEmpty() ? "已关闭" : symbol));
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
        tip(testing ? "长按或上滑下方按键，即可试用新的映射。" :
                "点按键选择，再点符号修改。↑ 表示上滑。");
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
        output.setEllipsize(TextUtils.TruncateAt.START);
        output.setSaveEnabled(false);
        output.setHintTextColor(ui.dim);
        output.setGravity(Gravity.CENTER_VERTICAL);
        output.setPadding(ui.px(16), ui.px(8), 0, ui.px(8));
        output.setMinHeight(ui.px(48));
        field.addView(output, new LinearLayout.LayoutParams(0, -2, 1));
        field.addView(action(R.drawable.ic_close, "清空试打内容", new View.OnClickListener() {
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
            TextView option = ui.label(names[i], 14, ui.dim, true);
            option.setGravity(Gravity.CENTER);
            option.setMinHeight(ui.px(38));
            option.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { listener.pick(index); }
            });
            options.addView(option, new LinearLayout.LayoutParams(0, -2, 1));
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
        final String name = ITEMS[item];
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

    private void drawStyles(LinearLayout card) {
        TextView label = ui.label("按键样式", 15, ui.text, true);
        label.setPadding(0, ui.px(10), 0, ui.px(10));
        card.addView(label);
        final int style = profile.style;
        card.addView(choices(Skin.STYLES, profile.builtin() ? style : -1, new PreludeUi.OnPick() {
            public void pick(int i) {
                useProfile(Skin.get(KeyboardSizeActivity.this, Skin.presetId(i, profile.palette)), true);
                drawControls();
            }
        }));
        LinearLayout palette = line();
        palette.setPadding(0, ui.px(18), 0, ui.px(6));
        palette.addView(ui.label("主题配色", 15, ui.text, true), new LinearLayout.LayoutParams(0, -2, 1));
        TextView name = ui.label(profile.builtin() ? PreludeUi.COLORS[profile.palette] : profile.name, 14, ui.dim, false);
        name.setMaxWidth(ui.px(150));
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        palette.addView(name);
        card.addView(palette);
        card.addView(LookPicker.swatches(this, ui, style, profile.builtin() ? profile.palette : -1, new LookPicker.OnPick() {
            public void pick(Skin.Profile p) { useProfile(p, true); drawControls(); }
        }));
        TextView tip = ui.label("保存后，设置页也会使用所选配色。", 13, ui.dim, false);
        tip.setPadding(ui.px(6), ui.px(12), ui.px(6), 0);
        controls.addView(tip);
        setRestoreEnabled(!profile.id.equals(Skin.activeId(this)));
    }

    private void useProfile(Skin.Profile selected, boolean refresh) {
        if (selected == null) return;
        profile = selected;
        if (refresh) trial.preview(profile);
        getWindow().setNavigationBarColor(new PreludeUi(this, profile.palette).keyboard);
    }

    @Override protected void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        b.putString("mode", page().mode);
        b.putString("profile", profile.id);
        b.putInt("tab", tab);
        b.putInt("scope", scope);
        b.putBoolean("modules", modules);
        b.putBoolean("multiple", multiple);
        b.putBoolean("testing", testing);
        for (String key : KeyboardLayout.MODES) {
            KeyboardDrafts.Draft draft = drafts.get(key);
            b.putString(key, draft.page.encode());
            b.putString(key + ".key", draft.selection);
            b.putStringArray(key + ".batch", draft.batch.toArray(new String[0]));
            b.putStringArray(key + ".undo", draft.undo.toArray(new String[0]));
            b.putStringArray(key + ".redo", draft.redo.toArray(new String[0]));
        }
    }

    @Override protected void onDestroy() {
        if (trial != null) trial.close();
        super.onDestroy();
    }
}
