package com.shurufa.ime;

import java.util.List;

/** One step from the active tile, even when a drag starts on a different tile.
 * The grid is frozen for the gesture. Never commit a stale index after a
 * layout, page or enabled-keyboard change. Distances passed here are in dp. */
final class ModeSwipe {
    static final String ENABLED = "input_switch_swipe";
    static final String QUICK = "input_switch_hold_swipe";
    private List<String> items;
    private int origin, columns, capacity;
    private int target = -1;

    static int columns(int count, boolean swipe) {
        if (swipe && count == 2) return 1; // up/down also work for a bilingual pair
        return count <= 4 ? Math.min(2, count) : 3;
    }

    void start(List<String> modes, String current, int cols, int perPage, int page) {
        cancel();
        int index = modes.indexOf(current);
        if (modes.size() < 2 || index < 0 || cols < 1 || perPage < 1 || index / perPage != page) return;
        items = modes;
        origin = index;
        columns = cols;
        capacity = perPage;
    }

    boolean valid(List<String> modes, String current, int cols, int perPage, int page) {
        return items != null && columns == cols && capacity == perPage && page == origin / capacity
                && items.equals(modes) && current.equals(items.get(origin));
    }

    void move(float dx, float dy) {
        move(dx,dy,false);
    }

    void move(float dx, float dy, boolean held) {
        target = -1;
        if (items == null) return;
        float x = Math.abs(dx), y = Math.abs(dy);
        // The switch key is usually on the bottom row, close to the navigation bar.
        if (Math.max(x, y) < (held ? 16 : 24) || Math.min(x, y) > .7f * Math.max(x, y)) return;
        int next;
        if (y > x) next = origin + (dy > 0 ? columns : -columns);
        else {
            next = origin + (dx > 0 ? 1 : -1);
            if (next / columns != origin / columns) return;
        }
        if (next >= 0 && next < items.size()) target = next;
    }

    int page(int fallback) { return target < 0 ? fallback : target / capacity; }
    String preview() { return target < 0 ? null : items.get(target); }
    void cancel() { items = null; target = -1; }
}
