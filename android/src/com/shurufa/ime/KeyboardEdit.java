package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static com.shurufa.ime.KeyboardLayout.*;

/** 画布操作在副本上完成。无法放下时返回 null，保留原稿，拖动预览不会累计舍入误差。 */
final class KeyboardEdit {
    private KeyboardEdit() { }

    static String module(KeyboardLayout page, String id) {
        if (KeyboardLibrary.tool(id)!=null) return "工具栏";
        if (id.equals("LEFT") || id.equals("RIGHT")) return "光标键";
        if (KeyboardSymbols.shortcut(id)) return "快捷符号行";
        if (KeyboardSymbols.digit(id)) return "数字行";
        if (id.equals(PAD) || id.equals(RAIL)) return page.label(id);
        if (KeyboardSymbols.t9(id)) return "九宫格";
        if (KeyboardSymbols.stroke(id)) return "笔画键";
        if (page.mode.equals("zhuyin") && id.length()==1) {
            for (int i=0;i<Bopomofo.ROWS.length;i++) if (Bopomofo.ROWS[i].contains(id))
                return i==0 ? "字母上行" : i==1 ? "字母中行" : i==2 ? "字母第三行" : "字母下行";
        }
        if (id.equals(";")) return page.cells.containsKey("l") && page.cells.get("l").y==page.cells.get(";").y ? "字母中行" : "底栏";
        if (page.profile != null) {
            if (page.profile.table() && ("、".equals(id) || "。".equals(id))) {
                Box b=page.cells.get(id);
                if (b!=null && b.bottom()==page.height()) return "底栏";
            }
            String[] rows = page.profile.rows;
            for (int i=0; i<rows.length; i++) if (rows[i].contains(id))
                return i == 0 ? "字母上行" : i == rows.length-1 ? "字母下行" : i == 1 ? "字母中行" : "字母第三行";
            if (id.equals("SHIFT") || id.equals("DEL")) return page.profile.kana() || page.profile.keypad() ? "编辑键" : "字母下行";
            if (id.equals(page.profile.side())) return "编辑键";
        } else if (alphabetic(page.mode)) {
            if (id.equals("SHIFT") || id.equals("DEL") || id.equals("SEP") && SeparatorKey.position(page)==3)
                return "字母下行";
            if (KeyboardSymbols.letter(id)) {
                if (LINES[0].contains(id)) return "字母上行";
                if (LINES[1].contains(id)) return "字母中行";
                return "字母下行";
            }
        }
        if (id.equals("CLEAR") || id.equals("DEL") ||
                (id.equals("ENTER") && (page.mode.equals("fullhand") || page.railed()))) return "编辑键";
        if (page.mode.equals("fullhand") && (id.equals("LANG") || id.equals("SYM"))) return "切换键";
        return "底栏";
    }

    static List<String> select(KeyboardLayout page, String id, boolean group) {
        if (!page.cells.containsKey(id)) return Collections.emptyList();
        if (!group) return Collections.singletonList(id);
        String name = module(page, id);
        List<String> selected = new ArrayList<>();
        for (String key : page.cells.keySet()) if (module(page, key).equals(name)) selected.add(key);
        return selected;
    }

    static Box bounds(KeyboardLayout page, List<String> selected) {
        Box rect = null;
        for (String key : selected) {
            Box b = page.cells.get(key);
            if (b != null) rect = rect == null ? b : rect.union(b);
        }
        return rect;
    }

    /** 共用边界只换算一次，按比例缩放一组按键，包含组内的空白。 */
    private static void transform(KeyboardLayout result, List<String> keys, Box src, Box dest) {
        for (String id : keys) {
            Box b = result.cells.get(id);
            int left = Math.round((b.x - src.x) * dest.w / (float) src.w);
            int top = Math.round((b.y - src.y) * dest.h / (float) src.h);
            int right = Math.round((b.right() - src.x) * dest.w / (float) src.w);
            int bottom = Math.round((b.bottom() - src.y) * dest.h / (float) src.h);
            result.cells.put(id, new Box(dest.x + left, dest.y + top, right - left, bottom - top));
        }
    }

    static KeyboardLayout swap(KeyboardLayout page, List<String> keys, List<String> targets) {
        if (keys.isEmpty() || targets.isEmpty() || !Collections.disjoint(keys, targets)) return null;
        // A selection from the previous keyboard may no longer be present.
        if (!page.cells.keySet().containsAll(keys) || !page.cells.keySet().containsAll(targets)) return null;
        Box a = bounds(page, keys), b = bounds(page, targets);
        KeyboardLayout result = new KeyboardLayout(page);
        transform(result, keys, a, b);
        transform(result, targets, b, a);
        return result.geometryProblem() == null ? result : null;
    }

