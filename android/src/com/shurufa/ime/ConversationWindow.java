package com.shurufa.ime;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Short-lived, per-editor evidence. No clipboard, editor text, disk state or wall clock. */
final class ConversationWindow {
    static final String PREF="dialogue_minutes";
    private static final int LIMIT=48;
    private static final long MINUTE=60_000_000_000L;
    private final ArrayDeque<Pick> picks=new ArrayDeque<>();
    private long span;
    private volatile int generation;

    private static final class Pick {
        final long at;
        final String previous, word;
        final boolean opening;
        boolean linked=true;
        final Object owner;
        Pick(long at, String previous, String word, boolean opening, Object owner) {
            this.at=at; this.previous=previous; this.word=word; this.opening=opening; this.owner=owner;
        }
    }

    static final class Evidence {
        static final Evidence EMPTY=new Evidence();
        private final HashMap<String,Double> terms=new HashMap<>();
        private final HashMap<String,Double> links=new HashMap<>();

        double gain(String word, boolean unresolved) {
            Double weight=terms.get(word);
            if (weight==null || unresolved) return 0;
            return Math.min(1.35,.85*weight);
        }

        void suggest(Map<String,Double> hints) {
            for (Map.Entry<String,Double> link : links.entrySet())
                PredictionModel.boost(hints,link.getKey(),Math.min(.38,link.getValue()));
        }

        private void add(HashMap<String,Double> map, String word, double weight) {
            Double sum=map.get(word);
            map.put(word,(sum==null ? 0 : sum)+weight);
        }
    }

    synchronized void configure(int minutes) {
        long duration=minutes==1 || minutes==5 || minutes==15 || minutes==30 || minutes==60 ? minutes*MINUTE : 0;
        if (span!=duration) {
            clear();
            span=duration;
        }
    }

    synchronized void clear() { picks.clear(); generation++; }
    int generation() { return generation; }

    synchronized void undo(Object owner) {
        if (owner==null) return;
        java.util.Iterator<Pick> it=picks.iterator();
        while (it.hasNext()) if (it.next().owner==owner) it.remove();
    }

    synchronized void link(Object owner,boolean present) {
        if (owner==null) return;
        for (Pick pick:picks) if (pick.owner==owner) { pick.linked=present; return; }
    }

    synchronized void forget(String word) {
        java.util.Iterator<Pick> it=picks.iterator();
        while (it.hasNext()) {
            Pick pick=it.next();
            if (pick.word.equals(word) || word.equals(pick.previous)) it.remove();
        }
    }

    private void expire(long now) {
        while (!picks.isEmpty()) {
            long age=now-picks.getFirst().at;
            if (age>=0 && age<span) break;
            picks.removeFirst();
        }
    }

    private static boolean eligible(String word) {
        if (word==null || word.isEmpty() || word.length()>10 || ReviewHistory.sensitive(word)) return false;
        for (int i=0; i<word.length(); i++)
            if (word.charAt(i)<'一' || word.charAt(i)>'鿿') return false;
        return true;
    }

    synchronized Object record(int ticket, String text, List<String> selected, String prev, boolean opening, long now) {
        if (ticket!=generation || span==0 || selected.isEmpty() || text==null || text.length()>64
                || ReviewHistory.sensitive(text)) return null;
        expire(now);
        Object owner=new Object();
        // Only connect to a still-live pick. Merely moving the cursor over text
        // matching a previous word must never import that text into this buffer.
        if (opening || picks.isEmpty() || !picks.getLast().word.equals(prev)) prev=null;
        for (String word : selected) {
            if (eligible(word)) {
                if (picks.size()==LIMIT) picks.removeFirst();
                picks.addLast(new Pick(now,prev,word,opening,owner));
                prev=word;
            } else prev=null;
            opening=false;
        }
        return owner;
    }

    synchronized Evidence read(String previous, boolean opening, long now) {
        expire(now);
        if (picks.isEmpty()) return Evidence.EMPTY;
        Evidence out=new Evidence();
        for (Pick p : picks) {
            // Continuous decay to zero at the chosen boundary.
            double remaining=1.0-(double)(now-p.at)/span;
            double weight=remaining*remaining;
            boolean link=p.linked && !opening && previous!=null && previous.equals(p.previous);
            if (p.word.length()>1) {
                out.add(out.terms,p.word,weight);
                if (opening && p.opening) out.add(out.links,p.word,.09*weight);
            }
            if (link) out.add(out.links,p.word,.22*weight);
        }
        return out;
    }
}
