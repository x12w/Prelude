package com.shurufa.ime;

import android.os.Build;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;

/** Backspace edits are checked against the editor, never the clipboard. A Snapshot
 * is transient. After confirmation only the removed text and a caret guard survive. */
final class EditorDeletion {
    static final int LIMIT=32768;
    private static final int EDGE=48, LOCAL=1024;
    private EditorDeletion() { }

    static final class Snapshot {
        final String text;
        final int offset, from, to;
        final boolean reversed;
        Snapshot(String text,int offset,int a,int b) {
            this.text=text;
            this.offset=offset;
            from=Math.min(a,b);
            to=Math.max(a,b);
            reversed=b<a;
        }
        int start() { return offset+from; }
        int end() { return offset+to; }
        boolean selected() { return to!=from; }
        boolean same(Snapshot s) {
            return s!=null && s.offset==offset && s.from==from && s.to==to
                    && s.reversed==reversed && text.equals(s.text);
        }
        boolean contains(int position,String value) {
            return position>=offset && text.startsWith(value,position-offset);
        }
        boolean endsWith(String value) {
            return !selected() && from>=value.length() && text.startsWith(value,from-value.length());
        }
        boolean sameEdges(Snapshot other,int left,int right) {
            return replaced(other,left,right,"");
        }
        boolean replaced(Snapshot other,int left,int right,String inserted) {
            if (other==null || !other.endsWith(inserted) || other.start()-inserted.length()!=offset+left) return false;
            int a=Math.min(EDGE,left), b=Math.min(EDGE,text.length()-right);
            int at=other.from-inserted.length();
            return at>=a && other.text.length()-other.to>=b
                    && text.regionMatches(left-a,other.text,at-a,a)
                    && text.regionMatches(right,other.text,other.to,b)
                    && (b==EDGE || other.text.length()-other.to==b);
        }
    }

    private static Snapshot checked(CharSequence text,int offset,int a,int b) {
        if (text==null || offset<0 || text.length()>LIMIT+2*LOCAL || offset>Integer.MAX_VALUE-text.length()
                || a<0 || b<0 || a>text.length() || b>text.length()) return null;
        return new Snapshot(text.toString(),offset,a,b);
    }

    private static final class Modern {
        static Snapshot read(InputConnection ic,int left,int right) {
            SurroundingText s=ic.getSurroundingText(left,right,0);
            return s==null ? null : checked(s.getText(),s.getOffset(),s.getSelectionStart(),s.getSelectionEnd());
        }
    }

    private static Snapshot extracted(InputConnection ic) {
        try {
            ExtractedTextRequest request=new ExtractedTextRequest();
            request.hintMaxChars=LIMIT+1;
            ExtractedText s=ic.getExtractedText(request,0);
            if (s!=null && s.startOffset==0 && (s.partialStartOffset<0
                    || s.partialStartOffset==0 && s.partialEndOffset<=0)
                    && s.text!=null && s.text.length()<=LIMIT)
                return checked(s.text,0,s.selectionStart,s.selectionEnd);
        } catch (RuntimeException | AbstractMethodError unsupported) { }
        return null;
    }

    static Snapshot read(InputConnection ic,int left) {
        return read(ic,left,EDGE);
    }

    static Snapshot read(InputConnection ic,int left,int right) {
        if (Build.VERSION.SDK_INT>=31) {
            try {
                Snapshot s=Modern.read(ic,left,right);
                if (s!=null) return s;
            } catch (RuntimeException | AbstractMethodError unsupported) { }
        }
        Snapshot full=extracted(ic);
        if (full!=null) return full;
        // A truncated prefix has no reliable absolute index on older editors.
        try {
            int limit=Math.min(LIMIT,Math.max(LOCAL,left));
            CharSequence before=ic.getTextBeforeCursor(limit+1,0), after=ic.getTextAfterCursor(right,0);
            if (before==null || after==null || before.length()>limit) return null;
            CharSequence selected=ic.getSelectedText(0);
            if (selected!=null && selected.length()>LIMIT) return null;
            String middle=selected==null ? "" : selected.toString();
            return checked(before.toString()+middle+after,0,before.length(),before.length()+middle.length());
        } catch (RuntimeException | AbstractMethodError unsupported) { return null; }
    }

    static Snapshot local(InputConnection ic) { return read(ic,LOCAL); }

    // Some chat editors expose only surrounding text. A partial extraction is
    // never used as the size of the field. Prefer the dedicated, single-call
    // snapshot and require a zero origin for every whole-field fallback.
    private static Snapshot whole(InputConnection ic) {
        Snapshot full=extracted(ic);
        if (full==null && Build.VERSION.SDK_INT>=31) {
            try {
                Snapshot s=Modern.read(ic,LIMIT+1,LIMIT+1);
                // A known nonzero origin is proof of truncation. A second
                // read without offsets cannot safely override it.
                if (s!=null && (s.offset!=0 || s.text.length()>LIMIT)) return null;
                if (s!=null) full=s;
            } catch (RuntimeException | AbstractMethodError unsupported) { }
        }
        try {
            if (full!=null) {
                int right=full.text.length()-full.to;
                CharSequence suffix=ic.getTextAfterCursor(right+1,0);
                if (suffix==null || suffix.length()<=right && full.text.regionMatches(full.to,suffix.toString(),0,suffix.length())) return full;
                full=null;
            }
            CharSequence before=ic.getTextBeforeCursor(LIMIT+1,0);
            if (before==null || before.length()>LIMIT) return null;
            CharSequence selected=ic.getSelectedText(0);
            if (selected!=null && selected.length()>LIMIT-before.length()) return null;
            String middle=selected==null ? "" : selected.toString();
            int end=before.length()+middle.length();
            CharSequence after=ic.getTextAfterCursor(LIMIT-end+1,0);
            if (after==null || after.length()>LIMIT-end) return null;
            return new Snapshot(before.toString()+middle+after,0,before.length(),end);
        } catch (RuntimeException | AbstractMethodError unsupported) { return full; }
    }