    static int clamp(int value, int min, int max) { return Math.max(min, Math.min(value, max)); }

    /** 吸附邻近矩形的边线。若吸附后反而冲突，继续尝试原来的落点。 */
    static KeyboardLayout move(KeyboardLayout page, List<String> keys, int dx, int dy) {
        Box box = bounds(page, keys);
        if (box == null) return null;
        int x = clamp(box.x + dx, 0, WIDTH - box.w), y = clamp(box.y + dy, 0, page.height() - box.h);
        int sx = x, sy = y, tx = 15, ty = 10;
        for (Map.Entry<String, Box> entry : page.cells.entrySet()) {
            if (keys.contains(entry.getKey())) continue;
            Box b = entry.getValue();
            for (int edge : new int[]{b.x, b.right(), b.x - box.w, b.right() - box.w, b.x + (b.w - box.w)/2}) {
                int dist = Math.abs(x - edge);
                if (dist < tx && edge >= 0 && edge + box.w <= WIDTH) { sx = edge; tx = dist; }
            }
            for (int edge : new int[]{b.y, b.bottom(), b.y - box.h, b.bottom() - box.h, b.y + (b.h - box.h)/2}) {
                int dist = Math.abs(y - edge);
                if (dist < ty && edge >= 0 && edge + box.h <= page.height()) { sy = edge; ty = dist; }
            }
        }
        KeyboardLayout result = new KeyboardLayout(page);
        for (int i = 0; i < 4; i++) {
            int mx = (i % 2 == 0 ? sx : x) - box.x, my = (i < 2 ? sy : y) - box.y;
            for (String id : keys) result.cells.put(id, page.cells.get(id).offset(mx, my));
            if (result.geometryProblem() == null) return result;
        }
        return null;
    }

    static KeyboardLayout resize(KeyboardLayout page, List<String> keys, int w, int h) {
        Box box = bounds(page, keys);
        if (box == null || w < 1 || w > WIDTH || h < 1 || h > page.height()) return null;
        KeyboardLayout result = new KeyboardLayout(page);
        if (box.w != w && !resizeAxis(result, keys, box, w, false)) return null;
        if (box.h != h && !resizeAxis(result, keys, bounds(result, keys), h, true)) return null;
        return result;
    }

    /** 手指可以拖过画布边缘。沿每个轴找到最近的可用尺寸，不让另一个方向的调整失效。 */
    static KeyboardLayout resizeToFit(KeyboardLayout page, List<String> keys, int w, int h) {
        Box box = bounds(page, keys);
        if (box == null) return null;
        w = clamp(w, 1, WIDTH);
        h = clamp(h, 1, page.height());
        KeyboardLayout direct = resize(page, keys, w, h);
        if (direct != null) return direct;
        KeyboardLayout out = page;
        for (int axis = 0; axis < 2; axis++) {
            int start = axis == 0 ? box.w : box.h;
            int delta = (axis == 0 ? w : h) - start;
            int lo = 0, hi = Math.abs(delta);
            KeyboardLayout best = out;
            while (lo < hi) {
                int mid = (lo + hi + 1) / 2;
                int n = start + Integer.signum(delta) * mid;
                KeyboardLayout attempt = resize(out, keys, axis == 0 ? n : bounds(out, keys).w,
                        axis == 1 ? n : box.h);
                if (attempt == null) hi = mid - 1;
                else { lo = mid; best = attempt; }
            }
            out = best;
        }
        return out;
    }

    private static int position(Box b, boolean vertical) { return vertical ? b.y : b.x; }
    private static int length(Box b, boolean vertical) { return vertical ? b.h : b.w; }
    private static int minimum(String id, boolean vertical) { return vertical ? minH(id) : minW(id); }

    /** 单键向所在行列的两侧借位，模块保持内部比例。跨行键参与所有相交行的分配。 */
    private static boolean resizeAxis(KeyboardLayout out, List<String> keys, Box box, int target, boolean vertical) {
        int start = position(box, vertical), old = length(box, vertical);
        int limit = vertical ? out.height() : WIDTH;
        Map<String, Integer> sizes = new HashMap<>(), offsets = new HashMap<>();
        for (String key : keys) {
            Box b = out.cells.get(key);
            if (b == null) return false;
            int a = position(b, vertical) - start;
            int p = Math.round(a * target / (float) old);
            int q = Math.round((a + length(b, vertical)) * target / (float) old);
            if (q-p < minimum(key, vertical)) return false;
            sizes.put(key, q-p);
            offsets.put(key, p);
        }
        KeyboardFlow flow = new KeyboardFlow(out, vertical, sizes);
        if (keys.size() > 1) {
            int at = old == limit ? (limit-target)/2 : Math.round(start * (limit-target) / (float) (limit-old));
            if (!flow.pin(offsets, at)) return false;
        }
        return flow.apply(out);
    }

