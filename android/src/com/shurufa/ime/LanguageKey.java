package com.shurufa.ime;

import java.util.Collections;
import static com.shurufa.ime.KeyboardLayout.*;

/** 只在按中英切换时对齐返回键。临时布局不参与保存，编辑和新输入框仍按各自设置打开。 */
final class LanguageKey {
    private LanguageKey() { }
    private static final String ID = "LANG";

    private static float centerX(Box b) { return b.x + b.w / 2f; }
    private static float fromBottom(KeyboardLayout page, Box b) {
        return (page.height() - b.y - b.h / 2f) / ROW;
    }

    static KeyboardLayout align(KeyboardLayout source, KeyboardLayout target, int available, float dp) {
        if (source == null || source.mode.equals(target.mode)) return target;
        Box a = source.cells.get(ID), b = target.cells.get(ID);
        if (a == null || b == null) return target;
        KeyboardSize from = source.size, to = target.size;
        int width = to.width, align = to.align;
        int x = Math.round(centerX(a));
        if (available > 2 * KeyboardSize.PAD * dp && (from.width != width || from.align != align)) {
            int old = from.pixelsWide(available, dp), next = to.pixelsWide(available, dp);
            float pads = 2 * KeyboardSize.PAD * dp;
            float ax = from.leftInset(available - old) + centerX(a) * (old - pads) / WIDTH;
            int logical = Math.round((ax - to.leftInset(available - next)) * WIDTH / (next - pads));
            // 若原触点落在新键盘外，本次借用起始宽度，避免按键被裁掉。
            if (logical < minW(ID)/2 || logical > WIDTH - minW(ID)/2) {
                width = from.width; align = from.align;
            } else x = logical;
        }
        int row = to.row;
        float bottom = from.bottom + from.row * fromBottom(source, a);
        float offset = fromBottom(target, b);
        // 高度不同也按屏幕下边缘对齐。其余键仍按目标行高绘制。
        int gap = KeyboardEdit.clamp(Math.round(bottom - row * offset), 0, KeyboardSize.MAX_BOTTOM);
        if (bottom - gap < row * minH(ID) / (2f * ROW)) row = from.row;
        int y = Math.round(target.height() - (bottom - gap) * ROW / row);
        if (fromBottom(source, a) > target.rows) y = minH(ID)/2;
        int dx = x - Math.round(centerX(b)), dy = y - b.y - b.h/2;
        if (dx == 0 && dy == 0 && width == to.width && align == to.align && gap == to.bottom && row == to.row)
            return target;
        KeyboardLayout out = new KeyboardLayout(target);
        out.size = new KeyboardSize(row, width, gap, align);
        // 大跨度拖动过的切换键优先与落点交换。不能交换手写区、大空格等模块时只调整同一行。
        String hit = out.at(x, y);
        if (hit != null && !ID.equals(hit) && !PAD.equals(hit) && !RAIL.equals(hit)) {
            KeyboardLayout swap = KeyboardEdit.swap(out, Collections.singletonList(ID), Collections.singletonList(hit));
            if (swap != null) out = swap;
        }
        out = pin(out, false, x);
        return pin(out, true, y);
    }

    private static KeyboardLayout pin(KeyboardLayout page, boolean vertical, int center) {
        Box b = page.cells.get(ID);
        int size = vertical ? b.h : b.w;
        if (Math.abs(center - ((vertical ? b.y : b.x) + size / 2f)) <= 1) return page;
        int edge = Math.min(center, (vertical ? page.height() : WIDTH) - center);
        size = Math.max(vertical ? minH(ID) : minW(ID), Math.min(size, 2 * edge));
        KeyboardLayout out = new KeyboardLayout(page);
        KeyboardFlow flow = new KeyboardFlow(out, vertical, Collections.singletonMap(ID, size));
        if (!flow.pin(Collections.singletonMap(ID, 0), center - size/2)
                || !flow.apply(out) || out.geometryProblem() != null) return page;
        return out;
    }
}
