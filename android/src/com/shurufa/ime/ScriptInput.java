package com.shurufa.ime;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Deterministic composition and the matching keystroke representation used in training. */
final class ScriptInput {
    private ScriptInput() {}
    private static final String LEAD = "rRseEfaqQtTdwWczxvg";
    private static final String L = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ";
    private static final String[] VOWELS = "k o i O j p u P h hk ho hl y n nj np nl b m ml l".split(" ");
    private static final String[] TAIL = " r R rt s sw sg e f fr fa fq ft fx fv fg a q qt t T d w c z x v g".split(" ");

    static boolean canType(LanguageProfile p,String code) {
        if (code.length()!=1) return false;
        char c = code.charAt(0);
        if (p.japanese()) return c>='a' && c<='z' || c>='ぁ' && c<='ゖ' || c>='ァ' && c<='ヶ'
                || c=='ー' || c=='゛' || c=='\'' || c=='-';
        if (p.korean()) return !p.style.isEmpty() && JamoKeys.owns(code) || (c>='a' && c<='z') || "QWERTOP".indexOf(c)>=0;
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
                out.append(LEAD.charAt(v / 588)).append(VOWELS[v / 28 % 21]).append(TAIL[v % 28]);
            } else if (L.indexOf(s.charAt(i)) >= 0) out.append(LEAD.charAt(L.indexOf(s.charAt(i))));
            else if (s.charAt(i) >= 'ㅏ' && s.charAt(i) <= 'ㅣ') out.append(VOWELS[s.charAt(i)-'ㅏ']);
            else out.append(s.charAt(i));
        }
        return out.toString();
    }

    static String jamo(char key) {
        int lead = LEAD.indexOf(key);
        if (lead >= 0) return String.valueOf(L.charAt(lead));
        int v = find(VOWELS, String.valueOf(key));
        return String.valueOf(v < 0 ? key : (char) (0x314f + v));
    }

    static char koreanKey(char key, boolean shift) {
        return shift && "qwertop".indexOf(key) >= 0 ? Character.toUpperCase(key) : key;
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
        return i < raw.length() && "koiOjpuPhynbml".indexOf(raw.charAt(i)) >= 0;
    }

    private static String korean(String raw) {
        StringBuilder result = new StringBuilder();
        int n = raw.length();
        for (int i = 0; i < n; ) {
            int leading = LEAD.indexOf(raw.charAt(i));
            if (leading >= 0 && !vowel(raw, i+1)) {
                result.append(L.charAt(leading)); i++; continue;
            }
            if (leading >= 0) i++;
            int v = i+1 < n ? find(VOWELS, raw.substring(i,i+2)) : -1;
            if (v != -1) i += 2;
            else { v = find(VOWELS, raw.substring(i, i+1)); i++; }
            if (v < 0) { result.append(raw.charAt(i-1)); continue; }
            if (leading == -1) {
                result.append((char)(0x314f+v)); continue;
            }
            // A following vowel moves the last part of a double final to the next onset.
            int trailing = 0;
            if (i < n && !vowel(raw,i+1)) {
                int t = i+1 < n && !vowel(raw,i+2) ? find(TAIL, raw.substring(i,i+2)) : -1;
                if (t > 0) { trailing = t; i += 2; }
                else if ((t = find(TAIL, raw.substring(i,i+1))) > 0) { trailing = t; i++; }
            }
            result.append((char) (0xac00 + leading*588 + v*28 + trailing));
        }
        return result.toString();
    }

    static String kana(String s, boolean katakana) {
        StringBuilder out = new StringBuilder();
        int diff = katakana ? 96 : -96;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (katakana ? c >= 'ぁ' && c <= 'ゖ' : c >= 'ァ' && c <= 'ヶ') c += diff;
            out.append(c);
        }
        return out.toString();
    }

    // The romaji transducer is only initialized when a Japanese pack is in use.
    private static final class Kana {
        static final Map<String,String> to = new HashMap<>(), from = new HashMap<>();
        static final String[] variants = ("あぁ いぃ うぅゔ えぇ おぉ かが きぎ くぐ けげ こご さざ しじ すず せぜ そぞ " +
                "ただ ちぢ つっづ てで とど はばぱ ひびぴ ふぶぷ へべぺ ほぼぽ やゃ ゆゅ よょ わゎ").split(" ");
        static final String[] flick = {"あいうえお","かきくけこ","さしすせそ","たちつてと","なにぬねの",
                "はひふへほ","まみむめも","や「ゆ」よ","らりるれろ","゛゛゛゛゛","わをんー〜","、。？！…"};
        static final String ids = "akstnhmyrzwp";
        private static void row(String prefix, String s, String vowels) {
            for (int i = 0; i < s.length(); i++) if (s.charAt(i) != ' ')
                pair(prefix + vowels.charAt(i), s.substring(i,i+1));
        }
        private static void pair(String keys, String kana) {
            to.put(keys, kana);
            from.put(kana, keys);
        }
        static {
            String[] rows = ("あいうえお かきくけこ がぎぐげご さしすせそ ざじずぜぞ たちつてと だぢづでど なにぬねの " +
                    "はひふへほ ばびぶべぼ ぱぴぷぺぽ まみむめも や_ゆ_よ らりるれろ わゐ_ゑを ぁぃぅぇぉ ゃ_ゅ_ょ").split(" ");
            String[] starts = " k g s z t d n h b p m y r w x xy".split(" ");
            for (int i = 0; i < rows.length; i++) row(starts[i], rows[i].replace('_',' '), "aiueo");
            String[] pairs = ("shiし chiち tsuつ jiじ fuふ xtuっ nん vuゔ xwaゎ -ー xkaゕ xkeゖ " +
                    "thiてぃ dhiでぃ twuとぅ dwuどぅ fiふぃ faふぁ feふぇ foふぉ wiうぃ weうぇ " +
                    "sheしぇ jeじぇ cheちぇ vaゔぁ viゔぃ veゔぇ voゔぉ").split(" ");
            for (String p : pairs) {
                int j = 0;
                while (p.charAt(j) < 128) j++;
                pair(p.substring(0,j), p.substring(j));
            }
            String[] blends = "ky gy sh j ch dy ny hy by py my ry".split(" ");
            for (int i = 0; i < blends.length; i++) {
                String stem = "きぎしじちぢにひびぴみり".substring(i,i+1);
                for (int j = 0; j < 3; j++) {
                    String comb = stem + "ゃゅょ".charAt(j);
                    pair(blends[i] + "auo".charAt(j), comb);
                    if (i >= 2 && i <= 4) {
                        to.put(new String[]{"sy","zy","ty"}[i-2] + "auo".charAt(j), comb);
                        if (i == 3 || i == 4) to.put((i == 3 ? "jy" : "cy") + "auo".charAt(j), comb);
                    }
                }
            }
            to.put("xtsu","っ"); to.put("ltsu","っ"); to.put("ltu","っ");
            to.put("nn","ん"); to.put("n'","ん");
            for (String k : new java.util.ArrayList<>(to.keySet()))
                if (k.startsWith("x")) to.put("l"+k.substring(1), to.get(k));
        }
    }

    static String flick(char key) {
        int i = Kana.ids.indexOf(key);
        return i < 0 ? "" : Kana.flick[i];
    }

    static String modifyKana(String s) {
        if (s.isEmpty()) return s;
        char last = s.charAt(s.length()-1);
        boolean katakana = last >= 'ァ' && last <= 'ヶ';
        if (katakana) last -= 96;
        for (String group : Kana.variants) {
            int index = group.indexOf(last);
            if (index >= 0) {
                char next = group.charAt((index+1) % group.length());
                return s.substring(0,s.length()-1) + (char)(katakana ? next+96 : next);
            }
        }
        return s;
    }

    static String roma(String text) {
        String s = kana(text,false);
        StringBuilder b = new StringBuilder();
        int n = s.length();
        for (int i = 0; i < n; i++) {
            String one = s.substring(i,i+1);
            String after = i+1 < n ? s.substring(i+1,i+2) : "";
            String v = Kana.from.get(one + after);
            if (!after.isEmpty() && v != null) { b.append(v); i++; continue; }
            String next = Kana.from.get(after);
            if (one.equals("っ") && next != null && "aeioun-".indexOf(next.charAt(0)) < 0)
                b.append(next.charAt(0));
            else if (one.equals("ん") && next != null && "aiueoy".indexOf(next.charAt(0)) >= 0)
                b.append("nn");
            else b.append(Kana.from.containsKey(one) ? Kana.from.get(one) : one);
        }
        return b.toString();
    }

    static String japanese(String raw) {
        StringBuilder b = new StringBuilder();
        String s = raw.toLowerCase(Locale.ROOT);
        int n = s.length();
        for (int i = 0; i < n; ) {
            char c = s.charAt(i), next = i+1 < n ? s.charAt(i+1) : 0;
            if (c == 'm' && (next == 'b' || next == 'p' || next == 'm')) { b.append("ん"); i++; continue; }
            if (c == next && c >= 'a' && c <= 'z' && "aeioun".indexOf(c) < 0) {
                b.append("っ"); i++; continue;
            }
            if (c == 'n' && next == 'n' && i+2 < n && "aiueoy".indexOf(s.charAt(i+2)) >= 0) {
                b.append("ん"); i++; continue;
            }
            String v = null;
            int j = Math.min(i+4, n);
            for (; j > i; j--) if ((v = Kana.to.get(s.substring(i,j))) != null) break;
            if (v == null) { b.append(c); i++; }
            else { b.append(v); i = j; }
        }
        return b.toString();
    }
}
