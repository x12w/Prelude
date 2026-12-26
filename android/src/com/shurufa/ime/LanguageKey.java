package com.shurufa.ime;

import java.util.Collections;
import static com.shurufa.ime.KeyboardLayout.*;

/** 按切换语言键时保持其位置。临时布局不参与保存，编辑和新输入框仍按各自设置打开。 */
final class LanguageKey {
    private LanguageKey() { }
    private static final String ID = "LANG";

    private static float centerX(Box b) { return b.x + b.w / 2f; }
    private static float fromBottom(KeyboardLayout page, Box b) {
        return (page.height() - b.y - b.h / 2f) / ROW;
    }

    static KeyboardLayout align(KeyboardLayout source, KeyboardLayout target, int available, float dp) {
        return align(source, target, available, dp, Integer.MAX_VALUE);
    }

    static KeyboardLayout align(KeyboardLayout source, KeyboardLayout target, int available, float dp, int limit) {
        return align(source,target,available,dp,limit,1);
    }

    static KeyboardLayout align(KeyboardLayout source, KeyboardLayout target, int available, float dp, int limit,
                                int commonRows) {
        if (source == null || source.mode.equals(target.mode)) return target;
        Box a = source.cells.get(ID), b = target.cells.get(ID);
        if (a == null || b == null) return target;
        KeyboardSize from = source.size, to = target.size;
        // Align a temporary target against the same usability budget as the
        // canvas. Its final width/height may borrow the previous keyboard's
        // settings, so reserve the narrowest of the two at the start.
        int dpWidth=available>0 ? Math.max(1,Math.round(available/dp)) : 360;
        int dpHeight=limit==Integer.MAX_VALUE ? 800 : Math.round(limit/dp)+60;
        KeyboardSize budget=new KeyboardSize(KeyboardSize.MIN_ROW,Math.min(from.width,to.width),0,KeyboardSize.CENTER);
        KeyboardFit fit=new KeyboardFit(target,budget,dpWidth,dpHeight,commonRows);
        int width = to.width, align = to.align;
        int x = Math.round(centerX(a));
        if (available > 2 * KeyboardSize.PAD * dp && (from.width != width || from.align != align)) {
            int old = from.pixelsWide(available, dp), next = to.pixelsWide(available, dp);
            float pads = 2 * KeyboardSize.PAD * dp;
            float ax = from.leftInset(available - old) + centerX(a) * (old - pads) / WIDTH;
            int logical = Math.round((ax - to.leftInset(available - next)) * WIDTH / (next - pads));
            // 若原触点落在新键盘外，本次借用起始宽度，避免按键被裁掉。
            if (logical < fit.width(ID)/2 || logical > WIDTH - fit.width(ID)/2) {
                width = from.width; align = from.align;
            } else x = logical;
        }
        int row = to.row;
        // 与 KeyboardDock 共用可见行高和留白。横屏下偏好值可能已超过窗口高度。
        int used = KeyboardSize.BAR + 2 * KeyboardSize.PAD;
        int sourceRows=Math.max(commonRows,source.rows), targetRows=Math.max(commonRows,target.rows);
        float startRow = from.rowPixels(sourceRows, dp, limit);
        float bottom = (from.dockBottom(sourceRows,startRow,dp,limit)
                + startRow * fromBottom(source, a)) / dp;
        float cap = Math.max(20, (limit / dp - used) / targetRows);
        float visible = Math.min(cap, row);
        float offset = fromBottom(target, b);
        if (bottom < visible * fit.height(ID) / (2f * ROW)) {
            row = from.row;
            visible = Math.min(cap, row);
        }
        int alignmentRows=1;
        int room = KeyboardEdit.clamp((int)(limit / dp - used - visible * targetRows), 0, KeyboardSize.MAX_BOTTOM);
        int gap = KeyboardEdit.clamp(Math.round(bottom - visible * offset), 0, room);
        if (Math.abs(bottom-gap-visible*offset)>.5f && Math.abs(offset-fromBottom(source,a))<.01f) {
            // Before squeezing a single target, try the source row height and
            // available inset. This also covers a short window after a taller
            // keyboard with an extra strip has set the apparent row height.
            float borrowed=Math.min(cap,startRow/dp);
            int room2=KeyboardEdit.clamp((int)(limit/dp-used-borrowed*targetRows),0,KeyboardSize.MAX_BOTTOM);
            int gap2=KeyboardEdit.clamp(Math.round(bottom-borrowed*offset),0,room2);
            if (Math.abs(bottom-gap2-borrowed*offset)<=.5f) {
                if (borrowed<Math.min(cap,from.row)) alignmentRows=Math.max(sourceRows,from.alignmentRows);
                row=from.row;
                visible=borrowed;
                room=room2;
                gap=gap2;
            }
        }
        int y = Math.round(target.height() - (bottom - gap) * ROW / visible);
        if (fromBottom(source, a) > target.rows) y = fit.height(ID)/2;
        int dx = x - Math.round(centerX(b)), dy = y - b.y - b.h/2;
        if (dx == 0 && dy == 0 && width == to.width && align == to.align && gap == to.bottom && row == to.row && alignmentRows==to.alignmentRows)
            return target;
        KeyboardLayout out = place(target,x,y,fit);
        // 目标行可能容不下原触点右边的所有键。仍然放不下时，仅这次切换沿用起始宽度。
        if (error(out, false, x) > .5f && (width != from.width || align != from.align)) {
            int original = Math.round(centerX(a));
            KeyboardLayout alternative = place(target,original,y,fit);
            if (error(alternative, false, original) <= .5f) {
                out = alternative;
                x=original;
                width = from.width;
                align = from.align;
            }
        }
        float pinned = fromBottom(out, out.cells.get(ID));
        gap = KeyboardEdit.clamp(Math.round(bottom - visible * pinned), 0, room);
        if (Math.abs(bottom - gap - visible * pinned) > .5f) {
            // 当留白不足以弥补极端行高差时，选一个能放下按键且最接近原中心的行高。
            int adjusted = KeyboardEdit.clamp(Math.round((bottom - gap) / pinned),
                    KeyboardSize.MIN_ROW, KeyboardSize.MAX_ROW);
            if (Math.abs(bottom - gap - Math.min(cap, adjusted)*pinned) < Math.abs(bottom - gap - visible*pinned)) {
                row = adjusted;
                visible = Math.min(cap, row);
                room = KeyboardEdit.clamp((int)(limit / dp - used - visible * targetRows), 0, KeyboardSize.MAX_BOTTOM);
                gap = KeyboardEdit.clamp(Math.round(bottom - visible * pinned), 0, room);
            }
        }
        // At the height cap even a tiny upward correction runs out of inset.
        // Shorten the rows just enough to make room, keeping the pinned cells.
        if (bottom-gap-visible*pinned>.5f && limit!=Integer.MAX_VALUE && targetRows>pinned) {
            int pitch=(int)Math.floor((limit/dp-used-bottom)/(targetRows-pinned));
            if (pitch>=KeyboardSize.MIN_ROW && pitch<visible) {
                int inset=Math.round(bottom-pitch*pinned);
                if (inset>=0 && inset<=KeyboardSize.MAX_BOTTOM) {
                    out.size=new KeyboardSize(pitch,width,inset,align);
                    return out;
                }
            }
        }
        // A one-row handwriting palette can leave its switch between two
        // dense rows in a much taller keyboard. Reserve one row of inset, then
        // use a whole row centre. The shared controls keep their usable height.
        if (Math.abs(bottom-gap-visible*pinned)>.5f && limit!=Integer.MAX_VALUE) {
            KeyboardLayout spare=withInset(target,x,bottom,width,align,row,targetRows,limit/dp);
            if (spare!=null) return spare;
        }
        out.size = new KeyboardSize(row,width,gap,align,alignmentRows);
        return out;
    }

