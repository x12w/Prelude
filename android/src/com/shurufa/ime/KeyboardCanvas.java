package com.shurufa.ime;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.ViewConfiguration;

import java.util.List;

import static com.shurufa.ime.KeyboardLayout.Box;

/** 叠加在真实键盘上的编辑手势层。移动和缩放只在松开时提交一次，可以整步撤销。 */
final class KeyboardCanvas {
    interface Host {
        void selectCell(String id);
        void commitEdit(KeyboardLayout next);
        void hint(String message);
    }

    private final KeyboardView view;
    private final Host host;
    private final PreludeUi ui;
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final int slop;
    private KeyboardLayout base, preview;
    private List<String> selected;
    private boolean modules, symbols, dragging, resizing, reverseX, reverseY;
    private int railSlot = -1;
    private float downX, downY, handleX, handleY;
    private int pointer = -1;
    private Box origin, ghost;

    KeyboardCanvas(KeyboardView view, PreludeUi ui, Host host) {
        this.view = view;
        this.ui = ui;
        this.host = host;
        slop = ViewConfiguration.get(ui.ctx).getScaledTouchSlop();
        pen.setStrokeCap(Paint.Cap.ROUND);
    }

    void bind(KeyboardLayout page, String selection, boolean group, boolean mapping) {
        base = page;
        railSlot = mapping && KeyboardSymbols.rail(selection) ? selection.charAt(1) - '0' : -1;
        String id = railSlot >= 0 ? KeyboardLayout.RAIL : selection;
        modules = group && !mapping;
        symbols = mapping;
        selected = KeyboardEdit.select(base, id, modules);
        view.invalidate();
    }

    int railSlot() { return railSlot; }

    private void outline(Canvas c, Box box, int color, boolean fill) {
        view.cellRect(box, rect);
        rect.inset(ui.px(1), ui.px(1));
        int radius = ui.px(11);
        if (fill) {
            pen.setStyle(Paint.Style.FILL);
            pen.setColor((color & 0xffffff) | 0x23000000);
            c.drawRoundRect(rect, radius, radius, pen);
        }
        pen.setStyle(Paint.Style.STROKE);
        pen.setColor(color);
        pen.setStrokeWidth(ui.px(2));
        c.drawRoundRect(rect, radius, radius, pen);
    }

    void draw(Canvas c) {
        KeyboardLayout visible = preview == null ? base : preview;
        int accent = ui.accent;
        if (dragging) {
            pen.setStyle(Paint.Style.FILL);
            pen.setColor((accent & 0xffffff) | 0x48000000);
            view.cellRect(new Box(0, 0, KeyboardLayout.WIDTH, visible.height()), rect);
            for (int x = 1; x < 20; x++) for (int y = 1; y < visible.rows * 2; y++)
                c.drawCircle(rect.left + rect.width() * x / 20, rect.top + rect.height() * y / (visible.rows * 2), ui.px(1), pen);
            if (ghost != null) outline(c, ghost, ui.danger, true);
        }
        if (selected.isEmpty()) return;
        Box bounds = KeyboardEdit.bounds(visible, selected);
        if (selected.size() > 1) {
            pen.setStyle(Paint.Style.FILL);
            pen.setColor((accent & 0xffffff) | 0x28000000);
            for (String key : selected) {
                view.cellRect(visible.cells.get(key), rect);
                rect.inset(ui.px(2), ui.px(2));
                c.drawRoundRect(rect, ui.px(10), ui.px(10), pen);
            }
        }
        outline(c, bounds, accent, selected.size() == 1);
        if (symbols) return;
        if (!dragging) {
            reverseX = bounds.x > KeyboardLayout.WIDTH - bounds.right();
            reverseY = bounds.y > visible.height() - bounds.bottom();
        }
        float inset = ui.px(5);
        handleX = reverseX ? rect.left + inset : rect.right - inset;
        handleY = reverseY ? rect.top + inset : rect.bottom - inset;
        pen.setStyle(Paint.Style.FILL);
        pen.setColor(ui.surface);
        c.drawCircle(handleX, handleY, ui.px(7), pen);
        pen.setColor(accent);
        c.drawCircle(handleX, handleY, ui.px(5), pen);
    }

    boolean touch(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
            cancel();
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) {
            downX = event.getX(); downY = event.getY();
            pointer = event.getPointerId(0);
            dragging = false;
            resizing = !symbols && !selected.isEmpty() &&
                    Math.hypot(downX - handleX, downY - handleY) < ui.px(12);
            if (!resizing) {
                String hit = base.at(view.canvasX(downX), view.canvasY(downY));
                if (hit == null) { pointer = -1; return true; }
                if (symbols && hit.equals(KeyboardLayout.RAIL)) {
                    hit = "R" + view.editRailSlot(downY);
                }
                host.selectCell(hit);
            }
            if (symbols) { pointer = -1; return true; }
            origin = KeyboardEdit.bounds(base, selected);
            return true;
        }
        if (pointer == -1 || origin == null) return true;
        int index = event.findPointerIndex(pointer);
        if (index < 0) { cancel(); return true; }
        float x = event.getX(index), y = event.getY(index);
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
            if (Math.hypot(x - downX, y - downY) > slop) dragging = true;
            if (dragging) updateDrag(x, y);
        }
        if (action == MotionEvent.ACTION_UP) {
            KeyboardLayout finalPage = preview;
            boolean failed = dragging && preview == null;
            finish();
            if (finalPage != null) host.commitEdit(finalPage);
            else if (failed) host.hint(resizing ? "已到可调范围" : "此处放不下，试试交换其他按键");
        }
        return true;
    }

    private void updateDrag(float x, float y) {
        int dx = view.canvasX(x) - view.canvasX(downX);
        int dy = view.canvasY(y) - view.canvasY(downY);
        KeyboardLayout next;
        if (resizing) {
            int dw = Math.abs(x - downX) < slop ? 0 : reverseX ? -dx : dx;
            int dh = Math.abs(y - downY) < slop ? 0 : reverseY ? -dy : dy;
            next = KeyboardEdit.resizeToFit(base, selected, origin.w + dw, origin.h + dh);
        } else {
            next = KeyboardEdit.move(base, selected, dx, dy);
            if (next == null) {
                String target = base.at(view.canvasX(x), view.canvasY(y));
                if (target != null && !selected.contains(target))
                    next = KeyboardEdit.swap(base, selected, KeyboardEdit.select(base, target, modules));
            }
        }
        ghost = next == null && !resizing ? origin.offset(dx, dy) : null;
        if (next != null || preview != null) view.showDraft(next == null ? base : next);
        preview = next;
        view.invalidate();
    }

    void cancel() {
        if (preview != null) view.showDraft(base);
        finish();
        view.invalidate();
    }

    private void finish() {
        pointer = -1;
        preview = null;
        ghost = null;
        dragging = false;
        origin = null;
    }
}
