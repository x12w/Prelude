package com.shurufa.ime;

import android.content.SharedPreferences;

/** Per-event choices. Only unconfirmed keys are subject to the policy.
 * The prefix is a conversion already chosen explicitly by the user. */
final class CompositionExit {
    static final String SWITCH="composition_on_switch", HIDE="composition_on_hide", MOVE="composition_on_move";
    static final String UNDO_PICK="backspace_undo_pick";
    static final int FIRST=0, RAW=1, DISCARD=2, KEEP=3;
    static final String[] LABELS={"首选上屏","原文上屏","舍弃剩余输入"};
    static final String[] MOVE_LABELS={LABELS[FIRST],LABELS[RAW],LABELS[DISCARD],"保留组词"};
    static final String[] MOVE_HINTS={
            "在原位置确认第一个候选，再移动光标。",
            "原处输入字母或数字，再移动光标。",
            "只保留已经选好的词，放弃其余输入。",
            "移到点击处，继续编辑或选词。"
    };

    private CompositionExit() { }

    /** Only the consumed keys belong to this choice. The rest may have
     * changed since the pick. Keep manual separators and locked T9 readings. */
    static final class Pick<T> {
        final Pick<T> previous;
        final String keys;
        final int prefixLength;
        final T prior;

        Pick(Pick<T> previous,String raw,String remaining,String prefix,T prior) {
            this.previous=previous;
            keys=raw.substring(0,raw.length()-remaining.length());
            prefixLength=prefix.length();
            this.prior=prior;
        }
    }

    static int read(SharedPreferences p,String event) {
        boolean move=MOVE.equals(event);
        int fallback=move ? KEEP : FIRST, action=p.getInt(event,fallback);
        return action>=FIRST && action<=(move ? KEEP : DISCARD) ? action : fallback;
    }

    static String resolve(int action,String prefix,String raw,String first) {
        if (action==DISCARD) return prefix;
        return prefix+(action==RAW || first==null || first.isEmpty() ? raw : first);
    }

    /** Tap coordinates refer to the text before the pending word is
     * committed. Keep the target on the same side of the original span. */
    static int target(int tap,int from,int to,int inserted) {
        if (tap<=from) return tap;
        if (tap>=to) return tap+inserted-(to-from);
        return from+Math.min(tap-from,inserted);
    }
}
