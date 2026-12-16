package com.shurufa.ime;

/** Recognize horizontal travel before the ordinary key can drift to a neighbour.
 * The decision sticks to the initial pointer until release, even after reversal. */
final class CursorSwipe {
    private float x0, y0, anchor, distance;
    private boolean armed, active;
    private int textAnchor;

    void start(float x,float y,float density,int composeIndex) {
        x0=anchor=x;
        y0=y;
        textAnchor=composeIndex;
        distance=Math.max(1,density*(composeIndex<0 ? 11 : 8));
        armed=true;
        active=false;
    }

    boolean armed() { return armed; }
    boolean active() { return active; }
    int anchorIndex() { return textAnchor; }
    void cancel() { armed=false; active=false; }

    int travel(float x,float y) {
        if (!armed) return 0;
        if (!active) {
            float dx=Math.abs(x-x0),dy=Math.abs(y-y0);
            if (dy>distance*1.4f && dy>dx) { cancel(); return 0; }
            if (dx<distance || dx<dy*1.2f) return 0;
            active=true;
        }
        int steps=(int)((x-anchor)/distance);
        // Keep the fractional remainder between consecutive motion events.
        if (steps!=0) anchor+=steps*distance;
        return Math.max(-32,Math.min(32,steps));
    }
}
