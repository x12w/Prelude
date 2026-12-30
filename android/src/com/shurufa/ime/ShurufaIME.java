package com.shurufa.ime;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InlineSuggestionsRequest;
import android.view.inputmethod.InlineSuggestionsResponse;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 输入法服务：把按键事件交给引擎，把候选/上屏结果交给编辑框。 */
public final class ShurufaIME extends InputMethodService implements KeyboardView.Listener {
    private static volatile KeyPredictor keyPredictor;
    private final KeyPredictor.State keyState = new KeyPredictor.State();
    private boolean textKeys;
    private int keyEpoch;
    // Direct English has no composing word. Keep only this keyboard's own
    // accepted prefix while key prediction is enabled. Never read the field.
    private String directKeys="";
    private static volatile Engine shared;         // 进程内共享，避免重复加载词库
    private static volatile String loadError = null;
    // The engine is process-wide. A replacement service must queue behind the previous
    // instance's accepted edits, last save and session reset, even on a rapid IME switch.
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private KeyboardView view;
    private final EditorActions editing = new EditorActions();
    private String input = "";
    private int cur = -1;   // 编辑输入串时的光标（在 input 里的位置）；-1 表示在末尾、不在编辑
    private List<Engine.Candidate> cands = new ArrayList<>();
    private boolean chinese = true;
    private boolean configured, inputViewStarted;
    private boolean fieldPrivacy = false;
    private EditorInfo assistEditor;
    private InputConnection assistConnection;
    private boolean verificationHint, assistBlocked, assistAtStart;
    private int verificationSession;
    private boolean secureField = false;   // 密码框：原样输入，不出候选、不纠错、不读上文、不学习
    private volatile boolean learnOk = true;        // 当前输入框是否允许学习（切换输入框时在主线程立即确定）
    // Learning is permitted only if it was enabled throughout the queued edit.
    // A quick off/on transition must not re-authorize an earlier deferred commit.
    private volatile int learningEpoch;
    private volatile int session = 0;               // 每次开始/结束输入加一，旧输入框的延迟结果不会写到新输入框
    private String enPrev = null;          // 英文：开始组合时固定的本句上文，只供候选排序
    private String enLastWord;
    private long lastOwnEdit;
    // Only an offset is retained. A direct commit may also replace a
    // composing span. Zero means there is no further movement to acknowledge.
    private static final int UNKNOWN_ADVANCE=Integer.MIN_VALUE;
    private int expectedAdvance=UNKNOWN_ADVANCE;

    private void noteOwnEdit() {
        lastOwnEdit=android.os.SystemClock.uptimeMillis();
        expectedAdvance=UNKNOWN_ADVANCE;
        if (fullHand!=null) fullHand.previewEdit();
    }

    private boolean wantPredRefresh = false;
    private boolean emptyTools, hasSelection, repeatReachedEnd;
    // 读编辑框、排队上屏、引擎查询是同一次过渡。等待期间不靠固定延时猜测是否有联想。
    private boolean editorPredictionQueued;
    private int activePrediction = -1;
    private final Runnable predFromEditor = new Runnable() { public void run() {
        editorPredictionQueued = false;
        predictFromEditor();
        finishIdleHold();
    } };

    private void cancelEditorPrediction() {
        main.removeCallbacks(predFromEditor);
        editorPredictionQueued = false;
    }

    private void scheduleEditorPrediction(long delay) {
        cancelEditorPrediction();
        editorPredictionQueued = true;
        main.postDelayed(predFromEditor, delay);
    }

    private boolean awaitingCandidates() {
        return fieldActive && chinese && !secureField && !emptyTools && !hasSelection && shared != null
                && (editorPredictionQueued || activePrediction == querySeq || !outQ.isEmpty()) && !privacyActive();
    }

    private void finishIdleHold() {
        if (input.isEmpty() && view != null && view.holding() && !awaitingCandidates()) view.showToolsNow();
    }
    private boolean dirty = false, englishDirty;
    private volatile int querySeq = 0;
    // 各输入法的选项（设置 › 输入法），每次开始输入时读取
    private boolean optEnTouch = true, optEnKeyLearning = true;
    private boolean optTouch = true, optWubiAuto4 = true, optWubiHint = true, optEnAuto = true, optEnCap = true, optEnPredict = true;

    private void readOptions() {
        SharedPreferences p = getSharedPreferences("settings", MODE_PRIVATE);
        optTouch = InputChoices.uses(p,"zh",InputChoices.KEYS);
        optEnTouch = InputChoices.uses(p,"en",InputChoices.KEYS);
        optEnDict = InputChoices.uses(p,"en",InputChoices.DICTIONARY);
        optEnKeyLearning = PredictionPrefs.enabled(p,"en",PredictionPrefs.KEY_LEARNING);
        optTools = p.getBoolean("typing_tools", true);
        optWubiAuto4 = p.getBoolean("wubi_auto4", true);
        optWubiHint = p.getBoolean("wubi_hint", true);
        optEnAuto = p.getBoolean("en_autocorrect", true);
        optEnCap = p.getBoolean("en_autocap", true);
        optEnPredict = optEnDict && InputChoices.option(p,"en",InputChoices.CANDIDATES);
        optEnEmoji = PredictionPrefs.enabled(p,"en","emoji_cand");
        optEnSymbol = PredictionPrefs.enabled(p,"en","symbol_cand");
        optEmojiCand = p.getBoolean("emoji_cand", true);
        optZhEn = optEnDict && p.getBoolean("zh_en_cand", true);
    }
    private boolean optEnEmoji=true, optEnSymbol=true, optEnDict=true;
    private boolean optEmojiCand = true;
    private boolean optZhEn = true;
    private String pendingLocal = "";   // 已选但未上屏的部分（主线程副本，不读引擎）
    private String candsFor = "";       // 当前候选对应的输入串
    private Runnable afterQuery = null; // 结果到达后要做的事（如空格上屏首选）
    // 输入方式：qwerty 全键拼音 / t9 九键拼音 / wubi 五笔 / hand 手写
    private String mode = "qwerty";
    private static volatile WubiTable wubi;
    private static volatile Handwriting.Readings handReadings;
    private int inkRequest = -1;
    private static volatile Handwriting hw;     // 旧的 Zinnia 识别，只在 CNN 加载失败时用
    private static volatile HwCnn cnn;          // 手写 CNN（与笔顺、连笔无关）
    private static volatile boolean wubiLoading, hwLoading;
    private Object waitingWubi;
    private boolean waitingStrokes;
    private static final int KIND_ENGINE = 0, KIND_WUBI = 1, KIND_HAND = 2, KIND_HAND_DONE = 3, KIND_EN = 4, KIND_EN_PRED = 5;
    private static volatile EnglishEngine en;
    private final InterestCatalog.Span enInterests=new InterestCatalog.Span();
    private String enWord = "";       // 正在输入的英文单词
    private int enCur = -1;           // 编辑英文单词时的光标（-1 表示在末尾）
    private boolean enAfterSpace, enPrivateSpan;
    private EnglishEdit enSpan;
    private EditorDeletion.Guard enAddedSpace;
    private LanguageEngine.Result enResult;
    private float[] enFirstKeys;
    private int languageEpoch;
    private boolean editorSeed;
    private String lastHw = "";   // 手写自动上屏的字（用户改选时替换它）
    private final Runnable hwTimeout = new Runnable() {
        public void run() { hwAutoCommit(); }
    };
    private int candKind = KIND_ENGINE;
    private List<String> simple = new ArrayList<>();   // 五笔 / 手写候选
    private List<String> simpleHints = new ArrayList<>();
    private String simpleSymbol;
    private String suggestedPinyin = "";   // 引擎当前的读音，九键原样上屏时仍用它
    private final PinyinLine pinyin = new PinyinLine(main, new Runnable() {
        public void run() {
            if (view != null && fieldActive && !secureField && cur < 0 && !input.isEmpty())
                view.setComposingOnly(pendingLocal + pinyin.text());
        }
    });

    static File userFile(android.content.Context c) { return new File(c.getFilesDir(), "user.tsv"); }

    static Engine engine() { return shared; }

    // 仅主线程拥有正在输入的拼音、已选分段和上屏队列。普通更新等这一段结束后一次切换。
    private static ShurufaIME live;
    private WordPack nextPack;
    private Neural nextNeural;
    private int nextBaseline = -1; // -1 表示只换词表，不替换排队中的模型

    static void installUpdate(final WordPack pack, final Neural model, final int baseline, final boolean urgent) {
        new Handler(Looper.getMainLooper()).post(new Runnable() { public void run() {
            ShurufaIME ime = live;
            if (ime == null) {
                worker.execute(new Runnable() { public void run() {
                    if (shared != null) shared.install(pack, model, baseline);
                    else if (model != null) model.close();
                } });
                return;
            }
            ime.nextPack = pack;
            if (baseline >= 0) {
                Neural replaced = ime.nextNeural;
                if (replaced != null && replaced != model) worker.execute(new Runnable() { public void run() { replaced.close(); } });
                ime.nextNeural = model;
                ime.nextBaseline = baseline;
            }
            ime.applyUpdateIfReady(urgent);
        } });
    }

    private void applyUpdateIfReady(boolean urgent) {
        if (nextPack == null || (!urgent && fieldActive && (!input.isEmpty() || !pendingLocal.isEmpty()
                || !outQ.isEmpty() || flushing || afterQuery != null))) return;
        WordPack pack = nextPack;
        Neural model = nextNeural;
        int baseline = nextBaseline;
        nextPack = null; nextNeural = null; nextBaseline = -1;
        worker.execute(new Runnable() { public void run() {
            if (shared!=null) shared.install(pack,model,baseline);
            else if (model!=null) model.close();
        } });
        if (!fieldActive || secureField || !chinese || candKind != KIND_ENGINE || view == null || writing()) return;
        boolean refreshPredictions = !cands.isEmpty() || view.showingCandidatesNow();
        ++querySeq;
        cands = new ArrayList<>();
        candsFor = "";
        if (!input.isEmpty()) update(getCurrentInputConnection());
        else if (refreshPredictions && outQ.isEmpty()) showPredictions();
        else refresh("");
    }

    // Settings, scheduled maintenance and the IME must not overwrite each other's snapshots.
    private static UserModel store;
    private static EnglishEngine englishStore;
    static RecordTransfer transfers(android.content.Context context) {
        return new RecordTransfer(userFile(context),enUserFile(context));
    }
    static synchronized UserModel userStore(android.content.Context context) {
        if (store == null) {
            store = new UserModel();
            try {
                transfers(context).load(store);
            } catch (java.io.IOException ex) { loadError = "本地学习记录读取失败"; }
        }
        return store;
    }

    // Settings may open before the first editor. Share the learned counts without
    // publishing a half-loaded English dictionary to the keyboard.
    static synchronized EnglishEngine englishStore(android.content.Context context) {
        userStore(context);
        if (englishStore==null) {
            englishStore=new EnglishEngine();
            englishStore.loadUser(enUserFile(context));
        }
        return englishStore;
    }

    private boolean fieldActive;
    private boolean optChinesePrediction = true;
    private boolean privateComposition;
    private boolean allowLearning() { return learnOk && !privateComposition && !privacyActive(); }

    // —— 输入习惯引擎（只存计数，见 InputHabits）——
    private static volatile InputHabits habits = new InputHabits();
    static File habitsFile(android.content.Context c) { return new File(c.getFilesDir(), "habits.txt"); }
    private int habitEpoch;
    private boolean habitAdapt() { return learnOk && getSharedPreferences("settings", MODE_PRIVATE).getBoolean("habit_adapt", true); }
    private boolean habitRecord() { return habitAdapt() && allowLearning() && !secureField; }

    /** 入队时只记本次选择和权限，编辑器接受上屏后才累计。关闭、清空、切换输入框都会让旧回执失效。 */
    private final class HabitReceipt {
        final int field, learning, epoch, keyboard, keysAtStart;
        final boolean allowed, t9, emoji, english;
        final InputHabits.Spelling style;
        boolean recordKeys;
        final StringBuilder codes = new StringBuilder();

        HabitReceipt() {
            field=session; learning=learningEpoch; epoch=habitEpoch;
            allowed=habitRecord(); t9=isT9(); emoji=emojiAt>=0; english=zhEnAt>=0;
            keyboard=keyMode(); keysAtStart=keyEpoch;
            recordKeys=allowed && keyboard!=0 && personalizedKeys();
            style=new InputHabits.Spelling();
        }

        // Never mutate a prefix kept for Backspace or a swipe restore. Keep
        // the original field's consent and key-learning epoch across picks.
        HabitReceipt(HabitReceipt prefix) {
            field=prefix.field; learning=prefix.learning; epoch=prefix.epoch;
            allowed=prefix.allowed; t9=prefix.t9; emoji=prefix.emoji; english=prefix.english;
            keyboard=prefix.keyboard; keysAtStart=prefix.keysAtStart;
            recordKeys=prefix.recordKeys;
            if (recordKeys) codes.append(prefix.codes);
            style=new InputHabits.Spelling(prefix.style);
        }

        boolean valid() {
            return allowed && fieldActive && field == session && learning == learningEpoch
                    && epoch == habitEpoch && habitRecord();
        }

        void include(Engine e, String in, Engine.Candidate c, int rank) {
            if (!allowed || c.prediction || c.isSymbol()) return;
            String code = in.substring(0, Math.min(in.length(), c.consumed));
            style.add(code, e.pinyinOf(c), c.corrected, c.completion, rank, t9);
            if (c.corrected || c.completion || ReviewHistory.sensitive(c.text)
                    || code.length()+codes.length() > 96) recordKeys = false;
            if (recordKeys) codes.append(code);
        }

        InputHabits.Receipt accepted() {
            if (!valid() || style.syllables == 0) return null;
            keyState.forgetReceipt();
            if (recordKeys && keysAtStart == keyEpoch && keyboard == keyMode() && personalizedKeys()) {
                keyState.accepted(keyboard, codes.toString(), habits);
                prepareKeys();
            }
            InputHabits.Receipt r=habits.commit(style.kind(), style.nonFirst ? 1 : 0, style.corrected, style.syllables, t9, emoji, english);
            habitChanged();
            return r;
        }
    }

    private HabitReceipt pendingHabit;
    private CompositionExit.Pick<HabitReceipt> lastPick;
    private boolean habitsDirty;

    private HabitReceipt continueHabit() {
        return pendingHabit==null ? new HabitReceipt() : new HabitReceipt(pendingHabit);
    }

    private void clearPicks() {
        pendingLocal="";
        pendingHabit=null;
        lastPick=null;
    }

    private void habitChanged() {
        habitsDirty = true;
        Engine e = shared;
        if (e != null && !e.privacy) {
            e.initialPreference = habits.initialPreference();
            e.initialKeyPreference = personalizedKeys() ? habits.initialKeyPreference() : 0;
            e.ninePreference = habits.ninePreference();
        }
        if (habits.events % 10 == 0) {
            saveHabits();
            if (e != null) applyPrefs(e);
        }
    }

    private void saveHabits() {
        if (!habitsDirty) return;
        habitsDirty = false;
        final InputHabits h = habits;
        final File f = habitsFile(this);
        worker.execute(new Runnable() { public void run() {
            synchronized (InputHabits.class) {
                if (h == habits) try { h.save(f); } catch (java.io.IOException ignored) { }
            }
        } });
    }

    // Serialize a reset with the IME's pending write, including when Settings is open by itself.
    static boolean clearLanguageHabits(android.content.Context context,boolean english) {
        ShurufaIME ime=live;
        File file=habitsFile(context);
        synchronized (InputHabits.class) {
            InputHabits source=ime==null && shared==null ? InputHabits.load(file) : habits;
            source.clearLanguage(english);
            try { source.save(file); } catch (java.io.IOException failed) { return false; }
        }
        TouchCalibration.clearLanguage(context.getSharedPreferences("settings",MODE_PRIVATE),english);
        if (ime!=null) {
            if (!english) {
                ime.habitEpoch++;
                if (shared!=null) ime.applyPrefs(shared);
            }
            if (ime.chinese!=english && !ime.extensionActive()) {
                ime.resetKeys();
                if (ime.fieldActive) ime.prepareKeys();
            }
        }
        return true;
    }

    static String keyModelStatus(boolean english) {
        if (resourceMask<0 || (resourceMask & InputChoices.KEY_MODEL)==0) return "首次打开键盘时加载";
        KeyPredictor downloaded=englishKeys;
        KeyPredictor keys=english && downloaded!=null ? downloaded : keyPredictor;
        return keys!=null && keys.available() ? "本机运行" : "模型不可用，使用基础判定";
    }

    /** 神经模型状态：正常返回 null，否则返回降级原因（设置页显示） */
    static String neuralStatus() {
        Engine e = shared;
        if (e == null) return null;
        Neural n = e.neural;
        if (n == null) return loadError != null ? loadError : "神经模型未加载";
        String err = n.lastError;
        if (err != null) return "推理出错，已退回基础候选：" + err;
        if (e.enhanceIncomplete && e.incompleteRanker == null) return "简拼增强未加载，沿用通用排序";
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        live = this;
        LanguagePacks.prepare(this);
        SpeechPacks.attach();
        SharedPreferences p=getSharedPreferences("settings",MODE_PRIVATE);
        configured=!InputChoices.primary(p).isEmpty();
        if (configured) PredictionUpdates.onUse(this);
        getSharedPreferences("settings", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(preferenceListener);
        loadClips();
        habits = InputHabits.load(habitsFile(this));
        mode = LanguagePacks.mode(this);
        if (InputChoices.managed(p)) chinese=!InputChoices.primary(p).equals("english");
        clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard != null) clipboard.addPrimaryClipChangedListener(clipListener);
        if (configured) ensureResources();
    }

    private static volatile int resourceMask=-1;
    private static volatile String englishRevision="";
    private static volatile KeyPredictor englishKeys;
    private ResourcePlan queuedResources;

    private final class ResourcePlan {
        final int mask;
        final String english;
        final boolean separateKeys;

        ResourcePlan(SharedPreferences prefs) {
            mask=InputChoices.resources(prefs);
            boolean keys=(mask & InputChoices.KEY_MODEL)!=0 && (!InputChoices.managed(prefs)
                    || InputChoices.uses(prefs,"en",InputChoices.KEYS));
            english=keys || (mask & InputChoices.EN)!=0 ? LanguagePacks.englishToken(ShurufaIME.this) : "";
            separateKeys=keys && !english.isEmpty();
        }

        boolean same(ResourcePlan other) {
            return other!=null && mask==other.mask && english.equals(other.english) && separateKeys==other.separateKeys;
        }

        boolean current() {
            return resourceMask==mask && english.equals(englishRevision) && separateKeys==(englishKeys!=null);
        }
    }

    private void ensureResources() {
        final SharedPreferences prefs=getSharedPreferences("settings",MODE_PRIVATE);
        final ResourcePlan plan=new ResourcePlan(prefs);
        if (plan.same(queuedResources) || queuedResources==null && plan.current()) return;
        queuedResources=plan;
        worker.execute(new Runnable() { public void run() {
            // Recheck both the selected components and the installed receipt.
            if (plan.same(new ResourcePlan(prefs))) {
                if (!plan.current()) load(plan);
                else loaded("");
            }
            main.post(new Runnable() { public void run() {
                if (queuedResources==plan) queuedResources=null;
            } });
        } });
    }

    private void replaceEnglish(ResourcePlan plan,boolean downloaded) throws java.io.IOException {
        boolean dictionary=(plan.mask & InputChoices.EN)!=0;
        EnglishArchive archive=downloaded ? LanguagePacks.readEnglish(this,plan.english)
                : new EnglishArchive(LanguagePacks.assets(this));
        EnglishEngine prepared=dictionary ? archive.open((plan.mask & InputChoices.EN_MODEL)!=0) : null;
        KeyPredictor next;
        try { next=downloaded && plan.separateKeys ? archive.openKeys() : null; }
        catch (java.io.IOException | RuntimeException | LinkageError error) {
            if (prepared!=null) prepared.loadDaily(null);
            throw error;
        }
        if (dictionary) {
            if (!Emoji.hasEnglishIndex()) try (InputStream data=getAssets().open("emoji-en.tsv")) {
                Emoji.loadEnglish(data);
            } catch (java.io.IOException ignored) { }
            EnglishEngine g=englishStore(this);
            g.adopt(prepared);
            g.privacy=!learnOk;
            englishOptions(g,getSharedPreferences("settings",MODE_PRIVATE));
            en=g;
        } else retireEnglishDictionary();
        swapEnglishKeys(next,downloaded ? plan.english : "");
    }

    private static void englishOptions(EnglishEngine g,SharedPreferences p) {
        g.correction=PredictionPrefs.enabled(p,"en","correction");
        g.preferChat=InputChoices.option(p,"en",InputChoices.CANDIDATES)
                && p.getBoolean(PredictionPrefs.key("en","prefer_chat"),true);
    }

    private static void retireEnglishDictionary() {
        EnglishEngine old=en;
        en=null;
        if (old!=null) old.adopt(new EnglishEngine());
    }

    private void swapEnglishKeys(KeyPredictor next,String revision) {
        KeyPredictor old=englishKeys;
        englishKeys=next;
        englishRevision=revision;
        if (old!=null) old.close();
        main.post(new Runnable() { public void run() {
            if (!chinese) {
                enFirstKeys=null;
                enResult=null;
                keyState.clear();
                if (fieldActive) prepareKeys();
            }
        } });
    }

