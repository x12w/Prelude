package com.shurufa.ime;

import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Renders the five top-level destinations. The caller owns the navigation state. */
final class SettingsBar {
    private SettingsBar() {}

    interface Listener { void selectTab(SettingsTab tab); }

    private static int icon(SettingsTab tab) {
        switch (tab) {
            case HOME: return R.drawable.ic_tune;
            case INPUT: return R.drawable.ic_keyboard;
            case RECORDS: return R.drawable.ic_history;
            case APPEARANCE: return R.drawable.ic_palette;
            case PREDICTION: return R.drawable.ic_spark;
            default: throw new AssertionError(tab);
        }
    }

    static void render(LinearLayout bar, PreludeUi ui, SettingsTab current, Listener listener) {
        bar.removeAllViews();
        SettingsTab[] tabs = SettingsTab.values();
        int slot = (bar.getResources().getDisplayMetrics().widthPixels
                - bar.getPaddingLeft() - bar.getPaddingRight()) / tabs.length;
        for (SettingsTab tab : tabs) {
            boolean selected = tab == current;
            String full = I18n.t(tab.label);
            LinearLayout item = new LinearLayout(bar.getContext());
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setContentDescription(full);
            item.setTag(tab);
            item.setSelected(selected);
            item.setBackground(ui.ripple(null));
            ImageView icon = ui.icon(icon(tab), selected ? ui.onTonal : ui.dim, 23);
            icon.setPadding(0, ui.px(5), 0, ui.px(5));
            if (selected) icon.setBackground(ui.round(ui.tonal, 20));
            item.addView(icon, new LinearLayout.LayoutParams(Math.min(ui.px(60), Math.max(ui.px(32), slot - ui.px(8))), ui.px(33)));
            TextView title = ui.label(full, 12, selected ? ui.text : ui.dim, selected);
            if (title.getPaint().measureText(full) > slot - ui.px(8)) {
                title.setText(I18n.t(tab.compact));
                if (tab == SettingsTab.RECORDS && title.getPaint().measureText(title.getText().toString()) > slot - ui.px(5))
                    title.setText(I18n.t("往期"));
            }
            title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            title.setGravity(Gravity.CENTER);
            title.setPadding(0, ui.px(4), 0, 0);
            ui.fit(title,10,12);
            item.addView(title, new LinearLayout.LayoutParams(-1, -2));
            item.setOnClickListener(new View.OnClickListener() {
                public void onClick(View view) { listener.selectTab(tab); }
            });
            bar.addView(item, new LinearLayout.LayoutParams(0, -2, 1));
        }
    }
}
