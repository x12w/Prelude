package com.shurufa.ime;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;

/** One bounded recent list per keyboard language and expression type. Never
 * infer an owner from the UI locale, the pictured glyph, or a global old list. */
final class ExpressionHistory {
    static final int CAP=32;
    static final String OLD_EMOJI="emoji_recent", OLD_FACES="kaomoji_recent";
    private static final String REVISION="expression_clear_";

    static String key(String code,boolean face) {
        return (face ? OLD_FACES : OLD_EMOJI)+"_"+code;
    }

    static List<String> read(SharedPreferences prefs,String code,boolean face) {
        String saved=prefs.getString(key(code,face),"");
        List<String> result=new ArrayList<>();
        if (!saved.isEmpty()) for (String value:saved.split(face ? "\n" : " ")) {
            if (value.isEmpty() || face && !Kaomoji.contains(value) || result.contains(value)) continue;
            result.add(value);
            if (result.size()==CAP) break;
        }
        return result;
    }

    /** The language and clear revision must be captured when the user makes
     * the selection, even if a pending conversion delays editor acceptance. */
    static final class Selection {
        final String code;
        private final long revision;
        Selection(SharedPreferences prefs,String code) {
            this.code=code;
            revision=prefs.getLong(REVISION+code,0);
        }
        List<String> accept(SharedPreferences prefs,String item,boolean face) {
            if (revision!=prefs.getLong(REVISION+code,0)) return null;
            List<String> items=read(prefs,code,face);
            for (int i=items.size()-1;i>=0;i--) {
                String older=items.get(i);
                if (face ? older.equals(item) : Emoji.key(older).equals(Emoji.key(item))) items.remove(i);
            }
            items.add(0,item);
            if (items.size()>CAP) items.remove(CAP);
            prefs.edit().putString(key(code,face),String.join(face ? "\n" : " ",items)).apply();
            return items;
        }
    }

    static boolean cleared(String code,String setting) { return (REVISION+code).equals(setting); }

    static void clear(SharedPreferences prefs,String code) {
        prefs.edit().remove(key(code,false)).remove(key(code,true))
                .putLong(REVISION+code,prefs.getLong(REVISION+code,0)+1).apply();
    }
}