    private void load(ResourcePlan plan) {
        int resources=plan.mask;
        long t0=System.currentTimeMillis();
        loadError=null;
        try {
            PredictionUpdates.interests(this);
            if (resourceMask<0 || ((resources^resourceMask) & (InputChoices.EN|InputChoices.EN_MODEL))!=0
                    || !plan.english.equals(englishRevision) || plan.separateKeys!=(englishKeys!=null)) {
                try {
                    if (plan.english.isEmpty()) replaceEnglish(plan,false);
                    else try { replaceEnglish(plan,true); }
                    catch (Exception | LinkageError damaged) {
                        LanguagePacks.englishFailed(getApplicationContext(),plan.english);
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
            if ((resources & InputChoices.KEY_MODEL)==0) {
                KeyPredictor old=keyPredictor;
                keyPredictor=null;
                if (old!=null) old.close();
            } else if (keyPredictor==null) {
                try { keyPredictor=new KeyPredictor(readAll(this.getAssets().open("keys.onnx"))); }
                catch (Exception | LinkageError unavailable) { keyPredictor=null; }
            }
            if (keyPredictor!=null && (resourceMask<0
                    || ((resourceMask^resources) & (InputChoices.ZH|InputChoices.KEY_MODEL))!=0)) {
                try (InputStream data=(resources & InputChoices.ZH)==0 ? null
                        : getAssets().open("daily-initials.bin")) {
                    keyPredictor.loadInitials(data);
                } catch (java.io.IOException ignored) { } // Independent neural prior remains usable.
            }
            if (resourceMask<0) {
                try (InputStream catalog=this.getAssets().open("emoji-catalog.tsv")) { Emoji.loadCatalog(catalog); }
                catch (java.io.IOException ignored) { }
            }
            if ((resources & InputChoices.ZH)!=0) loadChinese(resources);
            else if (shared!=null) {
                Engine old=shared;
                shared=null;
                shapes=null;
                old.loadDaily(null);
                if (old.neural!=null) old.neural.close();
            }
            resourceMask=resources;
            long ms=System.currentTimeMillis()-t0;
            loaded(loadError!=null ? loadError : "词库已加载（"+ms+"ms）");
        } catch (Exception | LinkageError err) {
            resourceMask=resources&~(InputChoices.ZH|InputChoices.ZH_MODEL|InputChoices.ZH_NINE_MODEL);
            loadError="加载失败："+err;
            main.post(new Runnable() { public void run() { if (fieldActive) refresh(loadError); } });
        }
    }

    static InputStream openFrequency(android.content.Context source) {
        try { return source.getAssets().open("frequency-zh.bin"); }
        catch (java.io.IOException ignored) { return null; }
    }

    // The same APK serves the keyboard and the settings preview. Only
    // share the immutable index, and release it when both engines go away.
    private static java.lang.ref.WeakReference<ExactWords> bundledExact = new java.lang.ref.WeakReference<>(null);

    static void attachExact(android.content.Context source, Engine engine) {
        synchronized (ExactWords.class) {
            ExactWords table = bundledExact.get();
            if (table == null) {
                java.io.File cache = null;
                try { cache = source.getCacheDir(); } catch (SecurityException ignored) {}
                try (InputStream in = BundledData.open(source.getAssets().open("exact-zh.bin"), cache)) {
                    table = new ExactWords(in);
                } catch (java.io.IOException ignored) { return; }
                bundledExact = new java.lang.ref.WeakReference<>(table);
            }
            engine.setExact(table);
        }
    }

    private static InputStream openCommon(android.content.Context source) {
        try { return BundledData.open(source.getAssets().open("common.tsv")); }
        catch (java.io.IOException ignored) { return null; } // 缺少补充表时使用基础词典。
    }

    private void loadChinese(int resources) throws java.io.IOException {
        boolean useModel=(resources & InputChoices.ZH_MODEL)!=0;
        Engine e=shared;
        boolean first=e==null;
        if (first) {
            e=new Engine(userStore(this));
            try (InputStream lexicon=BundledData.open(this.getAssets().open("lexicon.tsv"));
                 InputStream bigram=this.getAssets().open("bigram.tsv");
                 InputStream usage=openFrequency(this);
                 InputStream common=openCommon(this)) { e.load(lexicon,bigram,usage,common); }
            try (InputStream rules = this.getAssets().open("spellings.tsv")) { e.loadSpellings(rules); }
            catch (java.io.IOException ignored) { } // 内置适配损坏时仍能正常输入，签名词包也可独立提供规则。
            try (InputStream links = this.getAssets().open("context.tsv");
                 InputStream terms = this.getAssets().open("words.tsv")) {
                e.loadPrediction(links, terms);
            } catch (java.io.IOException err) { loadError = "扩展预测词库未加载"; }
            try (InputStream partial = this.getAssets().open("incomplete.tsv")) {
                e.incompleteRanker = IncompleteRanker.read(partial, false);
            } catch (java.io.IOException ignored) { } // 可选增强损坏时沿用通用排序，不影响主词典与神经模型。
            try (InputStream chat = this.getAssets().open("chat.tsv")) { e.loadChat(chat); }
            catch (java.io.IOException ignored) { } // 词表不匹配时使用普通词频。
            try (InputStream data=getAssets().open("spoken.bin")) { e.loadSpoken(data); }
            catch (java.io.IOException ignored) { } // 可选口语模型与旧版词典不匹配时沿用原解码。
            try (InputStream data=getAssets().open("dialogue-zh.bin")) { e.loadDialogue(data); }
            catch (java.io.IOException ignored) { } // 保留通用排序和原有口语候选。
            attachExact(this, e);
            try (InputStream data=getAssets().open("fields-zh.bin")) { e.loadFields(data); }
            catch (java.io.IOException ignored) { } // 场景增量可独立回退到原有对话模型。
            try (InputStream data=getAssets().open("chat-spellings.bin")) { e.loadChatSpellings(data); }
            catch (java.io.IOException ignored) { } // 主词典的九键、纠错仍可用。
            try (InputStream pairs = this.getAssets().open("chat-links.tsv")) { e.loadLinks(pairs); }
            catch (java.io.IOException ignored) { } // 缺失时仍有通用联想。
            try (InputStream prior = this.getAssets().open("sentence.bin")) { e.loadSentencePrior(prior); }
            catch (java.io.IOException ignored) { } // 缺少统计表时沿用原词频和整句重排。
            try (InputStream classics = this.getAssets().open("classics.bin")) { e.loadClassics(classics); }
            catch (java.io.IOException ignored) { } // 成语诗词属于独立补充资源。
            try (InputStream rare = BundledData.open(this.getAssets().open("rare.tsv"))) { e.loadRare(rare); }
            catch (java.io.IOException ignored) { }   // 生僻词补充表缺失时只是找不到生僻词
            e.restorePhrases();
            PredictionUpdates.attach(this, null);
        }
        // Only the decoder worker swaps live models. Do not re-read the
        // dictionary when another keyboard or an unrelated switch changes.
        synchronized (ModelUpdates.class) {
            if (useModel && e.neural==null) {
                try (InputStream data=getAssets().open("daily-zh.bin")) { e.loadDaily(data); }
                catch (java.io.IOException ignored) { } // Word ranking is optional.
                try (InputStream data=getAssets().open("aligned-zh.bin")) { e.loadAligned(data); }
                catch (java.io.IOException ignored) { } // Fallback to the ordinary decoding beam.
                try (InputStream data=getAssets().open("dialogue-split.onnx")) { e.loadSegments(data); }
                catch (java.io.IOException ignored) { } // 混拼切分失败时仍保留词典路径。
                try (InputStream data=getAssets().open("dialogue-next.bin")) { e.loadContinuations(data); }
                catch (java.io.IOException ignored) { } // 仍可使用通用词联想。
                try (InputStream data=getAssets().open("daily-zh-links.bin")) { e.loadDailyLinks(data); }
                catch (java.io.IOException ignored) { } // The scorer also works without the optional table.
                try {
                    Neural n=ModelUpdates.open(this);
                    if (n==null) n=new Neural(readAll(this.getAssets().open("model.onnx")),
                            new String(readAll(this.getAssets().open("vocab.txt")),"UTF-8"));
                    e.neural=n;
                } catch (Exception | LinkageError unavailable) {
                    loadError="神经模型未加载："+unavailable.getMessage();
                }
            } else if (!useModel) {
                e.loadDaily(null);
                if (e.neural!=null) e.neural.close();
                e.neural=null;
            }
            // Loading the nine-key encoder is independent of a layout switch.
            // It follows the set of enabled keyboards, on the decoder worker.
            if (useModel && e.neural!=null) {
                if ((resources & InputChoices.ZH_NINE_MODEL)==0) e.loadNineInitials(null);
                else if (first || resourceMask<0 || (resourceMask & InputChoices.ZH_NINE_MODEL)==0) {
                    try (InputStream data=getAssets().open("nine-initials.bin")) { e.loadNineInitials(data); }
                    catch (java.io.IOException ignored) { } // Ordinary nine-key paths still work.
                    try (InputStream data=getAssets().open("nine-order.bin")) { e.loadNineOrder(data); }
                    catch (java.io.IOException ignored) { } // Character scores remain available.
                    try (InputStream data=getAssets().open("nine-short.bin")) { e.loadNineShort(data); }
                    catch (java.io.IOException ignored) { } // Full decoder can be used at any length.
                    try (InputStream data=getAssets().open("nine-phrases.bin")) { e.loadNinePhrases(data); }
                    catch (java.io.IOException ignored) { } // Optional clause priors.
                }
            }
            applyPrefs(e);
            shared=e;
        }
        if (first) {
            PredictionUpdates.attach(this,e);
            e.syncReviewed();
            try (InputStream data=this.getAssets().open("shapes.tsv")) { shapes=ShapeIndex.load(data); }
            catch (java.io.IOException ignored) { shapes=null; }
            try (InputStream data=this.getAssets().open("emoji.tsv")) { Emoji.loadCldr(data); }
            catch (java.io.IOException ignored) { }
            InputStream aliases=null;
            try { aliases=this.getAssets().open("emoji-readings.tsv"); } catch (java.io.IOException ignored) { }
            Emoji.indexReadings(e,aliases);
        }
    }

    private void loaded(final String message) {
        main.post(new Runnable() {
            public void run() {
                if (!fieldActive || view == null || writing()) return;
                if (!toolCode.isEmpty()) { toolChanged(); return; }
                if (!chinese && !secureField && optEnDict) {
                    if (!enWord.isEmpty()) { enSuggest(); return; }
                    if (candKind==KIND_EN_PRED) { enPredict(enPrev); return; }
                }
                refresh(message);
                if (secureField || !chinese || extensionActive() || shared==null) return;
                InputConnection ic = getCurrentInputConnection();
                if (ic == null) return;
                if (!input.isEmpty() && !isShape()) update(ic);
                else predictFromEditor();
            }
        });
    }

    static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[1 << 16];
        int n;
        try (InputStream data = in) {
            while ((n = data.read(buf)) > 0) bo.write(buf, 0, n);
        }
        return bo.toByteArray();
    }

    private void applyPrefs(Engine e) {
        SharedPreferences p = getSharedPreferences("settings", MODE_PRIVATE);
        e.privacy = !learnOk;
        e.reviewFirst = !p.getBoolean("instant_learning", true);
        e.recordHistory = p.getBoolean("record_chinese", true);
        e.conversation.configure(e.privacy || e.reviewFirst || !e.recordHistory ? 0
                : p.getInt(ConversationWindow.PREF,0));
        e.offerStarters = p.getBoolean("predict_start", true);
        e.offerEmpty = p.getBoolean("predict_empty", e.offerStarters);
        e.offerNext = p.getBoolean("predict_next", true);
        e.offerCompletions = p.getBoolean("predict_complete", true);
        e.offerClassics = p.getBoolean("predict_classics", true);
        e.offerSymbols = p.getBoolean("symbol_cand", true);
        optChinesePrediction = e.offerNext;
        e.alpha = InputChoices.uses(p,"zh",InputChoices.CANDIDATES) ? 0.3 : 0.0;
        e.enhanceIncomplete = p.getBoolean("incomplete_rank", true);
        e.preferChat = p.getBoolean("prefer_chat", true);
        e.correction = p.getBoolean("correction", true);
        InputHabits h = !e.privacy && p.getBoolean("habit_adapt", true) ? habits : new InputHabits();
        double fd = h.fuzzyDelta();
        e.initialPreference = h.initialPreference();
        e.initialKeyPreference = p.getBoolean("instant_learning", true) ? h.initialKeyPreference() : 0;
        e.ninePreference = h.ninePreference();
        e.fuzzyPenaltyParsable = 8.0 + fd;
        e.fuzzyPenaltyBroken = 5.0 + fd * 0.6;
        EnglishEngine g = en;
        if (g != null) { g.privacy = e.privacy; englishOptions(g,p); }
    }

    @Override
    public View onCreateInputView() {
        if (fullHand!=null) fullHand.showPreview(null,-1,-1);
        clearInline();
        view = new KeyboardView(this, this);
        view.setPaste(freshPaste);
        view.setChinese(chinese);
        view.setMode(mode);
        refresh(shared == null ? "正在加载词库…" : "");
        // 根布局：全屏手写时在键盘上方加一层透明书写区（见 FullHand）
        fullHand = new FullHand(this, view);
        fullHand.configured(configured);
        fullHand.setHost(new FullHand.Host() { public void dockFloating() {
            if (view.useSplit()) setSplitPosition(false);
            else { floatOverride = Boolean.FALSE; applyFloating(); }
        } });
        view.setShapeListener(new Runnable() { public void run() { updateOverlay(); } });
        updateOverlay();
        return fullHand.root();
    }

    private FullHand fullHand;

    private boolean previewReady;
    private int previewStart=-1, previewEnd=-1;

    private void clearPreview() {
        previewReady=false;
        previewStart=previewEnd=-1;
        if (fullHand!=null) fullHand.showPreview(null,-1,-1);
    }

    private void syncPreview() {
        if (fullHand==null) return;
        InputConnection ic=getCurrentInputConnection();
        boolean allow=(fullHand.isFloating() || landscapePreview()) && previewReady && inputViewStarted && pasteWindow
                && configured && sameEditor(ic) && assistEditor.inputType!=InputType.TYPE_NULL
                && !secureField && !assistBlocked && !verificationHint && !inlineOffered && !privacyActive()
                && getSharedPreferences("settings",MODE_PRIVATE).getBoolean("float_preview",true);
        fullHand.showPreview(allow ? ic : null,previewStart,previewEnd);
    }

    private void updateOverlay() { if (fullHand != null) fullHand.update(secureField); }

    // 悬浮键盘：设置里常开，或"横屏时自动悬浮"；工具栏按钮临时切换（本次方向内有效，转屏后按设置重新判断）
    private Boolean floatOverride = null;
    private boolean landscapePreview() {
        return view!=null && !view.isFullHand()
                && getResources().getConfiguration().orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE
                && getSharedPreferences("settings",MODE_PRIVATE).getBoolean("float_preview",true);
    }
    private void setSplitPosition(boolean floating) {
        getSharedPreferences("settings",MODE_PRIVATE).edit().putInt(KeyboardSplit.POSITION,
                floating ? KeyboardSplit.MOVABLE : KeyboardSplit.ATTACHED).apply();
    }
    private boolean floatActive() {
        if (view == null || view.isFullHand()) return false;
        if (floatOverride != null) return floatOverride;
        SharedPreferences p = getSharedPreferences("settings", MODE_PRIVATE);
        boolean land = getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        return p.getBoolean("float_on", false) || (land && p.getBoolean("float_landscape", false));
    }
    private void applyFloating() {
        if (fullHand == null) return;
        view.syncSplitSource();
        boolean on = view.useSplit() || floatActive();
        fullHand.setFloating(on);
        syncPreview();
        updateFullscreenMode();
        if (view != null) view.invalidate();
    }

    @Override
    public void onComputeInsets(Insets out) {
        super.onComputeInsets(out);
        if (fullHand != null) fullHand.insets(out);
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        if (view != null && view.isFullHand()) return false;   // 横屏也不进系统全屏编辑框，书写层自己覆盖
        if (floatActive()) return false;                         // 悬浮键盘：不进系统全屏编辑框
        if (view!=null && view.useSplit()) return false;
        if (landscapePreview()) return false; // 同一行预览，无需系统再打开全屏提取框
        return super.onEvaluateFullscreenMode();
    }

    private boolean rebuildingView;

    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        rebuildingView=true;
        try { super.onConfigurationChanged(c); }
        finally { rebuildingView=false; }
        floatOverride = null;
        applyFloating();
        updateOverlay();
    }

    // Android can call for a spec before onStartInputView. Keep only the editor
    // identity, never the suggestion contents. The provider owns the actual fill.
    private EditorInfo inlineEditor;
    private InputConnection inlineConnection;
    private int inlineGeneration;
    private boolean inlineOffered;

    private void clearInline() {
        ++inlineGeneration;
        if (fullHand!=null) fullHand.clearInline();
    }

    private void stopInline() {
        inlineEditor=null;
        inlineConnection=null;
        boolean offered=inlineOffered;
        inlineOffered=false;
        clearInline();
        if (offered) syncPreview();
    }

    private static boolean password(EditorInfo info) {
        int cls=info.inputType & InputType.TYPE_MASK_CLASS;
        int var=info.inputType & InputType.TYPE_MASK_VARIATION;
        return cls==InputType.TYPE_CLASS_TEXT && (var==InputType.TYPE_TEXT_VARIATION_PASSWORD
                || var==InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || var==InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
                || cls==InputType.TYPE_CLASS_NUMBER && var==InputType.TYPE_NUMBER_VARIATION_PASSWORD;
    }

    private boolean inlineAllowed(EditorInfo editor) {
        if (!configured || editor==null || password(editor) || (editor.imeOptions & 0x1000000)!=0) return false;
        String hint=editor.hintText==null ? "" : editor.hintText.toString();
        if (VerificationCode.protectedHint(hint) || FreshPaste.secret(hint) && !VerificationCode.marked(hint))
            return false;
        SharedPreferences p=getSharedPreferences("settings",MODE_PRIVATE);
        return p.getBoolean("inline_autofill",true) && !p.getBoolean("privacy",false);
    }

    @Override public void onStartInput(EditorInfo info, boolean restarting) {
        resetDeletion();
        clearPreview();
        super.onStartInput(info,restarting);
        if (!restarting) inputViewStarted=false;
        if (inlineEditor!=info) stopInline();
        else clearInline();
    }

    @Override public void onFinishInputView(boolean finishingInput) {
        leaveVoice();
        deleteViewGeneration++;
        if (view!=null) view.cancelTouch();
        anotherEdit();
        clearPreview();
        // Finishing the editor itself can mean that focus has moved to
        // another field. Only a hide of this editor is a keyboard action.
        if (!finishingInput) settleHiddenKeyboard();
        inputViewStarted=false;
        stopInline();
        pasteWindow=false;
        hidePaste(false);
        super.onFinishInputView(finishingInput);
    }

    @Override public InlineSuggestionsRequest onCreateInlineSuggestionsRequest(android.os.Bundle extras) {
        stopInline();
        EditorInfo field=getCurrentInputEditorInfo();
        if (android.os.Build.VERSION.SDK_INT<30 || !inlineAllowed(field)) return null;
        try {
            InlineSuggestionsRequest spec=InlineAutofill.request(this);
            inlineEditor=field;
            inlineConnection=getCurrentInputConnection();
            return spec;
        } catch (RuntimeException unavailable) { return null; }
    }

    private boolean currentInline(int generation, int epoch) {
        return generation==inlineGeneration && session==epoch && inlineEditor!=null && inlineEditor==assistEditor
                && inlineEditor==getCurrentInputEditorInfo() && inlineConnection!=null
                && inlineConnection==getCurrentInputConnection() && !assistBlocked && !hasSelection
                && fullHand!=null && pasteIdle() && inlineAllowed(inlineEditor);
    }

    @Override public boolean onInlineSuggestionsResponse(InlineSuggestionsResponse response) {
        clearInline();
        if (android.os.Build.VERSION.SDK_INT<30) return false;
        if (InlineAutofill.empty(response)) return true;
        final int generation=inlineGeneration, epoch=session;
        if (!currentInline(generation,epoch)) return false;
        try {
            inlineOffered=InlineAutofill.show(fullHand,view,response,
                    new java.util.function.BooleanSupplier() {
                        public boolean getAsBoolean() { return currentInline(generation,epoch); }
                    },new Runnable() { public void run() { stopInline(); } });
            syncPreview();
            return inlineOffered;
        } catch (RuntimeException unavailable) { clearInline(); return false; }
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        inputViewStarted=true;
        showEditor(info);
    }

    private void showEditor(EditorInfo info) {
        leaveVoice();
        resetDeletion();
        clearPreview();
        SharedPreferences choices=getSharedPreferences("settings",MODE_PRIVATE);
        String primary=InputChoices.primary(choices);
        configured=!primary.isEmpty();
        if (fullHand!=null) fullHand.configured(configured);
        if (!configured) {
            fieldActive=false;
            ++querySeq;
            session++;
            outQ.clear();
            stopInline();
            leaveLanguage();
            hidePaste(false);
            cancelEditorPrediction();
            return;
        }
        ensureResources();
        if (inlineEditor!=info) stopInline();
        else clearInline();
        clearTool();
        resetKeys();
        hidePaste(false);
        pasteWindow = true;
        fieldActive = true;
        leaveLanguage();
        learningEpoch++;
        lastOwnEdit = -1000; expectedAdvance=UNKNOWN_ADVANCE; wantPredRefresh = false;
        emptyTools = false;
        repeatReachedEnd = false;
        editing.reset();
        hasSelection = info.initialSelStart != info.initialSelEnd;
        privateComposition = false;
        int cls = info.inputType & InputType.TYPE_MASK_CLASS;
        int var = info.inputType & InputType.TYPE_MASK_VARIATION;
        boolean password = password(info);
        // 有些应用的密码框没有声明密码类型：提示文字像密码/验证码时也按隐私处理（不学习、不记录），但仍显示候选
        CharSequence hint = info.hintText;
        String hs = hint == null ? "" : hint.toString().toLowerCase();
        boolean hintSecret = FreshPaste.secret(hs) || hs.contains("密码") || hs.contains("口令") || hs.contains("验证码") || hs.contains("password")
                || hs.contains("passcode") || hs.matches(".*\\bpin\\b.*") || hs.contains("cvv") || hs.contains("安全码");
        // 隐私：密码框、应用要求不学习（如无痕模式）时自动开启
        fieldPrivacy = password || hintSecret || (info.imeOptions & 0x1000000 /* IME_FLAG_NO_PERSONALIZED_LEARNING (API 26) */) != 0;
        secureField = password;
        verificationHint = VerificationCode.marked(hs);
        assistBlocked = password || (info.imeOptions & 0x1000000)!=0
                || hintSecret && !verificationHint || VerificationCode.protectedHint(hs);
        assistEditor = info;
        assistConnection=getCurrentInputConnection();
        assistAtStart=info.initialSelStart<=0 && info.initialSelEnd<=0;
        if (assistBlocked) verificationBoundary();
        textKeys = cls == InputType.TYPE_CLASS_TEXT && var != InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                && var != InputType.TYPE_TEXT_VARIATION_URI;
        if (clipEnabled()) {
            SharedPreferences pref = getSharedPreferences("settings", MODE_PRIVATE);
            if (privacyActive() || pref.getBoolean("clip_private", false))
                clipBoundary(privacyActive());
        }
        session++;
        outQ.clear();
        handGrid = null;
        main.removeCallbacks(hwTimeout);
        enPrev = null;
        clearEnglishContext();
        editorSeed=!privacyActive();
        learnOk = !privacyActive();
        // 学习权限在主线程立即生效（不等引擎队列），提交和写入时再按入队时的快照核对
        Engine e0 = shared;
        if (e0 != null) applyPrefs(e0);
        else { EnglishEngine g0 = en; if (g0 != null) g0.privacy = !learnOk; }
        boolean wantChinese = !(password || cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE
                || var == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS || var == InputType.TYPE_TEXT_VARIATION_URI);
        boolean useRaw=password || cls==InputType.TYPE_CLASS_NUMBER || cls==InputType.TYPE_CLASS_PHONE;
        chinese = InputChoices.managed(choices)
                ? !useRaw && !"english".equals(primary) && (wantChinese || !InputChoices.uses(choices,"en"))
                : wantChinese && !choices.getBoolean("start_english",false);
        mode = LanguagePacks.mode(this);
        ensureModeData();
        if (view != null) {
            view.setSecure(secureField);
            view.setChinese(chinese);
            view.setMode(mode);
            view.hidePanel();
            view.clearInk();
            view.showToolsNow();
            if (cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE) view.showNumbers();
        }
        previewStart=info.initialSelStart; previewEnd=info.initialSelEnd;
        previewReady=true;
        applyFloating();
        simple = new ArrayList<>();
        candKind = KIND_ENGINE;
        enWord = ""; enCur = -1; enSpan=null; enAddedSpace=null;
        enAfterSpace = enPrivateSpan = false;
        enResult=null;
        if (!clipFile().exists()) { clips.clear(); clipTimes.clear(); } // 设置页清空过
        expireClips();
        resetComposing();
        readOptions();
        if (!chinese && !secureField && textKeys) enMaybeCapitalize(getCurrentInputConnection());
        SharedPreferences settings = getSharedPreferences("settings", MODE_PRIVATE);
        if (privacyActive() || settings.getBoolean("paste_private",false)) pasteBoundary(privacyActive());
        captureClip(true);
        final String pkg = info.packageName;
        worker.execute(new Runnable() { public void run() {
            Engine current = shared;
            if (current != null) { applyPrefs(current); current.resetSession(pkg); current.syncReviewed(); }
        } });
        if (view != null) view.setFeedback(getSharedPreferences("settings", MODE_PRIVATE).getInt("vib", 2),
                getSharedPreferences("settings", MODE_PRIVATE).getInt("vib_mode", 0),
                getSharedPreferences("settings", MODE_PRIVATE).getBoolean("key_sound", false));
        refresh(secureField ? "密码输入：原样上屏，不显示候选" : fieldPrivacy ? "隐私模式：本次输入不学习" : "");
        enLastWord=null;
        cancelEditorPrediction();
        if (!secureField && chinese && LanguageProfile.get(mode)!=null) beginLanguage();
        else if (!secureField) scheduleEditorPrediction(0);   // 新输入框尽早同步上文，不在打开动画后再切换顶栏
    }

    @Override
    public void onFinishInput() {
        confirmDeletion(true);
        resetDeletion();
        clearPreview();
        editing.reset();
        inputViewStarted=false;
        leaveLanguage();
        stopInline();
        super.onFinishInput();
        assistEditor = null;
        assistConnection=null;
        if (assistBlocked) verificationBoundary();
        pasteWindow = false;
        if (privacyActive()) pasteBoundary(false);
        else hidePaste(false);
        clearTool();
        resetKeys();
        closeMore();
        pinyin.clear();
        suggestedPinyin = "";
        if (privacyActive() && clipEnabled()) clipBoundary(false);
        fieldActive = false;
        enResult=null; enPrivateSpan=false; enWord=""; enPrev=null; enSpan=null; enAddedSpace=null;
        clearEnglishContext();
        privateComposition = false;
        cancelEditorPrediction();
        enLastWord=null;
        worker.execute(new Runnable() { public void run() { if (shared != null) shared.resetSession(""); } });
        session++;
        outQ.clear();
        handGrid = null;
        main.removeCallbacks(hwTimeout);
        waitingWubi=null;
        waitingStrokes=false;
        input = "";
        clearPicks();
        afterQuery = null;
        ++querySeq;
        cands = new ArrayList<>();
        applyUpdateIfReady(false);
        saveIfDirty();
    }

    private void saveIfDirty() {
        saveHabits();
        if (!dirty && !englishDirty) return;
        final UserModel chineseRecords=dirty ? store : null;
        final EnglishEngine englishRecords=englishDirty ? englishStore : null;
        dirty=englishDirty=false;
        worker.execute(new Runnable() {
            public void run() {
                if (chineseRecords!=null) try { chineseRecords.save(userFile(ShurufaIME.this)); }
                catch (Exception ignored) { }
                if (englishRecords!=null) try { englishRecords.save(enUserFile(ShurufaIME.this)); }
                catch (Exception ignored) { }
            }
        });
    }

    // ================= U 拆字、V 数字工具和日期快捷候选 =================

    private static volatile ShapeIndex shapes;
    private boolean optTools = true;
    private String toolCode = "", numberRun = "";
    private int toolCaret=-1;
    private boolean numberOverflow;

    private void resetNumber() {
        numberRun = "";
        numberOverflow = false;
    }
    private List<String> toolValues = new ArrayList<>(), shortcuts = new ArrayList<>();
    private int shortcutAt = -1;
    private String shortcutFor = "", shortcutNumber = "";

    private boolean toolsAllowed() {
        return optTools && fieldActive && textKeys && chinese && !secureField && !privacyActive()
                && !isShape() && !isHand();
    }

    private void clearTool() {
        toolCaret=-1;
        shortcutAt = -1;
        shortcuts = new ArrayList<>();
        shortcutFor = shortcutNumber = "";
        resetNumber();
        if (toolCode.isEmpty()) return;
        boolean numeric = toolCode.charAt(0)=='v';
        toolCode = "";
        toolValues = new ArrayList<>();
        if (view != null) {
            view.setUtility("");
            if (numeric || view.isSymbols()) view.hidePanel();
        }
    }

    private void drawTool() {
        if (view == null || toolCode.isEmpty()) return;
        String mode = toolCode.substring(0,1);
        view.setUtility(mode);
        String shown = toolCode;
        if (toolCode.equals("u")) shown = I18n.t("u   横h  竖s  撇p  捺n  折z   ·   木木 mumu");
        if (toolCode.equals("v")) shown = I18n.t("v   计算  ·  日期  ·  时间  ·  数字大写");
        view.setState(shown, toolValues, null, false);
        view.setComposeCursor(toolCaret);
        view.setHighlightFirst(true);
        view.setPrivacy(false);
    }

    private void toolChanged() {
        cancelEditorPrediction();
        ++querySeq;
        closeMore();
        activePrediction = -1;
        shortcutAt = -1;
        zhEnAt = emojiAt = -1;
        cands = new ArrayList<>();
        candsFor = "";
        resetNumber();
        afterQuery = null;
        toolValues = SpecialInput.values(toolCode, shapes, java.time.LocalDateTime.now());
        drawTool();
    }

    private void commitTool(String text) {
        clearTool();
        resetComposing();
        enLastWord = null;
        keyState.clear();
        emitAccepted(text,refreshContext);
        refresh("");
    }

    private boolean toolKey(String code) {
        if (toolCode.isEmpty()) {
            if (!(code.equals("u") || code.equals("v")) || !toolsAllowed() || !mode.equals("qwerty")
                    || !input.isEmpty() || !pendingLocal.isEmpty() || cur >= 0) return false;
            resetKeys();
            toolCode = code;
            toolChanged();
            if (code.equals("v") && view!=null) view.showNumbers();
            return true;
        }
        if (!toolsAllowed()) { clearTool(); return false; }
        if ("DEL".equals(code) || "CLEAR".equals(code)) {
            if ("DEL".equals(code) && toolCaret>=0 && toolCode.length()>1) {
                if (toolCaret>1) {
                    toolCode=toolCode.substring(0,toolCaret-1)+toolCode.substring(toolCaret);
                    toolCaret--;
                    toolChanged();
                }
                return true;
            }
            if (toolCode.length() == 1 || "CLEAR".equals(code)) {
                clearTool();
                repeatReachedEnd = true;
                refreshContext.run();
                refresh("");
            } else {
                toolCode = toolCode.substring(0,toolCode.length()-1);
                toolChanged();
            }
            return true;
        }
        if (code.equals("SPACE") || code.equals("ACCEPT_TOOL") || code.equals("ENTER")) {
            String value = code.equals("ENTER") || code.equals("SPACE") && toolCode.length()==1 || toolValues.isEmpty()
                    ? toolCode : toolValues.get(0);
            commitTool(value);
            return true;
        }
        if (code.equals("NUM") || code.equals("SYM") || code.equals("SHIFT")) return false;
        String next = SpecialInput.normalize(code);
        if (code.length()==1 && code.charAt(0)>='a' && code.charAt(0)<='z'
                && !(code.equals("x") && toolCode.charAt(0)=='v' && toolCode.length()>1
                && Character.isDigit(toolCode.charAt(toolCode.length()-1)))) next = code;
        if (toolCode.startsWith("u") && (code.equals("'") || code.equals("LIT:'"))) next = "'";
        if (!next.isEmpty()) {
            if (toolCode.length() >= DecimalExpression.MAX+1) {
                // An overlong expression must never be evaluated after silently dropping keys.
                commitTool(toolCode + next);
                return true;
            }
            if (toolCaret<0) toolCode += next;
            else {
                toolCode=toolCode.substring(0,toolCaret)+next+toolCode.substring(toolCaret);
                toolCaret+=next.length();
            }
            toolChanged();
            return true;
        }
        // Preserve a literal English word or unfinished code when the user switches modes.
        commitTool(toolCode);
        return false;
    }

    private void addShortcuts(List<String> labels, List<String> badges) {
        shortcutAt = -1;
        if (!toolsAllowed() || !pendingLocal.isEmpty() || hasSelection || cur>=0) return;
        List<String> formats;
        if (!input.isEmpty() && input.equals(candsFor)) {
            String spelling = input.replace("'","");
            if (isT9()) spelling = SpecialInput.t9Clock(Engine.toT9(spelling));
            formats = SpecialInput.clock(spelling,java.time.LocalDateTime.now());
            if (formats.isEmpty()) return;
            // Keep the ordinary first choice and do not crowd out frequent two-initial words.
            boolean brief = spelling.length()==2 || isT9();
            shortcutAt = Math.min(labels.size(),brief ? 3 : 1);
            formats = formats.subList(0,Math.min(brief ? 1 : 2,formats.size()));
        } else if (input.isEmpty() && !numberRun.isEmpty()) {
            formats = SpecialInput.suffixes(numberRun);
            if (formats.isEmpty()) return;
            shortcutAt = 0;
        } else return;
        shortcuts = new ArrayList<>(formats);
        shortcutFor = input;
        shortcutNumber = numberRun;
        labels.addAll(shortcutAt,shortcuts);
        for (int i=0; i<shortcuts.size(); i++) badges.add(shortcutAt,"");
    }

    private int mapShortcut(InputConnection ic,int index) {
        if (shortcutAt<0 || index<shortcutAt) return index;
        if (index >= shortcutAt+shortcuts.size()) return index-shortcuts.size();
        if (!toolsAllowed() || !input.equals(shortcutFor) || hasSelection || !numberRun.equals(shortcutNumber)) return -1;
        if (!shortcutNumber.isEmpty()) {
            CharSequence before = ic.getTextBeforeCursor(shortcutNumber.length(),0);
            if (before==null || !before.toString().equals(shortcutNumber)) {
                clearTool();
                refreshContext.run();
                refresh("");
                return -1;
            }
        }
        commitTool(shortcuts.get(index-shortcutAt));
        return -1;
    }

    // Keep only the numeric keys just accepted in this editor. Arbitrary
    // clipboard/context text never enters the arithmetic parser.
    private void numberAccepted(String code) {
        if (!toolsAllowed() || !input.isEmpty() || !toolCode.isEmpty() || hasSelection
                || code.length()!=1 || "0123456789+-*/:%.()=×÷".indexOf(code.charAt(0))<0) {
            resetNumber();
            return;
        }
        if (numberOverflow) return;
        if (numberRun.length() >= DecimalExpression.MAX) {
            numberRun = "";
            numberOverflow = true;
            return;
        }
        numberRun += code;
    }

    // A downloaded keyboard owns a separate composing buffer, worker ticket and transient dialog.
    private LanguageSession extension;
    private boolean extensionActive() {
        return extension != null && chinese && !secureField && extension.profile.mode.equals(mode);
    }

    /** Do not cancel the field's ordered output queue. A conversion may still
     * belong to the previous keyboard, but must never seed a new session. */
    private void languageBoundary() {
        languageEpoch++;
        editorSeed=false;
        cancelEditorPrediction();
        resetKeys();
        closeMore();
        enPrev=enLastWord=lastHw=null;
        clearEnglishContext();
        enAfterSpace=false; enAddedSpace=null;
        enResult=null;
        if (view!=null) {
            view.setRecentEmoji(null);
            view.setRecentKaomoji(null);
            if (view.isEmoji()) view.hidePanel();
        }
        final EditorInfo info=getCurrentInputEditorInfo();
        final String app=info==null ? "" : info.packageName;
        worker.execute(new Runnable() { public void run() {
            if (shared!=null) shared.resetSession(app);
        } });
    }

    private void leaveLanguage() {
        if (extension != null) { extension.boundary(); extension=null; }
    }

    private void beginLanguage() {
        leaveLanguage();
        LanguageProfile p=LanguageProfile.get(mode);
        if (p==null || !chinese || secureField) return;
        extension=new LanguageSession(p,getSharedPreferences("settings",MODE_PRIVATE));
        ++querySeq;
        cancelEditorPrediction();
        pinyin.clear();
        zhEnAt=emojiAt=shortcutAt=-1;
        activePrediction=-1;
        seedLanguage();
        queryLanguage(true);
    }

    private void seedLanguage() {
        if (extension!=null && editorSeed && !privacyActive() && textKeys && !hasSelection
                && fieldActive && outQ.isEmpty()) {
            InputConnection ic=getCurrentInputConnection();
            CharSequence before=ic==null ? null : ic.getTextBeforeCursor(WordContext.CHARACTERS,0);
            if (before!=null && before.length()>0)
                extension.previous.addAll(WordContext.words(extension.profile.code,before.toString()));
        }
    }

    private void queryLanguage(boolean initial) {
        if (!extensionActive() || !fieldActive) return;
        final LanguageSession current=extension;
        final int field=session;
        boolean personal=!privacyActive() && !current.privateSpan && !hasSelection && textKeys;
        current.request(this,main,new Runnable() { public void run() {
            if (field==session && current==extension && extensionActive() && fieldActive) drawLanguage();
        } }, !emptyTools && !hasSelection, personal, personal && current.enabled("emoji_cand"),
                personal && current.enabled("touch_prior"),initial);
    }

    private void drawLanguage() {
        if (view==null || !extensionActive()) return;
        LanguageSession current=extension;
        shortcutAt=-1;
        ArrayList<String> labels=new ArrayList<>(current.result.words);
        if (!numberRun.isEmpty() && current.raw.isEmpty()) {
            labels.clear();
            addShortcuts(labels,new ArrayList<String>());
        }
        if (emptyTools || hasSelection) labels.clear();
        view.setState(current.display(),labels,null,
                (current.loading || current.conversions>0) && !hasSelection && !emptyTools);
        view.setComposeCursor(current.caret);
        view.setHighlightFirst(!current.raw.isEmpty());
        view.setPrivacy(privacyActive());
        if (view.isMore()) {
            if (current.loading || current.conversions>0) view.waitForMore();
            else if (labels.isEmpty()) closeMore();
            else languageMore();
        }
    }

    private void languageMore() {
        if (view==null || !extensionActive() || extension.loading || extension.result.words.isEmpty()) return;
        showLanguageMore(extension.result);
    }

    private void showLanguageMore(LanguageEngine.Result r) {
        if (r.emojis.isEmpty())
            view.showMore(java.util.Collections.singletonList("全部"),
                    java.util.Collections.<List<String>>singletonList(r.words),0,true,false);
        else view.showMore(java.util.Arrays.asList("全部","表情"),
                java.util.Arrays.<List<String>>asList(r.words,r.emojis),0,true,false);
    }

    private void languageText(InputConnection ic) {
        if (outQ.isEmpty() && ic!=null) {
            writeMirror(ic,extension.display(),extension.caret);
            if (extension.raw.isEmpty()) ic.finishComposingText();
        }
        queryLanguage(extension.raw.isEmpty());
    }

    private void languageCommit(final String word,boolean selected,final boolean space,boolean suggest) {
        final LanguageSession current=extension;
        if (current==null || word.isEmpty()) return;
        final boolean emoji=current.result.emojis.contains(word),literal=current.result.literal(word);
        final String dictionary=current.result.known.get(word);
        final boolean record=selected && (emoji || !literal && dictionary!=null);
        final int advance=outQ.isEmpty() && !literal && !hasSelection
                ? word.length()+(space ? 1 : 0)-current.display().length() : UNKNOWN_ADVANCE;
        final int field=session,epoch=learningEpoch,memory=current.memoryEpoch;
        final boolean personal=allowLearning() && !current.privateSpan && textKeys;
        final ExpressionHistory.Selection selection=emoji ? expressionSelection() : null;
        String replacing=literal && !emoji && outQ.isEmpty() ? current.display() : null;
        current.clear();
        emptyTools=false;
        if (view!=null && view.isMore()) view.waitForMore();
        emitTyped(word+(space ? " " : ""),replacing,new Runnable() { public void run() {
            if (!fieldActive || current!=extension || field!=session) return;
            expectedAdvance=advance;
            boolean allowed=personal && epoch==learningEpoch && allowLearning();
            boolean track=allowed && record && memory==current.memoryEpoch && current.learn();
            LearnedEdit edit=track ? new LearnedEdit(word,word+(space ? " " : ""),null) : null;
            if (edit!=null && !edit.confirmed) allowed=false;
            if (emoji && allowed) noteExpression(word,false,selection);
            LanguageSession.Receipt accepted=current.accepted(dictionary==null ? word : dictionary,
                    track,literal,space,allowed);
            if (edit!=null) edit.language=accepted;
        } });
        if (suggest) queryLanguage(false);
        else drawLanguage();
    }

    private void languageConvert(final LanguageSession current) {
        if (!current.loading) {
            String text=current.result.conversion;
            languageCommit(text.isEmpty() ? current.display() : text,false,false,true);
            return;
        }
        final int field=session, epoch=learningEpoch, boundary=current.boundaryId, caret=current.selectionId;
        final boolean personal=allowLearning() && !current.privateSpan && textKeys;
        final String literal=current.display();
        final Out item=new Out();
        enqueue(item);
        current.reserve(main,new LanguageSession.Conversion() {
            public void ready(LanguageEngine.Result result) {
                if (!fieldActive || field!=session || !outQ.contains(item)) return;
                // Keep punctuation and subsequent words after this text. Selection, privacy or
                // field changes cannot cause an old suggestion to replace a new composition.
                item.text=caret!=current.selectionId ? "" : epoch!=learningEpoch ? literal : result.conversion;
                item.accepted=new Runnable() { public void run() {
                    if (current!=extension || boundary!=current.boundaryId) return;
                    current.accepted(item.text,false,false,false,
                            personal && epoch==learningEpoch && allowLearning());
                } };
                item.ready=true;
                flushOut();
                if (current==extension && outQ.isEmpty() && boundary==current.boundaryId)
                    queryLanguage(false);
            }
        });
        drawLanguage();
    }

    private void pickLanguage(int index) {
        if (!extensionActive() || extension.loading || hasSelection || index<0
                || index>=extension.result.words.size()) return;
        String word=extension.result.words.get(index);
        boolean space=!extension.profile.japanese() && !extension.result.literal(word);
        languageCommit(word,true,space,true);
    }

    private boolean languageKey(final InputConnection ic,String key,boolean repeat) {
        final LanguageSession current=extension;
        LanguageProfile p=current.profile;
        if (ScriptInput.canType(p,key)) {
            cancelEditorPrediction();
            if (current.raw.length()>=64) languageCommit(current.display(),false,false,false);
            if (privacyActive()) current.privateSpan=true;
            if (Character.isLetter(key.charAt(0))) view.consumeShift();
            current.type(key);
            hasSelection=false;
            languageText(ic);
            return true;
        }
        switch (key) {
            case "DEL":
                if (current.raw.isEmpty()) {
                    current.boundary();
                    drawLanguage();
                    return false;
                }
                current.erase();
                languageText(ic);
                return true;
            case "CLEAR":
                current.clear();
                if (outQ.isEmpty()) { ic.setComposingText("",1); ic.finishComposingText(); }
                closeMore(); drawLanguage(); return true;
            case "SPACE":
                if (!current.raw.isEmpty()) {
                    if (p.japanese()) languageConvert(current);
                    else languageCommit(current.display(),false,true,true);
                } else {
                    current.autoSpace=false;
                    emit(" ");
                    queryLanguage(false);
                }
                return true;
            case "ENTER":
                if (!current.raw.isEmpty()) languageCommit(current.display(),false,false,false);
                else { current.boundary(); drawLanguage(); emitAction(new Runnable() { public void run() { editorEnter(); } }); }
                return true;
            case "SHIFT": case "SYM": case "NUM": return false;
            default:
                if (key.length() > 2) return false;
                if (!current.raw.isEmpty()) languageCommit(current.display(),false,false,false);
                else if (current.autoSpace && ".,?!;:".contains(key) && !privacyActive()) {
                    emitAction(new Runnable() { public void run() {
                        CharSequence b=ic.getTextBeforeCursor(1,0);
                        if (b!=null && b.toString().equals(" ")) ic.deleteSurroundingText(1,0);
                    } });
                }
                current.boundary();
                commitPunct(key);
                return true;
        }
    }

    // ================= 按键 =================

    @Override
    public void onKey(String code) {
        if (!configured) return;
        if (inlineEditor!=null) stopInline();
        if (fullHand!=null) fullHand.previewEdit();
        if (handGrid != null && isHand()) closeMore();
        if (DeleteSwipe.gesture(code)) {
            try { swipeDelete(getCurrentInputConnection(),code); }
            finally { trackDraft(); prepareKeys(); }
            return;
        }
        if (!"DEL_REPEAT".equals(code)) anotherEdit();
        if ("LANG".equals(code) && !secureField) {
            if (freshPaste!=null) hidePaste(true);
            repeatReachedEnd=false;
            SharedPreferences p=getSharedPreferences("settings",MODE_PRIVATE);
            if (InputChoices.managed(p)) {
                String current=chinese ? mode : "english";
                String target=InputChoices.next(p,current);
                if (target.equals(current)) view.showModes();
                else switchKeyboard(target,true);
            } else switchLegacyKeyboard();
            prepareKeys();
            return;
        }
        if (!directKeys.isEmpty() && !"SHIFT".equals(code)) {
            if (keyMode()!=KeyPredictor.ENGLISH || optEnDict) directKeys="";
            else if ("DEL".equals(code) || "DEL_REPEAT".equals(code)) {
                directKeys=directKeys.substring(0,directKeys.length()-1);
                noteOwnEdit();
            } else if (code.length()!=1 || code.charAt(0)>=128 || !Character.isLetter(code.charAt(0))) directKeys="";
        }
        if ("LEFT".equals(code) || "RIGHT".equals(code)) { onCursorMove("LEFT".equals(code) ? -1 : 1); return; }
        if ("EMOJI".equals(code)) { onTool("emoji"); return; }
        String tool=KeyboardLibrary.tool(code);
        if (tool!=null) {
            if (!secureField || tool.equals("hide")) onTool(tool);
            return;
        }
        boolean backspace="DEL".equals(code) || "DEL_REPEAT".equals(code);
        if (backspace && lastPick!=null && undoPick()) return;
        if (!hasDraft()) draftOrigin=null;
        DeletedDraft draft=backspace && hasDraft() ? deletedDraft!=null ? deletedDraft : snapshotDraft() : null;
        try {
            handleKey(code);
            if (draft!=null && sameEditor(getCurrentInputConnection())) draft.keep(getCurrentInputConnection());
        }
        finally { trackDraft(); prepareKeys(); }
    }

    private void handleKey(String code) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        if (freshPaste != null) hidePaste(true);
        if ((waitingWubi!=null || waitingStrokes) && isShape() && !input.isEmpty() && !secureField
                && !(isStroke() && (KeyboardSymbols.stroke(code) || code.startsWith("PY:")))
                && !code.matches("[a-z]|DEL|DEL_REPEAT|CLEAR|ENTER|SHIFT|SYM|NUM")) {
            finishBufferedShape(false,"SPACE".equals(code));
            if ("SPACE".equals(code)) { refresh(""); return; }
        }
        final boolean repeatDelete = "DEL_REPEAT".equals(code);
        if (!repeatDelete) repeatReachedEnd = false;
        else if (repeatReachedEnd) return;
        if (repeatDelete) code = "DEL";
        if (!"DEL".equals(code)) emptyTools = false;
        Engine e = shared;
        if (toolKey(code)) return;
        if ("ACCEPT_TOOL".equals(code)) return; // stale release after switching fields
        if ("NUM".equals(code)) { view.showNumbers(); return; }
        if ((numberOverflow || !numberRun.isEmpty()) && !"DEL".equals(code) && !"SYM".equals(code)
                && (code.length()!=1 || "0123456789+-*/:%.()=×÷".indexOf(code.charAt(0))<0)) resetNumber();
        if (code.equals("LIT:'")) {
            if (extensionActive() && extension.profile.japanese() && extension.raw.endsWith("n"))
                languageKey(ic,"'",false);
            else insertPlain(ic, "'", null, true);
            return;
        }
        if (code.startsWith("EMO:") || code.startsWith("KAO:")) {
            if (!secureField) expressionKey(ic, code.substring(4), code.startsWith("KAO:"));
            return;
        }
        if (secureField) { secureKey(ic, code); return; }
        if (extensionActive() && languageKey(ic,code,repeatDelete)) return;
        if (!chinese && englishKey(ic, code)) return;
        if (code.equals("'") && chinese && !input.isEmpty() && !isShape()) code = "SEP";
        if (candKind == KIND_HAND_DONE && !code.equals("HW_DOWN")) { candKind = KIND_ENGINE; simple = new ArrayList<>(); }
        if (code.startsWith("PY:") && isStroke()) { strokeKey(ic,StrokeTable.part(code.substring(3))); return; }
        if (code.startsWith("PY:")) { lockT9Syllable(ic, code.substring(3)); return; }
        if (isStroke() && KeyboardSymbols.stroke(code)) {
            strokeKey(ic,String.valueOf(StrokeTable.KEYS.charAt(code.charAt(1)-'1')));
            return;
        }
        final CodeKeys codes=codes();
        if (codes!=null && codes.accepts(code) && codeKey(ic,codes,code)) return;
        if (codes!=null && !input.isEmpty() && (code.equals("SEP") || code.equals("DEL"))) {
            if (code.equals("DEL")) applyCode(ic,codes.erase(input,cur));
            return;
        }
        if (code.length() == 2 && code.charAt(0) == 'T' && Character.isDigit(code.charAt(1))) { t9Key(ic, code.charAt(1)); return; }
        switch (code) {
            case "CLEAR":
                resetComposing();
                simple = new ArrayList<>();
                simpleHints = new ArrayList<>();
                if (isHand()) candKind = KIND_ENGINE;
                cands = new ArrayList<>();
                if (view != null) { view.clearInk(); view.setT9Syllables(null); }
                refresh("");
                return;
            case "HW_DOWN":
                // A previous recognition may still be on the worker. Do not
                // let it restart the commit timer in the middle of this stroke.
                if (isHand()) ++querySeq;
                main.removeCallbacks(hwTimeout);
                return;
            case "SHIFT":
                view.toggleShift();
                return;
            case "SYM":
                view.showSymbols();
                return;
            case "DEL":
                if (isHand() && view.undoStroke()) return;
                // 先检查按下前的状态。删掉最后一字的那次按键以及同一手势的连发都不收起候选。
                if (input.isEmpty() && pendingLocal.isEmpty() && enWord.isEmpty()
                        && outQ.isEmpty() && !flushing && editorEmpty(ic)) {
                    if (!repeatDelete) {
                        // 引用卡片、附件等由编辑器维护，文本长度为零时仍需收到一次退格。
                        // 同一次长按清空内容后的连发只在本地停住，避免误删引用。
                        onTool("tools");
                        sendDel();
                    }
                    repeatReachedEnd = true;
                    return;
                }
                if (isT9() && (cur<0 || cur==input.length()) && input.endsWith("'") && input.length() >= 2 && Character.isLetter(input.charAt(input.length() - 2))) {
                    // 删除已选定的拼音：还原成数字
                    int st = input.length() - 1;
                    while (st > 0 && Character.isLetter(input.charAt(st - 1))) st--;
                    input = input.substring(0, st) + Engine.toT9(input.substring(st, input.length() - 1));
                    cur=-1;
                    update(ic);
                    return;
                }
                if (!input.isEmpty() && cur >= 0) {
                    // 编辑中：删光标前的一个字母
                    if (cur > 0) { input = input.substring(0, cur - 1) + input.substring(cur); cur--; }
                    if (isShape()) { wubiRequery(ic); return; }
                    if (input.isEmpty()) resetComposing();
                    update(ic);
                } else if (!input.isEmpty()) {
                    input = input.substring(0, input.length() - 1);
                    if (isShape()) { wubiRequery(ic); return; }
                    if (input.isEmpty()) resetComposing();
                    update(ic);
                } else {
                    // 撤回判断也进输出队列：排在前面的上屏完成后再看删的是哪个词
                    emitAction(new Runnable() { public void run() {
                        InputConnection c2 = getCurrentInputConnection();
                        if (!sameEditor(c2)) return;
                        wantPredRefresh = true;
                        deleteEditor(c2,1,false,true,repeatDelete);
                        if (!editorSeed && chinese && c2!=null) setContextAsync(c2);
                        if (!numberRun.isEmpty()) {
                            numberRun = numberRun.substring(0, numberRun.length()-1);
                            refresh("");
                        }
                        refreshContext.run(); // 有些编辑器不会回调 onUpdateSelection
                    } });
                }
                return;
            case "SPACE":
                if ((candKind == KIND_WUBI || candKind == KIND_HAND) && !simple.isEmpty() && (isShape() ? !input.isEmpty() : isHand())) { commitSimple(ic, 0, true); return; }
                if (isShape() && !input.isEmpty()) { onKey("CLEAR"); return; }
                if (zhEnAt == 0 && !zhEnCands.isEmpty() && candKind == KIND_ENGINE && cur < 0 && input.equals(zhEnFor) && input.equals(candsFor)) {
                    pickZhEn(ic, zhEnCands.get(0));   // 英文词排在首位时，空格上屏英文
                    return;
                }
                if (!input.isEmpty()) freezeCommit(null, true);
                else emitAccepted(" ", refreshContext);
                return;
            case "ENTER":
                if (!input.isEmpty()) { commitRaw(ic); return; }
                emitAction(new Runnable() { public void run() { editorEnter(); } });
                return;
            case "SEP":
                if (!chinese || isShape()) return;
                if (cur >= 0) {
                    if (cur>0 && cur<=input.length() && input.charAt(cur-1)!='\''
                            && (cur==input.length() || input.charAt(cur)!='\'')) {
                        insertAtCursor("'"); update(ic);
                    }
                } else if (!input.isEmpty() && !input.endsWith("'")) { input += "'"; update(ic); }
                return;
        }
        if (code.length() == 1 && Character.isLetter(code.charAt(0)) && code.charAt(0) < 128) {
            if (!chinese) {
                ic.commitText(code, 1);
                view.consumeShift();
                return;
            }
            if (Character.isUpperCase(code.charAt(0))) {
                // 中文键盘按了大写键：大写字母直接上屏（先把正在输入的内容上屏首选）
                view.consumeShift();
                final String up = code;
                if (isShape()) {
                    if (!input.isEmpty()) { if (simple.isEmpty()) resetComposing(); else if (!commitSimple(ic, 0, false)) return; }
                } else if (!input.isEmpty()) {
                    freezeCommit(new Runnable() { public void run() { commitPunct(up); } }, false);
                    return;
                }
                commitPunct(up);
                return;
            }
            if (isShape()) { wubiKey(ic, code.toLowerCase()); return; }
            if (input.isEmpty() && pendingLocal.isEmpty()) privateComposition = !learnOk;
            if (input.isEmpty() && outQ.isEmpty() && seedChinese()) {
                // 新的一段输入：读取光标前文本作为上文（前缀文本），在引擎线程上设置
                // （前一段还在排队上屏时不读编辑框：引擎上文已由前一段的选择更新）
                CharSequence before = ic.getTextBeforeCursor(Engine.CONTEXT_CHARS, 0);
                final String ctx = before == null ? "" : before.toString();
                worker.execute(new Runnable() { public void run() { if (shared != null) shared.setContext(ctx); } });
            }
            if (cur >= 0) insertAtCursor(code); else input += code;
            update(ic);
            return;
        }
        // 标点
        if ((candKind == KIND_WUBI || candKind == KIND_HAND) && !simple.isEmpty() && (!input.isEmpty() || isHand())) {
            if (!commitSimple(ic, 0, false)) return;
        }
        else if (isShape() && !input.isEmpty()) { input = ""; }
        else if (!input.isEmpty()) {
            final String punct = code;
            freezeCommit(new Runnable() { public void run() { commitPunct(punct); } }, false);
            return;
        }
        commitPunct(code);
    }

    private final Runnable refreshContext = new Runnable() {
        public void run() {
            if (!fieldActive || privacyActive() || !input.isEmpty() || !toolCode.isEmpty() || !chinese) return;
            scheduleEditorPrediction(75);
        }
    };

    private void commitPunct(final String code) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        ++querySeq;
        final int field = session;
        emitTyped(code, "", new Runnable() { public void run() {
            if (session != field) return;
            numberAccepted(code);
            // A language/privacy transition retires the editor prefix. Keep
            // only this session's accepted text, including clause boundaries.
            final Engine current=shared;
            if (!editorSeed && !privacyActive() && chinese && current!=null)
                onEngine(new Runnable() { public void run() { current.commitText(code,false); } });
            refreshContext.run();
            if (!numberRun.isEmpty()) refresh("");
        } });
        cands = new ArrayList<>();
        simple = new ArrayList<>();
        if (view != null) view.clearInk();
        refresh("");
    }

