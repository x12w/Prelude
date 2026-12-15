package com.shurufa.ime;

import android.app.Dialog;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

import static com.shurufa.ime.KeyboardEdit.Align;

/** 先在副本上验证对齐操作，面板只提交用户最后选中的一个结果。 */
final class KeyboardAlignment {
    private KeyboardAlignment() {}

    static void show(PreludeUi ui, KeyboardLayout page, List<String> keys, KeyboardCanvas.Host host) {
        LinearLayout body = new LinearLayout(ui.ctx);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ui.dialog(I18n.t("对齐与分布"), null, body, new PreludeUi.Btn(I18n.t("取消"), 0, null));
        Align[][] groups = {
                {Align.LEFT, Align.CENTER_X, Align.RIGHT},
                {Align.TOP, Align.CENTER_Y, Align.BOTTOM},
                {Align.WIDTHS, Align.BOTH, Align.HEIGHTS},
                {Align.EVEN_X, Align.EVEN_Y}
        };
        boolean available = false;
        for (Align[] group : groups) {
            LinearLayout row = new LinearLayout(ui.ctx);
            for (Align how : group) {
                KeyboardLayout next = KeyboardEdit.align(page, keys, how);
                boolean enabled = next != null && !next.cells.equals(page.cells);
                available |= enabled;
                LinearLayout tile = new LinearLayout(ui.ctx);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER);
                tile.setPadding(0, ui.px(10), 0, ui.px(10));
                tile.setBackground(ui.ripple(ui.round(enabled ? ui.tonal : ui.field, 16)));
                int color = enabled ? ui.accent : ui.dim;
                tile.addView(new Icon(ui, how, color), new LinearLayout.LayoutParams(ui.px(24), ui.px(24)));
                TextView label = ui.label(I18n.t(how.title), 14, color, true);
                label.setGravity(Gravity.CENTER);
                label.setPadding(0, ui.px(5), 0, 0);
                tile.addView(label);
                tile.setContentDescription(I18n.t(how.title) + (enabled ? "" : next == null ? I18n.t("，空间不足或选区不适用") : I18n.t("，已对齐")));
                tile.setEnabled(enabled);
                if (enabled) tile.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View view) { dialog.dismiss(); host.commitEdit(next); }
                });
                else tile.setAlpha(.62f);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1, 1);
                int gap = ui.px(3);
                params.setMargins(gap, gap, gap, gap);
                row.addView(tile, params);
            }
            body.addView(row);
        }
        TextView tip = ui.label(available ? I18n.t("灰色表示已对齐，或当前选区无法这样排列。等距至少需要三个键。")
                : I18n.t("选中的键已对齐或空间不足。试试选中不同行的键做左右对齐，或同一行的键做上下对齐。"), 13, ui.dim, false);
        tip.setPadding(ui.px(5), ui.px(10), ui.px(5), 0);
        tip.setLineSpacing(0, 1.18f);
        body.addView(tip);
        dialog.show();
    }

    private static final class Icon extends View {
        private final Align how;
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        Icon(PreludeUi ui, Align how, int color) {
            super(ui.ctx);
            this.how = how;
            pen.setColor(color);
        }

        private void bar(Canvas c, float x, float y, float w, float h) {
            c.drawRoundRect(x, y, x+w, y+h, 1, 1, pen);
        }

        @Override protected void onDraw(Canvas c) {
            c.save();
            c.scale(getWidth()/24f, getHeight()/24f);
            if (how == Align.TOP || how == Align.CENTER_Y || how == Align.BOTTOM ||
                    how == Align.HEIGHTS || how == Align.EVEN_Y) {
                c.rotate(90, 12, 12);
            }
            switch (how) {
                case LEFT: case TOP:
                    bar(c, 2, 2, 2, 20); bar(c, 6, 5, 16, 5); bar(c, 6, 14, 10, 5); break;
                case RIGHT: case BOTTOM:
                    bar(c, 20, 2, 2, 20); bar(c, 2, 5, 16, 5); bar(c, 8, 14, 10, 5); break;
                case CENTER_X: case CENTER_Y:
                    bar(c, 11, 1, 2, 22); bar(c, 2, 5, 20, 5); bar(c, 6, 14, 12, 5); break;
                case WIDTHS: case HEIGHTS:
                    bar(c, 2, 3, 2, 18); bar(c, 20, 3, 2, 18);
                    bar(c, 6, 5, 12, 4); bar(c, 6, 12, 12, 7); break;
                case BOTH:
                    bar(c, 3, 3, 8, 8); bar(c, 13, 3, 8, 8);
                    bar(c, 3, 13, 8, 8); bar(c, 13, 13, 8, 8); break;
                default:
                    bar(c, 2, 4, 4, 16); bar(c, 10, 6, 4, 12); bar(c, 18, 4, 4, 16);
            }
            c.restore();
        }
    }
}