    static List<String> line(KeyboardLayout page, String id, boolean column) {
        Box ref = page.cells.get(id);
        List<String> keys = new ArrayList<>();
        if (ref == null) return keys;
        int mid = position(ref, !column) + length(ref, !column)/2;
        for (Map.Entry<String, Box> item : page.cells.entrySet()) {
            Box b = item.getValue();
            int p = position(b,!column);
            if (p <= mid && mid < p + length(b,!column)) keys.add(item.getKey());
        }
        return keys;
    }

    /** 拖动多选中的一键到同形区域时按位置互换，避免把整组选项塞进一个键。 */
    static KeyboardLayout swapBatch(KeyboardLayout page, List<String> keys, String hit, String drop) {
        Box a = page.cells.get(hit), b = page.cells.get(drop);
        if (a == null || b == null || !keys.contains(hit) || hit.equals(drop)) return null;
        int dx = b.x+b.w/2-a.x-a.w/2, dy = b.y+b.h/2-a.y-a.h/2;
        KeyboardLayout out = new KeyboardLayout(page);
        LinkedHashSet<String> targets = new LinkedHashSet<>();
        for (String id : keys) {
            Box src = page.cells.get(id);
            if (src == null) return null;
            String dst = page.at(src.x + src.w/2 + dx, src.y + src.h/2 + dy);
            if (dst == null || !targets.add(dst)) return null;
            out.cells.put(id, page.cells.get(dst));
        }
        // 只移动一格时新旧区域有交集。按原来的行列顺序填回腾出的槽位，不覆盖选区内部的键。
        List<String> vacant = new ArrayList<>(), displaced = new ArrayList<>();
        for (String id : keys) if (!targets.contains(id)) vacant.add(id);
        for (String id : targets) if (!keys.contains(id)) displaced.add(id);
        if (vacant.size() != displaced.size()) return null;
        Comparator<String> order = new Comparator<String>() {
            public int compare(String x, String y) {
                Box a = page.cells.get(x), b = page.cells.get(y);
                return a.y != b.y ? Integer.compare(a.y, b.y) : Integer.compare(a.x, b.x);
            }
        };
        Collections.sort(vacant, order);
        Collections.sort(displaced, order);
        for (int i = 0; i < vacant.size(); i++) out.cells.put(displaced.get(i), page.cells.get(vacant.get(i)));
        return out.geometryProblem() == null ? out : null;
    }

    static int commonMin(List<String> keys, boolean vertical) {
        int min = 0;
        for (String key : keys) min = Math.max(min, minimum(key, vertical));
        return min;
    }

    static int average(KeyboardLayout page, List<String> keys, boolean vertical) {
        if (keys.isEmpty()) return 0;
        int sum = 0;
        for (String key : keys) sum += length(page.cells.get(key), vertical);
        return Math.max(commonMin(keys, vertical), sum / keys.size());
    }

    /** 批量设置每个键的宽或高，两条轴互不改写。 */
    static KeyboardLayout sizeEach(KeyboardLayout page, List<String> keys, int value, boolean vertical) {
        if (keys.isEmpty() || value < commonMin(keys,vertical) || value > (vertical ? page.height() : WIDTH)) return null;
        Map<String, Integer> sizes = new HashMap<>();
        for (String id : keys) {
            if (!page.cells.containsKey(id)) return null;
            sizes.put(id, value);
        }
        KeyboardLayout out = new KeyboardLayout(page);
        return new KeyboardFlow(page,vertical,sizes).apply(out) ? out : null;
    }

