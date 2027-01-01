package com.shurufa.ime;

import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Inspect every mode before applying a layout. Only one bitmap is attached,
 * even if the document describes several keyboards. No preference writes. */
final class ExtensionPreview extends LinearLayout implements PreludeUi.OnPick, View.OnClickListener {
    private final PreludeUi ui;
    private final KeyboardExtension layout, style;
    private final String[] modes, names;
    private final TextView mode;
    private int selected;

    ExtensionPreview(PreludeUi ui, KeyboardExtension layout, KeyboardExtension style) {
        super(ui.ctx);
        this.ui = ui;
        this.layout = layout;
        this.style = style;
        modes = layout == null ? new String[]{"qwerty", "t9", "english", "wubi", "double", "stroke"}
                : layout.positions.keySet().toArray(new String[0]);
        names = new String[modes.length];
        for (int i = 0; i < modes.length; i++)
            names[i] = I18n.t(KeyboardLayout.NAMES[KeyboardLayout.index(modes[i])]);

        setOrientation(VERTICAL);
        LinearLayout bar = new LinearLayout(ui.ctx);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.px(12), ui.px(6), 0, ui.px(2));
        bar.addView(ui.label(I18n.t("预览"), 14, ui.accent, true));
        mode = ui.label("", 14, ui.dim, true);
        mode.setTag("extension.preview.mode");
        mode.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        mode.setMinHeight(ui.px(48));
        mode.setPadding(ui.px(12), 0, ui.px(8), 0);
        if (modes.length > 1) {
            mode.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 18), null);
            mode.setBackground(ui.ripple(ui.round(android.graphics.Color.TRANSPARENT, 16)));
            mode.setOnClickListener(this);
        }
        bar.addView(mode, new LayoutParams(0, -2, 1));
        addView(bar);
        pick(0);
    }

    @Override public void onClick(View v) {
        ui.choice(I18n.t("预览"), names, selected, this).show();
    }

    @Override public void pick(int index) {
        selected = index;
        mode.setText(names[index]);
        if (getChildCount() > 1) removeViewAt(1);
        addView(LookPicker.extension(ui, modes[index], layout, style));
    }
}
