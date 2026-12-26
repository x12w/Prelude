package com.shurufa.ime;

import android.content.SharedPreferences;
import java.util.HashMap;
import java.util.Map;

/** Only a smoothed offset per supported layout. Old unscoped offsets have
 * no reliable owner and are not used as the starting point of any keyboard. */
final class TouchCalibration {
    private static final String RESET="offset_reset_";
    private final Map<String,Entry> entries=new HashMap<>();
    private final SharedPreferences prefs;

    TouchCalibration(SharedPreferences prefs) { this.prefs=prefs; }

    static boolean supported(String mode) {
        return "english".equals(mode) || "qwerty".equals(mode) || "double".equals(mode) || "wubi".equals(mode);
    }

    static float offset(SharedPreferences prefs,String mode,boolean horizontal) {
        float value=prefs.getFloat((horizontal ? "touch_ox_" : "touch_oy_")+mode,0f);
        return Math.abs(value)<=.35f ? value : 0;
    }

    static void reset(SharedPreferences prefs,String mode) {
        prefs.edit().remove("touch_ox_"+mode).remove("touch_oy_"+mode)
                .putLong(RESET+mode,prefs.getLong(RESET+mode,0)+1).apply();
    }

    static void clearLanguage(SharedPreferences prefs,boolean english) {
        if (english) reset(prefs,"english");
        else { reset(prefs,"qwerty"); reset(prefs,"double"); reset(prefs,"wubi"); }
    }

    private static final class Entry {
        final TouchModel model=new TouchModel();
        long epoch;
        int observations;
    }

    TouchModel current(String mode) {
        long epoch=prefs.getLong(RESET+mode,0);
        Entry entry=entries.get(mode);
        if (entry==null || entry.epoch!=epoch) {
            entry=new Entry();
            entry.epoch=epoch;
            entry.model.offsetX=offset(prefs,mode,true);
            entry.model.offsetY=offset(prefs,mode,false);
            entries.put(mode,entry);
        }
        return entry.model;
    }

    void observe(String mode,double rx,double ry) {
        if (!supported(mode)) return;
        TouchModel model=current(mode);
        if (model.learnRelative(rx,ry) && ++entries.get(mode).observations%40==0)
            prefs.edit().putFloat("touch_ox_"+mode,(float)model.offsetX)
                    .putFloat("touch_oy_"+mode,(float)model.offsetY).apply();
    }
}
