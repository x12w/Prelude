package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;

/** Compatibility implementation for SDK-only builds and standalone Java tools.
 * Run the differential suite against the Rust backend when changing this code. */
final class JavaWords extends ExactWords {
    private static final Comparator<Hit> CONTEXT_ORDER = new Comparator<Hit>() {
        public int compare(Hit a, Hit b) {
            return Integer.compare(b.contextFit, a.contextFit);
        }
    };

    private static final int BUCKETS = 65536;
    // PXT2 adds an int8 association vector and two positional biases.
    private static final int FEATURES = 12, WIDTH = FEATURES + 2, COMPONENTS = 10;
    private static final int[] LENGTH_SCALE = {0, 0, 724, 591, 512, 458, 418, 387, 362};
    private final int[] association;
    // A small, bounded estimate of how often a character occurs in
    // specialist terms, relative to its frequency in ordinary words.
    // Derived while validating PXT2, never from the user's messages.
    private final byte[] register;

    // Evaluate the shortlist only. Compare averaged unit vectors instead
    // of summing magnitudes, so one rarer ideograph cannot decide the topic.
    // Keep the projection local to this call, including for deferred ranking.
    private void projectUnit(float[] into, String text) {
        java.util.Arrays.fill(into, 0);
        for (int i = Math.max(0, text.length() - 32); i < text.length(); i++) {
            int ch = text.charAt(i) - 0x4e00;
            if (ch < 0 || ch >= association.length) continue;
            int at = association[ch];
            if (at == 0) continue;
            int square = 0;
            for (int j = 0; j < FEATURES; j++) square += bytes[at+j] * bytes[at+j];
            if (square == 0) continue;
            float scale = 1f / (float)Math.sqrt(square);
            for (int j = 0; j < FEATURES; j++) into[j] += scale * bytes[at+j];
        }
        float norm = 0;
        for (float f : into) norm += f*f;
        if (norm > 0) {
            float scale = 1f / (float)Math.sqrt(norm);
            for (int j = 0; j < FEATURES; j++) into[j] *= scale;
        }
    }

    // Short technical compounds can be evaluated without a left context.
    // Both readings must already look non-conversational. Replacing part
    // of a longer phrase requires an improvement in the register as well.
    private int registerScore(String word) {
        int grade = 0;
        for (int i = 0; i < word.length(); i++) {
            int index = word.charAt(i) - 0x4e00;
            if (index >= 0 && index < register.length) grade += register[index];
        }
        return grade;
    }

    boolean specialist(String word) {
        return register != null && registerScore(word) >= 16 * word.length();
    }

    boolean technicalPair(String head, String alternative, boolean embedded) {
        int n = head.length();
        if (register == null || n < (embedded ? 5 : 4) || n != alternative.length()) return false;
        int original = registerScore(head);
        if (original < n * 12) return false;
        int proposed = registerScore(alternative);
        return proposed >= n * 24 && (!embedded || proposed >= original + n * 6);
    }

    boolean fieldContext(String context) {
        if (register == null || context.length() < 6) return false;
        int chars = 0, grade = 0;
        for (int i = Math.max(0, context.length() - 32); i < context.length(); i++) {
            int ch = context.charAt(i) - 0x4e00;
            if (ch >= 0 && ch < register.length) {
                chars++;
                grade += register[ch];
            }
        }
        return chars >= 6 && grade >= 14 * Math.max(chars, 12);
    }

    boolean contextualize(List<Hit> hits, String context, boolean initials, boolean shortDigits) {
        if (hits.isEmpty() || hits.get(0).joined || !fieldContext(context)) return false;
        float[] left = new float[FEATURES], right = new float[FEATURES];
        projectUnit(left, context);
        int best = -999, runner = -999;
        Hit top = null, repeated = null;
        int stemScore = -999, otherStem = -999;
        int count = shortDigits ? hits.size() : Math.min(16, hits.size());
        if (shortDigits) context = context.substring(Math.max(0, context.length() - 32));
        for (int i = 0; i < count; i++) {
            Hit hit = hits.get(i);
            if (hit.joined) return false;
            projectUnit(right, hit.text);
            float match = 0;
            for (int j = 0; j < FEATURES; j++) match += left[j] * right[j];
            int score = hit.termScore() + Math.round(match * (initials ? 96 : 48));
            if (shortDigits) {
                // Shared characters matter less than an adjacent pair.
                // A fragment ending in 的 is a weak technical reading.
                for (int j = 0; j < hit.text.length(); j++) {
                    char ch = hit.text.charAt(j);
                    int p = context.lastIndexOf(ch);
                    if (p >= 0) score += 6;
                    if (j > 0 && p > 0 && context.charAt(p - 1) == hit.text.charAt(j - 1)) score += 32;
                }
                if (hit.text.endsWith("的")) score -= 32;
                hit.contextFit = score;
                continue;
            }
            boolean repeatedStem = initials && sharesOpening(context, hit.text);
            if (initials && score >= 42)
                hit.contextFit = score + (repeatedStem ? 32 : 0);
            if (repeatedStem && hit.references > 0) {
                if (score > stemScore) {
                    otherStem = stemScore;
                    stemScore = score;
                    repeated = hit;
                } else if (repeated != null && !repeated.text.equals(hit.text)) {
                    otherStem = Math.max(score, otherStem);
                }
            }
            if (score > best) {
                runner = best;
                best = score;
                top = hit;
            } else if (top != null && !top.text.equals(hit.text)) runner = Math.max(runner, score);
        }
        if (shortDigits) {
            // Compare all plausible terms before trimming them. Keep a
            // well-attested ordinary reading as the next alternative.
            Hit common = hits.get(0);
            hits.sort(CONTEXT_ORDER);
            int fit = hits.get(0).contextFit;
            boolean lead = fit >= 42 && (hits.size() < 2 || fit - hits.get(1).contextFit >= 5);
            int index = hits.indexOf(common);
            if (index > 1 && common.references >= 2 && common.initialScore() >= 100
                    && !common.text.endsWith("的")) hits.add(1, hits.remove(index));
            if (hits.size() > FIELD_LIMIT) hits.subList(FIELD_LIMIT, hits.size()).clear();
            return lead;
        }
        // Two terms can both repeat the same stem. A near tie
        // must not invalidate an already confident semantic match.
        // For more specific codes the prefix only breaks a semantic tie.
        if (best - runner < 5 && repeated != null && stemScore >= 42 && stemScore - otherStem >= 5
                && stemScore + 32 >= (repeated == top ? runner : best) + 5) {
            top = repeated;
        } else if (top == null || best < (initials ? 42 : 32) || best - runner < (initials ? 5 : 4)) {
            return false;
        }
        if (top != hits.get(0)) hits.add(0, hits.remove(hits.indexOf(top)));
        return true;
    }


