package com.shurufa.ime;

/** One pointer owns backspace until lift. Preview only while dragging, so
 * reversing, cancelling or losing focus cannot make a destructive edit. */
final class DeleteSwipe {
    static final String ENABLED="swipe_delete", ALL="DEL_ALL", RESTORE="DEL_RESTORE", LEFT="DEL_LEFT:";
    static final int MAX=64;
    static final long RECOVER_MS=30000;
    private static final int IDLE=0, TAP=1, HORIZONTAL=2, VERTICAL=3, CANCEL=4, HOLD=5;
    private int state, pointer;
    private float startX,startY,density;
    private boolean enabled;
    private String action;

    void start(int id,float x,float y,float dp,boolean gestures) {
        pointer=id;
        startX=x; startY=y; density=Math.max(.1f,dp);
        enabled=gestures;
        state=TAP;
        action="DEL";
    }

    boolean armed() { return state!=IDLE; }
    boolean tap() { return state==TAP; }
    int pointer() { return pointer; }
    boolean preview() { return armed() && state!=TAP && state!=HOLD; }
    String action() { return action; }
    void cancel() { state=IDLE; action=null; }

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
            if (ax<10 && ay<12) return;
            if (!enabled) state=CANCEL;
            else if (ax>=10 && ax>ay*1.2f) state=HORIZONTAL;
            else if (up>=12 && up>ax*1.28f) state=VERTICAL;
            else if (Math.max(ax,ay)<18) return;
            else state=CANCEL;
        }
        // The right edge of a phone may be only half a key away. Reversing
        // through the dead zone always cancels first. Up has a larger gate.
        action=null;
        if (state==HORIZONTAL && ax>=ay*.8f) {
            if (dx<=-12) action=LEFT+Math.min(MAX,1+(int)((-dx-12)/18));
            if (dx>=10) action=RESTORE;
        } else if (state==VERTICAL && up>=36 && up>ax*1.25f) action=ALL;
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
