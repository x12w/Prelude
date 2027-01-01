package com.shurufa.ime;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.concurrent.Executor;

/**
 * Signed downloads, local files and subscriptions share one publication point.
 * Only the UI queue decides when a composition has ended. Only the decoder
 * queue installs models or retires ONNX sessions. No Activity or IME is retained.
 */
final class PredictionDelivery {
    private enum Change { NORMAL, REVOKE_WORDS, REVOKE_MODEL }

    interface Host {
        Engine current();
        boolean composing();
        boolean rankingEnabled();
        void refresh();
    }

    // A component owns its decoded type. The mailbox only needs its identity
    // and the installation action. Local data never owns native handles.
    interface Component<T> { void apply(Engine engine, T value); }

    private static final class Update<T> {
        final Component<T> slot;
        final T value;
        Update(Component<T> slot, T value) { this.slot = slot; this.value = value; }
        void apply(Engine target) { slot.apply(target, value); }
    }

    private static final class Ranking {
        final Neural model;
        final int baseline;

        Ranking(Neural model,int baseline) {
            this.model=model;
            this.baseline=baseline;
        }
    }

    private static volatile PredictionDelivery receiver;
    private final Host host;
    private final Executor ui, decoder;

    // Main queue only. A words-only refresh must not discard a queued model.
    private Engine target;
    private WordPack words;
    private Ranking ranking;
    private final IdentityHashMap<Component<?>, Update<?>> pending = new IdentityHashMap<>();

    private PredictionDelivery(Host host,Executor ui,Executor decoder) {
        this.host=host;
        this.ui=ui;
        this.decoder=decoder;
    }

    static PredictionDelivery bind(Host host,Executor ui,Executor decoder) {
        PredictionDelivery result=new PredictionDelivery(host,ui,decoder);
        receiver=result;
        return result;
    }

    static Engine current() {
        PredictionDelivery delivery=receiver;
        return delivery==null ? null : delivery.host.current();
    }

    static boolean active() { return current()!=null; }

    static void words(WordPack pack,boolean urgent) {
        send(pack,null,null,urgent);
    }

    static void model(WordPack pack,Neural model,int baseline,boolean urgent) {
        send(pack,new Ranking(model,baseline),null,urgent);
    }

    static <T> void component(Component<T> slot, T value) {
        send(null, null, new Update<>(slot, value), false);
    }

    private static void send(WordPack pack,Ranking ranking,Update<?> update,boolean urgent) {
        PredictionDelivery delivery=receiver;
        Engine current=delivery==null ? null : delivery.host.current();
        if (current==null) {
            // Cold start reads the committed local copy. No live model owns this handle.
            close(ranking);
            return;
        }
        delivery.ui.execute(new Runnable() {
            public void run() { delivery.offer(current,pack,ranking,update,urgent); }
        });
    }

    private static void close(Ranking ranking) {
        if (ranking!=null && ranking.model!=null) ranking.model.close();
    }

    private void retire(Ranking old) {
        if (old!=null) decoder.execute(new Runnable() { public void run() { close(old); } });
    }

    private void offer(Engine engine,WordPack pack,Ranking next,Update<?> update,boolean urgent) {
        if (engine!=host.current()) {
            retire(next);
            return;
        }
        if (target!=engine) {
            retire(ranking);
            words=null;
            ranking=null;
            pending.clear();
            target=engine;
        }
        if (pack!=null) words=pack;
        if (next!=null) {
            if (ranking!=null && ranking.model!=next.model) retire(ranking);
            ranking=next;
        }
        if (update!=null) pending.put(update.slot, update);
        drain(!urgent ? Change.NORMAL : next==null ? Change.REVOKE_WORDS : Change.REVOKE_MODEL);
    }

    void idle() { drain(Change.NORMAL); }

    private void drain(Change change) {
        if (target==null) return;
        if (target!=host.current()) {
            retire(ranking);
            target=null;
            words=null;
            ranking=null;
            pending.clear();
            return;
        }
        boolean busy=host.composing();
        if (busy && change==Change.NORMAL) return;
        Engine expected=target;
        WordPack pack=words;
        // Only replace the revoked component during composition. A pending
        // ranker must later receive the updated words, never the revoked set.
        boolean keepRanking=busy && change==Change.REVOKE_WORDS && ranking!=null;
        Ranking next=keepRanking ? null : ranking;
        ArrayList<Update<?>> local=busy || pending.isEmpty() ? null : new ArrayList<>(pending.values());
        if (!keepRanking) {
            words=null;
            ranking=null;
        }
        if (!busy) pending.clear();
        if (pending.isEmpty() && ranking==null) target=null;
        decoder.execute(new Runnable() { public void run() {
            if (expected!=host.current()) { close(next); return; }
            if (next!=null && host.rankingEnabled()) expected.install(pack,next.model,next.baseline);
            else {
                close(next);
                if (pack!=null) expected.install(pack);
            }
            if (local!=null) for (Update<?> update : local) update.apply(expected);
        } });
        host.refresh();
    }
}
