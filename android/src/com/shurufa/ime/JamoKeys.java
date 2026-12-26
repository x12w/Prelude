package com.shurufa.ime;

/**
 * Korean keyboards with fewer keys than letters. Every key edits the end of the same two-set
 * keystroke string the full keyboard produces, so composition, candidates and deletion are shared.
 */
final class JamoKeys {
    private JamoKeys() { }
    static final String DOT="ㆍ", NEXT="→", STROKE="획", TWIN="쌍";
    private static final String[] TAPS={"rzR","sf","exE","qvQ","tgT","wcW","da"};
    private static final String[] TWICE={"rR","eE","qQ","tT","wW","ki","ju","hy","nb","oO","pP"};
    // Vowel already written, and what one more key makes of it.
    private static final String[] BAR={"ㆍ","j","ㆍㆍ","u","k","o","i","O","j","p","u","P","h","hl","hk","ho","n","nl","b","nj","nj","np","m","ml"};
    private static final String[] POINT={"l","k","k","i","i","k","m","n","n","b","b","n","hl","hk","ㆍ","ㆍㆍ","ㆍㆍ","ㆍ"};
    private static final String[] LINE={"ㆍ","h","ㆍㆍ","y"};
    private static final String[] SIDE={"k","j","j","k","h","hk","n","nj"};
    private static final String[] DOWN={"h","n","n","h"};
    private static final String[] ADD={"rz","sex","aqv","twc","dg","ki","ju","hy","nb"};
    private static final String PAIRS=" hk ho hl nj np nl ml ㆍㆍ ";

    static boolean owns(String key) { return key.length()==1 && (DOT+NEXT+STROKE+TWIN).contains(key); }

    /** First physical key used to enter each two-set letter. The model folds
     * shifted spellings to lower case. Modifiers don't start a new letter. */
    static String starts(String style,char key) {
        if (style.equals("cheonjiin")) {
            for (String group:TAPS) if (group.charAt(0)==key) return group.substring(0,2);
            switch (key) {
                case 'l': return "lkio";
                case 'ㆍ': return "juphy";
                case 'm': return "mnb";
                default: return "";
            }
        }
        if (style.equals("naratgeul")) {
            for (String group:ADD) if (group.charAt(0)==key && "rsatd".indexOf(key)>=0) return group;
            switch (key) {
                case 'k': return "kjiu";
                case 'h': return "hnyb";
                case 'l': return "lop";
                case 'f': case 'm': return String.valueOf(key);
                default: return "";
            }
        }
        for (String group:TWICE)
            if (group.charAt(0)==key && Character.isLowerCase(group.charAt(1))) return group;
        return String.valueOf(key);
    }

    /** Two quick taps on one key mean one letter. A pause, or the → key, starts the next letter. */
    static int repeat(String style) { return style.equals("danmoeum") ? 350 : 900; }

    /** Keep the clock of physical taps separate from dictionary and rendering work. */
    static final class Taps {
        private String last="";
        private long time;
        boolean again(String style,String key,long now) {
            boolean repeated=key.equals(last) && now>=time && now-time<repeat(style);
            last=key;
            time=now;
            return repeated;
        }
        void reset() { last=""; }
    }

    static String add(String style,String raw,String key,boolean again) {
        if (key.equals(NEXT)) return raw;
        if (style.equals("danmoeum")) return again ? cycle(raw,key,TWICE) : raw+key;
        if (style.equals("cheonjiin")) switch (key) {
            case "l": return vowel(raw,key,BAR);
            case DOT: return vowel(raw,key,POINT);
            case "m": return vowel(raw,key,LINE);
            default: return again ? cycle(raw,key,TAPS) : raw+key;
        }
        if (raw.isEmpty()) return key.equals(STROKE) || key.equals(TWIN) ? raw : key;
        String last=raw.substring(raw.length()-1);
        switch (key) {
            case "k": return vowel(raw,key,SIDE);
            case "h": return vowel(raw,key,DOWN);
            case "l": return vowel(raw,key,BAR);
            case STROKE: return cycle(raw,last,ADD);
            case TWIN: {
                String other=Character.isUpperCase(last.charAt(0)) ? last.toLowerCase(java.util.Locale.ROOT)
                        : last.toUpperCase(java.util.Locale.ROOT);
                return "REQTW".indexOf(Character.toUpperCase(last.charAt(0)))<0 ? raw : cut(raw,1)+other;
            }
            default: return raw+key;
        }
    }

    private static String cut(String raw,int count) { return raw.substring(0,raw.length()-count); }

    private static String cycle(String raw,String key,String[] groups) {
        if (!raw.isEmpty()) for (String group:groups) {
            int at=group.indexOf(raw.charAt(raw.length()-1));
            if (at>=0 && group.contains(key)) return cut(raw,1)+group.charAt((at+1)%group.length());
        }
        return groups==ADD ? raw : raw+key;
    }

    private static String vowel(String raw,String key,String[] rules) {
        int n=raw.length()>1 && PAIRS.contains(" "+raw.substring(raw.length()-2)+" ") ? 2 : Math.min(1,raw.length());
        String tail=raw.substring(raw.length()-n);
        for (int i=0;i<rules.length;i+=2) if (rules[i].equals(tail)) return cut(raw,n)+rules[i+1];
        return raw+key;
    }
}
