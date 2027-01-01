package com.shurufa.ime;

import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 停靠键盘的逻辑画布。宽 1080 格（同时整除十列和九键的 5.4 个单位），每行高 100 格。
 * 所有矩形都包含键间距，采用左闭右开区间。渲染、编辑与命中共用同一组边界。
 */
final class KeyboardLayout {
    static final int WIDTH = 1080, ROW = 100;
    static final String[] MODES = {"qwerty", "t9", "double", "stroke", "zhuyin", "wubi", "hand", "fullhand", "english"};
    static final String[] NAMES = {"全键拼音", "九键拼音", "双拼", "笔画", "注音", "五笔", "手写", "全屏手写", "英文"};
    static final String[] LINES = TypingRules.QWERTY.clone();
    static final String[] T9_LETTERS = new String[TypingRules.T9.length + 2];
    static {
        T9_LETTERS[0] = "";
        T9_LETTERS[1] = "分词";
        System.arraycopy(TypingRules.T9, 0, T9_LETTERS, 2, TypingRules.T9.length);
    }
    static final String PAD = "PAD", RAIL = "RAIL";
    private static final String PREFIX = "keyboard_size_canvas_";
    // 仅定义键位。预设编号不引用外观和符号方案，保存时仍存实际矩形。
    static final int STOCK = 0, WECHAT_KEYS = 1, SOGOU_KEYS = 2, BAIDU_KEYS = 3, GBOARD_KEYS = 4, UNIFIED = 5;
    static final String[] PRESETS = {"闻弦", "微信键盘", "搜狗", "百度输入法", "Gboard", "统一"};
    private static final String[][] ACTIONS = {
            {"SYM", "LANG", "NUM", "COMMA", "SPACE", "DOT", "ENTER"},
            {"SYM", "LANG", "COMMA", "SPACE", "DOT", "NUM", "ENTER"},
            {"NUM", "LANG", "SYM", "SPACE", "COMMA", "DOT", "ENTER"},
            {"NUM", "LANG", "COMMA", "SPACE", "DOT", "SYM", "ENTER"},
            {"NUM", "LANG", "COMMA", "SPACE", "SYM", "DOT", "ENTER"}
    };
    private static final String[] BOTTOM = {"LANG", "SYM", "COMMA", "SPACE", "DOT", "ENTER"};
    private static final String[] FULL = {"LANG", "SYM", "COMMA", "SPACE", "DOT", "DEL", "CLEAR", "ENTER"};
    final String mode;
    final LanguageProfile profile;
    final LinkedHashMap<String, Box> cells = new LinkedHashMap<>();
    final KeyboardSymbols symbols;
    KeyboardTools tools;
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

    boolean digitOne;  // 九键关闭分词时，1 键仍可直接输入数字。
    private boolean needsSemicolon;

    KeyboardLayout(String mode) {
        profile = LanguageProfile.get(mode);
        this.mode = profile == null ? MODES[index(mode)] : mode;
        tools=defaultTools();
        size = KeyboardSize.DEFAULT;
        symbols = new KeyboardSymbols(this.mode);
        resetCells();
    }

    KeyboardLayout(KeyboardLayout source) {
        mode = source.mode;
        profile = source.profile;
        size = source.size;
        rows = source.rows;
        digitOne = source.digitOne;
        needsSemicolon = source.needsSemicolon;
        tools = source.tools;
        cells.putAll(source.cells);
        symbols = new KeyboardSymbols(source.symbols);
    }

    static int index(String mode) {
        for (int i = 0; i < MODES.length; i++) if (MODES[i].equals(mode)) return i;
        return 0;
    }
    static String[] modes() {
        List<String> modes = new ArrayList<>(java.util.Arrays.asList(MODES));
        for (LanguageProfile p : LanguageProfile.all()) modes.add(p.mode);
        return modes.toArray(new String[0]);
    }
    static boolean known(String mode) {
        return MODES[index(mode)].equals(mode) || LanguageProfile.get(mode)!=null;
    }

    static String labelKey(String mode) { return "key_upper_"+mode; }

    // Letter case is cosmetic only when typing Chinese phonetic or shape codes.
    // Literal alphabets always show the character the active shift state will send.
    static boolean canStyleLetters(String mode) {
        return "qwerty".equals(mode) || "double".equals(mode) || "wubi".equals(mode) || "t9".equals(mode);
    }

