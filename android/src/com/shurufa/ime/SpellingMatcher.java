package com.shurufa.ime;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Align validated syllables without consulting the live engine or user profile. */
abstract class SpellingMatcher {
    static final int MAX_KEYS = 160;

    static boolean validReading(String text, String reading) {
        if (reading == null || reading.length() > 7 * text.length() - 1) return false;
        String[] syllables = reading.split(" ", -1);
        if (text.length() != syllables.length) return false;
        for (String syl : syllables) if (!SYLLABLES.contains(syl)) return false;
        return true;
    }

    private static final Set<String> SYLLABLES =
            new HashSet<>(Arrays.asList(LearningRules.SYLLABLES.split(" ")));

    static String ueSpelling(String reading) {
        if (reading.indexOf("ve") < 0) return reading;
        return reading.replace("nve","nue").replace("lve","lue");
    }

    static boolean matchesUe(String code, int at, String syllable) {
        return syllable.equals("nve") && code.startsWith("nue",at)
                || syllable.equals("lve") && code.startsWith("lue",at);
    }

    final int path(String code, String[] syllables, boolean tail, boolean nine,
                   int[] ends, int from, boolean prefix) {
        int n = code.length(), count = syllables.length - from;
        if (from < 0 || count <= 0 || n == 0 || !prefix && n < count || n > 7 * count
                || ends != null && (prefix || from != 0 || ends.length != count)) return -1;
        return align(code, syllables, tail, nine, ends, from, prefix);
    }

    abstract int align(String code, String[] syllables, boolean tail, boolean nine,
                       int[] ends, int from, boolean prefix);

    // Only a positive omission count constitutes an abbreviation. Preserve
    // empty rows so a candidate keeps the same index throughout a batch.
    char[] abbreviations(String code, String[][] readings, int count) {
        char[] values = new char[count];
        for (int i = 0; i < count; i++)
            if (readings[i] != null)
                values[i] = (char)Math.max(0, path(code, readings[i], false, false, null, 0, false));
        return values;
    }
}
