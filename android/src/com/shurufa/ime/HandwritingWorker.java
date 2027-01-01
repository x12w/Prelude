package com.shurufa.ime;

import android.content.Context;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** The visual model is read-only. Language scoring belongs to the decoder's serial queue. */
final class HandwritingWorker {
    interface Request extends BooleanSupplier {
        // The host checks the same ticket again when delivering to the editor.
        void completed(List<String> labels, String error);
    }

    // First use only. Every trace is a complete snapshot. A new trace supersedes
    // the queued one, so a slow model open never retains the whole drawing history.
    private static final class Cold {
        static final ThreadPoolExecutor VISUAL = new ThreadPoolExecutor(1,1,5,TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(1),new ThreadPoolExecutor.DiscardOldestPolicy());
        static { VISUAL.allowCoreThreadTimeOut(true); }
    }

    private final Context context;
    private final Executor decoder;
    private volatile boolean warming;

    HandwritingWorker(Context context, Executor decoder) {
        this.context=context;
        this.decoder=decoder;
    }

    void prepare() {
        if (ShapeResources.hasHandwriting() || warming) return;
        warming=true;
        decoder.execute(new Runnable() { public void run() {
            try { ShapeResources.prepareHandwriting(context); }
            catch (IOException | RuntimeException | LinkageError unavailable) {
                // The first real trace retries and reports any persistent failure.
            } finally { warming=false; }
        }});
    }

    void recognize(final List<float[]> strokes, final float side, final String prefix,
                   boolean cold, final Request ticket) {
        // With no prior text and a cold decoder, use the same visual-only
        // ranking as a handwriting-only keyboard. Never pass a live language
        // model to the visual executor, even if loading finishes mid-stroke.
        final boolean visualOnly=cold && prefix.isEmpty();
        Executor executor=visualOnly ? Cold.VISUAL : decoder;
        executor.execute(new Runnable() { public void run() {
            if (!ticket.getAsBoolean()) return;
            List<String> words;
            String error=null;
            try {
                ShapeResources.prepareHandwriting(context);
                if (!ticket.getAsBoolean()) return;
                Engine engine=visualOnly ? null : DecoderResources.chinese();
                Neural model=engine!=null && engine.alpha>0 ? engine.neural : null;
                words=HandwritingCandidates.live(ShapeResources.handModel(),ShapeResources.fallback(),
                        strokes,side,ShapeResources.readings(),model,prefix,ticket);
            } catch (Exception | LinkageError ex) {
                error=(ShapeResources.hasHandwriting() ? "手写识别失败：" : "手写模型加载失败：")+ex;
                words=new ArrayList<>();
            }
            if (words!=null && ticket.getAsBoolean()) ticket.completed(words,error);
        }});
    }
}