    static boolean upperLabels(SharedPreferences prefs,String mode) {
        return canStyleLetters(mode) && prefs.getBoolean(labelKey(mode),prefs.getBoolean("key_upper",false));
    }

    static String delayKey(String mode) { return "hw_delay_"+mode; }

    static int handwritingDelay(SharedPreferences prefs,String mode) {
        return prefs.getInt(delayKey(mode),prefs.getInt("hw_delay",800));
    }

    static boolean alphabetic(String mode) {
        return "qwerty".equals(mode) || "double".equals(mode) || "wubi".equals(mode) || "english".equals(mode)
                || LanguageProfile.get(mode) != null;
    }
    int baseRows() { return baseRows(mode,profile); }
    private static int baseRows(String mode,LanguageProfile profile) {
        return profile!=null ? profile.rows.length+1 : mode.equals("fullhand") ? 1
                : mode.equals("hand") || mode.equals("zhuyin") ? 5 : 4;
    }

    // Budget the same visible row height for enabled layouts in a short window.
    // Extra custom strips must not shrink the other keyboards in the list.
    static int commonRows(SharedPreferences prefs) {
        int rows=1;
        for (String mode:InputChoices.modes(prefs)) rows=Math.max(rows,baseRows(mode,LanguageProfile.get(mode)));
        return rows;
    }
    int height() { return rows * ROW; }
    String name() { return profile == null ? NAMES[index(mode)] : profile.name(); }

    /** Nine-key pinyin and strokes share the left rail and the editing column. */
    boolean railed() { return mode.equals("t9") || mode.equals("stroke"); }

    private void grid(int side) {
        int column=(WIDTH-2*side)/3;
        cells.put(RAIL,new Box(0,0,side,3*ROW));
        if (mode.equals("stroke")) for (int i=0;i<6;i++)
            cells.put("S"+(i+1),new Box(side+(i%3)*column,i/3*(3*ROW/2),column,3*ROW/2));
        else for (int i=0;i<9;i++)
            cells.put("T"+(i+1),new Box(side+(i%3)*column,(i/3)*ROW,column,ROW));
    }

    private void bopomofoRows(boolean aligned) {
        int column=aligned ? 918 : 960;
        for (int r=0;r<Bopomofo.ROWS.length;r++) {
            String line=Bopomofo.ROWS[r];
            int right=r==0 ? WIDTH : column;
            for (int i=0;i<line.length();i++) {
                int x=right*i/line.length();
                cells.put(line.substring(i,i+1),new Box(x,r*ROW,right*(i+1)/line.length()-x,ROW));
            }
        }
        int cut=aligned ? 3*ROW : 2*ROW;
        cells.put("CLEAR",new Box(column,ROW,WIDTH-column,cut-ROW));
        cells.put("DEL",new Box(column,cut,WIDTH-column,4*ROW-cut));
    }

    /** Locate the centered row by its boxes: custom layouts may move letters
     * between rows. Sliding half a key leaves all touch targets full size. */
    private boolean slideHomeRow(boolean on) {
        int pitch=WIDTH/10, left=on ? pitch/2 : 0;
        for (Box first:cells.values()) {
            if (first.x!=left || first.w!=pitch) continue;
            Box last=new Box(WIDTH-pitch,first.y,pitch,first.h);
            if (!on && !last.equals(cells.get(";"))) continue;
            String[] row=new String[9];
            int count=0;
            for (;count<row.length;count++) {
                Box expected=first.offset(count*pitch,0);
                String id=at(expected.x,expected.y);
                if (!expected.equals(cells.get(id))) break;
                row[count]=id;
            }
            if (count!=row.length) continue;
            for (String id:row) cells.put(id,cells.get(id).offset(on ? -pitch/2 : pitch/2,0));
            if (on) cells.put(";",last); else cells.remove(";");
            return true;
        }
        return false;
    }

