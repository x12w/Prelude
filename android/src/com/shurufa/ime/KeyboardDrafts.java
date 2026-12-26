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
    final String[] modes;
    private final Draft[] pages;
    private final SharedPreferences prefs;

    static final class Draft {
        KeyboardLayout page;
        private String original;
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
            return restoreOrAdd(keys,KeyboardFit.reference(page));
        }

        KeyboardLayout restoreOrAdd(List<String> keys,KeyboardFit fit) {
            for (Iterator<String> it = undo.descendingIterator(); it.hasNext();) {
                KeyboardLayout prior = KeyboardLayout.decode(page.mode, layoutOf(it.next()), true);
                if (prior == null || prior.rows != page.rows || !prior.cells.keySet().containsAll(keys)) continue;
                KeyboardLayout out = new KeyboardLayout(page);
                // If closing the holes is the only geometric change, put back
                // the entire affected row. Keep later toolbar and symbol edits.
                if (KeyboardFill.remove(prior,keys,true).cells.equals(page.cells)) {
                    out.cells.clear();
                    out.cells.putAll(prior.cells);
                    return out;
                }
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
            return KeyboardEdit.add(page, keys, fit);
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

        // 兼容旧版 Activity 暂存的撤销项，只恢复第一行的键盘布局。
        private static String layoutOf(String state) {
            int end = state.indexOf('\n');
            return end < 0 ? state : state.substring(0, end);
        }

        void step(boolean forward) {
            ArrayDeque<String> source = forward ? redo : undo;
            if (source.isEmpty()) return;
            KeyboardLayout next = page.decodeDraft(layoutOf(source.removeLast()));
            if (next == null) return;
            (forward ? undo : redo).addLast(page.encode());
            next.size = page.size;
            page = next;
        }
    }

    KeyboardDrafts(SharedPreferences prefs) { this(prefs, null); }

    // 从引导打开编辑器时，把已有的试选结果作为起点。编辑器返回前不改正式设置。
    KeyboardDrafts(SharedPreferences prefs, String[] initial) { this(prefs,initial,null); }

    // An editor opened from a method owns only that method. Setup edits the selected set.
    KeyboardDrafts(SharedPreferences prefs, String[] initial, String only) {
        if (only != null && !KeyboardLayout.known(only)) throw new IllegalArgumentException("unknown layout");
        this.prefs = prefs;
        modes = only == null ? InputChoices.modes(prefs) : new String[]{only};
        pages = new Draft[modes.length];
        KeyboardLayout[] seed = decodeAll(initial);
        for (int i = 0; i < pages.length; i++)
            pages[i] = new Draft(seed != null ? seed[i] : KeyboardLayout.read(prefs, modes[i]));
    }

    private KeyboardLayout[] decodeAll(String[] state) {
        if (state == null || state.length != modes.length) return null;
        KeyboardLayout[] next = new KeyboardLayout[modes.length];
        for (int i = 0; i < modes.length; i++) {
            next[i] = KeyboardLayout.decode(modes[i], state[i], false);
            if (next[i] == null || !next[i].applyScheme(prefs)) return null;
        }
        return next;
    }

    String[] snapshot() {
        String[] state = new String[pages.length];
        for (int i = 0; i < state.length; i++) state[i] = pages[i].page.encode();
        return state;
    }

    boolean restore(String[] state) {
        KeyboardLayout[] next = decodeAll(state);
        if (next == null) return false;
        for (int i = 0; i < pages.length; i++) pages[i].page = next[i];
        return true;
    }

    boolean save(SharedPreferences prefs, String primary) {
        return save(prefs,primary,prefs.getBoolean("start_english",false));
    }

    boolean save(SharedPreferences prefs, String primary, boolean english) {
        // Each UI checks its actual viewport first. Even callers without a
        // screen must respect the minimum proportions on a roomy tablet.
        if (invalid()!=null || tooSmall(840,1000,1)!=null) return false;
        if (primary != null && ("english".equals(primary)
                || !modes[index(primary)].equals(primary))) return false;
        SharedPreferences.Editor editor = prefs.edit();
        if (primary != null) {
            editor.putString("mode",primary).putBoolean("start_english", english);
            LanguageProfile p = LanguageProfile.get(primary);
            if (p != null) {
                String prior=prefs.getString("mode","qwerty");
                if (!prior.startsWith("ext.")) editor.putString("last_chinese",prior);
                editor.putString("preferred_"+p.code,primary);
            }
        }
        for (Draft d : pages)
            if (d.dirty()) editor.putString(KeyboardLayout.key(d.page.mode), d.page.encode());
        editor.apply();
        // 引导从试打返回后可以再次保存，包括把刚改的按键恢复成进引导之前的样子。
        for (Draft d : pages) d.original = d.page.encode();
        return true;
    }

    int index(String mode) {
        for (int i=0; i<modes.length; i++) if (modes[i].equals(mode)) return i;
        return 0;
    }
    String[] names() {
        String[] names = new String[modes.length];
        for (int i=0; i<pages.length; i++) names[i]=pages[i].page.name();
        return names;
    }
    Draft get(String mode) { return pages[index(mode)]; }

    boolean dirty() {
        for (Draft draft : pages) if (draft.dirty()) return true;
        return false;
    }

    // Check only boards being written. An unrelated legacy layout must never
    // prevent the user from changing another language or repairing one board.
    Draft tooSmall(int widthDp,int heightDp,int sharedRows) {
        for (Draft draft:pages) if (draft.dirty() && !new KeyboardFit(draft.page,widthDp,heightDp,sharedRows)
                .small(draft.page).isEmpty()) return draft;
        return null;
    }

    /** 一次验证所有草稿，检查通过才交给同一个 SharedPreferences.Editor。 */
    Draft invalid() {
        for (Draft draft : pages) if (draft.page.problem() != null) return draft;
        return null;
    }
}
