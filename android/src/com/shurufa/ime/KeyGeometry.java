package com.shurufa.ime;

/**
 * Logical keys used by the lexicons and spelling models. A visual layout can
 * move a button without changing its code or the dictionary's T9 index.
 */
final class KeyGeometry {
    private KeyGeometry() {}

    static final class Center {
        final float x, y;
        Center(float x, float y) { this.x = x; this.y = y; }
    }

    private static final Center[] CENTERS = new Center[26];
    static {
        String[] rows = TypingRules.QWERTY;
        for (int r = 0; r < rows.length; r++) {
            float indent = (rows[0].length() - rows[r].length()) / 2f;
            for (int i = 0; i < rows[r].length(); i++)
                CENTERS[rows[r].charAt(i) - 'a'] = new Center(indent + i, r);
        }
    }

    static Center center(char c) {
        return c >= 'a' && c <= 'z' ? CENTERS[c - 'a'] : null;
    }

    static double distance(char a, char b) {
        Center pa = center(a), pb = center(b);
        if (pa == null || pb == null) return 9;
        double dx = pa.x - pb.x, dy = pa.y - pb.y;
        return Math.sqrt(dx * dx + dy * dy);
    }

    static String neighbours(char c) {
        return c >= 'a' && c <= 'z' ? TypingRules.NEAR[c - 'a'] : "";
    }

    static boolean isDigit(char c) { return c >= '0' && c <= '9'; }

    static char t9Digit(char c) {
        return c >= 'a' && c <= 'z' ? TypingRules.DIGITS.charAt(c - 'a') : c;
    }

    static String toT9(String text) {
        int first = 0;
        while (first < text.length() && text.charAt(first) == t9Digit(text.charAt(first))) first++;
        if (first == text.length()) return text;
        StringBuilder out = new StringBuilder(text.length()).append(text, 0, first);
        for (int i = first; i < text.length(); i++) out.append(t9Digit(text.charAt(i)));
        return out.toString();
    }
}
