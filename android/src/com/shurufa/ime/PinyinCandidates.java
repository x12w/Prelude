package com.shurufa.ime;

import java.util.ArrayList;
import java.util.List;

/**
 * One immutable query captures the keys before a worker is scheduled. The
 * host owns scheduling and cancellation. Both use the same candidate cuts.
 */
final class PinyinCandidates {
    private static final int PREVIEW_WINDOW = 64;
    final String raw, query;
    final boolean nine;
    private final boolean interrupted;

    static PinyinCandidates live(String mode, String raw, boolean nine) {
        return new PinyinCandidates(raw, CodeKeys.query(mode, raw), nine, Integer.MAX_VALUE);
    }

    static PinyinCandidates preview(String mode, String raw) {
        return new PinyinCandidates(raw, CodeKeys.query(mode, raw), "t9".equals(mode),
                longDraft(mode) ? PREVIEW_WINDOW : Integer.MAX_VALUE);
    }

    private static boolean longDraft(String mode) {
        return "t9".equals(mode) || "qwerty".equals(mode);
    }

    // Bound prediction work independently of the editable spelling.
    static int previewCapacity(String mode) {
        return longDraft(mode) ? 4 * PREVIEW_WINDOW : 32;
    }

    private PinyinCandidates(String raw, String code, boolean nine, int window) {
        this.raw = raw;
        this.nine = nine;
        if (code.length() > window) {
            int boundary = code.lastIndexOf('\'', window);
            query = code.substring(0, boundary >= window / 2 ? boundary : window);
        } else query = code;
        interrupted = query.length() < code.length() && code.charAt(query.length()) != '\'';
    }

    List<Engine.Candidate> lookup(Engine engine) {
        engine.t9 = nine;
        List<Engine.Candidate> words = engine.query(query, false);
        if (!interrupted) return words;
        // The last syllable may cross the window. Only keep cuts that leave
        // all unexamined keys for the next query.
        ArrayList<Engine.Candidate> pieces = new ArrayList<>();
        for (Engine.Candidate c : words)
            if (c.consumed > 0 && c.consumed < query.length() && !c.completion && !c.isSymbol()) pieces.add(c);
        return pieces;
    }

    List<String> syllables(Engine engine) {
        return nine ? engine.t9Syllables(raw, new int[1]) : null;
    }

    String display(Engine engine, List<Engine.Candidate> words) {
        return displayOf(engine, words, raw, nine);
    }

    /** 输入行显示的内容。全键：始终是用户实际按下的字母，只在首选的切分与原字母一致时加上分隔（纠错不改写输入行）；
     *  九键：按键是数字，显示首选对应的拼音 */
    static String displayOf(Engine e, List<Engine.Candidate> r, String in, boolean t9) {
        if (r.isEmpty()) return in;
        if (!t9) return e.segmentation(in,r);
        Engine.Candidate top = r.get(0);
        String disp = top.entered != null ? top.entered : e.pinyinOf(top);
        if (in.indexOf('v') < 0) disp = Engine.ueSpelling(disp);
        if (top.consumed < in.length()) disp += "'" + PinyinDraft.remaining(in, top.consumed);
        return disp;
    }

    // A displayed English first choice consumes the whole literal, even if
    // the Chinese candidate under it only covers a prefix. A partial Chinese
    // choice still needs the worker to convert the unconsumed suffix.
    static boolean canConfirm(CandidateRow row, List<Engine.Candidate> words, String raw, boolean mixed) {
        if (words.isEmpty() || words.get(0).prediction) return false;
        CandidateRow.Choice first = row.choice(0);
        if (first == null) return false;
        if (first.kind == CandidateRow.Kind.ENGLISH) return mixed && first.value.equals(raw);
        return first.kind == CandidateRow.Kind.ORIGINAL && first.sourceIndex == 0
                && PinyinDraft.remaining(raw, words.get(0).consumed).isEmpty();
    }

    static CandidateRow row(List<Engine.Candidate> words, String raw, String badge) {
        ArrayList<String> badges = new ArrayList<>(words.size());
        for (Engine.Candidate item : words) badges.add(item.completion ? badge : "");
        return new CandidateRow(labels(words, raw), badges);
    }

    // A literal symbol outranks a similar emoji or a non-leading English completion.
    private static int afterSymbol(List<Engine.Candidate> words, int at) {
        if (at > 0) for (int i = at; i < Math.min(3, words.size()); i++)
            if (words.get(i).isSymbol()) return i + 1;
        return at;
    }

    static void insertEnglish(CandidateRow row, List<Engine.Candidate> words, String input,
                              Engine engine, EnglishEngine english, int shift) {
        MixedCandidates mixed = MixedCandidates.rank(input, engine, english, shift);
        if (mixed.position < 0) return;
        int at = Math.min(afterSymbol(words, mixed.position), words.size());
        for (String word : mixed.words(input, english)) row.insert(at++, CandidateRow.Kind.ENGLISH, word);
    }

    static int emojiPosition(CandidateRow row, List<Engine.Candidate> words,
                             EmojiSuggestions pool, List<String> recent, double penalty) {
        for (int i = 0; i < words.size(); i++) {
            Engine.Candidate c = words.get(i);
            if (c.isSymbol()) pool.reserveSymbol(c.text, row.displayIndex(i));
        }
        if (pool.empty()) return 2;
        double score = pool.strongest(recent) - penalty;
        int ahead = 0;
        for (int i = 0; i < Math.min(4, words.size()); i++)
            if (words.get(i).score >= score) ahead++;
        return row.displayIndex(afterSymbol(words, Math.max(2, ahead)));
    }

    // A correction and a literal first character may have identical text
    // (qianga → 强 or 强 + a). Mixed input can also have two valid cuts.
    // The candidate and its tap index remain unchanged.
    static ArrayList<String> labels(List<Engine.Candidate> row, String raw) {
        ArrayList<String> labels = new ArrayList<>(row.size());
        java.util.HashSet<String> repairs = null;
        for (Engine.Candidate c : row) {
            labels.add(c.alternateCut && c.consumed > 0 && c.consumed < raw.length()
                    ? c.text + " · " + raw.substring(0, c.consumed) : c.text);
            if (c.corrected && c.consumed == raw.length() && c.text.length() == 1) {
                if (repairs == null) repairs = new java.util.HashSet<>();
                repairs.add(c.text);
            }
        }
        if (repairs != null) for (int i = 0; i < row.size(); i++) {
            Engine.Candidate c = row.get(i);
            if (c.corrected || c.consumed <= 0 || c.consumed >= raw.length() || !repairs.contains(c.text)) continue;
            int end = raw.charAt(c.consumed - 1) == '\'' ? c.consumed - 1 : c.consumed;
            labels.set(i, c.text + " · " + raw.substring(0, end));
        }
        return labels;
    }
}
