package com.shurufa.ime;

import android.content.SharedPreferences;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;

/** 每种输入方式独立的未保存编辑与撤销栈。布局/符号的撤销不改变尺寸。 */
final class KeyboardDrafts {
    static final int HISTORY = 24;
    private final Draft[] pages = new Draft[KeyboardLayout.MODES.length];

    static final class Draft {
        KeyboardLayout page;
        final String original;
        String selection;
        final LinkedHashSet<String> batch = new LinkedHashSet<>();

        void selectBatch(Collection<String> keys) {
            batch.clear();
            batch.addAll(keys);
            syncBatch();
        }

        void toggle(String id) {
            if (!page.cells.containsKey(id)) return;
            if (!batch.remove(id)) {
                batch.add(id);
                selection = id;
            }
            syncBatch();
        }

        // 最后点选的按键是整行、整列选择的基准。切换键盘、撤销或删除后不保留失效按键。
        void syncBatch() {
            batch.retainAll(page.cells.keySet());
            if (!batch.contains(selection)) {
                selection = null;
                for (String key : batch) selection = key;
            }
        }

        final ArrayDeque<String> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();

        Draft(KeyboardLayout page) {
            this.page = page;
            this.original = page.encode();
        }

        /** 补回时优先使用删除前的自定义位置，其他编辑与符号映射保持不变。 */
        KeyboardLayout restoreOrAdd(List<String> keys) {
            for (Iterator<String> it = undo.descendingIterator(); it.hasNext();) {
                KeyboardLayout prior = KeyboardLayout.decode(page.mode, layoutOf(it.next()), true);
                if (prior == null || prior.rows != page.rows || !prior.cells.keySet().containsAll(keys)) continue;
                KeyboardLayout out = new KeyboardLayout(page);
                for (String id : keys) if (!out.cells.containsKey(id)) out.cells.put(id, prior.cells.get(id));
                if (out.geometryProblem() == null) {
                    // 仅撤回删除时也恢复原来的序列化顺序，避免产生未保存的假变更。
                    if (out.cells.equals(prior.cells)) {
                        out.cells.clear();
                        out.cells.putAll(prior.cells);
                    }
                    return out;
                }
                break; // 旧位置已被占用，按当前画布找空位。
            }
            return KeyboardEdit.add(page, keys);
        }

        boolean dirty() { return !original.equals(page.encode()); }

        void edit(KeyboardLayout next) { edit(next, null, null); }

        // 方案可同时改当前键盘的映射和共用样式，合并成一次撤销。元数据仅随草稿保存。
        void edit(KeyboardLayout next, String before, String after) {
            String current = page.encode();
            boolean style = before != null && after != null && !before.equals(after);
            if (next == null || (!style && current.equals(next.encode()))) return;
            if (undo.size() >= HISTORY) undo.removeFirst();
            undo.addLast(style ? current + "\n" + after + "\n" + before : current);
            redo.clear();
            page = next;
        }

        private static String layoutOf(String state) {
            int end = state.indexOf('\n');
            return end < 0 ? state : state.substring(0, end);
        }

        void step(boolean forward) { step(forward, null); }

        String step(boolean forward, String active) {
            ArrayDeque<String> source = forward ? redo : undo;
            if (source.isEmpty()) return active;
            String state = source.removeLast();
            KeyboardLayout next = KeyboardLayout.decode(page.mode, layoutOf(state), true);
            if (next == null) return active;
            String reverse = page.encode();
            String[] parts = state.split("\n", -1);
            // 另一个键盘或样式页已经换过样式时，不能覆盖后来选的样式。
            if (parts.length == 3 && parts[1].equals(active)) {
                reverse += "\n" + parts[2] + "\n" + active;
                active = parts[2];
            }
            (forward ? undo : redo).addLast(reverse);
            next.size = page.size;
            page = next;
            return active;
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
