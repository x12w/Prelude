package com.shurufa.ime;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;

/**
 * One utterance at a time: a microphone thread fills a queue, a recognition thread empties it.
 * Sound is only held in that queue and is dropped with it. start(), stop(), cancel() and
 * release() belong to the main thread, where every callback also arrives.
 */
final class VoiceInput {
    static final String SPACE="voice_space";
    static final int LIMIT_SECONDS=60;
    /** What the voice keyboard shows. */
    static final int READY=0, LISTENING=1, FINISHING=2, SILENT=3, FAILED=4, BUSY=5, PERMISSION=6, MISSING=7;

    interface Source {
        /** @return false when another app holds the microphone. */
        boolean open();
        /** Blocks for the next samples. @return the count, or a negative value on failure. */
        int read(short[] into);
        void close();
    }

    interface Opener { SpeechEngine open(String language) throws Exception; }

    interface Listener {
        void level(float loudness);
        void partial(String text);
        /** The recording ended, by stop() or at the time limit. */
        void finishing();
        /** The end of an utterance. The text may be empty. */
        void result(String text);
        void failed(boolean microphone);
    }

    private static final short[] END=new short[0];

    private final class Take {
        final LinkedBlockingQueue<short[]> sound=new LinkedBlockingQueue<>();
        final Listener listener;
        volatile boolean stopping, cancelled, failed;
        volatile SpeechEngine active;
        Take(Listener listener) { this.listener=listener; }

        void post(final Runnable what) {
            main.execute(new Runnable() { public void run() { if (take==Take.this && !cancelled && !failed) what.run(); } });
        }

        void fail(final boolean microphone) {
            // Either worker can fail. Suppress queued updates before the other sees the stop.
            synchronized (this) {
                if (failed || cancelled) return;
                failed=true;
                stopping=true;
            }
            sound.offer(END);
            main.execute(new Runnable() { public void run() {
                if (take!=Take.this || cancelled) return;
                take=null;
                listener.failed(microphone);
            } });
        }
    }

    private final Executor main;
    private final Opener opener;
    private final ExecutorService recognizer=Executors.newSingleThreadExecutor(new ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread thread=new Thread(r,"speech");
            thread.setDaemon(true);
            return thread;
        }
    });
    private Take take;
    // Recognition thread only.
    private SpeechEngine engine;
    private String engineLanguage="";

    VoiceInput(Executor main,Opener opener) { this.main=main; this.opener=opener; }

    boolean active() { return take!=null; }
    boolean listening() { return take!=null && !take.stopping; }

    void start(final Source source,final String language,final String hint,Listener listener) {
        cancel();
        final Take now=take=new Take(listener);
        Thread microphone=new Thread(new Runnable() { public void run() { record(now,source); } },"microphone");
        microphone.setPriority(Thread.MAX_PRIORITY);
        microphone.start();
        recognizer.execute(new Runnable() { public void run() { recognize(now,language,hint); } });
    }

    /** Ends the recording. The result follows after the last sound is recognized. */
    void stop() { if (take!=null) take.stopping=true; }

    /** Nothing arrives after this. */
    void cancel() {
        Take old=take;
        take=null;
        if (old==null) return;
        old.cancelled=old.stopping=true;
        old.sound.clear();
        old.sound.offer(END);
        SpeechEngine running=old.active;
        if (running!=null) running.cancel();
    }

    /** Frees the model. The next start() opens it again. */
    void release() {
        cancel();
        recognizer.execute(new Runnable() { public void run() { close(); } });
    }

    void shutdown() { release(); recognizer.shutdown(); }

    private void record(final Take now,Source source) {
        boolean open=false;
        try {
            open=source.open();
            if (!open) { now.fail(true); return; }
            int blocks=0;
            while (!now.stopping && blocks++<LIMIT_SECONDS*SpeechEngine.SAMPLE_RATE/SpeechEngine.BLOCK) {
                short[] block=new short[SpeechEngine.BLOCK];
                int n=source.read(block);
                if (n<0) { if (!now.stopping) now.fail(true); return; }
                if (n==0) continue;
                final float level=loudness(block,n);
                if (n<block.length) block=java.util.Arrays.copyOf(block,n);
                if (!now.cancelled) now.sound.offer(block);
                now.post(new Runnable() { public void run() { now.listener.level(level); } });
            }
            now.stopping=true;
            now.post(new Runnable() { public void run() { now.listener.finishing(); } });
        } catch (RuntimeException unavailable) {
            now.fail(true);
        } finally {
            now.stopping=true;
            try { if (open) source.close(); } catch (RuntimeException ignored) { }
            now.sound.offer(END);
        }
    }

    private void recognize(final Take now,String language,String hint) {
        if (now.cancelled || now.failed) return;
        try {
            if (engine==null || !engineLanguage.equals(language)) {
                close();
                engine=opener.open(language);
                engineLanguage=language;
            }
            if (engine==null || !engine.start(language,hint)) { close(); now.fail(false); return; }
            now.active=engine;
            // cancel() may have looked just before the assignment above.
            if (now.cancelled) { engine.cancel(); return; }
            String shown="";
            for (short[] block; (block=now.sound.take())!=END;) {
                final String text=engine.accept(block,block.length);
                if (now.cancelled || now.failed) return;
                if (text!=null && !text.equals(shown)) {
                    shown=text;
                    now.post(new Runnable() { public void run() { now.listener.partial(text); } });
                }
            }
            if (now.cancelled || now.failed) return;
            final String text=engine.finish();
            now.post(new Runnable() { public void run() {
                take=null;
                now.listener.result(text==null ? "" : text.trim());
            } });
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception | LinkageError | OutOfMemoryError broken) {
            close();
            now.fail(false);
        } finally {
            if (now.failed && now.active!=null && now.active==engine) engine.cancel();
            now.active=null;
        }
    }

    private void close() {
        SpeechEngine old=engine;
        engine=null;
        engineLanguage="";
        if (old!=null) try { old.close(); } catch (RuntimeException ignored) { }
    }

    /** 0 for a quiet room to 1 for a loud voice, on a logarithmic scale. */
    static float loudness(short[] samples,int count) {
        double sum=0;
        for (int i=0;i<count;i++) sum+=(double)samples[i]*samples[i];
        double db=10*Math.log10(sum/Math.max(1,count)/(32768.0*32768.0)+1e-10);
        return (float)Math.max(0,Math.min(1,(db+55)/40));
    }
}
