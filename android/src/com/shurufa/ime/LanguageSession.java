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
    static final String LEARN = "language_learning", COMPLETE = "language_complete";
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
    private Query pending;
    int conversions;
    int boundaryId, selectionId;
    // Accessed on TASKS only. Do not keep a removed pack alive.
    private java.lang.ref.WeakReference<LanguageEngine> recent;

    // A reserved conversion shares the exact same snapshot as the last suggestion job.
    // Only TASKS invokes get(). A Space arriving mid-query never runs a second inference.
    private abstract static class Query {
        private LanguageEngine.Result value;
        abstract LanguageEngine.Result compute();
        LanguageEngine.Result get() {
            if (value == null) value = compute();
            return value;
        }
    }

    interface Conversion { void ready(LanguageEngine.Result result); }

    void reserve(final Handler main, final Conversion callback) {
        final Query query=pending;
        final String literal=display();
        clear();
        conversions++;
        TASKS.execute(new Runnable() { public void run() {
            final LanguageEngine.Result answer=query==null ? new LanguageEngine.Result() : query.get();
            if (answer.conversion.isEmpty()) answer.conversion=literal;
            main.post(new Runnable() { public void run() {
                conversions--;
                callback.ready(answer);
            } });
        } });
    }
    private final InterestCatalog.Span interests=new InterestCatalog.Span();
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
        counts.putAll(savedCounts(settings,profile.code));
    }

    static LinkedHashMap<String,Integer> savedCounts(SharedPreferences prefs,String code) {
        LinkedHashMap<String,Integer> counts=new LinkedHashMap<>();
        for (String line:prefs.getString("language_counts_"+code,"").split("\n")) {
            int cut=line.indexOf('\t');
            if (cut<1 || counts.size()>=96 || line.length()>70) continue;
            try {
                int n=Integer.parseInt(line.substring(0,cut));
                if (n>0 && n<=8) counts.put(line.substring(cut+1),n);
            } catch (NumberFormatException ignored) { }
        }
        return counts;
    }

    static void forget(SharedPreferences prefs,String code,String word) {
        LinkedHashMap<String,Integer> saved=savedCounts(prefs,code);
        if (saved.remove(word)==null) return;
        String epoch=PredictionPrefs.key(code,PredictionPrefs.CLEAR);
        prefs.edit().putString("language_counts_"+code,encodeCounts(saved))
                .putLong(epoch,prefs.getLong(epoch,0)+1).apply();
    }

    private static String encodeCounts(Map<String,Integer> counts) {
        StringBuilder b=new StringBuilder();
        for (Map.Entry<String,Integer> e : counts.entrySet())
            b.append(e.getValue()).append('\t').append(e.getKey()).append('\n');
        return b.toString();
    }

    private void saveCounts() {
        settings.edit().putString(memoryKey,encodeCounts(counts)).apply();
    }

    boolean enabled(String key) { return PredictionPrefs.enabled(settings,profile.code,key); }

    boolean learn() {
        return !privateSpan && enabled(LEARN) && InputChoices.option(settings,profile.code,InputChoices.DICTIONARY);
    }

    int memoryEpoch;
    void changed(String key) {
        if (PredictionPrefs.changed(settings,profile.code,LEARN,key)
                || PredictionPrefs.key(profile.code,PredictionPrefs.CLEAR).equals(key)
                || "language_memory_epoch".equals(key)) {
            memoryEpoch++;
            forgetMemory();
            if (!raw.isEmpty()) privateSpan=true;
        }
    }

    void forgetMemory() {
        counts.clear(); loaded = false;
    }

    void boundary() {
        interests.clear();
        ticket++; boundaryId++;
        pending=null;
        previous.clear(); result=new LanguageEngine.Result();
        TASKS.execute(new Runnable() { public void run() {
            LanguageEngine engine=recent==null ? null : recent.get();
            if (engine!=null) engine.clearContext();
            recent=null;
        } });
        loading=false;
        autoSpace=false;
        if (!raw.isEmpty()) privateSpan=true;
    }

    String display() { return ScriptInput.compose(profile.code,raw); }
    private final JamoKeys.Taps taps=new JamoKeys.Taps();
    void moveCaret(int at) {
        taps.reset();
        caret=at;
    }
    void type(String key) {
        boolean again=taps.again(profile.style,key,android.os.SystemClock.uptimeMillis());
        if (raw.isEmpty()) interests.clear();
        if (caret>=0) {
            ScriptInput.Edit edit=ScriptInput.edit(profile,raw,caret,key,again);
            raw=edit.raw;
            caret=edit.caret;
        } else raw=ScriptInput.add(profile,raw,key,again);
        autoSpace=false;
    }
    void erase() { erase(1); }
    void erase(int steps) {
        taps.reset();
        ScriptInput.Edit edit=ScriptInput.erase(profile,raw,caret,steps);
        raw=edit.raw;
        caret=edit.caret;
        if (raw.isEmpty()) { caret=-1; privateSpan=false; }
    }

    void clear() {
        taps.reset();
        interests.clear();
        raw=""; caret=-1; privateSpan=false;
        loading=false; ticket++; pending=null;
        result=new LanguageEngine.Result();
    }

    Receipt accepted(String word,boolean choice,boolean emoji,boolean space,boolean active) {
        autoSpace=space;
        if (!active) { previous.clear(); return null; }
        if (!emoji) {
            if (previous.size()>=WordContext.LIMIT) previous.remove(0);
            previous.add(word);
        }
        // Only a selected dictionary candidate or selected emoji can enter this bounded local list.
        if (!choice || !learn() || word.length()>48 || word.isEmpty() || word.contains("\t") || word.contains("\n")) return null;
        loadCounts();
        Integer n=counts.remove(word);
        int oldCount=n==null ? 0 : n;
        counts.put(word,Math.min(8,oldCount+1));
        while (counts.size()>96) counts.remove(counts.keySet().iterator().next());
        saveCounts();
        return oldCount<8 ? new Receipt(word) : null;
    }

    // A delayed deletion may be after switching keyboards. Reopen this
    // language's current counts and never replace them with a stale map.
    final class Receipt {
        final String word;
        final int epoch=memoryEpoch;
        final long clear=settings.getLong(PredictionPrefs.key(profile.code,PredictionPrefs.CLEAR),0);
        final long global=settings.getLong("language_memory_epoch",0);
        Receipt(String word) { this.word=word; }
        void change(boolean restore,LanguageSession live) {
            if (epoch!=memoryEpoch || !learn()
                    || clear!=settings.getLong(PredictionPrefs.key(profile.code,PredictionPrefs.CLEAR),0)
                    || global!=settings.getLong("language_memory_epoch",0)) return;
            LinkedHashMap<String,Integer> saved=savedCounts(settings,profile.code);
            int n=saved.containsKey(word) ? saved.get(word) : 0;
            if (restore && n<8) saved.put(word,n+1);
            else if (!restore && n>1) saved.put(word,n-1);
            else if (!restore && n==1) saved.remove(word);
            else return;
            settings.edit().putString(memoryKey,encodeCounts(saved)).apply();
            if (live!=null && live.memoryKey.equals(memoryKey)) live.forgetMemory();
        }
    }

    // Only a completed name can insert a literal. Never displace the word
    // used for Space or mix a punctuation mark into the next-word context.
    static void decorate(LanguageEngine.Result r,String code,String raw,boolean symbols) {
        String symbol=symbols ? SymbolNames.find(code,raw) : null;
        if (symbol!=null && !r.words.isEmpty() && !r.words.contains(symbol)) {
            r.words.removeAll(r.emojis);
            r.symbol=symbol;
            r.words.add(1,symbol);
            for (int i=r.emojis.size()-1;i>=0;i--)
                if (Emoji.key(r.emojis.get(i)).equals(Emoji.key(symbol))) r.emojis.remove(i);
            r.placeEmoji();
        }
        visibleEmoji(r);
    }

    static void visibleEmoji(LanguageEngine.Result r) {
        boolean removed=false;
        for (int i=r.emojis.size()-1;i>=0;i--) {
            String glyph=r.emojis.get(i);
            if (!Emoji.canShow(glyph)) {
                r.emojis.remove(i);
                r.words.remove(glyph);
                removed=true;
            }
        }
        if (removed) {
            r.words.removeAll(r.emojis);
            r.placeEmoji();
        }
    }

    void request(final Context context,final Handler main,final Runnable render,boolean typingAllowed,
                 boolean personal,final boolean emoji,final boolean touch,boolean initial) {
        final int seq=++ticket;
        final String input=raw;
        final boolean correction=enabled("correction");
        final boolean complete=enabled(COMPLETE);
        final boolean symbols=personal && enabled("symbol_cand");
        final boolean dictionary=InputChoices.option(settings,profile.code,InputChoices.DICTIONARY);
        final boolean model=InputChoices.option(settings,profile.code,InputChoices.CANDIDATES);
        final boolean predict=dictionary && (!raw.isEmpty() || personal && (previous.isEmpty()
                ? initial && enabled("predict_empty") : enabled("predict_next")));
        loading=false; pending=null;
        result=new LanguageEngine.Result();
        if (!typingAllowed || !predict && !touch) { render.run(); return; }
        final Map<String,Integer> usage;
        if (personal && learn()) {
            loadCounts();
            usage=new LinkedHashMap<>(counts);
        } else usage=Collections.emptyMap();
        final String[] prior=personal ? previous.toArray(new String[0]) : new String[0];
        final InterestLexicon local=dictionary && personal
                ? interests.use(PredictionUpdates.readyInterests(),profile.code,!input.isEmpty()) : InterestLexicon.EMPTY;
        final Query query=new Query() {
            LanguageEngine.Result compute() {
                try {
                    LanguageEngine engine=LanguagePacks.engine(context,profile.code);
                    if (recent==null || recent.get()!=engine)
                        recent=new java.lang.ref.WeakReference<>(engine);
                    LanguageEngine.Result r=engine.predict(profile,input,prior,usage,correction,emoji,touch,complete,dictionary,model,local);
                    if (dictionary) decorate(r,profile.code,input,symbols);
                    if (!predict) r.words.clear();
                    return r;
                } catch (IOException | RuntimeException unavailable) {
                    LanguageEngine.Result r=new LanguageEngine.Result();
                    r.conversion=ScriptInput.compose(profile.code,input);
                    if (!input.isEmpty()) r.words.add(r.conversion);
                    return r;
                }
            }
        };
        pending=query;
        loading=predict;
        render.run();
        TASKS.execute(new Runnable() { public void run() {
            if (seq!=ticket) return;
            final LanguageEngine.Result ready=query.get();
            main.post(new Runnable() { public void run() {
                if (seq!=ticket || LanguageProfile.get(profile.mode)!=profile) return;
                pending=null;
                result=ready;
                loading=false;
                render.run();
            } });
        } });
    }
}
