package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** One editor and one layout. Only immutable snapshots cross the worker boundary. */
final class LanguageSession {
    static final String LEARN = "language_learning";
    private static final Executor TASKS = Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread t=new Thread(r,"Prelude-language");
            t.setDaemon(true); return t;
        }
    });
    final LanguageProfile profile;
    final ArrayList<String> previous = new ArrayList<>();
    private final SharedPreferences settings;
    private final LinkedHashMap<String,Integer> counts = new LinkedHashMap<>();
    private final String memoryKey;
    private volatile int ticket;
    private String undo;
    private int oldCount;
    private long updated;
    String raw="";
    LanguageEngine.Result result=new LanguageEngine.Result();
    boolean loading, privateSpan, autoSpace;
    int caret=-1;

    LanguageSession(LanguageProfile profile,SharedPreferences prefs) {
        this.profile=profile;
        settings=prefs;
        memoryKey="language_counts_"+profile.code;
    }
    private boolean loaded;
    private void loadCounts() {
        if (loaded) return;
        loaded = true;
        for (String line:settings.getString(memoryKey,"").split("\n")) {
            int cut=line.indexOf('\t');
            if (cut<1 || counts.size()>=96 || line.length()>70) continue;
            try {
                int n=Integer.parseInt(line.substring(0,cut));
                if (n>0 && n<=8) counts.put(line.substring(cut+1),n);
            } catch (NumberFormatException ignored) { }
        }
    }

    private void saveCounts() {
        StringBuilder b=new StringBuilder();
        for (Map.Entry<String,Integer> e : counts.entrySet())
            b.append(e.getValue()).append('\t').append(e.getKey()).append('\n');
        settings.edit().putString(memoryKey,b.toString()).apply();
    }

    boolean learn() {
        return !privateSpan && settings.getBoolean(LEARN,false) && settings.getBoolean("habit_adapt",true)
                && settings.getBoolean("instant_learning",true);
    }

    void forgetMemory() {
        counts.clear(); loaded = false;
        undo=null;
    }

    void boundary() {
        ticket++;
        previous.clear(); result=new LanguageEngine.Result();
        loading=false;
        undo=null; autoSpace=false;
        if (!raw.isEmpty()) privateSpan=true;
    }

    String display() { return ScriptInput.compose(profile.code,raw); }
    void type(String key) {
        if (caret>=0) {
            raw=raw.substring(0,caret)+key+raw.substring(caret);
            caret+=key.length();
        } else raw=ScriptInput.add(profile,raw,key);
        autoSpace=false;
    }
    void erase() {
        int i=caret<0 ? raw.length() : Math.min(caret,raw.length());
        if (i>0) {
            raw=raw.substring(0,i-1)+raw.substring(i);
            if (caret>=0) caret--;
        }
        if (raw.isEmpty()) { caret=-1; privateSpan=false; }
    }

    void clear() {
        raw=""; caret=-1; privateSpan=false;
        loading=false; ticket++;
        result=new LanguageEngine.Result();
    }

    void accepted(String word,boolean choice,boolean emoji,boolean space,boolean active) {
        autoSpace=space;
        undo=null;
        if (!active) { previous.clear(); return; }
        if (!emoji) {
            if (previous.size()>=8) previous.remove(0);
            previous.add(word);
        }
        // Only a selected dictionary candidate or selected emoji can enter this bounded local list.
        if (!choice || !learn() || word.length()>48 || word.isEmpty() || word.contains("\t") || word.contains("\n")) return;
        loadCounts();
        undo=word;
        Integer n=counts.remove(word);
        oldCount=n==null ? 0 : n;
        updated=android.os.SystemClock.uptimeMillis();
        counts.put(word,Math.min(8,oldCount+1));
        while (counts.size()>96) counts.remove(counts.keySet().iterator().next());
        saveCounts();
    }

    void deleteCommitted() {
        if (undo!=null && learn() && android.os.SystemClock.uptimeMillis()-updated<=5000) {
            if (oldCount==0) counts.remove(undo);
            else counts.put(undo,oldCount);
            saveCounts();
        }
        boundary();
    }

    void request(final Context context,final Handler main,final Runnable render,boolean typingAllowed,
                 boolean personal,final boolean emoji,final boolean touch,boolean initial) {
        final int seq=++ticket;
        final String input=raw;
        final boolean correction=settings.getBoolean("correction",true);
        final boolean predict=!raw.isEmpty() || personal && (previous.isEmpty()
                ? initial && settings.getBoolean("predict_empty",settings.getBoolean("predict_start",true))
                : settings.getBoolean("predict_next",true));
        loading=false;
        result=new LanguageEngine.Result();
        if (!typingAllowed || !predict && !touch) { render.run(); return; }
        final Map<String,Integer> usage;
        if (personal && learn()) {
            loadCounts();
            usage=new LinkedHashMap<>(counts);
        } else usage=Collections.emptyMap();
        final String[] prior=personal ? previous.toArray(new String[0]) : new String[0];
        loading=predict;
        render.run();
        TASKS.execute(new Runnable() { public void run() {
            if (seq!=ticket) return;
            LanguageEngine.Result r;
            try {
                LanguageEngine engine=LanguagePacks.engine(context,profile.code);
                if (seq!=ticket) return;
                r=engine.predict(profile,input,prior,usage,correction,emoji,touch);
                if (!predict) r.words.clear();
            } catch (IOException | RuntimeException bad) {
                r=new LanguageEngine.Result();
                if (!input.isEmpty()) r.words.add(ScriptInput.compose(profile.code,input));
            }
            final LanguageEngine.Result ready=r;
            main.post(new Runnable() { public void run() {
                if (seq!=ticket || LanguageProfile.get(profile.mode)!=profile) return;
                result=ready;
                loading=false;
                render.run();
            } });
        } });
    }
}
