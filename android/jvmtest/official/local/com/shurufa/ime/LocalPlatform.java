package com.shurufa.ime;
import android.content.Context;
import java.util.concurrent.atomic.AtomicInteger;

final class Endpoints {
    static String BASE="https://updates.invalid";
    static String LANGUAGE_CHANNEL=System.getProperty("prelude.channel","beta");
}
final class PredictionSettings { static String date(long t) { return Long.toString(t); } }
final class AppUpdate { static int version=43; static int installedVersion(Context c){return version;} }
final class PredictionJob {}
final class ShurufaIME {
    static Engine engine;
    static final AtomicInteger published = new AtomicInteger();
    static {
        PredictionDelivery.bind(new PredictionDelivery.Host() {
            public Engine current(){return engine;}
            public boolean composing(){return false;}
            public boolean rankingEnabled(){return true;}
            public void refresh(){published.incrementAndGet();}
        }, Runnable::run, Runnable::run);
    }
}
