package com.shurufa.ime;

import android.content.SharedPreferences;

import java.util.ArrayDeque;

/** 每种输入方式独立的未保存编辑与撤销栈。布局/符号的撤销不改变尺寸。 */
final class KeyboardDrafts {
    static final int HISTORY = 24;
    private final Draft[] pages = new Draft[KeyboardLayout.MODES.length];

    static final class Draft {
        KeyboardLayout page;
        final String original;
        String selection;
        final ArrayDeque<String> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();

        Draft(KeyboardLayout page) {
            this.page = page;
            this.original = page.encode();
        }

        boolean dirty() { return !original.equals(page.encode()); }

        void edit(KeyboardLayout next) {
            String current = page.encode();
            if (next == null || current.equals(next.encode())) return;
            if (undo.size() >= HISTORY) undo.removeFirst();
            undo.addLast(current);
            redo.clear();
            page = next;
        }

        void step(boolean forward) {
            ArrayDeque<String> source = forward ? redo : undo;
            if (source.isEmpty()) return;
            KeyboardLayout next = KeyboardLayout.decode(page.mode, source.removeLast(), true);
            if (next == null) return;
            (forward ? undo : redo).addLast(page.encode());
            next.size = page.size;
            page = next;
        }
    }

    KeyboardDrafts(SharedPreferences prefs) {
        for (int i = 0; i < pages.length; i++) pages[i] = new Draft(KeyboardLayout.read(prefs, KeyboardLayout.MODES[i]));
    }

    Draft get(String mode) { return pages[KeyboardLayout.index(mode)]; }

    boolean dirty() {
        for (Draft draft : pages) if (draft.dirty()) return true;
        return false;
    }

    /** 一次验证所有草稿，检查通过才交给同一个 SharedPreferences.Editor。 */
    Draft invalid() {
        for (Draft draft : pages) if (draft.page.problem() != null) return draft;
        return null;
    }
}
