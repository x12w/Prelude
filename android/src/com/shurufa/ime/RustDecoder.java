package com.shurufa.ime;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.PhantomReference;
import java.lang.ref.ReferenceQueue;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** JNI adapter. Selection is process-wide, data and lifetime are per snapshot.
 * A corrupt file must fail on its selected backend, never trigger a retry
 * with a different parser. Host tools opt in explicitly with -Dprelude.decoder=rust. */
final class RustDecoder extends ExactWords {
    static boolean loadLibrary() {
        String mode = System.getProperty("prelude.decoder", "auto");
        if ("java".equals(mode)) return false;
        boolean required = "rust".equals(mode);
        if (!required && !"auto".equals(mode)) throw new IllegalArgumentException("prelude.decoder");
        if (!required && !"Dalvik".equals(System.getProperty("java.vm.name"))) return false;
        try {
            System.loadLibrary("prelude_decoder");
        } catch (UnsatisfiedLinkError absent) {
            if (required) throw absent;
            return false;
        }
        if (version() != 4) throw new LinkageError("Incompatible decoder");
        return true;
    }

    private static native int version();
    private static native long open(byte[] file);
    private static native void release(long token);
    private native char[] find(long token, int kind, String code, boolean nine, int arg,
                               String prefix, byte[] widths);
    private native char[] join(long token, String code, boolean nine, long starts,
                               String head, String suppressed);
    private native char[] rank(long token, int[] ids, String text, boolean initials, boolean shortDigits);
    private native char[] splice(long token, String head, String code, long starts, byte[] edges, Scorer model);
    private native boolean prefer(long token, int[] ids, String head, int keys, boolean nine, boolean aligned,
                                  double perChar, boolean assembled, boolean compound, boolean allowSpecialist);
    private native int initial(long token, int first, int second, String text, int keys, int mode,
                               double cost, boolean corrected, boolean onPage);
    private native int reply(String text, String other);
    private native boolean classify(long token, int kind, String first, String second);

    private static native int path(String code, String reading, int from, boolean nine,
                                    boolean tail, boolean prefix, int[] ends);
    private static native char[] abbreviations(String code, String readings);
    private static native boolean check(String text, boolean phrase);
    private static native double decay(double count, long age, double half);
    private static native double gain(double lm, double half, double u, double nu, double wu,
                                      double b, double nb, double wb, double s, double ns, double ws,
                                      double cap, boolean ambiguousDigit, boolean unresolvedTail);
    private static native char[] examples(String text, String reading, long approvedAt,
                                          String preceding, long previousAt, long trainedAt);

    static final class Spelling extends SpellingMatcher {
        @Override int align(String code, String[] syllables, boolean tail, boolean nine,
                            int[] ends, int from, boolean prefix) {
            if (code.length() > MAX_KEYS || syllables.length - from > MAX_KEYS)
                return JavaSpelling.INSTANCE.align(code, syllables, tail, nine, ends, from, prefix);
            return RustDecoder.path(code, String.join(" ", syllables), from, nine, tail, prefix, ends);
        }

        @Override char[] abbreviations(String code, String[][] readings, int count) {
            if (code.length() > MAX_KEYS) return super.abbreviations(code, readings, count);
            // The dictionary and pinyinOf provide validated ASCII syllables.
            // One JNI transition per batch, even for a broad mixed spelling.
            StringBuilder batch = new StringBuilder();
            for (int i = 0; i < count; i++) {
                String[] parts = readings[i];
                if (i != 0) batch.append('\n');
                if (parts == null || parts.length > code.length() || code.length() > 7 * parts.length) continue;
                for (int j = 0; j < parts.length; j++) {
                    if (j != 0) batch.append(' ');
                    batch.append(parts[j]);
                }
            }
            if (count == 0 || batch.length() < count) return new char[count];
            return RustDecoder.abbreviations(code, batch.toString());
        }
    }

    static final class Learning extends LearningPolicy {
        @Override boolean blocked(String text) { return check(text, false); }
        @Override boolean allowedPhrase(String text) { return check(text, true); }
        @Override double decay(double count, long age, double half) {
            return RustDecoder.decay(count, age, half);
        }

        @Override double gain(Evidence p, double lm, double half, double word, double pair, double scene,
                              double cap, boolean digit, boolean tail) {
            return RustDecoder.gain(lm, half, p.word, p.wordTotal, word, p.pair, p.pairTotal, pair,
                    p.scene, p.sceneTotal, scene, cap, digit, tail);
        }

