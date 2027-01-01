package com.shurufa.ime;

import static com.shurufa.ime.TypingRules.*;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Deterministic composition and the matching keystroke representation used in training. */
final class ScriptInput {
    private ScriptInput() {}

    static boolean canType(LanguageProfile p,String code) {
        if (code.length()!=1) return false;
        char c = code.charAt(0);
        if (p.japanese()) return c>='a' && c<='z' || c>='ぁ' && c<='ゖ' || c>='ァ' && c<='ヶ'
                || c=='ー' || c=='゛' || c=='\'' || c=='-';
        if (p.korean()) return !p.style.isEmpty() && JamoKeys.owns(code) || (c>='a' && c<='z') || SHIFTED.indexOf(c)>=0;
        return Character.isLetter(c);
    }

    static String add(LanguageProfile p, String raw,String key) { return add(p,raw,key,false); }

    /** again: the same key was tapped twice in quick succession. Only keyboards with shared keys use it. */
    static String add(LanguageProfile p, String raw,String key,boolean again) {
        if (p.korean() && !p.style.isEmpty()) return JamoKeys.add(p.style,raw,key,again);
        if (!p.kana()) return raw+key;
        if (!key.equals("゛")) return raw+key;
        return modifyKana(raw);
    }

    static String compose(String code, String raw) {
        if (code.equals("ko")) return korean(raw);
        if (code.equals("ja")) return japanese(raw);
        return raw;
    }

    /** Keep the caret in visible characters. Retain raw keystrokes for
     * prediction until the user actually edits a syllable. */
    static final class Edit {
        final String raw;
        final int caret;
        Edit(String raw,int caret) { this.raw=raw; this.caret=caret; }
    }

    /** Replaying on a copy keeps an unfinished kana or Hangul syllable
     * reversible. A negative caret means the raw end, not a visible index. */
    static Edit erase(LanguageProfile p,String raw,int caret,int steps) {
        if (caret<0) return new Edit(raw.substring(0,Math.max(0,raw.length()-steps)),-1);
        Edit current=new Edit(raw,caret);
        for (int i=0;i<steps && current.caret>0 && !current.raw.isEmpty();i++)
            current=edit(p,current.raw,current.caret,null);
        return current;
    }

    /** A null key deletes one keystroke. Some kana pairs (kyo -> きょ) have no
     * independent raw-key boundary in the middle. In that case materialise
     * the displayed reading so an edit never changes either neighbouring kana. */
    static Edit edit(LanguageProfile p,String raw,int caret,String key) { return edit(p,raw,caret,key,false); }

    static Edit edit(LanguageProfile p,String raw,int caret,String key,boolean again) {
        String shown=compose(p.code,raw);
        int at=caret<0 ? shown.length() : Math.min(shown.length(),caret);
        int index=at;
        if (at==shown.length()) index=raw.length();
        else if (at>0 && (p.japanese() || p.korean())) {
            String prefix=shown.substring(0,at),suffix=shown.substring(at);
            index=raw.length()-1;
            while (index>0) {
                if (compose(p.code,raw.substring(0,index)).equals(prefix) &&
                        compose(p.code,raw.substring(index)).equals(suffix)) break;
                index--;
            }
            if (index==0) { raw=shown; index=at; }
        }
        String left=key==null ? raw.substring(0,Math.max(0,index-1)) : add(p,raw.substring(0,index),key,again);
        String next=left+raw.substring(index);
        return new Edit(next,Math.min(compose(p.code,left).length(),compose(p.code,next).length()));
    }

