package com.shurufa.ime;

import java.util.Map;
import java.util.TreeMap;

/** 符号按键的身份存储，跟着按键移动。设置里只记录与预设不同的槽位。 */
final class KeyboardSymbols {
    static final int TAP = 0, HOLD = 1, UP = 2, BOTH = HOLD | UP;
    static final String[] BATCH = {"关闭", "长按", "上滑", "两者"};
    static final int DEFAULT = 0, CHINESE = 1, LATIN = 2, SPLIT = 3;
    // 已保存的编号保持不变。新增方案以常见的上滑位置为参照，长按也能打同一符号。
    static final int WECHAT = 4, SOGOU = 5, GBOARD = 6, BAIDU = 7;
    static final String[] NAMES = {"闻弦默认", "中文标点", "英文符号", "数字分层", "微信键盘习惯", "搜狗习惯", "Gboard 习惯", "百度输入法习惯"};
    static final String[] GESTURES = {"轻点", "长按", "上滑"};
    static final String LETTERS = "qwertyuiopasdfghjklzxcvbnm";
    static final String DIGITS = "1234567890";
    private static final String SHIFTED = "!@#$%^&*()";
    private static final String[] LETTER_MAPS = {
            "@#¥%&*（）“、…：；？！～",
            "，。？！、：；（）“”《》…—～",
            "@#$%&-+()*\"':;!?",
            "@#$_-+={}[]<>/\\|",
            "-/:;()~“”@.#,?!…",
            "~!@#%“”*?()-~:;/",
            "@#$_&-+()*\"':;!?",
            "~@#$%&*()'/-_:;、"
    };
    private static final String[] RAIL = {"，。？！…：；、～@", "，。？！、：；…～—", ",.?!:;@#/-", "@#/\\_-+=*%", "，。？！@#、…：；", "，。？！、…~@#%", ",.?!@#_&-+", "，。？！：/@…；～"};
    private static final String[] SHORTCUTS = {"？！、：；…～@", "“”《》（）？！", "?!@#_-/:", "[]{}<>/=", "@/：；（）？！", "~!@#%*?/", "@#$_&-+?", "，。？！：/@…"};
    private static final String[] BOTTOM = {"，。", "，。", ",.", ",.", "，。", "，。", ",.", "，。"};
    private static final String[] BOTTOM_HOLD = {"", "？！", "?!", "<>", "？！", "？！", "?!", "！？"};
    private static final String[] BOTTOM_UP = {"", "、…", "@/", "_-", "、…", "：；", "@/", "！？"};

    final String mode;
    private final boolean chinese;
    private int preset, gestures = BOTH;
    private final TreeMap<String, String> overrides = new TreeMap<>();

    KeyboardSymbols(String mode) {
        this.mode = mode;
        chinese = "zh".equals(InputChoices.owner(mode));
    }

    KeyboardSymbols(KeyboardSymbols source) {
        this(source.mode);
        preset = source.preset;
        gestures = source.gestures;
        overrides.putAll(source.overrides);
    }

    int preset() { return preset; }
    int gestures() { return gestures; }
    void gestures(int value) {
        if (value < 0 || value > BOTH) throw new IllegalArgumentException();
        gestures = value;
    }
    boolean enabled(int gesture) { return gesture == TAP || (gestures & gesture) != 0; }
    // 禁用只影响键帽提示和实际手势，保留单键内容、轻点符号和独立的功能键。
    String effective(String id, int gesture) { return enabled(gesture) ? get(id, gesture) : ""; }
    String shortName() {
        return customized() ? "自定" : NAMES[preset].replace("键盘习惯", "").replace("输入法习惯", "").replace("习惯", "").trim();
    }
    String summary() {
        return shortName() + " · " + (gestures == BOTH ? "长按和上滑" : gestures == 0 ? "仅轻点" : BATCH[gestures]);
    }
    boolean customized() { return !overrides.isEmpty(); }

    void apply(int index) {
        if (index < 0 || index >= NAMES.length) throw new IllegalArgumentException();
        preset = index;
        overrides.clear();
    }

