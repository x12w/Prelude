package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.LongBuffer;
import java.util.Arrays;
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
    private volatile Initials initials;

    /** A small backoff distribution trained on consecutive initial letters.
     * Only mode and the accepted keys already supplied to this model are used. */
    private static final class Initials {
        private static final int BASE=27;
        private final int[] contexts;
        private final byte[] root;

        Initials(InputStream input) throws IOException {
            DataInputStream in=new DataInputStream(new BufferedInputStream(input));
            if (in.readInt()!=0x504c4931) throw new IOException("PLI1 signature");
            int n=in.readInt();
            if (n<=0 || n>24000) throw new IOException("PLI1 size");
            contexts=new int[n];
            for (int i=0;i<n;i++) {
                int key=contexts[i]=in.readInt();
                if (i==0 ? key!=1 : key<=contexts[i-1] || key>=2*BASE*BASE*BASE*BASE)
                    throw new IOException("PLI1 key");
                while (key>=BASE) key/=BASE;
                if (key!=1) throw new IOException("PLI1 order");
            }
            root=new byte[n*26];
            in.readFully(root);
            if (in.read()!=-1) throw new IOException("PLI1 trailing bytes");
            for (int i=0;i<n;i++) {
                int mass=mass(i);
                if (mass<63000 || mass>67000) throw new IOException("PLI1 distribution");
            }
        }

        private int mass(int row) {
            int sum=0;
            for (int i=26*row;i<26*row+26;i++) {
                int value=root[i]&255;
                sum+=value*value;
            }
            return sum;
        }

        void apply(String previous, String prefix, float[] probabilities) {
            int n=previous.length()+prefix.length();
            if (n<2) return;
            int context=0;
            char first=0, last=0;
            for (int i=0;i<n;i++) {
                char c=i<previous.length() ? previous.charAt(i) : prefix.charAt(i-previous.length());
                if (c<'a' || c>'z' || "aeiouv".indexOf(c)>=0) return;
                if (i==0) first=c;
                last=c;
                if (i>=n-4) context=BASE*context+c-'a'+1;
            }
            // Do not steer a normal two-letter onset (zh, ch, sh) or ng.
            if (n==2 && (last=='h' && "zcs".indexOf(first)>=0 || first=='n' && last=='g')) return;
            int row=-1;
            for (int power=BASE*BASE*BASE*BASE; power>0 && row<0; power/=BASE)
                row=Arrays.binarySearch(contexts,power+context%power);
            float vowels=0;
            for (int i=0;i<26;i++) if ("aeiouv".indexOf('a'+i)>=0) vowels+=probabilities[i];
            float weight=(n==2 ? .18f : n==3 ? .42f : .5f)*(1-.65f*vowels);
            int total=mass(row);
            for (int i=0;i<26;i++) {
                int value=root[26*row+i]&255;
                probabilities[i]=(1-weight)*probabilities[i]+weight*value*value/total;
            }
        }
    }

    void loadInitials(InputStream asset) throws IOException {
        initials=asset==null ? null : new Initials(asset);
    }

    KeyPredictor(byte[] bytes) throws Exception {
        env = OrtEnvironment.getEnvironment();
        try (OrtSession.SessionOptions o = new OrtSession.SessionOptions()) {
            o.setIntraOpNumThreads(1);
            o.setInterOpNumThreads(1);
            o.setCPUArenaAllocator(false);
            o.setMemoryPatternOptimization(false);
            session = env.createSession(bytes, o);
        }
    }

    @Override public synchronized void close() {
        // A queued key request can outlive a resource swap.
        failed=true;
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
            Initials prior=initials;
            if (mode==PINYIN && prior!=null) prior.apply(previous,prefix,out);
            return out;
        } catch (Exception bad) {
            failed = true;
            return null;
        }
    }

    static double wordFloor(int mode,int length) {
        return length==0 ? .001 : length==1 ? (mode==ENGLISH ? .03 : .014)
                : length==2 ? .003 : .0005;
    }

    // Keep the cached key prior immutable. Weak word matches have little influence.
    static float[] withWords(float[] prior,float[] evidence,int mode,int length) {
        if (prior==null || evidence==null || prior.length!=evidence.length) return prior;
        double mass=0;
        for (float v:evidence) mass+=v;
        if (!(mass>0)) return prior;
        // A shared first letter is weak evidence. After several matching
        // strokes even a relatively rare spelling can be informative. Keep
        // a key-only component for misspellings and unknown words.
        double floor=wordFloor(mode,length);
        double weight=.90*mass/(mass+floor);
        float[] result=new float[prior.length];
        for (int i=0;i<prior.length;i++)
            result[i]=(float)((1-weight)*prior[i]+weight*evidence[i]/mass);
        return result;
    }

    // The model also covers uncommon and unfinished words. A known English
    // prefix has an extra source of evidence in the static local spelling list.
    static void blendEnglish(float[] probabilities, float[] lexicon) {
        if (lexicon == null || probabilities.length != 26 || lexicon.length != 26) return;
        for (int i=0; i<26; ++i) probabilities[i] = .80f * probabilities[i] + .20f * lexicon[i];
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
        KeyCounts.Receipt receipt() { return undo; }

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
            if (mode == T9) s = KeyGeometry.toT9(s);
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
