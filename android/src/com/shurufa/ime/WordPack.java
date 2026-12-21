package com.shurufa.ime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** A bounded, replacement-only vocabulary overlay. No executable rules or file paths. */
final class WordPack {
    static final int MAX_BYTES = 512 * 1024;
    static final int MAX_TERMS = 5000;
    // Much larger than the candidate strip. Even a pack of thousands of homophones
    // cannot multiply all states of the decoder. The canonical term list is retained.
    static final int MATCH_LIMIT = 96;
    static final int MAX_CODE = 8 * (6 + 1); // syllable plus optional boundary
    private static final java.util.regex.Pattern WORD = java.util.regex.Pattern.compile("[一-鿿]{2,8}");
    private static final java.util.regex.Pattern NUMBER = java.util.regex.Pattern.compile("[1-9][0-9]{0,9}");
    static final WordPack EMPTY = new WordPack(0, "", Collections.<Term>emptyList());

    static final class Term {
        final String word, reading, full, initials;
        final String[] syllables;
        final int weight;
        boolean official;   // 来自官方新词：先验略低，不抢常用词首选
        int since;          // 官方词包 v2：首次加入的内容版本（0=未知/非官方）
        Term(String word, String reading, int weight) {
            this.word = word;
            this.reading = reading;
            this.weight = weight;
            full = reading.replace(" ", "");
            StringBuilder abbr = new StringBuilder();
            syllables = reading.split(" ");
            for (String s : syllables) abbr.append(s.charAt(0));
            initials = abbr.toString();
        }

        // Explicit boundaries can only separate whole syllables. In T9 a locked
        // syllable is literal text, the remaining syllables are digits.
        int matchFull(String code, int start, boolean t9) {
            int at = start;
            for (String syl : syllables) {
                if (at >= code.length()) return -1;
                String key = t9 && Character.isDigit(code.charAt(at)) ? Engine.toT9(syl) : syl;
                if (!code.startsWith(key, at) && !matchesUe(code, at, key)) return -1;
                at += key.length();
                if (at < code.length() && code.charAt(at) == '\'') at++;
            }
            return at;
        }
    }

    final int version;
    final String digest;
    final boolean v2;
    // null 表示旧版快照，沿用内置表。明确的 0 条快照表示停用全部适配。
    final SpellingRules spellings;
    final List<Term> terms;
    private final Map<String, Term> words = new HashMap<>();
    private final Map<String, List<Term>> leading = new HashMap<>();
    private final Map<String, List<Term>> byFirst = new HashMap<>();
    private final Map<String, List<Term>> index = new HashMap<>();
    private final Map<String, List<Term>> prefixes = new HashMap<>();
    private final Map<String, List<Term>> continuations = new HashMap<>();

    WordPack(int version, String digest, List<Term> terms) {
        this(version, digest, terms, false);
    }

    private WordPack(int version, String digest, List<Term> terms, boolean v2) {
        this(version, digest, terms, v2, null);
    }

    private WordPack(int version, String digest, List<Term> terms, boolean v2, SpellingRules spellings) {
        this.spellings = spellings;
        this.version = version;
        this.digest = digest;
        this.v2 = v2;
        this.terms = Collections.unmodifiableList(new ArrayList<>(terms));
        List<Term> ordered = new ArrayList<>(terms);
        Collections.sort(ordered, new java.util.Comparator<Term>() {
            public int compare(Term a, Term b) {
                int cmp = Integer.compare(b.weight, a.weight);
                return cmp != 0 ? cmp : a.word.compareTo(b.word);
            }
        });
        // Reserve full spelling matches before adding shorter codes. Never truncate a
        // broad leading bucket here, since a long unique spelling can share its head.
        for (Term t : ordered) {
            if (!words.containsKey(t.word)) words.put(t.word, t);
            indexCode(index, t.full, t);
            add(byFirst, t.full.substring(0, 1), t, terms.size());
            String head = t.full.substring(0, 2);
            add(leading, head, t, terms.size());
            String first = t.syllables[0];
            String alias = Engine.ueSpelling(first);
            if (!alias.equals(first)) add(leading, alias.substring(0, 2), t, terms.size());
            add(leading, Engine.toT9(head), t, terms.size());
        }
        for (Term t : ordered) {
            if (!t.initials.equals(t.full)) indexCode(index, t.initials, t);
            String[] sy = t.syllables;
            String prefix = "";
            for (int i = 1; i < sy.length; i++) {
                prefix += sy[i-1];
                if (prefix.length() >= 2) {
                    indexCode(prefixes, prefix, t);
                    String mixed = prefix + t.initials.substring(i);
                    if (!mixed.equals(t.initials) && !mixed.equals(t.full))
                        indexCode(index, mixed, t);
                }
                add(continuations, t.word.substring(0, i), t, MATCH_LIMIT);
            }
        }
    }