    // ================= emoji =================

    /** 只在目标编辑器接收文本之后记录最近使用。异步上屏不能越过输入框或隐私边界。 */
    private void expressionKey(InputConnection ic, final String item, final boolean face) {
        if (item.isEmpty() || (face && !Kaomoji.contains(item))) return;
        final int field = session, epoch = learningEpoch;
        final ExpressionHistory.Selection source=expressionSelection();
        insertPlain(ic, item, privacyActive() ? null : new Runnable() { public void run() {
            if (fieldActive && field == session && epoch == learningEpoch) noteExpression(item,face,source);
        } });
    }

    /** 上屏一段现成文字（表情、快速输入）：先把正在组合的内容按首选上屏，不进词库学习 */
    // ================= 语音输入 =================

    static final String VOICE_SPACE="voice_space";
    private VoiceInput voice;
    private boolean voiceHeld;

    private boolean voiceAllowed() {
        return MicSource.allowed(this);
    }

    @Override public boolean voiceReady() {
        return configured && fieldActive && !secureField && !hasSelection
                && getSharedPreferences("settings",MODE_PRIVATE).getBoolean(VOICE_SPACE,true)
                && SpeechModels.installed(this,keyboardLanguage()) && voiceAllowed();
    }

    /** @return true if the tool belongs to the voice keyboard. */
    private boolean voiceTool(String tool) {
        if (!tool.equals("voice") && !tool.startsWith("voice_")) return false;
        if (view==null || secureField || !fieldActive) return true;
        if (tool.equals("voice_done")) { if (voice!=null) voice.stop(); view.setVoice(VoiceInput.FINISHING,null); }
        else if (tool.equals("voice_cancel") || tool.equals("voice_close") || tool.equals("voice") && view.isVoice()) {
            stopVoice();
            view.hidePanel();
        } else if (tool.equals("voice_setup")) {
            stopVoice();
            view.hidePanel();
            Intent page=new Intent(this,SettingsActivity.class).putExtra("tab",1);
            page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(page);
        } else {
            voiceHeld=tool.equals("voice_hold");
            String language=keyboardLanguage();
            if (!tool.equals("voice_start")) view.showVoice(LanguageProfile.nativeName(language));
            if (!SpeechModels.installed(this,language)) view.setVoice(VoiceInput.MISSING,"");
            else if (!voiceAllowed()) view.setVoice(VoiceInput.PERMISSION,"");
            else listen(language);
        }
        return true;
    }

    private void listen(final String language) {
        if (voice==null) voice=new VoiceInput(new java.util.concurrent.Executor() {
            public void execute(Runnable what) { main.post(what); }
        },new VoiceInput.Opener() {
            public SpeechEngine open(String code) throws Exception { return SpeechModels.open(ShurufaIME.this,code); }
        });
        final int field=session;
        view.setVoice(VoiceInput.LISTENING,"");
        voice.start(new MicSource(this),language,"",new VoiceInput.Listener() {
            public void level(float loudness) { view.setVoiceLevel(loudness); }
            public void partial(String text) { view.setVoice(voice.listening() ? VoiceInput.LISTENING : VoiceInput.FINISHING,text); }
            public void finishing() { view.setVoice(VoiceInput.FINISHING,null); }
            public void result(String text) {
                InputConnection ic=getCurrentInputConnection();
                if (field!=session || !fieldActive || secureField || ic==null) return;
                if (text.isEmpty()) { view.setVoice(VoiceInput.SILENT,""); return; }
                anotherEdit();
                insertPlain(ic,text);
                if (voiceHeld) view.hidePanel(); else view.setVoice(VoiceInput.READY,"");
            }
            public void failed(boolean microphone) {
                view.setVoice(microphone ? VoiceInput.BUSY : VoiceInput.FAILED,"");
            }
        });
    }

    private void stopVoice() {
        if (voice!=null) voice.cancel();
    }

    /** Leaving a field also frees the model. It can take more memory than the rest of the keyboard. */
    private void leaveVoice() {
        if (voice!=null) voice.release();
        if (view!=null && view.isVoice()) view.hidePanel();
    }

    private void insertPlain(InputConnection ic, String text) { insertPlain(ic, text, null); }

    private void insertPlain(InputConnection ic, String text, Runnable accepted) {
        insertPlain(ic,text,accepted,false);
    }

    private void insertPlain(InputConnection ic, final String text, final Runnable accepted, boolean punctuation) {
        final String replacing=punctuation ? "" : null;
        directKeys="";
        if (!toolCode.isEmpty()) commitTool(toolCode);
        resetNumber();
        // 快速输入和剪贴板不经过 onKey，也算用户在手动收起候选之后发起的新输入。
        emptyTools = false;
        if (candKind == KIND_HAND_DONE) { candKind = KIND_ENGINE; simple = new ArrayList<>(); }
        if (secureField) { ic.commitText(text, 1); return; }
        if (extensionActive()) {
            if (!extension.raw.isEmpty()) languageCommit(extension.display(),false,false,false);
            extension.boundary();
            emitTyped(text,replacing,accepted);
            drawLanguage();
            return;
        }
        if (!chinese) {
            if (!enWord.isEmpty()) enFinish(ic,null,false);
            if (punctuation) enPunctuation(ic,text);
            forgetEnglishPrediction(true);
            emitTyped(text,replacing,accepted);
            return;
        }
        if (isShape()) finishBufferedShape(false,false);
        final Runnable after = accepted == null ? refreshContext : new Runnable() {
            public void run() { accepted.run(); refreshContext.run(); }
        };
        if ((candKind == KIND_WUBI || candKind == KIND_HAND) && !simple.isEmpty() && (!input.isEmpty() || isHand())) {
            if (!commitSimple(ic, 0, false)) return;
        }
        else if (isShape() && !input.isEmpty()) input = "";
        if (!input.isEmpty()) {
            freezeCommit(new Runnable() { public void run() { emitTyped(text,replacing,after); } }, false);
        } else emitTyped(text,replacing,after);
        ++querySeq;
        cands = new ArrayList<>();
        refresh("");
    }

    private String keyboardLanguage() {
        return extensionActive() ? extension.profile.code : chinese ? "zh" : "en";
    }

    private ExpressionHistory.Selection expressionSelection() {
        return new ExpressionHistory.Selection(getSharedPreferences("settings",MODE_PRIVATE),keyboardLanguage());
    }

    private List<String> recentFor(boolean face) {
        return ExpressionHistory.read(getSharedPreferences("settings",MODE_PRIVATE),keyboardLanguage(),face);
    }

    private void syncExpressions() {
        if (view==null) return;
        boolean hidden=privacyActive() || secureField || !fieldActive;
        view.setRecentEmoji(hidden ? null : recentFor(false));
        view.setRecentKaomoji(hidden ? null : recentFor(true));
    }

    private void noteExpression(String item,boolean face,ExpressionHistory.Selection source) {
        if (privacyActive() || secureField || !fieldActive) return;
        List<String> items=source.accept(getSharedPreferences("settings",MODE_PRIVATE),item,face);
        if (items==null || view==null || !keyboardLanguage().equals(source.code)) return;
        if (face) view.setRecentKaomoji(items);
        else view.setRecentEmoji(items);
    }

    private List<String> emojiCands = new ArrayList<>(), emojiMore = new ArrayList<>();
    private int emojiAt = -1;
    private int[] emojiPos = new int[0];

    private boolean suggestEmoji() { return optEmojiCand && !secureField && !privacyActive(); }

    private void emojiForContext(EmojiSuggestions pool) {
        if (!suggestEmoji()) return;
        InputConnection ic = getCurrentInputConnection();
        CharSequence before = ic == null ? null : ic.getTextBeforeCursor(6, 0);
        if (before != null) pool.suffix(before.toString(), 0);
    }

    // —— 中文全键下的英文候选：字母串像英文单词时（hello、okay、computer…）插入英文词 ——
    private List<String> zhEnCands = new ArrayList<>();
    private int zhEnAt = -1;
    private String zhEnFor = "";

    /** 计算英文候选及插入位置（结果写入 zhEnCands / zhEnAt） */
    private void computeZhEn() {
        zhEnCands = new ArrayList<>(); zhEnAt = -1;
        EnglishEngine g = en; Engine e = shared;
        if (!optZhEn || g == null || e == null || !chinese || !mode.equals("qwerty") || secureField) return;
        if (cands.isEmpty() || cands.get(0).prediction || !pendingLocal.isEmpty() || !input.equals(candsFor)) return;
        String in = input;
        if (in.length() < 2 || !in.matches("[a-z]+")) return;
        boolean full = e.isFullPinyin(in);
        int r = g.dictionaryRank(in);
        boolean exact = in.length() >= 3 ? r < (full ? 5000 : 20000) : r < 1000 && !full;
        ArrayList<String> out = new ArrayList<>();
        if (exact) out.add(in);
        // 前缀补全：只对不像拼音、本身又不是单词的较长串（如 comput → computer）
        if (!full && !exact && in.length() >= 4) {
            for (EnglishEngine.Suggestion sg : g.dictionaryCompletions(in,6)) {
                if (out.size() >= 2) break;
                String w = sg.word;
                if (sg.corrected || w.equals(in) || !w.startsWith(in) || !w.matches("[a-z]+") || g.dictionaryRank(w) >= 20000) continue;
                out.add(w);
            }
        }
        if (out.isEmpty()) return;
        // 位置：像拼音时排在中文前三之后；不像拼音时，5 个字母以上的整词排首位，3–4 个字母排第二
        int at = full ? 3 : !exact ? 1 : in.length() >= 5 ? 0 : in.length() >= 3 ? 1 : 2;
        if (habitAdapt()) {   // 输入习惯：常点英文候选前移一位、从不点后移一位（从不点的人空格不会上屏英文）
            int shift = habits.englishShift();
            if (shift > 0) at = at + 1;
            else if (shift < 0 && at > 1) at = at - 1;
        }
        zhEnCands = out; zhEnAt = Math.min(afterSymbol(at), cands.size()); zhEnFor = in;
    }

    /** 保留原首选。完整读音对应的字面符号优先于相似表情和非首选的英文补全。 */
    private int afterSymbol(int at) {
        if (at > 0) {
            for (int i = at; i < Math.min(3, cands.size()); i++)
                if (cands.get(i).isSymbol()) return i + 1;
        }
        return at;
    }

    private List<String> withZhEn(List<String> labels) {
        if (zhEnAt < 0 || zhEnCands.isEmpty()) return labels;
        ArrayList<String> l = new ArrayList<>(labels);
        l.addAll(zhEnAt, zhEnCands);
        return l;
    }

    /** 点了候选（已去掉表情的下标）：是英文词就上屏并返回 -1；否则返回引擎候选下标 */
    private int mapZhEnIndex(InputConnection ic, int index) {
        if (candKind != KIND_ENGINE || zhEnAt < 0 || zhEnCands.isEmpty()) return index;
        if (index >= zhEnAt && index < zhEnAt + zhEnCands.size()) { pickZhEn(ic, zhEnCands.get(index - zhEnAt)); return -1; }
        return index >= zhEnAt + zhEnCands.size() ? index - zhEnCands.size() : index;
    }

    private void pickZhEn(InputConnection ic, final String w) {
        // Selection of an English alternative is a Chinese keyboard preference.
        final HabitReceipt habit = new HabitReceipt();
        cur = -1; input = ""; clearPicks(); candsFor = "";
        simple = new ArrayList<>();
        candKind = KIND_ENGINE;
        zhEnCands = new ArrayList<>(); zhEnAt = -1;
        emitAccepted(w, new Runnable() {
            public void run() {
                refreshContext.run();
                if (habit.valid()) {
                    LearnedEdit edit=new LearnedEdit(w,w,null);
                    if (edit.confirmed) { edit.spelling=habits.pickedEnglish(); habitChanged(); }
                }
            }
        });
        ++querySeq;
        cands = new ArrayList<>();
        refresh("");
    }

    private List<String> withEmoji(List<String> labels, EmojiSuggestions pool, int at) {
        if (pool.empty()) {
            emojiCands = emojiMore = java.util.Collections.emptyList();
            emojiPos = new int[0];
            emojiAt = -1;
            return labels;
        }
        EmojiSuggestions.Ranked matches = pool.rank(recentFor(false), labels.size(), at);
        emojiMore = matches.all;
        emojiCands = matches.inline;
        emojiPos = java.util.Arrays.copyOf(matches.positions, emojiCands.size());
        emojiAt = emojiPos.length == 0 ? -1 : emojiPos[0];
        ArrayList<String> result = new ArrayList<>(labels);
        for (int i = 0; i < emojiPos.length; i++) result.add(emojiPos[i], emojiCands.get(i));
        return result;
    }

    /** 最终列表下标 index 是表情时返回它在 emojiCands 中的序号，否则 -1 */
    private int emojiSlot(int index) {
        if (emojiAt < 0) return -1;
        for (int i = 0; i < emojiPos.length; i++) if (emojiPos[i] == index) return i;
        return -1;
    }

    /** 往与 labels 对齐的列表里补空位，使其与插入表情后的列表对齐 */
    private void padForEmoji(List<String> list) {
        if (emojiAt < 0) return;
        for (int p : emojiPos) list.add(Math.min(p, list.size()), "");
    }

    /** 点了候选：是表情就处理并返回 -1；否则返回去掉表情后的原下标 */
    private int mapEmojiIndex(InputConnection ic, int index) {
        if (emojiAt < 0 || emojiCands.isEmpty()) return index;
        int slot = emojiSlot(index);
        if (slot >= 0) { pickEmojiCandidate(ic, emojiCands.get(slot)); return -1; }
        int before = 0;
        for (int p : emojiPos) if (p < index) before++;
        return index - before;
    }

    /** 优先展示原首选和字面符号。首个表情留在前四五项，其余按固定间隔分散。 */
    private int emojiPosition(EmojiSuggestions pool) {
        if (pool.empty()) return 2;
        final double penalty = habitAdapt() ? habits.emojiPenalty(1.6) : 1.6;
        double score = pool.strongest(recentFor(false)) - penalty;
        int ahead = 0;
        for (int i = 0; i < Math.min(4, cands.size()); i++)
            if (cands.get(i).score >= score) ahead++;
        int pos = afterSymbol(Math.max(2, ahead));
        return zhEnAt >= 0 && zhEnAt <= pos ? pos + zhEnCands.size() : pos;
    }

    private void pickEmojiCandidate(InputConnection ic, String emo) {
        if (ic == null || !fieldActive || !suggestEmoji()) return;
        if (candKind == KIND_ENGINE && !input.isEmpty() && !input.equals(candsFor)) return;
        main.removeCallbacks(hwTimeout);
        if (candKind == KIND_HAND_DONE || candKind == KIND_HAND) {   // 手写：字已上屏，表情接在后面
            if (candKind == KIND_HAND && !simple.isEmpty() && !commitSimple(ic, 0, false)) return;
            if (view != null) view.clearInk();
            simple = new ArrayList<>();
            candKind = KIND_ENGINE;
        } else if (!input.isEmpty()) {   // 用表情替换整段输入
            cur = -1; input = ""; clearPicks(); candsFor = "";
            simple = new ArrayList<>();
            candKind = KIND_ENGINE;
        }
        final HabitReceipt habit = new HabitReceipt();
        final boolean learn = allowLearning();
        final ExpressionHistory.Selection selection=expressionSelection();
        emitAccepted(emo, new Runnable() { public void run() {
            if (learn && habit.learning == learningEpoch && allowLearning()) noteExpression(emo,false,selection);
            if (habit.valid()) {
                LearnedEdit edit=new LearnedEdit(emo,emo,null);
                if (edit.confirmed) { edit.spelling=habits.pickedEmoji(); habitChanged(); }
            }
            refreshContext.run();
        } });
        ++querySeq;
        cands = new ArrayList<>();
        refresh("");
    }

