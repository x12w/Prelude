package com.shurufa.ime;

import android.os.Handler;

/** 主线程的拼音行。控制拼音与分隔符的显示，不参与候选计算、选词和上屏。 */
final class PinyinLine {
    static final int SETTLE_MS = 150;
    private final Handler main;
    private final Runnable redraw;
    private String raw = "", visible = "", proposed = "", previous = "";
    private boolean nine, waiting;

    PinyinLine(Handler main, Runnable redraw) {
        this.main = main;
        this.redraw = redraw;
    }

    String text() { return visible; }

    private final Runnable settle = new Runnable() {
        public void run() {
            if (!waiting) return;
            waiting = false;
            visible = proposed;
            redraw.run();
        }
    };

    void cancel() {
        if (waiting) main.removeCallbacks(settle);
        waiting = false;
    }

    void clear() {
        cancel();
        raw = visible = proposed = previous = "";
    }

    /** 只在相同前缀中沿用分隔。字母、显式分隔和末尾新输入始终取自当前串。 */
    private static String carry(String current, String pattern) {
        if (pattern.indexOf('\'') < 0) return current;
        StringBuilder out = new StringBuilder(current.length() + 4);
        int i = 0, j = 0;
        while (i < current.length() && j < pattern.length()) {
            char ch = current.charAt(i);
            if (ch == '\'') {
                out.append(ch);
                if (pattern.charAt(j) == '\'') j++;
            } else {
                boolean mark = pattern.charAt(j) == '\'';
                while (j < pattern.length() && pattern.charAt(j) == '\'') j++;
                if (j == pattern.length() || ch != pattern.charAt(j)) break;
                if (mark && i > 0 && current.charAt(i - 1) != '\'') out.append('\'');
                out.append(ch);
                j++;
            }
            i++;
        }
        return out.append(current, i, current.length()).toString();
    }

    // 九键的分词键和左栏锁定都用单引号表示。简拼补全不一定与数字等长，此时不推测手动分隔的位置。
    private static String t9Base(String keys, String best) {
        String letters = best.replace("'", "");
        if (keys.indexOf('\'') < 0) return letters;
        if (!KeyGeometry.toT9(keys.replace("'", "")).equals(KeyGeometry.toT9(letters))) return best;
        StringBuilder text = new StringBuilder(keys.length());
        int p = 0;
        for (int i = 0; i < keys.length(); i++) {
            char key = keys.charAt(i);
            if (key == '\'') text.append(key);
            else {
                text.append(Character.isDigit(key) ? letters.charAt(p) : key);
                p++;
            }
        }
        return text.toString();
    }

    private void start(String input, boolean t9) {
        cancel();
        boolean append = nine == t9 && !raw.isEmpty() && input.startsWith(raw);
        boolean trim = nine == t9 && raw.startsWith(input);
        previous = append ? proposed : "";
        proposed = "";
        if (!t9) visible = append || trim ? carry(input, visible) : input;
        else if (!append && !trim) {
            // 锁定、解锁读音不会改变按键序列，未锁定的后半段沿用原字母，避免闪回数字。
            boolean sameDigits = nine && KeyGeometry.toT9(input.replace("'", "")).equals(
                    KeyGeometry.toT9(visible.replace("'", "")));
            visible = sameDigits ? t9Base(input, visible) : input;
        } else if (append && visible.equals(raw) && KeyGeometry.toT9(raw).equals(raw)) visible = input;
        else if (append && input.endsWith("'") && !visible.endsWith("'")) visible += "'";
        else if (trim) {
            int n = input.replace("'", "").length();
            String letters = visible.replace("'", "");
            if (n <= letters.length() && KeyGeometry.toT9(letters.substring(0, n)).equals(
                    KeyGeometry.toT9(input.replace("'", ""))))
                visible = carry(t9Base(input, letters.substring(0, n)), visible);
        }
        raw = input;
        nine = t9;
    }

    /** best 为 null 表示新按键的候选还没返回。两轮排序属于同一串，不能互相确认分隔。 */
    String show(String input, String best, boolean t9) {
        if (input.isEmpty()) { clear(); return ""; }
        if (nine != t9 || !input.equals(raw)) start(input, t9);
        if (best == null) return visible;
        // 全键只取首选的切分。九键的字母由首选决定，手动锁定的音节需要立即显示。
        if (t9 && input.endsWith("'") && !best.endsWith("'")) best += "'";
        String base = t9 ? t9Base(input, best) : input;
        String next = carry(base, best);
        if (t9 && proposed.isEmpty()) visible = carry(base, visible);
        // 连打时只向后补充连续两次输入都同意、且后面已有两个字符的分隔。
        // 分界冲突时保留已显示的前缀，停顿后一次性采用最新结果。
        if (proposed.isEmpty() && !previous.isEmpty()) {
            int common = 0;
            while (common < Math.min(previous.length(), next.length())
                    && previous.charAt(common) == next.charAt(common)) common++;
            int mark = next.lastIndexOf('\'', common - 3);
            int kept = visible.lastIndexOf('\'');
            if (mark > kept && next.regionMatches(0, visible, 0, kept + 1))
                visible = carry(base, next.substring(0, mark + 2));
        }
        if (next.equals(proposed) && waiting) return visible;
        cancel();
        proposed = next;
        if (!visible.equals(next)) {
            waiting = true;
            main.postDelayed(settle, SETTLE_MS);
        }
        return visible;
    }
}
