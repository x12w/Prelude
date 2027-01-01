package com.shurufa.ime;

/** Edits are measured in the original keystrokes, never in rendered labels. */
final class PinyinDraft {
    private PinyinDraft() {}

    static String remaining(String raw, int consumed) {
        int at = Math.min(raw.length(), Math.max(0, consumed));
        while (at < raw.length() && raw.charAt(at) == '\'') at++;
        return raw.substring(at);
    }

    /** Reject a stale tap rather than consuming digits from a different spelling. */
    static String lock(String raw, String syllable) {
        int start = 0;
        while (start < raw.length() && !Character.isDigit(raw.charAt(start))) start++;
        int end = start + syllable.length();
        if (syllable.isEmpty() || end > raw.length()) return raw;
        for (int i = 0; i < syllable.length(); i++) {
            char c = syllable.charAt(i);
            if (c < 'a' || c > 'z' || KeyGeometry.t9Digit(c) != raw.charAt(start + i)) return raw;
        }
        return raw.substring(0, start) + syllable + "'" + remaining(raw, end);
    }

    /** A backspace at the end of a locked T9 syllable restores its original digits. */
    static String unlock(String raw, int caret) {
        if (caret >= 0 && caret != raw.length() || raw.length() < 2 || !raw.endsWith("'")) return raw;
        int end = raw.length() - 1, start = end;
        while (start > 0 && Character.isLetter(raw.charAt(start - 1))) start--;
        return start == end ? raw : raw.substring(0, start) + KeyGeometry.toT9(raw.substring(start, end));
    }
}