    // ================= 密码框 =================

    /** 密码框：每个键原样上屏。不组合、不出候选、不纠错、不读上文、不学习 */
    private void secureKey(InputConnection ic, String code) {
        switch (code) {
            case "SHIFT": view.toggleShift(); return;
            case "SYM": view.showSymbols(); return;
            case "DEL": sendDel(); return;
            case "SPACE": ic.commitText(" ", 1); return;
            case "ENTER": editorEnter(); return;
            case "SEP": ic.commitText("'", 1); return;
            case "LANG": case "CLEAR": case "HW_DOWN": return;
        }
        if (code.length() == 2 && code.charAt(0) == 'T' && Character.isDigit(code.charAt(1))) { ic.commitText(code.substring(1), 1); return; }
        if (code.startsWith("PY:") || code.length() > 2) return;
        ic.commitText(code, 1);
        if (code.charAt(0) < 128 && Character.isLetter(code.charAt(0))) view.consumeShift();
    }

    // ================= 英文 =================

    static File enUserFile(android.content.Context c) { return new File(c.getFilesDir(), "en_user.tsv"); }
    static EnglishEngine english() { return en; }

    /** 英文模式下处理按键；返回 false 表示交给通用逻辑（功能键等） */
    private boolean englishKey(InputConnection ic, String code) {
        boolean letter = code.length() == 1 && (Character.isLetter(code.charAt(0)) || (code.equals("'") && !enWord.isEmpty())) && code.charAt(0) < 128;
        if (letter) {
            if (!code.equals("'")) view.consumeShift();
            if (!optEnDict || protectedEditor()) {
                if (!enWord.isEmpty()) dropEnglishWord();
                if (keyMode()!=KeyPredictor.ENGLISH || !outQ.isEmpty() || protectedEditor()) {
                    directKeys="";
                    emit(code);
                } else emitAccepted(code,new Runnable() { public void run() {
                    String keys=directKeys+code;
                    directKeys=keys.substring(Math.max(0,keys.length()-KeyPredictor.WINDOW));
                } });
                return true;
            }
            enAfterSpace=false;
            enAddedSpace=null;
            boolean first=enWord.isEmpty();
            if (first) {
                enPrivateSpan=false;
                enInterests.clear();
                enPrev=!optEnPredict ? null : outQ.isEmpty() ? enContext(ic) : enPrev;
                enSpan=new EnglishEdit();
            }
            final EnglishEdit span=enSpan;
            int pos=englishCaret();
            enWord=enWord.substring(0,pos)+code+enWord.substring(pos);
            enCur=pos+1==enWord.length() ? -1 : pos+1;
            // Keep the anchor and literal in the same output job, behind any
            // outstanding conversion from the preceding keyboard.
            emitAction(new Runnable() { public void run() {
                boolean tracked=!first || !protectedEditor() && span.begin(ic);
                if ((!writeTracked(ic,code,null) || !tracked) && span==enSpan) dropEnglishWord();
            } });
            if (span==enSpan) enSuggest();
            return true;
        }
        switch (code) {
            case "DEL":
                enAfterSpace=false;
                if (enWord.isEmpty() || protectedEditor() || englishCaret()==0 || hasSelection) {
                    if (!enWord.isEmpty()) dropEnglishWord();
                    forgetEnglishPrediction(true);
                    return false;
                }
                eraseEnglish(ic,false,1);
                return true;
            case "SPACE":
                if (!enWord.isEmpty()) { enFinish(ic,null,true); return true; }
                emit(" ");
                enAfterSpace=false;
                enAddedSpace=null;
                enMaybeCapitalize(ic);
                return true;
            case "ENTER":
                if (!enWord.isEmpty()) enFinish(ic,null,false);
                forgetEnglishPrediction(true);
                return false;
            case "SHIFT":
                view.toggleShift();
                if (!enWord.isEmpty()) enSuggest();
                else if (candKind == KIND_EN_PRED) {
                    for (int i=0; i<simple.size(); i++) simple.set(i,enNextCase(simple.get(i).toLowerCase(java.util.Locale.ROOT)));
                    refresh("");
                }
                return true;
            case "CLEAR":
                if (!enWord.isEmpty()) dropEnglishWord();
                return false;
            case "SYM": case "HW_DOWN":
                return false;
        }
        if (code.length() > 2) return false;
        if (!enWord.isEmpty()) enFinish(ic,null,false);
        enPunctuation(ic,code);
        emitTyped(code,"",null);
        if (!code.equals(",")) forgetEnglishPrediction(true);
        enAfterSpace = false;
        simple = new ArrayList<>();
        candKind = KIND_ENGINE;
        refresh("");
        return true;
    }

    private void enPunctuation(InputConnection ic,String code) {
        final EditorDeletion.Guard added=enAddedSpace;
        enAddedSpace=null;
        if (added==null || !".,?!;:".contains(code)) return;
        emitAction(new Runnable() { public void run() {
            if (protectedEditor()) return;
            EditorDeletion.Snapshot now=EditorDeletion.local(ic);
            if (added.matches(now) && now.endsWith(" ")) ic.deleteSurroundingText(1,0);
        } });
    }

    private int englishCaret() { return enCur<0 ? enWord.length() : enCur; }

    private void resetEnglishWord() {
        enWord="";
        enCur=-1;
        enSpan=null;
        enResult=null;
        enPrivateSpan=false;
    }

    /** Retire suggestions without writing anything back to the client. */
    private void dropEnglishWord() {
        resetEnglishWord();
        forgetEnglishPrediction(true);
        closeMore();
        simple=new ArrayList<>();
        simpleHints=new ArrayList<>();
        candKind=KIND_ENGINE;
        refresh("");
    }

    private void clearEnglishContext() {
        EnglishEngine g=en;
        if (g!=null) g.clearContext();
    }

    private void forgetEnglishPrediction(boolean forgetReceipt) {
        enPrev=null;
        enAfterSpace=false; enAddedSpace=null;
        if (forgetReceipt) enLastWord=null;
        clearEnglishContext();
        if (candKind==KIND_EN_PRED) {
            simple=new ArrayList<>();
            simpleHints=new ArrayList<>();
            candKind=KIND_ENGINE;
            refresh("");
        }
    }

    private String enContext(InputConnection ic) {
        if (privacyActive() || !textKeys || hasSelection || !optEnPredict) return null;
        if (!editorSeed) return enPrev; // Only our own words since a privacy or language boundary.
        CharSequence b = ic.getTextBeforeCursor(WordContext.ENGLISH_CHARACTERS, 0);
        return b==null ? null : WordContext.english(b.toString());
    }

    /** 纠错和补全只在用户点选时生效。 */
    private void enSuggest() {
        EnglishEngine g = en;
        InputConnection ic = getCurrentInputConnection();
        if (ic==null) return;
        if (g==null) {
            enResult=null;
            simple=new ArrayList<>();
            simpleHints=new ArrayList<>();
            candKind=KIND_EN;
            refresh("");
            return;
        }
        boolean extra=textKeys && !enPrivateSpan && !privacyActive() && !hasSelection;
        boolean emojis=extra && optEnEmoji;
        enResult=EnglishCandidates.build(g,enWord,enPrev,optEnAuto,view!=null && view.isCapsLock(),
                extra && optEnSymbol,emojis,emojis ? recentFor(false) : java.util.Collections.<String>emptyList(),
                extra && optEnDict ? enInterests.use(PredictionUpdates.readyInterests(),"en",true) : InterestLexicon.EMPTY);
        if (extra && optEnPredict) enResult.prior=g.keyMass(enPrev,enWord);
        simple=enResult.words;
        simpleHints=new ArrayList<>();
        candKind=KIND_EN;
        refresh("");
    }

    private void enPick(InputConnection ic,final String word) {
        if (ic==null || enResult==null || enWord.isEmpty() || !fieldActive || protectedEditor()) return;
        if (!enResult.literal(word)) { enFinish(ic,word,true); return; }
        final boolean emoji=enResult.emojis.contains(word);
        if (enPrivateSpan || !textKeys || hasSelection || !(emoji ? optEnEmoji : optEnSymbol)) return;
        final int epoch=learningEpoch, at=englishCaret();
        final boolean learn=allowLearning();
        final String raw=enWord;
        final EnglishEdit span=enSpan;
        final ExpressionHistory.Selection selection=expressionSelection();
        dropEnglishWord();
        // A symbol or emoji is a single replacement, never a learned word.
        emitAction(new Runnable() { public void run() {
            if (protectedEditor()) return;
            noteOwnEdit();
            if (span.literal(ic,raw,at,word,trail,pairEnabled() ? editing : null)
                    && emoji && learn && epoch==learningEpoch && allowLearning())
                noteExpression(word,false,selection);
        } });
        prepareKeys();
    }

    /** Only a tap is allowed to change an existing word. Space, punctuation,
     * Enter, hiding and switching retain the exact letters already written. */
    private void enFinish(InputConnection ic,String choice,boolean space) {
        final boolean picked=choice!=null;
        final String w=picked ? choice : enWord;
        final EnglishEngine g = en;
        final EnglishEdit span=enSpan;
        final String raw=enWord, committed=w+(space ? " " : "");
        final int at=englishCaret();
        final int advance=outQ.isEmpty() && !hasSelection
                ? picked ? committed.length()-at : space ? 1 : 0 : UNKNOWN_ADVANCE;
        String context=enWord.isEmpty() && outQ.isEmpty() ? enContext(ic) : enPrev;
        // Context read from the editor may have been typed with a different
        // language or pasted. Learn a pair only after our own accepted word.
        String last=WordContext.last(context);
        final String prev=enLastWord!=null && enLastWord.equalsIgnoreCase(last) ? last : null;
        final int epoch=learningEpoch, scope=languageEpoch;
        final boolean learn = g != null && !enPrivateSpan && allowLearning() && !g.privacy;
        final int keysAtStart = keyEpoch;
        final String typed = learn && personalizedKeys() && enWord.equalsIgnoreCase(w)
                && enWord.length() <= 48 && !ReviewHistory.sensitive(w) ? enWord : "";
        enPrev = enPrivateSpan || privacyActive() || !textKeys || !optEnPredict ? null
                : WordContext.english(context==null ? w : context+" "+w);
        resetEnglishWord();
        if (view != null) view.consumeShift();
        enAfterSpace=space;
        enAddedSpace=null;
        emitAction(new Runnable() {
            public void run() {
                boolean accepted;
                if (picked) {
                    noteOwnEdit();
                    accepted=!protectedEditor() && (raw.isEmpty() ? writeTracked(ic,committed,null)
                            : span.replace(ic,raw,at,committed,committed.length(),trail));
                } else {
                    accepted=!protectedEditor() && at==raw.length() && span.caret(ic,raw)==at;
                    // A literal Space is still a keystroke even if the editor
                    // filtered, moved or refused to expose the previous word.
                    if (space && !writeTracked(ic," ",null)) accepted=false;
                }
                if (!accepted) {
                    if (scope==languageEpoch) forgetEnglishPrediction(true);
                    return;
                }
                if (scope==languageEpoch) {
                    expectedAdvance=advance;
                    if (picked && space && enAfterSpace && !protectedEditor()) {
                        EditorDeletion.Snapshot end=EditorDeletion.local(ic);
                        if (end!=null && end.endsWith(committed)) enAddedSpace=new EditorDeletion.Guard(end);
                    }
                }
                if (!learn || epoch != learningEpoch || !allowLearning() || g.privacy) return;
                LearnedEdit edit=new LearnedEdit(w,committed,null);
                if (!edit.confirmed) { enLastWord=null; return; }
                synchronized (g) {
                    g.learn(prev, w);
                    edit.english=g; edit.englishEpoch=g.editEpoch(); edit.previous=prev;
                }
                englishDirty=true;
                if (scope!=languageEpoch) return;
                keyState.forgetReceipt();
                if (keysAtStart == keyEpoch && keyMode() == KeyPredictor.ENGLISH && personalizedKeys() && !typed.isEmpty()) {
                    keyState.accepted(KeyPredictor.ENGLISH, typed, habits);
                    habitsDirty = true;
                    prepareKeys();
                }
                enLastWord=w;
                edit.keys=keyState.receipt();
            }
        });
        enPredict(enPrev);
    }

    private String enNextCase(String word) {
        return EnglishEngine.nextCase(word,view!=null && view.isShift(),view!=null && view.isCapsLock());
    }

    private void enPredict(String last) {
        EnglishEngine g = en;
        simple = new ArrayList<>();
        simpleHints = new ArrayList<>();
        candKind = KIND_ENGINE;
        if (g != null && last != null && enAfterSpace && optEnPredict && !privacyActive()) {
            for (String w : g.predict(last,10,PredictionUpdates.readyInterests().forLanguage("en"))) simple.add(enNextCase(w));
            enFirstKeys=g.keyMass(last,"");
            if (!simple.isEmpty()) candKind = KIND_EN_PRED;
        }
        refresh("");
    }

    /** 句首自动大写 */
    private void enMaybeCapitalize(InputConnection ic) {
        EditorInfo ei = getCurrentInputEditorInfo();
        if (ic == null || privacyActive() || !optEnCap || ei == null || (ei.inputType & InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) == 0 || view == null) return;
        CharSequence b = ic.getTextBeforeCursor(3, 0);
        String t = b == null ? "" : b.toString();
        boolean start = t.trim().isEmpty() || t.matches(".*[.!?]\\s+$");
        view.setShift(start);
    }

    private boolean isT9() { return chinese && mode.equals("t9"); }
    private boolean isWubi() { return chinese && mode.equals("wubi"); }
    private boolean isStroke() { return chinese && mode.equals("stroke"); }
    /** Codes looked up in a table, without a phonetic decoder. */
    private boolean isShape() { return isWubi() || isStroke(); }
    /** Double pinyin and bopomofo. The input string itself is pinyin with syllable marks. */
    private CodeKeys codes() {
        return chinese && CodeKeys.coded(mode) ? CodeKeys.of(mode,getSharedPreferences("settings",MODE_PRIVATE)) : null;
    }
    private boolean isHand() { return chinese && (mode.equals("hand") || mode.equals("fullhand")); }

    // Handwriting has no phonetic composing string. While the first stroke
    // waits for the CNN, a cold dictionary load or an editor callback must
    // not replace its request with idle predictions.
    private boolean writing() {
        return isHand() && (inkRequest == querySeq || view != null && !view.inkStrokes().isEmpty());
    }

    // 只读码表和手写模型可供外观页复用。试打不接触输入法的拼音会话、个人词库或学习队列。
    static WubiTable loadWubi(android.content.Context source) throws java.io.IOException {
        synchronized (WubiTable.class) {
            if (wubi == null) {
                WubiTable t = new WubiTable();
                try (InputStream data = source.getAssets().open("wubi.tsv")) { t.load(data); }
                wubi = t;
            }
            return wubi;
        }
    }

    static HwCnn loadHandModel(android.content.Context source) throws Exception {
        synchronized (HwCnn.class) {
            // Both recognition backends and the isolated trial share these
            // labels. A missing optional table must not disable recognition.
            if (handReadings == null) {
                try (InputStream data = source.getAssets().open("hand-readings.tsv")) {
                    handReadings = Handwriting.Readings.read(data);
                } catch (java.io.IOException ignore) { handReadings = Handwriting.Readings.EMPTY; }
            }
            if (cnn == null) cnn = new HwCnn(readAll(source.getAssets().open("hwcnn.onnx")),
                    new String(readAll(source.getAssets().open("hwcnn_chars.txt")), "UTF-8"));
            return cnn;
        }
    }

    static Handwriting.Readings readings() {
        Handwriting.Readings table = handReadings;
        return table == null ? Handwriting.Readings.EMPTY : table;
    }

    private void ensureModeData() {
        if (!chinese || secureField) return;
        if (mode.equals("wubi") && wubi == null && !wubiLoading) {
            wubiLoading = true;
            worker.execute(new Runnable() {
                public void run() {
                    try { loadWubi(ShurufaIME.this); }
                    catch (Throwable err) { loadError = "五笔码表加载失败：" + err; }
                    wubiLoading = false;
                }
            });
        }
        if (mode.equals("stroke") && strokes==null && !strokesLoading) {
            strokesLoading=true;
            worker.execute(new Runnable() { public void run() {
                try { loadStrokes(ShurufaIME.this); }
                catch (Throwable err) { loadError="笔画表加载失败："+err; }
                main.post(new Runnable() { public void run() {
                    strokesLoading=false;
                    if (strokes==null || !waitingStrokes || !fieldActive || secureField || !isStroke() || input.isEmpty()) return;
                    lookupShape();
                    refresh("");
                } });
            } });
        }
        if ((mode.equals("hand") || mode.equals("fullhand")) && hw == null && cnn == null && !hwLoading) {
            hwLoading = true;
            worker.execute(new Runnable() {
                public void run() {
                    try { loadHandModel(ShurufaIME.this); }
                    catch (Throwable cnnErr) {
                        try { Handwriting h = new Handwriting(); try (InputStream data=BundledData.open(getAssets().open("hw.bin"))) { h.load(data); } hw = h; }
                        catch (Throwable err) { loadError = "手写模型加载失败：" + err; }
                    }
                    hwLoading = false;
                }
            });
        }
    }

    // ================= 九键 =================

    private void t9Key(InputConnection ic, char d) {
        Engine e = shared;
        if (input.isEmpty() && pendingLocal.isEmpty()) privateComposition = !learnOk;
        if (d == '1') {
            int pos=cur<0 ? input.length() : cur;
            if (pos>0 && input.charAt(pos-1)!='\'' && (pos==input.length() || input.charAt(pos)!='\'')) {
                if (cur<0) input+="'"; else insertAtCursor("'");
                update(ic);
            }
            return;
        }
        if (input.isEmpty() && outQ.isEmpty() && seedChinese()) setContextAsync(ic);
        if (cur<0) input+=d; else insertAtCursor(String.valueOf(d));
        update(ic);
    }

    /** 选定左侧拼音：把对应的数字换成字母并加分隔 */
    private void lockT9Syllable(InputConnection ic, String syl) {
        Engine e = shared;
        if (e == null || input.isEmpty()) return;
        int st = 0;   // 第一段数字的起点
        while (st < input.length() && !Character.isDigit(input.charAt(st))) st++;
        if (st >= input.length()) return;
        int en = Math.min(input.length(), st + syl.length());
        String rest = input.substring(en);
        input = input.substring(0, st) + syl + (rest.startsWith("'") ? "" : "'") + rest;
        cur=-1;
        update(ic);
    }

    // ================= 双拼、注音 =================

    private boolean codeKey(InputConnection ic,CodeKeys codes,String key) {
        CodeKeys.Edit edit=codes.type(input,cur,key);
        if (edit.text.equals(input)) return !input.isEmpty() || !key.equals(";");
        if (input.isEmpty() && pendingLocal.isEmpty()) privateComposition=!learnOk;
        if (input.isEmpty() && outQ.isEmpty() && seedChinese()) setContextAsync(ic);
        applyCode(ic,edit);
        return true;
    }

    private void applyCode(InputConnection ic,CodeKeys.Edit edit) {
        input=edit.text;
        cur=edit.caret>=input.length() ? -1 : edit.caret;
        if (input.isEmpty()) resetComposing();
        update(ic);
    }

    // ================= 笔画 =================

    private static volatile StrokeTable strokes;
    private boolean strokesLoading;

    static StrokeTable loadStrokes(android.content.Context source) throws java.io.IOException {
        synchronized (StrokeTable.class) {
            if (strokes==null) try (InputStream data=source.getAssets().open("strokes.tsv")) { strokes=StrokeTable.load(data); }
            return strokes;
        }
    }

    private void strokeKey(InputConnection ic,String keys) {
        if (input.length()+keys.length()>48) return;
        if (input.isEmpty() && pendingLocal.isEmpty()) privateComposition=!learnOk;
        if (cur<0) input+=keys; else insertAtCursor(keys);
        wubiRequery(ic);
    }

    private void lookupShape() {
        simple=new ArrayList<>();
        simpleHints=new ArrayList<>();
        waitingStrokes=false;
        if (input.isEmpty()) return;
        if (isStroke()) {
            ensureModeData();
            StrokeTable table=strokes;
            if (table==null) { waitingStrokes=true; return; }
            for (StrokeTable.Item it:table.lookup(input,StrokeTable.LIMIT)) {
                simple.add(it.text);
                simpleHints.add(it.rest.length()<=4 ? it.rest : "");
            }
            return;
        }
        WubiTable t=wubi;
        if (t!=null) for (WubiTable.Item it:t.lookup(input,40)) { simple.add(it.text); simpleHints.add(it.rest); }
        if (!optWubiHint) simpleHints=new ArrayList<>();
    }

    // ================= 五笔 =================

    private void bufferWubi(String letter) {
        if (cur<0) input+=letter; else insertAtCursor(letter);
        candKind=KIND_WUBI;
        simple=new ArrayList<>();
        simpleHints=new ArrayList<>();
        if (waitingWubi==null) {
            final Object request=waitingWubi=new Object();
            final int field=session;
            ensureModeData();
            // Queued after the table load. Backspace edits input directly and
            // a field/keyboard change invalidates this request before replay.
            worker.execute(new Runnable() { public void run() {
                main.post(new Runnable() { public void run() {
                    if (waitingWubi!=request || field!=session || !fieldActive || secureField || !isWubi()) return;
                    InputConnection ic=getCurrentInputConnection();
                    if (ic==null) return;
                    waitingWubi=null;
                    String raw=input;
                    input="";
                    if (wubi==null) { emit(raw); refresh(""); return; }
                    for (int i=0;i<raw.length();i++) wubiKey(ic,raw.substring(i,i+1));
                    prepareKeys();
                } });
            } });
        }
        if (input.length()>=48) finishBufferedShape(false,false);
        refresh("");
    }

    // Reserve the commit before processing punctuation or the next draft. The
    // worker runs behind the table load, even when its UI callback is pending.
    private void finishBufferedShape(final boolean rawOnMiss,final boolean predict) {
        final boolean stroke=isStroke();
        if (stroke ? !waitingStrokes : waitingWubi==null) return;
        waitingWubi=null;
        waitingStrokes=false;
        final String raw=input;
        cur=-1;
        input="";
        if (raw.isEmpty()) return;
        final int field=session;
        final Out result=queueShape("",predict);
        worker.execute(new Runnable() { public void run() {
            String decoded=stroke ? StrokeTable.faces(raw) : raw;
            try {
                if (stroke) {
                    StrokeTable table=strokes;
                    if (table!=null) {
                        List<StrokeTable.Item> found=table.lookup(raw,1);
                        if (!found.isEmpty()) decoded=found.get(0).text;
                        else if (!rawOnMiss) decoded="";
                    }
                } else if (wubi!=null) decoded=wubi.resolveBuffered(raw);
            }
            catch (RuntimeException ignored) { /* Do not leave a gap in the ordered output queue. */ }
            final String value=decoded;
            main.post(new Runnable() { public void run() {
                if (field!=session || !fieldActive) return;
                result.text=value;
                result.ready=true;
                flushOut();
            } });
        } });
    }

    private void wubiKey(InputConnection ic, String L) {
        WubiTable t = wubi;
        if (t==null || waitingWubi!=null) { bufferWubi(L); return; }
        if (cur>=0 && cur<input.length()) {
            if (input.length()<4) { insertAtCursor(L); wubiRequery(ic); }
            return;
        }
        cur=-1;
        String next = input + L;
        if (input.length() >= 4 || !t.hasPrefix(next)) {
            // 第五码或空码：先上屏当前首选，再以这个键开始新的编码
            if (!input.isEmpty() && !simple.isEmpty() && !commitSimple(ic, 0, false)) return;
            input = "";
            next = L;
            if (!t.hasPrefix(next)) { refresh(""); return; }
        }
        input = next;
        List<WubiTable.Item> items = t.lookup(input, 40);
        simple = new ArrayList<>();
        simpleHints = new ArrayList<>();
        for (WubiTable.Item it : items) { simple.add(it.text); simpleHints.add(it.rest); }
        candKind = KIND_WUBI;
        if (!optWubiHint) simpleHints = new ArrayList<>();
        if (optWubiAuto4 && input.length() == 4 && t.exactCount(input) == 1) { commitSimple(ic, 0, true); return; }
        refresh("");
    }

    private void wubiRequery(InputConnection ic) {
        lookupShape();
        candKind = KIND_WUBI;
        if (input.isEmpty()) {
            ic.finishComposingText();
            resetComposing();
            update(ic);
            return;
        }
        refresh("");
    }

    /** 上屏五笔 / 手写候选，并给出联想 */
    private boolean commitSimple(InputConnection ic, int i, boolean predict) {
        main.removeCallbacks(hwTimeout);
        if (i < 0 || i >= simple.size()) return false;
        return commitShape(ic,simple.get(i),predict,true);
    }

    /** A different keyboard can become ready before the preceding conversion.
     * Retain only this choice's code, never the draft being typed when it lands. */
    private Out queueShape(final String code,final boolean predict) {
        final int scope=languageEpoch, epoch=learningEpoch, practice=habitEpoch;
        final String keyboard=mode;
        final Out result=new Out();
        result.accepted=new Runnable() { public void run() {
            if (scope!=languageEpoch || !chinese || !keyboard.equals(mode)) return;
            if (epoch==learningEpoch && practice==habitEpoch) acceptShape(result.text,code);
            if (!outQ.isEmpty() || hasDraft()) return;
            setContextAsync(getCurrentInputConnection(),result.relocation==null ? result.text : null);
            if (predict) showPredictions();
        } };
        enqueue(result);
        return result;
    }

    private boolean commitShape(InputConnection ic,String text,boolean predict,boolean word) {
        main.removeCallbacks(hwTimeout);
        TapCommit relocation=nextRelocation;
        final String code=word && candKind==KIND_WUBI && keyMode()==KeyPredictor.WUBI && personalizedKeys() ? input : "";
        boolean queued=!outQ.isEmpty();
        if (queued) {
            Out result=queueShape(code,predict);
            result.text=text;
            result.replacing=word ? null : "";
            result.ready=true;
            flushOut();
        } else if (relocation!=null) {
            nextRelocation=null;
            if (!relocation.apply(ic,text,new Runnable() {
                public void run() { acceptShape(text,code); }
            })) { refresh(""); return false; }
        } else {
            if (!write(ic,text,word ? null : "")) { refresh(""); return false; }
            acceptShape(text,code);
        }
        cur=-1;
        draftOrigin=null;
        if (!queued) noteOwnEdit();
        enLastWord=null;
        Engine e = shared;
        if (e != null && !queued) {
            setContextAsync(ic,relocation==null ? text : null);
            dirty = true;
        }
        input = "";
        simple = new ArrayList<>();
        simpleHints = new ArrayList<>();
        if (isHand()) {
            ++querySeq;
            if (view != null) view.clearInk();
        }
        candKind = KIND_ENGINE;
        applyUpdateIfReady(false);
        if (predict && e != null && !queued) showPredictions();
        else { cands = new ArrayList<>(); refresh(""); }
        prepareKeys();
        return true;
    }

    private void acceptShape(String text,String code) {
        keyState.forgetReceipt();
        if (!code.isEmpty() && keyMode()==KeyPredictor.WUBI && personalizedKeys() && !ReviewHistory.sensitive(text)) {
            LearnedEdit edit=new LearnedEdit(text,text,null);
            if (edit.confirmed) {
                keyState.accepted(KeyPredictor.WUBI,code,habits);
                edit.keys=keyState.receipt();
                habitsDirty = true;
            }
        }
    }

    // ================= 手写 =================

    @Override
    public void onStrokes(final List<float[]> strokes, final float side) {
        main.removeCallbacks(hwTimeout);
        final Handwriting h = hw;
        final HwCnn net = cnn;
        if (secureField || !fieldActive || !isHand()) return;
        closeMore();
        if (strokes.isEmpty()) draftOrigin=null;
        else {
            trackDraft();
            cancelEditorPrediction();
            activePrediction = -1;
        }
        if (h==null && net==null && !strokes.isEmpty()) {
            final int field=session, ticket=++querySeq;
            inkRequest = ticket;
            ensureModeData();
            worker.execute(new Runnable() { public void run() {
                main.post(new Runnable() { public void run() {
                    if (field!=session || ticket!=querySeq || !isHand() || !fieldActive || secureField) return;
                    if (cnn!=null || hw!=null) onStrokes(strokes,side);
                    else publishHand(ticket, new ArrayList<String>());
                } });
            } });
            return;
        }
        // 先作废还在路上的识别结果（撤销最后一笔时不能让旧结果回填并自动上屏）
        final int seq = ++querySeq;
        if (strokes.isEmpty()) {
            simple = new ArrayList<>(); simpleHints = new ArrayList<>();
            candKind = KIND_ENGINE; refresh(""); return;
        }
        inkRequest = seq;
        InputConnection ic = getCurrentInputConnection();
        CharSequence before = ic == null || privacyActive() ? null : ic.getTextBeforeCursor(16, 0);
        final String ctx = before == null ? "" : before.toString();
        final Engine e = shared;
        if (net != null) { worker.execute(new Runnable() { public void run() { cnnClassify(net, strokes, ctx, e, seq); } }); return; }
        worker.execute(new Runnable() {
            public void run() {
                // 全屏手写（side < 0）：字的大小位置不定，按笔迹外框缩放到标准书写区
                final float sd = side > 0 ? side : 300f;
                final List<Handwriting.Result> r = h.classify(side > 0 ? Handwriting.centerX(strokes, sd)
                        : Handwriting.boxFit(strokes, sd, 0.85f), sd, sd, 30);
                // 用上文 + 小 Transformer 重排（合成手写测试：首选 74% → 89%）
                final List<String> out = new ArrayList<>();
                float[] lm = null;
                if (e != null && e.neural != null && e.alpha > 0 && !r.isEmpty()) {
                    String[] cs = new String[r.size()];
                    for (int i = 0; i < cs.length; i++) cs[i] = r.get(i).ch;
                    lm = e.neural.scoreBatch(ctx, cs);
                }
                Integer[] ord = new Integer[r.size()];
                final double[] sc = new double[r.size()];
                for (int i = 0; i < ord.length; i++) { ord[i] = i; sc[i] = r.get(i).score + (lm == null ? 0 : HW_LM_WEIGHT * lm[i]); }
                java.util.Arrays.sort(ord, new java.util.Comparator<Integer>() {
                    public int compare(Integer a, Integer b) { return Double.compare(sc[b], sc[a]); }
                });
                for (int i = 0; i < Math.min(15, ord.length); i++) out.add(r.get(ord[i]).ch);
                if (!r.isEmpty()) readings().keepVisual(out, r.get(0).ch, false, ctx.isEmpty());
                publishHand(seq, out);
            }
        });
    }

    static final double HW_LM_WEIGHT = 0.2;
    static final double CNN_LM_WEIGHT = 0.5;   // CNN 输出是对数概率，留出集上 0.4–0.7 都接近最优

