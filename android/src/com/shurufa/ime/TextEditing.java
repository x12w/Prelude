package com.shurufa.ime;

import java.text.BreakIterator;
import java.util.Locale;

/** The keyboard and the local practice field share punctuation and caret rules. */
final class TextEditing {
    private TextEditing() { }

    static final String PAIRS = "auto_symbol_pairs", SWIPE = "swipe_cursor";
    // Consecutive opening and closing characters. Only explicit punctuation keys
    // and symbol candidates use this table. Never process pasted or learned text.
    private static final String PARTNERS =
            "()[]{}<>（）［］｛｝＜＞【】〔〕《》〈〉「」『』〖〗〘〙〚〛｢｣｟｠" +
            "“”‘’«»‹›„“‚‘〝〞\"\"''``＂＂＇＇";

    static String partner(String key) {
        if (key==null || key.length()!=1) return "";
        for (int i=0;i<PARTNERS.length();i+=2)
            if (PARTNERS.charAt(i)==key.charAt(0)) return PARTNERS.substring(i+1,i+2);
        return "";
    }

    static boolean punctuation(String key) {
        return key!=null && key.length()==1 && PARTNERS.indexOf(key.charAt(0))>=0;
    }

    /** The before/after values are short, transient context at the replacement boundary. */
    static String closing(String key, CharSequence before, CharSequence after) {
        if (before==null || after==null || before.length()>0 && after.length()>0) return "";
        String close=partner(key);
        if (close.isEmpty()) return "";
        if (after.length()>0 && after.charAt(0)==close.charAt(0)) return "";
        if (before.length()>0 && key.equals(close)) {
            char c=before.charAt(before.length()-1);
            // Preserve apostrophes in contractions and possessives. Quotes at
            // the end of ordinary text (including Chinese) can still open a pair.
            boolean apostrophe=key.equals("'") || key.equals("＇");
            if (c==key.charAt(0) || apostrophe && (Character.isDigit(c)
                    || Character.UnicodeScript.of(c)==Character.UnicodeScript.LATIN)) return "";
        }
        return close;
    }

    // Old Android releases do not recognize every modern emoji sequence in
    // BreakIterator. In particular a flag, tone or joined family is one stop.
    private static boolean regional(int cp) { return cp>=0x1f1e6 && cp<=0x1f1ff; }
    private static boolean joined(String text,int index) {
        int a=text.codePointBefore(index), b=text.codePointAt(index);
        if (a==0x200d || b==0x200d || a=='\r' && b=='\n'
                || b>=0x1f3fb && b<=0x1f3ff || b>=0xe0020 && b<=0xe007f
                || Character.isHighSurrogate(text.charAt(index-1)) && Character.isLowSurrogate(text.charAt(index))) return true;
        int type=Character.getType(b);
        if (type==Character.NON_SPACING_MARK || type==Character.ENCLOSING_MARK
                || type==Character.COMBINING_SPACING_MARK) return true;
        if (!regional(a) || !regional(b)) return false;
        int count=0;
        while (index>0 && regional(text.codePointBefore(index))) {
            index-=2;
            count++;
        }
        return (count&1)!=0;
    }

    static int move(String text, int at, int count) {
        return walk(text,at,count,null);
    }

    /** A drag can revisit the same boundary many times. Index the available
     * stops once, with exactly the same cluster rules as the final cut. */
    static int[] backwards(String text,int at,int limit) {
        int[] stops=new int[limit+1];
        stops[0]=at;
        walk(text,at,-limit,stops);
        return stops;
    }

    private static int walk(String text,int at,int count,int[] stops) {
        int index=Math.max(0,Math.min(text.length(),at));
        if (count==0 || text.isEmpty()) return index;
        BreakIterator chars=BreakIterator.getCharacterInstance(Locale.ROOT);
        chars.setText(text);
        int sign=count<0 ? -1 : 1;
        for (;count!=0;count-=sign) {
            do {
                if (sign>0 && index==text.length() || sign<0 && index==0) return index;
                index=sign>0 ? chars.following(index) : chars.preceding(index);
                if (index==BreakIterator.DONE) return sign>0 ? text.length() : 0;
            } while (index>0 && index<text.length() && joined(text,index));
            if (stops!=null) stops[stops.length+count]=index;
        }
        return index;
    }

    /** While editing a nine-key code a digit may be rendered as a letter. */
    static int rawIndex(String shown,String raw,int boundary,boolean nine) {
        int j=0;
        for (int i=0;i<Math.min(boundary,shown.length()) && j<raw.length();i++) {
            char x=shown.charAt(i), y=raw.charAt(j);
            if (x==y || nine && Character.isDigit(y) && Character.isLetter(x)) j++;
        }
        return j;
    }
}
