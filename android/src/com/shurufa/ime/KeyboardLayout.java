package com.shurufa.ime;

import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 停靠键盘的逻辑画布。宽 1080 格（同时整除十列和九键的 5.4 个单位），每行高 100 格。
 * 所有矩形都包含键间距，采用左闭右开区间。渲染、编辑与命中共用同一组边界。
 */
final class KeyboardLayout {
    static final int WIDTH = 1080, ROW = 100;
    static final String[] MODES = {"qwerty", "t9", "wubi", "hand", "fullhand", "english"};
    static final String[] NAMES = {"全键拼音", "九键拼音", "五笔", "手写", "全屏手写", "英文"};
    static final String[] LINES = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
    static final String[] T9_LETTERS = {"", "分词", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ"};
    static final String PAD = "PAD", RAIL = "RAIL";
    private static final String PREFIX = "keyboard_size_canvas_";
    private static final String[] BOTTOM = {"LANG", "SYM", "COMMA", "SPACE", "DOT", "ENTER"};
    private static final String[] FULL = {"LANG", "SYM", "COMMA", "SPACE", "DOT", "DEL", "CLEAR", "ENTER"};
    final String mode;
    final LinkedHashMap<String, Box> cells = new LinkedHashMap<>();
    final KeyboardSymbols symbols;
    KeyboardSize size;
    int rows;

    static final class Box {
        final int x, y, w, h;
        Box(int x, int y, int w, int h) { this.x = x; this.y = y; this.w = w; this.h = h; }
        int right() { return x + w; }
        int bottom() { return y + h; }
        boolean contains(int px, int py) { return px >= x && py >= y && px < right() && py < bottom(); }
        boolean overlaps(Box b) {
            return x < b.right() && b.x < right() && y < b.bottom() && b.y < bottom();
        }
        Box offset(int dx, int dy) { return new Box(x + dx, y + dy, w, h); }
        Box union(Box b) {
            int l = Math.min(x, b.x), t = Math.min(y, b.y);
            return new Box(l, t, Math.max(right(), b.right()) - l, Math.max(bottom(), b.bottom()) - t);
        }
        @Override public boolean equals(Object o) {
            if (!(o instanceof Box)) return false;
            Box b = (Box) o;
            return x == b.x && y == b.y && w == b.w && h == b.h;
        }
        @Override public int hashCode() { return ((x * 31 + y) * 31 + w) * 31 + h; }
    }

    KeyboardLayout(String mode) {
        this.mode = MODES[index(mode)];
        size = KeyboardSize.DEFAULT;
        symbols = new KeyboardSymbols(this.mode);
        resetCells();
    }

    KeyboardLayout(KeyboardLayout source) {
        mode = source.mode;
        size = source.size;
        rows = source.rows;
        cells.putAll(source.cells);
        symbols = new KeyboardSymbols(source.symbols);
    }

    static int index(String mode) {
        for (int i = 0; i < MODES.length; i++) if (MODES[i].equals(mode)) return i;
        return 0;
    }
    static boolean alphabetic(String mode) {
        return "qwerty".equals(mode) || "wubi".equals(mode) || "english".equals(mode);
    }
    int baseRows() { return mode.equals("fullhand") ? 1 : mode.equals("hand") ? 5 : 4; }
    int height() { return rows * ROW; }
    String name() { return NAMES[index(mode)]; }

    /** 默认键位也是用户恢复、补回或升级旧配置时的模板。 */
    void resetCells() {
        cells.clear();
        rows = baseRows();
        if (mode.equals("t9")) {
            cells.put(RAIL, new Box(0, 0, 240, 300));
            for (int i = 0; i < 9; i++)
                cells.put("T" + (i + 1), new Box(240 + 200 * (i % 3), i / 3 * ROW, 200, ROW));
            cells.put("DEL", new Box(840, 0, 240, ROW));
            cells.put("CLEAR", new Box(840, ROW, 240, ROW));
            cells.put("ENTER", new Box(840, 200, 240, 200));
            cells.put("SYM", new Box(0, 300, 240, ROW));
            cells.put("LANG", new Box(240, 300, 200, ROW));
            cells.put("SPACE", new Box(440, 300, 400, ROW));
        } else if (mode.equals("fullhand")) {
            bottom(FULL, new int[]{11, 11, 9, 23, 9, 12, 12, 13});
        } else {
            if (mode.equals("hand")) {
                cells.put(PAD, new Box(0, 0, 907, 400));
                cells.put("DEL", new Box(907, 0, 173, 200));
                cells.put("CLEAR", new Box(907, 200, 173, 200));
            } else {
                for (int r = 0; r < LINES.length; r++) {
                    String line = LINES[r];
                    int x = (WIDTH - 108 * line.length()) / 2;
                    for (int i = 0; i < line.length(); i++)
                        cells.put(line.substring(i, i + 1), new Box(x + i * 108, r * ROW, 108, ROW));
                }
                cells.put("SHIFT", new Box(0, 200, 162, ROW));
                cells.put("DEL", new Box(918, 200, 162, ROW));
            }
            bottom(BOTTOM, new int[]{13, 12, 10, 40, 10, 15});
        }
    }

    private void bottom(String[] ids, int[] widths) {
        int x = 0, used = 0;
        for (int i = 0; i < ids.length; i++) {
            used += widths[i];
            int right = Math.round(used * WIDTH / 100f);
            cells.put(ids[i], new Box(x, height() - ROW, right - x, ROW));
            x = right;
        }
    }

    /** 经典底栏有独立数字入口。只更换几何，保留当前尺寸和符号设置。 */
    boolean supportsClassic() { return alphabetic(mode) || mode.equals("t9"); }

    void classicCells() {
        if (!supportsClassic()) return;
        resetCells();
        if (mode.equals("t9")) {
            // 左侧标点，三列等宽音节，右侧删除、清空和回车。底行给 123 留一个独立键位。
            cells.put(RAIL, new Box(0, 0, 198, 300));
            for (int i = 0; i < 9; i++)
                cells.put("T" + (i + 1), new Box(198 + 228 * (i % 3), i / 3 * ROW, 228, ROW));
            cells.put("DEL", new Box(882, 0, 198, ROW));
            cells.put("CLEAR", new Box(882, ROW, 198, ROW));
            cells.put("ENTER", new Box(882, 200, 198, 200));
            cells.put("SYM", new Box(0, 300, 198, ROW));
            cells.put("LANG", new Box(198, 300, 170, ROW));
            cells.put("SPACE", new Box(368, 300, 344, ROW));
            cells.put("NUM", new Box(712, 300, 170, ROW));
        } else {
            for (String id : BOTTOM) cells.remove(id);
            bottom(new String[]{"NUM", "LANG", "COMMA", "SPACE", "DOT", "SYM", "ENTER"},
                    new int[]{13, 12, 10, 28, 10, 12, 15});
        }
    }

    boolean classic() {
        if (!supportsClassic() || rows != baseRows() || !cells.containsKey("NUM")) return false;
        KeyboardLayout template = new KeyboardLayout(mode);
        template.classicCells();
        return cells.equals(template.cells);
    }

    boolean standard() { return rows == baseRows() && cells.equals(new KeyboardLayout(mode).cells); }

    String at(int x, int y) {
        for (Map.Entry<String, Box> e : cells.entrySet()) if (e.getValue().contains(x, y)) return e.getKey();
        return null;
    }

    /** 自定义键盘只在相邻字母的交界处使用语言先验。留白、功能键、键中心不参与改判。 */
    String correctEdge(String hit, int x, int y, float[] prior) {
        if (prior == null || hit == null || !KeyboardSymbols.letter(hit)) return hit;
        Box source = cells.get(hit);
        double dx = Math.abs((x - source.x) / (double) source.w - .5);
        double dy = Math.abs((y - source.y) / (double) source.h - .5);
        if (dx < .38 && dy < .38) return hit;
        double best = Double.NEGATIVE_INFINITY;
        String result = hit;
        for (Map.Entry<String, Box> entry : cells.entrySet()) {
            String id = entry.getKey();
            if (!KeyboardSymbols.letter(id)) continue;
            Box b = entry.getValue();
            if (b.x > source.right() || b.right() < source.x || b.y > source.bottom() || b.bottom() < source.y) continue;
            dx = (x - b.x) / (double) b.w - .5;
            dy = (y - b.y) / (double) b.h - .5;
            if (Math.abs(dx) > .72 || Math.abs(dy) > .72) continue;
            double score = -(dx * dx + dy * dy) / (2 * TouchModel.SIGMA * TouchModel.SIGMA)
                    + TouchModel.LAMBDA * Math.log(Math.max(.0001, prior[id.charAt(0) - 'a']));
            if (score > best) { best = score; result = id; }
        }
        return result;
    }

    String label(String id) {
        if (id == null) return "";
        switch (id) {
            case "DEL": return "删除";
            case "ENTER": return "回车";
            case "LANG": return "中英切换";
            case "SHIFT": return "大写";
            case "SPACE": return "空格";
            case "SYM": return "符号";
            case "NUM": return "数字面板";
            case "CLEAR": return mode.equals("hand") || mode.equals("fullhand") ? "重写" : "重输";
            case PAD: return "手写板";
            case RAIL: return "拼音栏";
            case "COMMA": return "逗号位";
            case "DOT": return "句号位";
            default:
                if (KeyboardSymbols.t9(id)) return id.substring(1) + " · " + T9_LETTERS[id.charAt(1) - '0'];
                if (KeyboardSymbols.digit(id)) return id.substring(1);
                if (KeyboardSymbols.shortcut(id)) return "快捷符号 " + id.substring(1);
                if (KeyboardSymbols.rail(id)) return "标点 " + (id.charAt(1) - '0' + 1);
                return id.toUpperCase(Locale.ROOT);
        }
    }

    static int minW(String id) {
        if (PAD.equals(id)) return 400;
        if (RAIL.equals(id) || KeyboardSymbols.t9(id) || "SPACE".equals(id)) return 134;
        return 80;
    }
    static int minH(String id) { return PAD.equals(id) ? 170 : RAIL.equals(id) ? 110 : 68; }

    boolean allowed(String id) {
        if (KeyboardSymbols.digit(id) || KeyboardSymbols.shortcut(id)) return true;
        if (KeyboardSymbols.letter(id) || id.equals("SHIFT")) return alphabetic(mode);
        if (KeyboardSymbols.t9(id) || id.equals(RAIL)) return mode.equals("t9");
        if (id.equals(PAD)) return mode.equals("hand");
        if (id.equals("CLEAR")) return !mode.equals("english");
        if (id.equals("DEL") || id.equals("NUM")) return true;
        for (String key : BOTTOM) if (id.equals(key)) return true;
        return false;
    }

    static boolean optional(String id) {
        return "COMMA".equals(id) || "DOT".equals(id) || "CLEAR".equals(id) || "NUM".equals(id)
                || KeyboardSymbols.digit(id) || KeyboardSymbols.shortcut(id);
    }

    List<String> missing() {
        List<String> result = new ArrayList<>();
        for (String id : new KeyboardLayout(mode).cells.keySet())
            if (!optional(id) && !cells.containsKey(id)) result.add(id);
        return result;
    }

    /** 草稿允许删掉任意键。只有完整且所有触摸区都合法的布局才能进入输入法。 */
    String problem() {
        String problem = geometryProblem();
        if (problem != null) return problem;
        List<String> missing = missing();
        if (missing.isEmpty()) return null;
        StringBuilder msg = new StringBuilder("缺少");
        for (int i = 0; i < missing.size() && i < 4; i++) {
            if (i > 0) msg.append("、");
            msg.append("「").append(label(missing.get(i))).append("」");
        }
        if (missing.size() > 4) msg.append("等 ").append(missing.size()).append(" 个必需项");
        return msg.toString();
    }

    String geometryProblem() {
        if (rows < baseRows() || rows > baseRows() + 2) return "画布高度超出范围";
        for (Map.Entry<String, Box> e : cells.entrySet()) {
            String id = e.getKey();
            Box b = e.getValue();
            if (!allowed(id)) return "当前键盘不支持此按键";
            if (b.w < minW(id) || b.h < minH(id)) return label(id) + "太小";
            if (b.x < 0 || b.y < 0 || b.w > WIDTH || b.h > height() ||
                    b.x > WIDTH - b.w || b.y > height() - b.h) return label(id) + "超出画布";
            for (Map.Entry<String, Box> other : cells.entrySet()) {
                if (other.getKey().equals(id)) break;
                if (b.overlaps(other.getValue())) return label(id) + "和" + label(other.getKey()) + "重叠";
            }
        }
        return null;
    }

    static String key(String mode) { return PREFIX + mode; }

    String encode() {
        StringBuilder out = new StringBuilder("1|").append(mode).append('|').append(size.row).append(',')
                .append(size.width).append(',').append(size.bottom).append(',').append(size.align).append(',')
                .append(rows).append('|').append(symbols.encode());
        for (Map.Entry<String, Box> e : cells.entrySet()) {
            Box b = e.getValue();
            out.append('|').append(e.getKey()).append(',').append(b.x).append(',').append(b.y)
                    .append(',').append(b.w).append(',').append(b.h);
        }
        return out.toString();
    }

    static KeyboardLayout decode(String mode, String packed, boolean draft) {
        if (packed == null || packed.length() > 8192) return null;
        try {
            String[] parts = packed.split("\\|", -1);
            if (parts.length < 4 || parts.length > 64 || !parts[0].equals("1") || !parts[1].equals(mode)) return null;
            KeyboardLayout out = new KeyboardLayout(mode);
            if (!out.mode.equals(mode)) return null;
            String[] s = parts[2].split(",", -1);
            if (s.length != 5) return null;
            out.size = new KeyboardSize(Integer.parseInt(s[0]), Integer.parseInt(s[1]),
                    Integer.parseInt(s[2]), Integer.parseInt(s[3]));
            out.rows = Integer.parseInt(s[4]);
            out.symbols.decode(parts[3]);
            out.cells.clear();
            for (int i = 4; i < parts.length; i++) {
                String[] v = parts[i].split(",", -1);
                if (v.length != 5 || out.cells.containsKey(v[0])) return null;
                out.cells.put(v[0], new Box(Integer.parseInt(v[1]), Integer.parseInt(v[2]),
                        Integer.parseInt(v[3]), Integer.parseInt(v[4])));
            }
            if ((draft ? out.geometryProblem() : out.problem()) != null) return null;
            return out;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    static KeyboardLayout read(SharedPreferences prefs, String mode) {
        try {
            KeyboardLayout saved = decode(mode, prefs.getString(key(mode), null), false);
            if (saved != null) return saved;
        } catch (ClassCastException ignored) { }
        // 旧版的全局尺寸只作初值，不反写。逐个保存后，各模式独立。
        KeyboardLayout fallback = new KeyboardLayout(mode);
        try { fallback.size = KeyboardSize.read(prefs); } catch (ClassCastException ignored) { }
        return fallback;
    }

    static boolean customized(SharedPreferences prefs) {
        for (String mode : MODES) {
            KeyboardLayout layout = read(prefs, mode);
            if (!layout.size.isDefault() || !layout.standard() ||
                    layout.symbols.preset() != 0 || layout.symbols.customized()) return true;
        }
        return false;
    }
}