    /** 用预设本身生成示例，不向仅启用了长按的用户推荐上滑（反之亦然）。 */
    String description(int index) {
        KeyboardSymbols sample = new KeyboardSymbols(mode);
        sample.apply(index);
        boolean t9 = "t9".equals(mode), letters = KeyboardLayout.alphabetic(mode);
        String[] ids = t9 ? new String[]{"T1", "T2", "T3"} : !letters ? new String[]{"COMMA", "DOT"} :
                index == SPLIT ? new String[]{"q", "w", "e"} : new String[]{"a", "s", "d"};
        String keys = index == SPLIT ? "Q W E" : "A S D";
        LanguageProfile profile = LanguageProfile.get(mode);
        if (profile != null) {
            String line = profile.rows[index == SPLIT ? 0 : 1];
            ids = new String[]{line.substring(0,1),line.substring(1,2),line.substring(2,3)};
            keys = profile.label(ids[0],false)+" "+profile.label(ids[1],false)+" "+profile.label(ids[2],false);
        }
        String base = t9 ? "左栏 " + sample.localize(RAIL[index].substring(0,6)) : !letters ?
                "轻点 " + sample.examples(ids, TAP) : "";
        if (gestures == 0) return letters ? keys + " 预设 " + sample.examples(ids, HOLD) : base;
        String hold = sample.examples(ids, HOLD), up = sample.examples(ids, UP);
        if (hold.isEmpty() && up.isEmpty()) return base;
        String action;
        if (gestures == BOTH && !hold.equals(up)) action = "长按 " + hold + "，上滑 " + up;
        else action = (gestures == BOTH ? "长按或上滑 " : BATCH[gestures] + " ") + (gestures == UP ? up : hold);
        if (t9) return base + "   ·   首排" + action;
        return (letters ? keys : base) + "  " + action;
    }

