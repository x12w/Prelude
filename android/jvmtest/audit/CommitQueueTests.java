package com.shurufa.ime;

/** Ordering, cancellation and reentrancy without an editor, decoder or Android stub. */
public final class CommitQueueTests {
    private static int checks;

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    /** A text field that can be replaced, refuse text or throw. */
    private static final class Field implements CommitQueue.Host<String> {
        final StringBuilder log = new StringBuilder();
        final CommitQueue<String> queue = new CommitQueue<>(this);
        Object editor = new Object();
        boolean valid = true, accepts = true, throwOnOpen;
        int accepted, drained, idle, opened;
        Runnable onWrite, onDrained, onIdle;

        @Override public CommitQueue.Editor<String> open() {
            if (throwOnOpen) throw new IllegalStateException("open");
            opened++;
            final Object pinned = editor;
            final int batch = queue.batch();
            return new CommitQueue.Editor<String>() {
                @Override public boolean current() {
                    return valid && batch == queue.batch() && pinned == editor;
                }
                @Override public void write(CommitQueue.Text<String> t) {
                    if (!accepts) { log.append('!'); return; }
                    if (t.target != null) log.append('@').append(t.target).append(':');
                    if (t.replacing != null) log.append('<').append(t.replacing).append('>');
                    log.append(t.text);
                    if (onWrite != null) { Runnable r = onWrite; onWrite = null; r.run(); }
                    if (t.accepted != null && current()) t.accepted.run();
                }
                @Override public void drained() {
                    check(pinned == editor && queue.isEmpty(), "drained only on the live editor");
                    drained++;
                    if (onDrained != null) onDrained.run();
                }
            };
        }

        @Override public void idle() {
            check(!queue.delivering(), "idle is reported after the round");
            idle++;
            if (onIdle != null) onIdle.run();
        }

        void text(String s) { queue.text(s, null, null, this::learn); }
        void mark(String s) { queue.action(() -> log.append('[').append(s).append(']')); }
        boolean finish(CommitQueue.Slot slot, String s) { return slot.complete(s, null, this::learn); }
        void learn() { accepted++; }

        void is(String expected, String message) {
            check(log.toString().equals(expected), message + ": wanted " + expected + " got " + log);
        }
    }

    /** Every completion order of four conversions gives the typed order. */
    private static void completionOrder() {
        int[] order = new int[4];
        for (int code = 0; code < 256; code++) {
            int seen = 0;
            for (int i = 0, n = code; i < 4; i++, n /= 4) { order[i] = n % 4; seen |= 1 << order[i]; }
            if (seen != 15) continue;
            Field f = new Field();
            CommitQueue.Slot[] slots = new CommitQueue.Slot[4];
            for (int i = 0; i < 4; i++) {
                slots[i] = f.queue.reserve(null);
                f.text("," + i);
                f.mark("k" + i);
            }
            f.is("", "nothing passes the first conversion");
            boolean[] done = new boolean[4];
            for (int at : order) {
                check(f.finish(slots[at], "w" + at), "live slot");
                done[at] = true;
                StringBuilder expected = new StringBuilder();
                for (int i = 0; i < 4 && done[i]; i++)
                    expected.append('w').append(i).append(',').append(i).append("[k").append(i).append(']');
                f.is(expected.toString(), "prefix after " + at);
            }
            check(f.queue.isEmpty() && !f.queue.busy() && f.accepted == 8 && f.drained == 1, "all delivered once");
        }
    }

    private static void plain() {
        Field f = new Field();
        f.queue.text("。", "", "site", null);
        f.mark("enter");
        f.is("@site:<>。[enter]", "fields reach the host");
        check(f.drained == 2 && f.idle == 2, "one round each");
        CommitQueue.Slot slot = f.queue.reserve("tap");
        check("tap".equals(f.queue.nextTarget()) && f.queue.busy() && !f.queue.delivering(), "pending target");
        check(f.finish(slot, "x") && !f.finish(slot, "y"), "a slot completes once");
        check(f.queue.nextTarget() == null, "empty queue has no target");
        f.is("@site:<>。[enter]@tap:x", "target kept from the reservation");
        slot = f.queue.reserve(null);
        CommitQueue.Slot later = f.queue.reserve(null);
        check(f.finish(later, "b") && !f.finish(later, "c"), "a completed slot waiting in line stays fixed");
        f.finish(slot, "a");
        f.is("@site:<>。[enter]@tap:xab", "first value kept");
    }

    private static void cancelled() {
        Field f = new Field();
        CommitQueue.Slot old = f.queue.reserve(null), second = f.queue.reserve(null);
        f.text("。");
        f.mark("old");
        f.finish(second, "ready but behind");
        f.queue.clear();
        check(f.queue.isEmpty(), "cleared");
        int idle = f.idle;
        CommitQueue.Slot fresh = f.queue.reserve(null);
        check(!f.finish(old, "old") && !f.finish(second, "old"), "late callbacks are refused");
        check(f.idle == idle && f.accepted == 0, "a late callback starts no round and learns nothing");
        check(f.queue.busy(), "new queue still waits for its own conversion");
        f.text("!");
        f.finish(fresh, "new");
        f.is("new!", "only the new queue");
        check(!f.finish(old, "old"), "still dead after the new queue drained");
        check(f.accepted == 2, "new receipts only");
    }

