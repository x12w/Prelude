package com.shurufa.ime;

import android.view.inputmethod.InputConnection;
import java.util.function.BooleanSupplier;

/** A tap is reported after the application has already moved the caret.
 * Never commit a pending word to that new caret by accident. Positions are
 * absolute UTF-16 offsets, as used by InputConnection.
 *
 * Any call to the editor can close it before returning. Edits take a check
 * named live. Once it is false nothing is read, written or put back, and only
 * an open batch is still ended. */
final class EditorRelocation {
    static final int EDGE=48;

    /** Store offsets and a short fingerprint, excluding the IME's own
     * composing span. No copy of the surrounding field survives a call. */
    static final class Origin {
        final int start;
        private final EditorDeletion.Guard edges;

        private Origin(EditorDeletion.Snapshot s,int start,int length) {
            this.start=start;
            edges=new EditorDeletion.Guard(outside(s,start,length));
        }

        static Origin read(InputConnection ic,String composing) {
            EditorDeletion.Snapshot s=EditorDeletion.read(ic,EDGE+composing.length());
            if (s==null || !s.endsWith(composing)) return null;
            return new Origin(s,s.start()-composing.length(),composing.length());
        }

        /** Before a literal keystroke, the host selection is the range
         * that commitText is about to replace. */
        static Origin beforeTyping(InputConnection ic) {
            EditorDeletion.Snapshot s=EditorDeletion.read(ic,EDGE);
            return s==null ? null : new Origin(s,s.start(),s.to-s.from);
        }

        private static EditorDeletion.Snapshot outside(EditorDeletion.Snapshot s,int start,int length) {
            int first=start-s.offset,last=first+length;
            if (first<0 || length<0 || last>s.text.length()) return null;
            int left=Math.max(0,first-EDGE);
            String text=s.text.substring(left,first)+s.text.substring(last,Math.min(s.text.length(),last+EDGE));
            return new EditorDeletion.Snapshot(text,s.offset+left,first-left,first-left);
        }

        boolean matches(EditorDeletion.Snapshot s,String span) {
            return s!=null && s.contains(start,span) && edges.matches(outside(s,start,span.length()));
        }

        /** setComposingText always puts the editor cursor outside the word.
         * After a tap within the word, publish both the edited word and its
         * inner caret in a single batch. Never use a filtered length as an
         * absolute offset in a different word. */
        boolean editInside(InputConnection ic,String span,int caret,BooleanSupplier live) {
            boolean batch=false;
            try {
                batch=ic.beginBatchEdit();
                if (!live.getAsBoolean()) return false;
                if (!ic.setComposingText(span,1) || !live.getAsBoolean()) return false;
                EditorDeletion.Snapshot s=EditorDeletion.read(ic,EDGE+span.length());
                if (!live.getAsBoolean() || !matches(s,span) || s.selected() || s.start()!=start+span.length()) return false;
                return ic.setSelection(start+caret,start+caret);
            } catch (RuntimeException | AbstractMethodError unsupported) { return false; }
            finally {
                if (batch) try { ic.endBatchEdit(); } catch (RuntimeException | AbstractMethodError ignored) { }
            }
        }
    }

    final Origin origin;
    final String span;
    final int tap;
    private final EditorDeletion.Guard destination;

    private EditorRelocation(Origin origin,String span,int tap,EditorDeletion.Snapshot s) {
        this.origin=origin; this.span=span; this.tap=tap;
        destination=new EditorDeletion.Guard(s);
    }

    private static EditorDeletion.Snapshot around(InputConnection ic,Origin origin,String span,int tap) {
        int distance=tap-origin.start;
        if (tap<0 || Math.abs(distance)>EditorDeletion.LIMIT) return null;
        return EditorDeletion.read(ic,EDGE+Math.max(0,distance),EDGE+Math.max(0,span.length()-distance));
    }

    static EditorRelocation at(InputConnection ic,Origin origin,String span,int tap) {
        if (origin==null) return null;
        EditorDeletion.Snapshot s=around(ic,origin,span,tap);
        if (s==null || s.selected() || s.start()!=tap || !origin.matches(s,span)) return null;
        return new EditorRelocation(origin,span,tap,s);
    }

    int end() { return origin.start+span.length(); }

    boolean unchanged(InputConnection ic) {
        EditorDeletion.Snapshot s=around(ic,origin,span,tap);
        return destination.matches(s) && origin.matches(s,span);
    }