    /** Scheme changes project onto the loaded layout, without rewriting preferences. */
    void semicolon(boolean on) {
        if (!mode.equals("double")) return;
        needsSemicolon=on;
        if (cells.containsKey(";")==on || slideHomeRow(on)) return;
        Box space=cells.get("SPACE");
        if (on && space!=null && space.w>=108+184) {
            cells.put(";",new Box(space.x,space.y,108,space.h));
            cells.put("SPACE",new Box(space.x+108,space.y,space.w-108,space.h));
        } else if (on) {
            // Keep all keys on a narrow custom board. Reuse the editor's
            // minimum-width solver before trying a vacancy or an extra row.
            KeyboardFit fit=new KeyboardFit(this,320,640,1);
            KeyboardLayout next=fitSemicolon(fit);
            if (next!=null) {
                cells.clear();
                cells.putAll(next.cells);
                rows=next.rows;
            }
        } else {
            Box spare=cells.remove(";");
            if (space!=null && spare!=null && spare.right()==space.x && spare.y==space.y && spare.h==space.h)
                cells.put("SPACE",space.union(spare));
        }
    }

    private KeyboardLayout fitSemicolon(KeyboardFit fit) {
        KeyboardLayout next=KeyboardPacking.insert(this,";","l",false,fit);
        if (next!=null) return next;
        next=KeyboardPacking.insert(this,";","SPACE",true,fit);
        if (next!=null) return next;
        KeyboardLayout free=KeyboardEdit.add(this,Collections.singletonList(";"),fit);
        if (free!=null && free.rows==rows) return free;

        // Unequal heights can prevent a whole row from being packed. Ask the
        // editor to make one key wide enough for two, respecting spanning keys.
        int width=fit.width(";");
        LinkedHashSet<String> anchors=new LinkedHashSet<>();
        Collections.addAll(anchors,"SPACE","DEL","ENTER");
        anchors.addAll(cells.keySet());
        for (String anchor:anchors) {
            Box key=cells.get(anchor);
            if (key==null || key.h<fit.height(";") || key.h>ROW*3/2) continue;
            KeyboardFlow flow=new KeyboardFlow(this,false,Collections.singletonMap(anchor,fit.width(anchor)+width),fit);
            next=new KeyboardLayout(this);
            if (!flow.apply(next)) continue;
            Box b=next.cells.get(anchor);
            next.cells.put(";",new Box(b.x,b.y,width,b.h));
            next.cells.put(anchor,new Box(b.x+width,b.y,b.w-width,b.h));
            return next;
        }
        return free;
    }

    private void languageRows(boolean aligned) {
        for (int r=0; r<profile.rows.length; r++) {
            String line = profile.rows[r];
            boolean last = r == profile.rows.length-1;
            // In an aligned 五十音 preset, punctuation goes in its own
            // bottom slots, leaving the two ends of this row for Shift/Del.
            boolean editRow=aligned && profile.table() && last;
            if (editRow) line=line.replace("、","").replace("。","");
            int left, right;
            if (profile.keypad()) { left = 0; right = 876; }
            else if (profile.table() && !editRow) { left = 0; right = WIDTH; }
            else {
                int margin = last ? Math.min(162,(WIDTH-80*line.length())/2) :
                        Math.min(120,Math.max(0,(WIDTH-108*line.length())/2));
                left = margin;
                right = WIDTH-left;
                if (last) {
                    cells.put("SHIFT",new Box(0,r*ROW,margin,ROW));
                    cells.put("DEL",new Box(right,r*ROW,margin,ROW));
                }
            }
            for (int j=0; j<line.length(); j++) {
                int x = left + (right-left)*j / line.length();
                int next = left + (right-left)*(j+1) / line.length();
                cells.put(line.substring(j,j+1),new Box(x,r*ROW,next-x,ROW));
            }
        }
        if (profile.keypad()) {
            cells.put("DEL", new Box(876,0,WIDTH-876,2*ROW));
            cells.put(sideKey(), new Box(876,2*ROW,WIDTH-876,2*ROW));
        }
    }

    private String sideKey() { return profile.side().isEmpty() ? "SHIFT" : profile.side(); }

    /** Keep the original reference canvas for reading old presets, even after a
     * new first-run default is introduced. Only previously unsaved pages opt in. */
    void resetCells() { presetCells(STOCK); }

    // The four script-specific layouts have their own editing column. A bulk
    // preset can use the same function keys as its alphabetic counterpart
    // without touching the alphabet, the handwriting pad or the 3x3 keypad.
    private boolean specialRows() {
        return mode.equals("hand") || mode.equals("fullhand") || railed()
                || profile!=null && (profile.kana() || profile.keypad());
    }

