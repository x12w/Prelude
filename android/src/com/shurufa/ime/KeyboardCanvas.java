package com.shurufa.ime;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.ViewConfiguration;

import java.util.ArrayList;
import java.util.List;

import static com.shurufa.ime.KeyboardLayout.Box;

/** 叠加在真实键盘上的编辑手势层。移动和缩放只在松开时提交一次，可以整步撤销。 */
final class KeyboardCanvas {
    interface Host {
        void selectCell(String id);
        void selectBatch(List<String> keys);
        void commitEdit(KeyboardLayout next);
        void hint(String message);
        KeyboardFit fit(KeyboardLayout page);
    }

    private final KeyboardView view;
    private final Host host;
    private final PreludeUi ui;
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final int slop;
    private KeyboardLayout base, preview;
    private KeyboardSplit projection;
    private KeyboardFit fit;
    private List<String> adding;
    private final int[] screen=new int[2];
    private boolean inside;
    private int insertY;
    private List<String> selected, beforeSweep;
    private boolean modules, symbols, multiple, dragging, resizing, reverseX, reverseY, showHandle;
    private boolean sweeping;
    private String pressed;
    private int lastX, lastY;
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

    void bind(KeyboardLayout page, String selection, boolean group, boolean mapping, List<String> batch) {
        base = page;
        if (projection!=null && projection.source!=page) projection=null;
        fit=host.fit(page);
        railSlot = mapping && KeyboardSymbols.rail(selection) ? selection.charAt(1) - '0' : -1;
        String id = railSlot >= 0 ? KeyboardLayout.RAIL : selection;
        multiple = batch != null && !mapping;
        modules = group && !mapping && !multiple;
        symbols = mapping;
        selected = multiple ? batch : KeyboardEdit.select(base, id, modules);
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

    /** Convert raw screen coordinates so a palette beside or above the keyboard
     * works with a narrowed or right-aligned preview. Never resize it mid-drag. */
    KeyboardLayout drag(KeyboardLibrary.Item item,float rawX,float rawY) {
        view.getLocationOnScreen(screen);
        if (projection==null) projection=view.editorProjection(base);
        int x=sourceX(rawX-screen[0],rawY-screen[1]), y=view.canvasY(rawY-screen[1]);
        inside=x>=0 && y>=0 && x<KeyboardLayout.WIDTH && y<base.height();
        KeyboardLayout next=inside ? item.drop(base,x,y,fit) : null;
        if (next!=null && next.rows!=base.rows) insertY=KeyboardPacking.cut(base,y);
        dragging=inside;
        adding=inside ? item.keys : null;
        ghost=inside && next==null ? new Box(KeyboardEdit.clamp(x-54,0,KeyboardLayout.WIDTH-108),
                KeyboardEdit.clamp(y-50,0,base.height()-100),108,100) : null;
        boolean wasShowing=preview!=null && preview.rows==base.rows;
        if (next!=null && next.rows==base.rows) view.showDraft(next);
        else if (wasShowing) view.showDraft(base);
        preview=next;
        view.invalidate();
        return next;
    }

    boolean overBoard() { return inside; }

    private void guide(Canvas c,KeyboardLayout page,List<String> keys,Box target) {
        // Show an alignment line only when the moving group actually shares
        // an edge or a centre with another key. Limit the stroke to the span.
        Box xMate=null, yMate=null;
        int x=0,y=0;
        for (String id:page.cells.keySet()) {
            if (keys.contains(id)) continue;
            Box b=page.cells.get(id);
            if (xMate==null) {
                if (target.x==b.x || target.x==b.right()) { xMate=b; x=target.x; }
                else if (target.right()==b.right() || target.right()==b.x) { xMate=b; x=target.right(); }
                else if (Math.abs(target.x*2+target.w-2*b.x-b.w)<=1) { xMate=b; x=target.x+target.w/2; }
            }
            if (yMate==null) {
                if (target.y==b.y || target.y==b.bottom()) { yMate=b; y=target.y; }
                else if (target.bottom()==b.bottom() || target.bottom()==b.y) { yMate=b; y=target.bottom(); }
                else if (Math.abs(target.y*2+target.h-2*b.y-b.h)<=1) { yMate=b; y=target.y+target.h/2; }
            }
            if (xMate!=null && yMate!=null) break;
        }
        pen.setStyle(Paint.Style.STROKE);
        pen.setColor((ui.accent&0xffffff)|0xb0000000);
        pen.setStrokeWidth(ui.px(1));
        if (xMate!=null) {
            Box span=xMate.union(target);
            view.cellRect(new Box(x,span.y,0,span.h),rect);
            c.drawLine(rect.left,rect.top,rect.left,rect.bottom,pen);
        }
        if (yMate!=null) {
            Box span=yMate.union(target);
            view.cellRect(new Box(span.x,y,span.w,0),rect);
            c.drawLine(rect.left,rect.top,rect.right,rect.top,pen);
        }
    }

    void draw(Canvas c) {
        if (base==null || selected==null) return;
        KeyboardLayout visible = preview==null || preview.rows!=base.rows ? base : preview;
        int accent = ui.accent;
        if (dragging && !sweeping) {
            pen.setStyle(Paint.Style.FILL);
            pen.setColor((accent & 0xffffff) | 0x48000000);
            view.cellRect(new Box(0, 0, KeyboardLayout.WIDTH, visible.height()), rect);
            for (int x = 1; x < 20; x++) for (int y = 1; y < visible.rows * 2; y++)
                c.drawCircle(rect.left + rect.width() * x / 20, rect.top + rect.height() * y / (visible.rows * 2), ui.px(1), pen);
            if (ghost != null) outline(c, ghost, ui.danger, true);
        }
        showHandle = false;
        if (!symbols) {
            for (String key:visible.cells.keySet()) {
                Box b=visible.cells.get(key);
                if (!fit.fits(key,b)) outline(c,b,ui.danger,true);
            }
        }
        if (adding!=null) {
            if (preview!=null && preview.rows!=base.rows) {
                view.cellRect(new Box(0,insertY,KeyboardLayout.WIDTH,0),rect);
                pen.setColor(accent);
                pen.setStrokeWidth(ui.px(3));
                c.drawLine(rect.left,rect.top,rect.right,rect.top,pen);
            } else if (preview!=null) {
                guide(c,visible,adding,KeyboardEdit.bounds(visible,adding));
                for (String key:adding) outline(c,visible.cells.get(key),accent,true);
            }
            return;
        }
        Box bounds = KeyboardEdit.bounds(visible, selected);
        if (bounds == null) return;
        if (dragging && !sweeping && preview!=null) guide(c,visible,selected,bounds);
        if (multiple) {
            // 逐键标出离散选区，不能让选区中的空洞看起来也被选中了。
            for (String key : selected) {
                Box b=visible.cells.get(key);
                outline(c,b,fit.fits(key,b)?accent:ui.danger,true);
            }
            view.cellRect(bounds, rect);
            rect.inset(ui.px(1), ui.px(1));
        } else if (selected.size() > 1) {
            pen.setStyle(Paint.Style.FILL);
            pen.setColor((accent & 0xffffff) | 0x28000000);
            for (String key : selected) {
                view.cellRect(visible.cells.get(key), rect);
                rect.inset(ui.px(2), ui.px(2));
                c.drawRoundRect(rect, ui.px(10), ui.px(10), pen);
            }
        }
        if (!multiple) outline(c,bounds,selected.size()==1 && !fit.fits(selected.get(0),bounds) ? ui.danger : accent,
                selected.size()==1);
        if (symbols || sweeping) return;
        if (!dragging) {
            reverseX = bounds.x > KeyboardLayout.WIDTH - bounds.right();
            reverseY = bounds.y > visible.height() - bounds.bottom();
        }
        // 只在真实选中的角上绘制拖柄，避免挡住选区外的按键。
        if (multiple && !selected.contains(visible.at(reverseX ? bounds.x : bounds.right() - 1,
                reverseY ? bounds.y : bounds.bottom() - 1))) return;
        showHandle = true;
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
            pressed = null;
            sweeping = false;
            projection=view.editorProjection(base);
            resizing = showHandle && !symbols && !selected.isEmpty() &&
                    Math.hypot(downX - handleX, downY - handleY) < ui.px(12);
            if (!resizing) {
                String hit = base.at(sourceX(downX,downY), view.canvasY(downY));
                if (hit == null) { pointer = -1; return true; }
                if (symbols && hit.equals(KeyboardLayout.RAIL)) {
                    // The radicals are fixed. Only the punctuation of the nine-key bar is a mapping.
                    if (!base.symbols.supports("R0",KeyboardSymbols.TAP)) { pointer = -1; return true; }
                    hit = "R" + view.editRailSlot(downY);
                }
                pressed = hit;
                if (multiple) {
                    // 从未选键起手可滑过连续加选；从已选键起手可整体拖动，轻点才取消选中。
                    sweeping = !selected.contains(hit);
                    if (sweeping) {
                        beforeSweep = selected;
                        selected = new ArrayList<>(selected);
                        selected.add(hit);
                        lastX = sourceX(downX,downY);
                        lastY = view.canvasY(downY);
                        view.invalidate();
                    }
                } else host.selectCell(hit);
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
            if (dragging) {
                if (sweeping) {
                    int px=sourceX(x,y);
                    if (px>=0) sweep(px,view.canvasY(y));
                }
                else updateDrag(x, y);
            }
        }
        if (action == MotionEvent.ACTION_UP) {
            KeyboardLayout finalPage = preview;
            boolean failed = dragging && !sweeping && preview == null;
            String toggle = multiple && !sweeping && !dragging ? pressed : null;
            List<String> batch = sweeping ? selected : null;
            finish();
            view.invalidate();
            if (batch != null) host.selectBatch(batch);
            else if (toggle != null) host.selectCell(toggle);
            else if (finalPage != null) host.commitEdit(finalPage);
            else if (failed) host.hint(resizing ? I18n.t("已到可调范围") : I18n.t("此处放不下，试试交换其他按键"));
        }
        return true;
    }

    private void sweep(int x, int y) {
        // 快速滑动时两次触摸事件之间可能隔了好几个键。
        int steps = 1 + Math.max(Math.abs(x - lastX), Math.abs(y - lastY)) / 24;
        int count = selected.size();
        for (int i = 1; i <= steps; i++) {
            String hit = base.at(lastX + (x - lastX) * i / steps, lastY + (y - lastY) * i / steps);
            if (hit != null && !selected.contains(hit)) selected.add(hit);
        }
        // 手势中仅重绘选区。宽高上限的求解和控件重建等到松手再做一次。
        if (selected.size() != count) view.invalidate();
        lastX = x;
        lastY = y;
    }

    private int sourceX(float x,float y) {
        int raw=view.canvasX(x);
        return projection==null ? raw : projection.sourceX(raw,view.canvasY(y));
    }

    private void updateDrag(float x, float y) {
        if (projection!=null && projection.gap(view.canvasX(x))) {
            // Keep a drag alive across the seam but never drop at the left edge
            // or commit the last valid size when the pointer ends in the gap.
            if (preview!=null) view.showDraft(base);
            preview=null;
            ghost=null;
            view.invalidate();
            return;
        }
        int dx = sourceX(x,y)-sourceX(downX,downY);
        int dy = view.canvasY(y) - view.canvasY(downY);
        KeyboardLayout next;
        if (resizing) {
            int dw = Math.abs(x - downX) < slop ? 0 : reverseX ? -dx : dx;
            int dh = Math.abs(y - downY) < slop ? 0 : reverseY ? -dy : dy;
            next = KeyboardEdit.resizeToFit(base, selected, origin.w + dw, origin.h + dh);
        } else {
            int px=sourceX(x,y),py=view.canvasY(y);
            boolean outside=px<0 || py<0 || px>=KeyboardLayout.WIDTH || py>=base.height();
            if (outside) next=null;
            else if (multiple) {
                next=KeyboardEdit.move(base,selected,dx,dy);
                String hit=base.at(px,py);
                if (next==null && hit!=null) next=KeyboardEdit.swapBatch(base,selected,pressed,hit);
            } else next=KeyboardLibrary.move(base,selected,pressed,px,py,dx,dy,modules,fit);
        }
        ghost = next == null && !resizing ? origin.offset(dx, dy) : null;
        if (next != null || preview != null) view.showDraft(next == null ? base : next);
        preview = next;
        view.invalidate();
    }

    void cancel() {
        if (preview != null) view.showDraft(base);
        if (sweeping) selected = beforeSweep;
        finish();
        view.invalidate();
    }

    private void finish() {
        pointer = -1;
        projection=null;
        adding=null;
        inside=false;
        preview = null;
        ghost = null;
        dragging = false;
        sweeping = false;
        beforeSweep = null;
        pressed = null;
        origin = null;
    }
}
