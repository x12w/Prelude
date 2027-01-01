package com.shurufa.ime;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Declarative, offline keyboard presets. No classes or resource paths are loaded from packs. */
final class LanguageProfile {
    private static final String[] FLICK_KEYS = {"aiueo","kg","szj","tcd","n","hfbvp","m","y","r","x","w-",""};
    private static volatile Map<String, LanguageProfile> catalog = Collections.emptyMap();
    static final String[] FIRST = {"ja", "ko", "es", "fr", "de", "pt", "ru"};
    /** Extra keyboards that need code of their own. They come with the app and become available with
     * the language pack, so an already installed pack does not have to be signed and loaded again. */
    private static final String[][] BUILT_IN={
            {"ko","cheonjiin","hangul","천지인","lㆍm/rse/qtw/.d!","스페이스","-","cheonjiin"},
            {"ko","naratgeul","hangul","나랏글","rsk/fah/tdl/획m쌍","스페이스","-","naratgeul"},
            {"ko","danmoeum","hangul","단모음","qwerthop/asdfgjkl/zxcvnm","스페이스","-","danmoeum"},
            {"ja","gojuon","kana","五十音","わらやまはなたさかあ/をりゆみひにちしきい/んるよむふぬつすくう/ーれ゛めへねてせけえ/、ろ。もほのとそこお","空白",
                    "あぁ いぃ うぅゔ えぇ おぉ かが きぎ くぐ けげ こご さざ しじ すず せぜ そぞ ただ ちぢ つっづ てで とど はばぱ ひびぴ ふぶぷ へべぺ ほぼぽ やゃ ゆゅ よょ わゎ","gojuon"},
            {"fr","bepo","latin","BÉPO","bépoèvdljzw/auiectsrnmç/êàyxkqghf","espace","aâäæ eëê iîï oôœö uùûü yÿ",""},
            {"de","neo","latin","Neo","xvlcwkhgfqß/uiaeosnrtdy/üöäpzbmj","Leerzeichen","aäàá oöó uüú sß eéè ií",""},
            {"ru","phonetic","cyrillic","ЯШЕРТЫ","яшертыуиопющ/асдфгчйкльж/зхцвбнмэъ","пробел","её",""},
    };
    final String code, mode, kind, title, space, letters, style;
    final String[] rows;
    final boolean supplemental;
    private final String[] keyStarts;
    private final int[] shared;
    private final Map<String,String> accents = new LinkedHashMap<>();

    private LanguageProfile(String[] fields,boolean supplemental) throws IOException {
        this.supplemental = supplemental;
        style = supplemental ? fields[7] : "";
        code = fields[0];
        mode = "ext." + code + "." + fields[1];
        kind = fields[2];
        title = fields[3];
        rows = fields[4].split("/",-1);
        space = fields[5];
        // The key under the delete key of a 3 x 4 keypad is not part of a row.
        letters = fields[4].replace("/","")+side();
        if (!validCode(code) || !fields[1].matches("[a-z]{1,12}") || !safe(title, 32) || !safe(space, 16)
                || !(kind.equals("latin") || kind.equals("cyrillic") || kind.equals("romaji")
                || kind.equals("kana") || kind.equals("hangul")) || (rows.length != 3 && rows.length != 4 && style.isEmpty())
                || code.equals("ja") != (kana() || kind.equals("romaji")) || code.equals("ko") != korean()
                || code.equals("ru") != kind.equals("cyrillic") || letters.length() > (style.isEmpty() ? 40 : 64))
            throw new IOException("layout header");
        if (style.isEmpty()) check(fields);
        keyStarts=new String[letters.length()];
        shared=table() ? new int[128] : null;
        for (int i=0;i<letters.length();i++) {
            String starts=keyStarts[i]=startsAt(i);
            if (shared!=null) for (int j=0;j<starts.length();j++) shared[starts.charAt(j)]++;
        }
        if (!fields[6].equals("-")) for (String group : fields[6].split(" ",-1)) {
            if (group.length() < 2 || group.length() > 10 || !letters.contains(group.substring(0,1)))
                throw new IOException("accents");
            for (int j=1; j<group.length(); j++)
                if (!Character.isLetter(group.charAt(j))) throw new IOException("accent value");
            if (accents.put(group.substring(0,1),group.substring(1)) != null) throw new IOException("accent key");
        }
    }