    static String fold(String code, String text) {
        if (code.equals("ja")) return roma(text);
        if (code.equals("ko")) return twoSet(text);
        String s = text.toLowerCase(Locale.ROOT);
        if (code.equals("ru")) return s.replace('ё', 'е');
        boolean plain = true;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 127) { plain = false; break; }
        if (plain) return s;
        String expanded = Normalizer.normalize(s.replace("ß","ss").replace("œ","oe").replace("æ","ae").replace('ı','i'),
                Normalizer.Form.NFD);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < expanded.length(); i++) {
            char c = expanded.charAt(i);
            if (Character.getType(c) != Character.NON_SPACING_MARK) b.append(c);
        }
        return b.toString();
    }

    static String strokes(String code, String raw) {
        if (code.equals("ko")) return raw.replace(JamoKeys.DOT,""); // a vowel that is still being drawn
        if (code.equals("ja")) return roma(japanese(raw));
        return fold(code, raw);
    }

    private static int find(String[] letters, String key) {
        for (int i = 0; i < letters.length; i++) if (letters[i].equals(key)) return i;
        return -1;
    }

    private static String twoSet(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            int v = s.charAt(i) - 0xac00;
            if (v >= 0 && v < 11172) {
                out.append(LEAD.charAt(v / 588)).append(VOWEL[v / 28 % 21]).append(TRAIL[v % 28]);
            } else if (CONSONANTS.indexOf(s.charAt(i)) >= 0) out.append(LEAD.charAt(CONSONANTS.indexOf(s.charAt(i))));
            else if (s.charAt(i) >= 'ㅏ' && s.charAt(i) <= 'ㅣ') out.append(VOWEL[s.charAt(i)-'ㅏ']);
            else out.append(s.charAt(i));
        }
        return out.toString();
    }

    static String jamo(char key) {
        int lead = LEAD.indexOf(key);
        if (lead >= 0) return String.valueOf(CONSONANTS.charAt(lead));
        int v = find(VOWEL, String.valueOf(key));
        return String.valueOf(v < 0 ? key : (char) (0x314f + v));
    }

    static char koreanKey(char key, boolean shift) {
        return shift && SHIFTED.indexOf(Character.toUpperCase(key)) >= 0 ? Character.toUpperCase(key) : key;
    }

    static String initials(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            int v = s.charAt(i) - 0xac00;
            if (v >= 0 && v < 11172) b.append(LEAD.charAt(v/588));
        }
        return b.toString();
    }

    static boolean initialsOnly(String raw) {
        for (int i=0; i<raw.length(); i++) if (LEAD.indexOf(raw.charAt(i)) < 0) return false;
        return !raw.isEmpty();
    }

    private static boolean vowel(String raw, int i) {
        return i < raw.length() && SIMPLE_VOWELS.indexOf(raw.charAt(i)) >= 0;
    }

    private static String korean(String raw) {
        StringBuilder result = new StringBuilder();
        int n = raw.length();
        for (int i = 0; i < n; ) {
            int leading = LEAD.indexOf(raw.charAt(i));
            if (leading >= 0 && !vowel(raw, i+1)) {
                result.append(CONSONANTS.charAt(leading)); i++; continue;
            }
            if (leading >= 0) i++;
            int v = i+1 < n ? find(VOWEL, raw.substring(i,i+2)) : -1;
            if (v != -1) i += 2;
            else { v = find(VOWEL, raw.substring(i, i+1)); i++; }
            if (v < 0) { result.append(raw.charAt(i-1)); continue; }
            if (leading == -1) {
                result.append((char)(0x314f+v)); continue;
            }
            // A following vowel moves the last part of a double final to the next onset.
            int trailing = 0;
            if (i < n && !vowel(raw,i+1)) {
                int t = i+1 < n && !vowel(raw,i+2) ? find(TRAIL, raw.substring(i,i+2)) : -1;
                if (t > 0) { trailing = t; i += 2; }
                else if ((t = find(TRAIL, raw.substring(i,i+1))) > 0) { trailing = t; i++; }
            }
            result.append((char) (0xac00 + leading*588 + v*28 + trailing));
        }
        return result.toString();
    }

    private static char hiragana(char c) {
        return c >= 'ァ' && c <= 'ヶ' ? (char)(c - 96) : c;
    }

    static String kana(String s, boolean katakana) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!katakana) c = hiragana(c);
            else if (c >= 'ぁ' && c <= 'ゖ') c += 96;
            out.append(c);
        }
        return out.toString();
    }

    // The romaji transducer is only initialized when a Japanese pack is in use.
    private static final class Kana {
        final String text;
        final int consumed;

        Kana(String text, int consumed) {
            this.text = text;
            this.consumed = consumed;
        }

        static final Map<String,Kana> to = new HashMap<>();
        // Only kana with a two-character rule need a second row. Dictionary
        // lookups avoid allocating substrings or building the table per pack.
        static final char FIRST = 'ぁ';
        static final String[] single = new String['ー' - FIRST + 1];
        static final String[][] contractions = new String[single.length][];
        static final String[][] context = new String[single.length][];
        static final String[] variants = ("あぁ いぃ うぅゔ えぇ おぉ かが きぎ くぐ けげ こご さざ しじ すず せぜ そぞ " +
                "ただ ちぢ つっづ てで とど はばぱ ひびぴ ふぶぷ へべぺ ほぼぽ やゃ ゆゅ よょ わゎ").split(" ");
        static final String[] flick = {"あいうえお","かきくけこ","さしすせそ","たちつてと","なにぬねの",
                "はひふへほ","まみむめも","や「ゆ」よ","らりるれろ","゛゛゛゛゛","わをんー〜","、。？！…"};
        static final String ids = "akstnhmyrzwp";

        static String keys(char c) {
            int i = c - FIRST;
            return i >= 0 && i < single.length ? single[i] : null;
        }
        static String lookup(String[][] index, char c, char next) {
            int i = c - FIRST, j = next - FIRST;
            if (i < 0 || i >= index.length || index[i] == null || j < 0 || j >= single.length)
                return null;
            return index[i][j];
        }

        private static void forward(String rules, boolean lookAhead) {
            for (String entry : rules.split(" ")) {
                int cut = entry.indexOf('=');
                to.put(entry.substring(0, cut), new Kana(entry.substring(cut+1), lookAhead ? 1 : cut));
            }
        }

        private static void reverse(String rules, String[][] index) {
            for (String entry : rules.split(" ")) {
                int cut = entry.indexOf('='), i = entry.charAt(0) - FIRST;
                String spelling = entry.substring(cut+1);
                if (cut == 1) single[i] = spelling;
                else {
                    if (index[i] == null) index[i] = new String[single.length];
                    index[i][entry.charAt(1) - FIRST] = spelling;
                }
            }
        }

        static {
            forward(KANA, false);
            forward(LOOKAHEAD, true);
            reverse(REVERSE_KANA, contractions);
            reverse(BEFORE_KANA, context);
        }
    }

    static String flick(char key) {
        int i = Kana.ids.indexOf(key);
        return i < 0 ? "" : Kana.flick[i];
    }

    static String modifyKana(String s) {
        if (s.isEmpty()) return s;
        char last = s.charAt(s.length()-1);
        char normalized = hiragana(last);
        boolean katakana = last != normalized;
        for (String group : Kana.variants) {
            int index = group.indexOf(normalized);
            if (index >= 0) {
                char next = group.charAt((index+1) % group.length());
                return s.substring(0,s.length()-1) + (char)(katakana ? next+96 : next);
            }
        }
        return s;
    }

    static String roma(String text) {
        int n = text.length();
        StringBuilder b = new StringBuilder(n * 2);
        for (int i = 0; i < n; i++) {
            char one = hiragana(text.charAt(i));
            char after = i+1 < n ? hiragana(text.charAt(i+1)) : 0;
            String pair = Kana.lookup(Kana.contractions, one, after);
            if (pair != null) { b.append(pair); i++; continue; }
            String keys = Kana.lookup(Kana.context, one, after);
            if (keys == null) keys = Kana.keys(one);
            if (keys == null) b.append(one);
            else b.append(keys);
        }
        return b.toString();
    }

    static String japanese(String raw) {
        StringBuilder b = new StringBuilder();
        String s = raw.toLowerCase(Locale.ROOT);
        int n = s.length();
        for (int i = 0; i < n; ) {
            Kana match = null;
            for (int j = Math.min(i + MAX_ROMAJI, n); j > i; j--) {
                match = Kana.to.get(s.substring(i, j));
                if (match != null) break;
            }
            if (match == null) b.append(s.charAt(i++));
            else { b.append(match.text); i += match.consumed; }
        }
        return b.toString();
    }
}