    /** CNN 识别 + 上文下一字分布重排（一次前向拿整张分布） */
    private void cnnClassify(HwCnn net, List<float[]> strokes, String ctx, Engine e, final int seq) {
        List<HwCnn.Result> r;
        try { r = net.classify(strokes, 30); }
        catch (Exception ex) {
            loadError = "手写识别失败：" + ex;
            publishHand(seq, new ArrayList<String>());
            return;
        }
        if (seq != querySeq) return;
        float[] next = e != null && e.neural != null && e.alpha > 0 ? e.neural.nextLogProbs(ctx) : null;
        Integer[] ord = new Integer[r.size()];
        final double[] sc = new double[r.size()];
        for (int i = 0; i < ord.length; i++) {
            ord[i] = i;
            sc[i] = r.get(i).logp + (next == null ? 0 : CNN_LM_WEIGHT * e.neural.charLogProb(next, r.get(i).ch));
        }
        java.util.Arrays.sort(ord, new java.util.Comparator<Integer>() {
            public int compare(Integer a, Integer b) { return Double.compare(sc[b], sc[a]); }
        });
        final List<String> out = new ArrayList<>();
        for (int i = 0; i < Math.min(15, ord.length); i++) out.add(r.get(ord[i]).ch);
        // A rare character can map to UNK in the language model even
        // when its shape was recognized confidently. Keep it reachable.
        if (!r.isEmpty()) readings().keepVisual(out, r.get(0).ch,
                r.size() == 1 || r.get(0).logp - r.get(1).logp >= 2.3f, ctx.isEmpty());
        if (seq != querySeq) return;
        net.suggestRepeated(strokes, readings().repeats, out);
        publishHand(seq, out);
    }

    private void publishHand(final int seq, final List<String> out) {
        final List<String> labels = readings().hints(out);
        main.post(new Runnable() {
            public void run() {
                if (seq != querySeq || !isHand() || !fieldActive || secureField) return;
                inkRequest = -1;
                closeMore();
                simple = out;
                simpleHints = labels;
                candKind = KIND_HAND;
                cands = new ArrayList<>();
                handAlt = -1;
                refresh("");
                scheduleHandCommit();
            }
        });
    }

    private void scheduleHandCommit() {
        main.removeCallbacks(hwTimeout);
        if (candKind == KIND_HAND && !simple.isEmpty() && (view == null || !view.isMore()))
            main.postDelayed(hwTimeout, KeyboardLayout.handwritingDelay(getSharedPreferences("settings", MODE_PRIVATE),mode));
    }

    // —— 手写上屏后：前几个是改选（替换刚上屏的字），后面是下一字预测（接着输入） ——
    // Keep the complete recognition list while the strip shows five
    // alternatives and a separate set of next-word predictions.
    private List<String> handGrid;
    private int handAlt = -1;   // KIND_HAND_DONE 时改选候选的个数；-1 表示全是改选

    /** 按光标前的文字算下一字候选，和改选候选拼在一起显示 */
    private void showHandNext(final List<String> alts) {
        final Engine e = shared;
        InputConnection ic = getCurrentInputConnection();
        CharSequence b = ic == null || privacyActive() ? null : ic.getTextBeforeCursor(16, 0);
        final String ctx = b == null ? "" : b.toString();
        simple = new ArrayList<>(alts);
        // Only the alternatives were drawn by the user. Next-word
        // predictions, emoji and symbols have no handwriting label.
        simpleHints = readings().hints(alts);
        handAlt = alts.size();
        candKind = KIND_HAND_DONE;
        refresh("");
        if (e == null || e.neural == null || e.alpha <= 0 || !optChinesePrediction || privacyActive()) return;
        final int seq = ++querySeq;
        worker.execute(new Runnable() {
            public void run() {
                float[] next = e.neural.nextLogProbs(ctx);
                final List<String> nx = next == null ? new ArrayList<String>() : e.neural.topNext(next, 8);
                main.post(new Runnable() {
                    public void run() {
                        if (seq != querySeq || candKind != KIND_HAND_DONE) return;
                        ArrayList<String> l = new ArrayList<>(alts);
                        for (String c : nx) if (l.size() < alts.size() + 6 && !alts.contains(c)) l.add(c);
                        simple = l;
                        simpleHints = readings().hints(alts);
                        if (!alts.isEmpty()) while (simpleHints.size() < l.size()) simpleHints.add("");
                        refresh("");
                    }
                });
            }
        });
    }

    /** 点了下一字候选：接着上屏，再给下一轮下一字 */
    private void commitHandNext(InputConnection ic, String ch) {
        if (!ic.commitText(ch, 1)) return;
        final Engine e = shared;
        final int epoch = learningEpoch;
        final boolean learn = allowLearning();
        if (e!=null) {
            final LearnedEdit edit=new LearnedEdit(ch,ch,e);
            onEngine(new Runnable() { public void run() { edit.learned=e.commitTracked(ch,learn && edit.confirmed && epoch==learningEpoch); } });
        }
        lastHw = ch;
        dirty = true;
        showHandNext(new ArrayList<String>());
    }

