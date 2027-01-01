package com.shurufa.ime;

import android.content.Context;
import java.io.IOException;
import java.io.InputStream;

/** Decoder-worker lifecycle of Chinese dictionaries and optional predictors. */
final class ChineseResources {
    private final Context context;
    String warning;
    private static volatile String neuralWarning;

    // Reading status must not instantiate the IME or load model files.
    static String neuralStatus() {
        Engine engine=PredictionDelivery.current();
        if (engine==null) return null;
        Neural model=engine.neural;
        if (model==null) return neuralWarning!=null ? neuralWarning : "神经模型未加载";
        String error=model.lastError;
        if (error!=null) return "推理出错，已退回基础候选：" + error;
        if (engine.enhanceIncomplete && engine.incompleteRanker==null) return "简拼增强未加载，沿用通用排序";
        return null;
    }

    ChineseResources(Context context) { this.context=context; }

    private InputStream open(String name) throws IOException { return ModelAssets.open(context,name); }

    // Each enhancement degrades independently. An incompatible optional
    // table must not suppress the lexicon or other ranking stages.
    Engine dictionaries() throws IOException {
        Engine engine=new Engine(LocalRecords.userStore(context));
        if (LocalRecords.loadFailed()) warning="本地学习记录读取失败";
        try (InputStream lexicon=open("lexicon.tsv");
             InputStream bigram=open("bigram.tsv");
             InputStream usage=ModelAssets.optional(context,"frequency-zh.bin");
             InputStream common=ModelAssets.optional(context,"common.tsv")) {
            engine.load(lexicon,bigram,usage,common);
        }
        try (InputStream data=open("spellings.tsv")) { engine.loadSpellings(data); }
        catch (IOException unavailable) { }
        try (InputStream links=open("context.tsv"); InputStream words=open("words.tsv")) {
            engine.loadPrediction(links,words);
        } catch (IOException unavailable) { warning="扩展预测词库未加载"; }
        try (InputStream data=open("incomplete.tsv")) { engine.incompleteRanker=IncompleteRanker.read(data,false); }
        catch (IOException unavailable) { }
        try (InputStream data=open("chat.tsv")) { engine.loadChat(data); }
        catch (IOException unavailable) { }
        try (InputStream data=open("spoken.bin")) { engine.loadSpoken(data); }
        catch (IOException unavailable) { }
        try (InputStream data=open("dialogue-zh.bin")) { engine.loadDialogue(data); }
        catch (IOException unavailable) { }
        try (InputStream data=open("fields-zh.bin")) { engine.loadFields(data); }
        catch (IOException unavailable) { }
        try (InputStream data=open("chat-spellings.bin")) { engine.loadChatSpellings(data); }
        catch (IOException unavailable) { }
        try (InputStream data=open("chat-links.tsv")) { engine.loadLinks(data); }
        catch (IOException unavailable) { }
        try (InputStream data=open("classics.bin")) { engine.loadClassics(data); }
        catch (IOException unavailable) { }
        try (InputStream data=open("rare.tsv")) { engine.loadRare(data); }
        catch (IOException unavailable) { }
        engine.restorePhrases();
        PredictionUpdates.attach(context,null);
        return engine;
    }

    // Called under the same lock as the signed model rollback path.
    void models(Engine engine,int previous,int requested) throws IOException {
        neuralWarning=null;
        if ((requested & InputChoices.ZH_MODEL)==0) {
            retire(engine);
            return;
        }
        if (engine.neural==null) {
            try (InputStream data=open("daily-zh.bin")) { engine.loadDaily(data); }
            catch (IOException unavailable) { }
            try (InputStream data=open("aligned-zh.bin")) { engine.loadAligned(data); }
            catch (IOException unavailable) { }
            try (InputStream data=open("dialogue-split.onnx")) { engine.loadSegments(data); }
            catch (IOException unavailable) { }
            try (InputStream data=open("semantic-zh.bin")) { engine.loadSemantics(data); }
            catch (IOException unavailable) { }
            try (InputStream data=open("topics-zh.bin")) { engine.loadTopics(data); }
            catch (IOException unavailable) { }
            try (InputStream data=open("dialogue-next.bin")) { engine.loadContinuations(data); }
            catch (IOException unavailable) { }
            try (InputStream data=open("daily-zh-links.bin")) { engine.loadDailyLinks(data); }
            catch (IOException unavailable) { }
            try {
                Neural updated=ModelUpdates.open(context);
                engine.neural=updated!=null ? updated : ModelAssets.builtin(context);
            } catch (Exception | LinkageError failed) { warning=neuralWarning="神经模型未加载："+failed.getMessage(); }
        }
        if (engine.neural==null) return;
        if ((requested & InputChoices.ZH_NINE_MODEL)==0) engine.loadNineInitials(null);
        else if (previous<0 || (previous & InputChoices.ZH_NINE_MODEL)==0) {
            try (InputStream data=open("nine-initials.bin")) { engine.loadNineInitials(data); }
            catch (IOException unavailable) { }
            try (InputStream data=open("nine-order.bin")) { engine.loadNineOrder(data); }
            catch (IOException unavailable) { }
            try (InputStream data=open("nine-short.bin")) { engine.loadNineShort(data); }
            catch (IOException unavailable) { }
            try (InputStream data=open("nine-phrases.bin")) { engine.loadNinePhrases(data); }
            catch (IOException unavailable) { }
        }
    }

    static void retire(Engine engine) throws IOException {
        engine.loadDaily(null);
        if (engine.neural!=null) engine.neural.close();
        engine.neural=null;
    }

    ShapeIndex attach(Engine engine) {
        PredictionUpdates.attach(context,engine);
        PredictionFiles.attach(context,engine);
        engine.syncReviewed();
        ShapeIndex shapes=null;
        try (InputStream data=open("shapes.tsv")) { shapes=ShapeIndex.load(data); }
        catch (IOException unavailable) { }
        try (InputStream data=open("emoji.tsv")) { Emoji.loadCldr(data); }
        catch (IOException unavailable) { }
        Emoji.indexReadings(engine,ModelAssets.optional(context,"emoji-readings.tsv"));
        return shapes;
    }
}
