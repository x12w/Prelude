package com.shurufa.ime;

import java.util.Arrays;

/**
 * Turns a whole-phrase recognizer into the running text of the voice keyboard. Speech is cut at
 * pauses, or at the quietest moment before a phrase grows too long, and each phrase is recognized
 * as soon as it ends. Only the last phrase is left when the speaker stops.
 */
final class SpeechPhrases implements SpeechEngine {
    interface Recognizer {
        boolean covers(String language);
        void begin();
        /** @return "" after cancel(). */
        String recognize(short[] samples,int from,int count,String language) throws Exception;
        void cancel();
        void close();
    }

    /** Levels are measured every 20 ms. */
    static final int STEP=SAMPLE_RATE/50;
    static final int LONGEST=15*50;
    private static final int SHORTEST=3*50, PAUSE=25, TAIL=12, SEARCH=5*50, SMOOTH=5;
    /** Below this level, in dB of full scale, there is no speech in any room. */
    private static final double SILENCE=-58;
    /** A pause is this much quieter than the phrase. A phrase this much quieter than the rest is noise. */
    private static final double PAUSE_DROP=20, NOISE_DROP=30;

    private final Recognizer model;
    private final short[] sound=new short[(LONGEST+1)*STEP+BLOCK];
    private final double[] energy=new double[sound.length/STEP+1];
    private int length, measured;
    private double loudest;
    private String language="", text="";
    private volatile boolean cancelled;

    SpeechPhrases(Recognizer model) { this.model=model; }

    @Override public boolean start(String language,String hint) {
        this.language=language;
        text="";
        length=measured=0;
        loudest=-200;
        cancelled=false;
        model.begin();
        return model.covers(language);
    }

    @Override public String accept(short[] samples,int count) throws Exception {
        for (int from=0;from<count && !cancelled;) {
            int n=Math.min(count-from,sound.length-length);
            System.arraycopy(samples,from,sound,length,n);
            length+=n;
            from+=n;
            measure();
            split();
        }
        return cancelled ? "" : text;
    }

    @Override public String finish() throws Exception {
        if (!cancelled && speech(level(measured))) phrase(length);
        return cancelled ? "" : text;
    }

    @Override public void cancel() { cancelled=true; model.cancel(); }

    @Override public void close() { model.close(); }

    private void measure() {
        for (;(measured+1)*STEP<=length;measured++) {
            double sum=0;
            for (int i=measured*STEP;i<(measured+1)*STEP;i++) sum+=(double)sound[i]*sound[i];
            energy[measured]=sum/STEP/(32768.0*32768.0);
        }
    }

    private static double db(double energy) { return 10*Math.log10(energy+1e-12); }

    private double around(int at) {
        double sum=0;
        for (int i=at;i<at+SMOOTH;i++) sum+=energy[i];
        return sum/SMOOTH;
    }

    /** The loudest 100 ms of the first steps, in dB. Shorter sound is measured as a whole. */
    private double level(int steps) {
        double best=0;
        if (steps<SMOOTH) for (int i=0;i<steps;i++) best=Math.max(best,energy[i]);
        else for (int i=0;i+SMOOTH<=steps;i++) best=Math.max(best,around(i));
        return db(best);
    }

    private boolean speech(double level) { return level>Math.max(SILENCE,loudest-NOISE_DROP); }

    private void split() throws Exception {
        double level=level(measured);
        if (!speech(level)) {
            // Silence before the phrase. Keep a little, so that a soft first sound survives.
            if (measured>2*PAUSE) drop((measured-PAUSE)*STEP);
            return;
        }
        if (measured>=SHORTEST) {
            double limit=Math.max(SILENCE,level-PAUSE_DROP);
            int quiet=0;
            while (quiet<PAUSE && db(energy[measured-1-quiet])<limit) quiet++;
            if (quiet==PAUSE) { phrase((measured-TAIL)*STEP); return; }
        }
        if (measured>=LONGEST) {
            int best=measured-SMOOTH;
            for (int i=best;i>=measured-SEARCH;i--) if (around(i)<around(best)) best=i;
            phrase((best+SMOOTH/2)*STEP);
        }
    }

    private void phrase(int samples) throws Exception {
        loudest=Math.max(loudest,level(samples/STEP));
        String heard;
        if (samples<SAMPLE_RATE/2) heard=model.recognize(Arrays.copyOf(Arrays.copyOf(sound,samples),SAMPLE_RATE/2),0,SAMPLE_RATE/2,language);
        else heard=model.recognize(sound,0,samples,language);
        drop(samples);
        if (heard!=null) text=join(text,heard.trim(),language);
    }

    private void drop(int samples) {
        System.arraycopy(sound,samples,sound,0,length-samples);
        length-=samples;
        measured=0;
        measure();
    }

    static String join(String before,String after,String language) {
        if (before.isEmpty() || after.isEmpty()) return before+after;
        int left=before.codePointBefore(before.length()), right=after.codePointAt(0);
        boolean spaced=language.equals("zh") || language.equals("ja")
                ? latin(left) && latin(right)
                : Character.isLetterOrDigit(right) || "¿¡«„“(".indexOf(right)>=0;
        return before+(spaced ? " " : "")+after;
    }

    private static boolean latin(int c) { return c<0x250 && Character.isLetterOrDigit(c); }
}