    private final String[] sounds, digits;
    private final char[] han, syllables;
    private final int[] offsets = new int[BUCKETS + 1];
    // The lower 24 bits point into the validated word pool. Keep an
    // eight bit fingerprint in the upper byte and verify the actual letters.
    private static final int ADDRESS = 0x00ffffff;
    // Mixed pairs use a separate range. The existing scan budget for
    // initials and digit buckets is independent of the two-word index.
    private static final int PAIR_BASE = 1 << 15, PAIR_BUCKETS = 1 << 12;
    private final int[] initialOffsets = new int[PAIR_BASE + PAIR_BUCKETS + 1], initials;
    private final int[] openings = new int[64 * 32 + 512 * 40 + 4096 * 14];
    private final int[] shortTerms = new int[2 * (512 + 4096)];
    // A confirmed technical context may score up to 32 readings before
    // cutting back to 12. Only a manual prefix can search deeper.
    private static final int FIELD_LIMIT = 12, FIELD_WINDOW = 32;
    private final int[] fieldOpenings;
    private static final int PAIR_FAN = 1024, TRIPLE_FAN = 192, FOUR_FAN = 32;
    private static int fieldStart(int n, int key) {
        return n == 2 ? key * PAIR_FAN : n == 3 ? 64 * PAIR_FAN + key * TRIPLE_FAN
                : 64 * PAIR_FAN + 512 * TRIPLE_FAN + key * FOUR_FAN;
    }
    private final byte[] bytes;
    // PXT2 stores glossary support and (for 3+ syllables) two chat counts above
    // the reading IDs. PXT1 retains all sixteen bits for each ID.
    private final int pairMask;

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("全拼词表格式错误");
    }

    private int pair(int at) {
        return ((bytes[at] & 255) << 8 | (bytes[at + 1] & 255)) & pairMask;
    }

    private final LearningPolicy policy;

    JavaWords(InputStream source, LearningPolicy policy) throws IOException {
        this.policy = policy;
        DataInputStream header = new DataInputStream(source);
        int version = header.readInt();
        require(version == 0x50585431 || version == 0x50585432);
        int size = header.readInt(), sum = header.readInt();
        require(size >= 4 && size <= PredictionSpec.EXACT.limit - 12);
        bytes = new byte[size];
        header.readFully(bytes);
        CRC32 crc = new CRC32();
        crc.update(bytes);
        require(header.read() < 0 && (int)crc.getValue() == sum);

        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        int ns = in.readUnsignedShort(), np = in.readUnsignedShort();
        pairMask = version == 0x50585432 ? 0x3fff : 0xffff;
        fieldOpenings = pairMask == 0x3fff ? new int[fieldStart(4, 4096)] : null;
        require(ns > 0 && ns <= 512 && np > 0 && np <= pairMask + 1);
        if (version == 0x50585432) {
            int count = in.readUnsignedShort();
            require(count > 0 && count <= 0x5200);
            association = new int[0x5200];
            int previous = 0x4dff;
            for (int i = 0; i < count; i++) {
                int ch = in.readUnsignedShort();
                require(ch > previous && ch <= 0x9fff);
                previous = ch;
                association[ch - 0x4e00] = size - in.available();
                require(in.skipBytes(WIDTH) == WIDTH);
            }
        } else {
            association = null;
        }
        sounds = new String[ns];
        digits = new String[ns];
        for (int i = 0; i < ns; i++) {
            int length = in.readUnsignedByte();
            require(length >= 1 && length <= 6);
            char[] letters = new char[length];
            for (int j = 0; j < length; j++) {
                letters[j] = (char)in.readUnsignedByte();
                require(letters[j] >= 'a' && letters[j] <= 'z');
            }
            sounds[i] = new String(letters);
            digits[i] = KeyGeometry.toT9(sounds[i]);
        }
        han = new char[np];
        syllables = new char[np];
        for (int i = 0; i < np; i++) {
            han[i] = in.readChar();
            syllables[i] = in.readChar();
            require(han[i] >= '一' && han[i] <= '鿿' && syllables[i] < ns);
        }
        int pool = size - in.available() + 4 * offsets.length;
        int at = pool;
        register = association == null ? null : new byte[association.length];
        int[] evidence = register == null ? null : new int[register.length * 2];
        for (int i = 0; i <= BUCKETS; i++) {
            int relative = in.readInt();
            require(relative >= 0 && relative <= size - pool && (i > 0 || relative == 0));
            int end = offsets[i] = pool + relative;
            require(end >= at && end - at <= 4096);
            int previous = 255;
            while (at < end) {
                int len = bytes[at] & 15, flags = bytes[at] & 240;
                require(len >= 2 && len <= 8 && (flags & (NOMINAL | TOPIC)) != TOPIC
                        && at + 2 + len * 2 <= end);
                int score = bytes[at + 1] & 255;
                require(score > 0 && score <= previous);
                previous = score;
                int field = (flags & TOPIC) != 0 ? 1 : 0;
                at += 2;
                if (evidence != null) field += (bytes[at] & 192) >>> 6;
                for (int j = 0; j < len; j++, at += 2) {
                    int id = pair(at);
                    require(id < np);
                    if (evidence != null) {
                        int off = 2 * (han[id] - 0x4e00);
                        evidence[off] += field;
                        evidence[off+1] += score;
                    }
                    if (pairMask == 0x3fff && (j >= 3 || j == 1 && len == 2)) require((bytes[at] & 0xc0) == 0);
                }
            }
        }
        require(at == size);
        if (evidence != null) {
            for (int i = 0; i < register.length; i++) {
                if (evidence[i*2+1] == 0) continue;
                double ratio = (evidence[i*2] + 3.) / (evidence[i*2+1] + 32.);
                register[i] = (byte)Math.max(-64, Math.min(64,
                        Math.round(16 * (7.5 + Math.log(ratio) / Math.log(2)))));
            }
        }
        // One compact reference per eligible word, no second copy of the
        // characters or readings. Build outside the interactive query path.
        char[] first = new char[np];
        for (int i = 0; i < np; i++) first[i] = sounds[syllables[i]].charAt(0);
        indexInitials(pool, first, initialOffsets, null);
        for (int i = 1; i < initialOffsets.length; i++) initialOffsets[i] += initialOffsets[i - 1];
        initials = new int[initialOffsets[initialOffsets.length - 1]];
        indexInitials(pool, first, initialOffsets.clone(), initials);
    }

    // A pair of digits can stand for thousands of words. Index only the
    // leading dictionary entries for a cut, independently of the sentence
    // beam. The low 24 bits point into the already validated word pool.
    private static int openingStart(int n, int key) {
        return n == 2 ? key * 32 : n == 3 ? 64 * 32 + key * 40 : 64 * 32 + 512 * 40 + key * 14;
    }

    private static int shortStart(int n, int key) {
        return 2 * (n == 4 ? 512 + key : key);
    }

    private void keepShort(int slot, int at, int score) {
        if (score >= 60 && score > (shortTerms[slot] >>> 24))
            shortTerms[slot] = (score << 24) | at;
    }

    private void indexOpening(int at, int end, int tag, int n) {
        boolean opening = (tag & (SUPPORTED | NOMINAL)) != 0;
        if (!opening && (fieldOpenings == null || n > 2 && ((bytes[at + 2] | bytes[at + 4]) & 192) == 0))
            return;
        int key = 0;
        for (int p = at + 2; p < end; p += 2)
            key = (key << 3) + digits[syllables[pair(p)]].charAt(0) - '2';
        if (fieldOpenings != null) {
            int base = initialBase(bytes[at + 1] & 255, (tag & SUPPORTED) != 0, (tag & NOMINAL) != 0,
                    (tag & TOPIC) != 0, n == 3 && (tag & KNOWN) != 0);
            int refs = (bytes[at + 2] & 255) >>> 6;
            int fieldScore = initialPriority(base, refs, 0, 0);
            insertScored(fieldOpenings, fieldStart(n, key), fieldStart(n, key + 1), at, fieldScore);
            if (n >= 3) {
                int familiar = (bytes[at + 4] & 255) >>> 6, traffic = (bytes[at + 6] & 255) >>> 6;
                int slot = shortStart(n, key);
                keepShort(slot, at, initialPriority(base, refs, familiar, traffic));
                keepShort(slot + 1, at, fieldScore);
            }
        }
        if (!opening) return;
        int score = Math.min(96, bytes[at + 1] & 255) + ((tag & SUPPORTED) != 0 ? 16 : 0)
                + ((tag & NOMINAL) != 0 ? 9 : 0) + ((tag & TOPIC) != 0 ? 30 : 0);
        insertScored(openings, openingStart(n, key), openingStart(n, key + 1), at, score);
    }

    private static void insertScored(int[] refs, int left, int end, int at, int score) {
        int last = end - 1;
        if ((refs[last] >>> 24) >= score) return;
        int right = last;
        while (left < right) {
            int mid = (left + right) >>> 1;
            if ((refs[mid] >>> 24) >= score) left = mid + 1;
            else right = mid;
        }
        System.arraycopy(refs, left, refs, left + 1, last - left);
        refs[left] = (score << 24) | at;
    }

    List<Hit> digitOpenings(String code, int n, int limit) {
        return digitBucket(code, n, limit, false);
    }

    List<Hit> shortTerms(String code) {
        return code.length() < 3 ? Collections.<Hit>emptyList() : digitBucket(code, code.length(), 2, true);
    }

    private List<Hit> digitBucket(String code, int n, int limit, boolean compact) {
        if (n < 2 || n > 4 || n > code.length()) return Collections.emptyList();
        int key = 0;
        for (int i = 0; i < n; i++) {
            int digit = code.charAt(i) - '2';
            if (digit < 0 || digit > 7) return Collections.emptyList();
            key = (key << 3) + digit;
        }
        ArrayList<Hit> hits = new ArrayList<>();
        int[] index = compact ? shortTerms : openings;
        int start = compact ? shortStart(n, key) : openingStart(n, key);
        int end = compact ? start + 2 : openingStart(n, key + 1);
        for (int i = start; i < end && index[i] != 0 && hits.size() < limit; i++) {
            int at = index[i] & ADDRESS;
            if (i > start && at == (index[i - 1] & ADDRESS)) continue;
            hits.add(word(at, n, bytes[at] & 255));
        }
        return hits;
    }

    private static int initialHash(int letters, int digits, int n) {
        int h = letters * 0x9e3779b9;
        int bucket = n == 2 ? PAIR_BASE | (h >>> 18 & (PAIR_BUCKETS - 1))
                : n < 5 ? h >>> 18 : 0x4000 | (digits * 0x9e3779b9 >>> 18);
        return bucket | (h << 14 & ~ADDRESS);
    }

    private void indexInitials(int pool, char[] first, int[] offsets, int[] dest) {
        for (int at = pool, end; at < bytes.length; at = end) {
            int tag = bytes[at] & 255, n = tag & 15;
            end = at + 2 + n * 2;
            if (dest == null && n <= 4) indexOpening(at, end, tag, n);
            if (n == 2 && (pairMask != 0x3fff || (bytes[at + 2] & 192) == 0
                    && (tag & (KNOWN | SUPPORTED | NOMINAL)) == 0)) continue;
            if (n == 3 && (pairMask != 0x3fff || (bytes[at+2]&0xc0) == 0 && (bytes[at+4]&0x80)==0)
                    && (tag & TOPIC) == 0 && (tag & (NOMINAL | SUPPORTED)) != (NOMINAL | SUPPORTED))
                continue;
            int letters = 0, code = 1;
            if (n == 2) {
                // Hash all letters of the first syllable and one initial
                // of the second. The reader verifies both spans as usual.
                letters = sounds[syllables[pair(at + 2)]].hashCode() * 31 + first[pair(at + 4)];
            } else for (int p = at + 2; p < end; p += 2) {
                char c = first[pair(p)];
                letters = letters * 31 + c;
                if (n >= 5) code = (code << 3) + KeyGeometry.t9Digit(c) - '2';
            }
            int h = initialHash(letters, code, n), k = h & ADDRESS;
            if (dest == null) offsets[k + 1]++;
            else dest[offsets[k]++] = (h & ~ADDRESS) | at;
        }
    }

    // For a full first syllable followed by initials, check the first
    // reading before truncating the bucket to the strongest homophones.
    List<Hit> initials(String input, boolean nine, int first) {
        return initials(input, nine, first, FIELD_LIMIT);
    }

    List<Hit> fieldInitials(String input) {
        return initials(input, true, 1, FIELD_WINDOW);
    }

    private List<Hit> initials(String input, boolean nine, int first, int depth) {
        int n = input.length() + 1 - first;
        if (first < 1 || first > 6 || nine && first != 1 || n < (first == 1 ? 3 : 2) || n > 8)
            return Collections.emptyList();
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (nine ? c < '2' || c > '9' : c < 'a' || c > 'z'
                    || (first == 1 || i >= first) && "aeiouv".indexOf(c) >= 0)
                return Collections.emptyList();
        }
        List<Hit> best = new ArrayList<>();
        scanInitials(input, nine, 1 | ((1 << (n - 1)) - 1) << first, "", best, depth);
        return best;
    }

    // A zero-initial syllable such as an, er or ou can contribute its
    // leading vowel. Still require two or three consonants and verify
    // the actual spelling of every character in the record.
    List<Hit> vowelInitials(String code) {
        int n = code.length();
        if (n < 3 || n > 8) return Collections.emptyList();
        int initials = 0;
        for (int i = 0; i < n; i++) {
            char c = code.charAt(i);
            if (c < 'a' || c > 'z' || c == 'i' || c == 'u' || c == 'v') return Collections.emptyList();
            if (c != 'a' && c != 'e' && c != 'o') initials++;
        }
        if (initials < (n == 3 ? 2 : 3) || initials == n) return Collections.emptyList();
        List<Hit> terms = new ArrayList<>();
        scanInitials(code, false, (1 << n) - 1, terms);
        return terms;
    }

    // A complete syllable can occur anywhere in an abbreviation. Use the
    // same initial index, checking *every* spelled span before the top-k cut.
    // Enumerate longer syllables first and stop on ambiguous long strings.
    List<Hit> mixed(String input, java.util.Map<String, Short> syllableIds) {
        int len = input.length();
        if (len < 4 || len > 24) return Collections.emptyList();
        int[] edges = new int[len];
        for (int i = len - 1; i >= 0; i--) {
            char ch = input.charAt(i);
            if (ch < 'a' || ch > 'z') return Collections.emptyList();
            // A zero-initial syllable may contribute a, e or o (e.g. er).
            // scanInitials still checks the first letter of its actual reading.
            if ("iuv".indexOf(ch) < 0 && (i + 1 == len || edges[i + 1] != 0)) edges[i] = 1 << 1;
            for (int j = i + 2; j <= Math.min(i + 6, len); j++)
                if ((j == len || edges[j] != 0) && syllableIds.containsKey(input.substring(i, j)))
                    edges[i] |= 1 << (j - i);
        }
        List<Hit> best = new ArrayList<>();
        if (edges[0] != 0) collectMixed(input, edges, 0, 0, 0, 0, 128, best);
        return best;
    }

    private int collectMixed(String input, int[] edges, int from, int mask, int count, int omitted,
                             int budget, List<Hit> best) {
        if (from == input.length()) {
            if (count >= 3 && omitted > 0 && omitted < count) scanInitials(input, false, mask, best);
            return budget;
        }
        if (count == 8) return budget;
        for (int ways = edges[from]; ways != 0 && budget > 0;) {
            int width = 31 - Integer.numberOfLeadingZeros(ways);
            ways ^= 1 << width;
            budget = collectMixed(input, edges, from + width, mask | 1 << from, count + 1,
                    omitted + (width == 1 ? 1 : 0), budget - 1, best);
        }
        return budget;
    }

    // Filter the prefix before taking the twelve top readings. An
    // otherwise rare term can be the best match after an explicit cut.
    List<Hit> pickedTerms(String prefix, String code, boolean nine) {
        int n = code.length();
        if (prefix.isEmpty() || prefix.length() >= n || n < (nine ? 2 : 3) || n > 4)
            return Collections.emptyList();
        for (int i = 0; i < n; i++) {
            char c = code.charAt(i);
            if (nine ? c < '2' || c > '9' : c < 'a' || c > 'z') return Collections.emptyList();
        }
        List<Hit> hits = new ArrayList<>();
        scanInitials(code, nine, (1 << n) - 1, prefix, hits);
        return hits;
    }

    private void scanInitials(String input, boolean nine, int mask, List<Hit> best) {
        scanInitials(input, nine, mask, "", best);
    }

    private void scanInitials(String input, boolean nine, int mask, String prefix, List<Hit> best) {
        scanInitials(input, nine, mask, prefix, best, FIELD_LIMIT);
    }

    private void scanInitials(String input, boolean nine, int mask, String prefix, List<Hit> best, int depth) {
        int letters = 0, code = 1, n = Integer.bitCount(mask);
        for (int bits = mask; bits != 0; bits &= bits - 1) {
            char c = input.charAt(Integer.numberOfTrailingZeros(bits));
            letters = letters * 31 + c;
            code = (code << 3) + (nine ? c : KeyGeometry.t9Digit(c)) - '2';
        }
        int hash = initialHash(n == 2 ? input.hashCode() : letters, code, n), bucket = hash & ADDRESS;
        int start = initialOffsets[bucket], end = Math.min(start + 512, initialOffsets[bucket + 1]);
        int[] pool = initials;
        if (nine && n <= 4) {
            if (fieldOpenings == null) return;
            pool = fieldOpenings;
            int key = code - (1 << (3 * n));
            start = fieldStart(n, key);
            end = prefix.isEmpty() ? Math.min(start + depth, fieldStart(n, key + 1)) : fieldStart(n, key + 1);
        }
        record: for (int i = start; i < end; i++) {
            int item = pool[i];
            if (item == 0) break;
            if (!nine && ((item ^ hash) & ~ADDRESS) != 0) continue;
            int at = item & ADDRESS, tag = bytes[at] & 255;
            if ((tag & 15) != n) continue;
            for (int j = 0; j < prefix.length(); j++)
                if (han[pair(at + 2 + j * 2)] != prefix.charAt(j)) continue record;
            int bits = mask | 1 << input.length();
            int omitted = 0;
            for (int j = 0; j < n; j++) {
                int id = syllables[pair(at + 2 + 2 * j)];
                int begin = Integer.numberOfTrailingZeros(bits);
                bits &= bits - 1;
                int width = Integer.numberOfTrailingZeros(bits) - begin;
                if (width == 1) {
                    if ((nine ? digits : sounds)[id].charAt(0) != input.charAt(begin)) continue record;
                    omitted++;
                } else if (sounds[id].length() != width || !input.startsWith(sounds[id], begin)) continue record;
            }
            Hit hit = word(at, n, tag, omitted);
            int index = 0;
            for (Hit h : best) {
                if (hit.text.equals(h.text)) continue record;
                if (h.initialScore() >= hit.initialScore()) index++;
            }
            if (index < depth) {
                best.add(index, hit);
                if (best.size() > depth) best.remove(depth);
                if (nine && !prefix.isEmpty() && best.size() == depth) break;
            }
        }
    }

    private Hit word(int at, int len, int tag) {
        return word(at, len, tag, 0);
    }

    private Hit word(int at, int len, int tag, int omitted) {
        StringBuilder word = new StringBuilder(len), reading = new StringBuilder();
        for (int j = at + 2; j < at + 2 + 2 * len; j += 2) {
            int id = pair(j);
            word.append(han[id]);
            if (reading.length() != 0) reading.append(' ');
            reading.append(sounds[syllables[id]]);
        }
        if (pairMask == 0x3fff) tag |= (bytes[at + 2] & 192) << 2;
        if (pairMask == 0x3fff && len >= 3) {
            tag |= (bytes[at + 4] & 192) << 4;
            tag |= (bytes[at + 6] & 192) << 6;
        }
        return new Hit(word.toString(), reading.toString(), bytes[at + 1] & 255, tag, omitted);
    }

    // Hash the equivalent digits for both layouts. A collision, an initial,
    // or a separator inside a syllable must never count as a full spelling.
    List<Hit> lookup(String input, boolean nine) {
        int n = input.length();
        if (n < 2 || n > 56) return Collections.emptyList();
        int hash = 0;
        for (int i = 0; i < n; i++) {
            char c = input.charAt(i);
            if (c == '\'') continue;
            if (!(c >= 'a' && c <= 'z' || nine && c >= '2' && c <= '9')) return Collections.emptyList();
            hash = hash * 31 + KeyGeometry.t9Digit(c);
        }
        int bucket = hash * 0x9e3779b9 >>> 16;
        List<Hit> hits = new ArrayList<>();
        int end = offsets[bucket + 1];
        record: for (int next, at = offsets[bucket]; at < end; at = next) {
            int tag = bytes[at] & 255, len = tag & 15;
            next = at + 2 + 2 * len;
            int pos = 0;
            for (int j = at + 2; j < next; j += 2) {
                int id = syllables[pair(j)];
                // On nine keys a locked syllable is written out, followed
                // by digits. The locked letters must still match exactly.
                String key = nine && pos < n && KeyGeometry.isDigit(input.charAt(pos)) ? digits[id] : sounds[id];
                if (!input.startsWith(key, pos) && !(key.equals("lve") && input.startsWith("lue", pos))
                        && !(key.equals("nve") && input.startsWith("nue", pos))) continue record;
                pos += key.length();
                if (pos < n && input.charAt(pos) == '\'') pos++;
            }
            if (pos != n) continue;
            hits.add(word(at, len, tag));
        }
        return hits;
    }

    // A stronger T9 homophone can hide a valid compound boundary.
    // Check both complete readings and keep at most three distinct joins.
    // Compute each component once per split. The packed values and
    // integer rounding match the native engine, including negative scores.
    private void project(int[] vector, int at, String word) {
        for (int k = 0; k < WIDTH; k++) vector[at + k] = 0;
        if (association == null) return;
        for (int i = 0; i < word.length(); i++) {
            int address = association[word.charAt(i) - 0x4e00];
            if (address == 0) continue;
            for (int k = 0; k < WIDTH; k++) vector[at + k] += bytes[address + k];
        }
        int scale = LENGTH_SCALE[word.length()];
        for (int k = 0; k < WIDTH; k++) vector[at + k] = (vector[at + k] * scale + 512) >> 10;
    }

    private static int affinity(int[] pair, int at) {
        int score = 24 * (pair[FEATURES] + pair[at + FEATURES + 1]);
        for (int k = 0; k < FEATURES; k++) score += pair[k] * pair[at + k];
        return Math.max(-32, Math.min(56, Math.floorDiv(score + 36, 72)));
    }

    @Override List<Hit> compounds(String code, boolean nine, String[] syllables, String head, Set<String> blocked) {
        if (syllables.length < 4 || syllables.length > 9 || code.length() < 8
                || code.length() > 32 || code.indexOf('\'') >= 0) return Collections.emptyList();
        ArrayList<Hit> best = new ArrayList<>(3);
        int attested = Integer.MIN_VALUE;
        boolean decisive = false, related = false, specialist = false;
        int[] pair = null;
        int boundary = 0, offset = 0;
        for (int cut = 4; cut <= code.length() - 4; cut++) {
            while (offset < cut && boundary < syllables.length) offset += syllables[boundary++].length();
            if (!nine && offset != cut) continue;
            List<Hit> first = lookup(code.substring(0, cut), nine);
            if (first.isEmpty()) continue;
            List<Hit> last = lookup(code.substring(cut), nine);
            if (last.isEmpty()) continue;
            if (pair == null) pair = new int[(COMPONENTS + 1) * WIDTH];
            for (int y = 0; y < Math.min(COMPONENTS, last.size()); y++)
                project(pair, (y + 1) * WIDTH, last.get(y).text);
            for (int x = 0; x < Math.min(COMPONENTS, first.size()); x++) {
                Hit a = first.get(x);
                if (a.weight < 13 || blocked.contains(a.text)) continue;
                boolean aligned = offset == cut && a.aligned(syllables, 0, boundary);
                project(pair, 0, a.text);
                for (int y = 0; y < Math.min(COMPONENTS, last.size()); y++) {
                    Hit b = last.get(y);
                    if (b.weight < 13 || a.text.equals(b.text)
                            || "的了呢吗啊吧".indexOf(b.text.charAt(b.text.length()-1)) >= 0
                            || blocked.contains(b.text)) continue;
                    boolean same = aligned && b.aligned(syllables, boundary, syllables.length);
                    int length = a.text.length() + b.text.length();
                    if (!same && !nine || length > 9) continue;
                    boolean topic = a.topic || b.topic, nouns = a.nominal && b.nominal;
                    boolean backed = a.supported && b.supported;
                    int base = a.prior() + b.prior() + (nouns ? 7 : 0) + (backed ? 4 : 0) + (same ? 7 : 0);
                    if (head.length() == length && head.startsWith(a.text) && head.endsWith(b.text)) {
                        attested = Math.max(attested, base + affinity(pair, (y + 1) * WIDTH));
                        continue;
                    }
                    int affinity = affinity(pair, (y + 1) * WIDTH);
                    if (!(a.nominal || b.nominal) || !(a.supported || b.supported || nouns)
                            || !same && !topic && !nouns
                            || !topic && a.known && b.known && Math.min(a.weight, b.weight) >= 48 && affinity < 23) continue;
                    boolean left = head.startsWith(a.text), right = head.endsWith(b.text);
                    boolean anchored = left || right;
                    int score = base + affinity + (anchored ? 10 : 0)
                            + (x == 0 && y == 0 ? 6 : 0) + (a.topic && b.topic ? 6 : 0);
                    if (score < 40 || best.size() == 3 && score <= best.get(2).weight) continue;
                    String text = a.text + b.text;
                    if (blocked.contains(text)) continue;
                    int old = 0;
                    while (old < best.size() && !best.get(old).text.equals(text)) old++;
                    if (old < best.size()) {
                        if (best.get(old).weight >= score) continue;
                        best.remove(old);
                    }
                    boolean confirmed = (anchored || x == 0 || y == 0)
                            && (topic && backed && (same || nouns && a.topic && b.topic)
                                || affinity >= 23 && (backed || nouns) && (topic || same && anchored));
                    boolean topical = score >= 54 && (topic && (same || nouns)
                            || same && nouns && (a.supported || b.supported)
                            || affinity >= 21 && (backed || nouns));
                    int flags = (confirmed ? SUPPORTED : 0) | (topical ? TOPIC : 0)
                            | (Math.min(3, a.references + b.references) << 8);
                    int pos = 0;
                    while (pos < best.size() && best.get(pos).weight >= score) pos++;
                    if (pos == 0) {
                        // Two ordinary dictionary words alone do not establish
                        // a term, even with matching syllable boundaries.
                        related = same && length >= 5 && affinity >= 12 && (topic || !a.known || !b.known);
                        decisive = score >= 128 && same && anchored && topic
                                && (backed || nouns) && affinity >= 24;
                        // A shared long term already accounts for most of
                        // the domain score. It cannot justify a speculative
                        // change to just the short modifier or ending.
                        boolean sharedMajority = left && a.text.length() > b.text.length()
                                || right && b.text.length() > a.text.length();
                        specialist = !sharedMajority && score >= 128 && same && topic && backed && nouns
                                && a.references >= 2 && b.references >= 2
                                && affinity >= (nine ? 28 : 20)
                                && (!nine || anchored && (x == 0 || y == 0) && x < 5 && y < 5);
                    }
                    best.add(pos, new Hit(text, a.reading + "/" + b.reading, score, flags));
                    if (best.size() > 3) best.remove(3);
                }
            }
        }
        if (!best.isEmpty()) {
            Hit top = best.get(0);
            // Usually preserve an attested pair. Two corroborated terms
            // can also compete on a weak, unfamiliar head. Digits require
            // one unchanged half and a wider margin to limit collisions.
            boolean preserve = attested != Integer.MIN_VALUE && (!decisive || top.weight < attested + 72);
            boolean verified = preserve && specialist && top.weight >= attested + (nine ? 56 : 36)
                    && technicalPair(head, top.text, false)
                    && (!nine || registerScore(top.text) > registerScore(head));
            boolean repeated = head.length() >= 2 && head.charAt(head.length()-1) == head.charAt(head.length()-2);
            if ((preserve && !verified) || repeated || top.weight < 72 || best.size() > 1 && top.weight < best.get(1).weight + 6
                    || head.isEmpty() || "的地了着过吧啊呢吗呀哦嘛啦么很".indexOf(head.charAt(head.length() - 1)) >= 0
                    || "我你他她它咱谁您嗯".indexOf(head.charAt(0)) >= 0) {
                int flags = top.topic ? TOPIC : 0;
                best.set(0, new Hit(top.text, top.reading, top.weight, flags));
            } else if (verified || (!top.supported && related && attested == Integer.MIN_VALUE
                    && technicalPair(head, top.text, false))) {
                // Recheck the original with the language model before
                // moving an inferred term to the front.
                best.set(0, Hit.inSentence(top.text, top.reading, top.weight, false, top.topic, true));
            }
        }
        return best;
    }

    @Override List<Hit> embedded(String word, String code, String[] parts, byte[] edges, Scorer model) {
        int len = parts.length;
        int[] offsets = new int[len + 1];
        for (int i = 0; i < len; i++) offsets[i + 1] = offsets[i] + parts[i].length();
        String best = null;
        int high = 0, runner = 0, cut = 0, budget = 24;
        for (int width = 3; width < Math.min(7, len); width++) {
            for (int i = 0; i + width <= len && budget > 0; i++) {
                int j = i + width;
                if (edges[i] == 0 || edges[j] == 0 || edges[i] >= width) continue;
                int singles = 0, longest = 1;
                for (int k = i; k < j; k++) {
                    if (edges[k] == 1) singles++;
                    longest = Math.max(longest, edges[k]);
                }
                budget--;
                List<Hit> group = lookup(code.substring(offsets[i], offsets[j]), false);
                if (group.isEmpty()) continue;
                String before = word.substring(i, j);
                boolean attested = false;
                for (Hit h : group) if (h.text.equals(before)) { attested = true; break; }
                if (attested) continue;
                int common = 20 + 12 * (width - 3) + 4 * Math.min(2, singles)
                        + (width - longest >= 2 ? 12 : 0) + (i == 0 || j == len ? 5 : 0);
                for (int z = 0; z < Math.min(3, group.size()); z++) {
                    Hit h = group.get(z);
                    if (!h.aligned(parts, i, j)
                            || h.weight < 12 && !h.supported && h.references == 0
                            || width == 3 && "的了着过吧啊呢吗呀".indexOf(h.text.charAt(2)) >= 0) continue;
                    int score = common + Math.min(h.weight, 80) / 3 + (h.supported ? 12 : 0)
                            + (h.nominal ? 8 : 0) + (h.topic ? 14 : 0) + 7 * h.references - 10 * z;
                    if (score < 17) continue;
                    String joined = word.substring(0, i) + h.text + word.substring(j);
                    if (policy.sensitive(joined)) continue;
                    double delta = model.delta(joined, i, j);
                    if (!Double.isFinite(delta)) continue;
                    // A two-character word followed by a function word is
                    // often the end of a clause, not a three-character term.
                    if (delta < 0 && width == 3 && j == len && h.text.regionMatches(0, before, 0, 2)
                            && "是的了着过吧啊呢吗呀".indexOf(before.charAt(2)) >= 0) continue;
                    score += (int) (2 * Math.max(-15, Math.min(4, delta)));
                    if (score > high) {
                        if (!joined.equals(best)) runner = high;
                        best = joined;
                        high = score;
                        cut = i > 0 ? i : j;
                    } else if (!joined.equals(best)) runner = Math.max(runner, score);
                }
            }
        }
        if (high < 25 || best == null) return Collections.emptyList();
        String reading = String.join(" ", parts);
        int slash = offsets[cut] + cut - 1;
        reading = reading.substring(0, slash) + "/" + reading.substring(slash + 1);
        return Collections.singletonList(Hit.inSentence(best, reading, high,
                high >= 94 && high - runner >= 18, high >= 40,
                high < 94 && high >= 62 && high - runner >= 12 && technicalPair(word, best, true)));
    }

    @Override Order initialOrder(List<Hit> hits, String text, int keys, Mode mode, double cost,
                                 boolean corrected, boolean onPage) {
        if (keys < 3 || hits.isEmpty() || text.isEmpty() || text.equals(hits.get(0).text)
                || Double.isNaN(cost)) return Order.KEEP;
        Hit first = hits.get(0);
        int margin = hits.size() < 2 ? 255 : first.initialScore() - hits.get(1).initialScore();
        if (mode == Mode.DIGITS || mode == Mode.DIGITS_SHORT_HEAD) {
            if (keys >= 6 && first.topic && first.weight >= 22 && margin >= 14 && cost > 5.5)
                return Order.LEAD;
            if (keys >= 5 && !corrected && cost >= 3.4
                    && (first.references > 0 || first.supported && first.nominal)
                    && margin >= (mode == Mode.DIGITS_SHORT_HEAD || keys >= 7 ? 12 : 24)
                    && first.initialScore() >= 52 && (margin >= 48 || !colloquial(text)))
                return Order.CHECK_DIGITS;
            return Order.KEEP;
        }
        if (mode == Mode.MIXED || mode == Mode.MIXED_INITIAL_HEAD) {
            if (corrected) return Order.KEEP;
            if (margin >= 6 && cost > (onPage ? 3.8 : 4.65)) return Order.LEAD;
            boolean reliable = first.topic || first.references > 0;
            if (margin >= 3 && first.initialScore() >= 28
                    && (reliable || first.supported || first.known || first.weight >= 24)
                    && (mode == Mode.MIXED_INITIAL_HEAD && (margin >= 10 || reliable)
                    || reliable && cost > 3.35 || margin >= 6 && cost > 3.8))
                return Order.CHECK_MIXED;
            return Order.KEEP;
        }
        return preferLetters(first, text, keys, margin, cost, corrected, onPage, mode == Mode.RANKED_REPLY)
                ? Order.LEAD : Order.KEEP;
    }

    private static boolean preferLetters(Hit first, String text, int n, int margin, double cost,
                                         boolean corrected, boolean onPage, boolean ranked) {
        boolean conversational = conversational(text);
        if (n == 3) return first.references >= 2 && first.familiar >= 2 && first.known
                && margin >= 12 && cost > 4.2 && !corrected;
        if (n >= 5) {
            if (first.traffic == 0 && margin >= 4 && !corrected) return cost > 3.1;
            if (first.references > 0 && first.traffic < 2) return margin >= 4 && cost > 3.1;
            boolean established = first.known || first.supported || first.nominal && (n >= 6 || first.weight >= 24);
            return margin >= (first.supported && (first.topic || first.nominal) ? 6 : 10)
                    && cost > (established ? 3.35 : 4);
        }
        boolean spoken = first.familiar > 0;
        boolean common = conversational || "这那哪想要就不没真有".indexOf(text.charAt(0)) >= 0;
        boolean attested = first.known || first.supported || first.topic
                || first.references > 0 || first.weight >= 25 || first.familiar >= 2;
        if (!spoken && !onPage && first.references < 2 && (common || first.traffic != 0 && ranked)) {
            if (cost <= (common ? 4.8 : 4.0)) return false;
        } else if (attested && !common && !corrected && (spoken || first.traffic < 2)
                && margin >= (spoken ? 4 : 6) && cost > (first.traffic == 0 ? 3.6 : 4.0)) return true;
        boolean technical = first.references > 0 && first.traffic < 2;
        if (!technical && !(first.topic && first.weight >= 13
                || first.weight >= 30 && (first.supported || first.nominal))) return false;
        double threshold = conversational && !onPage ? 4.8 : technical ? 3.5 : onPage ? 3.75
                : first.supported && (first.known || first.topic) ? 3.95 : 4.8;
        int gap = technical ? 4 : first.supported && (first.topic || first.nominal) ? (onPage ? 6 : 8) : 10;
        return margin >= gap && cost > threshold;
    }

    @Override Reply shortReply(String text, String other) {
        int n = text.length();
        if (n >= 5 && "吧吗呢呀啊哦啦嘛".indexOf(text.charAt(n - 1)) >= 0) return Reply.CHECK_STEM;
        if (n != 4 || other == null || other.length() != 4 || other.charAt(0) != text.charAt(0))
            return Reply.NONE;
        if (text.charAt(1) != other.charAt(1)) {
            String numerals = "一二两三四五六七八九十几";
            if (numerals.indexOf(text.charAt(1)) >= 0 && numerals.indexOf(other.charAt(1)) >= 0
                    && numerals.indexOf(text.charAt(0)) < 0 && "天年次个件本份杯周点块种张只".indexOf(text.charAt(2)) >= 0
                    && text.regionMatches(2, other, 2, 2)) return Reply.QUANTITY;
        } else if ("还很太挺".indexOf(text.charAt(2)) >= 0 && other.charAt(2) != text.charAt(2)
                && "是了的没在有".indexOf(text.charAt(3)) < 0) return Reply.CHECK_MODIFIER;
        return Reply.NONE;
    }

    @Override boolean preferTerm(List<Hit> hits, String head, int keys, boolean nine, boolean aligned,
                               double perChar, boolean assembled, boolean compound, boolean allowSpecialist) {
        Hit best = hits.get(0);
        int length = best.text.length();
        boolean strong = best.known || best.supported;
        boolean specialist = allowSpecialist && assembled && length >= 4 && head.length() >= 4
                && perChar < -4.8 && best.weight >= 12 && !compound && specialist(best.text);
        for (Hit rival : hits) {
            if (!head.equals(rival.text)) continue;
            if (specialist && best.references > rival.references
                    && !rival.known && !rival.supported && rival.familiar == 0) return true;
            // A low-frequency subject reference does not give a new
            // assembly veto power against a frequent known reading on T9.
            if (nine && best.known && best.supported && best.weight >= 44 && rival.topic
                    && !rival.known && rival.weight <= 8) continue;
            // Corroborated written usage can beat a chat fragment with the
            // same reading. Require a wider margin on ambiguous nine keys.
            if (!aligned || !best.known || !best.supported || rival.supported || best.weight < 44)
                return false;
            int lead = best.weight - hits.get(1).weight, gap = best.weight - rival.weight;
            return perChar < -4.8 && !nine && gap >= 14
                    || lead >= (nine ? 10 : 6) && (perChar < -4.8 || gap >= 16);
        }
        if (specialist) return true;
        if (!assembled) return false;
        // A weak multi-entry assembly can hide the only complete word,
        // or a clearly stronger specialist term with different boundaries.
        if (length >= 3 && keys >= 7 && perChar < -4.2
                && (hits.size() == 1 || (strong || best.nominal) && best.weight >= hits.get(1).weight + 3)
                && !compound) return true;
        if (hits.size() > 1 && best.weight < hits.get(1).weight + 10) return false;
        if (length == 2)
            return aligned && strong && best.weight >= 30 && perChar < -5.8 && (!nine || keys >= 7);
        if (nine && length >= 3 && keys >= 8 && hits.size() == 1 && (strong || best.nominal)
                && (perChar < -4.2 || strong && length >= 4)) return true;
        return (aligned || strong && keys >= 8) && (perChar < -4.8 || strong && length >= 4);
    }
}
