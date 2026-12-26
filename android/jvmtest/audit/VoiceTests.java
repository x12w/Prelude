package com.shurufa.ime;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.*;
import static com.shurufa.ime.ImeProbe.*;
import static android.text.InputType.TYPE_CLASS_TEXT;

/** The recorder and recognition threads with a scripted engine, then the same through the service. */
public final class VoiceTests {
    static final class Script implements SpeechEngine {
        final AtomicState log=new AtomicState();
        volatile boolean cancelled, closed;
        boolean refuse, broken;
        int blocks;
        public boolean start(String language,String hint) { log.language=language; blocks=0; cancelled=false; return !refuse; }
        public String accept(short[] samples,int count) {
            if (broken) throw new IllegalStateException();
            return cancelled ? "" : ++blocks<3 ? "" : blocks<6 ? "今天" : "今天天气";
        }
        public String finish() { return cancelled ? "" : blocks<3 ? " " : "今天天气很好。"; }
        public void cancel() { cancelled=true; }
        public void close() { closed=true; }
    }
    private static int checks;
    private static void check(boolean ok,String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }

    static final class AtomicState { volatile String language=""; }

    static final class Tape implements VoiceInput.Source {
        final int length;
        final boolean open;
        int read;
        volatile boolean closed;
        final CountDownLatch released=new CountDownLatch(1);
        volatile Thread recorder;
        Tape(int length,boolean open) { this.length=length; this.open=open; }
        public boolean open() { recorder=Thread.currentThread(); return open; }
        public int read(short[] into) {
            if (read++>=length) { try { Thread.sleep(5); } catch (InterruptedException e) { } return length<0 ? -1 : 0; }
            Arrays.fill(into,(short)8000);
            return into.length;
        }
        public void close() { closed=true; released.countDown(); }
    }

    static final class Heard implements VoiceInput.Listener {
        final List<String> events=Collections.synchronizedList(new ArrayList<String>());
        volatile float loud;
        public void level(float loudness) { loud=Math.max(loud,loudness); }
        public void partial(String text) { events.add("+"+text); }
        public void finishing() { events.add("finishing"); }
        public void result(String text) { events.add("="+text); }
        public void failed(boolean microphone) { events.add(microphone ? "microphone" : "model"); }
        boolean wait(String prefix) throws Exception {
            for (int i=0;i<400;i++) {
                synchronized (events) { for (String e:events) if (e.startsWith(prefix)) return true; }
                Thread.sleep(5);
            }
            return false;
        }
    }

    private static void on(ExecutorService main,final Runnable what) throws Exception { main.submit(what).get(); }

