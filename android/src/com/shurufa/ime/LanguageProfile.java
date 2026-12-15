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
    final String code, mode, kind, title, space, letters;
    final String[] rows;
    private final Map<String,String> accents = new LinkedHashMap<>();

    private LanguageProfile(String[] fields) throws IOException {
        code = fields[0];
        mode = "ext." + code + "." + fields[1];
        kind = fields[2];
        title = fields[3];
        rows = fields[4].split("/",-1);
        space = fields[5];
        letters = fields[4].replace("/","");
        if (!validCode(code) || !fields[1].matches("[a-z]{1,12}") || !safe(title, 32) || !safe(space, 16)
                || !(kind.equals("latin") || kind.equals("cyrillic") || kind.equals("romaji")
                || kind.equals("kana") || kind.equals("hangul")) || (rows.length != 3 && rows.length != 4)
                || code.equals("ja") != (kana() || kind.equals("romaji")) || code.equals("ko") != korean()
                || code.equals("ru") != kind.equals("cyrillic") || letters.length() > 40)
            throw new IOException("layout header");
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
                    && !(korean() && "QWERTOP".indexOf(c) >= 0)))
                throw new IOException("layout letter");
        }
        if (!fields[6].equals("-")) for (String group : fields[6].split(" ",-1)) {
            if (group.length() < 2 || group.length() > 10 || !letters.contains(group.substring(0,1)))
                throw new IOException("accents");
            for (int j=1; j<group.length(); j++)
                if (!Character.isLetter(group.charAt(j))) throw new IOException("accent value");
            if (accents.put(group.substring(0,1),group.substring(1)) != null) throw new IOException("accent key");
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
            LanguageProfile p = new LanguageProfile(fields);
            if (parsed.put(p.mode,p) != null || parsed.size() > 6) throw new IOException("layout count");
        }
        if (parsed.isEmpty()) throw new IOException("no layouts");
        return new ArrayList<>(parsed.values());
    }

    static synchronized void register(String code, List<LanguageProfile> profiles) {
        Map<String,LanguageProfile> next = new LinkedHashMap<>();
        for (LanguageProfile p : catalog.values()) if (!p.code.equals(code)) next.put(p.mode, p);
        for (LanguageProfile p : profiles) next.put(p.mode, p);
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
    boolean japanese() { return code.equals("ja"); }
    String name() { return nativeName(code) + " · " + title; }
    /** Compact preset title for the editor and the three-way picker in setup. */
    String shortTitle() {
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
        if (kana()) return ScriptInput.flick(id.charAt(0)).substring(0,1);
        if (korean()) return ScriptInput.jamo(ScriptInput.koreanKey(id.charAt(0), shifted));
        return shifted ? id.toUpperCase(Locale.ROOT) : id;
    }
    String key(String id, boolean shifted) {
        if (korean()) return String.valueOf(ScriptInput.koreanKey(id.charAt(0), shifted));
        if (kana()) return label(id, false);
        return shifted && !japanese() ? id.toUpperCase(Locale.ROOT) : id;
    }

    // Convert language-model key probabilities to positions owned by this layout.
    float[] priors(String alphabet, float[] input) {
        float[] result = new float[letters.length()];
        float total = 0;
        for (int i=0; i<letters.length(); i++) {
            String keys = kana() ? FLICK_KEYS[i] : ScriptInput.fold(code,letters.substring(i,i+1).toLowerCase(Locale.ROOT));
            for (int k = 0; k < keys.length(); k++) {
                int index = alphabet.indexOf(keys.charAt(k));
                if (index >= 0) result[i] += input[index];
            }
            if (!kana() && keys.length() == 1 && letters.charAt(i) != keys.charAt(0)) result[i] *= .28f;
            total += result[i];
        }
        for (int i=0; i<result.length; i++)
            result[i] = .04f/result.length + .96f * result[i] / Math.max(.001f,total);
        return result;
    }
}
