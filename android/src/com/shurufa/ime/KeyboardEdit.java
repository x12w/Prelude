package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static com.shurufa.ime.KeyboardLayout.*;

/** 画布操作在副本上完成。无法放下时返回 null，保留原稿，拖动预览不会累计舍入误差。 */
final class KeyboardEdit {
    private KeyboardEdit() { }

    static String module(KeyboardLayout page, String id) {
        if (KeyboardSymbols.shortcut(id)) return "快捷符号行";
        if (KeyboardSymbols.digit(id)) return "数字行";
        if (id.equals(PAD) || id.equals(RAIL)) return page.label(id);
        if (KeyboardSymbols.t9(id)) return "九宫格";
        if (alphabetic(page.mode)) {
            if (id.equals("SHIFT") || id.equals("DEL")) return "字母下行";
            if (KeyboardSymbols.letter(id)) {
                if (LINES[0].contains(id)) return "字母上行";
                if (LINES[1].contains(id)) return "字母中行";
                return "字母下行";
            }
        }
        if (id.equals("CLEAR") || id.equals("DEL") ||
                (id.equals("ENTER") && (page.mode.equals("fullhand") || page.mode.equals("t9")))) return "编辑键";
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
            for (int edge : new int[]{b.x, b.right(), b.x - box.w, b.right() - box.w}) {
                int dist = Math.abs(x - edge);
                if (dist < tx && edge >= 0 && edge + box.w <= WIDTH) { sx = edge; tx = dist; }
            }
            for (int edge : new int[]{b.y, b.bottom(), b.y - box.h, b.bottom() - box.h}) {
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

    // 靠右或靠下的键固定外侧边。放大时只挪动被顶到的邻键，到达最小可点击尺寸后再传递给下一个邻键。
    private static boolean resizeAxis(KeyboardLayout out, List<String> keys, Box box, int length, boolean vertical) {
        int start = vertical ? box.y : box.x, old = vertical ? box.h : box.w;
        int limit = vertical ? out.height() : WIDTH;
        boolean reverse = start > limit - start - old;
        int at = reverse ? start + old - length : start;
        if (at < 0 || at + length > limit) return false;
        Box dest = vertical ? new Box(box.x, at, box.w, length) : new Box(at, box.y, length, box.h);
        transform(out, keys, box, dest);
        if (length > old) {
            ArrayList<String> queue = new ArrayList<>(keys);
            for (int i = 0; i < queue.size(); i++) {
                // 仅沿一个方向传播，每次至少推进一个边界。异常/破碎组不能形成无限循环。
                if (i > out.cells.size() * out.cells.size()) return false;
                String active = queue.get(i);
                Box a = out.cells.get(active);
                for (Map.Entry<String, Box> entry : out.cells.entrySet()) {
                    String id = entry.getKey();
                    Box b = entry.getValue();
                    if (keys.contains(id) || active.equals(id) || !b.overlaps(a)) continue;
                    int begin = vertical ? b.y : b.x, end = vertical ? b.bottom() : b.right();
                    int min = vertical ? minH(id) : minW(id);
                    if (reverse) {
                        end = vertical ? a.y : a.x;
                        begin = Math.min(begin, end - min);
                    } else {
                        begin = vertical ? a.bottom() : a.right();
                        end = Math.max(end, begin + min);
                    }
                    if (begin < 0 || end > limit) return false;
                    entry.setValue(vertical ? new Box(b.x, begin, b.w, end - begin) :
                            new Box(begin, b.y, end - begin, b.h));
                    queue.add(id);
                }
            }
        }
        return out.geometryProblem() == null;
    }

    static KeyboardLayout remove(KeyboardLayout page, List<String> keys) {
        KeyboardLayout out = new KeyboardLayout(page);
        for (String key : keys) out.cells.remove(key);
        // 删除整条附加行后收回空白。经过混排的画布只折叠完全空出的行。
        for (int y = 0; y < out.height() && out.rows > out.baseRows();) {
            Box row = new Box(0, y, WIDTH, ROW);
            if (!free(out, row)) { y += ROW; continue; }
            for (Map.Entry<String, Box> e : out.cells.entrySet())
                if (e.getValue().y > y) e.setValue(e.getValue().offset(0, -ROW));
            out.rows--;
        }
        return out;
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
        KeyboardLayout out = new KeyboardLayout(page);
        KeyboardLayout template = new KeyboardLayout(page.mode);
        for (String id : keys) {
            if (!page.allowed(id)) return null;
            if (out.cells.containsKey(id)) continue;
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
            Box slot = vacancy(out, original, minW(id), minH(id));
            if (slot == null && newRow(out)) slot = vacancy(out, original, minW(id), minH(id));
            if (slot == null) return null;
            out.cells.put(id, slot);
        }
        return out.geometryProblem() == null ? out : null;
    }

    private static Box vacancy(KeyboardLayout page, Box want, int minW, int minH) {
        if (free(page, want)) return want;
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
