package com.shurufa.ime;

import android.os.Build;
import android.view.KeyEvent;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;

/** Short, field-local operations performed in the same queue as ordinary commits. */
final class EditorActions {
    // Keep only generated punctuation, never a copy of a field or its context.
    private String closing="";
    void reset() { closing=""; }
    void generated(String right) { closing=right+closing.substring(0,Math.min(15,closing.length())); }

    private static CharSequence before(InputConnection ic,String replacing) {
        int length=replacing.length();
        CharSequence s=ic.getTextBeforeCursor(length+1,0);
        if (s==null || length==0) return s;
        // A composing span from a downloaded keyboard is replaced, so
        // its own letters do not count as text to the left of the insertion.
        if (!s.toString().endsWith(replacing)) return null;
        return s.subSequence(0,s.length()-length);
    }

    boolean type(InputConnection ic,String key,String replacing) {
        if (!TextEditing.punctuation(key)) return ic.commitText(key,1);
        String right="";
        try {
            CharSequence after=ic.getTextAfterCursor(1,0);
            if (after!=null && !closing.isEmpty() && !closing.startsWith(after.toString())) reset();
            if (after!=null && after.length()==0) reset();
            boolean skip=after!=null && closing.startsWith(key) && key.contentEquals(after) && replacing.isEmpty();
            if (skip || !TextEditing.partner(key).isEmpty()) {
                CharSequence selected=ic.getSelectedText(0);
                if (selected==null || selected.length()==0) {
                    if (skip && skipGeneratedCloser(ic)) {
                        closing=closing.substring(1);
                        return true;
                    }
                    right=TextEditing.closing(key,before(ic,replacing),after);
                }
            }
        } catch (RuntimeException | AbstractMethodError unsupported) {
            // Remote editors can refuse context or selection requests.
            reset();
        }
        if (right.isEmpty()) return ic.commitText(key,1);

        boolean batch=false;
        try {
            try { batch=ic.beginBatchEdit(); } catch (RuntimeException ignored) { }
            // A positive position commits the opener at the caret. Zero keeps
            // the caret before the inserted closer, including in long documents.
            if (!ic.commitText(key,1)) return false;
            try {
                if (ic.commitText(right,0)) {
                    generated(right);
                }
            } catch (RuntimeException rejected) {
                // The opener is already present. Never replay it or delete host text.
                reset();
            }
            return true;
        } finally {
            if (batch) try { ic.endBatchEdit(); } catch (RuntimeException ignored) { }
        }
    }

    private static boolean skipGeneratedCloser(InputConnection ic) {
        if (move(ic,1)) return true;
        // In older editors we know the next character is our own closer
        // but don't have an absolute offset. Use the same native arrow as
        // a space-bar swipe and never replace neighbouring text.
        int key=KeyEvent.KEYCODE_DPAD_RIGHT;
        if (!ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,key))) return false;
        try { ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP,key)); }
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