    private static void indexCode(Map<String, List<Term>> target, String key, Term t) {
        add(target, key, t, MATCH_LIMIT);
        // u、v 同在九键的 8 上，数字索引只收录一次。
        if (t.reading.contains("ve")) {
            String alias = Engine.ueSpelling(key);
            if (!alias.equals(key)) add(target, alias, t, MATCH_LIMIT);
        }
        add(target, Engine.toT9(key), t, MATCH_LIMIT);
    }

    private static boolean matchesUe(String code, int at, String syllable) {
        return syllable.equals("nve") && code.startsWith("nue",at)
                || syllable.equals("lve") && code.startsWith("lue",at);
    }

    private static void add(Map<String, List<Term>> table, String key, Term t, int limit) {
        List<Term> list = table.get(key);
        if (list == null) { list = new ArrayList<>(1); table.put(key, list); }
        if (list.size() < limit) list.add(t);
    }

    Term byWord(String word) { return words.get(word); }
    List<Term> starting(String firstTwo) { return get(leading, firstTwo); }
    List<Term> matches(String code) { return get(index, code); }

    // 全拼和已有编码先占位。其余混拼按首字母缩小范围，避免为八音节词枚举所有组合。
    List<Term> mixedMatches(String code) {
        List<Term> exact = matches(code);
        if (code.length() < 2 || code.length() > MAX_CODE || exact.size() >= MATCH_LIMIT) return exact;
        List<Term> result = exact;
        for (Term t : get(byFirst, code.substring(0, 1))) {
            if (code.length() < t.syllables.length || code.length() > t.full.length()+t.syllables.length-1
                    || exact.contains(t) || initialCount(code, t.syllables) <= 0) continue;
            if (result == exact) result = new ArrayList<>(exact);
            result.add(t);
            if (result.size() == MATCH_LIMIT) break;
        }
        return result;
    }

    /**
     * 逐音节匹配实际读音。只允许完整音节、首字母或完整声母 zh/ch/sh。
     * 返回省去韵母的音节数，0 表示全拼，-1 表示无依据。手动分隔不可跨过。
     * 例如 zhang 与 z + hang 的边界不能用贪心决定，按已消耗的按键数保留可行解。
     */
    static int initialCount(String code, String[] syllables) {
        return initialCount(code, syllables, false);
    }

    // 排序可识别只打到韵母中间的最后一个音节，习惯统计始终使用上面的严格匹配。
    static int initialCount(String code, String[] syllables, boolean allowTail) {
        return initialCount(code,syllables,allowTail,false);
    }

    static int initialCount(String code, String[] syllables, boolean allowTail, boolean nine) {
        return initialCount(code, syllables, allowTail, nine, null);
    }

    // Follow the same minimum-omission path as the decoder. A greedy prefix
    // length breaks mixed initials, explicit separators and locked T9 syllables.
    static int[] syllableEnds(String code, String[] syllables, boolean nine) {
        if (code.length() > 160) return null;
        int[] ends = new int[syllables.length];
        return initialCount(code, syllables, true, nine, ends) < 0 ? null : ends;
    }

