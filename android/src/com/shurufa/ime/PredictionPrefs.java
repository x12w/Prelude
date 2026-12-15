package com.shurufa.ime;

import android.content.SharedPreferences;

/** The original switches remain the Chinese settings. Inherit their effective values
 * once, before a settings screen can change them. New packs use the same baseline. */
final class PredictionPrefs {
    private static final String PREFIX = "prediction_";
    private static final String DEFAULTS = "prediction_defaults_";
    private static final String SAVED = DEFAULTS+"saved";
    static final String KEY_LEARNING = "key_learning";
    static final String CLEAR = "clear_epoch";
    private static final String[] COMMON = {"correction","emoji_cand","symbol_cand","touch_prior",
            "predict_empty","predict_next",LanguageSession.LEARN,LanguageSession.COMPLETE,KEY_LEARNING};

    static String key(String code,String name) {
        return "zh".equals(code) ? name : PREFIX+code+"_"+name;
    }

    private static boolean legacy(SharedPreferences p,String name) {
        if (name.equals(KEY_LEARNING) || name.equals(LanguageSession.LEARN)) {
            boolean adaptive=p.getBoolean("habit_adapt",true) && p.getBoolean("instant_learning",true);
            return adaptive && (name.equals(KEY_LEARNING) || p.getBoolean(LanguageSession.LEARN,false));
        }
        return p.getBoolean(name,!"predict_empty".equals(name) || p.getBoolean("predict_start",true));
    }

    static void migrate(SharedPreferences p) {
        if (p.getBoolean(SAVED,false)) return;
        SharedPreferences.Editor edit=p.edit();
        for (String name:COMMON) edit.putBoolean(DEFAULTS+name,legacy(p,name));
        edit.putBoolean(SAVED,true).apply();
    }

    static boolean enabled(SharedPreferences p,String code,String name) {
        if ("zh".equals(code)) return legacy(p,name);
        boolean fallback=p.getBoolean(SAVED,false)
                ? p.getBoolean(DEFAULTS+name,false) : legacy(p,name);
        return p.getBoolean(key(code,name),fallback);
    }

    // A retired global switch still matters if the IME starts before Settings on upgrade.
    static boolean changed(SharedPreferences p,String code,String name,String changed) {
        if (key(code,name).equals(changed)) return true;
        if (p.getBoolean(SAVED,false)) return false;
        if (name.equals(changed)) return true;
        return (name.equals(KEY_LEARNING) || name.equals(LanguageSession.LEARN))
                && ("habit_adapt".equals(changed) || "instant_learning".equals(changed));
    }

    static boolean affectsPack(SharedPreferences p,String code,String changed) {
        if ("language_memory_epoch".equals(changed) || key(code,CLEAR).equals(changed)) return true;
        for (String name:COMMON) if (changed(p,code,name,changed)) return true;
        return false;
    }

    static void clearPack(SharedPreferences p,String code) {
        String epoch=key(code,CLEAR);
        p.edit().putString("language_counts_"+code,"").putLong(epoch,p.getLong(epoch,0)+1).apply();
    }
}