        @Override void examples(String text, String reading, long approvedAt, String previous,
                                long previousAt, long now, Samples out) {
            char[] events = RustDecoder.examples(text, reading, approvedAt, previous, previousAt, now);
            if (events == null) return;
            for (int at = 0; at < events.length;) {
                int kind = events[at++], count = events[at++], n = events[at++], m = events[at++];
                String left = new String(events, at, n), right = new String(events, at + n, m);
                at += n + m;
                if (kind == 0) out.phrase(left, right, count);
                else out.next(left, right, count);
            }
        }
    }

    // LocalPrediction shares the same immutable index between the preview,
    // keyboard and in-flight decodes. An engine swap cannot close it eagerly.
    // API 26 has no portable Cleaner. One process-wide queue owns the tokens
    // until the last Java reference is gone. Instance JNI calls retain 'this'.
    private static final class Ticket extends PhantomReference<RustDecoder> {
        private static final ReferenceQueue<RustDecoder> QUEUE = new ReferenceQueue<>();
        private static final Set<Ticket> LIVE = Collections.synchronizedSet(new HashSet<Ticket>());
        final long token;

        static {
            Thread reaper = new Thread(new Runnable() {
                @Override public void run() {
                    while (true) {
                        try {
                            Ticket ticket = (Ticket)QUEUE.remove();
                            LIVE.remove(ticket);
                            release(ticket.token);
                            ticket.clear();
                        } catch (InterruptedException ignored) {
                            // No pending lookup or application task to cancel.
                        }
                    }
                }
            }, "Prelude index cleanup");
            reaper.setDaemon(true);
            reaper.start();
        }

        Ticket(RustDecoder owner, long id) {
            super(owner, QUEUE);
            token = id;
            LIVE.add(this);
        }
    }

    private final long token;

    RustDecoder(InputStream source) throws IOException { this(read(source)); }

    private static byte[] read(InputStream source) throws IOException {
        DataInputStream input = new DataInputStream(source);
        int magic = input.readInt(), length = input.readInt();
        if (length < 4 || length > PredictionSpec.EXACT.limit - 12
                || magic != 0x50585431 && magic != 0x50585432) throw new IOException("Invalid PXT header");
        byte[] file = new byte[length + 12];
        ByteBuffer.wrap(file).putInt(magic).putInt(length);
        input.readFully(file, 8, file.length - 8);
        if (input.read() != -1) throw new IOException("Extra PXT bytes");
        return file;
    }

    RustDecoder(byte[] file) throws IOException {
        token = open(file);
        if (token == 0) throw new IOException("Invalid PXT index");
        try {
            new Ticket(this, token);
        } catch (RuntimeException | Error error) {
            release(token);
            throw error;
        }
    }

    // See android/decoder/src/words.rs::pack. One JNI call and one primitive
    // buffer per result list, even for the long nine-key openings.
    private static List<Hit> unpack(char[] data) {
        if (data == null) return Collections.emptyList();
        List<Hit> hits = new ArrayList<>();
        for (int at = 0; at < data.length;) {
            int n = data[at++], m = data[at++], weight = data[at++], tag = data[at++];
            int omitted = data[at++], id = data[at++] | data[at++] << 16;
            int scores = data[at++] | data[at++] << 8 | data[at++] << 16;
            String word = new String(data, at, n), reading = new String(data, at + n, m);
            hits.add(new Hit(word, reading, weight, tag, omitted, id, scores));
            at += n + m;
        }
        return hits;
    }

    private static final int SPELLING = 0, INITIALS = 1, FIELD = 2, VOWEL = 3,
            MIXED = 4, PICKED = 5, OPENINGS = 6, SHORT = 7;

    @Override List<Hit> lookup(String input, boolean nine) {
        return unpack(find(token, SPELLING, input, nine, 0, null, null));
    }

    @Override List<Hit> initials(String input, boolean nine, int first) {
        if (first < 1) return Collections.emptyList();
        return unpack(find(token, INITIALS, input, nine, first, null, null));
    }

    @Override List<Hit> fieldInitials(String code) {
        return unpack(find(token, FIELD, code, true, 0, null, null));
    }

    @Override List<Hit> vowelInitials(String code) {
        return unpack(find(token, VOWEL, code, false, 0, null, null));
    }

