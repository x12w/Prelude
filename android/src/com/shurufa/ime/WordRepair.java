package com.shurufa.ime;

import java.util.ArrayList;
import java.util.List;

/** 固定大小的全拼索引。只查主词表中 2–6 个音节的整词，不为每个编辑变体再跑一次解码。 */
final class WordRepair {
    static final int MAX_LENGTH = 18;
    static final double EXTRA_KEY = 4.2;
    private static final int MASK = (1 << 17) - 1;
    private final int[] head = new int[MASK + 1], next;
    private final List<short[]> readings;
    private final List<String> names;
    private static final String[] ADJACENT = neighbours();

    WordRepair(List<short[]> readings, List<String> names, int size) {
        this.readings = readings;
        this.names = names;
        next = new int[size];
        for (int id = size - 1; id >= 0; id--) {
            short[] syllables = readings.get(id);
            if (syllables.length < 2 || syllables.length > 6) continue;
            int h = 0, n = 0;
            for (short sy : syllables) {
                String s = names.get(sy);
                for (int j = 0; j < s.length(); j++) h = 31 * h + s.charAt(j);
                n += s.length();
            }
            if (n < 4 || n > MAX_LENGTH + 1) continue;
            int slot = bucket(h);
            next[id] = head[slot];
            head[slot] = id + 1;
        }
    }

    private static int bucket(int h) { return (h ^ (h >>> 16)) & MASK; }

    private static String[] neighbours() {
        String[] rows = new String[26];
        for (char a = 'a'; a <= 'z'; a++) {
            StringBuilder near = new StringBuilder();
            for (char b = 'a'; b <= 'z'; b++)
                if (a != b && Engine.keyDistance(a, b) <= 1.2) near.append(b);
            rows[a - 'a'] = near.toString();
        }
        return rows;
    }

    static final class Match {
        final int id;
        final double cost;
        final boolean tail;
        Match(int id, double cost, boolean tail) { this.id = id; this.cost = cost; this.tail = tail; }
    }

    // The sentence search may need this result before the normal repair
    // pass. Share one lookup only for the lifetime of the current query.
    final class Query {
        private final String code;
        private ArrayList<Match> edits;

        Query(String code) { this.code=code; }

        List<Match> matches() {
            if (edits==null) {
                edits=new ArrayList<>();
                find(code,edits);
            }
            return edits;
        }
    }

    // 同一串输入只容许一次编辑。漏打尾字母由严格的尾音分支处理，避免重复奖励。
    void find(String code, ArrayList<Match> out) {
        int n = code.length();
        if (n < 3 || n > MAX_LENGTH) return;
        char[] buf = new char[n + 1];
        code.getChars(0, n, buf, 0);
        for (int i = 0; i < n; i++) {
            char c = buf[i];
            if (c < 'a' || c > 'z') return;
            if (i + 1 < n && buf[i + 1] != c) {
                buf[i] = buf[i + 1];
                buf[i + 1] = c;
                lookup(buf, n, i, 2.15, out);
                buf[i + 1] = buf[i];
                buf[i] = c;
            }
            String near = ADJACENT[c - 'a'];
            for (int j = 0; j < near.length(); j++) {
                buf[i] = near.charAt(j);
                lookup(buf, n, i, 2.85, out);
            }
            buf[i] = c;
            if (n > 4 && (i == 0 || buf[i - 1] != c)) {
                boolean repeat = i + 1 < n && buf[i + 1] == c;
                System.arraycopy(buf, i + 1, buf, i, n - i - 1);
                lookup(buf, n - 1, i, repeat ? 1.35 : EXTRA_KEY, out, repeat);
                System.arraycopy(buf, i, buf, i + 1, n - i - 1);
                buf[i] = c;
            }
        }
        for (int i = n - 1; i > 0; i--) {
            buf[i + 1] = code.charAt(i);
            for (char c = 'a'; c <= 'z'; c++) {
                buf[i] = c;
                lookup(buf, n + 1, i, 2.95, out);
            }
        }
    }

    private void lookup(char[] letters, int n, int edit, double cost, ArrayList<Match> out) {
        lookup(letters,n,edit,cost,out,false);
    }

    private void lookup(char[] letters, int n, int edit, double cost, ArrayList<Match> out, boolean repeat) {
        int h = 0;
        for (int i = 0; i < n; i++) h = 31 * h + letters[i];
        // 哈希仅用于定位，逐字母复核。改变声母的路径需要更强的语言证据。
        entries: for (int p = head[bucket(h)]; p != 0; p = next[p - 1]) {
            int pos = 0;
            double penalty = cost;
            for (short sy : readings.get(p - 1)) {
                String s = names.get(sy);
                if (pos + s.length() > n) continue entries;
                if (edit == pos) penalty += pos == 0 ? .75 : .35;
                for (int k = 0; k < s.length(); k++) if (letters[pos++] != s.charAt(k)) continue entries;
            }
            if (pos != n) continue;
            // Inside a reduplication, a bounced key is more likely than an
            // extra syllable. Retain the longer mixed reading as an alternative.
            if (repeat && edit<n-1) {
                short[] sy=readings.get(p-1);
                boolean same=sy.length>=2;
                for (int j=1;j<sy.length;j++) if (sy[j]!=sy[0]) same=false;
                if (same) penalty=.25;
            }
            out.add(new Match(p - 1, penalty, false));
        }
    }
}
