package com.shurufa.ime;

import java.nio.LongBuffer;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/** Separate next-key Transformer. No editor access and no shared candidate queue. */
final class KeyPredictor implements AutoCloseable {
    static final int PINYIN = 1, ENGLISH = 2, T9 = 3, WUBI = 4;
    static final int WINDOW = 24;
    private final OrtEnvironment env;
    private final OrtSession session;
    private volatile boolean failed;

    KeyPredictor(byte[] bytes) throws Exception {
        env = OrtEnvironment.getEnvironment();
        try (OrtSession.SessionOptions o = new OrtSession.SessionOptions()) {
            o.setIntraOpNumThreads(1);
            o.setInterOpNumThreads(1);
            session = env.createSession(bytes, o);
        }
    }

    @Override public synchronized void close() {
        try { session.close(); } catch (Exception ignored) { }
    }

    boolean available() { return !failed; }

    static int index(int mode, char ch) {
        if (mode == T9) return ch >= '2' && ch <= '9' ? ch-'2' : -1;
        return ch >= 'a' && ch <= 'z' ? ch-'a' : -1;
    }

    // [previous mode, confirmed keys ..., current mode, editable prefix ...].
    // Keep the current mode even when a very long prefix fills the window.
    static long[] tokens(int mode, String previous, String prefix) {
        if (mode < PINYIN || mode > T9) throw new IllegalArgumentException("key mode");
        int now = Math.min(WINDOW-1, prefix.length());
        int old = Math.min(previous.length(), WINDOW-2-now);
        long[] ids = new long[1 + now + (old > 0 ? old+1 : 0)];
        int pos = 0;
        if (old > 0) {
            ids[pos++] = mode;
            pos = append(ids, pos, mode, previous, old);
        }
        ids[pos++] = mode;
        append(ids, pos, mode, prefix, now);
        return ids;
    }

    private static int append(long[] ids, int pos, int mode, String s, int count) {
        for (int i = s.length()-count; i < s.length(); i++) {
            int key = index(mode, s.charAt(i));
            if (key < 0) throw new IllegalArgumentException("key outside layout");
            ids[pos++] = (mode == T9 ? 30 : 4) + key;
        }
        return pos;
    }

    synchronized float[] next(int mode, String previous, String prefix) {
        if (failed) return null;
        long[] ids = tokens(mode, previous, prefix);
        try (OnnxTensor x = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), new long[]{1, ids.length});
             OrtSession.Result r = session.run(Collections.singletonMap("ids", x))) {
            OnnxTensor y = (OnnxTensor) r.get(0);
            long[] shape = y.getInfo().getShape();
            if (shape.length != 2 || shape[0] != 1 || shape[1] != 34)
                throw new IllegalStateException("unexpected key model output");
            float[] out = new float[mode == T9 ? 8 : 26];
            java.nio.FloatBuffer f = y.getFloatBuffer();
            f.position(mode == T9 ? 26 : 0);
            f.get(out);
            double total = 0;
            for (float v : out) {
                if (!Float.isFinite(v) || v < 0) throw new IllegalStateException("key probability");
                total += v;
            }
            if (total < .00001 || total > 1.001) throw new IllegalStateException("key mass");
            for (int i=0; i<out.length; i++) out[i] = (float)(.96 * out[i]/total + .04/out.length);
            return out;
        } catch (Exception bad) {
            failed = true;
            return null;
        }
    }

    // The model also covers uncommon and unfinished words. A known English
    // prefix has an extra source of evidence in the static local spelling list.
    static void blendEnglish(float[] probabilities, float[] lexicon) {
        if (lexicon == null || probabilities.length != 26 || lexicon.length != 26) return;
        for (int i=0; i<26; ++i) probabilities[i] = .35f * probabilities[i] + .65f * lexicon[i];
    }

    private static final Executor THREAD = Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "Prelude-keys");
            t.setDaemon(true);
            return t;
        }
    });

    private static final class Request {
        final int mode;
        final String prefix;
        volatile float[] result;
        Request(int mode, String prefix) { this.mode = mode; this.prefix = prefix; }
    }

    /** One instance per input service. Results from a previous prefix can never
     * overwrite the hit map for a new editor, even if the prefix is identical. */
    static final class State {
        private final Executor executor;
        private volatile Request active;
        private String previous = "";
        private int previousMode;
        private KeyCounts.Receipt undo;
        State() { this(THREAD); }
        State(Executor executor) { this.executor = executor; }

        void clear() { previous = ""; previousMode = 0; active = null; undo = null; }

        void forgetReceipt() { undo = null; }

        boolean undoLast() {
            boolean changed = undo != null;
            if (changed) undo.undo();
            clear();
            return changed;
        }

        void accepted(int mode, String code, InputHabits habits) {
            String clean = normalize(mode, code);
            if (clean.isEmpty()) return;
            undo = habits.keys.observe(mode, clean);
            previousMode = mode;
            previous = clean.substring(Math.max(0, clean.length()-12));
            active = null;
        }

        private static String normalize(int mode, String input) {
            String s = input.toLowerCase(Locale.ROOT).replace("'", "");
            if (mode == T9) s = Engine.toT9(s);
            for (int i=0; i<s.length(); i++) if (index(mode, s.charAt(i)) < 0) return "";
            return s;
        }

        void prepare(KeyPredictor model, int mode, String raw, InputHabits personal, EnglishEngine english) {
            prepare(model,mode,raw,personal,english,null);
        }

        void prepare(KeyPredictor model, int mode, String raw, InputHabits personal, EnglishEngine english, WubiTable wubi) {
            if (mode==0 || (mode==WUBI ? wubi==null : model==null || !model.available())) { clear(); return; }
            if (previousMode != 0 && (previousMode != mode || personal == null)) clear();
            Request current = active;
            if (current != null && current.mode == mode && current.prefix.equals(raw)) return;
            Request r = new Request(mode, raw);
            active = r;
            if (mode==WUBI && (raw.isEmpty() || raw.length()>=4)) return;
            String history = personal != null && previousMode == mode ? previous : "";
            executor.execute(new Runnable() { public void run() {
                if (active != r) return;
                String prefix = normalize(mode, raw);
                if (!raw.isEmpty() && prefix.isEmpty()) return;
                float[] probs = mode==WUBI ? wubi.nextLetterPrior(prefix) : model.next(mode, history, prefix);
                if (probs == null || active != r) return;
                if (mode == ENGLISH && english != null && !prefix.isEmpty())
                    blendEnglish(probs, english.nextLetterPrior(prefix));
                if (personal != null) personal.keys.blend(mode, prefix, probs);
                r.result = probs;
            } });
        }

        float[] current(int mode, String raw) {
            Request r = active;
            return r != null && r.mode == mode && r.prefix.equals(raw) ? r.result : null;
        }
    }
}
