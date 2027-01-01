package com.shurufa.ime;

/** Reference implementation for SDK-only builds and long legacy inputs. */
final class JavaSpelling extends SpellingMatcher {
    static final JavaSpelling INSTANCE = new JavaSpelling();
    private JavaSpelling() {}

    @Override int align(String code, String[] syllables, boolean allowTail, boolean nine,
                        int[] ends, int from, boolean prefix) {
        int n = code.length(), count = syllables.length - from;
        int[] reach = new int[n+1];
        byte[] steps = ends == null ? null : new byte[syllables.length * (n+1)];
        reach[0] = 1; // 0 不可达，其他值为最少省略数加一
        int hi = 0;
        for (int k = 0; k < count; k++) {
            String s = syllables[from+k];
            if (s.isEmpty()) return -1;
            // Sentence models and word continuations also accept the leading
            // vowel of a zero-initial syllable (e.g. a for ai) in mixed input.
            boolean initial = s.length()>1 && ("bpmfdtnlgkhjqxzcsrwy".indexOf(s.charAt(0))>=0
                    || (ends != null || prefix) && "aoe".indexOf(s.charAt(0))>=0);
            boolean retroflex = s.startsWith("zh") || s.startsWith("ch") || s.startsWith("sh");
            int next = -1;
            for (int i = hi; i >= k; i--) {
                int value = reach[i];
                if (value == 0) continue;
                reach[i] = 0;
                if (i == n) continue;
                // A nine-key code can contain a locked text syllable followed by digits.
                String segment = nine && Character.isDigit(code.charAt(i)) ? KeyGeometry.toT9(s) : s;
                if (code.charAt(i) != segment.charAt(0)) continue;
                // Keep a partial "lu" on the way to the accepted alias "lue".
                if (prefix && !nine && i+1 < n && code.charAt(i+1) == 'u')
                    segment = ueSpelling(segment);
                for (int len = 1; len <= s.length(); len++) {
                    boolean full = len == s.length();
                    boolean tail = allowTail && (prefix || k == count-1) && i+len == n && len >= 2;
                    if (!full && !tail && !(initial && (len == 1 || (len == 2 && retroflex)))) continue;
                    if (!code.regionMatches(i, segment, 0, len)
                            && !(full && matchesUe(code, i, segment))) continue;
                    int end = i + len;
                    if (end < n && (code.charAt(end) == '\'' || nine && code.charAt(end) == '1')) end++;
                    int v = full ? value : value + 1;
                    if (prefix && end == n) return v - 1;
                    if (reach[end] == 0 || v < reach[end]) {
                        reach[end] = v;
                        if (steps != null) steps[k * (n+1) + end] = (byte)(end - i);
                    }
                    next = Math.max(next, end);
                }
            }
            if (next < 0) return -1;
            hi = next;
        }
        if (steps != null && reach[n] > 0) {
            int end = n;
            for (int k = syllables.length-1; k >= 0; k--) {
                ends[k] = end;
                end -= steps[k * (n+1) + end];
            }
        }
        return reach[n]-1;
    }
}