    // A correction in a later word must not prevent selection of an
    // unambiguous, fully typed opening. Never consume an edited syllable.
    static int[] literalPrefixEnds(String code, String[] syllables, boolean nine) {
        int[] ends = new int[syllables.length];
        int at = 0;
        for (int i = 0; i < syllables.length - 1 && at < code.length(); i++) {
            String s = syllables[i];
            if (nine && Character.isDigit(code.charAt(at))) s = Engine.toT9(s);
            if (s.isEmpty() || !code.startsWith(s, at) && !matchesUe(code, at, s)) break;
            at += s.length();
            if (at < code.length() && (code.charAt(at) == '\'' || nine && code.charAt(at) == '1')) at++;
            ends[i] = at;
        }
        return ends;
    }

    private static int initialCount(String code, String[] syllables, boolean allowTail, boolean nine,
                                    int[] ends) {
        int n = code.length();
        if (syllables.length == 0 || n < syllables.length || n > 7 * syllables.length) return -1;
        int[] reach = new int[n+1];
        byte[] steps = ends == null ? null : new byte[syllables.length * (n+1)];
        reach[0] = 1; // 0 不可达，其他值为最少省略数加一
        int hi = 0;
        for (int k = 0; k < syllables.length; k++) {
            String s = syllables[k];
            if (s.isEmpty()) return -1;
            // Sentence models also accept the leading vowel of a
            // zero-initial syllable (e.g. a for ai), even in mixed input.
            boolean initial = s.length()>1 && ("bpmfdtnlgkhjqxzcsrwy".indexOf(s.charAt(0))>=0
                    || ends != null && "aoe".indexOf(s.charAt(0))>=0);
            boolean retroflex = s.startsWith("zh") || s.startsWith("ch") || s.startsWith("sh");
            int next = -1;
            for (int i = hi; i >= k; i--) {
                int value = reach[i];
                if (value == 0) continue;
                reach[i] = 0;
                if (i == n) continue;
                // A nine-key code can contain a locked text syllable followed by digits.
                String segment = nine && Character.isDigit(code.charAt(i)) ? Engine.toT9(s) : s;
                if (code.charAt(i) != segment.charAt(0)) continue;
                for (int len = 1; len <= s.length(); len++) {
                    boolean full = len == s.length();
                    boolean tail = allowTail && k == syllables.length-1 && i+len == n && len >= 2;
                    if (!full && !tail && !(initial && (len == 1 || (len == 2 && retroflex)))) continue;
                    if (!code.regionMatches(i, segment, 0, len)
                            && !(full && matchesUe(code, i, segment))) continue;
                    int end = i + len;
                    if (end < n && (code.charAt(end) == '\'' || nine && code.charAt(end) == '1')) end++;
                    int v = full ? value : value + 1;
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
    List<Term> completions(String code) { return get(prefixes, code); }
    List<Term> after(String key) { return get(continuations, key); }

    private static List<Term> get(Map<String, List<Term>> table, String key) {
        List<Term> result = table.get(key);
        return result != null ? result : Collections.<Term>emptyList();
    }

    boolean replaces(WordPack active) throws IOException {
        if (version < active.version) throw new IOException("词库版本过旧，已保留当前版本");
        if (version == active.version && !digest.equals(active.digest))
            throw new IOException("同一版本内容不同，已保留当前词库");
        return version > active.version;
    }

    WordPack withSpellings(SpellingRules table) {
        return table == spellings ? this : new WordPack(version, digest, terms, v2, table);
    }

    /** 官方词的先验略低于用户主动选入的词。 */
    static double officialPenalty = 2.5;

    /** 当前重排模型已包含的官方词包版本（模型清单 wordsBaseline）；since ≤ 它的官方词不再额外加先验 */
    static volatile int modelBaseline = 0;
    static double includedPenalty = 1.0;
    /** 被撤回的词条（词\t拼音）：官方词包不再收录，候选里压到最后 */
    static volatile java.util.Set<String> suppressed = Collections.emptySet();
    static volatile java.util.Set<String> suppressedWords = Collections.emptySet();

    static void setSuppressed(java.util.Collection<String> items) {
        HashSet<String> all = new HashSet<>(), words = new HashSet<>();
        for (String x : items) {
            int tab = x.indexOf('\t');
            if (tab <= 0) continue;
            all.add(x);
            words.add(x.substring(0, tab));
        }
        suppressed = Collections.unmodifiableSet(all);
        suppressedWords = Collections.unmodifiableSet(words);
    }

    static double officialCost(Term t) {
        if (!t.official) return 0;
        int b = modelBaseline;
        return officialPenalty + (t.since > 0 && t.since <= b ? includedPenalty : 0);
    }

    /** 标记为官方新词 */
    WordPack markOfficial() { for (Term t : terms) t.official = true; return this; }

    static WordPack merge(WordPack local, WordPack official) {
        return merge(local, official, Collections.<Term>emptyList(), "");
    }

    // File limits still apply to each source. Build just one search index for the union.
    static WordPack merge(WordPack local, WordPack official, List<Term> interests, String interestDigest) {
        if (interests.isEmpty()) {
            if (official.terms.isEmpty()) return local.withSpellings(official.spellings);
            if (local.terms.isEmpty() && suppressed.isEmpty()) return official;
        }
        List<Term> all = new ArrayList<>(local.terms);
        HashSet<String> seen = new HashSet<>();
        for (Term t : local.terms) seen.add(t.word);
        java.util.Set<String> sup = suppressed;
        for (Term t : interests) if (!sup.contains(t.word + "\t" + t.reading) && seen.add(t.word)) all.add(t);
        for (Term t : official.terms) if (!sup.contains(t.word + "\t" + t.reading) && seen.add(t.word)) all.add(t);
        String digest = local.digest + "+" + official.digest + (interests.isEmpty() ? "" : "+" + interestDigest);
        return new WordPack(local.version, digest, all, false, official.spellings);
    }

    static byte[] readBytes(InputStream in) throws IOException {
        if (in == null) throw new IOException("无法打开词库");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n == 0 || out.size() + n > MAX_BYTES) throw new IOException("词库过大或读取中断");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    static String sha256(byte[] bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder s = new StringBuilder();
            for (byte b : hash) s.append(Integer.toHexString((b & 255) | 256).substring(1));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static int number(String text, int max) throws IOException {
        try {
            if (!NUMBER.matcher(text).matches()) throw new NumberFormatException();
            int n = Integer.parseInt(text);
            if (n <= max) return n;
        } catch (NumberFormatException ignored) { }
        throw new IOException("词库版本、条数或权重无效");
    }

    static WordPack parse(byte[] bytes) throws IOException {
        Rows parsed = parseRows(bytes);
        return new WordPack(parsed.version, parsed.digest, parsed.terms);
    }

    /** Validated rows without the full decoder index, for browsing and merging packs. */
    static final class Rows {
        final int version;
        final String digest;
        final List<Term> terms;
        Rows(int version, String digest, List<Term> terms) {
            this.version = version;
            this.digest = digest;
            this.terms = Collections.unmodifiableList(terms);
        }
    }

    static Rows parseRows(byte[] bytes) throws IOException {
        if (bytes.length > MAX_BYTES) throw new IOException("词库超过 512 KB");
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        int end = text.indexOf('\n');
        if (end <= 0 || end > 120 || !text.endsWith("\n")) throw new IOException("词库格式不完整");
        String[] head = text.substring(0, end).split("\t", -1);
        if (head.length != 4 || !head[0].equals("PreludeWords1")) throw new IOException("需要 Prelude 词库文件");
        int version = number(head[1], Integer.MAX_VALUE), count = number(head[2], MAX_TERMS);
        String body = text.substring(end + 1);
        if (!sha256(body.getBytes(StandardCharsets.UTF_8)).equals(head[3])) throw new IOException("词库校验失败");
        List<Term> terms = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        int start = 0;
        while (start < body.length()) {
            int next = body.indexOf('\n', start);
            if (terms.size() >= count || next - start > 80) throw new IOException("词库行数或长度错误");
            String[] row = body.substring(start, next).split("\t", -1);
            if (row.length != 3 || !WORD.matcher(row[0]).matches() || !validReading(row[0], row[1])
                    || !seen.add(row[0])) throw new IOException("词条重复或拼音格式错误");
            terms.add(new Term(row[0], row[1], number(row[2], 100)));
            start = next + 1;
        }
        if (terms.size() != count) throw new IOException("词库条数不符");
        return new Rows(version, head[3], terms);
    }

    // ================= 官方词包 v2（PreludeWords2） =================
    // full 即规范化快照：首行 PreludeWords2\t版本\t条数；行 词\t拼音\t权重\tsince，按（拼音，词）码点升序，LF 结尾。
    // 行键用 拼音+"\t"+词：拼音只含 a-z 和空格（都大于 \t），所以字符串顺序与（拼音，词）元组顺序一致。
    static final String FORMAT2 = "PreludeWords2";

    static boolean isV2(byte[] bytes) {
        byte[] h = FORMAT2.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= h.length || bytes[h.length] != '\t') return false;
        for (int i = 0; i < h.length; i++) if (bytes[i] != h[i]) return false;
        return true;
    }

    /** 解析并严格校验 full 快照，返回 键→{权重, since}；out[0]=版本 */
    static java.util.TreeMap<String, int[]> rows2(byte[] bytes, int[] out) throws IOException {
        if (bytes.length > MAX_BYTES) throw new IOException("词包超过 512 KB");
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        int end = text.indexOf('\n');
        if (end <= 0 || end > 80 || !text.endsWith("\n")) throw new IOException("词包格式不完整");
        String[] head = text.substring(0, end).split("\t", -1);
        if (head.length != 3 || !head[0].equals(FORMAT2)) throw new IOException("需要 PreludeWords2 词包");
        int version = number(head[1], Integer.MAX_VALUE), count = head[2].equals("0") ? 0 : number(head[2], MAX_TERMS);
        java.util.TreeMap<String, int[]> rows = new java.util.TreeMap<>();
        String last = null;
        int start = end + 1;
        while (start < text.length()) {
            int next = text.indexOf('\n', start);
            if (rows.size() >= count || next - start > 80) throw new IOException("词包行数或长度错误");
            String[] row = text.substring(start, next).split("\t", -1);
            if (row.length != 4 || !WORD.matcher(row[0]).matches() || !validReading(row[0], row[1]))
                throw new IOException("词条格式错误");
            String key = row[1] + "\t" + row[0];
            if (last != null && key.compareTo(last) <= 0) throw new IOException("词包未按规范排序");
            int since = number(row[3], version);
            rows.put(key, new int[]{number(row[2], 100), since});
            last = key;
            start = next + 1;
        }
        if (rows.size() != count) throw new IOException("词包条数不符");
        if (out != null) out[0] = version;
        return rows;
    }

    /** 规范化快照字节（合并增量后用新版本号和条数重写首行） */
    static byte[] canonical2(int version, java.util.TreeMap<String, int[]> rows) {
        StringBuilder b = new StringBuilder(rows.size() * 24 + 32);
        b.append(FORMAT2).append('\t').append(version).append('\t').append(rows.size()).append('\n');
        for (Map.Entry<String, int[]> e : rows.entrySet()) {
            String k = e.getKey();
            int tab = k.indexOf('\t');
            b.append(k, tab + 1, k.length()).append('\t').append(k, 0, tab).append('\t')
                    .append(e.getValue()[0]).append('\t').append(e.getValue()[1]).append('\n');
        }
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 应用一个增量（无首行；-词\t拼音 删除，+词\t拼音\t权重\tsince 新增或改权；先删后加） */
    static void applyDelta2(java.util.TreeMap<String, int[]> rows, byte[] delta, int version) throws IOException {
        if (delta.length > MAX_BYTES) throw new IOException("增量过大");
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(delta)).toString();
        if (!text.isEmpty() && !text.endsWith("\n")) throw new IOException("增量格式不完整");
        List<String[]> adds = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int next = text.indexOf('\n', start);
            String line = text.substring(start, next);
            start = next + 1;
            if (line.length() < 3 || line.length() > 80) throw new IOException("增量行长度错误");
            String[] row = line.substring(1).split("\t", -1);
            if (!WORD.matcher(row[0]).matches() || row.length < 2 || !validReading(row[0], row[1])) throw new IOException("增量词条格式错误");
            if (line.charAt(0) == '-' && row.length == 2) {
                if (rows.remove(row[1] + "\t" + row[0]) == null) throw new IOException("增量与本机版本不符");
            } else if (line.charAt(0) == '+' && row.length == 4) adds.add(row);
            else throw new IOException("增量词条格式错误");
        }
        for (String[] row : adds) rows.put(row[1] + "\t" + row[0], new int[]{number(row[2], 100), number(row[3], version)});
        if (rows.size() > MAX_TERMS) throw new IOException("词条过多");
    }

    /** 由 v2 行构造词包（标记官方，带 since） */
    static WordPack fromRows2(int version, String digest, java.util.TreeMap<String, int[]> rows) {
        List<Term> terms = new ArrayList<>(rows.size());
        for (Map.Entry<String, int[]> e : rows.entrySet()) {
            String k = e.getKey();
            int tab = k.indexOf('\t');
            Term t = new Term(k.substring(tab + 1), k.substring(0, tab), e.getValue()[0]);
            t.official = true;
            t.since = e.getValue()[1];
            terms.add(t);
        }
        return new WordPack(version, digest, terms, true);
    }

    static boolean validReading(String text, String reading) {
        if (reading == null || reading.length() > 6 * text.length() + text.length() - 1) return false;
        String[] syllables = reading.split(" ", -1);
        if (text.length() != syllables.length) return false;
        for (String syl : syllables) if (!SYLLABLES.contains(syl)) return false;
        return true;
    }

    private static final HashSet<String> SYLLABLES = new HashSet<>(java.util.Arrays.asList((
            "a ai an ang ao ba bai ban bang bao bei ben beng bi bian biao bie bin bing bo bu ca cai can cang "
            + "cao ce cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan "
            + "chuang chui chun chuo ci cong cou cu cuan cui cun cuo da dai dan dang dao de dei deng di dia "
            + "dian diao die ding diu dong dou du duan dui dun duo e ei en er fa fan fang fei fen feng fo fou "
            + "fu ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo ha hai han "
            + "hang hao he hei hen heng hm hng hong hou hu hua huai huan huang hui hun huo ji jia jian jiang "
            + "jiao jie jin jing jiong jiu ju juan jue jun ka kai kan kang kao ke kei ken keng kong kou ku kua "
            + "kuai kuan kuang kui kun kuo la lai lan lang lao le lei len leng li lia lian liang liao lie lin "
            + "ling liu lo long lou lu luan lun luo lv lve m ma mai man mang mao me mei men meng mi mian miao "
            + "mie min ming miu mo mou mu n na nai nan nang nao ne nei nen neng ng ni nian niang niao nie nin "
            + "ning niu nong nou nu nuan nuo nv nve o ou pa pai pan pang pao pei pen peng pi pian piao pie pin "
            + "ping po pou pu qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun ran rang rao re "
            + "ren reng ri rong rou ru rua ruan rui run ruo sa sai san sang sao se sen seng sha shai shan "
            + "shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo si song sou "
            + "su suan sui sun suo ta tai tan tang tao te tei teng ti tian tiao tie ting tong tou tu tuan tui "
            + "tun tuo wa wai wan wang wei wen weng wo wu xi xia xian xiang xiao xie xin xing xiong xiu xu "
            + "xuan xue xun ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun za zai zan zang zao ze "
            + "zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan "
            + "zhuang zhui zhun zhuo zi zong zou zu zuan zui zun zuo").split(" ")));
}
