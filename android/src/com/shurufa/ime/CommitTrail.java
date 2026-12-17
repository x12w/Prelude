package com.shurufa.ime;

import java.util.ArrayList;
import java.util.IdentityHashMap;

/** Main-thread index of learnable commits produced by this keyboard. Entries
 * are anchored to editor positions, not to matching strings in global history. */
final class CommitTrail {
    interface Revision {
        void retain(String text);
        void followedBy(Revision next);
    }
    private static final int LIMIT=128;
    private static final class Entry {
        final int at;
        final String text;
        final Revision change;
        Entry(int at,String text,Revision change) { this.at=at; this.text=text; this.change=change; }
        int end() { return at+text.length(); }
        String without(int start,int end) {
            return text.substring(0,Math.max(0,start-at))+text.substring(Math.min(text.length(),end-at));
        }
    }

    private ArrayList<Entry> entries=new ArrayList<>();
    void clear() { entries=new ArrayList<>(); }
    boolean empty() { return entries.isEmpty(); }

    // A send button can empty a chat editor without closing the keyboard.
    // Retire those offsets without undoing the message the user just sent.
    void reconcile(EditorDeletion.Snapshot now) {
        if (now==null) return;
        int limit=now.offset+now.text.length();
        for (int i=entries.size()-1;i>=0;i--) {
            Entry entry=entries.get(i);
            if (entry.at>=now.offset && entry.end()<=limit && !now.contains(entry.at,entry.text)
                    || entry.end()>limit && now.text.length()==now.to) entries.remove(i);
        }
    }

    boolean add(EditorDeletion.Snapshot after,String word,String committed,Revision change) {
        if (after==null || word.isEmpty() || !committed.startsWith(word) || !after.endsWith(committed)) return false;
        int start=after.start()-committed.length();
        // An InputFilter may report success without inserting another copy.
        // A verified overwrite has already retired its previous entry.
        for (Entry old:entries) if (old.at==start && old.text.equals(word)) return false;
        // A new insertion can make a previously observed offset ambiguous.
        // Never match an old occurrence to a new identical suffix.
        for (int i=entries.size()-1;i>=0;i--) {
            Entry old=entries.get(i);
            if (old.end()>start && (old.at<after.start() || !after.contains(old.at,old.text))) entries.remove(i);
            else if ((old.end()==start || old.end()==start-1 && after.contains(start-1," "))
                    && after.contains(old.at,old.text)) old.change.followedBy(change);
        }
        if (entries.size()==LIMIT) entries.remove(0);
        entries.add(new Entry(start,word,change));
        return true;
    }

    /** Only a verified edit can create a rollback. Dropping the rollback
     * never delays the actual removal of the affected training records. */
    final class Patch {
        // A long press needs only its initial offsets and a set of affected
        // commits, regardless of how many native backspaces were delivered.
        private final ArrayList<Entry> prior=entries;
        private final IdentityHashMap<Revision,Boolean> touched=new IdentityHashMap<>();
        void restore() {
            for (Entry old:prior) if (touched.containsKey(old.change)) old.change.retain(old.text);
            entries=prior;
        }
    }

    Patch removed(EditorDeletion.Snapshot before,EditorDeletion.Undo deleted,Patch previous) {
        return edit(before,deleted.guard.position,deleted.removed.length(),0,previous);
    }

    void replace(EditorDeletion.Snapshot before,EditorDeletion.Snapshot after,String inserted) {
        if (!before.replaced(after,before.from,before.to,inserted)) { reconcile(after); return; }
        edit(before,before.start(),before.to-before.from,inserted.length(),null);
    }

    private Patch edit(EditorDeletion.Snapshot before,int start,int length,int added,Patch previous) {
        if (entries.isEmpty()) return previous;
        int end=start+length;
        boolean affected=false;
        for (Entry entry:entries) if (entry.end()>start) { affected=true; break; }
        if (!affected) return previous;
        Patch patch=previous!=null ? previous : new Patch();
        ArrayList<Entry> prior=entries, touched=new ArrayList<>();
        entries=new ArrayList<>();
        for (Entry old:prior) {
            if (old.end()<=start) { entries.add(old); continue; }
            if (old.at>=end) {
                entries.add(new Entry(old.at-length+added,old.text,old.change));
                continue;
            }
            if (!before.contains(old.at,old.text)) continue;
            String kept=old.without(start,end);
            touched.add(old);
            patch.touched.put(old.change,Boolean.TRUE);
            if (added>0 && old.at<start && old.end()>end) continue;
            if (!kept.isEmpty()) entries.add(new Entry(old.at<start ? old.at : start+added,kept,old.change));
        }
        // Reverse commit order is important for neighbouring rows, decayed
        // choices and aggregate key receipts. Restore runs in forward order.
        for (int i=touched.size()-1;i>=0;i--) {
            Entry old=touched.get(i);
            // Do not join unrelated fragments into a phantom learned word
            // when the replacement is in the middle of an old choice.
            old.change.retain(added>0 && old.at<start && old.end()>end ? "" : old.without(start,end));
        }
        return patch;
    }
}