    private void check(String[] fields) throws IOException {
        for (String row : rows) if (row.length() < 3 || row.length() > 13) throw new IOException("layout width");
        if (rows[rows.length-1].length() > 10) throw new IOException("layout bottom");
        String expect = kana() ? "akstnhmyrzwp" : code.equals("ru") ? "абвгдежзийклмнопрстуфхцчшщъыьэюя"
                : "abcdefghijklmnopqrstuvwxyz";
        if (kana() && !fields[4].equals("aks/tnh/myr/zwp")) throw new IOException("kana");
        for (int i=0; i<expect.length(); i++)
            if (letters.indexOf(expect.charAt(i)) < 0) throw new IOException("incomplete layout");
        for (int i=0; i<letters.length(); i++) {
            char c = letters.charAt(i);
            if (!Character.isLetter(c) || letters.indexOf(c) != i || (!Character.isLowerCase(c)
                    && !(korean() && TypingRules.SHIFTED.indexOf(c) >= 0)))
                throw new IOException("layout letter");
        }
    }

    static boolean safe(String s, int max) {
        if (s.length() < 1 || s.length() > max || s.trim().isEmpty()) return false;
        for (int i=0; i<s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT || c == 0xfffd
                    || Character.isSurrogate(c) || c == '\u2028' || c == '\u2029') return false;
        }
        return true;
    }

    static boolean validCode(String code) {
        return code != null && code.matches("[a-z]{2,3}") && !code.equals("zh") && !code.equals("en");
    }

    static List<LanguageProfile> parse(String code, String spec) throws IOException {
        Map<String,LanguageProfile> parsed = new LinkedHashMap<>();
        if (spec.length() > 4096) throw new IOException("layout size");
        for (String row : spec.split("\n")) {
            String[] fields = row.split("\t",-1);
            if (fields.length != 7 || !fields[0].equals(code)) throw new IOException("layout");
            LanguageProfile p = new LanguageProfile(fields,false);
            if (parsed.put(p.mode,p) != null || parsed.size() > 6) throw new IOException("layout count");
        }
        if (parsed.isEmpty()) throw new IOException("no layouts");
        return new ArrayList<>(parsed.values());
    }

    static synchronized void register(String code, List<LanguageProfile> profiles) {
        Map<String,LanguageProfile> next = new LinkedHashMap<>();
        for (LanguageProfile p : catalog.values()) if (!p.code.equals(code)) next.put(p.mode, p);
        for (LanguageProfile p : profiles) next.put(p.mode, p);
        if (!profiles.isEmpty()) for (String[] row : BUILT_IN) if (row[0].equals(code)) {
            try {
                LanguageProfile p = new LanguageProfile(row,true);
                if (!next.containsKey(p.mode)) next.put(p.mode,p);
            } catch (IOException invalid) { throw new IllegalStateException(invalid); }
        }
        catalog = Collections.unmodifiableMap(next);
    }

    static LanguageProfile get(String mode) { return mode == null ? null : catalog.get(mode); }
    static List<LanguageProfile> all() { return new ArrayList<>(catalog.values()); }
    static List<LanguageProfile> forCode(String code) {
        List<LanguageProfile> result = new ArrayList<>();
        for (LanguageProfile p : catalog.values()) if (p.code.equals(code)) result.add(p);
        return result;
    }

    static String nativeName(String code) {
        Locale locale = Locale.forLanguageTag(code);
        String name = locale.getDisplayLanguage(locale);
        return name.isEmpty() ? code : name.substring(0,1).toUpperCase(locale) + name.substring(1);
    }

    boolean korean() { return kind.equals("hangul"); }
    boolean kana() { return kind.equals("kana"); }
    /** Three columns of wide keys with an editing column, as on a telephone. */
    boolean keypad() { return rows[0].length() == 3; }
    /** All kana at once, one tap each. */
    boolean table() { return style.equals("gojuon"); }
    /** The extra key below delete on a Korean keypad, or "". */
    String side() { return style.equals("cheonjiin") ? JamoKeys.NEXT : style.equals("naratgeul") ? "." : ""; }
    /** Tap, left, up, right and down, or "" for a key without directions. */
    String flick(String id) {
        if (kana()) return table() ? "" : ScriptInput.flick(id.charAt(0));
        return !keypad() ? "" : id.equals(".") ? ".,…:;" : id.equals("!") ? "?!~-/" : "";
    }
    boolean japanese() { return code.equals("ja"); }
    String name() { return nativeName(code) + " · " + title; }
    /** Compact preset title for the editor and the three-way picker in setup. */
    String shortTitle() {
        if (!style.isEmpty()) return title;
        if (kana()) return "かな";
        if (japanese()) return title;
        if (korean()) return title.contains("+") ? "두벌식+" : "두벌식";
        return title.replace(" · ","·").replace("·kompakt","·26");
    }
    boolean isLetter(String id) { return id.length() == 1 && letters.contains(id); }
    String tag() { return japanese() ? "あ" : korean() ? "한" : code.toUpperCase(Locale.ROOT); }
    String accents(String id) { String s = accents.get(id); return s == null ? "" : s; }
    String label(String id, boolean shifted) {
        if (!isLetter(id)) return id;
        if (table()) return id;
        if (kana()) return ScriptInput.flick(id.charAt(0)).substring(0,1);
        if (keypad()) return caption(id);
        if (korean()) return ScriptInput.jamo(ScriptInput.koreanKey(id.charAt(0), shifted));
        return shifted ? id.toUpperCase(Locale.ROOT) : id;
    }
    private String caption(String id) {
        if (style.equals("cheonjiin")) switch (id) {
            case "r": return "ㄱㅋ"; case "s": return "ㄴㄹ"; case "e": return "ㄷㅌ"; case "q": return "ㅂㅍ";
            case "t": return "ㅅㅎ"; case "w": return "ㅈㅊ"; case "d": return "ㅇㅁ";
        }
        switch (id) {
            case "k": return "ㅏㅓ"; case "h": return "ㅗㅜ"; case ".": return ".,"; case "!": return "?!";
            case JamoKeys.STROKE: return "획추가"; case JamoKeys.TWIN: return "쌍자음";
            case JamoKeys.DOT: case JamoKeys.NEXT: return id;
            default: return ScriptInput.jamo(id.charAt(0));
        }
    }
    String key(String id, boolean shifted) {
        if (keypad() && korean()) return id.equals("!") ? "?" : id;
        if (korean()) return String.valueOf(ScriptInput.koreanKey(id.charAt(0), shifted));
        if (kana()) return label(id, false);
        return shifted && !japanese() ? id.toUpperCase(Locale.ROOT) : id;
    }

    // The key model predicts romaji for Japanese and two-set keys for Korean.
    private String startsAt(int i) {
        char key=letters.charAt(i);
        if (table()) {
            if ("゛、。".indexOf(key)>=0) return "";
            if (key=='ん') return "n";
            if (key=='ー') return "-";
            for (int row=0;row<9;row++)
                if (ScriptInput.flick("akstnhmyr".charAt(row)).indexOf(key)>=0)
                    return row==0 ? ScriptInput.roma(String.valueOf(key)) : FLICK_KEYS[row];
            return key=='わ' || key=='を' ? "w" : "";
        }
        if (kana()) return FLICK_KEYS[i];
        if (korean() && !style.isEmpty()) return JamoKeys.starts(style,key);
        return ScriptInput.fold(code,String.valueOf(key).toLowerCase(Locale.ROOT));
    }

    boolean predicted(int i) {
        return i>=0 && i<keyStarts.length && !keyStarts[i].isEmpty();
    }

    // Share a romaji initial among the kana keys that can realize it. A
    // modifier or punctuation key cannot gain or lose touch area this way.
    float[] priors(String alphabet, float[] input) {
        float[] result = new float[letters.length()];
        float total = 0;
        for (int i=0; i<letters.length(); i++) {
            String keys = keyStarts[i];
            for (int k = 0; k < keys.length(); k++) {
                char initial=keys.charAt(k);
                int index = alphabet.indexOf(initial);
                if (index >= 0) result[i] += input[index] / (shared==null ? 1 : shared[initial]);
            }
            if (style.isEmpty() && !kana() && keys.length() == 1 && letters.charAt(i) != keys.charAt(0)) result[i] *= .28f;
            total += result[i];
        }
        // An initial alone is less informative on a composition keypad.
        float weight=style.isEmpty() ? .96f : .60f;
        for (int i=0; i<result.length; i++)
            result[i] = total>0 ? (1-weight)/result.length + weight * result[i] / total : 1f/result.length;
        return result;
    }
}
