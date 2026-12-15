package com.shurufa.ime;
import android.content.Context;
import java.io.*;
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
    static Engine engine(){return engine;}
    static void installUpdate(WordPack p,Neural n,int baseline,boolean urgent){
        if(engine!=null)engine.install(p,n,baseline);
        published.incrementAndGet();
    }
    static byte[] readAll(InputStream in) throws IOException { throw new IOException(); }
    static UserModel userStore(Context c){throw new AssertionError();}
    static File userFile(Context c){throw new AssertionError();}
}
