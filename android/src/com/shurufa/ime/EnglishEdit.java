package com.shurufa.ime;

import android.view.inputmethod.InputConnection;
import java.util.function.BooleanSupplier;

/** A word already in the client. Only the current run of typed letters may
 * be replaced, even when identical words occur elsewhere in the field. */
final class EnglishEdit {
    private EditorRelocation.Origin origin;

    // Called by the output queue, immediately before the first literal key.
    boolean begin(InputConnection ic) {
        origin=EditorRelocation.Origin.beforeTyping(ic);
        return origin!=null;
    }

    boolean at(int position,int caret) {
        return origin!=null && position==origin.start+caret;
    }

    private EditorDeletion.Snapshot read(InputConnection ic,String word) {
        if (origin==null || word.length()>EditorDeletion.LIMIT) return null;
        int n=EditorRelocation.EDGE+word.length();
        EditorDeletion.Snapshot s=EditorDeletion.read(ic,n,n);
        return origin.matches(s,word) ? s : null;
    }

    private int caret(EditorDeletion.Snapshot s,String word) {
        if (s==null || s.selected()) return -1;
        int i=s.start()-origin.start;
        return i>=0 && i<=word.length() ? i : -1;
    }

    int caret(InputConnection ic,String word) { return caret(read(ic,word),word); }

    boolean move(InputConnection ic,String word,int from,int to) {
        if (caret(ic,word)!=from || to<0 || to>word.length()) return false;
        int position=origin.start+to;
        try { return ic.setSelection(position,position) && caret(ic,word)==to; }
        catch (RuntimeException | AbstractMethodError unsupported) { return false; }
    }

    boolean erase(InputConnection ic,String word,int from,int left,int right,String kept,CommitTrail trail) {
        EditorDeletion.Snapshot s=read(ic,word);
        if (caret(s,word)!=from) return false;
        try {
            if (!ic.deleteSurroundingText(from-left,right-from)) return false;
            EditorDeletion.Snapshot after=read(ic,kept);
            if (caret(after,kept)!=left) return false;
            trail.replace(new EditorDeletion.Snapshot(s.text,s.offset,
                    origin.start+left-s.offset,origin.start+right-s.offset),after,"");
            return true;
        } catch (RuntimeException | AbstractMethodError unsupported) { return false; }
    }

    /** A mapped '<' behaves like the same symbol key. Ignore the letters
     * being replaced when deciding whether to add the paired closer. */
    boolean literal(InputConnection ic,String word,int from,String value,CommitTrail trail,EditorActions pairs,
            BooleanSupplier live) {
        String closer="";
        if (pairs!=null && !TextEditing.partner(value).isEmpty()) {
            EditorDeletion.Snapshot s=read(ic,word);
            if (!live.getAsBoolean() || caret(s,word)!=from) return false;
            int start=origin.start-s.offset;
            closer=TextEditing.closing(value,s.text.substring(0,start),s.text.substring(start+word.length()));
        }
        if (!replace(ic,word,from,value+closer,value.length(),trail,live)) return false;
        if (!closer.isEmpty()) pairs.generated(closer);
        return true;
    }

    /** Verify the old word, selection and both edges. A refused selection
     * must never turn into an insertion at a different caret. Prefix
     * completions need only append their suffix, including the space.
     * As in EditorRelocation, once live is false only the batch is ended,
     * and the result is false whatever the editor has taken. */
    boolean replace(InputConnection ic,String word,int from,String value,int to,CommitTrail trail,BooleanSupplier live) {
        boolean batch=false, parked=false;
        try {
            batch=ic.beginBatchEdit();
            if (!live.getAsBoolean()) return false;
            EditorDeletion.Snapshot before=read(ic,word);
            if (!live.getAsBoolean() || caret(before,word)!=from) return false;
            String insert=value;
            if (from==word.length() && value.startsWith(word)) {
                insert=value.substring(word.length());
            } else if (!word.isEmpty()) {
                parked=true;
                if (!ic.setSelection(origin.start,origin.start+word.length()) || !live.getAsBoolean()) return false;
                before=read(ic,word);
                if (!live.getAsBoolean() || before==null || before.start()!=origin.start
                        || before.end()!=origin.start+word.length()) return false;
            }
            if (!ic.commitText(insert,1) || !live.getAsBoolean()) return false;
            EditorDeletion.Snapshot after=read(ic,value);
            if (!live.getAsBoolean() || caret(after,value)!=value.length()) return false;
            parked=false;
            trail.replace(before,after,insert);
            return to==value.length() || ic.setSelection(origin.start+to,origin.start+to) && live.getAsBoolean()
                    && caret(ic,value)==to && live.getAsBoolean();
        } catch (RuntimeException | AbstractMethodError unsupported) { return false; }
        finally {
            if (parked && live.getAsBoolean()) try {
                EditorDeletion.Snapshot s=read(ic,word);
                if (live.getAsBoolean() && s!=null && s.start()==origin.start && s.end()==origin.start+word.length())
                    ic.setSelection(origin.start+from,origin.start+from);
            } catch (RuntimeException | AbstractMethodError ignored) { }
            if (batch) try { ic.endBatchEdit(); } catch (RuntimeException | AbstractMethodError ignored) { }
        }
    }
}
