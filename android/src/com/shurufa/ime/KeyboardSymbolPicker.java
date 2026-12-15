package com.shurufa.ime;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;

/** 手势符号选择器。内置常用符号，也可以输入或粘贴一个 Unicode 符号。 */
final class KeyboardSymbolPicker {
    private static final String[] TABS = {"中文", "半角", "数字", "更多"};
    private static final String[] SETS = {
            "，。？！、：；…—～·￥“”‘’（）【】《》「」『』〈〉〔〕﹏※",
            "!@#$%^&*()-_=+[]{};:'\",.<>/?\\|~" + (char) 96,
            "1234567890+-×÷=％①②③④⑤⑥⑦⑧⑨⑩°℃¥$€£",
            "←→↑↓↖↗↘↙≤≥≠≈±∞π√✓✗★☆●○◆◇♥♡♪♫🔥👍✨💡"
    };

    private final PreludeUi ui;
    private final KeyboardLayout page;
    private final String id;
    private final int gesture;
    private final KeyboardCanvas.Host host;
    private final String current;
    private final LinearLayout tabs, body;
    private final CheckBox both;
    private Dialog dialog;

    KeyboardSymbolPicker(PreludeUi ui, KeyboardLayout page, String id, int gesture, KeyboardCanvas.Host host) {
        this.ui = ui;
        this.page = page;
        this.id = id;
        this.gesture = gesture;
        this.host = host;
        current = page.symbols.get(id, gesture);
        tabs = new LinearLayout(ui.ctx);
        body = column();
        both = new CheckBox(ui.ctx);
    }

    private LinearLayout column() {
        LinearLayout v = new LinearLayout(ui.ctx);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }

    void show() {
        LinearLayout box = column();
        int start = page.mode.equals("english") ? 1 : 0;
        for (int i = 0; i < SETS.length; i++) {
            if (!current.isEmpty() && SETS[i].contains(current)) start = i;
            final int index = i;
            TextView tab = ui.label(I18n.t(TABS[i]), 14, ui.dim, true);
            tab.setGravity(Gravity.CENTER);
            tab.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { drawSet(index); }
            });
            tabs.addView(tab, new LinearLayout.LayoutParams(0, ui.px(42), 1));
        }
        tabs.setBackground(ui.round(ui.field, 22));
        tabs.setPadding(ui.px(3), ui.px(3), ui.px(3), ui.px(3));
        box.addView(tabs);
        body.setPadding(0, ui.px(10), 0, ui.px(6));
        box.addView(body);
        drawSet(start);
        if (gesture != KeyboardSymbols.TAP) {
            both.setText(I18n.t("长按和上滑使用同一个符号"));
            both.setTextColor(ui.text);
            both.setTextSize(14);
            both.setMinHeight(ui.px(44));
            both.setButtonTintList(ColorStateList.valueOf(ui.accent));
            box.addView(both);
        }
        ArrayList<PreludeUi.Btn> actions = new ArrayList<>();
        actions.add(new PreludeUi.Btn(I18n.t("取消"), 0, null));
        if (gesture != KeyboardSymbols.TAP) actions.add(new PreludeUi.Btn(I18n.t("关闭手势"), 0, new Runnable() {
            public void run() { choose(""); }
        }));
        actions.add(new PreludeUi.Btn(I18n.t("其他符号"), 2, new Runnable() {
            public void run() { custom(); }
        }));
        String title = I18n.status(page.label(id)) + " · " + I18n.t(KeyboardSymbols.GESTURES[gesture]);
        dialog = ui.dialog(title, null, box, actions.toArray(new PreludeUi.Btn[0]));
        dialog.show();
    }

    private void drawSet(int index) {
        for (int i = 0; i < tabs.getChildCount(); i++) {
            TextView tab = (TextView) tabs.getChildAt(i);
            tab.setTextColor(i == index ? ui.accent : ui.dim);
            tab.setSelected(i == index);
            tab.setBackground(ui.ripple(i == index ? ui.round(ui.surface, 20) : null));
        }
        body.removeAllViews();
        String values = SETS[index];
        int cols = ui.ctx.getResources().getConfiguration().screenWidthDp < 350 ? 6 : 8;
        LinearLayout row = null;
        int col = 0;
        for (int i = 0; i < values.length();) {
            int end = values.offsetByCodePoints(i, 1);
            final String symbol = values.substring(i, end);
            i = end;
            if (col == 0) { row = new LinearLayout(ui.ctx); body.addView(row); }
            boolean selected = current.equals(symbol);
            TextView value = ui.label(symbol, 19, selected ? ui.onAccent : ui.text, false);
            value.setSelected(selected);
            value.setGravity(Gravity.CENTER);
            value.setBackground(ui.ripple(ui.round(selected ? ui.accent : ui.card, 12)));
            value.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { choose(symbol); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.px(44), 1);
            lp.setMargins(ui.px(2), ui.px(2), ui.px(2), ui.px(2));
            row.addView(value, lp);
            col = (col + 1) % cols;
        }
        if (col != 0) row.addView(new View(ui.ctx), new LinearLayout.LayoutParams(0, 0, cols - col));
    }

    private void choose(String value) {
        KeyboardLayout edited = new KeyboardLayout(page);
        if (!edited.symbols.set(id, gesture, value)) { host.hint(I18n.t("请选择一个有效的符号")); return; }
        if (both.isChecked()) {
            edited.symbols.set(id, KeyboardSymbols.HOLD, value);
            edited.symbols.set(id, KeyboardSymbols.UP, value);
        }
        dialog.dismiss();
        host.commitEdit(edited);
    }

    private void custom() {
        final EditText field = ui.field(I18n.t("输入或粘贴一个符号"), "");
        field.setSingleLine();
        field.setSaveEnabled(false);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        final LinearLayout form = column();
        form.addView(field);
        TextView add = ui.pillButton(I18n.t("使用此符号"), 1, new View.OnClickListener() {
            public void onClick(View v) {
                String symbol = field.getText().toString();
                if (KeyboardSymbols.valid(symbol)) choose(symbol);
                else field.setError(I18n.t("请输入单个数字、标点或符号"));
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = ui.px(14);
        form.addView(add, lp);
        dialog = ui.dialog(I18n.t("其他符号"), I18n.t("支持单个数字、标点、数学符号或单字符表情。"), form);
        dialog.show();
        field.requestFocus();
    }

    static void presets(final PreludeUi ui, final KeyboardLayout page, final PreludeUi.OnPick onPick) {
        // 显示顺序与保存在本机的预设编号分开。
        int[] order = {KeyboardSymbols.DEFAULT, KeyboardSymbols.WECHAT, KeyboardSymbols.SOGOU,
                KeyboardSymbols.BAIDU, KeyboardSymbols.GBOARD, KeyboardSymbols.CHINESE,
                KeyboardSymbols.LATIN, KeyboardSymbols.SPLIT};
        LinearLayout box = new LinearLayout(ui.ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        final Dialog[] picker = new Dialog[1];
        for (int i = 0; i < order.length; i++) {
            final int index = order[i];
            boolean active = index == page.symbols.preset() && !page.symbols.customized();
            LinearLayout row = new LinearLayout(ui.ctx);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(ui.ripple(ui.corners(active ? ui.tonal : ui.card, i == 0 ? 22 : 6,
                    i == order.length - 1 ? 22 : 6)));
            row.setPadding(ui.px(16), ui.px(13), ui.px(14), ui.px(13));
            LinearLayout text = new LinearLayout(ui.ctx);
            text.setOrientation(LinearLayout.VERTICAL);
            text.addView(ui.label(I18n.t(KeyboardSymbols.NAMES[index]), 16, active ? ui.onTonal : ui.text, true));
            TextView details = ui.label(I18n.status(page.symbols.description(index)), 13, active ? ui.onTonal : ui.dim, false);
            details.setPadding(0, ui.px(5), 0, 0);
            text.addView(details);
            row.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
            if (active) row.addView(ui.icon(R.drawable.ic_ok, ui.accent, 21));
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    picker[0].dismiss();
                    onPick.pick(index);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = ui.px(4);
            box.addView(row, lp);
        }
        String hint = page.symbols.gestures() == 0 ? I18n.t("长按和上滑已关闭，可稍后开启。") : I18n.t("保留当前手势。");
        picker[0] = ui.dialog(I18n.t("符号预设"), I18n.format("只换%s的符号位置。",I18n.t(page.name())) + hint, box,
                new PreludeUi.Btn(I18n.t("取消"), 0, null));
        picker[0].show();
    }
}