    private boolean hasAlignedVariant() { return specialRows() || mode.equals("zhuyin"); }

    String controlId(String id) {
        if (profile!=null && profile.table()) {
            if ("COMMA".equals(id)) return "、";
            if ("DOT".equals(id)) return "。";
        }
        return id;
    }

    boolean splitCapable() { return !specialRows(); }
    KeyboardTools defaultTools() { return splitCapable() ? KeyboardTools.FULL : KeyboardTools.DEFAULT; }
    boolean defaultToolbar() { return tools.matches(defaultTools()); }

    private void uniform(int preset) {
        boolean full=mode.equals("fullhand");
        int editTop=height()-2*ROW;
        if (railed()) {
            grid(162);
        } else if (mode.equals("hand")) {
            cells.put(PAD,new Box(0,0,918,4*ROW));
        } else if (mode.equals("zhuyin")) {
            bopomofoRows(true);
        } else if (profile!=null && profile.table()) {
            languageRows(true);
        } else if (!full) {
            // Use each script's own alphabet, row ordering, flick and accent map.
            // The editing column aligns to the row immediately above the space bar.
            populate(STOCK,false);
            if (profile!=null && profile.keypad()) {
                for (int r=0;r<profile.rows.length;r++) {
                    String line=profile.rows[r];
                    for (int i=0;i<line.length();i++) {
                        int x=918*i/line.length();
                        cells.put(line.substring(i,i+1),new Box(x,r*ROW,918*(i+1)/line.length()-x,ROW));
                    }
                }
            }
        }
        if (mode.equals("hand") || railed() || profile!=null && profile.keypad()) {
            cells.put(profile==null ? "CLEAR" : sideKey(),new Box(918,0,162,editTop));
            cells.put("DEL",new Box(918,editTop,162,ROW));
        }
        if (preset!=UNIFIED) {
            presetBottom(preset,full,true);
            return;
        }
        int y=height()-ROW;
        cells.put("SYM",new Box(0,y,140,ROW));
        cells.put("LANG",new Box(140,y,130,ROW));
        cells.put("NUM",new Box(270,y,108,ROW));
        // Keep the space bar centred. The toolbar already opens expressions.
        cells.put("SPACE",new Box(378,y,324,ROW));
        cells.put(full ? "CLEAR" : controlId("COMMA"),new Box(702,y,108,ROW));
        cells.put(full ? "DEL" : controlId("DOT"),new Box(810,y,108,ROW));
        cells.put("ENTER",new Box(918,y,162,ROW));
    }

    void presetCells(int preset) { presetCells(preset,false); }

    void presetCells(int preset, boolean align) {
        if (preset < 0 || preset >= PRESETS.length) throw new IllegalArgumentException("键盘预设无效");
        int sep=SeparatorKey.position(this);
        if (align && hasAlignedVariant() && preset!=UNIFIED) {
            cells.clear();
            rows=baseRows();
            uniform(preset);
        } else populate(preset, false);
        if ((mode.equals("qwerty") && sep!=0) || (mode.equals("t9") && sep==2))
            SeparatorKey.place(this,sep<0 ? 1 : sep);
        if (needsSemicolon) semicolon(true);
    }

