package com.shurufa.ime;

import android.os.Build;
import android.view.KeyEvent;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;
import java.util.function.BooleanSupplier;

/** Short, field-local operations performed in the same queue as ordinary commits. */
final class EditorActions {
    // Keep only generated punctuation, never a copy of a field or its context.
    private String closing="";
    void reset() { closing=""; }
    void generated(String right) { closing=right+closing.substring(0,Math.min(15,closing.length())); }

    // A short, transient window. The host may acknowledge a filtered edit
    // without inserting anything, even when an identical pair is already there.
    private static final class Edge {
        static final int WINDOW=4;
        final String left,right;
        final int caret; // UTF-16, or -1 for editors without an absolute offset

        Edge(String left,String right,int caret) {
            this.left=left; this.right=right; this.caret=caret;
        }

        boolean matches(Edge start,String pair,int at) {
            if (caret>=0 && start.caret>=0) {
                if (caret-at!=start.caret) return false;
            } else if (left.equals(start.left) && right.equals(start.right)) return false;
            String head=start.left+pair.substring(0,at);
            String tail=pair.substring(at)+start.right;
            return left.endsWith(head.substring(Math.max(0,head.length()-WINDOW)))
                    && (start.right.isEmpty() ? right.equals(tail) : right.startsWith(tail));
        }
    }

    /** Null if there is no usable caret, or once the editor has been left. */
    private static Edge read(InputConnection ic,int left,int right,BooleanSupplier live) {
        if (!live.getAsBoolean()) return null;
        if (Build.VERSION.SDK_INT>=31) {
            try { return Modern.read(ic,left,right,live); }
            catch (RuntimeException | AbstractMethodError unsupported) { }
        }
        return legacy(ic,left,right,live);
    }

    private static Edge legacy(InputConnection ic,int left,int right,BooleanSupplier live) {
        if (!live.getAsBoolean()) return null;
        CharSequence selected=ic.getSelectedText(0);
        if (!live.getAsBoolean() || selected!=null && selected.length()!=0) return null;
        CharSequence a=ic.getTextBeforeCursor(left,0);
        if (!live.getAsBoolean() || a==null) return null;
        CharSequence b=ic.getTextAfterCursor(right,0);
        return !live.getAsBoolean() || b==null ? null : new Edge(a.toString(),b.toString(),-1);
    }

    /** Any call can make the host leave this editor before it returns. Once
     * live is false the connection is not used again, and closing already
     * belongs to the next field. The result still tells whether ic took the key. */
    boolean type(InputConnection ic,String key,String replacing,BooleanSupplier live) {
        if (!TextEditing.punctuation(key) || closing.isEmpty() && TextEditing.partner(key).isEmpty())
            return ic.commitText(key,1);
        String right="";
        Edge start=null;
        try {
            Edge before=read(ic,replacing.length()+Edge.WINDOW,1,live);
            if (!live.getAsBoolean()) return false;
            if (before==null || !before.left.endsWith(replacing)) reset();
            else {
                if (before.right.isEmpty() || !closing.startsWith(before.right)) reset();
                if (replacing.isEmpty() && closing.startsWith(key) && key.equals(before.right)) {
                    boolean skipped=step(ic,before,1,live);
                    if (!live.getAsBoolean()) return skipped;
                    if (skipped) {
                        closing=closing.substring(1);
                        return true;
                    }
                }
                // commitText also replaces the current composing span.
                start=replacing.isEmpty() ? before : new Edge(
                        before.left.substring(0,before.left.length()-replacing.length()),
                        before.right,Math.max(-1,before.caret-replacing.length()));
                right=TextEditing.closing(key,start.left,start.right);
            }
        } catch (RuntimeException | AbstractMethodError unsupported) {
            // Remote editors can refuse context or selection requests.
            if (!live.getAsBoolean()) return false;
            reset();
        }
        if (right.isEmpty()) return ic.commitText(key,1);

        // Some bridged editors coalesce consecutive commits, even in a batch.
        // Give the host a single replacement and let it apply length filters
        // before deciding whether there is a closer to step over.
        String pair=key+right;
        boolean taken=false, entered=false;
        try {
            taken=ic.commitText(pair,1);
            entered=taken && enterPair(ic,start,pair,live);
        } catch (RuntimeException | AbstractMethodError refused) {
            // A failed cursor request must never replay an accepted commit.
        }
        if (live.getAsBoolean()) {
            if (entered) generated(right); else reset();
        }
        return taken;
    }

    private static boolean enterPair(InputConnection ic,Edge start,String pair,BooleanSupplier live) {
        Edge end=read(ic,Edge.WINDOW,2,live);
        return end!=null && (end.matches(start,pair,1) || end.matches(start,pair,2) && step(ic,end,-1,live));
    }

    /** Enter a verified pair or skip our own closer. Both are one UTF-16
     * unit away. A failed selection request can still have moved the caret. */
    private static boolean step(InputConnection ic,Edge from,int delta,BooleanSupplier live) {
        int target=from.caret+delta;
        if (from.caret>=0 && target>=0) {
            try {
                if (ic.setSelection(target,target)) return true;
            } catch (RuntimeException | AbstractMethodError refused) { }
            Edge current=read(ic,Edge.WINDOW,delta>0 ? 1 : 2,live);
            if (current==null) return false;
            if (current.caret==target) return true;
            if (current.caret!=from.caret || !current.left.equals(from.left)
                    || !current.right.equals(from.right)) return false;
        }
        int key=delta>0 ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT;
        if (!ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,key))) return false;
        // Key events follow the focus, so a late release would reach the next field.
        if (live.getAsBoolean()) try { ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP,key)); }
        catch (RuntimeException | AbstractMethodError ignored) { }
        return true;
    }

    /** Prefer a bounded snapshot with absolute offset. Older, private or
     * unsupported editors get native arrow events from the IME instead. */
    static boolean move(InputConnection ic,int count) {
        if (count==0) return true;
        if (Build.VERSION.SDK_INT<31) return false;
        try { return Modern.move(ic,count); }
        catch (RuntimeException | AbstractMethodError unsupported) { return false; }
    }

    private static final class Modern {
        static Edge read(InputConnection ic,int left,int right,BooleanSupplier live) {
            SurroundingText around=ic.getSurroundingText(left,right,0);
            if (!live.getAsBoolean()) return null;
            if (around==null) return legacy(ic,left,right,live);
            int at=around.getSelectionStart();
            String text=around.getText().toString();
            if (at<0 || at!=around.getSelectionEnd() || at>text.length()) return null;
            int offset=around.getOffset();
            return new Edge(text.substring(Math.max(0,at-left),at),
                    text.substring(at,at+Math.min(right,text.length()-at)),
                    offset<0 || offset>Integer.MAX_VALUE-at ? -1 : offset+at);
        }

        static boolean move(InputConnection ic,int count) {
            int window=Math.min(192,32+Math.abs(count)*6);
            SurroundingText around=ic.getSurroundingText(window,window,0);
            if (around==null || around.getOffset()<0) return false;
            String text=around.getText().toString();
            int a=around.getSelectionStart(), b=around.getSelectionEnd();
            if (a<0 || b<0 || Math.max(a,b)>text.length()) return false;
            int start=count<0 ? Math.min(a,b) : Math.max(a,b);
            if (a!=b) count-=Integer.signum(count); // first step collapses a selection
            int target=TextEditing.move(text,start,count);
            if (target==a && target==b) return true;
            if (target>Integer.MAX_VALUE-around.getOffset()) return false;
            target+=around.getOffset();
            return ic.setSelection(target,target);
        }
    }
}