    private static void editorChanged() {
        Field f = new Field();
        CommitQueue.Slot old = f.queue.reserve(null);
        f.valid = false;
        f.text("x");
        check(f.queue.isEmpty() && f.drained == 0 && f.idle == 1, "an invalid editor cancels even a waiting head");
        f.valid = true;
        check(!f.finish(old, "old"), "cancelled by the editor check");
        f.is("", "nothing written");

        // The application replaces the editor while an action is running.
        CommitQueue.Slot first = f.queue.reserve(null);
        f.queue.action(() -> f.editor = new Object());
        f.text("secret");
        CommitQueue.Slot last = f.queue.reserve(null);
        int drained = f.drained;
        f.finish(first, "a");
        f.is("a", "no text leaks into the next editor");
        check(f.queue.isEmpty() && f.accepted == 1 && f.drained == drained && !f.finish(last, "z"), "rest cancelled");
        f.text("b");
        f.is("ab", "the new editor works");
    }

    private static void reentrant() {
        Field f = new Field();
        CommitQueue.Slot slot = f.queue.reserve(null);
        int[] depth = {0};
        f.queue.action(() -> {
            check(++depth[0] == 1 && f.queue.delivering() && f.queue.busy(), "busy inside an action");
            f.text("c");
            f.mark("d");
            f.is("a", "no nested delivery");
            depth[0]--;
        });
        f.text("b");
        f.finish(slot, "a");
        f.is("abc[d]", "additions follow what was already queued");
        check(f.idle == 3 && f.drained == 1, "one outer round delivers everything");

        // A conversion finishing inside a receipt, and one reserved there.
        Field g = new Field();
        CommitQueue.Slot inner = g.queue.reserve(null), next = g.queue.reserve(null);
        CommitQueue.Slot[] added = new CommitQueue.Slot[1];
        inner.complete("1", null, () -> {
            added[0] = g.queue.reserve(null);
            check(g.finish(next, "2"), "completed during delivery");
            g.is("1", "waits for the current entry");
        });
        g.is("12", "picked up by the same round");
        check(!g.queue.isEmpty() && g.drained == 0, "new reservation pending");
        g.finish(added[0], "3");
        g.is("123", "reservation from a receipt");

        // Clearing from inside an action stops the round.
        Field h = new Field();
        CommitQueue.Slot head = h.queue.reserve(null);
        h.queue.action(h.queue::clear);
        h.text("x");
        CommitQueue.Slot tail = h.queue.reserve(null);
        h.finish(head, "a");
        h.is("a", "cleared from inside");
        check(h.queue.isEmpty() && !h.finish(tail, "z"), "tail cancelled");

        Field i = new Field();
        i.onIdle = () -> { i.onIdle = null; i.text("2"); };
        i.text("1");
        i.is("12", "idle may start another round");
    }

    /** clear() separates batches even when it runs inside a delivery. */
    private static void newBatch() {
        for (boolean inWrite : new boolean[]{true, false}) {
            Field f = new Field();
            CommitQueue.Slot head = f.queue.reserve(null);
            Runnable change = () -> {
                f.queue.clear();
                f.editor = new Object();
                f.log.append('|');
                f.text("new");
                f.mark("key");
                f.is("a|", "no nested delivery after clear");
            };
            if (inWrite) f.onWrite = change; else f.queue.action(change);
            f.text("old");
            CommitQueue.Slot dead = f.queue.reserve(null);
            int opened = f.opened, idle = f.idle, accepted = inWrite ? 1 : 2;
            check(!f.finish(head, "a"), "the caller learns that its batch has ended");
            f.is("a|new[key]", "new entries reach the new editor in the same call");
            check(f.opened == opened + 2 && f.idle == idle + 1 && f.drained == 1, "one more editor, one idle");
            check(f.accepted == accepted, "a write cancelled on its way has no receipt");
            check(!f.finish(dead, "z") && !f.queue.busy(), "old slots stay dead");
        }

        // Explicit clear in the same field also cancels the receipt.
        Field f = new Field();
        f.onWrite = f.queue::clear;
        f.text("a");
        check(f.accepted == 0 && f.drained == 0 && f.opened == 1 && f.idle == 1, "nothing left to open an editor for");
        f.onWrite = () -> f.text("c");
        f.text("b");
        f.is("abc", "an unrelated addition");
        check(f.accepted == 2, "keeps both receipts");

        // The new batch begins with a conversion that is still running.
        CommitQueue.Slot[] fresh = new CommitQueue.Slot[1];
        int opened = f.opened, drained = f.drained;
        f.queue.action(() -> {
            f.queue.clear();
            f.editor = new Object();
            fresh[0] = f.queue.reserve(null);
            f.text("e");
        });
        check(f.opened == opened + 1 && f.drained == drained && f.queue.busy(), "the new batch waits");
        check(f.finish(fresh[0], "d"), "its slot is alive");
        f.is("abcde", "order kept in the new batch");

        // Without clear() the change of editor still drops what follows it,
        // and the last entry leaves nothing to finish in the old editor.
        int accepted = f.accepted;
        drained = f.drained;
        f.onWrite = () -> { f.editor = new Object(); f.text("secret"); };
        f.text("f");
        f.is("abcdef", "not moved to an unannounced editor");
        check(f.queue.isEmpty() && f.accepted == accepted && f.drained == drained, "no receipt and no drained");
        f.queue.action(() -> f.editor = new Object());
        check(f.drained == drained, "the last action replaced the editor");

        // A failing entry of a new batch leaves the rest for the next call.
        f.onWrite = () -> {
            f.queue.clear();
            f.text("g");
            throw new IllegalStateException("write");
        };
        try { f.text("?"); throw new AssertionError("lost"); }
        catch (IllegalStateException expected) { check(!f.queue.isEmpty() && !f.queue.delivering(), "new batch kept"); }
        f.text("h");
        f.is("abcdef?gh", "delivered later without repeating the failed entry");
    }

