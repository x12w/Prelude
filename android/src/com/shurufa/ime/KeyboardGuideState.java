package com.shurufa.ime;

import android.content.SharedPreferences;

/** 引导只暂存键盘配置和完成标记，试打文字及候选不写入偏好或实例状态。 */
final class KeyboardGuideState {
    static final int CHINESE = 0, ENGLISH = 1, DIGITS = 2, SYMBOLS = 3;
    static final String[] TASKS = {"中文", "英文", "数字", "符号"};
    static final String[] TARGETS = {"你好", "hello", "2026", "？！"};
    static final int WAITING = 0, MORE = 1, DIFFERENT = 2, MATCH = 3;
    final KeyboardDrafts drafts;
    private String primary, active;
    private int task, passed;

    KeyboardGuideState(SharedPreferences prefs) {
        drafts = new KeyboardDrafts(prefs);
        primary = "qwerty";
        select(prefs.getString("mode", primary));
        active = prefs.getBoolean("start_english",false) ? "english" : primary;
    }

    static boolean split(int width, int height) {
        // 小屏横放时单列没有空间同时显示题目、试打区和底栏。
        return height < 540 && (width >= 590 || width >= 456 && width > height);
    }

    String primary() { return primary; }
    KeyboardLayout page() { return drafts.get(active).page; }

    void select(String mode) {
        active = drafts.modes[drafts.index(mode)];
        if (!active.equals("english")) primary = active;
    }

    void setRow(int row) {
        KeyboardSize s = page().size;
        page().size = new KeyboardSize(row, s.width, s.bottom, s.align);
    }

    boolean save(SharedPreferences prefs) { return drafts.save(prefs, primary,"english".equals(active)); }

    String[] snapshot() {
        String[] pages = drafts.snapshot();
        String[] out = java.util.Arrays.copyOf(pages, pages.length + 2);
        out[pages.length] = primary;
        out[pages.length + 1] = active;
        return out;
    }

    void restore(String[] state) {
        int n = drafts.modes.length;
        if (state == null || state.length != n + 2 || !drafts.restore(java.util.Arrays.copyOf(state,n))) return;
        select(state[n]);
        select(state[n+1]);
    }

    int task() { return task; }
    int passed() { return passed; }
    boolean done(int i) { return (passed & (1 << i)) != 0; }
    boolean allDone() { return passed == (1 << TASKS.length) - 1; }

    void practice(int next, int completed) {
        task = next < 0 || next >= TASKS.length ? CHINESE : next;
        passed = completed & ((1 << TASKS.length) - 1);
    }

    /** 每项都能跳过。按顺序试完或跳到末项后，用户可以直接进入隐私设置。 */
    int next() {
        for (int i = task + 1; i < TASKS.length; i++) if (!done(i)) return i;
        return -1;
    }

    String trialMode() { return task == ENGLISH ? "english" : primary; }

    String taskLabel(int index) {
        LanguageProfile p = LanguageProfile.get(primary);
        return index == CHINESE && p != null ? p.tag() : TASKS[index];
    }
    String target(int index) {
        LanguageProfile p = LanguageProfile.get(primary);
        if (index != CHINESE || p == null) return TARGETS[index];
        switch (p.code) {
            case "ja": return "こんにちは";
            case "ko": return "안녕";
            case "es": return "hola";
            case "fr": return "bonjour";
            case "de": return "hallo";
            case "pt": return "olá";
            case "ru": return "привет";
            default: return p.letters.substring(0,3);
        }
    }

    int check(String text, boolean composing) {
        if (composing) return WAITING;
        if (text.isEmpty()) return WAITING;
        if (task == SYMBOLS) text = text.replace('?', '？').replace('!', '！');
        if (task == ENGLISH || task == CHINESE && LanguageProfile.get(primary)!=null)
            text = text.toLowerCase(java.util.Locale.ROOT);
        String target = target(task);
        if (text.equals(target) || (task != SYMBOLS && text.equals(target + " "))) {
            passed |= 1 << task;
            return MATCH;
        }
        return target.startsWith(text) ? MORE : DIFFERENT;
    }
}
