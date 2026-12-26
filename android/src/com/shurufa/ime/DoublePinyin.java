package com.shurufa.ime;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/** Two keys per syllable. The tables are data, so another scheme is one more row in SCHEMES. */
final class DoublePinyin extends CodeKeys {
    static final String SCHEME="double_scheme", HINT="double_hint";
    static final int HINT_OFF=0, HINT_ALWAYS=1, HINT_FOLLOW=2;
    // ai is a+i, ang is a+ang / a or o + the final key, in that order / the same, o first.
    private static final String SPELLED="spelled", VOWEL="vowel", LEADING_O="o", BOTH="both";

    // id, name, keys of zh ch sh, how a syllable without an initial starts, finals. A final may be on two keys.
    private static final String[][] SCHEMES={
            {"flypy","小鹤","v i u",SPELLED,"iu:q ei:w uan:r ue:t ve:t un:y uo:o ie:p ong:s iong:s ai:d en:f eng:g ang:h an:j "
                    +"ing:k uai:k iang:l uang:l ou:z ia:x ua:x ao:c ui:v in:b iao:n ian:m"},
            {"ziranma","自然码","v i u",SPELLED,"iu:q ia:w ua:w uan:r ue:t ve:t ing:y uai:y uo:o un:p ong:s iong:s iang:d uang:d "
                    +"en:f eng:g ang:h an:j ao:k ai:l ei:z ie:x iao:c ui:v ou:b in:n ian:m"},
            {"mspy","微软","v i u",BOTH,"iu:q ia:w ua:w uan:r er:r ue:tv ve:tv v:y uai:y uo:o un:p ong:s iong:s iang:d uang:d "
                    +"en:f eng:g ang:h an:j ao:k ai:l ei:z ie:x iao:c ui:v ou:b in:n ian:m ing:;"},
            {"sogou","搜狗","v i u",BOTH,"iu:q ia:w ua:w uan:r er:r ue:t ve:t v:y uai:y uo:o un:p ong:s iong:s iang:d uang:d "
                    +"en:f eng:g ang:h an:j ao:k ai:l ei:z ie:x iao:c ui:v ou:b in:n ian:m ing:;"},
            {"abc","智能 ABC","a e v",LEADING_O,"ei:q ian:w iu:r er:r iang:t uang:t ing:y uo:o uan:p ong:s iong:s ia:d ua:d en:f "
                    +"eng:g ang:h an:j iao:z ao:k in:c uai:c ai:l ie:x ou:b un:n ue:m ve:m ui:m"},
            {"ziguang","紫光","u a i",LEADING_O,"ao:q en:w an:r eng:t in:y uai:y uo:o ai:p ang:s ie:d ian:f iang:g uang:g ong:h iong:h "
                    +"iu:j er:j ei:k uan:l ou:z ia:x ua:x iao:b ue:n ve:n ui:n un:m ing:;"},
            {"pyjj","拼音加加","v u i",VOWEL,"ing:q er:q ei:w en:r eng:t ong:y iong:y uo:o ou:p ai:s ao:d an:f ang:g iang:h uang:h "
                    +"ian:j iao:k in:l un:z uai:x ue:x ve:x uan:c ui:v ia:b ua:b iu:n ie:m"},
    };

    final String id, name;
    final boolean semicolon;
    private final Map<String,String> syllables=new HashMap<>();
    private final Map<Character,String> starts=new HashMap<>();
    private final Map<String,Character> initials=new HashMap<>();
    private final Map<Character,String> finals=new TreeMap<>();

