package com.shurufa.ime;

import java.util.List;

/** Shape-table results and hints share the same tap indices in both editors. */
final class ShapeCandidates {
    private ShapeCandidates() {}

    static void insertSymbol(CandidateRow row, EmojiSuggestions emoji) {
        if (row.size() == 0) return;
        String symbol = SymbolNames.find("zh", row.labels().get(0));
        if (symbol == null || row.labels().contains(symbol)) return;
        row.insert(1, CandidateRow.Kind.SYMBOL, symbol);
        emoji.reserveSymbol(symbol, 1);
    }

    static void stroke(StrokeTable table, String raw, List<String> labels, List<String> hints) {
        for (StrokeTable.Item item : table.lookup(raw, StrokeTable.LIMIT)) {
            labels.add(item.text);
            hints.add(item.rest.length() <= 4 ? item.rest : "");
        }
    }

    static void wubi(WubiTable table, String raw, boolean showHints, List<String> labels, List<String> hints) {
        for (WubiTable.Item item : table.lookup(raw, 40)) {
            labels.add(item.text);
            if (showHints) hints.add(item.rest);
        }
    }
}