    /** A short fingerprint protects reinsertion even if a host edits the text
     * without moving the caret. No copy of the surrounding conversation is kept. */
    static final class Guard {
        final int position,end;
        private final boolean reversed;
        private final long fingerprint;
        Guard(Snapshot s) {
            position=s.start(); end=s.end(); reversed=s.reversed;
            fingerprint=hash(s);
        }
        private static long hash(Snapshot s) {
            int a=Math.max(0,s.from-EDGE), b=Math.min(s.text.length(),s.to+EDGE);
            long h=(s.from-a)*131L+(b-s.to);
            for (int i=a;i<b;i++) h=(h^s.text.charAt(i))*0x100000001b3L;
            return h;
        }
        boolean matches(Snapshot s) {
            // Confirmed text cuts always leave a collapsed caret. A local
            // composition can instead be parked over an unchanged selection.
            return s!=null && position==s.start() && end==s.end() && reversed==s.reversed
                    && fingerprint==hash(s);
        }
    }

    static final class Undo {
        final Guard guard;
        final String removed;
        final int a,b;
        Undo(Snapshot after,String removed,int a,int b) {
            guard=new Guard(after);
            this.removed=removed; this.a=a; this.b=b;
        }

        Undo join(Undo earlier,Snapshot before) {
            if (earlier==null || !earlier.guard.matches(before) || before.start()!=guard.position+removed.length()
                    || removed.length()+earlier.removed.length()>LIMIT) return this;
            return new Undo(guard,removed+earlier.removed,earlier.a,earlier.b);
        }

        private Undo(Guard guard,String removed,int a,int b) {
            this.guard=guard;
            this.removed=removed; this.a=a; this.b=b;
        }

        // Text and selection restoration are separate capabilities. A host
        // may accept the text but refuse a range or a backwards selection.
        static final int FAILED=0, INSERTED=1, SELECTED=2;
        int restore(InputConnection ic) {
            Snapshot current=local(ic);
            if (!guard.matches(current)) return FAILED;
            try {
                if (!ic.commitText(removed,1)) return FAILED;
                Snapshot check=read(ic,removed.length()+EDGE);
                if (!current.replaced(check,current.from,current.to,removed)) return FAILED;
                if (check.start()==a && a==b) return INSERTED;
            } catch (RuntimeException | AbstractMethodError unsupported) { return FAILED; }
            try {
                if (ic.setSelection(a,b) && a!=b) return SELECTED;
            } catch (RuntimeException | AbstractMethodError unsupported) { }
            return INSERTED;
        }
    }

    static final class Plan {
        final Snapshot before;
        final int left, right;
        final boolean nativeKey, all;

        Plan(Snapshot before,int left,int right,boolean nativeKey,boolean all) {
            this.before=before; this.left=left; this.right=right;
            this.nativeKey=nativeKey; this.all=all;
        }

        boolean empty() { return left==right; }

        boolean apply(InputConnection ic) {
            if (empty()) return false;
            boolean batch=false;
            try {
                if (!before.selected()) {
                    if (!all) return ic.deleteSurroundingText(before.from-left,0);
                    return ic.deleteSurroundingText(before.from-left,right-before.to);
                }
                if (!all || left==before.from && right==before.to) return ic.commitText("",1);
                batch=ic.beginBatchEdit();
                if (!ic.setSelection(0,right)) return false;
                // Some remote editors acknowledge setSelection but silently ignore it.
                CharSequence selected=ic.getSelectedText(0);
                if (selected!=null && before.text.contentEquals(selected) && ic.commitText("",1)) return true;
                ic.setSelection(before.reversed ? before.end() : before.start(),before.reversed ? before.start() : before.end());
                return false;
            } catch (RuntimeException | AbstractMethodError unsupported) { return false; }
            finally { if (batch) try { ic.endBatchEdit(); } catch (RuntimeException ignored) { } }
        }

        Undo confirmed(Snapshot after) {
            if (after==null || after.selected() || empty()) return null;
            // Native backspace can remove only part of a cluster (e.g. one
            // accent). Reconcile the actual span instead of guessing its size.
            int at=nativeKey && !before.selected() ? after.start()-before.offset : left;
            if (at<0 || at>=right || !before.sameEdges(after,at,right) || right-at>LIMIT) return null;
            if (all && (after.start()!=0 || !after.text.isEmpty())) return null;
            String removed=before.text.substring(at,right);
            return new Undo(after,removed,before.reversed ? before.end() : before.start(),
                    before.reversed ? before.start() : before.end());
        }
    }

    static Plan plan(InputConnection ic,int steps,boolean clear,boolean nativeKey) {
        Snapshot before=clear ? whole(ic) : local(ic);
        if (before==null) return null;
        if (clear) return new Plan(before,0,before.text.length(),false,true);
        int start=before.selected() ? before.from : TextEditing.move(before.text,before.from,-steps);
        // Never slice a cluster truncated by the edge of our bounded read.
        if (!before.selected() && start==0 && before.offset>0 && !nativeKey)
            start=TextEditing.move(before.text,0,1);
        if (start>before.from) start=before.from;
        return new Plan(before,start,before.to,nativeKey,false);
    }

    /** In a private or opaque editor the app owns selection and deletion.
     * Do not copy the selection, read context or fall back to a blind DEL. */
    static void clearWithoutReading(InputConnection ic) {
        try {
            if (ic.performContextMenuAction(android.R.id.selectAll)) ic.commitText("",1);
        } catch (RuntimeException | AbstractMethodError unsupported) { }
    }
}
