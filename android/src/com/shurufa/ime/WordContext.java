package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Locale;

/** Bounded in-field context. Never cross hard stops, lines, identifiers or scripts. */
final class WordContext {
    static final int LIMIT=16, CHARACTERS=144, ENGLISH_CHARACTERS=192;
    // A shorter deployment window than the 32-position training graph
    // keeps the recent clause and makes English prefix queries cheaper.
    private static final int ENGLISH_WORDS=24;

    private static boolean letter(String code, char c) {
        if ("en".equals(code)) return c>='a' && c<='z' || c>='A' && c<='Z';
        if ("ko".equals(code)) return c>='가' && c<='힣' || c>='ㄱ' && c<='ㅣ';
        if ("ja".equals(code)) return c>='一' && c<='鿿' || c>='ぁ' && c<='ヿ' || c=='々';
        if ("ru".equals(code)) return c>='а' && c<='я' || c>='А' && c<='Я' || c=='ё' || c=='Ё';
        return Character.isLetter(c) && c<0x250;
    }

    static ArrayList<String> words(String code, String left) {
        ArrayList<String> result=new ArrayList<>();
        boolean english="en".equals(code);
        int pos=left.length(), limit=Math.max(0,pos-(english ? ENGLISH_CHARACTERS : CHARACTERS));
        boolean japanese="ja".equals(code);
        while (pos>limit && result.size()<(english ? ENGLISH_WORDS : LIMIT)) {
            while (pos>limit && " \t,、，".indexOf(left.charAt(pos-1))>=0) pos--;
            int end=pos;
            while (pos>limit) {
                char c=left.charAt(pos-1);
                if (!letter(code,c) && !((c=='\'' || c=='’') && pos<end && pos>limit+1
                        && letter(code,left.charAt(pos-2)))) break;
                pos--;
            }
            if (pos==end || !japanese && end-pos>24) break;
            // Do not use the suffix of an email, handle, URL or alphanumeric code as a word.
            if (pos>0) {
                char before=left.charAt(pos-1);
                if ("@/_#".indexOf(before)>=0 || Character.isDigit(before)
                        || before=='.' && pos>1 && Character.isLetterOrDigit(left.charAt(pos-2))
                        || pos==limit && !japanese && letter(code,before)) break;
            }
            String token=left.substring(pos,end).toLowerCase(Locale.ROOT).replace('’','\'');
            result.add(0,token);
        }
        return result;
    }

    static String english(String left) {
        if (left==null || left.isEmpty()) return null;
        StringBuilder out=new StringBuilder();
        for (String w:words("en",left)) {
            if (out.length()>0) out.append(' ');
            out.append(w);
        }
        return out.length()==0 ? null : out.toString();
    }

    static String last(String context) {
        return context==null ? null : context.substring(context.lastIndexOf(' ')+1);
    }
}
