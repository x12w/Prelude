package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Map;
import static com.shurufa.ime.KeyboardLayout.Box;

/** Adapt portable key IDs to the host's current layout. Never write the
 * overlay back to a user draft or pass it through the split editor. */
final class KeyboardOverlay {
    private KeyboardOverlay() {}

    static KeyboardLayout apply(KeyboardLayout base, KeyboardExtension layout) {
        if (layout == null) return base;
        Map<String, String> mapping = layout.positions.get(base.mode);
        if (mapping == null || !base.cells.keySet().containsAll(mapping.keySet())) return base;
        KeyboardLayout result = new KeyboardLayout(base);
        Map<String, Integer> weights = layout.weights.get(base.mode);
        if (weights != null) resize(result, weights);
        Map<String, Box> cells = weights == null ? base.cells : new java.util.LinkedHashMap<>(result.cells);
        result.cells.clear();
        for (Map.Entry<String, Box> slot : cells.entrySet()) {
            String id = slot.getKey();
            result.cells.put(mapping.getOrDefault(id, id), slot.getValue());
        }
        return result.problem() == null ? result : base;
    }

    // Fit each contiguous run into its original rectangle. Do not bridge a
    // split keyboard's gap, cross a toolbar or move an unlisted neighbor.
    private static void resize(final KeyboardLayout board, Map<String, Integer> weights) {
        final Map<String, Box> cells = board.cells;
        ArrayList<String> slots = new ArrayList<>(weights.keySet());
        slots.sort(new Comparator<String>() {
            public int compare(String a, String b) {
                Box x = cells.get(a), y = cells.get(b);
                return x.y == y.y ? x.x - y.x : x.y - y.y;
            }
        });
        for (int start = 0; start < slots.size();) {
            Box first = cells.get(slots.get(start));
            int end = start, right = first.x, total = 0;
            while (end < slots.size()) {
                String id = slots.get(end);
                Box b = cells.get(id);
                if (b.y != first.y || b.h != first.h || b.x != right) break;
                total += b.w * weights.get(id);
                right = b.right();
                end++;
            }
            int left = first.x, used = 0;
            for (int i = start; i < end; i++) {
                String id = slots.get(i);
                used += cells.get(id).w * weights.get(id);
                int edge = first.x + Math.round((right - first.x) * (float)used / total);
                cells.put(id, new Box(left, first.y, edge - left, first.h));
                left = edge;
            }
            start = end;
        }
    }
}
