package com.shurufa.ime;

import android.content.SharedPreferences;

/** Per-event choices. Only unconfirmed keys are subject to the policy.
 * The prefix is a conversion already chosen explicitly by the user. */
final class CompositionExit {
    static final String SWITCH="composition_on_switch", HIDE="composition_on_hide";
    static final int FIRST=0, RAW=1, DISCARD=2;
    static final String[] LABELS={"首选上屏","原文上屏","舍弃剩余输入"};

    private CompositionExit() { }

    static int read(SharedPreferences p,String event) {
        int action=p.getInt(event,FIRST);
        return action==RAW || action==DISCARD ? action : FIRST;
    }

    static String resolve(int action,String prefix,String raw,String first) {
        if (action==DISCARD) return prefix;
        return prefix+(action==RAW || first==null || first.isEmpty() ? raw : first);
    }
}
