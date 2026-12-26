package com.shurufa.ime;

import java.util.HashMap;
import java.util.Map;

/** The standard (大千) bopomofo keyboard. A tone key closes a syllable. The dictionary has no tones. */
final class Bopomofo extends CodeKeys {
    static final String[] ROWS={"ㄅㄉˇˋㄓˊ˙ㄚㄞㄢㄦ","ㄆㄊㄍㄐㄔㄗㄧㄛㄟㄣ","ㄇㄋㄎㄑㄕㄘㄨㄜㄠㄤ","ㄈㄌㄏㄒㄖㄙㄩㄝㄡㄥ"};
    static final String KEYS_TEXT=ROWS[0]+ROWS[1]+ROWS[2]+ROWS[3], TONES="ˇˋˊ˙";
    private static final String INITIALS="ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙ", MEDIALS="ㄧㄨㄩ";
    private static final String[] LATIN="b p m f d t n l g k h j q x zh ch sh r z c s".split(" ");
    private final Map<String,String> toPinyin=new HashMap<>(), toBopomofo=new HashMap<>();
    // Preserve standalone ㄝ as decomposed ê until lookup. It occupies two
    // UTF-16 units like the dictionary's ei, so candidate offsets stay valid.
    private static final String EH="e\u0302";
    static final Bopomofo KEYS=new Bopomofo();

    static String reading(String input) { return input.replace(EH,"ei"); }

    private Bopomofo() {
        String[] rimes=("ㄚa ㄛo ㄜe ㄝê ㄞai ㄟei ㄠao ㄡou ㄢan ㄣen ㄤang ㄥeng ㄦer ㄧi ㄧㄚia ㄧㄛio ㄧㄝie ㄧㄞiai ㄧㄠiao ㄧㄡiu "
                +"ㄧㄢian ㄧㄣin ㄧㄤiang ㄧㄥing ㄨu ㄨㄚua ㄨㄛuo ㄨㄞuai ㄨㄟui ㄨㄢuan ㄨㄣun ㄨㄤuang ㄨㄥong "
                +"ㄩv ㄩㄝve ㄩㄢvan ㄩㄣvn ㄩㄥiong").split(" ");
        for (String entry:rimes) {
            int cut=0;
            while (cut<entry.length() && entry.charAt(cut)>255) cut++;
            String symbols=entry.substring(0,cut), rime=entry.substring(cut);
            add(symbols,zero(rime));
            for (int i=0;i<LATIN.length;i++) {
                String head=LATIN[i], tail=rime;
                // ㄐㄨ does not exist. Only the ü rimes are written with a u in pinyin.
                if ("jqx".contains(head) && tail.startsWith("u")) continue;
                if ("jqx".contains(head) && tail.startsWith("v")) tail="u"+tail.substring(1);
                String whole=head+tail;
                // Buttons such as ㄅㄨ + ㄛ do not form a syllable and start a new one.
                if (Syllables.ALL.contains(whole)) add(INITIALS.charAt(i)+symbols,whole);
                else if (tail.equals("ve") && Syllables.ALL.contains(head+"ue")) add(INITIALS.charAt(i)+symbols,head+"ue");
                else if (tail.equals("v") && Syllables.ALL.contains(head+"v")) add(INITIALS.charAt(i)+symbols,head+"v");
            }
        }
        for (int i=0;i<LATIN.length;i++) add(INITIALS.substring(i,i+1),LATIN[i]);
        for (String entry:"ㄓzhi ㄔchi ㄕshi ㄖri ㄗzi ㄘci ㄙsi".split(" "))
            toBopomofo.put(entry.substring(1),entry.substring(0,1));
    }

    private static String zero(String rime) {
        switch (rime) {
            case "i": return "yi"; case "in": return "yin"; case "ing": return "ying"; case "iu": return "you";
            case "iong": return "yong"; case "u": return "wu"; case "ui": return "wei"; case "un": return "wen";
            case "ong": return "weng"; case "ê": return EH;
        }
        if (rime.startsWith("i")) return "y"+rime.substring(1);
        if (rime.startsWith("u")) return "w"+rime.substring(1);
        return rime.startsWith("v") ? "yu"+rime.substring(1) : rime;
    }

    private void add(String symbols,String pinyin) {
        if (pinyin.length()>1 && !Syllables.ALL.contains(reading(pinyin)) && INITIALS.indexOf(symbols)<0) return;
        toPinyin.put(symbols,pinyin);
        if (!toBopomofo.containsKey(pinyin)) toBopomofo.put(pinyin,symbols);
    }

    String pinyin(String symbols) {
        String code=toPinyin.get(symbols);
        return code==null ? null : reading(code);
    }

    @Override boolean accepts(String key) { return key.length()==1 && KEYS_TEXT.contains(key); }

    @Override protected String face(String segment) {
        String symbols=toBopomofo.get(segment);
        return symbols==null ? segment : symbols;
    }

    private static int slot(char c) { return INITIALS.indexOf(c)>=0 ? 0 : MEDIALS.indexOf(c)>=0 ? 1 : 2; }

    @Override protected String extend(String open,String key) {
        boolean tone=TONES.contains(key);
        if (open.isEmpty()) return tone ? null : toPinyin.get(key);
        String symbols=face(open);
        if (tone) {
            if (symbols.length()==1 && "ㄓㄔㄕㄖㄗㄘㄙ".contains(symbols)) return open.endsWith("i") ? open+"'" : open+"i'";
            return Syllables.ALL.contains(reading(open)) ? open+"'" : null;
        }
        if (slot(symbols.charAt(symbols.length()-1))<slot(key.charAt(0))) {
            String whole=toPinyin.get(symbols+key);
            if (whole!=null) return whole;
        }
        String first=toPinyin.get(key);
        return first==null ? null : open+"'"+first;
    }

    @Override protected String shorten(String segment,boolean separated,boolean atEnd) {
        String symbols=face(segment);
        if (separated && atEnd) {   // Only a final explicit tone takes a separate backspace.
            String open=toPinyin.get(symbols);
            return open==null ? "" : open;
        }
        String rest=symbols.length()<2 ? "" : toPinyin.get(symbols.substring(0,symbols.length()-1));
        return rest==null ? "" : rest;
    }

    // The tone is not shown, so a closed syllable before the caret must not cost an extra backspace.
    @Override protected String reopen(String left) {
        if (!left.endsWith("'")) return left;
        int start=left.lastIndexOf('\'',left.length()-2)+1;
        return left.substring(0,start)+shorten(left.substring(start,left.length()-1),true,true);
    }
}