    private static KeyboardLayout withInset(KeyboardLayout target,int x,float bottom,int width,int align,
                                            int row,int rows,float limit) {
        int used=KeyboardSize.BAR+2*KeyboardSize.PAD;
        KeyboardFit fit=new KeyboardFit(target,272,240,1);
        for (int budget=rows+1;budget<=rows+2;budget++) {
            float pitch=Math.min(row,Math.max(20,(limit-used)/budget));
            int room=KeyboardEdit.clamp(Math.round(limit-used-pitch*rows),0,KeyboardSize.MAX_BOTTOM);
            if (room<=0) return null;
            for (int k=0;k<target.rows;k++) {
                int gap=Math.round(bottom-pitch*(k+.5f));
                if (gap<0) break;
                if (gap>room && gap-room>pitch*.25f) continue;
                int inset=Math.min(room,gap);
                int y=target.height()-Math.round((bottom-inset)*ROW/pitch);
                KeyboardLayout next=place(target,x,y,fit);
                if (error(next,false,x)>.5f || !fit.small(next).isEmpty()) continue;
                int adjusted=Math.round(bottom-pitch*fromBottom(next,next.cells.get(ID)));
                if (adjusted<0 || adjusted>room) continue;
                next.size=new KeyboardSize(row,width,adjusted,align,budget);
                return next;
            }
        }
        return null;
    }

