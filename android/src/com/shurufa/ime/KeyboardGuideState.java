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
    private int task;
    private long passed;
    private final java.util.ArrayList<String> practiceModes=new java.util.ArrayList<>();
    private final java.util.ArrayList<Integer> order=new java.util.ArrayList<>();
    private final boolean english, managed;

    KeyboardGuideState(SharedPreferences prefs) {
        drafts = new KeyboardDrafts(prefs);
        managed=InputChoices.managed(prefs);
        english=InputChoices.enabled(prefs,"english");
        primary = drafts.modes[0];
        select(prefs.getString("mode", primary));
        active = english && prefs.getBoolean("start_english",false) ? "english" : primary;
        if (managed && "english".equals(active)) primary=active;
        resetExercises();
    }

    static boolean split(int width, int height) {
        // 小屏横放时单列没有空间同时显示题目、试打区和底栏。
        return height < 540 && (width >= 590 || width >= 456 && width > height);
    }

    String primary() { return primary; }
    KeyboardLayout page() { return drafts.get(active).page; }

    void select(String mode) {
        active = drafts.modes[drafts.index(mode)];
        if (managed || !active.equals("english")) primary = active;
        resetExercises();
    }

    boolean preset(int index,boolean all) {
        if (index<0 || index>=KeyboardLayout.PRESETS.length) return false;
        if (!all) {
            KeyboardLayout next=new KeyboardLayout(page());
            next.presetCells(index);
            if (next.problem()!=null || !KeyboardFit.reference(next).small(next).isEmpty()) return false;
            drafts.get(active).page=next;
            return true;
        }
        // Only the choices made in this setup session are included. Nothing
        // reaches preferences until the user continues past the typing guide.
        String[] pending=drafts.snapshot();
        for (int i=0;i<drafts.modes.length;i++) {
            KeyboardLayout next=new KeyboardLayout(drafts.get(drafts.modes[i]).page);
            next.presetCells(index,true);
            if (next.problem()!=null || !KeyboardFit.reference(next).small(next).isEmpty()) return false;
            pending[i]=next.encode();
        }
        return drafts.restore(pending);
    }

    void setRow(int row) {
        KeyboardSize s = page().size;
        page().size = new KeyboardSize(row, s.width, s.bottom, s.align);
    }

    boolean save(SharedPreferences prefs) {
        if (managed) {
            if (!InputChoices.enabled(prefs,active) || !drafts.save(prefs,null)) return false;
            return InputChoices.activate(prefs,active);
        }
        return drafts.save(prefs,primary,"english".equals(active));
    }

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

    // The first four IDs are stable for saved state. Extra languages appear
    // after the primary one and before the two shared number/symbol tasks.
    private void resetExercises() {
        order.clear();
        practiceModes.clear();
        practiceModes.add(primary);
        practiceModes.add("english");
        practiceModes.add(primary);
        practiceModes.add(primary);
        order.add(CHINESE);
        java.util.Set<String> seen=new java.util.LinkedHashSet<>();
        seen.add(InputChoices.owner(primary));
        if (english && seen.add("en")) order.add(ENGLISH);
        if (managed) for (String mode:drafts.modes) {
            if (!seen.add(InputChoices.owner(mode))) continue;
            order.add(practiceModes.size());
            practiceModes.add(mode);
        }
        order.add(DIGITS);
        order.add(SYMBOLS);
    }

    int task() { return task; }
    long passed() { return passed; }
    boolean done(int i) { return (passed & (1L<<i))!=0; }
    boolean shown(int i) { return order.contains(i); }
    int taskCount() { return practiceModes.size(); }
    java.util.List<Integer> order() { return java.util.Collections.unmodifiableList(order); }
    boolean allDone() {
        for (int i:order) if (!done(i)) return false;
        return true;
    }

    void practice(int next,long completed) {
        task=shown(next) ? next : CHINESE;
        passed=completed & ((1L<<taskCount())-1);
    }

    // Trying a different layout never changes the user's startup keyboard.
    int practiceWith(String mode) {
        if (!java.util.Arrays.asList(drafts.modes).contains(mode)) return task;
        String code=InputChoices.owner(mode);
        for (int i:order) if (i!=DIGITS && i!=SYMBOLS && code.equals(InputChoices.owner(practiceModes.get(i)))) {
            practiceModes.set(i,mode);
            return i;
        }
        return task;
    }

    int next() {
        for (int i=order.indexOf(task)+1;i<order.size();i++) if (!done(order.get(i))) return order.get(i);
        return -1;
    }

    String modeAt(int index) { return practiceModes.get(index); }
    String trialMode() { return modeAt(task); }

    String taskLabel(int index) {
        if (index==DIGITS || index==SYMBOLS) return TASKS[index];
        String mode=practiceModes.get(index);
        if ("english".equals(mode)) return TASKS[ENGLISH];
        LanguageProfile p=LanguageProfile.get(mode);
        return p==null ? TASKS[CHINESE] : p.tag();
    }

    String target(int index) {
        if (index==DIGITS || index==SYMBOLS) return TARGETS[index];
        String mode=practiceModes.get(index);
        if ("english".equals(mode)) return TARGETS[ENGLISH];
        LanguageProfile p=LanguageProfile.get(mode);
        if (p==null) return TARGETS[CHINESE];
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
        if (task!=DIGITS && task!=SYMBOLS && !"zh".equals(InputChoices.owner(trialMode())))
            text = text.toLowerCase(java.util.Locale.ROOT);
        String target = target(task);
        if (text.equals(target) || (task != SYMBOLS && text.equals(target + " "))) {
            passed |= 1L << task;
            return MATCH;
        }
        return target.startsWith(text) ? MORE : DIFFERENT;
    }
}
