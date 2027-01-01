package com.shurufa.ime;

import java.util.ArrayDeque;

/**
 * Ordered output of one input service: converted text, literal text and key
 * actions reach the editor in the order they were typed, even when an earlier
 * conversion finishes last. Main thread only, without locks or threads.
 *
 * The queue decides when an entry may leave. The host decides whether the
 * editor is still the right one, how to write, and what a write means. T is
 * the host's own insertion target and is never interpreted here.
 */
final class CommitQueue<T> {
    interface Host<T> {
        /** Pins the current editor for one round. Called again in the same
         * delivery only if clear() ended the round and new entries are ready. */
        Editor<T> open();
        /** Last step of every delivery, also after a cancellation or an exception. */
        void idle();
    }

    interface Editor<T> {
        /** Checked before every entry and before drained(). False cancels
         * everything still queued. */
        boolean current();
        void write(Text<T> text);
        /** Nothing left to deliver or wait for. Entries added here are still
         * delivered by this round, which then reports drained() again. */
        void drained();
    }

    /** A conversion that has reserved its place. Usable once: completing it
     * again, or after clear(), changes nothing and returns false. Also false
     * if the queue was cleared while this call was delivering. */
    interface Slot {
        boolean complete(String text, String replacing, Runnable accepted);
    }

    static final class Text<T> {
        final String text, replacing;
        final T target;
        /** Run by the host only if the editor took the text and batch() has
         * not changed since. May be null. */
        final Runnable accepted;

        private Text(String text, String replacing, T target, Runnable accepted) {
            this.text = text;
            this.replacing = replacing;
            this.target = target;
            this.accepted = accepted;
        }
    }

    /** Waiting until it has either a text or an action. */
    private final class Entry implements Slot {
        final T target;
        final Runnable action;
        Text<T> text;
        boolean cancelled;

        Entry(T target, Runnable action) {
            this.target = target;
            this.action = action;
        }

        boolean ready() { return action != null || text != null; }

        @Override public boolean complete(String value, String replacing, Runnable accepted) {
            if (cancelled || ready()) return false;
            text = new Text<>(value, replacing, target, accepted);
            int started = batch;
            deliver();
            return started == batch;
        }
    }

    private final Host<T> host;
    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private boolean delivering;
    private int batch;

    CommitQueue(Host<T> host) { this.host = host; }

    /** Keeps a place for text that is still being converted. */
    Slot reserve(T target) {
        Entry entry = new Entry(target, null);
        entries.add(entry);
        return entry;
    }

    void text(String text, String replacing, T target, Runnable accepted) {
        reserve(target).complete(text, replacing, accepted);
    }

    void action(Runnable action) {
        if (action == null) throw new NullPointerException("action");
        entries.add(new Entry(null, action));
        deliver();
    }

    /** Nothing queued. The entry being delivered no longer counts. */
    boolean isEmpty() { return entries.isEmpty(); }

    boolean delivering() { return delivering; }

    /** Queued or being delivered right now. */
    boolean busy() { return delivering || !entries.isEmpty(); }

    /** Changes with every clear(). The host compares it after a write to
     * find out whether the entry was cancelled while the editor took it. */
    int batch() { return batch; }

    /** Target of the next entry, or null if there is none. */
    T nextTarget() {
        Entry next = entries.peekFirst();
        return next == null ? null : next.target;
    }

    /** Cancels everything queued. Conversions still running keep a dead slot. */
    void clear() {
        batch++;
        for (Entry entry : entries) entry.cancelled = true;
        entries.clear();
    }

    private boolean ready() {
        Entry next = entries.peekFirst();
        return next != null && next.ready();
    }

    private void deliver() {
        // Entries added by a write or an action are picked up by the outer call.
        if (delivering) return;
        delivering = true;
        try {
            do round(); while (ready());
        } finally {
            delivering = false;
            host.idle();
        }
    }

    /** One editor and one batch. Ends at a waiting entry, when nothing is
     * left, or as soon as clear() has started another batch. */
    private void round() {
        int started = batch;
        Editor<T> editor = host.open();
        while (started == batch) {
            // Also checked when the first entry is still waiting.
            if (!editor.current()) { clear(); return; }
            if (ready()) {
                // Removed first, so an exception never delivers it twice.
                Entry next = entries.pollFirst();
                if (next.action != null) next.action.run();
                else editor.write(next.text);
            } else {
                if (entries.isEmpty()) editor.drained();
                if (!ready()) return;
            }
        }
    }
}