    private void rollback(InputConnection ic,BooleanSupplier live) {
        int start=origin.start;
        if (!ic.setSelection(start,start) || !live.getAsBoolean()) return;
        EditorDeletion.Snapshot s=EditorDeletion.read(ic,EDGE);
        if (live.getAsBoolean() && s!=null && !s.selected() && s.start()==start && origin.matches(s,"")
                && ic.commitText(span,1) && live.getAsBoolean()) ic.setSelection(tap,tap);
    }

    /** When keeping a mirrored word, its previous range has already been
     * removed. Restore it if the new location refuses the composition, but
     * never insert a second copy after an ambiguous or filtered write. */
    private boolean resume(InputConnection ic,int target,BooleanSupplier live) {
        EditorDeletion.Snapshot position=EditorDeletion.read(ic,EDGE);
        if (!live.getAsBoolean()) return false;
        if (position==null || position.selected() || position.start()!=target) {
            rollback(ic,live);
            return false;
        }
        try { ic.setComposingText(span,1); }
        catch (RuntimeException | AbstractMethodError unsupported) {
            // Verify the result even on failure. Some bridges throw after
            // forwarding the operation to the editor.
        }
        if (!live.getAsBoolean()) return false;
        EditorDeletion.Snapshot check=EditorDeletion.read(ic,EDGE+span.length());
        if (!live.getAsBoolean()) return false;
        if (position.replaced(check,position.from,position.to,span)) return true;
        if (new EditorDeletion.Guard(position).matches(check)) rollback(ic,live);
        return false;
    }

    /** Recheck both ends at delivery. An asynchronous prediction can arrive
     * after another tap, a host-side edit or the sending of a message. Always
     * false if the editor was left on the way, whatever it has taken. */
    boolean apply(InputConnection ic,String word,boolean keep,CommitTrail trail,BooleanSupplier live,Runnable accepted) {
        if (!unchanged(ic) || !live.getAsBoolean()) return false;
        int start=origin.start;
        boolean batch=false, parked=false;
        try {
            batch=ic.beginBatchEdit();
            if (!live.getAsBoolean()) return false;
            if (!span.isEmpty()) {
                ic.finishComposingText();
                if (!live.getAsBoolean()) return false;
            }
            if (!ic.setSelection(start,end()) || !live.getAsBoolean()) return false;
            parked=true;
            // Some rich editors report success but ignore the requested range.
            EditorDeletion.Snapshot selected=EditorDeletion.read(ic,EDGE);
            if (!live.getAsBoolean() || selected==null || selected.start()!=start || selected.end()!=end()
                    || !origin.matches(selected,span)) return false;
            if (!ic.commitText(word,1) || !live.getAsBoolean()) return false;
            EditorDeletion.Snapshot after=EditorDeletion.read(ic,EDGE+word.length());
            if (!live.getAsBoolean() || after==null || after.selected() || after.start()<start) return false;
            int inserted=after.start()-start;
            if (inserted>word.length() || !origin.matches(after,word.substring(0,inserted))) return false;
            // Filters and length limits may shorten the commit. Never count
            // rejected letters as learned, or offset the caret by their length.
            parked=false;
            if (inserted>0 && !trail.empty()) {
                // Pending spans aren't accepted text yet. Shift receipts as
                // if the final word was inserted at the old composition site.
                trail.replace(Origin.outside(selected,start,span.length()),after,word.substring(0,inserted));
            }
            if (inserted==word.length() && accepted!=null) {
                accepted.run();
                if (!live.getAsBoolean()) return false;
            }
            int target=CompositionExit.target(tap,start,end(),inserted);
            if (target>start && target<start+inserted) {
                int at=target-start;
                // An alternate spelling may be replaced by a joined glyph.
                target=start+TextEditing.move(word,TextEditing.move(word,at,-1),1);
            }
            if (target!=after.start()) {
                boolean moved=ic.setSelection(target,target);
                if (!live.getAsBoolean()) return false;
                if (!moved) {
                    if (keep) rollback(ic,live);
                    return false;
                }
            }
            return keep ? resume(ic,target,live) : inserted==word.length();
        } catch (RuntimeException | AbstractMethodError unsupported) { return false; }
        finally {
            if (parked && live.getAsBoolean()) try { ic.setSelection(tap,tap); } catch (RuntimeException | AbstractMethodError ignored) { }
            if (batch) try { ic.endBatchEdit(); } catch (RuntimeException | AbstractMethodError ignored) { }
        }
    }
}