    @Override List<Hit> pickedTerms(String prefix, String code, boolean nine) {
        return unpack(find(token, PICKED, code, nine, 0, prefix, null));
    }

    @Override List<Hit> digitOpenings(String code, int n, int limit) {
        if (n < 2 || n > 4 || n > code.length() || limit <= 0) return Collections.emptyList();
        return unpack(find(token, OPENINGS, code.substring(0, n), true, limit, null, null));
    }

    @Override List<Hit> shortTerms(String code) {
        return unpack(find(token, SHORT, code, true, 0, null, null));
    }

    @Override List<Hit> mixed(String input, Map<String, Short> syllables) {
        int n = input.length();
        if (n < 4 || n > 24) return Collections.emptyList();
        byte[] widths = new byte[n];
        for (int i = 0; i < n; i++)
            for (int j = i + 2; j <= Math.min(n, i + 6); j++)
                if (syllables.containsKey(input.substring(i, j))) widths[i] |= 1 << (j - i);
        return unpack(find(token, MIXED, input, false, 0, null, widths));
    }

    @Override List<Hit> compounds(String code, boolean nine, String[] syllables, String head, Set<String> blocked) {
        if (syllables.length < 4 || syllables.length > 9 || code.length() > 32) return Collections.emptyList();
        long starts = 0;
        int offset = 0;
        for (String part : syllables) {
            if (part.isEmpty() || offset >= code.length()) return Collections.emptyList();
            starts |= 1L << offset;
            offset += part.length();
        }
        return unpack(join(token, code, nine, starts, head, blocked.isEmpty() ? null : String.join("\n", blocked)));
    }

    @Override boolean contextualize(List<Hit> hits, String context, boolean initials, boolean shortDigits) {
        if (hits.isEmpty() || context.length() < 6) return false;
        int n = shortDigits ? hits.size() : Math.min(16, hits.size());
        if (n > 32) return false;
        int[] ids = new int[n];
        for (int i = 0; i < n; i++) {
            ids[i] = hits.get(i).record;
            if (ids[i] == 0) return false;
        }
        char[] order = rank(token, ids, context, initials, shortDigits);
        if (order == null) return false;
        Hit[] original = hits.subList(0, n).toArray(new Hit[n]);
        int count = 0;
        for (int i = 1; i < order.length; i += 2) {
            Hit h = original[order[i]];
            h.contextFit = (short)order[i + 1];
            hits.set(count++, h);
        }
        if (shortDigits) hits.subList(count, hits.size()).clear();
        return order[0] != 0;
    }

    @Override List<Hit> embedded(String word, String code, String[] parts, byte[] edges, Scorer model) {
        if (parts.length < 4 || parts.length > 14 || code.length() > 48) return Collections.emptyList();
        long starts = 0;
        int offset = 0;
        for (String part : parts) {
            if (part.isEmpty() || offset >= code.length()) return Collections.emptyList();
            starts |= 1L << offset;
            offset += part.length();
        }
        return unpack(splice(token, word, code, starts, edges, model));
    }

    @Override boolean preferTerm(List<Hit> hits, String head, int keys, boolean nine, boolean aligned,
                               double perChar, boolean assembled, boolean compound, boolean allowSpecialist) {
        int[] ids = new int[hits.size()];
        for (int i = 0; i < ids.length; i++) ids[i] = hits.get(i).record;
        return prefer(token, ids, head, keys, nine, aligned, perChar, assembled, compound, allowSpecialist);
    }

    private static final Order[] ORDERS = Order.values();
    private static final Reply[] REPLIES = Reply.values();

    @Override Order initialOrder(List<Hit> hits, String text, int keys, Mode mode, double cost,
                                 boolean corrected, boolean onPage) {
        if (hits.isEmpty()) return Order.KEEP;
        int second = hits.size() < 2 ? 0 : hits.get(1).record;
        if (hits.size() >= 2 && second == 0) return Order.KEEP;
        return ORDERS[initial(token, hits.get(0).record, second, text, keys, mode.ordinal(), cost,
                corrected, onPage)];
    }

    @Override Reply shortReply(String text, String other) {
        return REPLIES[reply(text, other)];
    }

    @Override boolean specialist(String word) { return classify(token, 0, word, null); }
    @Override boolean fieldContext(String context) { return classify(token, 1, context, null); }
    @Override boolean technicalPair(String a, String b, boolean embedded) {
        return classify(token, embedded ? 3 : 2, a, b);
    }
}