    /** Entries added while finishing leave before the call returns. */
    private static void addedWhenDrained() {
        Field f = new Field();
        f.onDrained = () -> {
            f.onDrained = null;
            f.text("b");
            f.mark("c");
            f.is("a", "no nested delivery while finishing");
        };
        f.text("a");
        f.is("ab[c]", "delivered without another key");
        check(f.drained == 2 && f.idle == 1 && f.opened == 1 && f.accepted == 2, "same round, one idle");

        CommitQueue.Slot[] slot = new CommitQueue.Slot[1];
        f.onDrained = () -> {
            f.onDrained = null;
            f.text("e");
            slot[0] = f.queue.reserve(null);
            f.text("g");
        };
        f.text("d");
        f.is("ab[c]de", "stops at the running conversion");
        check(f.drained == 3 && f.idle == 2 && f.queue.busy(), "waits without spinning");
        f.finish(slot[0], "f");
        f.is("ab[c]defg", "continues when it is ready");
        check(f.drained == 4 && f.idle == 3, "finished once more");

        f.onDrained = () -> {
            f.onDrained = null;
            f.queue.clear();
            f.editor = new Object();
            f.text("i");
        };
        int opened = f.opened;
        f.text("h");
        f.is("ab[c]defghi", "a new batch from drained");
        check(f.opened == opened + 2 && f.idle == 4, "with its own editor");

        f.onDrained = () -> { f.onDrained = null; f.editor = new Object(); f.text("secret"); };
        f.text("j");
        f.is("ab[c]defghij", "not written after an unannounced change");
        check(f.queue.isEmpty(), "dropped");
    }

    private static void failures() {
        Field f = new Field();
        CommitQueue.Slot slot = f.queue.reserve(null);
        f.queue.action(() -> { throw new IllegalStateException("action"); });
        f.text("b");
        try { f.finish(slot, "a"); throw new AssertionError("exception lost"); }
        catch (IllegalStateException expected) { check("action".equals(expected.getMessage()), "original exception"); }
        check(!f.queue.delivering() && !f.queue.isEmpty() && f.idle == 3 && f.drained == 0, "round closed, rest kept");
        f.text("c");
        f.is("abc", "the failed entry is not repeated and the rest keeps its order");

        try { f.queue.text("d", null, null, () -> { throw new IllegalStateException("receipt"); }); throw new AssertionError("lost"); }
        catch (IllegalStateException expected) { check("receipt".equals(expected.getMessage()), "receipt exception"); }
        f.text("e");
        f.is("abcde", "usable after a failing receipt");

        f.throwOnOpen = true;
        try { f.text("f"); throw new AssertionError("lost"); }
        catch (IllegalStateException expected) { check("open".equals(expected.getMessage()), "open exception"); }
        f.throwOnOpen = false;
        f.mark("g");
        f.is("abcdef[g]", "usable after the editor lookup failed");

        f.onDrained = () -> { f.onDrained = null; throw new IllegalStateException("drained"); };
        try { f.text("h"); throw new AssertionError("lost"); }
        catch (IllegalStateException expected) { check(!f.queue.busy(), "closed after drained failed"); }

        int learned = f.accepted;
        f.accepts = false;
        f.text("refused");
        f.mark("next");
        f.accepts = true;
        f.is("abcdef[g]h![next]", "a refused write does not hold up the next entry");
        check(f.accepted == learned, "a refused write is not learned");
        try { f.queue.action(null); throw new AssertionError("null action accepted"); }
        catch (NullPointerException expected) { check(f.queue.isEmpty(), "no stuck entry"); }
    }

    public static void main(String[] args) {
        completionOrder();
        plain();
        cancelled();
        editorChanged();
        reentrant();
        newBatch();
        addedWhenDrained();
        failures();
        System.out.println("PASS " + checks + " commit queue checks");
    }
}
