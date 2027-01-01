package com.shurufa.ime;

import android.content.res.ColorStateList;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Each view is discarded on lock. No indices, pending selections or search terms are saved. */
final class ReviewPage {
    private final SettingsActivity a;
    private final PreludeUi ui;
    private final UserModel user;
    private final ArrayList<ReviewHistory.Row> pending = new ArrayList<>(), approved = new ArrayList<>();
    private final LinkedHashSet<ReviewHistory.Row> chosen = new LinkedHashSet<>();
    private boolean used, busy;
    private int limit = 40;
    private String filter = "";
    private LinearLayout body, rows;
    private TextView primary, bottom;

    ReviewPage(SettingsActivity a, PreludeUi ui, UserModel user) {
        this.a = a;
        this.ui = ui;
        this.user = user;
    }

    void build(LinearLayout target) {
        body = target;
        rebuild();
    }

    private void rebuild() {
        chosen.clear();
        filter = "";
        limit = 40;
        pending.clear();
        approved.clear();
        for (ReviewHistory.Row r : user.records()) {
            if (r.approved()) approved.add(r);
            else if (ReviewHistory.eligible(r.text)) pending.add(r);
        }
        body.removeAllViews();
        LinearLayout tabs = new LinearLayout(a);
        tabs.setBackground(ui.round(ui.card, 28));
        tabs.setPadding(ui.px(4), ui.px(4), ui.px(4), ui.px(4));
        for (int i = 0; i < 2; i++) {
            final boolean selected = i == 1;
            boolean current = selected == used;
            String label = selected ? I18n.t("已使用 · ") + approved.size() : I18n.t("待确认 · ") + pending.size();
            TextView tab = ui.label(label, 14, current ? ui.onAccent : ui.dim, true);
            tab.setGravity(Gravity.CENTER);
            ui.fit(tab,11,14);
            tab.setMinHeight(ui.px(44));
            tab.setSelected(current);
            tab.setBackground(ui.ripple(ui.round(current ? ui.accent : ui.card, 28)));
            tab.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (!busy && selected != used) { used = selected; rebuild(); }
                }
            });
            tabs.addView(tab, new LinearLayout.LayoutParams(0, -2, 1));
        }
        body.addView(tabs);

        String tip;
        if (used) {
            tip = I18n.t("撤销会移除对应的个人预测权重，保留原始历史。");
            if (!approved.isEmpty()) tip += I18n.t("\n上次重算  ") + PredictionSettings.date(user.reviewed().trainedAt);
            if (PredictionUpdates.status(a).getBoolean("history_error", false)) tip += I18n.t("\n重算保存失败，请检查存储空间。");
        } else {
            tip = I18n.t("仅显示 2 至 16 个汉字的记录，已过滤部分敏感内容。请自行核对，勿选择姓名、住址等隐私信息。");
        }
        TextView intro = ui.label(tip, 14, ui.dim, false);
        intro.setPadding(ui.px(10), ui.px(14), ui.px(10), ui.px(14));
        intro.setLineSpacing(0, 1.13f);
        body.addView(intro);

        if ((used ? approved : pending).isEmpty()) {
            LinearLayout card = a.card();
            a.row(card, R.drawable.ic_history, used ? I18n.t("还没有使用任何记录") : I18n.t("暂无可选记录"),
                    used ? I18n.t("在待确认列表里选择希望优先推荐的内容") : I18n.t("中文拼音上屏后，符合条件的内容会出现在这里。新记录默认不勾选。"), null);
            body.addView(card);
            return;
        }
        if (used) {
            LinearLayout actions = new LinearLayout(a);
            actions.addView(ui.pillButton(I18n.t("立即重算"), 2, new View.OnClickListener() {
                public void onClick(View v) { if (!busy) save(null, false); }
            }), new LinearLayout.LayoutParams(0, -2, 1));
            actions.addView(ui.pillButton(I18n.t("全部撤销"), 0, new View.OnClickListener() {
                public void onClick(View v) { confirm(new ArrayList<>(approved), false); }
            }), new LinearLayout.LayoutParams(0, -2, 1));
            body.addView(actions);
        }
        EditText search = ui.field(I18n.t("搜索可选记录"), "");
        search.setSingleLine(true);
        SettingsActivity.protectInput(search);
        search.setCompoundDrawables(ui.glyph(R.drawable.ic_search, ui.dim, 21), null, null, null);
        search.setCompoundDrawablePadding(ui.px(10));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            public void onTextChanged(CharSequence s, int start, int before, int count) { }
            public void afterTextChanged(Editable s) { filter = s.toString().trim(); limit = 40; fill(); }
        });
        body.addView(a.clearable(search, I18n.t("清空搜索"), ui.card, 26), margins(used ? 10 : 0));
        primary = action();
        body.addView(primary, margins(12));
        rows = a.column();
        body.addView(rows, margins(12));
        bottom = action();
        body.addView(bottom, margins(12));
        fill();
    }

    private LinearLayout.LayoutParams margins(int top) {
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = ui.px(top);
        return size;
    }

    private TextView action() {
        return ui.pillButton("", 1, new View.OnClickListener() {
            public void onClick(View v) { confirm(new ArrayList<>(chosen), !used); }
        });
    }

    private void updateButtons() {
        for (TextView btn : new TextView[]{primary, bottom}) {
            btn.setText(busy ? I18n.t("正在保存…") : (used ? I18n.t("撤销所选") : I18n.t("学习所选")) + " · " + chosen.size() + I18n.t(" 条"));
            btn.setEnabled(!busy && !chosen.isEmpty());
            btn.setAlpha(btn.isEnabled() ? 1f : .55f);
        }
    }

    private void fill() {
        rows.removeAllViews();
        LinearLayout list = a.card();
        int matches = 0;
        for (final ReviewHistory.Row row : used ? approved : pending) {
            if (!filter.isEmpty() && !row.text.contains(filter)) continue;
            if (++matches > limit) continue;
            CheckBox item = new CheckBox(a);
            item.setText(row.text);
            item.setTextColor(ui.text);
            item.setTextSize(16);
            item.setButtonTintList(ColorStateList.valueOf(ui.accent));
            item.setMinHeight(ui.px(54));
            item.setPadding(ui.px(12), ui.px(8), ui.px(12), ui.px(8));
            item.setChecked(chosen.contains(row));
            item.setSaveEnabled(false);
            item.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                public void onCheckedChanged(CompoundButton button, boolean checked) {
                    if (checked && !used && chosen.size() + approved.size() >= ReviewHistory.MAX_SELECTED) {
                        button.setChecked(false);
                        a.toast(I18n.t("最多同时使用 ") + ReviewHistory.MAX_SELECTED + I18n.t(" 条，请先撤销部分记录"));
                        return;
                    }
                    if (checked) chosen.add(row); else chosen.remove(row);
                    updateButtons();
                }
            });
            list.addView(item, new LinearLayout.LayoutParams(-1, -2));
        }
        rows.addView(list);
        if (matches == 0) rows.addView(ui.label(I18n.t("没有匹配的记录"), 15, ui.dim, false));
        if (matches > limit) {
            rows.addView(ui.pillButton(I18n.t("继续显示 · 还有 ") + (matches - limit) + I18n.t(" 条"), 2, new View.OnClickListener() {
                public void onClick(View v) { limit += 40; fill(); }
            }), margins(10));
        }
        bottom.setVisibility(matches > 6 ? View.VISIBLE : View.GONE);
        updateButtons();
    }

    private void confirm(final List<ReviewHistory.Row> selection, final boolean learn) {
        if (busy || selection.isEmpty() || !a.showingReview(this)) return;
        StringBuilder preview = new StringBuilder();
        for (ReviewHistory.Row row : selection) {
            if (preview.length() > 0) preview.append('\n');
            preview.append(row.text);
        }
        String detail = learn ? I18n.t("仅在本机用于中文补全和联想。连续上屏的两条记录都经确认后，才会一起学习搭配。新记录需另行确认，可随时撤销。")
                : I18n.t("对应权重将在下次预测时移除。其他已确认的记录和即时调频数据不变。");
        TextView text = ui.label(preview.toString(), 16, ui.text, false);
        text.setLineSpacing(ui.px(6), 1);
        text.setPadding(ui.px(12), ui.px(12), ui.px(12), ui.px(12));
        text.setBackground(ui.round(ui.field, 16));
        ui.dialog((learn ? I18n.format("学习这 %d 条？",selection.size()) : I18n.format("撤销这 %d 条？",selection.size())), detail, text,
                new PreludeUi.Btn(I18n.t("取消"), 0, null),
                new PreludeUi.Btn(learn ? I18n.t("确认学习") : I18n.t("确认撤销"), 1, new Runnable() {
                    public void run() { if (a.showingReview(ReviewPage.this)) save(selection, learn); }
                })).show();
    }

    private void save(final List<ReviewHistory.Row> selection, final boolean learn) {
        if (busy || !a.showingReview(this)) return;
        busy = true;
        updateButtons();
        PredictionUpdates.REVIEW.execute(new Runnable() {
            public void run() {
                String result;
                try {
                    boolean changed = user.updateReviewed(LocalRecords.userFile(a), selection, learn, 0, System.currentTimeMillis());
                    result = !changed ? I18n.t("记录已变化，请重新选择") : selection == null ? I18n.t("已重算学习权重") :
                            learn ? I18n.t("已确认，下次输入生效") : I18n.t("已撤销所选记录");
                    if (changed) PredictionUpdates.status(a).edit().remove("history_error").apply();
                    PredictionUpdates.schedule(a);
                } catch (IOException failed) { result = I18n.t("保存失败，原有授权未变"); }
                final String msg = result;
                a.runOnUiThread(new Runnable() {
                    public void run() {
                        busy = false;
                        if (a.showingReview(ReviewPage.this)) { a.toast(msg); rebuild(); }
                    }
                });
            }
        });
    }
}