    private DoublePinyin(String[] row) {
        id=row[0];
        name=row[1];
        String[] retroflex=row[2].split(" ");
        for (char c:"bpmfdtnlgkhjqxrzcsyw".toCharArray()) start(String.valueOf(c),c);
        start("zh",retroflex[0].charAt(0));
        start("ch",retroflex[1].charAt(0));
        start("sh",retroflex[2].charAt(0));
        String zero=row[3];
        // The open segment "a" means that the a key was pressed, never the finished syllable a.
        for (char c:"aoe".toCharArray()) if (!starts.containsKey(c) && (!zero.equals(LEADING_O) || c=='o')) starts.put(c,String.valueOf(c));
        Map<String,String> keys=new HashMap<>();
        for (String entry:row[4].split(" ")) {
            int cut=entry.indexOf(':');
            keys.put(entry.substring(0,cut),entry.substring(cut+1));
        }
        for (String single:new String[]{"a","o","e","i","u","v"}) if (!keys.containsKey(single)) keys.put(single,single);
        for (Map.Entry<String,String> entry:keys.entrySet()) for (char key:entry.getValue().toCharArray()) {
            String old=finals.get(key), label=entry.getKey().replace('v','ü');
            if (entry.getKey().equals("ve") && keys.get("ue").indexOf(key)>=0) continue;
            finals.put(key,old==null ? label : old.length()<label.length()
                    || old.length()==label.length() && old.compareTo(label)<0 ? old+" "+label : label+" "+old);
        }
        for (String syllable:Syllables.ALL) {
            int cut=Syllables.initial(syllable);
            String head=syllable.substring(0,cut), tail=syllable.substring(cut);
            if (cut==0) {
                String key=keys.get(tail);
                char first=tail.charAt(0);
                if (zero.equals(SPELLED)) put(first,tail.length()==2 ? tail.substring(1) : key,syllable);
                else {
                    put('o',key,syllable);
                    if (!zero.equals(LEADING_O)) put(first,key,syllable);
                }
            } else {
                // Pinyin writes ju for jü. Both the u key and the ü key are accepted.
                String key=keys.get(tail);
                if (key==null || syllable.equals("lo")) continue;
                put(initials.get(head),key,syllable);
                if (tail.equals("u") && "jqxy".contains(head)) put(initials.get(head),keys.get("v"),syllable);
            }
        }
        if (zero.equals(SPELLED)) for (Map.Entry<String,String> entry:keys.entrySet()) {
            // ai may also be typed as a + the ai key, unless that pair already has a meaning.
            String syllable=entry.getKey();
            if ("aoe".indexOf(syllable.charAt(0))>=0 && Syllables.ALL.contains(syllable))
                for (char key:entry.getValue().toCharArray()) {
                    String pair=""+syllable.charAt(0)+key;
                    if (!syllables.containsKey(pair)) syllables.put(pair,syllable);
                }
        }
        semicolon=row[4].contains(";");
    }

    private void start(String initial,char key) {
        initials.put(initial,key);
        starts.put(key,initial);
    }

    private void put(char first,String keys,String syllable) {
        if (keys==null || syllable==null) return;
        for (char key:keys.toCharArray()) syllables.put(""+first+key,syllable);
    }

    private static final class Tables {
        static final DoublePinyin[] ALL=new DoublePinyin[SCHEMES.length];
        static { for (int i=0;i<ALL.length;i++) ALL[i]=new DoublePinyin(SCHEMES[i]); }
    }

    static int count() { return SCHEMES.length; }
    static DoublePinyin get(int index) { return Tables.ALL[index<0 || index>=SCHEMES.length ? 0 : index]; }

    static int selected(android.content.SharedPreferences prefs) {
        String id=prefs.getString(SCHEME,SCHEMES[0][0]);
        for (int i=0;i<SCHEMES.length;i++) if (SCHEMES[i][0].equals(id)) return i;
        return 0;
    }

    static String[] names() {
        String[] names=new String[SCHEMES.length];
        for (int i=0;i<names.length;i++) names[i]=SCHEMES[i][1];
        return names;
    }

    String syllable(String pair) { return syllables.get(pair); }

    @Override boolean accepts(String key) { return key.matches("[a-z]") || semicolon && key.equals(";"); }

    private char startKey(String open) {
        Character key=initials.get(open);
        return key==null ? open.charAt(0) : key;
    }

    @Override protected boolean openable(String segment) { return starts.containsValue(segment); }

    @Override protected String extend(String open,String key) {
        char k=key.charAt(0);
        if (!open.isEmpty()) {
            String whole=syllables.get(""+startKey(open)+k);
            if (whole!=null) return whole+"'";
        }
        String next=starts.get(k);
        if (next==null) return null;
        return open.isEmpty() ? next : open+"'"+next;
    }

    @Override protected String shorten(String segment,boolean separated,boolean atEnd) {
        // An abbreviation such as b'x is separated but was never a closed syllable.
        if (!Syllables.ALL.contains(segment) || !separated && openable(segment)) return "";
        int cut=Syllables.initial(segment);
        if (cut>0) return segment.substring(0,cut);
        String vowel=segment.substring(0,1);
        return starts.containsValue(vowel) ? vowel : "o";
    }

    /** Small label of a key. open is the segment being typed, for the labels that follow the input. */
    String hint(char key,int style,String open) {
        if (style==HINT_OFF) return null;
        if (style==HINT_FOLLOW && !open.isEmpty()) {
            String whole=syllables.get(""+startKey(open)+key);
            if (whole==null) return null;
            int cut=Syllables.initial(whole);
            return cut==0 ? whole : whole.substring(cut).replace('v','ü');
        }
        String start=starts.get(key), first=start!=null && start.length()==2 ? start : null;
        if (style==HINT_FOLLOW) return first;
        String label=finals.get(key);
        if (label!=null && label.equals(String.valueOf(key))) label=null;
        return first==null ? label : label==null ? first : first+" "+label;
    }
}