    /** Let the recorder queue its last callback before the model can queue the failure. */
    private static void modelFailure() throws Exception {
        final Tape tape=new Tape(1,true);
        final Heard heard=new Heard();
        final Script engine=new Script();
        engine.broken=true;
        final BlockingQueue<Runnable> pending=new LinkedBlockingQueue<>();
        final CountDownLatch posted=new CountDownLatch(1);
        final VoiceInput voice=new VoiceInput(what -> {
            if (Thread.currentThread()!=tape.recorder) {
                try { tape.released.await(2,TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                pending.add(what);
                posted.countDown();
            } else pending.add(what);
        },language -> engine);
        try {
            voice.start(tape,"zh","",heard);
            check(posted.await(3,TimeUnit.SECONDS) && tape.closed,"both voice workers ended");
            for (Runnable callback; (callback=pending.poll())!=null;) callback.run();
            check(heard.events.equals(Collections.singletonList("model")) && !voice.active(),
                    "no finishing or result after model failure "+heard.events);
        } finally { voice.shutdown(); }
    }

    private static void session() throws Exception {
        final ExecutorService main=Executors.newSingleThreadExecutor(new ThreadFactory() {
            public Thread newThread(Runnable r) { Thread t=new Thread(r,"main thread"); t.setDaemon(true); return t; }
        });
        final Script engine=new Script();
        final int[] opened={0};
        final VoiceInput voice=new VoiceInput(main,new VoiceInput.Opener() {
            public SpeechEngine open(String language) { opened[0]++; return engine; }
        });
        final Heard a=new Heard();
        final Tape tape=new Tape(8,true);
        on(main,new Runnable() { public void run() { voice.start(tape,"zh","",a); check(voice.listening(),"listening"); } });
        check(a.wait("+今天天"),"partial text "+a.events);
        on(main,new Runnable() { public void run() { voice.stop(); check(!voice.listening() && voice.active(),"finishing"); } });
        check(a.wait("="),"result "+a.events);
        check(a.events.equals(Arrays.asList("+今天","+今天天气","finishing","=今天天气很好。"))
                || a.events.size()==4 && a.events.get(3).startsWith("="),"order "+a.events);
        check(tape.closed && a.loud>.5f && !voice.active(),"microphone closed");

        final Heard silent=new Heard();
        on(main,new Runnable() { public void run() { voice.start(new Tape(1,true),"zh","",silent); voice.stop(); } });
        check(silent.wait("=") && silent.events.contains("=") && opened[0]==1,"silence keeps the model open "+silent.events);

        final Heard dropped=new Heard(), next=new Heard();
        on(main,new Runnable() { public void run() { voice.start(new Tape(500,true),"zh","",dropped); } });
        Thread.sleep(20);
        final int[] seen={0};
        on(main,new Runnable() { public void run() {
            voice.cancel();
            seen[0]=dropped.events.size();
            voice.start(new Tape(8,true),"zh","",next);
        } });
        check(next.wait("+今天天"),"restart after cancel "+next.events);
        on(main,new Runnable() { public void run() { voice.stop(); } });
        check(next.wait("=今") && dropped.events.size()==seen[0],"cancelled speech stays silent "+dropped.events);

        final Heard busy=new Heard(), lost=new Heard(), refused=new Heard(), broken=new Heard();
        on(main,new Runnable() { public void run() { voice.start(new Tape(8,false),"zh","",busy); } });
        check(busy.wait("microphone") && !voice.active(),"busy microphone");
        on(main,new Runnable() { public void run() { voice.start(new Tape(-1,true),"zh","",lost); } });
        check(lost.wait("microphone"),"lost microphone");
        engine.refuse=true;
        on(main,new Runnable() { public void run() { voice.start(new Tape(8,true),"en","",refused); } });
        check(refused.wait("model") && engine.log.language.equals("en"),"refused language");
        engine.refuse=false;
        engine.broken=true;
        on(main,new Runnable() { public void run() { voice.start(new Tape(8,true),"en","",broken); } });
        check(broken.wait("model") && engine.closed,"broken model is closed");
        Thread.sleep(30);
        check(broken.events.size()==1 && busy.events.size()==1,"one ending "+broken.events+busy.events);
        on(main,new Runnable() { public void run() { voice.shutdown(); } });
        main.shutdown();

        check(VoiceInput.loudness(new short[1600],1600)==0,"quiet level");
        short[] loud=new short[1600];
        Arrays.fill(loud,(short)20000);
        check(VoiceInput.loudness(loud,1600)==1,"loud level");
    }

    private static boolean state(int wanted) throws Exception {
        for (int i=0;i<200;i++) { flush(); if (view.voiceState==wanted) return true; Thread.sleep(5); }
        return false;
    }

    private static void service() throws Exception {
        ImeProbe.start(TYPE_CLASS_TEXT,0);
        flush();
        ime.onTool("voice");
        check(view.voice && view.voiceState==VoiceInput.MISSING,"no model");
        check(!ime.voiceReady(),"space stays a space without a model");
        ime.onTool("voice");
        check(!view.voice,"tool closes the panel");
        final Script engine=new Script();
        SpeechModels.provider=new SpeechModels.Provider() {
            public boolean installed(android.content.Context c,String language) { return language.equals("zh"); }
            public SpeechEngine open(android.content.Context c,String language) { return engine; }
        };
        MicSource.allowed=false;
        ime.onTool("voice");
        check(view.voiceState==VoiceInput.PERMISSION && !ime.voiceReady(),"permission first");
        ime.onTool("voice_close");
        MicSource.allowed=true;
        check(ime.voiceReady(),"space ready");
        ime.editor.fixed="";
        for (char key:"nihao".toCharArray()) ime.onKey(String.valueOf(key));
        flush();
        ime.onTool("voice_hold");
        check(view.voiceState==VoiceInput.LISTENING,"listening");
        for (int i=0;i<200 && view.voiceText.isEmpty();i++) { flush(); Thread.sleep(5); }
        check(view.voiceText.startsWith("今天") && !ime.editor.fixed.contains("今天"),"text waits in the panel");
        ime.onTool("voice_done");
        for (int i=0;i<200 && view.voice;i++) { flush(); Thread.sleep(5); }
        flush();
        check(ime.editor.fixed.equals("你好今天天气很好。") && !view.voice,"draft, then speech: "+ime.editor.fixed);
        ime.editor.fixed="";
        ime.onTool("voice_hold");
        Thread.sleep(30);
        ime.onTool("voice_cancel");
        Thread.sleep(30);
        flush();
        check(ime.editor.fixed.length()==0 && !view.voice,"slide up discards");
        ime.onTool("voice");
        Thread.sleep(30);
        ime.onTool("voice_done");
        check(state(VoiceInput.READY) && view.voice && ime.editor.fixed.length()>0,"tapping keeps the panel for the next sentence");
        ime.editor.fixed="";
        ime.onTool("voice_start");
        ImeProbe.start(PASSWORD,0);
        Thread.sleep(40);
        flush();
        check(ime.editor.fixed.length()==0 && !ime.voiceReady(),"never in a password field");
        SpeechModels.provider=null;
    }

    public static void main(String[] args) throws Exception {
        modelFailure();
        session();
        Field f=ShurufaIME.class.getDeclaredField("worker"); f.setAccessible(true);
        worker=(ExecutorService)f.get(null);
        try {
            ime.onCreate(); view=(KeyboardView)ime.onCreateInputView(); flush();
            service();
            System.out.println("PASS "+checks+" voice checks");
        } finally { ime.onDestroy(); worker.shutdownNow(); }
    }
}
