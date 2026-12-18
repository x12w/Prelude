package com.shurufa.ime;

import android.content.SharedPreferences;

/** One pointer owns backspace until lift. Preview only while dragging, so
 * reversing, cancelling or losing focus cannot make a destructive edit. */
final class DeleteSwipe {
    static final String ENABLED="swipe_delete", ALL="DEL_ALL", RESTORE="DEL_RESTORE", LEFT="DEL_LEFT:";
    static final String SWIPE_LEFT="swipe_delete_left", SWIPE_RIGHT="swipe_delete_right",
            SWIPE_UP="swipe_delete_up", SENSITIVITY="swipe_delete_sensitivity";
    static final int MIN_SPEED=50, DEFAULT_SPEED=100, MAX_SPEED=200;
    static final int MAX=64;
    static final long RECOVER_MS=30000;
    private static final int IDLE=0, TAP=1, HORIZONTAL=2, VERTICAL=3, CANCEL=4, HOLD=5;
    private int state, pointer;
    private float startX,startY,density,first,pitch,undo,clear;
    private float distance,overrun,maxDistance;
    private boolean left,right,upward,restoring;
    private String action;

    static boolean preference(String key) {
        return ENABLED.equals(key) || SWIPE_LEFT.equals(key) || SWIPE_RIGHT.equals(key)
                || SWIPE_UP.equals(key) || SENSITIVITY.equals(key);
    }

    static boolean allowed(SharedPreferences p,String code) {
        return p.getBoolean(ENABLED,true) && p.getBoolean(ALL.equals(code) ? SWIPE_UP
                : RESTORE.equals(code) ? SWIPE_RIGHT : SWIPE_LEFT,true);
    }

    static int speed(SharedPreferences p) {
        return Math.max(MIN_SPEED,Math.min(MAX_SPEED,p.getInt(SENSITIVITY,DEFAULT_SPEED)));
    }

    void start(int id,float x,float y,float dp,SharedPreferences p) {
        start(id,x,y,dp,p.getBoolean(ENABLED,true));
        left &= p.getBoolean(SWIPE_LEFT,true);
        right &= p.getBoolean(SWIPE_RIGHT,true);
        upward &= p.getBoolean(SWIPE_UP,true);
        tune(speed(p));
    }

    private void tune(int speed) {
        float ratio=DEFAULT_SPEED/(float)speed;
        pitch=18*ratio;
        first=Math.max(9,12*ratio);
        // Right travel may be limited to half a key. Clearing the field
        // should still require a deliberate movement at maximum sensitivity.
        undo=Math.max(8,Math.min(14,10*ratio));
        clear=Math.max(28,Math.min(60,36*ratio));
    }

    void start(int id,float x,float y,float dp,boolean gestures) {
        pointer=id;
        startX=x; startY=y; density=Math.max(.1f,dp);
        left=right=upward=gestures;
        restoring=false;
        distance=overrun=0;
        maxDistance=Float.MAX_VALUE;
        tune(DEFAULT_SPEED);
        state=TAP;
        action="DEL";
    }

    boolean armed() { return state!=IDLE; }
    boolean tap() { return state==TAP; }
    int pointer() { return pointer; }
    boolean preview() { return armed() && state!=TAP && state!=HOLD; }
    boolean horizontal() { return state==HORIZONTAL; }
    boolean restoring() { return restoring; }
    boolean cancelled() { return state==CANCEL; }
    String action() { return action; }
    void cancel() { state=IDLE; action=null; }

    // Once the preview reaches the beginning, discard extra outward travel.
    // The first step back should bring a character back immediately, even
    // after a long swipe across a two-character draft.
    void limit(int available) {
        if (available<=0 || restoring || !horizontal()) return;
        maxDistance=first+(available-.5f)*pitch;
        overrun=Math.max(overrun,distance-maxDistance);
    }

    String repeat() {
        if (state!=TAP && state!=HOLD) return null;
        String code=state==TAP ? "DEL" : "DEL_REPEAT";
        state=HOLD;
        action=null;
        return code;
    }

    void move(float x,float y) {
        if (!armed() || state==CANCEL) return;
        float dx=(x-startX)/density, up=(startY-y)/density;
        float ax=Math.abs(dx), ay=Math.abs(up);
        if (state==HOLD) {
            if (Math.max(ax,ay)>22) state=CANCEL;
            return;
        }
        if (state==TAP) {
            float gate=Math.min(10,dx>0 ? undo : first);
            if (ax<gate && ay<12) return;
            if (ax>=gate && ax>ay*1.2f) {
                restoring=dx>0;
                state=(restoring ? right : left) ? HORIZONTAL : CANCEL;
            }
            else if (up>=12 && up>ax*1.28f) state=upward ? VERTICAL : CANCEL;
            else if (Math.max(ax,ay)<18) return;
            else state=CANCEL;
        }
        // Reversing a cut restores this drag's characters, even with undo
        // disabled. Crossing the origin must never replay an older deletion.
        action=null;
        if (state==HORIZONTAL) {
            distance=Math.max(0,-dx);
            overrun=Math.min(distance,Math.max(overrun,distance-maxDistance));
            if (ax<ay*.8f) return;
            float travel=distance-overrun;
            if (!restoring && travel>=first) action=LEFT+Math.min(MAX,1+(int)((travel-first)/pitch));
            if (restoring && dx>=undo) action=RESTORE;
        } else if (state==VERTICAL && up>=clear && up>ax*1.25f) action=ALL;
    }

    static boolean gesture(String code) {
        return ALL.equals(code) || RESTORE.equals(code) || code.startsWith(LEFT);
    }

    static int steps(String code) {
        if (!code.startsWith(LEFT)) return 0;
        try { return Math.min(MAX, Math.max(0,Integer.parseInt(code.substring(LEFT.length())))); }
        catch (NumberFormatException invalid) { return 0; }
    }
}
