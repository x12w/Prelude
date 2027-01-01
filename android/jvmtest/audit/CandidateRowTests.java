package com.shurufa.ime;

import com.shurufa.ime.CandidateRow.Kind;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Candidate positions, original cuts and badges must always describe the same action. */
final class CandidateRowTests {
    private static int checks;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private static void overlapping(int english, int symbol, int emoji, int shortcut) {
        List<String> labels = Arrays.asList("同", "同", "同");
        List<String> hints = Arrays.asList("a", "b", "c");
        CandidateRow row = CandidateRow.borrow(labels, hints);
        check(row.labels() == labels && row.hints() == hints, "no copies for a plain strip");
        List<Kind> expected = new ArrayList<>(Collections.nCopies(3, Kind.ORIGINAL));
        row.insert(english, Kind.ENGLISH, "同");
        expected.add(english, Kind.ENGLISH);
        row.insert(symbol, Kind.SYMBOL, "同");
        expected.add(symbol, Kind.SYMBOL);
        row.insert(emoji, Kind.EMOJI, "同");
        expected.add(emoji, Kind.EMOJI);
        row.insert(shortcut, Kind.SHORTCUT, "同");
        expected.add(shortcut, Kind.SHORTCUT);
        check(labels.size() == 3 && hints.size() == 3 && row.size() == 7, "borrowed candidates preserved");
        check(row.choice(-1) == null && row.choice(row.size()) == null, "ignore invalid taps");
        int source = 0;
        for (int i = 0; i < row.size(); i++) {
            CandidateRow.Choice choice = row.choice(i);
            check(choice.kind == expected.get(i) && "同".equals(choice.value), "lookup by position");
            if (choice.kind == Kind.ORIGINAL) {
                check(choice.sourceIndex == source && row.displayIndex(source) == i, "round trip");
                check(row.hints().get(i).equals(hints.get(source++)), "original badge");
            } else check(choice.sourceIndex == -1 && row.hints().get(i).isEmpty(), "inserted badge");
        }
        check(row.displayIndex(source) == row.size() && row.count(Kind.ORIGINAL) == 3, "end boundary");
    }

    private static void shortcuts() {
        LocalDateTime now = LocalDateTime.of(2026, 1, 2, 9, 30);
        List<String> words = Arrays.asList("日", "期", "分", "词");
        for (boolean nine : new boolean[]{false, true}) {
            CandidateRow row = CandidateRow.borrow(words, Collections.<String>emptyList());
            check(SpecialInput.insertShortcuts(row, nine ? KeyGeometry.toT9("riqi") : "ri'qi", "", nine, now),
                    "date shortcuts");
            check(row.count(Kind.SHORTCUT) == (nine ? 1 : 2) && row.hints().isEmpty(), "no synthetic hints");
            check(row.choice(nine ? 3 : 1).kind == Kind.SHORTCUT && row.choice(0).sourceIndex == 0,
                    "date placement after reserved choices");
        }
        CandidateRow row = CandidateRow.empty();
        check(SpecialInput.insertShortcuts(row, "", "1+2=", false, now), "empty base with a calculation");
        check(row.choice(0).kind == Kind.SHORTCUT && "3".equals(row.choice(0).value), "numeric result");
    }

    private static void shapes() {
        CandidateRow row = CandidateRow.borrow(Arrays.asList("问号", "问"), Arrays.asList("w", "m"));
        ShapeCandidates.insertSymbol(row, new EmojiSuggestions());
        ShapeCandidates.insertSymbol(row, new EmojiSuggestions());
        check(row.size() == 3 && row.choice(1).kind == Kind.SYMBOL && "？".equals(row.choice(1).value),
                "literal inserted once");
        check(row.choice(2).sourceIndex == 1 && row.hints().equals(Arrays.asList("w", "", "m")),
                "shape hint after a symbol");
    }

    public static void main(String[] args) {
        for (int a = 0; a <= 3; a++) for (int b = 0; b <= 4; b++)
            for (int c = 0; c <= 5; c++) for (int d = 0; d <= 6; d++) overlapping(a, b, c, d);
        shortcuts();
        shapes();
        System.out.println("PASS " + checks + " candidate strip checks");
    }
}