    private void populate(int preset, boolean legacy) {
        cells.clear();
        rows = baseRows();
        if (preset==UNIFIED) { uniform(UNIFIED); return; }
        if (railed()) {
            int side = new int[]{240, 216, 210, 198, 192}[preset];
            grid(side);
            int right = WIDTH - side;
            cells.put("DEL", new Box(right, 0, side, ROW));
            cells.put("CLEAR", new Box(right, ROW, side, ROW));
            cells.put("ENTER", new Box(right, 200, side, 200));
            if (legacy) {
                cells.put("SYM", new Box(0, 300, side, ROW));
                boolean classic = preset == BAIDU_KEYS;
                cells.put("LANG", new Box(side, 300, classic ? 170 : 200, ROW));
                cells.put("SPACE", new Box(classic ? 368 : 440, 300, classic ? 344 : 400, ROW));
                if (classic) cells.put("NUM", new Box(712, 300, 170, ROW));
            } else {
                boolean digitsLeft = preset == SOGOU_KEYS || preset == GBOARD_KEYS;
                boolean spaceFirst = preset == WECHAT_KEYS || preset == BAIDU_KEYS || preset == GBOARD_KEYS;
                cells.put(digitsLeft ? "NUM" : "SYM", new Box(0, 300, 140, ROW));
                cells.put("LANG", new Box(140, 300, 130, ROW));
                cells.put(digitsLeft ? "SYM" : "NUM", new Box(spaceFirst ? right - 170 : 270, 300, 170, ROW));
                cells.put("SPACE", new Box(spaceFirst ? 270 : 440, 300, right - 440, ROW));
            }
        } else if (mode.equals("fullhand")) {
            if (legacy) bottom(FULL, new int[]{11, 11, 9, 23, 9, 12, 12, 13});
            else {
                String[] a = ACTIONS[preset];
                // 逗号位和句号位宽度完全相同，拖动时可以等尺寸互换。
                int x = 0;
                for (String id : new String[]{a[0], a[1], a[2], a[3], a[4], a[5], "DEL", "CLEAR", "ENTER"}) {
                    int width = x == 0 ? 140 : id.equals("LANG") ? 130 : id.equals("SPACE") ? 194
                            : id.equals("COMMA") || id.equals("DOT") ? 86 : id.equals("ENTER") ? 134
                            : id.equals("DEL") || id.equals("CLEAR") ? 108 : 94;
                    cells.put(id, new Box(x, 0, width, ROW));
                    x += width;
                }
            }
        } else {
            if (mode.equals("hand")) {
                cells.put(PAD, new Box(0, 0, 907, 400));
                cells.put("DEL", new Box(907, 0, 173, 200));
                cells.put("CLEAR", new Box(907, 200, 173, 200));
            } else if (profile != null) {
                languageRows(false);
            } else if (mode.equals("zhuyin")) {
                bopomofoRows(false);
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
            if (legacy) bottom(BOTTOM, new int[]{13, 12, 10, 40, 10, 15});
            else presetBottom(preset,false,false);
        }
    }

    private void presetBottom(int preset,boolean full,boolean aligned) {
        String[] keys = ACTIONS[preset].clone();
        int[] widths = new int[keys.length];
        for (int i = 0; i < keys.length; i++) {
            widths[i] = i == 0 ? 13 : keys[i].equals("SPACE") ? 28 : keys[i].equals("ENTER") ? 15
                    : keys[i].equals("DOT") || keys[i].equals("COMMA") ? 10 : 12;
            if (full && keys[i].equals("COMMA")) keys[i]="CLEAR";
            if (full && keys[i].equals("DOT")) keys[i]="DEL";
            if (aligned) keys[i]=controlId(keys[i]);
            // Standalone 五十音 keeps the two marks in the kana table.
            else if (profile!=null && profile.table()) {
                if (keys[i].equals("COMMA")) { keys[i]="SHIFT"; widths[i]=12; }
                else if (keys[i].equals("DOT")) { keys[i]="DEL"; widths[i]=12; }
                else if (keys[i].equals("SPACE")) widths[i]=24;
            }
        }
        bottom(keys, widths);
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

    int preset() {
        if (cells.containsKey(";")) {
            KeyboardLayout plain=new KeyboardLayout(this);
            plain.semicolon(false);
            return plain.preset();
        }
        if (rows != baseRows() || !cells.containsKey("NUM")) return -1;
        KeyboardLayout template = new KeyboardLayout(mode);
        int sep=SeparatorKey.position(this);
        if (sep<0) return -1;
        if ((mode.equals("qwerty") && sep!=0) || (mode.equals("t9") && sep==2)) SeparatorKey.place(template,sep);
        for (int i = 0; i < PRESETS.length; i++) {
            if (i > 0) template.presetCells(i);
            if (cells.equals(template.cells)) return i;
        }
        if (hasAlignedVariant()) for (int i=0;i<UNIFIED;i++) {
            template.presetCells(i,true);
            if (cells.equals(template.cells)) return i;
        }
        return -1;
    }

    String presetName() {
        int selected = preset();
        return selected < 0 ? "自定" : PRESETS[selected];
    }

    // 只迁移旧版完整模板，不覆盖移动过的键位或主动移除 123 的新版布局。
    private void upgradeDefault() {
        if (rows != baseRows()) return;
        KeyboardLayout old = new KeyboardLayout(mode);
        old.populate(STOCK, true);
        if (cells.equals(old.cells)) resetCells();
        else if (mode.equals("t9")) {
            old.populate(BAIDU_KEYS, true);
            if (cells.equals(old.cells)) presetCells(BAIDU_KEYS);
        }
    }

    // 0.2.0 stored the old template as rectangles, with no preset ID. Drop
    // only its exact expression slot. Preserve hand-edited layouts, their
    // extra rows, and the user's explicit separator placement and gestures.
    private void upgradeUniform() {
        if (rows!=baseRows() || !cells.containsKey("EMOJI")) return;
        int sep=SeparatorKey.position(this);
        if (sep<0) return;
        KeyboardLayout old=new KeyboardLayout(mode);
        old.presetCells(UNIFIED);
        int y=height()-ROW;
        old.cells.put("EMOJI",new Box(378,y,108,ROW));
        old.cells.put("SPACE",new Box(486,y,216,ROW));
        if (sep>0 && mode.equals("qwerty")) SeparatorKey.place(old,sep);
        if (cells.equals(old.cells)) presetCells(UNIFIED);
    }

    boolean standard() { int index=preset(); return index==STOCK || index==UNIFIED; }

    String at(int x, int y) {
        for (Map.Entry<String, Box> e : cells.entrySet()) if (e.getValue().contains(x, y)) return e.getKey();
        return null;
    }

    /** 默认字母键盘的第二排两侧各有半个键宽，沿用贴边输入 A / L 的手感。
     * 编辑画布和用户留白仍用严格的矩形命中。 */
    String touchAt(int x, int y, boolean standard) {
        if (profile == null && standard && alphabetic(mode) && !cells.containsKey(";") && y >= ROW && y < 2*ROW && x >= 0 && x < WIDTH) {
            if (x < 54) return "a";
            if (x >= WIDTH-54) return "l";
        }
        return at(x,y);
    }

    /** 只移动相邻输入键的判定边界。自定义空隙、对角相接的角点、键中心和功能键都保留。 */
    String correctEdge(String hit, int x, int y, float[] prior) {
        return correctEdge(hit, x, y, prior, 0, 0);
    }

    private int index(String id, int size) {
        if (id == null) return -1;
        if (profile != null) {
            int i=profile.letters.length() == size && id.length() == 1 ? profile.letters.indexOf(id) : -1;
            return profile.predicted(i) ? i : -1;
        }
        if (size == 26 && KeyboardSymbols.letter(id)) return id.charAt(0)-'a';
        if (size == 8 && KeyboardSymbols.t9(id)) return id.charAt(1)-'2';
        return -1;
    }

    String correctEdge(String hit, int x, int y, float[] prior, double ox, double oy) {
        if (prior == null || index(hit, prior.length) < 0) return hit;
        Box source = cells.get(hit);
        if (source == null || !source.contains(x, y)) return hit;
        double dx = Math.abs((x - source.x) / (double) source.w - .5);
        double dy = Math.abs((y - source.y) / (double) source.h - .5);
        boolean english = mode.equals("english"), nine = mode.equals("t9");
        // The wider T9 keys need a smaller adjustment. Even a strong prefix
        // cannot change the middle of a key or jump across a custom gap.
        double edge = nine ? .18 : english ? .26 : .22;
        if (dx < .5-edge && dy < .5-edge) return hit;
        double best = Double.NEGATIVE_INFINITY;
        String result = hit;
        for (Map.Entry<String, Box> entry : cells.entrySet()) {
            String id = entry.getKey();
            int key = index(id, prior.length);
            if (key < 0) continue;
            Box b = entry.getValue();
            int sharedX = Math.min(b.right(), source.right()) - Math.max(b.x, source.x);
            int sharedY = Math.min(b.bottom(), source.bottom()) - Math.max(b.y, source.y);
            if (sharedX < 0 || sharedY < 0 || sharedX + sharedY == 0) continue;
            dx = (x - b.x) / (double) b.w - .5;
            dy = (y - b.y) / (double) b.h - .5;
            if (Math.abs(dx) > .5+edge || Math.abs(dy) > .5+edge) continue;
            double score = TouchModel.edgeScore(dx-ox, dy-oy, prior[key], english, nine);
            if (id.equals(hit)) score += english ? .12 : .17; // 弱先验不足以推翻实际落点。
            if (score > best) { best = score; result = id; }
        }
        return result;
    }

    String label(String id) {
        if (id == null) return "";
        if (profile != null && profile.isLetter(id)) return profile.label(id,false);
        switch (id) {
            case "DEL": return "删除";
            case "ENTER": return "回车";
            case "LANG": return "切换语言";
            case "SHIFT": return "大写";
            case "SEP": return "分词";
            case "MODE": return "输入方式";
            case "CLIP": return "剪贴板";
            case "QUICK": return "快速输入";
            case "HIDE": return "收起键盘";
            case "PRIVACY": return "隐私模式";
            case "SETTINGS": return "设置";
            case "FLOAT": return "悬浮键盘";
            case "LEFT": return "光标左移";
            case "RIGHT": return "光标右移";
            case "T1": return digitOne || cells.containsKey("SEP") ? "数字 1" : "1 · 分词";
            case "SPACE": return "空格";
            case "SYM": return "符号";
            case "EMOJI": return "表情面板";
            case "NUM": return "数字面板";
            case "CLEAR": return mode.equals("hand") || mode.equals("fullhand") ? "重写" : "重输";
            case PAD: return "手写板";
            case RAIL: return mode.equals("stroke") ? "部首栏" : "拼音栏";
            case "COMMA": return "逗号位";
            case "DOT": return "句号位";
            default:
                if (KeyboardSymbols.t9(id)) return id.substring(1) + " · " + T9_LETTERS[id.charAt(1) - '0'];
                if (KeyboardSymbols.stroke(id)) return StrokeTable.FACES.substring(id.charAt(1)-'1',id.charAt(1)-'0');
                if (KeyboardSymbols.digit(id)) return id.substring(1);
                if (KeyboardSymbols.shortcut(id)) return "快捷符号 " + id.substring(1);
                if (KeyboardSymbols.rail(id)) return "标点 " + (id.charAt(1) - '0' + 1);
                return mode.equals("english") && KeyboardSymbols.letter(id) ? id : id.toUpperCase(Locale.ROOT);
        }
    }

    static int minW(String id) {
        if (PAD.equals(id)) return 400;
        if (RAIL.equals(id) || KeyboardSymbols.t9(id) || KeyboardSymbols.stroke(id) || "SPACE".equals(id)) return 134;
        return 80;
    }
    static int minH(String id) { return PAD.equals(id) ? 170 : RAIL.equals(id) ? 110 : 68; }

    boolean allowed(String id) {
        if (id.equals("SEP")) return SeparatorKey.supported(mode);
        if (KeyboardLibrary.tool(id)!=null) return !(id.equals("FLOAT") && mode.equals("fullhand"));
        if (id.equals("LEFT") || id.equals("RIGHT")) return true;
        if (KeyboardSymbols.digit(id) || KeyboardSymbols.shortcut(id)) return true;
        if (profile != null && id.length()==1) return profile.isLetter(id);
        if (id.equals(";")) return mode.equals("double");
        if (id.length()==1 && Bopomofo.KEYS.accepts(id)) return mode.equals("zhuyin");
        if (KeyboardSymbols.letter(id) || id.equals("SHIFT")) return alphabetic(mode);
        if (KeyboardSymbols.stroke(id)) return mode.equals("stroke");
        if (id.equals(RAIL)) return railed();
        if (KeyboardSymbols.t9(id)) return mode.equals("t9");
        if (id.equals(PAD)) return mode.equals("hand");
        if (id.equals("CLEAR")) return !mode.equals("english") && profile == null;
        if (id.equals("DEL") || id.equals("NUM") || id.equals("EMOJI")) return true;
        for (String key : BOTTOM) if (id.equals(key)) return true;
        return false;
    }

    static boolean optional(String id) {
        return "SHIFT".equals(id) || "LANG".equals(id) || "SYM".equals(id) || "T1".equals(id) || RAIL.equals(id)
                || KeyboardLibrary.tool(id)!=null || "LEFT".equals(id) || "RIGHT".equals(id) || "SEP".equals(id) || "EMOJI".equals(id) || "COMMA".equals(id) || "DOT".equals(id) || "CLEAR".equals(id) || "NUM".equals(id)
                || KeyboardSymbols.digit(id) || KeyboardSymbols.shortcut(id);
    }

    List<String> missing() {
        List<String> result = new ArrayList<>();
        for (String id : new KeyboardLayout(mode).cells.keySet())
            if (!optional(id) && !cells.containsKey(id)) result.add(id);
        if (needsSemicolon && !cells.containsKey(";")) result.add(";");
        // Require a route to both menus, not a particular button. A long
        // press on LANG opens the mode list and 123 leads to symbols.
        if (!tools.has(KeyboardTools.MODE) && !cells.containsKey("MODE") && !cells.containsKey("LANG"))
            result.add("LANG");
        if (!tools.has(KeyboardTools.SYMBOLS) && !cells.containsKey("NUM") && !cells.containsKey("SYM"))
            result.add("SYM");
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
        boolean custom=!defaultToolbar();
        StringBuilder out = new StringBuilder(custom ? "4|" : digitOne ? "3|" : "2|").append(mode).append('|').append(size.row).append(',')
                .append(size.width).append(',').append(size.bottom).append(',').append(size.align).append(',')
                .append(rows);
        if (custom || digitOne) out.append(digitOne ? ",1" : ",0");
        if (custom) out.append(',').append(tools.encode());
        out.append('|').append(symbols.encode());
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
            boolean custom=parts[0].equals("4");
            if (parts.length < 4 || parts.length > 96 || (!custom && !parts[0].equals("1") && !parts[0].equals("2")
                    && !(parts[0].equals("3") && mode.equals("t9"))) || !parts[1].equals(mode)) return null;
            KeyboardLayout out = new KeyboardLayout(mode);
            if (!out.mode.equals(mode)) return null;
            String[] s = parts[2].split(",", -1);
            if (custom || parts[0].equals("3")) {
                if (s.length!=(custom?7:6) || !(s[5].equals("0") || s[5].equals("1") && mode.equals("t9"))) return null;
                out.digitOne=s[5].equals("1");
                if (custom) out.tools=KeyboardTools.decode(s[6]);
            } else if (s.length != 5) return null;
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
            out.needsSemicolon=out.mode.equals("double") && out.cells.containsKey(";");
            if ((draft ? out.geometryProblem() : out.problem()) != null) return null;
            return out;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /** An undo entry may intentionally be missing a required key. Keep it
     * missing, but preserve the rule that it must be restored before saving. */
    KeyboardLayout decodeDraft(String encoded) {
        KeyboardLayout next=decode(mode,encoded,true);
        if (next!=null) next.needsSemicolon=needsSemicolon;
        return next;
    }

    boolean applyScheme(SharedPreferences prefs) {
        if (!mode.equals("double")) return true;
        semicolon(DoublePinyin.get(DoublePinyin.selected(prefs)).semicolon);
        return !needsSemicolon || cells.containsKey(";");
    }

    static KeyboardLayout read(SharedPreferences prefs, String mode) {
        KeyboardLayout layout=stored(prefs,mode);
        // A completely packed legacy board may have no legal slot. Keep
        // the saved board intact and use a working projection for this scheme.
        if (!layout.applyScheme(prefs)) layout.presetCells(UNIFIED);
        return layout;
    }

    private static KeyboardLayout stored(SharedPreferences prefs, String mode) {
        try {
            String value = prefs.getString(key(mode), null);
            KeyboardLayout saved = decode(mode, value, false);
            if (saved != null) {
                if (value.startsWith("1|")) saved.upgradeDefault();
                if (!value.startsWith("4|")) {
                    saved.upgradeUniform();
                    SeparatorKey.upgrade(saved);
                }
                return saved;
            }
        } catch (ClassCastException ignored) { }
        // 旧版的全局尺寸只作初值，不反写。逐个保存后，各模式独立。
        KeyboardLayout fallback = new KeyboardLayout(mode);
        fallback.presetCells(UNIFIED);
        try { fallback.size = KeyboardSize.read(prefs); } catch (ClassCastException ignored) { }
        return fallback;
    }

    static boolean customized(SharedPreferences prefs) {
        for (String mode : modes()) {
            KeyboardLayout layout = read(prefs, mode);
            if (!layout.size.isDefault() || layout.preset() < 0 || !layout.defaultToolbar()) return true;
        }
        return false;
    }
}
