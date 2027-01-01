package com.shurufa.ime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Immutable PCL1 index. Keep text and syllable IDs packed. Only materialize the
 * few matching entries, never one String/object per line of the collection.
 */
final class Classics {
    private static final int HEADER = 7, MAX = 16, PINYIN = 26*26, MISS = 1 << 20;
    static final int FAMILIAR = 85;
    private enum Match { KEYS, CONTEXT, PREVIOUS_LINE }
    private static final int IDIOM = 0, LINE = 1, TITLE = 2;
    private final ByteBuffer data;
    private final ChatPrior common;
    private final String[] pinyin, digits;
    private final int[] offsets, nextPY, nextNine, nextText;
    private final long[] prefixDigits;
    private final int[] codeBuckets = new int[PINYIN+64], textBuckets = new int[65536];

    static Classics read(InputStream stream, ChatPrior common) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(1536*1024);
        byte[] buf = new byte[32768];
        for (int n; (n = stream.read(buf)) > 0; ) {
            if (bytes.size()+n > 3*1024*1024) throw new IOException("成语诗文索引过大");
            bytes.write(buf, 0, n);
        }
        try { return new Classics(ByteBuffer.wrap(bytes.toByteArray()), common); }
        catch (java.nio.BufferUnderflowException | IndexOutOfBoundsException bad) {
            throw new IOException("成语诗文索引不完整", bad);
        }
    }

    private Classics(ByteBuffer b, ChatPrior common) throws IOException {
        this.common = common;
        data = b;
        int magic = b.getInt(), count = b.getInt(), vocabulary = b.getChar();
        if (magic != 0x50434c31 || count < 1 || count > 100000 || vocabulary < 1 || vocabulary > 512)
            throw new IOException("成语诗文版本或数量异常");
        pinyin = new String[vocabulary];
        digits = new String[vocabulary];
        for (int i=0; i<vocabulary; i++) {
            int n = b.get() & 255;
            if (n < 1 || n > 6) throw new IOException("音节长度异常");
            byte[] bytes = new byte[n];
            b.get(bytes);
            String s = new String(bytes, StandardCharsets.US_ASCII);
            if (!WordPack.validReading("字",s)) throw new IOException("拼音无效");
            pinyin[i] = s;
            digits[i] = KeyGeometry.toT9(s);
        }
        offsets = new int[count];
        nextPY = new int[count];
        nextNine = new int[count];
        prefixDigits = new long[count];
        nextText = new int[count];
        Arrays.fill(codeBuckets, -1);
        Arrays.fill(textBuckets, -1);
        for (int i=0; i<count; i++) {
            offsets[i] = b.position();
            int kind = b.get(), priority = b.get(), size = b.get(), follow = b.getInt();
            if (kind < IDIOM || kind > TITLE || priority < 1 || priority > 100 || size < 2 || size > MAX
                    || follow < -1 || follow >= count || follow == i || (kind == IDIOM && (size != 4 || follow != -1)))
                throw new IOException("成语诗文记录异常");
            for (int j=0; j<size; j++) {
                char c = b.getChar();
                if (c < 0x4e00 || c > 0x9fff || b.getChar() >= vocabulary) throw new IOException("成语诗文读音异常");
            }
        }
        if (b.hasRemaining()) throw new IOException("成语诗文索引尾部异常");
        for (int i=count-1; i>=0; i--) {
            int follow = next(i);
            if (follow >= 0 && kind(follow) != LINE) throw new IOException("续句指向无效");
            int text = textKey(ch(i,0), ch(i,1));
            nextText[i] = textBuckets[text];
            textBuckets[text] = i;
            if (length(i) < 3) continue;
            int py = codeKey(pinyin[syl(i,0)].charAt(0), pinyin[syl(i,1)].charAt(0), false);
            int number = codeKey(digits[syl(i,0)].charAt(0), digits[syl(i,1)].charAt(0), true);
            nextPY[i] = codeBuckets[py];
            nextNine[i] = codeBuckets[number];
            prefixDigits[i] = nextDigits(i);
            codeBuckets[py] = codeBuckets[number] = i;
        }
    }

    // The existing buckets use the first two syllable initials.
    // In pure digit input, most entries in one bucket already
    // disagree with the second or third keystroke. Keep all possible
    // continuations for 1+1+1, 1+2, 2+1 and 3 keys. The full matcher
    // still verifies the reading, truncation and omitted finals.
    private long nextDigits(int i) {
        String a = digits[syl(i, 0)], b = digits[syl(i, 1)], c = digits[syl(i, 2)];
        long pairs = digitPair(b.charAt(0), c.charAt(0));
        if (b.length() > 1) pairs |= digitPair(b.charAt(0), b.charAt(1));
        if (a.length() > 1) pairs |= digitPair(a.charAt(1), b.charAt(0));
        if (a.length() > 2) pairs |= digitPair(a.charAt(1), a.charAt(2));
        return pairs;
    }

    private static long digitPair(char left, char right) {
        return 1L << ((left - '2') * 8 + right - '2');
    }

    private int kind(int i) { return data.get(offsets[i]); }
    private int priority(int i) { return data.get(offsets[i]+1); }
    private int length(int i) { return data.get(offsets[i]+2); }
    private int next(int i) { return data.getInt(offsets[i]+3); }
    private char ch(int i, int k) { return data.getChar(offsets[i]+HEADER+4*k); }
    private int syl(int i, int k) { return data.getChar(offsets[i]+HEADER+4*k+2); }

    private String text(int i, int start) {
        char[] value = new char[length(i)-start];
        for (int k=0; k<value.length; k++) value[k] = ch(i,start+k);
        return new String(value);
    }

    private String reading(int i, int start) {
        StringBuilder value = new StringBuilder();
        for (int k=start; k<length(i); k++) {
            if (k > start) value.append(' ');
            value.append(pinyin[syl(i,k)]);
        }
        return value.toString();
    }

    private static int textKey(char a, char b) { return (a*113 + b) & 65535; }
    private static int codeKey(char a, char b, boolean nine) {
        if (nine) {
            a = KeyGeometry.t9Digit(a); b = KeyGeometry.t9Digit(b);
            return a < '2' || b < '2' || a > '9' || b > '9' ? -1 : PINYIN + (a-'2')*8 + b-'2';
        }
        return a < 'a' || b < 'a' || a > 'z' || b > 'z' ? -1 : (a-'a')*26 + b-'a';
    }

    /** A lower cost means fewer untyped syllables, then fewer missing finals. */
    private final class Search {
        final String code;
        final boolean nine, complete, plain;
        final Engine.Candidate first;
        final List<Engine.Candidate> hits = new ArrayList<>(), expansions = new ArrayList<>();
        int budget;

        Search(String code, boolean nine, boolean complete, boolean plain, Engine.Candidate first) {
            this.first = first;
            this.code = code;
            this.nine = nine;
            this.complete = complete;
            this.plain = plain;
        }

        int advance(int i, int k, int at) {
            if (at < code.length() && code.charAt(at) == '\'') at++;
            if (at == code.length()) return (length(i)-k) << 8;
            if (k >= length(i) || --budget < 0) return MISS;
            int id = syl(i,k);
            String py = pinyin[id];
            boolean letters = nine && !Character.isDigit(code.charAt(at));
            String keys = nine && !letters ? digits[id] : py;
            if (letters) {
                int end=at+1;
                while (end<code.length() && code.charAt(end)>='a' && code.charAt(end)<='z') end++;
                // The picker can lock a full syllable or a single initial.
                if (end-at>1 && (keys.length()!=end-at || !code.startsWith(keys,at))) return MISS;
                if (end-at>1) return advance(i,k+1,end);
            }
            if (keys.charAt(0) != code.charAt(at)) return MISS;
            int best = MISS;
            if (code.startsWith(keys, at)) {
                best = advance(i, k+1, at+keys.length());
                if (best == 0) return 0;
            } else if (code.length()-at > 1 && code.length()-at < keys.length()
                    && code.regionMatches(at, keys, 0, code.length()-at)) {
                best = ((length(i)-k-1) << 8) + 32;
            }
            if (keys.length() > 1) {
                // Include vowel initials (e.g. 掩耳盗铃 yedl) and zh/ch/sh.
                best = Math.min(best, 1+advance(i, k+1, at+1));
                if (keys.length() > 2 && py.charAt(1)=='h' && "zcs".indexOf(py.charAt(0)) >= 0
                        && at+1 < code.length() && code.charAt(at+1) == keys.charAt(1))
                    best = Math.min(best, 1+advance(i, k+1, at+2));
            }
            return best;
        }

        boolean tryRow(int i, int start, Match match) {
            boolean contextual = match != Match.KEYS;
            int size = length(i)-start, quality = priority(i);
            if (code.length() > size*7) return false;
            if (!contextual && (size == 3 && quality < FAMILIAR && kind(i)!=TITLE || code.length() < size && !complete)) return false;
            budget = 128;
            int result = advance(i,start,0);
            if (result >= MISS) return false;
            int left = result >> 8, omitted = result & 31;
            boolean tail = (result & 32) != 0;
            boolean pure = omitted == size;
            if (left > 0) {
                int matched = size-left;
                if (!complete || (!contextual && (kind(i)==TITLE || matched<2 || tail
                        || (omitted>0 && (matched<3 || quality < FAMILIAR))))) return false;
                if (!contextual && matched == 2) {
                    String opening = text(i,0).substring(0,2);
                    boolean leading = first != null && first.text.equals(opening);
                    if (common.frequent(opening) || (!leading && first != null
                            && (first.corrected && first.score > -10.0 || common.frequent(first.text)))) return false;
                    if (!leading && (nine || quality < 45 && first != null && first.score > -11.0)) return false;
                }
            }
            if (!contextual && nine && quality < 45 && (omitted > 0 || tail)) return false;
            if (!contextual && size < 4 && (omitted > 0 || tail)) return false;
            // The exact preceding line plus a compatible abbreviation
            // is stronger evidence than a quotation's popularity alone.
            if (match == Match.PREVIOUS_LINE && size >= 4 && omitted > 0 && left == 0 && !tail)
                quality = Math.max(quality, FAMILIAR);
            double score = -14.8 + quality*.060 - .87*omitted - (tail ? .9 : 0);
            if (kind(i) == TITLE) score -= 1.2;
            if (pure) score += quality >= FAMILIAR ? 1.2 : -1.8;
            if (nine && omitted > 0) score -= 3.1;
            if (quality < 45 && omitted > 0) score -= 2.5;
            if (plain && (tail || omitted > 0)) score -= 5.5;
            if (contextual) score += 4.4;
            if (left > 0) {
                score += 3.5 - .25*left;
                if (first != null && first.text.length()==size-left && text(i,start).startsWith(first.text))
                    score += 2.7;
            }
            List<Engine.Candidate> list = left > 0 ? expansions : hits;
            int limit = left > 0 ? 3 : 8;
            if (list.size() >= limit && list.get(limit-1).score >= score) return false;
            String word = text(i,start);
            if (WordPack.suppressedWords.contains(word)) return false;
            Engine.Candidate c = new Engine.Candidate(word, word, code.length(), score, new int[0], score, false);
            c.extra = reading(i,start);
            c.classic = true;
            c.keyOnlyClassic = !contextual && left > 0;
            // A direct four-initial match can collide with an everyday word.
            // A title, idiom, quoted continuation or more literal spelling
            // must keep the original precedence.
            if (!contextual && kind(i) == LINE && size == 4 && pure && code.length() == size)
                c.versePriority = quality;
            c.omitted = tail ? -1 : omitted;
            c.completion = left > 0;
            offer(list,c,limit);
            return true;
        }

        void find() {
            if (code.length() < 4 || code.charAt(0) == '\'') return;
            // At most six possible ends of the first syllable. Each bucket
            // comes from two actual initials, even for mixed or separated input.
            long pair = nine && code.charAt(0) >= '2' && code.charAt(0) <= '9'
                    && code.charAt(1) >= '2' && code.charAt(1) <= '9'
                    && code.charAt(2) >= '2' && code.charAt(2) <= '9'
                    ? digitPair(code.charAt(1), code.charAt(2)) : 0;
            int visited = 0;
            for (int n=1; n<=6 && n<code.length(); n++) {
                int j = code.charAt(n) == '\'' ? n+1 : n;
                if (j == code.length()) break;
                int key = codeKey(code.charAt(0), code.charAt(j), nine);
                if (key >= 0) {
                    int bit = 1 << (nine ? (key-PINYIN)%8 : key%26);
                    if ((visited & bit) == 0) {
                        visited |= bit;
                        for (int i=codeBuckets[key]; i>=0; i=nine ? nextNine[i] : nextPY[i])
                            if (pair == 0 || (prefixDigits[i] & pair) != 0) tryRow(i, 0, Match.KEYS);
                    }
                }
                if (n != j) break;
            }
        }
    }

    static void offer(List<Engine.Candidate> list, Engine.Candidate c, int limit) {
        for (int k=0; k<list.size(); k++) if (list.get(k).text.equals(c.text)) {
            if (list.get(k).score >= c.score) return;
            list.remove(k);
            break;
        }
        int pos = 0;
        while (pos < list.size() && list.get(pos).score >= c.score) pos++;
        if (pos < limit) {
            list.add(pos, c);
            if (list.size() > limit) list.remove(list.size()-1);
        }
    }

    void typed(String code, boolean nine, String before, boolean complete, boolean plain,
               List<Engine.Candidate> exact, List<Engine.Candidate> more) {
        if (code.isEmpty() || code.length() > MAX*7 || code.contains("''")) return;
        Search s = new Search(code,nine,complete,plain,exact.isEmpty() ? null : exact.get(0));
        s.find();
        if (!before.isEmpty()) context(before,s,null);
        for (Engine.Candidate c : s.hits) offer(exact,c,Integer.MAX_VALUE);
        for (Engine.Candidate c : s.expansions) {
            boolean duplicate = false;
            for (Engine.Candidate d : exact) if (c.text.equals(d.text)) { duplicate = true; break; }
            if (!duplicate) offer(more,c,Integer.MAX_VALUE);
        }
    }

    void predict(String before, Map<String,Double> hints) { context(before,null,hints); }

    private void context(String before, Search search, Map<String,Double> hints) {
        int end = before.length();
        while (end>0) {
            char c=before.charAt(end-1);
            if (!Character.isWhitespace(c) && !Character.isSpaceChar(c)
                    && "，。！？；：、,.!?;:”“’」』》".indexOf(c)<0) break;
            end--;
        }
        boolean punctuation = end != before.length();
        for (int n=Math.min(MAX,end); n>=2; n--) {
            int at = end-n;
            int key = textKey(before.charAt(at), before.charAt(at+1));
            boolean found = false;
            String lead = n==2 ? before.substring(at,end) : "";
            boolean uncommon = n==2 && !common.contains(lead) && (at==0 || "，。；！？“《 \n".indexOf(before.charAt(at-1))>=0);
            int rareOffers = 0;
            for (int i=textBuckets[key]; i>=0; i=nextText[i]) {
                if (n > length(i)) continue;
                boolean quoted = at>0 && before.charAt(at-1)=='《' && end<before.length() && before.charAt(end)=='》';
                if (n==2 && length(i)==2 && priority(i) < FAMILIAR && !(kind(i)==TITLE && quoted)) continue;
                int j=0;
                while (j<n && before.charAt(at+j)==ch(i,j)) j++;
                if (j != n) continue;
                boolean full = length(i) == n;
                if (!full && n == 2 && common.frequent(lead)) continue;
                // In running prose, two unrelated characters can form the
                // opening of a poem (e.g. the end of “顺手把”). Preserve
                // deliberate line starts, longer matches and typed continuations.
                if (search==null && n==2 && !full && kind(i)==LINE && at>0 &&
                        "，。！？；：、,.!?;:《“‘「『 \n\r\t".indexOf(before.charAt(at-1))<0) continue;
                if (!full && (kind(i)==TITLE || punctuation)) continue;
                int row = full ? next(i) : i;
                if (row < 0) continue;
                if (kind(i) == TITLE && at > 0 && "《“「 \n".indexOf(before.charAt(at-1)) < 0) continue;
                int from = full ? 0 : n;
                if (search != null) {
                    boolean previousLine = full && kind(i) == LINE && n >= 4
                            && (at == 0 || "，。！？；：、,.!?;:《“‘「『 \n\r\t".indexOf(before.charAt(at-1)) >= 0);
                    if (!search.tryRow(row, from, previousLine ? Match.PREVIOUS_LINE : Match.CONTEXT)) continue;
                }
                else {
                    String word = text(row,from);
                    if (WordPack.suppressedWords.contains(word) || WordPack.suppressedWords.contains(text(i,0))) continue;
                    double strength = full ? (kind(i)==TITLE ? .58 : .93) : n >= 3 ? .64 : .28;
                    if (priority(i) < FAMILIAR && !quoted) {
                        // A rare two-character opening at a sentence boundary
                        // can indicate an idiom. Don't fill a chat row with
                        // long-tail alternatives sharing a common prefix.
                        if (n>=4) strength*=.74;
                        else if (n==3) strength*=priority(i)<45 ? .13 : .28;
                        else if (uncommon && rareOffers++<2) strength*=priority(i)<45 ? .16 : .25;
                        else strength*=priority(i)<45 ? .038 : .16;
                    }
                    PredictionModel.boost(hints, word, strength);
                }
                found = true;
            }
            if (found) break;
        }
    }
}