    private String examples(String[] ids, int gesture) {
        StringBuilder out = new StringBuilder();
        for (String id : ids) {
            String symbol = get(id, gesture);
            if (symbol.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(symbol);
        }
        return out.toString();
    }

    static boolean rail(String id) { return numbered(id, 'R', '0', '9'); }
    static boolean digit(String id) { return numbered(id, 'D', '0', '9'); }
    static boolean shortcut(String id) { return numbered(id, 'K', '1', '8'); }
    static boolean t9(String id) { return numbered(id, 'T', '1', '9'); }
    static boolean stroke(String id) { return numbered(id, 'S', '1', '6'); }
    static boolean letter(String id) {
        return id.length() == 1 && id.charAt(0) >= 'a' && id.charAt(0) <= 'z';
    }
    private static boolean numbered(String id, char prefix, char min, char max) {
        return id != null && id.length() == 2 && id.charAt(0) == prefix && id.charAt(1) >= min && id.charAt(1) <= max;
    }

    boolean supports(String id, int gesture) {
        if (id == null || gesture < TAP || gesture > UP) return false;
        if (rail(id)) return mode.equals("t9") && gesture == TAP;
        if (shortcut(id) || id.equals("COMMA") || id.equals("DOT")) return true;
        if (gesture == TAP) return false;
        LanguageProfile p = LanguageProfile.get(mode);
        return digit(id) || (t9(id) && mode.equals("t9")) ||
                (p != null ? p.isLetter(id) && !p.kana() && !p.keypad() : letter(id) && KeyboardLayout.alphabetic(mode));
    }

    private static String at(String s, int i) { return s.isEmpty() ? "" : s.substring(i, i + 1); }

    // Localize only the preset. An explicit English preset or a literal override
    // must survive a save/load and must not affect the pinyin separator command.
    private static final String ASCII_PUNCT = ",.?!:;()[]{}<>\"'\\`~";
    private static final String ZH_PUNCT    = "，。？！：；（）【】｛｝《》“‘、·～";

    private boolean chinesePunctuation() { return chinese && preset!=LATIN; }
    String symbolIcon(String fallback) { return chinesePunctuation() ? "？！" : fallback; }
    boolean latinCommon() {
        return preset==LATIN || "english".equals(mode) && (preset==DEFAULT || preset==SPLIT || preset==GBOARD);
    }

    private String localize(String text) {
        if (text.isEmpty() || !chinesePunctuation()) return text;
        StringBuilder out=null;
        for (int i=0;i<text.length();i++) {
            int k=ASCII_PUNCT.indexOf(text.charAt(i));
            if (k<0) continue;
            if (out==null) out=new StringBuilder(text);
            out.setCharAt(i,ZH_PUNCT.charAt(k));
        }
        return out==null ? text : out.toString();
    }

    private String original(String id, int gesture) {
        return localize(presetValue(id,gesture));
    }

    private String presetValue(String id, int gesture) {
        LanguageProfile p = LanguageProfile.get(mode);
        boolean en = (mode.equals("english") || p != null) && preset == DEFAULT;
        if (rail(id)) return at(RAIL[preset], id.charAt(1) - '0');
        if (shortcut(id)) {
            int i = id.charAt(1) - '1';
            if (gesture == TAP) return at(SHORTCUTS[en ? LATIN : preset], i);
            return preset == SPLIT ? at(gesture == UP ? DIGITS : SHIFTED, i) : "";
        }
        if (id.equals("COMMA") || id.equals("DOT")) {
            int i = id.equals("COMMA") ? 0 : 1;
            if (gesture == TAP && p != null && p.japanese() && preset == DEFAULT) return at("、。",i);
            if (gesture == TAP) return at(BOTTOM[en ? LATIN : preset], i);
            return at(gesture == HOLD ? BOTTOM_HOLD[preset] : BOTTOM_UP[preset], i);
        }
        if (digit(id)) return at(SHIFTED, DIGITS.indexOf(id.charAt(1)));
        if (t9(id)) {
            int i = id.charAt(1) - '1';
            if (gesture == UP || preset == DEFAULT || preset == BAIDU) return at(DIGITS, i);
            return at(preset == SPLIT ? SHIFTED : RAIL[preset], i);
        }
        int i = LETTERS.indexOf(id);
        if (p != null) {
            if (p.kana() || p.keypad()) return "";
            if (p.code.equals("es") && preset==DEFAULT && gesture==HOLD) {
                if (id.equals("z")) return "¿";
                if (id.equals("x")) return "¡";
            }
            i = p.letters.indexOf(id);
            if (i < 0 || i >= 26) return "";
        }
        if (i < 10) return at(preset == SPLIT && gesture == HOLD ? SHIFTED : DIGITS, i);
        return at(en ? "@#$%&*()\"-_:;?!~" : LETTER_MAPS[preset], i - 10);
    }

    String get(String id, int gesture) {
        if (!supports(id, gesture)) return "";
        String value = overrides.get(id + "." + gesture);
        return value == null ? original(id, gesture) : value;
    }

    boolean overridden(String id,int gesture) { return overrides.containsKey(id+"."+gesture); }

    void reset(String id) {
        for (int gesture = TAP; gesture <= UP; gesture++) overrides.remove(id + "." + gesture);
    }

    /** 单个 Unicode 数字、标点或符号。禁止控制字符、孤立代理项、空白及命令字符串。 */
    static boolean valid(String value) {
        if (value == null || value.codePointCount(0, value.length()) != 1) return false;
        int cp = value.codePointAt(0);
        switch (Character.getType(cp)) {
            case Character.DECIMAL_DIGIT_NUMBER: case Character.LETTER_NUMBER: case Character.OTHER_NUMBER:
            case Character.DASH_PUNCTUATION: case Character.START_PUNCTUATION: case Character.END_PUNCTUATION:
            case Character.CONNECTOR_PUNCTUATION: case Character.OTHER_PUNCTUATION:
            case Character.INITIAL_QUOTE_PUNCTUATION: case Character.FINAL_QUOTE_PUNCTUATION:
            case Character.MATH_SYMBOL: case Character.CURRENCY_SYMBOL:
            case Character.MODIFIER_SYMBOL: case Character.OTHER_SYMBOL: return true;
            default: return "πΩμΔ".contains(value);
        }
    }

    boolean set(String id, int gesture, String value) {
        if (!supports(id, gesture) || value == null ||
                !(value.isEmpty() && gesture != TAP) && !valid(value)) return false;
        String slot = id + "." + gesture;
        if (value.equals(original(id, gesture))) overrides.remove(slot);
        else overrides.put(slot, value);
        return true;
    }

    // 拼音的 Shift 分词仍沿用原命令。用户映射的英文撇号始终作为标点输出。
    static String literal(String value) { return "'".equals(value) ? "LIT:'" : value; }

    String encode() {
        StringBuilder out = new StringBuilder().append(preset);
        if (gestures != BOTH) out.append(",g").append(gestures);
        for (Map.Entry<String, String> entry : overrides.entrySet()) {
            String value = entry.getValue();
            out.append(',').append(entry.getKey()).append('.').append(value.isEmpty() ? 0 : value.codePointAt(0));
        }
        return out.toString();
    }

    void decode(String packed) {
        String[] parts = packed.split(",", -1);
        apply(Integer.parseInt(parts[0]));
        gestures = BOTH; // 0.1.49 及之前没有批量开关
        int first = 1;
        if (parts.length > 1 && parts[1].matches("g[0-3]")) {
            gestures(parts[1].charAt(1) - '0');
            first++;
        }
        for (int i = first; i < parts.length; i++) {
            String[] slot = parts[i].split("\\.", -1);
            if (slot.length != 3) throw new IllegalArgumentException();
            int cp = Integer.parseInt(slot[2]);
            if (!set(slot[0], Integer.parseInt(slot[1]), cp == 0 ? "" : new String(Character.toChars(cp))))
                throw new IllegalArgumentException();
        }
    }
}