    /** 停笔超时：首选上屏、清空书写板，候选保留以便改选 */
    private void hwAutoCommit() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || candKind != KIND_HAND || simple.isEmpty() || !isHand()
                || !fieldActive || secureField || view != null && view.isMore()) return;
        lastHw = simple.get(0);
        if (!ic.commitText(lastHw, 1)) return;
        Engine e = shared;
        final String hwText = lastHw;
        final int epoch = learningEpoch;
        final boolean learn = allowLearning();
        if (e!=null) {
            final LearnedEdit edit=new LearnedEdit(hwText,hwText,e);
            onEngine(new Runnable() { public void run() { edit.learned=e.commitTracked(hwText,learn && edit.confirmed && epoch==learningEpoch); } });
        }
        dirty = true;
        if (view != null) view.clearInk();
        // 改选只留前 5 个识别结果，后面接下一字预测
        showHandNext(new ArrayList<>(simple.subList(0, Math.min(5, simple.size()))));
    }

    /** 用户改选了自动上屏的字：替换掉它 */
    private void replaceHw(InputConnection ic, int index) {
        if (index >= simple.size()) return;
        replaceHw(ic,simple.get(index),true);
    }

    private void replaceHw(InputConnection ic,String pick,boolean word) {
        CharSequence before = ic.getTextBeforeCursor(lastHw.length(), 0);
        if (before == null || !before.toString().equals(lastHw)) return;
        final String previous = lastHw;
        ic.deleteSurroundingText(previous.length(), 0);
        final CharSequence left = seedChinese() ? ic.getTextBeforeCursor(Engine.CONTEXT_CHARS, 0) : null;
        if (!write(ic,pick,word ? null : "")) { ic.commitText(previous, 1); return; }
        final Engine e = shared;
        final int epoch = learningEpoch;
        final boolean learn = allowLearning();
        if (e!=null) {
            final LearnedEdit edit=new LearnedEdit(pick,pick,e);
            onEngine(new Runnable() { public void run() {
                if (learn && edit.confirmed && epoch==learningEpoch) e.unlearnLast(previous);
                e.setContext(left==null ? "" : left.toString());
                edit.learned=e.commitTracked(pick,word && learn && edit.confirmed && epoch==learningEpoch);
            } });
        }
        dirty = true;
        lastHw = pick;
        simple = new ArrayList<>();
        candKind = KIND_ENGINE;
        if (e != null) showPredictions(); else refresh("");
    }

    private void commitRaw(InputConnection ic) {
        final Engine e = shared;
        String shown = isT9() && !suggestedPinyin.isEmpty() ? suggestedPinyin : CodeKeys.literal(mode,input);
        String text = pendingLocal + shown.replace("'", "");
        simple = new ArrayList<>();
        candKind = KIND_ENGINE;
        if (view != null) view.setT9Syllables(null);
        emit(text);
        resetComposing();
        refresh("");
    }

    /** 清空输入串（引擎侧的已选部分在后台线程清掉，主线程不等待） */
    private void resetComposing() {
        handGrid = null;
        waitingWubi=null;
        waitingStrokes=false;
        closeMore();
        main.removeCallbacks(hwTimeout);
        pinyin.clear();
        suggestedPinyin = "";
        cur = -1;
        input = "";
        clearPicks();
        candsFor = "";
        afterQuery = null;
        cands = new ArrayList<>();
        ++querySeq;
        final Engine e = shared;
        if (e != null) worker.execute(new Runnable() { public void run() { e.cancelPending(); } });
        applyUpdateIfReady(false);
    }

    private boolean seedChinese() {
        return fieldActive && editorSeed && textKeys && chinese && !hasSelection && !privacyActive();
    }

    /** 读取光标前文本，在引擎线程上设为上文（extra：刚上屏、可能还没反映到编辑框里的文字） */
    private void setContextAsync(InputConnection ic) { setContextAsync(ic, null); }

    private void setContextAsync(InputConnection ic, String extra) {
        final Engine e = shared;
        if (e == null) return;
        CharSequence b = seedChinese() ? ic.getTextBeforeCursor(Engine.CONTEXT_CHARS, 0) : null;
        String t = b == null ? "" : b.toString();
        if (extra != null && !t.endsWith(extra)) t += extra;
        final String ctx = t;
        onEngine(new Runnable() { public void run() { e.setContext(ctx); } });
    }

    /** 在引擎线程上执行（与查询同一线程、按顺序），主线程从不等待引擎 */
    private void onEngine(final Runnable r) {
        if (shared == null) return;
        worker.execute(r);
    }

    private void update(final InputConnection ic) {
        final Engine e = shared;
        final String in = input;
        final boolean t9 = isT9();
        candKind = KIND_ENGINE;
        if (candsFor.isEmpty() && !cands.isEmpty()) cands = new ArrayList<>();
        if (in.isEmpty() || e == null) {
            suggestedPinyin = "";
            if (view != null) view.setT9Syllables(null);
            cands = new ArrayList<>();
            candsFor = "";
            if (in.isEmpty() && e != null) refreshContext.run();
            refresh("");
            return;
        }
        final String asked = CodeKeys.query(mode,in);
        final int seq = ++querySeq;
        if (view != null && view.isMore()) {
            cands = new ArrayList<>();
            candsFor = "";
            morePage = null;
            final KeyboardView host = view;
            host.waitForMore();
            // 先停用旧页的点击。新结果通常在一两帧内到达，直接换页，不闪空网格。
            main.postDelayed(new Runnable() {
                public void run() {
                    if (seq == querySeq && fieldActive && host == view && in.equals(input)
                            && !in.equals(candsFor)) refresh("");
                }
            }, 64);
        } else refresh("");   // 先把新按的字母显示在输入行
        worker.execute(new Runnable() {
            public void run() {
                if (seq != querySeq) return;   // 已有更新的输入：跳过，避免排队卡顿
                long t = System.nanoTime();
                e.t9 = t9;
                // 第一阶段：n-gram 结果，马上显示
                final List<Engine.Candidate> r = e.query(asked, false);
                final List<String> syl = t9 ? e.t9Syllables(in, new int[1]) : null;
                final String display = displayOf(e, r, in, t9);
                final long ms = (System.nanoTime() - t) / 1000000;
                main.post(new Runnable() {
                    public void run() {
                        if (seq != querySeq) return;
                        showResult(r, in, display, syl, t9);
                    }
                });
                // 第二阶段：小 Transformer 重排；期间有新输入就放弃
                if (e.alpha > 0 && seq == querySeq) {
                    final List<Engine.Candidate> r2 = e.rerankCopy(r);
                    if (r2 == null) return;
                    final String display2 = displayOf(e, r2, in, t9);
                    main.post(new Runnable() {
                        public void run() {
                            if (seq != querySeq) return;
                            showResult(r2, in, display2, syl, t9);
                        }
                    });
                }
            }
        });
    }

    /** 输入行显示的内容。全键：始终是用户实际按下的字母，只在首选的切分与原字母一致时加上分隔（纠错不改写输入行）；
     *  九键：按键是数字，显示首选对应的拼音 */
    static String displayOf(Engine e, List<Engine.Candidate> r, String in, boolean t9) {
        if (r.isEmpty()) return in;
        if (!t9) return e.segmentation(in,r);
        Engine.Candidate top = r.get(0);
        String disp = top.entered != null ? top.entered : e.pinyinOf(top);
        if (in.indexOf('v') < 0) disp = Engine.ueSpelling(disp);
        if (top.consumed < in.length()) disp += "'" + in.substring(top.consumed).replaceAll("^'+", "");
        return disp;
    }

    /** 输入行显示位置 → 输入串位置（跳过自动插入的分隔符） */
    static int rawIndex(String shown, String raw, int idx) {
        return TextEditing.rawIndex(shown,raw,idx,false);
    }

    private void showResult(List<Engine.Candidate> r, String in, String display, List<String> syl, boolean t9) {
        if (!in.equals(input)) return;
        if (!r.isEmpty() && shared != null && !shared.current(r.get(0))) {
            update(getCurrentInputConnection());
            return;
        }
        cands = r;
        candsFor = in;
        // 自动分词：输入行显示首选候选的拼音切分（由历史和上文决定）
        suggestedPinyin = display;
        if (t9 && view != null) view.setT9Syllables(syl);
        refresh("");
        if (afterQuery != null) { Runnable a = afterQuery; afterQuery = null; a.run(); }
    }

    @Override
    public void onCandidate(int index) {
        anotherEdit();
        if (inlineEditor!=null) stopInline();
        final InputConnection ic = getCurrentInputConnection();
        if (secureField || index < 0 || !fieldActive) return;
        if (view != null && (view.holding() || view.isMore() && candKind==KIND_ENGINE
                && !extensionActive() && !input.equals(candsFor))) return;
        if (!toolCode.isEmpty()) {
            if (ic != null && toolsAllowed() && index < toolValues.size()) commitTool(toolValues.get(index));
            return;
        }
        // While the next stroke is being classified, the visible row
        // still refers to the previous shape. Never commit its stale index.
        if (isHand() && inkRequest == querySeq) return;
        if (isHand() && handGrid != null) closeMore();
        if (ic != null) { index = mapShortcut(ic,index); if (index < 0) return; }
        if (extensionActive()) { if (ic!=null) pickLanguage(index); return; }
        if (ic != null) { index = mapEmojiIndex(ic, index); if (index < 0) return; }
        if (ic != null) { index = mapZhEnIndex(ic, index); if (index < 0) return; }
        if (ic!=null && simpleSymbol!=null && (candKind==KIND_WUBI || candKind==KIND_HAND || candKind==KIND_HAND_DONE)) {
            if (index==1) {
                if (candKind==KIND_HAND_DONE) replaceHw(ic,simpleSymbol,false);
                else commitShape(ic,simpleSymbol,true,false);
                return;
            }
            if (index>1) index--;
        }
        if (ic != null && candKind == KIND_HAND_DONE) {
            if (handAlt >= 0 && index >= handAlt && index < simple.size()) commitHandNext(ic, simple.get(index));
            else replaceHw(ic, index);
            return;
        }
        if (ic != null && candKind == KIND_EN && index < simple.size()) { enPick(ic,simple.get(index)); return; }
        if (ic != null && candKind == KIND_EN_PRED && index < simple.size()) { enFinish(ic,simple.get(index),true); return; }
        if (ic != null && candKind != KIND_ENGINE) { commitSimple(ic, index, true); return; }
        if (ic == null || index >= cands.size()) return;
        pickEngine(ic, cands.get(index), candsFor);
    }

    /** 选一个引擎候选（候选栏或展开选词表）；forInput 是这批候选对应的输入 */
    private void pickEngine(final InputConnection ic, final Engine.Candidate c, String forInput) {
        final Engine e = shared;
        if (ic == null || e == null) return;
        if (c.prediction && (!input.isEmpty() || !chinese || privacyActive())) return;
        if (!e.current(c)) {
            if (input.isEmpty()) showPredictions(); else update(ic);
            return;
        }
        if (!c.prediction && (forInput.isEmpty() || !input.startsWith(forInput))) return;
        if (c.requiresSameInput() && !forInput.equals(input)) return;
        final String in = CodeKeys.query(mode,input);
        String remaining = input.substring(Math.min(c.consumed, input.length()));
        while (remaining.startsWith("'")) remaining = remaining.substring(1);
        final int epoch = learningEpoch;
        final boolean learn = allowLearning();
        final HabitReceipt habit = continueHabit();
        // 展开分组是独立候选对象。按实际展示的首选文字判断，避免把组内的同一首选算作改选。
        final boolean alternative = !cands.isEmpty() && !c.text.equals(cands.get(0).text);
        habit.include(e, in, c, alternative ? 1 : 0);
        if (remaining.isEmpty()) {
            final String selected = pendingLocal + c.text;
            cur = -1;
            input = ""; clearPicks(); candsFor = "";
            privateComposition = false;
            emitTyped(selected, c.isSymbol() ? "" : null, new Runnable() { public void run() {
                if (c.isSymbol()) {
                    onEngine(new Runnable() { public void run() { e.select(in, c, false); } });
                    return;
                }
                final LearnedEdit edit=learn && epoch==learningEpoch
                        ? new LearnedEdit(selected,selected,e) : null;
                final boolean confirmed=edit!=null && edit.confirmed;
                if (confirmed) {
                    if (!c.prediction) edit.accept(habit);
                    dirty=true;
                }
                onEngine(new Runnable() { public void run() {
                    Engine.SelectResult result=e.select(in,c,confirmed && epoch==learningEpoch,alternative);
                    if (confirmed) edit.learned=result.learned;
                } });
            } });
            showPredictions();
        } else {
            onEngine(new Runnable() { public void run() { e.select(in, c, false); } });
            lastPick=new CompositionExit.Pick<>(lastPick,input,remaining,pendingLocal,pendingHabit);
            pendingHabit = habit;
            pendingLocal += c.text;
            // 剩余拼音可能与原输入的开头相同，不允许复用上一段的点击目标。
            cands = new ArrayList<>();
            candsFor = "";
            input = remaining;
            pinyin.clear();
            suggestedPinyin = "";
            cur = -1;
            update(ic);
        }
    }

    /** A pick is still provisional while the suffix is being composed.
     * Undo the matching decoder step before its next query, even if the
     * preceding pick is still waiting on the worker. Never edit the field. */
    private boolean undoPick() {
        final Engine e=shared;
        InputConnection ic=getCurrentInputConnection();
        if (e==null || secureField || !chinese || isShape() || isHand() || extensionActive()
                || input.isEmpty() || !sameEditor(ic)
                || !getSharedPreferences("settings",MODE_PRIVATE).getBoolean(CompositionExit.UNDO_PICK,true)) return false;
        forgetDeleted();
        repeatReachedEnd=false;
        CompositionExit.Pick<HabitReceipt> pick=lastPick;
        lastPick=pick.previous;
        pendingLocal=pendingLocal.substring(0,pick.prefixLength);
        pendingHabit=pick.prior;
        input=pick.keys+input;
        if (cur>=0) cur+=pick.keys.length();
        cands=new ArrayList<>();
        candsFor=suggestedPinyin="";
        afterQuery=null;
        pinyin.clear();
        if (view!=null) view.setT9Syllables(null);
        onEngine(new Runnable() { public void run() { e.undoPendingPick(); } });
        update(ic);
        trackDraft();
        prepareKeys();
        return true;
    }

    // ================= 确认上屏与删除 =================

    private final CommitTrail trail=new CommitTrail();
    private boolean movedInField;

    /** The editor and aggregate receipts live on the UI thread. Both creation
     * and revision of an engine receipt run FIFO on the decoder worker. */
    private final class LearnedEdit implements CommitTrail.Revision {
        final String original;
        final int epoch=learningEpoch, practice=habitEpoch;
        final Engine engine;
        Engine.Learned learned;
        final boolean confirmed;
        KeyCounts.Receipt keys;
        InputHabits.Receipt spelling;
        EnglishEngine english;
        int englishEpoch;
        String previous;
        LanguageSession.Receipt language;
        java.lang.ref.WeakReference<LearnedEdit> following;
        boolean intact=true, detached;

        LearnedEdit(String word,String committed,Engine engine) {
            original=word; this.engine=engine;
            InputConnection ic=getCurrentInputConnection();
            // A successful binder call alone does not tell us if an editor's
            // length limit, filter or read-only state rejected the change.
            confirmed=sameEditor(ic) && allowLearning() && !secureField && !verificationHint
                    && !assistBlocked && !ReviewHistory.sensitive(word)
                    && trail.add(EditorDeletion.read(ic,Math.max(48,committed.length())),word,committed,this);
        }

        void accept(HabitReceipt habit) {
            keyState.forgetReceipt();
            spelling=habit.accepted();
            keys=keyState.receipt();
        }

        public void followedBy(CommitTrail.Revision next) {
            // The trail (or a pending undo) owns the next commit. Do not
            // keep deleted neighbours alive past their recovery window.
            if (intact) following=new java.lang.ref.WeakReference<>((LearnedEdit)next);
        }

        public void retain(final String kept) {
            if (epoch!=learningEpoch || privacyActive()) return;
            final boolean restore=original.equals(kept);
            final LearnedEdit next=intact!=restore && following!=null ? following.get() : null;
            if (engine!=null) {
                dirty=true;
                onEngine(new Runnable() { public void run() {
                    engine.revise(learned,kept);
                    if (next!=null && next.engine==engine) engine.link(next.learned,original,restore);
                } });
            }
            if (intact==restore) return;
            intact=restore;
            if (practice==habitEpoch) {
                if (keys!=null && keys.change(restore)) habitsDirty=true;
                if (spelling!=null && spelling.change(restore)) habitChanged();
            }
            if (english!=null) synchronized (english) {
                if (englishEpoch==english.editEpoch()) {
                    String left=detached ? null : previous;
                    if (restore) english.learn(left,original);
                    else english.unlearn(left,original);
                    if (next!=null && next.english==english && next.englishEpoch==englishEpoch
                            && original.equalsIgnoreCase(next.previous) && next.detached==restore) {
                        next.detached=!restore;
                        if (next.intact) english.link(next.previous,next.original,restore);
                    }
                    englishDirty=true;
                }
            }
            if (language!=null) language.change(restore,extension);
        }
    }

    private EditorDeletion.Plan waitingDelete;
    private EditorDeletion.Undo deletedText;
    private CommitTrail.Patch deletedRecords;
    private DeletedDraft deletedDraft;
    private boolean waitingRepeat;
    private long deletedAt;
    private int deleteBoundary, deleteViewGeneration;
    private final Runnable expireDeleted=new Runnable() { public void run() {
        if (android.os.SystemClock.uptimeMillis()-deletedAt>=DeleteSwipe.RECOVER_MS) {
            forgetDeleted();
            if (view!=null) view.expireDeletePreview();
        }
    } };
    private final Runnable verifyDelete=new Runnable() { public void run() { confirmDeletion(true); } };

    private void forgetDeleted() {
        main.removeCallbacks(expireDeleted);
        deletedText=null; deletedRecords=null; deletedDraft=null;
    }

    private void expireLater() {
        main.removeCallbacks(expireDeleted);
        deletedAt=android.os.SystemClock.uptimeMillis();
        main.postDelayed(expireDeleted,DeleteSwipe.RECOVER_MS);
    }

    @Override public boolean canUndoDelete() {
        return recoveryAllowed() && (waitingDelete!=null || (deletedText!=null || deletedDraft!=null)
                && android.os.SystemClock.uptimeMillis()-deletedAt<DeleteSwipe.RECOVER_MS);
    }

    @Override public boolean deletingSelection() { return !hasDraft() && hasSelection; }

    private boolean protectedEditor() {
        return secureField || verificationHint || assistBlocked || privacyActive();
    }

    private boolean recoveryAllowed() {
        return !protectedEditor() && inputViewStarted
                && DeleteSwipe.allowed(getSharedPreferences("settings",MODE_PRIVATE),DeleteSwipe.RESTORE);
    }

    private DeletePreview.Source draftPreview() {
        if (!toolCode.isEmpty()) return DeletePreview.text("",toolCode,toolCaret,toolCaret<0 ? 0 : 1);
        if (isHand() && view!=null && !view.inkStrokes().isEmpty())
            return DeletePreview.ink(view.inkStrokes().size());
        if (extensionActive()) return DeletePreview.language(extension.profile,extension.raw,extension.caret);
        if (!enWord.isEmpty()) return DeletePreview.text("",enWord,enCur,0);
        return DeletePreview.draft(mode,codes(),pendingLocal,input,cur);
    }

    @Override public DeletePreview.Source beginDeletePreview(final boolean restore) {
        final InputConnection ic=getCurrentInputConnection();
        if (!sameEditor(ic) || !inputViewStarted || protectedEditor() || privateComposition
                || enPrivateSpan || extensionActive() && extension.privateSpan || !outQ.isEmpty()) return null;
        if (waitingDelete!=null) confirmDeletion(false);
        if (restore && !canUndoDelete()) return null;
        final int boundary=deleteBoundary, generation=deleteViewGeneration;
        final boolean draft=hasDraft();
        final EditorDeletion.Snapshot before=EditorDeletion.local(ic);
        if (before==null) return draft && !restore ? draftPreview() : null;
        DeletePreview.Source original=draft ? draftPreview() : DeletePreview.editor(before);
        final DeletePreview.Source source;
        if (restore) {
            if (deletedDraft!=null && !deletedDraft.queued && !deletedDraft.guard.matches(before)
                    || deletedText!=null && !deletedText.guard.matches(before)) {
                forgetDeleted();
                return null;
            }
            source=DeletePreview.recovery(original,deletedDraft!=null ? deletedDraft.preview()
                    : DeletePreview.restored(before,deletedText));
        } else source=original;
        // One bounded snapshot per drag. All subsequent MOVE frames are local.
        // A host that changed the field while the finger was down wins.
        return new DeletePreview.Source() {
            public DeletePreview.Frame at(int steps) { return source.at(steps); }
            public boolean current() {
                return boundary==deleteBoundary && generation==deleteViewGeneration
                        && draft==hasDraft() && sameEditor(ic) && inputViewStarted && !protectedEditor()
                        && (!restore || canUndoDelete()) && before.same(EditorDeletion.local(ic));
            }
        };
    }

    private void resetDeletion() {
        draftOrigin=null;
        nextRelocation=null;
        deleteViewGeneration++;
        deleteBoundary++;
        movedInField=false;
        if (view!=null) view.cancelTouch();
        main.removeCallbacks(verifyDelete);
        waitingDelete=null;
        forgetDeleted();
        trail.clear();
        habits.finishEdits();
    }

    private void anotherEdit() {
        confirmDeletion(true);
        deleteBoundary++;
        forgetDeleted();
    }

    private boolean confirmDeletion(boolean last) {
        EditorDeletion.Plan plan=waitingDelete;
        if (plan==null) return false;
        InputConnection ic=getCurrentInputConnection();
        EditorDeletion.Undo cut=sameEditor(ic) && !protectedEditor()
                ? plan.confirmed(EditorDeletion.local(ic)) : null;
        if (cut==null && !last) return false;
        waitingDelete=null;
        main.removeCallbacks(verifyDelete);
        if (cut==null) { forgetDeleted(); return false; }
        boolean recover=recoveryAllowed();
        EditorDeletion.Undo joined=recover && waitingRepeat && deletedText!=null && !hasDraft()
                ? cut.join(deletedText,plan.before) : cut;
        CommitTrail.Patch patch=trail.removed(plan.before,cut,joined==cut ? null : deletedRecords);
        forgetDeleted();
        if (recover && !hasDraft()) {
            deletedText=joined;
            deletedRecords=patch;
            expireLater();
        }
        hasSelection=false;
        enLastWord=null;
        keyState.clear();
        return true;
    }

    private void deleteEditor(InputConnection ic,int steps,boolean all,boolean nativeKey,boolean repeat) {
        confirmDeletion(true);
        if (!repeat) forgetDeleted();
        EditorDeletion.Plan plan=protectedEditor() ? null : EditorDeletion.plan(ic,steps,all,nativeKey);
        if (!sameEditor(ic)) return;
        if (!all && !nativeKey && hasSelection && (plan==null || !plan.before.selected())) {
            // No selection text is needed. A single native backspace consumes
            // the selected range. Further events would delete its neighbours.
            noteOwnEdit();
            sendDel();
            return;
        }
        if (plan!=null && plan.empty() && !nativeKey) return;
        if (plan!=null && !plan.empty()) {
            waitingDelete=plan;
            waitingRepeat=repeat;
        }
        noteOwnEdit();
        if (nativeKey) sendDel();
        else if (plan!=null) {
            if (!plan.apply(ic)) { waitingDelete=null; return; }
        } else if (all) EditorDeletion.clearWithoutReading(ic);
        else {
            // Opaque fields get native backspace events. Never take a snapshot
            // of a password, OTP or app-designated private field.
            for (int i=0;i<steps && sameEditor(ic);i++) sendDel();
        }
        if (waitingDelete!=null && !confirmDeletion(false))
            main.postDelayed(verifyDelete,120);
    }

    @Override public boolean hasDraft() {
        return !input.isEmpty() || !pendingLocal.isEmpty() || !toolCode.isEmpty() || !enWord.isEmpty()
                || extensionActive() && !extension.raw.isEmpty()
                || isHand() && view!=null && !view.inkStrokes().isEmpty();
    }

    private void swipeDelete(final InputConnection ic,String code) {
        if (!sameEditor(ic) || !DeleteSwipe.allowed(getSharedPreferences("settings",MODE_PRIVATE),code)) return;
        final boolean restore=DeleteSwipe.RESTORE.equals(code), all=DeleteSwipe.ALL.equals(code);
        final int steps=DeleteSwipe.steps(code);
        if (!all && !restore && steps<=0) return;
        repeatReachedEnd=false;
        if (freshPaste!=null) hidePaste(true);
        confirmDeletion(true);
        expireDeleted.run();
        if (restore && !recoveryAllowed()) { forgetDeleted(); return; }
        if (restore && deletedDraft!=null) {
            DeletedDraft draft=deletedDraft;
            forgetDeleted();
            if (draft.matches(ic)) draft.restore(ic);
            return;
        }
        if (hasDraft()) {
            if (!restore) deleteDraft(ic,all,steps);
            return;
        }
        final int field=session, boundary=deleteBoundary, generation=deleteViewGeneration;
        if (!restore) forgetDeleted();
        emitAction(new Runnable() { public void run() {
            if (field!=session || generation!=deleteViewGeneration || !sameEditor(ic) || !inputViewStarted) return;
            if (restore) {
                if (boundary!=deleteBoundary || !recoveryAllowed()) return;
                confirmDeletion(true);
                expireDeleted.run();
                EditorDeletion.Undo undo=deletedText;
                CommitTrail.Patch patch=deletedRecords;
                forgetDeleted();
                if (undo==null) return;
                noteOwnEdit();
                int restored=undo.restore(ic);
                if (restored==EditorDeletion.Undo.FAILED) return;
                if (patch!=null) patch.restore();
                hasSelection=restored==EditorDeletion.Undo.SELECTED;
            } else {
                deleteEditor(ic,steps,all,false,false);
                if (boundary!=deleteBoundary) forgetDeleted();
            }
            editing.reset();
            resetNumber(); resetKeys();
            enLastWord=enPrev=lastHw=null;
            enAfterSpace=false;
            clearEnglishContext();
            if (!secureField && !hasDraft()) {
                ++querySeq;
                closeMore();
                candKind=KIND_ENGINE;
                simple=new ArrayList<>(); cands=new ArrayList<>(); candsFor="";
                if (extensionActive()) {
                    extension.boundary();
                    seedLanguage();
                    drawLanguage();
                } else {
                    if (chinese && !privacyActive()) setContextAsync(ic);
                    refresh("");
                }
                if (!privacyActive() && !hasSelection) scheduleEditorPrediction(55);
            }
        } });
    }

    private DeletedDraft snapshotDraft() {
        return recoveryAllowed() && !privateComposition && !enPrivateSpan
                && (!extensionActive() || !extension.privateSpan) ? new DeletedDraft() : null;
    }

    /** Undo is local to the draft that was visible at lift. In particular,
     * restoring pinyin must restore pending choices, never commit plain Latin. */
    private final class DeletedDraft {
        final String keyboard=chinese ? mode : "english";
        final String raw=input, selected=pendingLocal, tool=toolCode, english=enWord;
        final int position=cur, toolAt=toolCaret, englishAt=enCur;
        final EnglishEdit englishSpan=enSpan;
        final LanguageSession language=extensionActive() ? extension : null;
        final String other=language==null ? "" : language.raw;
        final int otherAt=language==null ? -1 : language.caret;
        final HabitReceipt habit=pendingHabit;
        final CompositionExit.Pick<HabitReceipt> picks=lastPick;
        final List<float[]> ink=isHand() && view!=null ? new ArrayList<>(view.inkStrokes()) : null;
        final Engine owner=shared;
        final Engine.Pending saved=!selected.isEmpty() && owner!=null ? new Engine.Pending() : null;
        EditorDeletion.Guard guard;
        boolean queued;

        DeletedDraft() {
            if (saved!=null) onEngine(new Runnable() { public void run() { owner.savePending(saved); } });
        }

        DeletePreview.Frame preview() {
            if (!tool.isEmpty()) return DeletePreview.line(tool,toolAt,1);
            if (ink!=null && !ink.isEmpty()) return new DeletePreview.Frame(null,1,false);
            if (language!=null) return DeletePreview.line(ScriptInput.compose(language.profile.code,other),otherAt,1);
            if (!english.isEmpty()) return DeletePreview.line(english,englishAt,1);
            return DeletePreview.restoredDraft(keyboard,codes(),selected,raw,position);
        }

        void keep(InputConnection ic) {
            queued=!outQ.isEmpty();
            if (!queued) {
                EditorDeletion.Snapshot s=EditorDeletion.local(ic);
                // Local drafts do not touch the editor until the user commits.
                // Mirrored composition must never replace a selection on undo.
                if (s==null || s.selected() && (language!=null || !english.isEmpty())) return;
                guard=new EditorDeletion.Guard(s);
            }
            deletedDraft=this;
            expireLater();
        }

        boolean matches(InputConnection ic) {
            // Raw input can predate the initial dictionary load. A pending
            // conversion must still belong to the decoder that created it.
            return keyboard.equals(chinese ? mode : "english") && language==extension
                    && (owner==shared || owner==null && selected.isEmpty())
                    && (queued || guard.matches(EditorDeletion.local(ic)));
        }

        void restore(InputConnection ic) {
            if (!tool.isEmpty()) {
                toolCode=tool; toolCaret=toolAt;
                toolChanged();
                if (tool.startsWith("v") && view!=null) view.showNumbers();
            } else if (ink!=null && !ink.isEmpty()) {
                view.setInk(ink);
            } else if (language!=null) {
                language.raw=other; language.caret=otherAt;
                languageText(ic);
            } else if (!english.isEmpty()) {
                String old=enWord;
                int from=englishCaret();
                enWord=english; enCur=englishAt; enSpan=englishSpan;
                int to=englishCaret();
                emitAction(new Runnable() { public void run() {
                    noteOwnEdit();
                    if ((protectedEditor() || !englishSpan.replace(ic,old,from,english,to,trail))
                            && enSpan==englishSpan) dropEnglishWord();
                } });
                if (enSpan==englishSpan) enSuggest();
            } else {
                if (saved!=null) onEngine(new Runnable() { public void run() { owner.restorePending(saved); } });
                input=raw; cur=position; pendingLocal=selected; pendingHabit=habit;
                lastPick=picks;
                if (isShape()) wubiRequery(ic); else update(ic);
            }
        }
    }

    private void eraseEnglish(InputConnection ic,boolean all,int steps) {
        int from=englishCaret(), left=all ? 0 : Math.max(0,from-steps);
        int right=all ? enWord.length() : from;
        String old=enWord, kept=old.substring(0,left)+old.substring(right);
        EnglishEdit span=enSpan;
        enWord=kept;
        enCur=left==kept.length() ? -1 : left;
        enAfterSpace=false;
        emitAction(new Runnable() { public void run() {
            noteOwnEdit();
            if ((protectedEditor() || !span.erase(ic,old,from,left,right,kept,trail)) && span==enSpan)
                dropEnglishWord();
        } });
        if (span!=enSpan) return;
        if (!enWord.isEmpty()) enSuggest();
        else {
            resetEnglishWord();
            simple=new ArrayList<>(); candKind=KIND_ENGINE;
            refresh("");
        }
    }

    private void moveEnglish(InputConnection ic,int to) {
        String word=enWord;
        EnglishEdit span=enSpan;
        int from=englishCaret();
        if (from==to) return;
        enCur=to==word.length() ? -1 : to;
        emitAction(new Runnable() { public void run() {
            noteOwnEdit();
            if ((protectedEditor() || !span.move(ic,word,from,to)) && span==enSpan) dropEnglishWord();
        } });
        refresh("");
    }

    private void deleteDraft(InputConnection ic,boolean all,int steps) {
        forgetDeleted();
        boolean mirrored=!enWord.isEmpty() || extensionActive();
        if (mirrored && hasSelection) return;
        DeletedDraft draft=snapshotDraft();
        cancelEditorPrediction();
        closeMore();
        main.removeCallbacks(hwTimeout);
        if (!toolCode.isEmpty()) {
            int end=toolCaret<0 ? toolCode.length() : toolCaret;
            int start=TextEditing.move(toolCode,end,-steps);
            if (!all && toolCaret>=0) start=Math.max(1,start);
            if (all || start==0) { clearTool(); refresh(""); refreshContext.run(); }
            else {
                if (start>=end) return;
                toolCode=toolCode.substring(0,start)+toolCode.substring(end);
                if (toolCaret>=0) toolCaret=start;
                toolChanged();
            }
        } else if (isHand() && view!=null && !view.inkStrokes().isEmpty()) {
            List<float[]> strokes=view.inkStrokes();
            int keep=all ? 0 : Math.max(0,strokes.size()-steps);
            view.setInk(new ArrayList<>(strokes.subList(0,keep)));
        } else if (extensionActive()) {
            if (all) extension.clear();
            else extension.erase(steps);
            languageText(ic);
        } else if (!enWord.isEmpty()) {
            if (!all && englishCaret()==0) return;
            eraseEnglish(ic,all,steps);
        } else {
            int end=cur<0 ? input.length() : Math.min(cur,input.length());
            int start=TextEditing.move(input,end,-steps);
            CodeKeys codes=codes();
            if (codes!=null && !all) {
                CodeKeys.Edit edit=new CodeKeys.Edit(input,end);
                for (int i=0;i<steps && edit.caret>0;i++) edit=codes.erase(edit.text,edit.caret);
                if (edit.text.equals(input)) return;
                input=edit.text;
                cur=edit.caret>=input.length() ? -1 : edit.caret;
            } else {
                if (!all && start==end) return;
                input=all ? "" : input.substring(0,start)+input.substring(end);
                if (cur>=0) cur=start;
            }
            if (input.isEmpty()) {
                resetComposing();
                privateComposition=false;
                simple=new ArrayList<>(); candKind=KIND_ENGINE;
                if (view!=null) view.setT9Syllables(null);
                refresh("");
                refreshContext.run();
            } else if (isShape()) wubiRequery(ic);
            else update(ic);
        }
        if (draft!=null) draft.keep(ic);
    }

    private EditorRelocation.Origin draftOrigin;
    private TapCommit nextRelocation;
    private boolean movingDraft, editingAtTap;

    private void writeMirror(InputConnection ic,String word,int caret) {
        noteOwnEdit();
        if (editingAtTap && draftOrigin!=null && caret>=0 && caret<word.length()
                && !protectedEditor() && sameEditor(ic)) {
            if (!draftOrigin.editInside(ic,word,caret)) editingAtTap=false;
        } else {
            editingAtTap=false;
            ic.setComposingText(word,1);
        }
    }

    /** Only the pending output owns this target. On explicit rejection the
     * original local keys can be returned without replaying a host edit. */
    private final class TapCommit {
        EditorRelocation route;
        final int generation=deleteViewGeneration, keyboard=languageEpoch;
        final DeletedDraft backup;

        TapCommit(EditorRelocation route) {
            this.route=route;
            backup=route.span.isEmpty() && !privateComposition ? new DeletedDraft() : null;
        }

        boolean apply(InputConnection ic,String word,Runnable accepted) {
            if (protectedEditor() || !sameEditor(ic)) return false;
            if (route.apply(ic,word,false,trail,accepted)) return true;
            if (backup!=null && inputViewStarted && generation==deleteViewGeneration && keyboard==languageEpoch
                    && !hasDraft() && outQ.isEmpty() && sameEditor(ic) && !protectedEditor() && route.unchanged(ic))
                backup.restore(ic);
            return false;
        }
    }

    private String mirroredDraft() {
        return extensionActive() ? extension.display() : "";
    }

    private int tapPolicy() {
        return CompositionExit.read(getSharedPreferences("settings",MODE_PRIVATE),CompositionExit.MOVE);
    }

    private void trackDraft() {
        if (!hasDraft() || !enWord.isEmpty()) { draftOrigin=null; editingAtTap=false; return; }
        if (draftOrigin!=null || !outQ.isEmpty() || protectedEditor() || movingDraft || !inputViewStarted) return;
        editingAtTap=false;
        String span=mirroredDraft();
        // The default Chinese policy just keeps the local buffer. It needs no
        // additional editor read on the first key or subsequent keystrokes.
        if (span.isEmpty() && tapPolicy()==CompositionExit.KEEP) return;
        InputConnection ic=getCurrentInputConnection();
        if (sameEditor(ic)) draftOrigin=EditorRelocation.Origin.read(ic,span);
    }

    private void finishDetachedSpan(InputConnection ic) {
        editingAtTap=false;
        try { ic.finishComposingText(); }
        catch (RuntimeException | AbstractMethodError unsupported) { }
        if (extensionActive()) extension.clear();
        resetEnglishWord();
    }

    private static boolean markSpan(InputConnection ic,int start,int end) {
        try { return ic.setComposingRegion(start,end); }
        catch (RuntimeException | AbstractMethodError unsupported) { return false; }
    }

    private void afterRelocation(InputConnection ic) {
        if (!sameEditor(ic) || !inputViewStarted) return;
        editing.reset();
        movedInField=true;
        resetNumber(); resetKeys();
        enPrev=enLastWord=lastHw=null;
        enAfterSpace=false;
        clearEnglishContext();
        cancelEditorPrediction();
        closeMore();
        if (extensionActive()) {
            boolean wasPrivate=extension.privateSpan;
            extension.boundary();
            extension.privateSpan=wasPrivate;
            if (extension.raw.isEmpty()) seedLanguage();
            queryLanguage(false);
            return;
        }
        if (!enWord.isEmpty()) { enSuggest(); return; }
        if (!toolCode.isEmpty() || isHand() && hasDraft()) return;
        if (!input.isEmpty()) {
            // A prefix already chosen by the user belongs to the moving
            // composition. Engine.setContext would discard its pending list.
            if (pendingLocal.isEmpty() && seedChinese()) setContextAsync(ic);
            if (isShape()) wubiRequery(ic); else update(ic);
            return;
        }
        ++querySeq;
        cands=new ArrayList<>(); candsFor="";
        simple=new ArrayList<>(); simpleHints=new ArrayList<>(); candKind=KIND_ENGINE;
        refresh("");
        if (!protectedEditor() && !hasSelection && outQ.isEmpty()) scheduleEditorPrediction(24);
    }

    /** Only a collapsed, external caret move is a tap. A composing-span
     * acknowledgement, text selection or a tap on the keyboard's own input
     * line must never submit the first suggestion. */
    private boolean repositionDraft(int oldStart,int oldEnd,int tap,int candStart,int candEnd) {
        if (!inputViewStarted || !configured || movingDraft || settling || flushing || hasSelection
                || oldStart<0 || oldEnd<0 || tap<0 || oldStart==tap && oldEnd==tap) return false;
        InputConnection ic=getCurrentInputConnection();
        if (!sameEditor(ic)) return false;
        if (!outQ.isEmpty()) {
            // A second tap while decoding changes only the destination. The
            // old insertion site stays bound to the original editor contents.
            Out head=outQ.peekFirst();
            if (head.relocation!=null && !protectedEditor()) {
                EditorRelocation old=head.relocation.route;
                EditorRelocation next=EditorRelocation.at(ic,old.origin,old.span,tap);
                if (next!=null) head.relocation.route=next;
            }
            return false;
        }
        if (!hasDraft() || !enWord.isEmpty()) return false;
        String span=mirroredDraft();
        EditorRelocation.Origin origin=draftOrigin;
        boolean inside=editingAtTap && origin!=null && !span.isEmpty();
        if (inside) {
            int caret=extension.caret;
            // Acknowledgement of our own inner caret. In particular, don't
            // expire a reversible backspace as if this were another tap.
            if (caret>=0 && tap==origin.start+caret && candStart==origin.start
                    && candEnd==origin.start+span.length()) return true;
        } else {
            if (!span.isEmpty() && candStart>=0 && candEnd==tap) {
                trackDraft();
                return false;
            }
            if (origin!=null && tap==origin.start+span.length()) return false;
        }
        int action=tapPolicy();
        boolean local=span.isEmpty();
        if (local && (origin==null || oldStart!=origin.start || oldStart!=oldEnd)) {
            if (android.os.SystemClock.uptimeMillis()-lastOwnEdit<200 && (expectedAdvance==UNKNOWN_ADVANCE
                    || expectedAdvance==tap-oldStart)) return false;
        }
        movingDraft=true;
        try {
            EditorRelocation move=protectedEditor() || local && action==CompositionExit.KEEP
                    ? null : EditorRelocation.at(ic,origin,span,tap);
            if (!local && move==null) {
                // An app may clear or replace its contents without moving
                // focus. Never replay an unverified word over its new text.
                finishDetachedSpan(ic);
            } else if (action==CompositionExit.KEEP) {
                if (!local) {
                    if (tap>=origin.start && tap<=move.end()) {
                        // Editing inside the visible word keeps the same span.
                        if (candStart==origin.start && candEnd==move.end()
                                || markSpan(ic,origin.start,move.end())) {
                            editingAtTap=tap!=move.end();
                            int caret=editingAtTap ? tap-origin.start : -1;
                            extension.caret=caret;
                            drawLanguage();
                            anotherEdit();
                            return true;
                        }
                        finishDetachedSpan(ic);
                    } else {
                        noteOwnEdit();
                        if (!move.apply(ic,"",true,trail,null)) finishDetachedSpan(ic);
                        else extension.caret=-1;
                    }
                }
            } else if (move!=null) {
                nextRelocation=new TapCommit(move);
                settleDraft(CompositionExit.MOVE);
            } else if (action==CompositionExit.DISCARD && pendingLocal.isEmpty()) {
                // Discarding a purely local buffer does not require reading a
                // private field or writing at an unknown editor position.
                settleDraft(CompositionExit.MOVE);
            }
            anotherEdit();
            draftOrigin=null;
            afterRelocation(ic);
            return true;
        } finally {
            nextRelocation=null;
            movingDraft=false;
            trackDraft();
        }
    }

    /** 光标移动、删字、进入已有文字的输入框后：按光标前文字出联想 */
    @Override
    public void onUpdateSelection(int oldSelStart, int oldSelEnd, int newSelStart, int newSelEnd, int candStart, int candEnd) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candStart, candEnd);
        if (inlineOffered && (newSelStart!=oldSelStart || newSelEnd!=oldSelEnd)) {
            // Also covers a provider sending an empty response before the editor
            // acknowledges the fill. Never let that value enter learned context.
            stopInline();
            if (fieldActive && newSelEnd>0 && candStart<0) {
                if (freshPaste!=null && freshPaste.verification) hidePaste(true);
                fieldPrivacy=true;
                assistBlocked=true;
                privacyChanged();
            }
        }
        if (!fieldActive) return;
        if (secureField) {
            hasSelection=newSelStart!=newSelEnd;
            return;
        }
        confirmDeletion(false);
        hasSelection = newSelStart != newSelEnd;
        EditorDeletion.Guard guard=deletedText!=null ? deletedText.guard : deletedDraft==null ? null : deletedDraft.guard;
        if (guard!=null && (hasSelection || newSelStart!=guard.position || newSelEnd!=guard.end)) {
            InputConnection ic=getCurrentInputConnection();
            if (!sameEditor(ic) || !recoveryAllowed() || !guard.matches(EditorDeletion.local(ic))) forgetDeleted();
        }
        previewStart=newSelStart; previewEnd=newSelEnd;
        if (fullHand!=null) fullHand.previewSelection(previewStart,previewEnd);
        assistAtStart=newSelStart==0 && newSelEnd==0;
        if (freshPaste!=null && freshPaste.verification && (hasSelection || newSelStart>0)) hidePaste(false);
        if (!enWord.isEmpty() && !movingDraft && !flushing && outQ.isEmpty()) {
            if (!hasSelection && enSpan.at(newSelStart,englishCaret())) return;
            // A delayed callback can name an earlier caret. Read the current
            // range before detaching or changing the insertion point.
            InputConnection ic=getCurrentInputConnection();
            int pos=sameEditor(ic) && !protectedEditor() ? enSpan.caret(ic,enWord) : -1;
            if (pos>=0) {
                hasSelection=false;
                if (pos!=englishCaret()) {
                    enCur=pos==enWord.length() ? -1 : pos;
                    movedInField=true;
                    anotherEdit();
                    refresh("");
                    prepareKeys();
                }
                return;
            }
            dropEnglishWord();
            movedInField=true;
            resetKeys();
        }
        if (repositionDraft(oldSelStart,oldSelEnd,newSelStart,candStart,candEnd)) return;
        boolean own = android.os.SystemClock.uptimeMillis() - lastOwnEdit < 200;
        // A user can move to another line before the edit timeout expires.
        // Only the expected advance can acknowledge our latest insertion.
        if (own && expectedAdvance!=UNKNOWN_ADVANCE && candStart<0 && input.isEmpty() && outQ.isEmpty()
                && enWord.isEmpty() && (!extensionActive() || extension.raw.isEmpty())
                && (newSelStart!=oldSelStart || newSelEnd!=oldSelEnd)) {
            own=expectedAdvance!=0 && !hasSelection && oldSelStart==oldSelEnd
                    && newSelStart-oldSelStart==expectedAdvance;
            expectedAdvance=0;
        }
        if (hasSelection || oldSelStart!=newSelStart && !own)
            editing.reset();
        if (candStart<0 && !hasDraft() && !trail.empty() && !privacyActive()
                && (hasSelection || oldSelStart!=newSelStart && (!own || newSelStart==0))) {
            InputConnection ic=getCurrentInputConnection();
            if (sameEditor(ic)) {
                EditorDeletion.Snapshot now=EditorDeletion.local(ic);
                trail.reconcile(now);
                movedInField=now!=null && (now.selected() || now.text.length()>now.to);
            }
        }
        if (extensionActive()) {
            if (hasSelection || oldSelStart!=newSelStart && !own
                    && (candStart<0 || newSelStart!=candEnd)) {
                extension.selectionId++;
                if (!extension.raw.isEmpty() || extension.conversions>0) {
                    InputConnection ic=getCurrentInputConnection();
                    if (ic!=null) ic.finishComposingText();
                    extension.clear();
                }
                extension.boundary(); resetNumber();
                drawLanguage();
                if (!hasSelection) {
                    if (newSelStart>0) seedLanguage();
                    queryLanguage(newSelStart==0);
                }
            }
            return;
        }
        if (hasSelection || (!own
                && input.isEmpty() && enWord.isEmpty() && oldSelStart != newSelStart)) {
            forgetEnglishPrediction(true);
            resetKeys();
            resetNumber();
            if (chinese && input.isEmpty() && candKind==KIND_ENGINE && !writing()) {
                // Retire any in-flight list before the debounced cursor read.
                ++querySeq;
                activePrediction=-1;
                cands=new ArrayList<>();
                candsFor="";
                // A selection has no unambiguous prefix. A new cursor location
                // will seed its own context after the editor settles.
                if (shared!=null) {
                    final Engine e=shared;
                    onEngine(new Runnable() { public void run() { e.setContext(""); } });
                }
                refresh("");
            }
            if (shortcutAt >= 0 && (!hasSelection || !input.isEmpty())) refresh("");
        }
        if (newSelStart > 0 || newSelEnd > 0) emptyTools = false;
        if (hasSelection) {
            cancelEditorPrediction();
            return;
        }
        if (own && !wantPredRefresh) return;   // 自己刚上屏引起的变化：联想已经在出了
        wantPredRefresh = false;
        // One settled caret move only needs a frame to coalesce updates.
        // Preserve the longer debounce during a drag, composition or deletion.
        boolean single=!own && !editorPredictionQueued && oldSelStart!=newSelStart
                && candStart<0 && input.isEmpty() && enWord.isEmpty() && outQ.isEmpty();
        scheduleEditorPrediction(single ? 24 : 80);
    }

    private void predictFromEditor() {
        if (!toolCode.isEmpty() || writing()) return;
        if (extensionActive()) {
            if (extension.raw.isEmpty() && !emptyTools && !hasSelection) queryLanguage(false);
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (!fieldActive || emptyTools || hasSelection || ic == null || privacyActive() || !input.isEmpty() || !enWord.isEmpty() || !outQ.isEmpty() || view == null) return;
        if (candKind == KIND_HAND_DONE || (candKind == KIND_HAND && !simple.isEmpty())) return;
        if (!chinese) {
            EnglishEngine g = en;
            simple = new ArrayList<>(); simpleHints = new ArrayList<>(); candKind = KIND_ENGINE;
            if (g != null && optEnPredict && textKeys && (editorSeed || enPrev!=null)) {
                CharSequence b=ic.getTextBeforeCursor(editorSeed ? WordContext.ENGLISH_CHARACTERS : 1,0);
                if (b!=null && b.length()>0 && b.charAt(b.length()-1)==' ') {
                    String ctx=editorSeed ? WordContext.english(b.toString()) : enPrev;
                    for (String w : g.predict(ctx,10,PredictionUpdates.readyInterests().forLanguage("en"))) simple.add(enNextCase(w));
                    enFirstKeys=g.keyMass(ctx,"");
                }
                if (!simple.isEmpty()) candKind = KIND_EN_PRED;
            }
            refresh("");
            return;
        }
        final Engine e = shared;
        if (e == null || !textKeys) return;
        if (!seedChinese()) { showPredictions(); return; }
        CharSequence b = ic.getTextBeforeCursor(Engine.CONTEXT_CHARS, 0);
        final String ctx = b==null ? "" : b.toString();
        onEngine(new Runnable() { public void run() { e.setContext(ctx); } });
        showPredictions();
    }

    // ================= 编辑输入串 =================

    private void insertAtCursor(String t) {
        int c = Math.max(0, Math.min(cur, input.length()));
        input = input.substring(0, c) + t + input.substring(c);
        cur = c + t.length();
    }

    private static int caret(int current,int length,int steps) {
        int at=current<0 ? length : Math.min(current,length);
        return Math.max(0,Math.min(length,at+steps));
    }

    /** Move in a draft first. Leaving the composition untouched also keeps its
     * candidate receipt, history consent and queued conversion in the same order. */
    @Override public void onCursorMove(int delta) {
        anotherEdit();
        final InputConnection ic=getCurrentInputConnection();
        if (delta==0 || ic==null || !configured || !fieldActive) return;
        final int steps=Math.max(-32,Math.min(32,delta));
        if (inlineEditor!=null) stopInline();
        if (!secureField) {
            if (!toolCode.isEmpty()) {
                toolCaret=Math.max(1,caret(toolCaret,toolCode.length(),steps));
                drawTool();
                return;
            }
            if (extensionActive() && !extension.raw.isEmpty()) {
                extension.moveCaret(caret(extension.caret,extension.display().length(),steps));
                drawLanguage();
                return;
            }
            if (!chinese && !enWord.isEmpty()) {
                moveEnglish(ic,caret(enCur,enWord.length(),steps));
                return;
            }
            if (chinese && !input.isEmpty()) {
                if (codes()!=null) cur=CodeKeys.step(input,cur,steps);
                else cur=caret(cur,input.length(),steps);
                refresh("");
                return;
            }
        }
        // A space swipe just after pressing a candidate must follow the commit,
        // even if the decoder has not delivered the first word yet.
        final int field=session;
        final boolean privateMove=secureField || privacyActive();
        if (!privateMove) movedInField=true;
        cancelEditorPrediction();
        ++querySeq;
        resetNumber();
        resetKeys();
        enAfterSpace=false;
        enPrev=null;
        enLastWord=null;
        if (extensionActive()) extension.boundary();
        if (!secureField && !isHand()) {
            cands=new ArrayList<>();
            simple=new ArrayList<>();
            if (candKind==KIND_EN_PRED) candKind=KIND_ENGINE;
            refresh("");
        }
        emitAction(new Runnable() { public void run() {
            if (field!=session || ic!=getCurrentInputConnection() || !fieldActive) return;
            editing.reset();
            noteOwnEdit();
            if (privateMove || privacyActive() || !EditorActions.move(ic,steps)) {
                int key=steps<0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT;
                for (int i=0;i<Math.abs(steps) && ic==getCurrentInputConnection();i++) sendDownUpKeyEvents(key);
            }
            enLastWord=null;
            if (!privateMove && !privacyActive()) {
                clearEnglishContext();
                if (chinese && !editorSeed && input.isEmpty() && !extensionActive()) setContextAsync(ic);
                if (extensionActive() && extension.raw.isEmpty()) {
                    extension.boundary();
                    seedLanguage();
                }
                scheduleEditorPrediction(85);
            }
        } });
    }

    /** Direct taps and the beginning of a text drag use visible boundaries.
     * Automatic pinyin separators are not additional letters. */
    @Override
    public void onComposeTap(int index) {
        anotherEdit();
        if (!fieldActive || getCurrentInputConnection()==null || secureField) return;
        if (!toolCode.isEmpty()) {
            toolCaret=Math.max(1,Math.min(index,toolCode.length()));
            drawTool();
            return;
        }
        if (extensionActive()) {
            if (!extension.raw.isEmpty()) {
                extension.moveCaret(Math.max(0,Math.min(extension.display().length(),index)));
                drawLanguage();
            }
            return;
        }
        if (!chinese) {
            if (enWord.isEmpty()) return;
            moveEnglish(getCurrentInputConnection(),Math.max(0,Math.min(index,enWord.length())));
            return;
        }
        if (input.isEmpty() || isHand()) return;
        int i=index-pendingLocal.length();
        CodeKeys codes=codes();
        if (codes!=null) i=codes.input(input,Math.max(0,i));
        else if (cur<0 && !pinyin.text().isEmpty()) i=TextEditing.rawIndex(pinyin.text(),input,i,isT9());
        cur=Math.max(0,Math.min(i,input.length()));
        refresh("");
    }

    // ================= 有序上屏 =================
    // 空格、标点、切换语言会"冻结"当前输入串：主线程立即开始下一段，冻结的这段在引擎线程上按顺序算出首选。
    // 所有上屏都经过 outQ，后面的标点、按键动作不会越过还没算完的前一段。

    private static final class Out {
        String text, replacing;
        Runnable action, accepted;
        TapCommit relocation;
        boolean ready;
    }
    private final java.util.ArrayDeque<Out> outQ = new java.util.ArrayDeque<>();

    private void enqueue(Out o) {
        o.relocation=nextRelocation;
        nextRelocation=null;
        outQ.add(o);
    }

    private void emit(String text) { emitAccepted(text, null); }
    private void emitAccepted(String text, Runnable accepted) {
        emitTyped(text,null,accepted);
    }

    private boolean pairEnabled() {
        return fieldActive && !secureField && !hasSelection && textKeys && !privacyActive()
                && getSharedPreferences("settings",MODE_PRIVATE).getBoolean(TextEditing.PAIRS,true);
    }

    // null marks a literal commit (including paste). An empty string is a
    // punctuation key at the caret. A non-empty string replaces composition.
    private void emitTyped(String text, String replacing, Runnable accepted) {
        Out o = new Out();
        o.text = text;
        if (replacing!=null && TextEditing.punctuation(text) && pairEnabled()) o.replacing=replacing;
        o.accepted = accepted;
        o.ready = true;
        enqueue(o);
        flushOut();
    }

    private boolean write(InputConnection ic, String text, String replacing) {
        if (replacing!=null && TextEditing.punctuation(text) && pairEnabled())
            return editing.type(ic,text,replacing);
        return ic.commitText(text,1);
    }
    private void emitAction(Runnable r) { Out o = new Out(); o.action = r; o.ready = true; outQ.add(o); flushOut(); }

    private boolean writeTracked(InputConnection ic,String text,String replacing) {
        noteOwnEdit();
        // An explicit selection may be overwritten instead of
        // backspaced. Check both sides before touching its receipts.
        EditorDeletion.Snapshot before=(hasSelection || movedInField) && !trail.empty()
                && !secureField && !privacyActive() ? EditorDeletion.local(ic) : null;
        boolean ok = write(ic,text,replacing);
        if (ok && before!=null && sameEditor(ic)) {
            EditorDeletion.Snapshot after=EditorDeletion.read(ic,text.length()+64);
            trail.replace(before,after,text);
            movedInField=after!=null && after.text.length()>after.to;
        }
        if (ok) hasSelection=false;
        return ok;
    }

    private boolean flushing = false;
    private void flushOut() {
        if (flushing) return;
        flushing = true;
        try {
            InputConnection ic = getCurrentInputConnection();
            // A deferred conversion may finish between onStartInput and
            // onStartInputView, before the next session number is assigned.
            if (!sameEditor(ic)) { outQ.clear(); return; }
            while (!outQ.isEmpty() && outQ.peekFirst().ready) {
                Out o = outQ.pollFirst();
                if (ic!=getCurrentInputConnection() || !sameEditor(ic)) { outQ.clear(); return; }
                if (o.relocation!=null) {
                    if (o.text!=null && !protectedEditor()) {
                        noteOwnEdit();
                        o.relocation.apply(ic,o.text,o.accepted);
                        if (!settling && sameEditor(ic)) afterRelocation(ic);
                    }
                } else if (o.text != null && !o.text.isEmpty()) {
                    boolean ok = writeTracked(ic,o.text,o.replacing);
                    if (ok && seedChinese() && !extensionActive() && input.isEmpty() && o.replacing==null)
                        expectedAdvance=o.text.length();
                    if (ok && o.accepted != null) o.accepted.run();
                    else if (!ok) {
                        if (!chinese) forgetEnglishPrediction(true);
                        setContextAsync(ic);
                        refreshContext.run();
                    }
                }
                if (o.action != null) o.action.run();
            }
            if (ic!=null && outQ.isEmpty() && extensionActive() && !extension.raw.isEmpty())
                ic.setComposingText(extension.display(),1);
            if (outQ.isEmpty() && !settling) trackDraft();
        } finally {
            flushing = false;
            applyUpdateIfReady(false);
        }
    }

    private boolean editorEmpty(InputConnection ic) {
        if (protectedEditor() || hasSelection || !fieldActive) return false;
        // 光标在开头、选中整段和编辑器不提供上下文时，保留原生删除行为。
        CharSequence before = ic.getTextBeforeCursor(1, 0);
        if (before == null || before.length() != 0) return false;
        CharSequence after = ic.getTextAfterCursor(1, 0);
        if (after == null || after.length() != 0) return false;
        CharSequence selection = ic.getSelectedText(0);
        return selection == null || selection.length() == 0;
    }

    private void sendDel() {
        // 由系统补齐软键盘标记和按下、抬起事件，交给宿主自行处理选区和富文本。
        sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL);
    }

    private void editorEnter() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        if (chinese && !editorSeed) setContextAsync(ic);
        EditorInfo ei = getCurrentInputEditorInfo();
        int action = ei == null ? EditorInfo.IME_ACTION_NONE : ei.imeOptions & EditorInfo.IME_MASK_ACTION;
        if (ei != null && (ei.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0
                && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            ic.performEditorAction(action);
        } else {
            ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
            ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER));
        }
    }

    /** 上屏当前输入串的首选，然后执行 then（同样排在这段之后）。predict：上屏后显示联想 */
    private void freezeCommit(final Runnable then, final boolean predict) {
        if (input.isEmpty()) { if (then != null) then.run(); return; }
        if (outQ.isEmpty() && (view==null || !view.holding())
                && input.equals(candsFor) && !cands.isEmpty() && !cands.get(0).prediction
                && shared != null && shared.current(cands.get(0))) {
            String rem = input.substring(Math.min(cands.get(0).consumed, input.length())).replaceAll("^'+", "");
            if (rem.isEmpty()) {   // 结果已跟上且首选覆盖整串：直接上屏
                onCandidate(0);
                if (!predict) { cands = new ArrayList<>(); refresh(""); }
                if (then != null) then.run();
                return;
            }
        }
        final String keyboard=mode, raw=input;
        final String in = CodeKeys.query(keyboard,raw), pre = pendingLocal;
        final HabitReceipt habit = continueHabit();
        final int epoch = learningEpoch;
        final boolean learn = allowLearning(), t9 = isT9();
        privateComposition = false;
        final int sess = session, scope=languageEpoch;
        final Out o = new Out();
        enqueue(o);
        // 这段到此为止：主线程立即清空，后面的按键属于下一段
        input = ""; clearPicks(); candsFor = ""; afterQuery = null; suggestedPinyin = ""; cur = -1;
        cands = new ArrayList<>();
        ++querySeq;
        if (view != null) view.setT9Syllables(null);
        refresh("");
        worker.execute(new Runnable() {
            public void run() {
                if (sess != session) return;
                final Engine e = shared;
                StringBuilder out = new StringBuilder(pre);
                String rem = in;
                Engine.SelectResult selected = null;
                if (e != null) e.t9 = t9;
                for (int guard = 0; e != null && !rem.isEmpty() && guard < 32; guard++) {
                    List<Engine.Candidate> r = e.query(rem, true);
                    if (r.isEmpty() || r.get(0).consumed == 0) { e.cancelPending(); break; }
                    Engine.Candidate c = r.get(0);
                    habit.include(e, rem, c, 0);
                    Engine.SelectResult sr = e.selectDeferred(rem, c, learn && epoch == learningEpoch);
                    if (sr.commit != null) selected = sr;
                    out.append(c.text);
                    rem = sr.commit != null ? "" : sr.remaining;
                }
                if (!rem.isEmpty()) {
                    // Dictionary readings can be shared by distinct zhuyin
                    // keys. Recover the unconverted suffix from the original.
                    out.append(CodeKeys.literal(keyboard,raw.substring(in.length()-rem.length())));
                    if (e != null) e.cancelPending();
                }
                final Engine.SelectResult receipt = selected;
                final String text = out.toString();
                main.post(new Runnable() {
                    public void run() {
                        if (sess != session) return;   // 已换了输入框：丢弃
                        o.text = text;
                        o.ready = true;
                        o.accepted = new Runnable() { public void run() {
                            if (receipt == null || !learn || epoch != learningEpoch || !learnOk) return;
                            final LearnedEdit edit=new LearnedEdit(text,text,e);
                            if (!edit.confirmed) return;
                            edit.accept(habit);
                            dirty=true;
                            boolean current=scope==languageEpoch;
                            onEngine(new Runnable() { public void run() {
                                if (epoch==learningEpoch) {
                                    e.acknowledge(receipt,current);
                                    edit.learned=receipt.learned;
                                }
                            } });
                        } };
                        flushOut();
                        if (scope==languageEpoch && predict && input.isEmpty() && outQ.isEmpty() && candKind == KIND_ENGINE && chinese) showPredictions();
                    }
                });
            }
        });
        if (then != null) then.run();
    }

    private void showPredictions() {
        if (!toolCode.isEmpty() || writing()) return;
        if (extensionActive()) { if (!emptyTools) queryLanguage(false); return; }
        cancelEditorPrediction();
        final Engine e = shared;
        pinyin.clear();
        suggestedPinyin = "";
        candKind = KIND_ENGINE;
        if (view != null) view.setT9Syllables(null);
        final int seq = ++querySeq;
        cands = new ArrayList<>();
        candsFor = "";
        boolean willQuery = e != null && fieldActive && !emptyTools && !hasSelection && chinese && !privacyActive();
        activePrediction = willQuery ? seq : -1;
        final boolean nine=isT9();
        refresh("");
        if (!willQuery) return;
        worker.execute(new Runnable() {
            public void run() {
                if (seq != querySeq) return;
                e.t9=nine;
                final List<Engine.Candidate> p = e.predictNext(12);
                main.post(new Runnable() {
                    public void run() {
                        if (seq != querySeq) return;
                        activePrediction = -1;
                        if (!fieldActive || privacyActive() || !chinese || !input.isEmpty() || hasSelection || emptyTools) {
                            finishIdleHold();
                            return;
                        }
                        if (!p.isEmpty() && !e.current(p.get(0))) { showPredictions(); return; }
                        cands = p;
                        refresh(p.isEmpty() ? "" : "联想");
                        if (p.isEmpty()) finishIdleHold();
                    }
                });
            }
        });
    }

    private void refresh(String status) {
        simpleSymbol=null;
        prepareKeys();
        shortcutAt = -1;
        if (!toolCode.isEmpty()) { drawTool(); return; }
        if (extensionActive()) { drawLanguage(); return; }
        boolean phonetic = !input.isEmpty() && cur < 0 && chinese && !secureField
                && candKind == KIND_ENGINE && !isShape() && !isHand() && shared != null;
        final CodeKeys codes=codes();
        if (codes!=null) phonetic=false;
        if (!phonetic) pinyin.clear();
        if (view == null) return;
        view.setCodeOpen(codes==null ? "" : codes.openAt(input,cur));
        if (!isHand() || secureField || simple.isEmpty()) handGrid = null;
        else if (candKind == KIND_HAND) handGrid = simple;
        else if (candKind != KIND_HAND_DONE || handAlt <= 0) handGrid = null;
        if (candKind != KIND_ENGINE) {
            boolean enComp = candKind == KIND_EN && !enWord.isEmpty();
            boolean shape=canExpandShape();
            if (!enComp && handGrid == null && !shape) closeMore();
            EmojiSuggestions pool = new EmojiSuggestions();
            if (candKind == KIND_WUBI && !input.isEmpty() && !simple.isEmpty() && suggestEmoji())
                pool.simple(simple.get(0));
            else if (candKind == KIND_HAND_DONE) emojiForContext(pool);
            List<String> shownList=simple, hintsList=simpleHints;
            if ((candKind==KIND_WUBI || candKind==KIND_HAND || candKind==KIND_HAND_DONE && handAlt>0)
                    && !simple.isEmpty() && !privacyActive() && !secureField
                    && getSharedPreferences("settings",MODE_PRIVATE).getBoolean("symbol_cand",true)) {
                String symbol=SymbolNames.find("zh",simple.get(0));
                if (symbol!=null && !simple.contains(symbol)) {
                    simpleSymbol=symbol;
                    shownList=new ArrayList<>(simple);
                    shownList.add(1,symbol);
                    if (simpleHints!=null && !simpleHints.isEmpty()) {
                        hintsList=new ArrayList<>(simpleHints);
                        hintsList.add(1,"");
                    }
                    pool.reserveSymbol(symbol,1);
                }
            }
            shownList=withEmoji(shownList,pool,candKind==KIND_HAND_DONE ? 1 : 2);
            if (emojiAt>=0 && hintsList!=null && !hintsList.isEmpty()) {
                hintsList=new ArrayList<>(hintsList);
                padForEmoji(hintsList);
            }
            if (handGrid != null) view.setHandCandidates(shownList, hintsList);
            else view.setState(isStroke() ? StrokeTable.faces(input) : isShape() ? input : enComp ? enWord : "", shownList, hintsList,
                    shownList.isEmpty() && awaitingCandidates());
            view.setComposeCursor(enComp ? enCur : isShape() && !input.isEmpty() ? cur : -1);
            view.setHighlightFirst(candKind != KIND_EN_PRED && candKind != KIND_EN);
            view.setPrivacy(privacyActive());
            if (shape && view.isMore()) view.showShapeMore();
            if (enComp && view.isMore() && enResult!=null) showLanguageMore(enResult);
            return;
        }
        // 旧行里的英文、补全和表情占位也要一起保留，避免每个按键都经历“先删再插”。
        boolean typing = !input.isEmpty() && shared != null && !input.equals(candsFor);
        if (typing && !privacyActive() && !view.isMore()) {
            String shown = codes!=null ? codes.show(input) : phonetic ? pinyin.show(input, null, isT9()) : input;
            view.setState(pendingLocal + shown, java.util.Collections.<String>emptyList(), null, true);
            view.setComposeCursor(cur >= 0 ? pendingLocal.length() + (codes!=null ? codes.shown(input,cur) : cur) : -1);
            view.setPrivacy(false);
            return;
        }
        ArrayList<String> labels = candidateLabels(cands, candsFor);
        computeZhEn();
        labels = new ArrayList<>(withZhEn(labels));
        EmojiSuggestions pool = new EmojiSuggestions();
        int at = 2;
        if (suggestEmoji()) {
            if (!cands.isEmpty() && cands.get(0).prediction) emojiForContext(pool);
            else if (pendingLocal.isEmpty() && input.equals(candsFor)) {
                Engine engine = shared;
                String typed = CodeKeys.query(mode,input);
                boolean single = !isT9() && engine != null && engine.isFullPinyin(typed)
                        && engine.segmentRaw(typed).indexOf('\'') < 0;
                pool.typed(cands, typed, single);
                if (!pool.empty()) {
                    for (int i = 0; i < cands.size(); i++) {
                        Engine.Candidate c = cands.get(i);
                        if (c.isSymbol()) pool.reserveSymbol(c.text,
                                i + (zhEnAt >= 0 && zhEnAt <= i ? zhEnCands.size() : 0));
                    }
                    at = emojiPosition(pool);
                }
            }
        }
        // Keep a confident completion or third long-context word visible.
        // Leave emoji order and the candidate-to-tap mapping intact.
        if (cands.size()>=3 && cands.get(2).reserveThird) at=Math.max(3,at);
        labels = new ArrayList<>(withEmoji(labels, pool, at));
        String shown = codes!=null ? codes.show(input) : phonetic ? pinyin.show(input, input.equals(candsFor) ? suggestedPinyin : null, isT9()) : input;
        String comp = input.isEmpty() ? "" : pendingLocal + shown;
        if (shared == null && !input.isEmpty()) comp = (codes!=null ? codes.show(input) : input) + I18n.t("   正在加载词库…");
        ArrayList<String> badges = new ArrayList<>();
        for (Engine.Candidate item : cands) badges.add(item.completion ? I18n.t("补") : "");
        if (zhEnAt >= 0) for (int i = 0; i < zhEnCands.size(); ++i) badges.add(zhEnAt, "");
        padForEmoji(badges);
        addShortcuts(labels,badges);
        view.setState(comp, labels, badges, labels.isEmpty() && comp.isEmpty() && awaitingCandidates());
        if (view.isMore()) refreshMore(false);
        view.setComposeCursor(cur >= 0 && !input.isEmpty() ? pendingLocal.length() + (codes!=null ? codes.shown(input,cur) : cur) : -1);
        view.setHighlightFirst(!cands.isEmpty() && !cands.get(0).prediction);
        view.setPrivacy(privacyActive());
    }

    private boolean privacyActive() {
        return fieldPrivacy || getSharedPreferences("settings", MODE_PRIVATE).getBoolean("privacy", false);
    }

    private void resetKeys() {
        enFirstKeys=null;
        directKeys="";
        keyEpoch++;
        keyState.clear();
    }

    private int keyMode() {
        if (!fieldActive || !textKeys || !(chinese ? optTouch : optEnTouch) || secureField || !toolCode.isEmpty() || privacyActive()
                || hasSelection || privateComposition) return 0;
        if (!chinese) return KeyPredictor.ENGLISH;
        if (isWubi()) return KeyPredictor.WUBI;
        return isT9() ? KeyPredictor.T9 : mode.equals("qwerty") ? KeyPredictor.PINYIN : 0;
    }

    private boolean personalizedKeys() {
        if (!chinese) return optEnTouch && optEnKeyLearning && textKeys && !secureField && allowLearning();
        return optTouch && textKeys && habitRecord() && getSharedPreferences("settings", MODE_PRIVATE)
                .getBoolean("instant_learning", true);
    }

    public boolean learnOffset() { return keyMode() != 0 && personalizedKeys(); }

    private String keyPrefix() {
        if (!chinese && !optEnDict) return directKeys;
        String s = chinese ? input : enWord;
        int pos = chinese ? cur : enCur;
        int end = pos < 0 ? s.length() : Math.min(pos, s.length());
        return s.substring(Math.max(0, end-KeyPredictor.WINDOW), end);
    }

    private void prepareKeys() {
        int layout = keyMode();
        if (layout == 0) { keyState.clear(); return; }
        KeyPredictor downloaded=englishKeys;
        KeyPredictor keys=layout==KeyPredictor.ENGLISH && downloaded!=null ? downloaded : keyPredictor;
        keyState.prepare(keys, layout, keyPrefix(), personalizedKeys() ? habits : null, optEnDict ? en : null, wubi);
    }

    @Override
    public float[] keyPrior() {
        if (extensionActive()) return !extension.loading && extension.enabled("touch_prior") && textKeys
                && !hasSelection && !privacyActive() && !extension.privateSpan
                && (extension.caret<0 || extension.caret==extension.display().length())
                ? extension.result.prior : null;
        int layout = keyMode();
        if (layout == 0) return null;
        String prefix = keyPrefix();
        float[] prior = keyState.current(layout, prefix);
        if (prior!=null && layout!=KeyPredictor.WUBI) {
            // Use the same candidate snapshot as the visible keyboard. Never
            // use stale context while typing, moving the caret or switching fields.
            float[] mass=null;
            if (chinese && shared!=null && cur<0 && candKind==KIND_ENGINE && input.equals(candsFor)
                    && !cands.isEmpty() && input.length()==prefix.length())
                mass=shared.keyMass(cands.get(0),layout==KeyPredictor.T9);
            if (!chinese && enCur<0 && optEnPredict && optEnDict && !enPrivateSpan && enWord.length()==prefix.length()) {
                if (candKind==KIND_EN_PRED && enWord.isEmpty()) mass=enFirstKeys;
                else if (candKind==KIND_EN && enResult!=null) mass=enResult.prior;
            }
            return KeyPredictor.withWords(prior,mass,layout,prefix.length());
        }
        if (layout == KeyPredictor.T9 || layout == KeyPredictor.WUBI) return prior;
        // 开始加载、推理尚未完成或模型不可用时，沿用轻量前缀统计。
        Engine e = shared;
        if (!chinese) { EnglishEngine g = optEnDict ? en : null; return g == null ? null : g.nextLetterPrior(prefix); }
        return e == null ? null : e.nextLetterPrior(prefix);
    }

    // ================= 顶栏工具 / 剪贴板 =================

    // —— 展开选词表：按拼音分组的完整候选（"全部" + 开头 k 个音节恰好匹配的词） ——
    // 同一段输入的初排、重排和分组共用一页。切换输入、收起或换编辑框即失效，
    // 即使两次输入文字和分组标签都相同，旧任务也不能覆盖新一页。
    private volatile MorePage morePage;

    // A correction and a literal first character may have identical text
    // (qianga → 强 or 强 + a). Mixed input can also have two valid cuts.
    // The candidate and its tap index remain unchanged.
    static ArrayList<String> candidateLabels(List<Engine.Candidate> row, String raw) {
        ArrayList<String> labels = new ArrayList<>(row.size());
        java.util.HashSet<String> repairs = null;
        for (Engine.Candidate c : row) {
            labels.add(c.alternateCut && c.consumed > 0 && c.consumed < raw.length()
                    ? c.text + " · " + raw.substring(0, c.consumed) : c.text);
            if (c.corrected && c.consumed == raw.length() && c.text.length() == 1) {
                if (repairs == null) repairs = new java.util.HashSet<>();
                repairs.add(c.text);
            }
        }
        if (repairs != null) for (int i = 0; i < row.size(); i++) {
            Engine.Candidate c = row.get(i);
            if (c.corrected || c.consumed <= 0 || c.consumed >= raw.length() || !repairs.contains(c.text)) continue;
            int end = raw.charAt(c.consumed - 1) == '\'' ? c.consumed - 1 : c.consumed;
            labels.set(i, c.text + " · " + raw.substring(0, end));
        }
        return labels;
    }

    private final class MorePage {
        final int seq = querySeq, field = session;
        final KeyboardView host = view;
        final String raw = input, asked = CodeKeys.query(mode,input);
        final boolean nine = isT9();
        final ArrayList<Engine.Group> groups = new ArrayList<>();
        final ArrayList<String> labels = new ArrayList<>();
        final ArrayList<List<String>> items = new ArrayList<>();
        int selected, emojiGroup = -1;
        List<Engine.Candidate> requested;

        MorePage() {
            append(new Engine.Group("全部", new ArrayList<Engine.Candidate>()));
        }

        boolean active() {
            return morePage == this && fieldActive && field == session && seq == querySeq
                    && host == view && host.isMore() && !secureField && candKind == KIND_ENGINE
                    && nine == isT9() && raw.equals(input);
        }

        List<String> texts(Engine.Group g) {
            return candidateLabels(g.items, raw);
        }

        void append(Engine.Group g) {
            groups.add(g);
            labels.add(g.label);
            items.add(texts(g));
        }

        void show(final Engine e, boolean reset) {
            boolean ready = raw.equals(candsFor);
            // 按下或开始浏览后固定网格顺序，避免神经重排把手指下的字换掉。
            if (ready && groups.get(0).items != cands && (reset || !host.browsingMore())) {
                Engine.Group all = new Engine.Group("全部", cands);
                groups.set(0, all);
                items.set(0, texts(all));
                // 与全部候选共用同一个查询快照。浏览中冻结分组和表情位置。
                if (emojiMore.size() > emojiCands.size() && suggestEmoji()) {
                    if (emojiGroup < 0) {
                        emojiGroup = groups.size();
                        append(new Engine.Group("表情", java.util.Collections.<Engine.Candidate>emptyList()));
                    }
                    items.set(emojiGroup, new ArrayList<>(emojiMore));
                } else if (emojiGroup >= 0) {
                    groups.remove(emojiGroup);
                    labels.remove(emojiGroup);
                    items.remove(emojiGroup);
                    emojiGroup = -1;
                }
            }
            host.showMore(labels, items, selected, reset, !ready);
            final List<Engine.Candidate> snapshot=groups.get(0).items;
            if (!ready || requested==snapshot || snapshot.isEmpty()) return;
            requested = snapshot;
            onEngine(new Runnable() { public void run() {
                if (morePage != MorePage.this || seq != querySeq) return;
                e.t9 = nine;
                final List<Engine.Group> extra = e.expandPrefixes(asked,snapshot);
                main.post(new Runnable() { public void run() {
                    if (!active() || shared != e || requested!=snapshot || groups.get(0).items!=snapshot) return;
                    for (Engine.Group group : extra)
                        if (group.items.isEmpty() || !e.current(group.items.get(0))) return;
                    if (selected!=0 && selected!=emojiGroup || host.browsingMore() && groups.size()>(emojiGroup<0?1:2)) return;
                    for (int i=groups.size()-1; i>=1; i--) if (i!=emojiGroup) {
                        groups.remove(i); labels.remove(i); items.remove(i);
                        if (i<emojiGroup) emojiGroup--;
                    }
                    for (Engine.Group group : extra) append(group);
                    host.showMore(labels, items, selected, false, false);
                } });
            } });
        }
    }

    private boolean canExpandShape() {
        return isShape() && candKind==KIND_WUBI && !simple.isEmpty() && !input.isEmpty()
                && fieldActive && !secureField && view!=null;
    }

    private void closeMore() {
        morePage = null;
        if (view != null && view.isMore()) view.hidePanel();
    }

    private void refreshMore(boolean opening) {
        Engine e = shared;
        if (e == null || view == null || !fieldActive || input.isEmpty() || candKind != KIND_ENGINE || secureField) {
            closeMore();
            return;
        }
        boolean reset = opening || morePage == null || !morePage.active();
        if (reset) morePage = new MorePage();
        morePage.show(e, reset);
    }

    private boolean sameEditor(InputConnection ic) {
        return fieldActive && ic!=null && ic==assistConnection && assistEditor!=null
                && assistEditor==getCurrentInputEditorInfo();
    }

    private boolean settling;
    private void settleHiddenKeyboard() {
        if (!rebuildingView && inputViewStarted && !secureField && configured)
            settleDraft(CompositionExit.HIDE);
    }

    /** Chinese is local, downloadable keyboards mirror a composition,
     * and English has already been inserted literally. */
    private boolean settleDraft(String event) {
        InputConnection ic=getCurrentInputConnection();
        if (settling || secureField || !sameEditor(ic)) return false;
        settling=true;
        try {
            int action=CompositionExit.read(getSharedPreferences("settings",MODE_PRIVATE),event);
            boolean first=action==CompositionExit.FIRST;
            main.removeCallbacks(hwTimeout);
            if (!toolCode.isEmpty()) {
                String text=CompositionExit.resolve(action,"",toolCode,toolValues.isEmpty()?null:toolValues.get(0));
                clearTool();
                if (!text.isEmpty()) emit(text);
            } else if (extensionActive() && !extension.raw.isEmpty()) {
                LanguageSession live=extension;
                if (first) {
                    String word=live.loading || live.result.words.isEmpty() ? live.display() : live.result.words.get(0);
                    languageCommit(word,false,false,false);
                } else {
                    String raw=live.raw;
                    live.clear();
                    endMirrored(ic,action,raw);
                }
            } else if (!chinese && !enWord.isEmpty()) {
                enFinish(ic,null,false);
            } else if (isHand()) {
                // Strokes have no literal keyboard representation. A finished
                // recognition (KIND_HAND_DONE) is already in the editor.
                if (first && candKind==KIND_HAND && !simple.isEmpty()) return commitSimple(ic,0,false);
                ++querySeq;
                if (view!=null) view.clearInk();
            } else if (!input.isEmpty() || !pendingLocal.isEmpty()) {
                if (first && !input.isEmpty()) {
                    if (!isShape()) { freezeCommit(null,false); return true; }
                    if (waitingWubi!=null || waitingStrokes) { finishBufferedShape(true,false); return true; }
                    if (candKind==KIND_WUBI && !simple.isEmpty()) return commitSimple(ic,0,false);
                }
                // A locked nine-key syllable is stored as letters. Recover
                // the keys the user pressed, never a suggested spelling.
                String raw=isT9() ? Engine.toT9(input.replace("'","")) : CodeKeys.coded(mode) || isStroke()
                        ? CodeKeys.literal(mode,input) : input;
                String text=CompositionExit.resolve(action,pendingLocal,raw,null);
                resetComposing();
                privateComposition=false;
                if (!text.isEmpty()) emit(text);
            }
            return true;
        } finally { settling=false; }
    }

    private void endMirrored(InputConnection ic,int action,String raw) {
        if (action==CompositionExit.RAW) emit(raw);
        else if (nextRelocation!=null) emit("");
        else if (outQ.isEmpty()) {
            if (!hasSelection) ic.setComposingText("",1);
            ic.finishComposingText();
        }
    }

    private void switchLegacyKeyboard() {
        if (!settleDraft(CompositionExit.SWITCH)) return;
        leaveLanguage();
        clearTool();
        languageBoundary();
        chinese=!chinese;
        ++querySeq;
        cands=new ArrayList<>();
        candsFor="";
        view.rememberSwitchKey();
        view.setChinese(chinese);
        applyFloating();
        simple=new ArrayList<>();
        candKind=KIND_ENGINE;
        if (!chinese) enMaybeCapitalize(getCurrentInputConnection());
        else if (LanguageProfile.get(mode)!=null) beginLanguage();
        else scheduleEditorPrediction(80);
        refresh(chinese ? "中文" : "English");
    }

    private void switchKeyboard(String target,boolean temporary) {
        anotherEdit();
        if (secureField || view==null) return;
        SharedPreferences p=getSharedPreferences("settings",MODE_PRIVATE);
        if (!InputChoices.enabled(p,target)) return;
        if (target.equals(chinese ? mode : "english")) {
            if (!temporary && InputChoices.managed(p)) InputChoices.activate(p,target);
            view.hidePanel();
            return;
        }
        if (!settleDraft(CompositionExit.SWITCH)) return;
        clearTool();
        resetKeys();
        InputConnection ic=getCurrentInputConnection();
        String origin=keyboardLanguage();
        leaveLanguage();
        if (!origin.equals(InputChoices.owner(target))) languageBoundary();
        ++querySeq;
        cands=new ArrayList<>();
        candsFor="";
        cancelEditorPrediction();
        if (temporary) view.rememberSwitchKey(); else view.clearSwitchKey();
        chinese=!"english".equals(target);
        if (chinese) mode=target;
        if (!temporary) {
            if (InputChoices.managed(p)) InputChoices.activate(p,target);
            else if (LanguageProfile.get(target)!=null) LanguagePacks.select(this,LanguageProfile.get(target));
            else if (chinese) p.edit().putString("mode",mode).putBoolean("start_english",false).apply();
        }
        if (chinese) ensureModeData();
        view.switchTo(target);
        view.hidePanel();
        applyFloating();
        emptyTools=false;
        simple=new ArrayList<>();
        candKind=KIND_ENGINE;
        if (!chinese) enMaybeCapitalize(ic);
        else if (LanguageProfile.get(mode)!=null) beginLanguage();
        refresh("");
    }

    @Override
    public void onTool(String tool) {
        if (tool.equals("paste_now") || tool.startsWith("more:") || tool.startsWith("quick:")) anotherEdit();
        if (!configured && !"settings".equals(tool) && !"hide".equals(tool)) return;
        if (inlineEditor!=null) stopInline();
        if (voiceTool(tool)) return;
        if (voice!=null && voice.active()) stopVoice();
        if (tool.equals("paste_now")) { pasteNow(); return; }
        if (tool.equals("paste_dismiss")) { hidePaste(true); return; }
        if (freshPaste!=null && freshPaste.verification) hidePaste(true);
        if (tool.equals("tools")) { clearTool(); resetKeys(); }
        if (canExpandShape()) {
            if (tool.equals("expand")) {
                if (view.isMore()) closeMore();
                else if (!view.holding()) view.showShapeMore();
                return;
            }
            if (tool.startsWith("more:0:")) {
                if (!view.isMore() || view.holding()) return;
                closeMore();
                onCandidate(Integer.parseInt(tool.substring(7)));
                return;
            }
        }
        if (tool.equals("languages") || tool.startsWith("languages:")) {
            if (!secureField) {
                view.hidePanel();
                Intent langs=new Intent(this,SettingsActivity.class).putExtra("tab",1);
                if (tool.startsWith("languages:") && LanguageProfile.validCode(tool.substring(10)))
                    langs.putExtra("language",tool.substring(10));
                langs.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                startActivity(langs);
            }
            return;
        }
        if (isHand() && inkRequest == querySeq && (tool.equals("expand") || tool.startsWith("more:"))) return;
        if (isHand() && handGrid != null && fieldActive && !secureField && view != null
                && (candKind == KIND_HAND || candKind == KIND_HAND_DONE && handAlt > 0)) {
            if (tool.equals("expand")) {
                if (view.isMore()) {
                    closeMore();
                    scheduleHandCommit();
                } else if (!view.holding()) {
                    main.removeCallbacks(hwTimeout);
                    view.showHandMore(handGrid, readings().hints(handGrid));
                }
                return;
            }
            if (tool.startsWith("more:0:")) {
                if (!view.isMore()) return;
                int index = Integer.parseInt(tool.substring(7));
                InputConnection editor = getCurrentInputConnection();
                if (editor == null || index < 0 || index >= handGrid.size()) return;
                String word = handGrid.get(index);
                closeMore();
                // This grid contains only the original recognition results.
                // Strip-only emoji and symbols must never shift its indices.
                if (candKind == KIND_HAND_DONE) replaceHw(editor, word, true);
                else if (!commitShape(editor, word, true, true)) scheduleHandCommit();
                return;
            }
        }
        if (!chinese && candKind==KIND_EN && fieldActive && !secureField && enResult!=null) {
            if (tool.equals("expand")) {
                if (view.isMore()) closeMore(); else showLanguageMore(enResult);
                return;
            }
            if (tool.startsWith("more:0:") || tool.startsWith("more:1:")) {
                if (!view.isMore()) return;
                List<String> options=tool.startsWith("more:1:") ? enResult.emojis : enResult.words;
                int index=Integer.parseInt(tool.substring(7));
                if (index>=0 && index<options.size()) enPick(getCurrentInputConnection(),options.get(index));
                return;
            }
        }
        if (extensionActive()) {
            if (tool.equals("expand")) {
                if (view.isMore()) closeMore(); else languageMore();
                return;
            }
            if (tool.startsWith("more:1:")) {
                int index=Integer.parseInt(tool.substring(7));
                if (view.isMore() && !extension.loading && !hasSelection && index>=0
                        && index<extension.result.emojis.size())
                    languageCommit(extension.result.emojis.get(index),true,false,true);
                return;
            }
            if (tool.startsWith("more:0:")) {
                if (view.isMore() && !extension.loading) pickLanguage(Integer.parseInt(tool.substring(7)));
                return;
            }
            if (tool.equals("tools")) {
                if (!extension.raw.isEmpty()) return;
                extension.clear();
            }
        }
        if (tool.equals("expand")) {
            if (view.isMore()) {
                closeMore();
                if (!input.equals(candsFor)) refresh("");
            } else refreshMore(true);
            return;
        }
        if (tool.startsWith("more:")) {
            MorePage page = morePage;
            if (page == null || !page.active()) return;
            String[] gi = tool.split(":");
            int g = Integer.parseInt(gi[1]), i = Integer.parseInt(gi[2]);
            if (g < 0 || g >= page.groups.size() || i < 0 || i >= page.items.get(g).size()) return;
            if (g == page.emojiGroup) {
                List<Engine.Candidate> source = page.groups.get(0).items;
                if (shared != null && !source.isEmpty() && shared.current(source.get(0)))
                    pickEmojiCandidate(getCurrentInputConnection(), page.items.get(g).get(i));
                return;
            }
            pickEngine(getCurrentInputConnection(), page.groups.get(g).items.get(i), page.raw);
            return;
        }
        if (tool.startsWith("moretab:")) {
            MorePage page = morePage;
            if (page == null || !page.active()) return;
            int tab = Integer.parseInt(tool.substring(8));
            if (tab >= 0 && tab < page.groups.size()) page.selected = tab;
            return;
        }
        if (tool.startsWith("quick:")) {
            List<String> q = QuickText.list(this);
            int qi = Integer.parseInt(tool.substring(6));
            InputConnection qic = getCurrentInputConnection();
            if (qic != null && qi >= 0 && qi < q.size()) { insertPlain(qic, q.get(qi)); view.hidePanel(); }
            return;
        }
        if (tool.startsWith("mode:")) {
            switchKeyboard(tool.substring(5),false);
            return;
        }
        switch (tool) {
            case "tools": {
                // 候选栏左侧"更多"：收起联想/改选候选，露出工具栏（表情、剪贴板、符号等）
                InputConnection tic = getCurrentInputConnection();
                if (tic != null && candKind == KIND_HAND && !simple.isEmpty() && !commitSimple(tic, 0, false)) return;
                if (!input.isEmpty() || (!chinese && !enWord.isEmpty())) break;
                emptyTools = true;
                ++querySeq;
                wantPredRefresh = false;
                candsFor = "";
                afterQuery = null;
                cancelEditorPrediction();
                main.removeCallbacks(hwTimeout);
                cands = new ArrayList<>();
                simple = new ArrayList<>();
                simpleHints = new ArrayList<>();
                candKind = KIND_ENGINE;
                if (view != null) {
                    view.clearInk();
                    closeMore();
                }
                refresh("");
                if (view != null) view.showToolsNow();   // 用户主动要工具栏：不延后
                break;
            }
            case "hide":
                settleHiddenKeyboard();
                requestHideSelf(0);
                break;
            case "float":
                if (view.useSplit()) {
                    setSplitPosition(!view.splitMovable());
                    break;
                }
                floatOverride = !floatActive();
                if (floatOverride && view.isFullHand()) floatOverride = null;   // 全屏手写不悬浮
                applyFloating();
                break;
            case "split":
                if (view!=null && view.canSplit() && !secureField) {
                    boolean enable=!view.useSplit();
                    view.hidePanel();
                    getSharedPreferences("settings",MODE_PRIVATE).edit()
                            .putBoolean(KeyboardSplit.ENABLED,enable).apply();
                    view.announceForAccessibility(enable ? I18n.t("键盘已分开") : I18n.t("键盘已合并"));
                }
                break;
            case "settings":
                Intent it = new Intent(this, SettingsActivity.class);
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(it);
                break;
            case "privacy": {
                SharedPreferences p = getSharedPreferences("settings", MODE_PRIVATE);
                boolean on = !p.getBoolean("privacy", false);
                p.edit().putBoolean("privacy", on).apply();
                break;
            }
            case "clipboard":
                if (view.isClipboard()) view.hidePanel();
                else if (privacyActive()) view.showClipboard(new ArrayList<String>());
                else { expireClips(); view.setClipOff(!clipEnabled()); view.showClipboard(clips); }
                break;
            case "symbols":
                if (view.isSymbols()) view.hidePanel(); else view.showSymbols();
                break;
            case "quick":
                if (view.isQuick()) view.hidePanel(); else view.showQuick(QuickText.list(this));
                break;
            case "quick_manage": {
                Intent qi = new Intent(this, SettingsActivity.class);
                qi.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                qi.putExtra("tab", 0);
                qi.putExtra("focus", "quick");
                view.hidePanel();
                startActivity(qi);
                break;
            }
            case "emoji":
                if (view.isEmoji()) view.hidePanel();
                else if (!secureField) {
                    syncExpressions();
                    view.showEmoji();
                }
                break;
            case "mode":
                if (view.isModes()) view.hidePanel(); else view.showModes();
                break;
            case "clip_enable":
                if (privacyActive()) return;
                getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("clip_record", true).apply();
                view.setClipOff(false);
                view.showClipboard(clips);
                break;
            case "clip_clear":
                pasteBoundary(privacyActive());
                clipBoundary(privacyActive());
                clips.clear();
                clipTimes.clear();
                saveClips();
                view.showClipboard(clips);
                break;
        }
    }

    @Override
    public void onClip(int index) {
        anotherEdit();
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || !fieldActive || privacyActive() || !clipEnabled() || index < 0 || index >= clips.size()) return;
        if (System.currentTimeMillis() - clipTimes.get(index) >= clipTtl()) {
            expireClips();
            view.showClipboard(clips);
            return;
        }
        String s = clips.get(index);
        if (freshPaste != null) hidePaste(true);
        insertPlain(ic, s);
        view.hidePanel();
    }

    private final ArrayList<String> clips = new ArrayList<>();
    private final ArrayList<Long> clipTimes = new ArrayList<>();   // 与 clips 对应的记录时间（毫秒）
    static final long CLIP_TTL_MS = 60 * 60 * 1000L;              // 默认 1 小时后过期
    /** 剪贴板过期时间（设置 clip_ttl，单位分钟，0 = 不过期） */
    private long clipTtl() {
        int m = getSharedPreferences("settings", MODE_PRIVATE).getInt("clip_ttl", 60);
        return m <= 0 ? Long.MAX_VALUE : m * 60000L;
    }
    /** 剪贴板容量（设置 clip_max，默认 30 条） */
    private int clipMax() {
        return Math.max(1, Math.min(500, getSharedPreferences("settings", MODE_PRIVATE).getInt("clip_max", 30)));
    }
    private ClipboardManager clipboard;
    private final ClipboardManager.OnPrimaryClipChangedListener clipListener = new ClipboardManager.OnPrimaryClipChangedListener() {
        public void onPrimaryClipChanged() { captureClip(false); }
    };

    private void privacyChanged() {
        resetDeletion();
        editing.reset();
        stopInline();
        syncPreview();
        pasteBoundary(privacyActive());
        clearTool();
        resetKeys();
        learningEpoch++;
        learnOk = !privacyActive();
        if (shared != null) applyPrefs(shared);
        else { EnglishEngine g0 = en; if (g0 != null) g0.privacy = !learnOk; }
        if (!fieldActive) return;
        ++querySeq;
        cancelEditorPrediction();
        enLastWord=null; enPrev = null;
        clearEnglishContext();
        editorSeed=false;
        cands = new ArrayList<>(); simple = new ArrayList<>(); candsFor = "";
        if (extensionActive()) {
            extension.boundary(); extension.forgetMemory();
            closeMore(); queryLanguage(false);
            if (extension.raw.isEmpty() && view!=null) view.showToolsNow();
            return;
        }
        if (!input.isEmpty()) privateComposition = true;
        if (!enWord.isEmpty()) enPrivateSpan=true;
        clearPicks();
        final EditorInfo field = getCurrentInputEditorInfo();
        onEngine(new Runnable() { public void run() { if (shared!=null) shared.resetSession(field == null ? "" : field.packageName); } });
        if (!input.isEmpty() && chinese && !isShape()) update(getCurrentInputConnection());
        else if (!chinese && !enWord.isEmpty()) enSuggest();
        else {
            if (!privacyActive()) refreshContext.run();
            refresh("");
            if (privacyActive() && view != null) view.showToolsNow();
        }
    }

    // A pack revision can remove the current layout without changing the
    // user's selection, or make a previously missing layout available again.
    private void updateChoices(SharedPreferences p,boolean selection) {
        String active=InputChoices.primary(p);
        boolean ready=!active.isEmpty();
        if (!selection && ready==configured
                && (!fieldActive || extension==null || InputChoices.enabled(p,mode))) return;
        if (selection) {
            saveIfDirty();
            PredictionUpdates.onUse(this);
        }
        boolean resume=!configured && ready && inputViewStarted;
        configured=ready;
        if (fullHand!=null) fullHand.configured(ready);
        if (!ready) {
            ensureResources();
            if (fieldActive && extensionActive() && !extension.raw.isEmpty()) {
                InputConnection ic=getCurrentInputConnection();
                if (ic!=null) ic.finishComposingText();
            }
            LanguagePacks.trim();
            fieldActive=false;
            ++querySeq;
            ++session;
            outQ.clear();
            stopInline();
            hidePaste(false);
            leaveLanguage();
            cancelEditorPrediction();
            return;
        }
        readOptions();
        if (optEnDict) directKeys="";
        if (fieldActive && !chinese && !secureField && !optEnDict && view!=null
                && (!enWord.isEmpty() || candKind==KIND_EN_PRED || candKind==KIND_EN)) {
            // Retire the old dictionary without autocorrecting or learning a
            // partially typed word, even if a previous conversion is queued.
            enSpan=null;
            enWord="";
            enCur=-1;
            enResult=null;
            enPrev=enLastWord=null;
            clearEnglishContext();
            enAfterSpace=enPrivateSpan=false;
            closeMore();
            enPredict(null);
        }
        if (resume) {
            EditorInfo info=getCurrentInputEditorInfo();
            if (info!=null) showEditor(info);
        } else if (fieldActive && !secureField && view!=null) {
            if (!InputChoices.enabled(p,chinese ? mode : "english")) switchKeyboard(active,false);
            else if (selection && extensionActive()) queryLanguage(true);
        }
        // switchKeyboard queues the old composition on the same worker. Retire
        // its dictionary only after that last conversion has been queued.
        ensureResources();
    }

    private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
        public void onSharedPreferenceChanged(SharedPreferences p, String key) {
            // SharedPreferences can notify the option keys before REVISION.
            // Let the revision handler finish a disappearing keyboard first.
            if (("neural".equals(key) || "en_predict".equals(key)
                    || "touch_prior".equals(key) || PredictionPrefs.key("en","touch_prior").equals(key))
                    && InputChoices.managed(p) && (!fieldActive || secureField || InputChoices.enabled(p,chinese ? mode : "english")))
                ensureResources();
            if (InputChoices.REVISION.equals(key)) updateChoices(p,true);
            else if (LanguagePacks.REVISION.equals(key)) {
                if (InputChoices.managed(p)) updateChoices(p,false);
                ensureResources(); // An English update can leave every option unchanged.
            }
            if (LanguagePacks.REVISION.equals(key) && fieldActive && view!=null && extension!=null
                    && LanguageProfile.get(mode)!=extension.profile) {
                LanguageProfile updated=LanguageProfile.get(mode);
                if (updated!=null) {
                    if (!updated.kind.equals(extension.profile.kind)) {
                        if (!extension.raw.isEmpty())
                            languageCommit(extension.display(),false,false,false);
                        view.reloadLayout();
                        beginLanguage();
                        return;
                    }
                    LanguageSession next=new LanguageSession(updated,p);
                    next.raw=extension.raw;
                    next.caret=extension.caret;
                    next.privateSpan=extension.privateSpan;
                    next.autoSpace=extension.autoSpace;
                    next.previous.addAll(extension.previous);
                    leaveLanguage();
                    extension=next;
                    view.reloadLayout();
                    queryLanguage(true);
                } else onTool("mode:"+LanguagePacks.mode(ShurufaIME.this));
            }
            if (extensionActive() && PredictionPrefs.affectsPack(p,extension.profile.code,key)) {
                extension.changed(key);
                queryLanguage(true);
            }
            if (PredictionPrefs.changed(p,"en","correction",key) || "en_autocorrect".equals(key)
                    || PredictionPrefs.changed(p,"en","emoji_cand",key) || PredictionPrefs.changed(p,"en","symbol_cand",key)
                    || PredictionPrefs.key("en","prefer_chat").equals(key)
                    || "en_predict".equals(key) || "en_autocap".equals(key)) {
                readOptions();
                if (en!=null) englishOptions(en,p);
                if (fieldActive && !chinese && !secureField && view!=null) {
                    if (!optEnPredict) forgetEnglishPrediction(false);
                    if (!enWord.isEmpty()) enSuggest();
                    else if ("en_predict".equals(key) || PredictionPrefs.key("en","prefer_chat").equals(key)) enPredict(enPrev);
                    else if ("en_autocap".equals(key)) {
                        if (optEnCap && textKeys) enMaybeCapitalize(getCurrentInputConnection());
                        else view.setShift(false);
                    }
                }
            }
            if (KeyboardSize.setting(key) && fullHand != null) fullHand.refreshSize();
            if ("privacy".equals(key)) privacyChanged();
            if (fieldActive && ExpressionHistory.cleared(keyboardLanguage(),key)) {
                syncExpressions();
                if (!secureField && !chinese && !enWord.isEmpty()) enSuggest();
                else if (chinese && !extensionActive()) refresh("");
            }
            if ("inline_autofill".equals(key)) stopInline();
            if ("privacy".equals(key) || "clip_verification".equals(key) || "clip_clear_epoch".equals(key))
                verificationBoundary();
            if ("clip_quick".equals(key) || "clip_clear_epoch".equals(key)) pasteBoundary(privacyActive());
            if ("typing_tools".equals(key)) {
                optTools = p.getBoolean(key,true);
                clearTool();
                if (fieldActive) { refresh(""); refreshContext.run(); }
            }
            boolean enKeys=PredictionPrefs.changed(p,"en","touch_prior",key)
                    || PredictionPrefs.changed(p,"en",PredictionPrefs.KEY_LEARNING,key)
                    || PredictionPrefs.key("en",PredictionPrefs.CLEAR).equals(key);
            boolean zhKeys="touch_prior".equals(key) || "instant_learning".equals(key)
                    || "habit_adapt".equals(key) || "habit_clear_epoch".equals(key);
            if (zhKeys || enKeys) {
                readOptions();
                if (chinese ? zhKeys && !extensionActive() : enKeys) {
                    resetKeys();
                    if (fieldActive) main.post(new Runnable() { public void run() { prepareKeys(); } });
                }
            }
            if ("float_alpha".equals(key) && fullHand != null) fullHand.applyAlpha();
            if ("float_preview".equals(key)) {
                syncPreview();
                if (fullHand!=null) updateFullscreenMode();
            }
            if (fullHand!=null && ("palette".equals(key) || "theme_mode".equals(key) || "ui_language".equals(key)))
                fullHand.previewTheme();
            if (DoublePinyin.SCHEME.equals(key) || DoublePinyin.HINT.equals(key)) {
                // A half-typed syllable of the old scheme has no meaning in the new one.
                if (DoublePinyin.SCHEME.equals(key) && chinese && mode.equals("double") && !input.isEmpty()) onKey("CLEAR");
                if (view!=null) view.reloadLayout();
            }
            if (key!=null && ("key_upper".equals(key) || key.startsWith("key_upper_")) && view!=null) view.reloadKeys();
            if ("show_hide_key".equals(key) && view != null) view.setShowHideKey(p.getBoolean(key, true));
            if ("zh_en_cand".equals(key)) {
                optZhEn = optEnDict && p.getBoolean(key, true);
                if (!optZhEn) { zhEnAt = -1; zhEnCands.clear(); zhEnFor = ""; }
                if (fieldActive && chinese && !secureField && candKind == KIND_ENGINE) refresh("");
            }
            if ("emoji_cand".equals(key)) {
                optEmojiCand = p.getBoolean(key, true);
                if (fieldActive && chinese && !extensionActive() && view != null && !secureField) {
                    if (!optEmojiCand && view.isMore()) closeMore();
                    refresh("");
                }
            }
            if ("habit_adapt".equals(key) || "habit_clear_epoch".equals(key)) {
                habitEpoch++;
                if ("habit_clear_epoch".equals(key)) {
                    habits = new InputHabits();
                    habitsDirty = false;
                    final File f = habitsFile(ShurufaIME.this);
                    worker.execute(new Runnable() { public void run() { f.delete(); } });
                }
                if (shared != null) applyPrefs(shared);
                if (fieldActive && chinese && candKind == KIND_ENGINE && !secureField && !input.isEmpty())
                    update(getCurrentInputConnection());
            }
            if ("theme_mode".equals(key) && view != null) view.reloadTheme();
            if ("ui_language".equals(key) && view!=null) { view.reloadTheme(); view.reloadKeys(); }
            if ("clip_max".equals(key) || "clip_ttl".equals(key)) expireClips();   // 设置页已确认，立即按新规则删除
            if ("float_on".equals(key) || "float_landscape".equals(key)) { floatOverride = null; applyFloating(); }
            if ((KeyboardSplit.ENABLED.equals(key) || KeyboardSplit.GAP.equals(key)
                    || KeyboardSplit.POSITION.equals(key) || KeyboardSplit.HEADER.equals(key)) && view!=null) {
                view.reloadSplit();
                applyFloating();
            }
            boolean learningChanged="record_chinese".equals(key) || "instant_learning".equals(key)
                    || ConversationWindow.PREF.equals(key);
            if (DeleteSwipe.preference(key)) {
                if (view!=null) view.cancelTouch();
                if (DeleteSwipe.ENABLED.equals(key) || DeleteSwipe.SWIPE_RIGHT.equals(key)) anotherEdit();
            }
            if (learningChanged) { learningEpoch++; resetDeletion(); }
            if (learningChanged || "predict_empty".equals(key) || "predict_start".equals(key)
                    || "predict_next".equals(key) || "predict_complete".equals(key)
                    || "predict_classics".equals(key) || "symbol_cand".equals(key) || "neural".equals(key) || "incomplete_rank".equals(key)
                    || "prefer_chat".equals(key) || "correction".equals(key)) {
                if (shared != null) applyPrefs(shared);
                if ("symbol_cand".equals(key) && fieldActive && chinese && !extensionActive()
                        && candKind != KIND_ENGINE && !secureField) refresh("");
                if (fieldActive && chinese && !extensionActive() && candKind == KIND_ENGINE && !secureField) {
                    if (input.isEmpty()) {
                        if ("predict_empty".equals(key)) predictFromEditor();
                        else refreshContext.run();
                    } else update(getCurrentInputConnection());
                }
            }
            if ("clip_record".equals(key) || "clip_clear_epoch".equals(key)
                    || ("privacy".equals(key) && clipEnabled())) clipBoundary(privacyActive());
            if (("clip_record".equals(key) && !clipEnabled()) || "clip_clear_epoch".equals(key)) {
                clips.clear(); clipTimes.clear();
                saveClips();
                if (view != null && view.isClipboard()) view.hidePanel();
            }
        }
    };

    private File clipFile() { return new File(getFilesDir(), "clips.txt"); }

    /** 设置页用：读已保存剪贴板记录的时间（不读内容），用于提示改容量/过期会删几条 */
    static ArrayList<Long> clipTimesOnDisk(android.content.Context c) {
        ArrayList<Long> out = new ArrayList<>();
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(new File(c.getFilesDir(), "clips.txt")), "UTF-8"))) {
            String l;
            while ((l = r.readLine()) != null) {
                int tab = l.indexOf('\t');
                if (tab > 0) try { out.add(Long.parseLong(l.substring(0, tab))); } catch (NumberFormatException ignored) { }
            }
        } catch (java.io.IOException ignored) { }
        return out;
    }

    private boolean clipEnabled() {
        return getSharedPreferences("settings", MODE_PRIVATE).getBoolean("clip_record", false);   // 默认关闭，由用户主动开启
    }

    /** Both metadata calls use reflection for the API 23 build toolchain. */
    private static boolean sensitiveDescription(Object description) {
        if (description==null) return true;
        try {
            Object extras=description.getClass().getMethod("getExtras").invoke(description);
            if (extras==null) return false;
            Object value=extras.getClass().getMethod("getBoolean",String.class,boolean.class)
                    .invoke(extras,"android.content.extra.IS_SENSITIVE",false);
            return !Boolean.FALSE.equals(value);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return true;
        }
    }

    private void clipBoundary(boolean inPrivate) {
        getSharedPreferences("settings", MODE_PRIVATE).edit().putLong("clip_after", System.currentTimeMillis())
                .putBoolean("clip_private", inPrivate).apply();
    }

    // ClipDescription.getTimestamp (API 26) is accessed by reflection for the legacy
    // API 23 build toolchain. Never recover an undated clip after a private/clear boundary.
    private static long clipDate(Object description) {
        if (description == null) return 0;
        try { return (Long) description.getClass().getMethod("getTimestamp").invoke(description); }
        catch (ReflectiveOperationException | RuntimeException e) { return 0; }
    }

    @Override public void onWindowShown() {
        super.onWindowShown();
        pasteWindow = true;
        syncPreview();
        captureClip(true);
    }

    @Override public void onWindowHidden() {
        leaveVoice();
        deleteViewGeneration++;
        if (view!=null) view.cancelTouch();
        anotherEdit();
        pasteWindow = false;
        syncPreview();
        settleHiddenKeyboard();
        stopInline();
        hidePaste(false);
        super.onWindowHidden();
    }

    private FreshPaste freshPaste;
    private boolean pasteWindow;
    private final Runnable pasteTimeout = new Runnable() {
        public void run() {
            if (freshPaste!=null && !FreshPaste.recent(freshPaste.copied,System.currentTimeMillis(),0))
                hidePaste(false);
        }
    };

    private boolean pasteIdle() {
        return pasteWindow && fieldActive && !secureField && view!=null
                && input.isEmpty() && enWord.isEmpty() && toolCode.isEmpty() && numberRun.isEmpty()
                && pendingLocal.isEmpty() && outQ.isEmpty() && candKind==KIND_ENGINE;
    }

    private boolean pasteAllowed() {
        return pasteIdle() && !privacyActive()
                && getSharedPreferences("settings", MODE_PRIVATE).getBoolean("clip_quick",true);
    }

    private boolean verificationAllowed() {
        EditorInfo editor=assistEditor;
        if (!pasteIdle() || editor==null || editor!=getCurrentInputEditorInfo() || assistBlocked
                || assistConnection==null || assistConnection!=getCurrentInputConnection()
                || hasSelection || !assistAtStart || (fieldPrivacy && !verificationHint)) return false;
        if (!textKeys && (editor.inputType & InputType.TYPE_MASK_CLASS)!=InputType.TYPE_CLASS_NUMBER) return false;
        SharedPreferences p=getSharedPreferences("settings",MODE_PRIVATE);
        return p.getBoolean("clip_verification",false) && !p.getBoolean("privacy",false);
    }

    private void verificationBoundary() {
        if (freshPaste!=null && freshPaste.verification) hidePaste(false);
        SharedPreferences p=getSharedPreferences("settings",MODE_PRIVATE);
        if (p.getBoolean("clip_verification",false))
            p.edit().putLong("verification_after",System.currentTimeMillis()).apply();
    }

    private void setPaste(FreshPaste item) {
        if (item==freshPaste) return;
        main.removeCallbacks(pasteTimeout);
        freshPaste=item;
        if (item!=null && item.verification) verificationSession=session;
        if (view!=null) view.setPaste(item);
        if (item!=null) main.postDelayed(pasteTimeout,
                Math.max(1,item.copied + FreshPaste.LIFETIME + 1 - System.currentTimeMillis()));
    }

    private void hidePaste(boolean dismissed) {
        if (dismissed && freshPaste!=null) getSharedPreferences("settings",MODE_PRIVATE).edit()
                .putLong(freshPaste.verification ? "verification_after" : "paste_after",freshPaste.copied).apply();
        setPaste(null);
    }

    private void pasteBoundary(boolean inPrivate) {
        hidePaste(false);
        getSharedPreferences("settings",MODE_PRIVATE).edit().putLong("paste_after",System.currentTimeMillis())
                .putBoolean("paste_private",inPrivate).apply();
    }

    private void pasteNow() {
        InputConnection ic=getCurrentInputConnection();
        final FreshPaste offer=freshPaste;
        if (offer==null || clipboard==null || ic==null) return;
        if (offer.verification) {
            fillVerification(offer,ic);
            return;
        }
        if (!pasteAllowed()) return;
        try {
            // Recheck both the timestamp and the exact contents. A clipboard
            // replacement during a tap must never paste either value silently.
            ClipData d=clipboard.getPrimaryClip();
            if (d==null || d.getItemCount()!=1 || sensitiveDescription(d.getDescription())
                    || clipDate(d.getDescription())!=offer.copied
                    || !FreshPaste.recent(offer.copied,System.currentTimeMillis(),0)
                    || d.getItemAt(0).getText()==null || !offer.text.contentEquals(d.getItemAt(0).getText())) {
                hidePaste(false);
                return;
            }
        } catch (RuntimeException refused) { hidePaste(false); return; }
        enLastWord=null;
        resetKeys();
        insertPlain(ic,offer.text,new Runnable() { public void run() {
            if (offer==freshPaste) hidePaste(true);
        } });
    }

    private static CharSequence plainClip(ClipData clip) {
        return clip.getItemCount()==1 && clip.getItemAt(0).getUri()==null && clip.getItemAt(0).getIntent()==null
                ? clip.getItemAt(0).getText() : null;
    }

    private void fillVerification(FreshPaste offer, InputConnection ic) {
        try {
            if (verificationSession!=session || !verificationAllowed()
                    || sensitiveDescription(clipboard.getPrimaryClipDescription())) { hidePaste(false); return; }
            ClipData latest=clipboard.getPrimaryClip();
            if (latest==null || sensitiveDescription(latest.getDescription())
                    || clipDate(latest.getDescription())!=offer.copied
                    || !FreshPaste.recent(offer.copied,System.currentTimeMillis(),
                    getSharedPreferences("settings",MODE_PRIVATE).getLong("verification_after",0L))
                    || !offer.text.equals(VerificationCode.extract(plainClip(latest),verificationHint))
                    || ic!=getCurrentInputConnection() || offer!=freshPaste) {
                hidePaste(false);
                return;
            }
            // Bypass ordinary output queues, predictions and learning. Keep the
            // rest of this editor private even if it had no identifying hint.
            if (!ic.commitText(offer.text,1)) return;
            hidePaste(true);
            fieldPrivacy=true;
            assistBlocked=true;
            privacyChanged();
        } catch (RuntimeException refused) { hidePaste(false); }
    }

    // 只替换面板上的不可见表情编码，不猜测应用专有的表情编号，也不改写粘贴原文。
    static String clipPreview(String text) {
        if (text.indexOf('\u0014') < 0) return text;
        StringBuilder label = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\u0014' && i + 1 < text.length() && !Character.isSurrogate(text.charAt(i + 1))) {
                label.append("[表情]");
                i++;
            } else label.append(ch);
        }
        return label.toString();
    }

    private void captureClip(boolean catchUp) {
        if (!pasteWindow || !fieldActive || clipboard == null || secureField) return;
        boolean history = !privacyActive() && clipEnabled(), quick = pasteAllowed(), code=verificationAllowed();
        if (!history && !quick && !code) { hidePaste(false); return; }
        SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
        long now = System.currentTimeMillis(), after = prefs.getLong("clip_after", 0L);
        long pasteAfter = prefs.getLong("paste_after",0L);
        long codeAfter = prefs.getLong("verification_after",0L);
        if (history && (after==0 || after>now)) { clipBoundary(false); after=now; }
        try {
            Object description = clipboard.getPrimaryClipDescription();
            if (sensitiveDescription(description)) { hidePaste(false); return; }
            long stamp = clipDate(description);
            boolean recent = quick && FreshPaste.recent(stamp,now,pasteAfter)
                    || code && FreshPaste.recent(stamp,now,codeAfter);
            if (!recent) hidePaste(false);
            if (!recent && (!history || catchUp && stamp<=after)) return;
            ClipData d = clipboard.getPrimaryClip();
            if (d == null || d.getItemCount() == 0 || sensitiveDescription(d.getDescription())) { hidePaste(false); return; }
            long copied = clipDate(d.getDescription());
            if (quick || code) {
                // Plain text only. Never dereference a URI to offer an OTP.
                CharSequence raw = plainClip(d);
                FreshPaste item = code ? FreshPaste.verification(raw,verificationHint,copied,now,codeAfter) : null;
                if (item==null && quick) item=FreshPaste.from(raw,copied,now,pasteAfter);
                if (item==null || freshPaste==null || freshPaste.copied!=item.copied
                        || freshPaste.verification!=item.verification || !freshPaste.text.equals(item.text))
                    setPaste(item);
                if (item!=null && item.verification) return;
            }
            if (!history) return;
            if (copied <= 0 && !catchUp) copied = now;
            else if (copied <= after || copied > now || now - copied >= clipTtl()) return;
            prefs.edit().putLong("clip_after", copied).apply();
            CharSequence t = d.getItemAt(0).coerceToText(this);
            if (t == null || t.length()>5000) return;
            // 保留特殊表情标记、空格与换行，不对上屏内容执行 trim。
            String s = t.toString();
            if (s.isEmpty() || FreshPaste.secret(s) || FreshPaste.shortNumber(s)) return;
            int first = 0;
            while (first < s.length() && Character.isWhitespace(s.charAt(first))) first++;
            if (first == s.length()) return;
            int old = clips.indexOf(s);
            if (old >= 0) { clips.remove(old); clipTimes.remove(old); }
            clips.add(0, s);
            clipTimes.add(0, copied);
            int max = clipMax();
            while (clips.size() > max) { clips.remove(clips.size() - 1); clipTimes.remove(clipTimes.size() - 1); }
            saveClips();
            if (view != null && view.isClipboard()) view.showClipboard(clips);
        } catch (RuntimeException ignored) {
            // 权限收回或来源应用无法提供数据时，不再显示上一次的文本。
            hidePaste(false);
        }
    }

    /** 删掉过期记录；关闭了记录剪贴板则全部清除 */
    private void expireClips() {
        boolean changed = false;
        if (!clipEnabled()) { changed = !clips.isEmpty(); clips.clear(); clipTimes.clear(); }
        long now = System.currentTimeMillis(), ttl = clipTtl();
        int max = clipMax();
        while (clips.size() > max) { clips.remove(clips.size() - 1); clipTimes.remove(clipTimes.size() - 1); changed = true; }
        for (int i = clips.size() - 1; i >= 0; i--) {
            if (now - clipTimes.get(i) >= ttl || clipTimes.get(i) > now + 60000) { clips.remove(i); clipTimes.remove(i); changed = true; }
        }
        if (changed) saveClips();
    }

    private void saveClips() {
        final ArrayList<String> copy = new ArrayList<>(clips);
        final ArrayList<Long> times = new ArrayList<>(clipTimes);
        worker.execute(new Runnable() {
            public void run() {
                File f = clipFile();
                if (copy.isEmpty() || !clipEnabled()) { f.delete(); return; }
                try {
                    java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(f), "UTF-8");
                    for (int i = 0; i < copy.size(); i++)
                        w.write(times.get(i) + "\t" + copy.get(i).replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t") + "\n");
                    w.close();
                } catch (Exception ignored) { }
            }
        });
    }

    private void loadClips() {
        clips.clear(); clipTimes.clear();
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(clipFile()), "UTF-8"));
            String l;
            while ((l = r.readLine()) != null) {
                int tab = l.indexOf('\t');
                if (tab <= 0) continue;   // 旧格式没有时间：视为过期
                long ts;
                try { ts = Long.parseLong(l.substring(0, tab)); } catch (NumberFormatException ex) { continue; }
                StringBuilder b = new StringBuilder();
                for (int i = tab + 1; i < l.length(); i++) {
                    char c = l.charAt(i);
                    if (c == '\\' && i + 1 < l.length()) { char n = l.charAt(++i); b.append(n == 'n' ? '\n' : n == 'r' ? '\r' : n == 't' ? '\t' : n); }
                    else b.append(c);
                }
                if (b.length() > 0) { clips.add(b.toString()); clipTimes.add(ts); }
            }
            r.close();
        } catch (Exception ignored) { }
        expireClips();
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level>=TRIM_MEMORY_RUNNING_LOW) LanguagePacks.trim();
    }

    @Override
    public void onDestroy() {
        leaveVoice();
        if (voice!=null) { voice.shutdown(); voice=null; }
        confirmDeletion(true);
        resetDeletion();
        clearPreview();
        leaveLanguage();
        stopInline();
        pasteWindow = false;
        hidePaste(false);
        clearTool();
        resetKeys();
        pinyin.clear();
        fieldActive = false; ++session; ++querySeq;
        if (live == this) live = null;
        applyUpdateIfReady(false);
        cancelEditorPrediction(); main.removeCallbacks(hwTimeout);
        getSharedPreferences("settings", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(preferenceListener);
        if (clipboard != null) clipboard.removePrimaryClipChangedListener(clipListener);
        // The framework can synchronously call onFinishInput here. It still needs to
        // enqueue the final save and reset. Only the view belongs to this instance.
        super.onDestroy();
        saveIfDirty();
        view = null;
    }
}