    private static KeyboardLayout place(KeyboardLayout target, int x, int y, KeyboardFit fit) {
        // 跨行、跨列时先尝试与该位置的按键交换。手写区和侧栏只能通过共享空间调整。
        KeyboardLayout out = new KeyboardLayout(target);
        String hit = out.at(x, y);
        if (hit != null && !ID.equals(hit) && !PAD.equals(hit) && !RAIL.equals(hit)) {
            KeyboardLayout swap = KeyboardEdit.swap(out, Collections.singletonList(ID), Collections.singletonList(hit));
            if (swap!=null && fit.fits(ID,swap.cells.get(ID)) && fit.fits(hit,swap.cells.get(hit))) out=swap;
        }
        out = pin(pin(out,false,x,fit),true,y,fit);
        if (error(out, false, x) > .5f || error(out, true, y) > .5f) {
            KeyboardLayout alternative = pin(pin(new KeyboardLayout(target),false,x,fit),true,y,fit);
            if (error(alternative, false, x) + error(alternative, true, y)
                    < error(out, false, x) + error(out, true, y)) out = alternative;
        }
        return out;
    }

    static KeyboardLayout floating(KeyboardLayout source, KeyboardLayout target) {
        if (source == null || source.mode.equals(target.mode)) return target;
        Box b = source.cells.get(ID);
        if (b == null || !target.cells.containsKey(ID)) return target;
        KeyboardFit fit=new KeyboardFit(target,272,240,1);
        return place(target, Math.round(centerX(b)),
                Math.max(fit.height(ID)/2, Math.round(target.height()-fromBottom(source,b)*ROW)),fit);
    }

    /** 悬浮窗口可以平移。只在边缘容不下目标尺寸时限制宽高，用户再次拖动即解除。 */
    static final class Floating {
        private float x = -1, y;
        int left, top, width;
        float row;

        void capture(float cx, float cy) { x = cx; y = cy; }
        void clear() { x = -1; }
        boolean available() { return x >= 0; }

        void fit(Box key, int rows, int screenW, int screenH, int handle, float dp, int requestedW, float requestedRow) {
            float pad = KeyboardSize.PAD*dp;
            float fraction = centerX(key) / WIDTH;
            float horizontal = Math.min((x-pad)/fraction, (screenW-x-pad)/(1-fraction));
            int minWidth = Math.round(requestedW * KeyboardSize.MIN_WIDTH / 100f);
            width = Math.max(minWidth, Math.min(requestedW, Math.round(2*pad + horizontal)));
            left = KeyboardEdit.clamp(Math.round(x-pad-fraction*(width-2*pad)), 0, Math.max(0,screenW-width));

            float header = handle + KeyboardSize.BAR*dp;
            float before = (key.y+key.h/2f)/ROW;
            float vertical = Math.min((y-header-pad)/before, (screenH-y-pad)/(rows-before));
            row = Math.max(20*dp,Math.min(requestedRow,vertical));
            int height = (int)(header+2*pad+rows*row);
            top = KeyboardEdit.clamp(Math.round(y-header-pad-before*row),0,Math.max(0,screenH-height));
        }
    }

    private static float error(KeyboardLayout page, boolean vertical, int center) {
        Box b = page.cells.get(ID);
        return Math.abs(center - (vertical ? b.y + b.h / 2f : centerX(b)));
    }

    private static KeyboardLayout pin(KeyboardLayout page, boolean vertical, int center, KeyboardFit fit) {
        Box b = page.cells.get(ID);
        int size = vertical ? b.h : b.w;
        if (error(page, vertical, center) <= .5f) return page;
        int edge = Math.min(center, (vertical ? page.height() : WIDTH) - center);
        int min = vertical ? fit.height(ID) : fit.width(ID);
        size = Math.max(min, Math.min(size, 2 * edge));
        KeyboardLayout out = pinAtSize(page,vertical,center,size,fit);
        float off = error(out, vertical, center);
        if (off <= .5f || size == min) return out;
        KeyboardLayout compact = pinAtSize(page,vertical,center,Math.max(min,size-Math.round(2*off)),fit);
        return error(compact, vertical, center) < off ? compact : out;
    }

    private static KeyboardLayout pinAtSize(KeyboardLayout page, boolean vertical, int center, int size, KeyboardFit fit) {
        KeyboardLayout out = new KeyboardLayout(page);
        KeyboardFlow flow = new KeyboardFlow(out,vertical,Collections.singletonMap(ID,size),fit);
        if (!flow.pin(Collections.singletonMap(ID, 0), center - size/2)
                || !flow.apply(out) || out.geometryProblem() != null) return page;
        return out;
    }
}