    static int sizeLimit(KeyboardLayout page, List<String> keys, boolean vertical) {
        int lo = commonMin(keys,vertical), hi = vertical ? page.height() : WIDTH;
        if (sizeEach(page, keys, lo, vertical) == null) return 0;
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            if (sizeEach(page,keys,mid,vertical) != null) lo = mid;
            else hi = mid-1;
        }
        return lo;
    }

    enum Align {
        LEFT("左对齐"), CENTER_X("水平居中"), RIGHT("右对齐"),
        TOP("顶对齐"), CENTER_Y("垂直居中"), BOTTOM("底对齐"),
        WIDTHS("等宽"), HEIGHTS("等高"), BOTH("同尺寸"),
        EVEN_X("水平等距"), EVEN_Y("垂直等距");
        final String title;
        Align(String name) { title = name; }
    }

    static KeyboardLayout align(KeyboardLayout page, List<String> keys, Align how) {
        if (keys.size() < 2 || !page.cells.keySet().containsAll(keys)) return null;
        if (how == Align.BOTH) {
            KeyboardLayout next = align(page,keys,Align.WIDTHS);
            return next == null ? null : align(next,keys,Align.HEIGHTS);
        }
        if (how == Align.WIDTHS || how == Align.HEIGHTS) {
            boolean y = how == Align.HEIGHTS;
            int n = average(page,keys,y);
            KeyboardLayout out = sizeEach(page,keys,n,y);
            return out != null ? out : sizeEach(page,keys,sizeLimit(page,keys,y),y);
        }
        final boolean y = how == Align.TOP || how == Align.BOTTOM || how == Align.CENTER_Y || how == Align.EVEN_Y;
        boolean even = how == Align.EVEN_X || how == Align.EVEN_Y;
        Box outer = bounds(page,keys);
        int span = length(outer,y);
        List<String> order = new ArrayList<>(keys);
        Collections.sort(order, new Comparator<String>() {
            public int compare(String a, String b) {
                return Integer.compare(position(page.cells.get(a), y), position(page.cells.get(b), y));
            }
        });
        Map<String, Integer> sizes = new HashMap<>(), offsets = new HashMap<>();
        int free = span;
        for (String id : order) {
            int n = length(page.cells.get(id),y);
            sizes.put(id,n);
            free -= n;
        }
        if (even && (free < 0 || order.size() < 3)) return null;
        int used = 0;
        for (int i = 0; i < order.size(); i++) {
            String id = order.get(i);
            int n = sizes.get(id), offset = 0;
            if (even) offset = used + Math.round(i*free / (float) (order.size()-1));
            else if (how == Align.RIGHT || how == Align.BOTTOM) offset = span-n;
            else if (how == Align.CENTER_X || how == Align.CENTER_Y) offset = (span-n)/2;
            offsets.put(id, offset);
            used += n;
        }
        KeyboardFlow flow = new KeyboardFlow(page,y,sizes);
        if (!flow.pin(offsets, position(outer,y))) return null;
        KeyboardLayout out = new KeyboardLayout(page);
        return flow.apply(out) ? out : null;
    }

    static KeyboardLayout remove(KeyboardLayout page, List<String> keys) {
        KeyboardLayout out = new KeyboardLayout(page);
        if (keys.size()==1 && keys.contains("SEP")) SeparatorKey.remove(out);
        else for (String key : keys) out.cells.remove(key);
        compactRows(out,page);
        return out;
    }

    /** Null means there is no complete empty row to reclaim. */
    static KeyboardLayout withoutEmptyRows(KeyboardLayout page) {
        if (page.rows<=page.baseRows()) return null;
        KeyboardLayout out=new KeyboardLayout(page);
        compactRows(out,null);
        return out.rows==page.rows ? null : out;
    }

    /** Follow actual cell edges. A row inserted below a resized group can
     * start between grid lines. An unrelated deletion must leave intentional
     * spaces alone, while the explicit clean-up may close every empty row. */
    private static void compactRows(KeyboardLayout out,KeyboardLayout before) {
        int y=0,removed=0;
        while (out.rows>out.baseRows() && y+ROW<=out.height()) {
            int next=y;
            for (Box b:out.cells.values())
                if (b.y<y+ROW && b.bottom()>y) next=Math.max(next,b.bottom());
            if (next!=y) { y=next; continue; }
            if (before!=null && free(before,new Box(0,y+removed,WIDTH,ROW))) {
                y+=ROW;
                continue;
            }
            for (Map.Entry<String,Box> e:out.cells.entrySet())
                if (e.getValue().y>=y+ROW) e.setValue(e.getValue().offset(0,-ROW));
            out.rows--;
            removed+=ROW;
        }
    }

    private static boolean free(KeyboardLayout page, Box box) {
        for (Box b : page.cells.values()) if (b.overlaps(box)) return false;
        return true;
    }

    private static boolean newRow(KeyboardLayout page) {
        if (page.rows >= page.baseRows() + 2) return false;
        for (Map.Entry<String, Box> e : page.cells.entrySet()) e.setValue(e.getValue().offset(0, ROW));
        page.rows++;
        return true;
    }

    /** 在顶部增加整行，已有同类单键时只补缺失的键，不创建重复的按键身份。 */
    static KeyboardLayout addStrip(KeyboardLayout page, boolean numbers) {
        List<String> keys = new ArrayList<>();
        String ids = numbers ? KeyboardSymbols.DIGITS : "12345678";
        for (int i = 0; i < ids.length(); i++) {
            String id = (numbers ? "D" : "K") + ids.charAt(i);
            if (!page.cells.containsKey(id)) keys.add(id);
        }
        if (keys.isEmpty()) return null;
        if (keys.size() < ids.length()) {
            // 补全已有行时先复用空位，避免仅缺一个数字却再加一整行。
            KeyboardLayout filled = add(page, keys);
            if (filled != null && filled.rows == page.rows) return filled;
        }
        KeyboardLayout out = new KeyboardLayout(page);
        if (!newRow(out)) return add(page, keys);
        for (int i = 0; i < keys.size(); i++) {
            int left = WIDTH * i / keys.size();
            out.cells.put(keys.get(i), new Box(left, 0, WIDTH * (i + 1) / keys.size() - left, ROW));
        }
        return out;
    }

    /** 优先放回原位，再找最近的空位。整批操作成功后才替换用户草稿。 */
    static KeyboardLayout add(KeyboardLayout page, List<String> keys) {
        return add(page,keys,KeyboardFit.reference(page));
    }

    static KeyboardLayout add(KeyboardLayout page,List<String> keys,KeyboardFit fit) {
        KeyboardLayout out = new KeyboardLayout(page);
        KeyboardLayout template = new KeyboardLayout(page.mode);
        for (String id : keys) {
            if (!page.allowed(id)) return null;
            if (out.cells.containsKey(id)) continue;
            if (id.equals("SEP") && SeparatorKey.place(out, page.mode.equals("t9") ? 2 : 1,fit)) continue;
            Box original = template.cells.get(id);
            if (original != null) original = original.offset(0, (out.rows - out.baseRows()) * ROW);
            else if (KeyboardSymbols.shortcut(id) || KeyboardSymbols.digit(id)) {
                String digits = KeyboardSymbols.shortcut(id) ? "12345678" : KeyboardSymbols.DIGITS;
                int width = WIDTH / digits.length(), top = 0;
                for (int i = 0; i < digits.length(); i++) {
                    Box sibling = out.cells.get(id.substring(0, 1) + digits.charAt(i));
                    if (sibling != null) { top = Math.min(out.height() - ROW, sibling.y); break; }
                }
                original = new Box(digits.indexOf(id.charAt(1)) * width, top, width, ROW);
            } else original = new Box(0, 0, 108, ROW);
            // A gap can be legal in a legacy file yet too small for a new
            // key. Never suggest a slot the current board check will reject.
            int minWidth=fit.width(id), minHeight=fit.height(id);
            if (original.w<minWidth || original.h<minHeight)
                original=new Box(original.x,original.y,Math.max(original.w,minWidth),Math.max(original.h,minHeight));
            Box slot=vacancy(out,original,minWidth,minHeight);
            if (slot==null && newRow(out)) slot=vacancy(out,original,minWidth,minHeight);
            if (slot == null) return null;
            out.cells.put(id, slot);
        }
        return out.geometryProblem() == null ? out : null;
    }

    private static Box vacancy(KeyboardLayout page, Box want, int minW, int minH) {
        if (want.x>=0 && want.y>=0 && want.right()<=WIDTH && want.bottom()<=page.height() && free(page,want)) return want;
        LinkedHashSet<Integer> xs = new LinkedHashSet<>(), ys = new LinkedHashSet<>();
        xs.add(0);
        ys.add(0);
        for (Box b : page.cells.values()) { xs.add(b.right()); ys.add(b.bottom()); }
        Box best = null;
        int score = Integer.MAX_VALUE;
        for (int x : xs) for (int y : ys) {
            if (x + minW > WIDTH || y + minH > page.height()) continue;
            int w = Math.min(want.w, WIDTH - x), h = Math.min(want.h, page.height() - y);
            if (!free(page, new Box(x, y, minW, minH))) continue;
            for (Box b : page.cells.values())
                if (b.y < y + minH && b.bottom() > y && b.x >= x) w = Math.min(w, b.x - x);
            for (Box b : page.cells.values())
                if (b.x < x + w && b.right() > x && b.y >= y) h = Math.min(h, b.y - y);
            if (w < minW || h < minH) continue;
            Box tryBox = new Box(x, y, w, h);
            int d = Math.abs(x - want.x) + Math.abs(y - want.y) * 2 + (want.w - w + want.h - h) * 4;
            if (d < score && free(page, tryBox)) { best = tryBox; score = d; }
        }
        return best;
    }
}
