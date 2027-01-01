package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import java.io.InputStream;
import java.util.concurrent.Executor;

/**
 * Per-service requests for process-wide decoders. Only the serial decoder
 * executor replaces dictionaries or closes a model. No static host reference.
 */
final class DecoderResources {
    interface Host {
        // The worker rechecks editor permissions just before publication.
        boolean learningAllowed();
        void configure(Engine engine);
        // Main queue only.
        void keysChanged();
        void completed(boolean success, String message);
    }

    private static volatile Engine shared;
    private static volatile EnglishEngine en;
    private static volatile ShapeIndex shapes;
    private static volatile int resourceMask=-1;

    static Engine chinese() { return shared; }
    static EnglishEngine english() { return en; }
    static ShapeIndex shapes() { return shapes; }
    static int mask() { return resourceMask; }

    // An update may already need to target the decoder while its initial
    // user dictionaries and auxiliary indexes are still being attached.
    static boolean chineseReady() {
        int mask=resourceMask;
        return mask>=0 && (mask & InputChoices.ZH)!=0 && shared!=null;
    }

    private final Context context;
    private final Host host;
    private final Executor decoder;
    private final Handler main;
    private Plan queued;

    DecoderResources(Context context, Host host, Executor decoder, Handler main) {
        this.context=context;
        this.host=host;
        this.decoder=decoder;
        this.main=main;
    }

    private SharedPreferences preferences() {
        return context.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    private static final class Plan {
        final int mask;
        final String english;
        final boolean separateKeys;

        Plan(Context context, SharedPreferences prefs) {
            mask=InputChoices.resources(prefs);
            boolean keys=(mask & InputChoices.KEY_MODEL)!=0 && (!InputChoices.managed(prefs)
                    || InputChoices.uses(prefs,"en",InputChoices.KEYS));
            english=keys || (mask & InputChoices.EN)!=0 ? LanguagePacks.englishToken(context) : "";
            separateKeys=keys && !english.isEmpty();
        }

        boolean same(Plan other) {
            return other!=null && mask==other.mask && english.equals(other.english) && separateKeys==other.separateKeys;
        }

        boolean current() {
            return resourceMask==mask && KeyModels.matches(english,separateKeys);
        }
    }

    // Called on the main thread when choosing an executor for a pen trace.
    boolean waitingForChinese() {
        return queued!=null && (queued.mask & InputChoices.ZH)!=0 && !chineseReady();
    }

    void ensure() {
        final SharedPreferences prefs=preferences();
        final Plan plan=new Plan(context,prefs);
        if (plan.same(queued) || queued==null && plan.current()) return;
        queued=plan;
        decoder.execute(new Runnable() { public void run() {
            try {
                if (!plan.same(new Plan(context,prefs))) return;
                if (plan.current()) complete(true,"");
                else load(plan);
            } finally {
                main.post(new Runnable() { public void run() {
                    if (queued==plan) queued=null;
                }});
            }
        }});
    }

    private void complete(final boolean ok,final String message) {
        main.post(new Runnable() { public void run() { host.completed(ok,message); } });
    }

    private void replaceEnglish(Plan plan,boolean downloaded) throws java.io.IOException {
        boolean dictionary=(plan.mask & InputChoices.EN)!=0;
        EnglishArchive archive=downloaded ? LanguagePacks.readEnglish(context,plan.english)
                : new EnglishArchive(LanguagePacks.assets(context));
        EnglishEngine prepared=dictionary ? archive.open((plan.mask & InputChoices.EN_MODEL)!=0) : null;
        KeyPredictor next;
        try { next=downloaded && plan.separateKeys ? archive.openKeys() : null; }
        catch (java.io.IOException | RuntimeException | LinkageError error) {
            if (prepared!=null) prepared.loadDaily(null);
            throw error;
        }
        if (dictionary) {
            if (!Emoji.hasEnglishIndex()) try (InputStream data=context.getAssets().open("emoji-en.tsv")) {
                Emoji.loadEnglish(data);
            } catch (java.io.IOException ignored) { }
            EnglishEngine g=LocalRecords.englishStore(context);
            g.adopt(prepared);
            g.privacy=!host.learningAllowed();
            DecoderOptions.english(g,preferences());
            en=g;
        } else retireEnglishDictionary();
        swapEnglishKeys(next,downloaded ? plan.english : "");
    }

    private static void retireEnglishDictionary() {
        EnglishEngine old=en;
        en=null;
        if (old!=null) old.adopt(new EnglishEngine());
    }

    private void swapEnglishKeys(KeyPredictor next,String revision) {
        KeyModels.replaceEnglish(next,revision);
        main.post(new Runnable() { public void run() { host.keysChanged(); } });
    }

    private void load(Plan plan) {
        int resources=plan.mask;
        long t0=System.currentTimeMillis();
        String warning=null;
        try {
            PredictionUpdates.interests(context);
            if (resourceMask<0 || ((resources^resourceMask) & (InputChoices.EN|InputChoices.EN_MODEL))!=0
                    || !KeyModels.matches(plan.english,plan.separateKeys)) {
                try {
                    if (plan.english.isEmpty()) replaceEnglish(plan,false);
                    else try { replaceEnglish(plan,true); }
                    catch (Exception | LinkageError damaged) {
                        LanguagePacks.englishFailed(context.getApplicationContext(),plan.english);
                        replaceEnglish(plan,false);
                    }
                } catch (Exception | LinkageError unavailable) {
                    // Even if the offline copy is unavailable, never continue
                    // suggesting from a removed or revoked revision.
                    retireEnglishDictionary();
                    swapEnglishKeys(null,"");
                    resources&=~(InputChoices.EN|InputChoices.EN_MODEL);
                }
            }
            KeyModels.prepare(context,resourceMask,resources);
            if (resourceMask<0) {
                try (InputStream catalog=context.getAssets().open("emoji-catalog.tsv")) { Emoji.loadCatalog(catalog); }
                catch (java.io.IOException ignored) { }
            }
            if ((resources & InputChoices.ZH)!=0) warning=loadChinese(resources);
            else if (shared!=null) {
                Engine old=shared;
                shared=null;
                shapes=null;
                ChineseResources.retire(old);
            }
            resourceMask=resources;
            long ms=System.currentTimeMillis()-t0;
            complete(true,warning!=null ? warning : "词库已加载（"+ms+"ms）");
        } catch (Exception | LinkageError err) {
            resourceMask=resources&~(InputChoices.ZH|InputChoices.ZH_MODEL|InputChoices.ZH_NINE_MODEL);
            complete(false,"加载失败："+err);
        }
    }

    private String loadChinese(int resources) throws java.io.IOException {
        ChineseResources loader=new ChineseResources(context);
        Engine previous=shared;
        Engine engine=previous==null ? loader.dictionaries() : previous;
        synchronized (ModelUpdates.class) {
            loader.models(engine,previous==null ? -1 : resourceMask,resources);
            host.configure(engine);
            shared=engine;
        }
        if (previous==null) shapes=loader.attach(engine);
        return loader.warning;
    }
}
