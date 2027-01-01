package com.shurufa.ime;

import com.shurufa.ime.CandidateRow.Kind;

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

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 输入法服务：把按键事件交给引擎，把候选/上屏结果交给编辑框。 */
public final class ShurufaIME extends InputMethodService implements KeyboardView.Listener {
    private final KeyPredictor.State keyState = new KeyPredictor.State();
    private boolean textKeys;
    private int keyEpoch;
    // Direct English has no composing word. Keep only this keyboard's own
    // accepted prefix while key prediction is enabled. Never read the field.
    private String directKeys="";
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
        return fieldActive && chinese && !secureField && !emptyTools && !hasSelection && engine() != null
                && (editorPredictionQueued || activePrediction == querySeq || !outQ.isEmpty()) && !privacyActive();
    }

    private void finishIdleHold() {
        if (input.isEmpty() && view != null && view.holding() && !awaitingCandidates()) view.showToolsNow();
    }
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
    private int inkRequest = -1;
    private volatile boolean wubiLoading;
    private final HandwritingWorker handwriting=new HandwritingWorker(this,worker);
    private Object waitingWubi;
    private boolean waitingStrokes;
    private static final int KIND_ENGINE = 0, KIND_WUBI = 1, KIND_HAND = 2, KIND_HAND_DONE = 3, KIND_EN = 4, KIND_EN_PRED = 5;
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
    private CandidateRow displayed = CandidateRow.empty();
    private String suggestedPinyin = "";   // 引擎当前的读音，九键原样上屏时仍用它
    private final PinyinLine pinyin = new PinyinLine(main, new Runnable() {
        public void run() {
            if (view != null && fieldActive && !secureField && cur < 0 && !input.isEmpty())
                view.setComposingOnly(pendingLocal + pinyin.text());
        }
    });

    static File userFile(android.content.Context c) { return LocalRecords.userFile(c); }

    static Engine engine() { return DecoderResources.chinese(); }

    // 仅主线程拥有正在输入的拼音、已选分段和上屏队列。普通更新等这一段结束后一次切换。
    private static ShurufaIME live;
    private static final PredictionDelivery updates=PredictionDelivery.bind(new PredictionDelivery.Host() {
        public Engine current() { return engine(); }
        public boolean rankingEnabled() { return (DecoderResources.mask() & InputChoices.ZH_MODEL)!=0; }
        public boolean composing() {
            ShurufaIME ime=live;
            return ime!=null && ime.fieldActive && (!ime.input.isEmpty() || !ime.pendingLocal.isEmpty()
                    || ime.outQ.busy() || ime.afterQuery!=null);
        }
        public void refresh() { if (live!=null) live.refreshAfterUpdate(); }
    },new java.util.concurrent.Executor() {
        public void execute(Runnable task) { new Handler(Looper.getMainLooper()).post(task); }
    },worker);

    private void refreshAfterUpdate() {
        if (!fieldActive || secureField || !chinese || candKind != KIND_ENGINE || view == null || writing()) return;
        boolean refreshPredictions = !cands.isEmpty() || view.showingCandidatesNow();
        ++querySeq;
        cands = new ArrayList<>();
        candsFor = "";
        if (!input.isEmpty()) update(getCurrentInputConnection());
        else if (refreshPredictions && outQ.isEmpty()) showPredictions();
        else refresh("");
    }

    private boolean fieldActive;
    private boolean optChinesePrediction = true;
    private boolean privateComposition;
    private boolean allowLearning() { return learnOk && !privateComposition && !privacyActive(); }

    // —— 输入习惯引擎（只存计数，见 InputHabits）——
    private volatile InputHabits habits;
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
            allowed=habitRecord(); t9=isT9();
            emoji = displayed.count(Kind.EMOJI) > 0;
            english = candKind == KIND_ENGINE && displayed.count(Kind.ENGLISH) > 0;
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

    private HabitReceipt continueHabit() {
        return pendingHabit==null ? new HabitReceipt() : new HabitReceipt(pendingHabit);
    }

    private void clearPicks() {
        pendingLocal="";
        pendingHabit=null;
        lastPick=null;
    }

    private void habitChanged() {
        HabitStore.changed();
        Engine e = engine();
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

    private void saveHabits() { HabitStore.save(this,worker); }

    private final HabitStore.Listener habitListener=new HabitStore.Listener() {
        public void cleared(boolean english) {
            if (!english) {
                habitEpoch++;
                applyPrefs(engine());
            }
            if (chinese!=english && !extensionActive()) {
                resetKeys();
                if (fieldActive) prepareKeys();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        live = this;
        habits=HabitStore.attach(this,habitListener);
        LanguagePacks.prepare(this);
        SpeechPacks.attach();
        SharedPreferences p=getSharedPreferences("settings",MODE_PRIVATE);
        configured=!InputChoices.primary(p).isEmpty();
        if (configured) PredictionUpdates.onUse(this);
        getSharedPreferences("settings", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(preferenceListener);
        loadClips();
        mode = LanguagePacks.mode(this);
        if (InputChoices.managed(p)) chinese=!InputChoices.primary(p).equals("english");
        clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard != null) clipboard.addPrimaryClipChangedListener(clipListener);
        if (configured) resources.ensure();
    }

    private final DecoderResources resources = new DecoderResources(this, new DecoderResources.Host() {
        public boolean learningAllowed() { return learnOk; }
        public void configure(Engine engine) { applyPrefs(engine); }
        public void keysChanged() {
            if (chinese) return;
            enFirstKeys=null;
            enResult=null;
            keyState.clear();
            if (fieldActive) prepareKeys();
        }
        public void completed(boolean success, String message) {
            loadError=success ? null : message;
            if (success) loaded(message);
            else {
                if (fieldActive) refresh(message);
            }
        }
    }, worker, main);

    private void loaded(String message) {
        if (!fieldActive || view == null || writing()) return;
        if (!toolCode.isEmpty()) { toolChanged(); return; }
        if (!chinese && !secureField && optEnDict) {
            if (!enWord.isEmpty()) { enSuggest(); return; }
            if (candKind==KIND_EN_PRED) { enPredict(enPrev); return; }
        }
        refresh(message);
        if (secureField || !chinese || extensionActive() || engine()==null) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        if (!input.isEmpty() && !isShape()) update(ic);
        else predictFromEditor();
    }

    private void applyPrefs(Engine e) {
        DecoderOptions.apply(e, english(), getSharedPreferences("settings", MODE_PRIVATE), learnOk, habits);
        if (e!=null) optChinesePrediction=e.offerNext;
    }

    @Override
    public View onCreateInputView() {
        if (fullHand!=null) fullHand.showPreview(null,-1,-1);
        clearInline();
        view = new KeyboardView(this, this);
        view.setPaste(freshPaste);
        view.setChinese(chinese);
        view.setMode(mode);
        refresh(DecoderResources.chineseReady() ? "" : "正在加载词库…");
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
        resources.ensure();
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
        if (clips.enabled()) {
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
        applyPrefs(engine());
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
        clips.refresh();
        resetComposing();
        readOptions();
        if (!chinese && !secureField && textKeys) enMaybeCapitalize(getCurrentInputConnection());
        SharedPreferences settings = getSharedPreferences("settings", MODE_PRIVATE);
        if (privacyActive() || settings.getBoolean("paste_private",false)) pasteBoundary(privacyActive());
        captureClip(true);
        final String pkg = info.packageName;
        worker.execute(new Runnable() { public void run() {
            Engine current = engine();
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
        displayed = CandidateRow.empty();
        emojiMore = java.util.Collections.emptyList();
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
        if (privacyActive() && clips.enabled()) clipBoundary(false);
        fieldActive = false;
        enResult=null; enPrivateSpan=false; enWord=""; enPrev=null; enSpan=null; enAddedSpace=null;
        clearEnglishContext();
        privateComposition = false;
        cancelEditorPrediction();
        enLastWord=null;
        worker.execute(new Runnable() { public void run() { if (engine() != null) engine().resetSession(""); } });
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
        updates.idle();
        saveIfDirty();
    }

    private void saveIfDirty() {
        saveHabits();
        LocalRecords.save(this,worker);
    }

    // ================= U 拆字、V 数字工具和日期快捷候选 =================

    private boolean optTools = true;
    private String toolCode = "", numberRun = "";
    private int toolCaret=-1;
    private boolean numberOverflow;

    private void resetNumber() {
        numberRun = "";
        numberOverflow = false;
    }
    private List<String> toolValues = new ArrayList<>();
    private String shortcutFor, shortcutNumber;

    private boolean toolsAllowed() {
        return optTools && fieldActive && textKeys && chinese && !secureField && !privacyActive()
                && !isShape() && !isHand();
    }

    private void clearTool() {
        toolCaret=-1;
        shortcutFor = shortcutNumber = null;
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
        displayed = CandidateRow.empty();
        cands = new ArrayList<>();
        candsFor = "";
        resetNumber();
        afterQuery = null;
        toolValues = SpecialInput.values(toolCode, DecoderResources.shapes(), java.time.LocalDateTime.now());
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

    private void addShortcuts(CandidateRow row) {
        if (!toolsAllowed() || !pendingLocal.isEmpty() || hasSelection || cur >= 0) return;
        if (input.isEmpty() ? numberRun.isEmpty() : !input.equals(candsFor)) return;
        if (SpecialInput.insertShortcuts(row, input, numberRun, isT9(), java.time.LocalDateTime.now())) {
            shortcutFor = input;
            shortcutNumber = numberRun;
        }
    }

    private void pickShortcut(InputConnection ic, String value) {
        if (!toolsAllowed() || !input.equals(shortcutFor) || hasSelection || !numberRun.equals(shortcutNumber)) return;
        if (!shortcutNumber.isEmpty()) {
            CharSequence before = ic.getTextBeforeCursor(shortcutNumber.length(), 0);
            if (before == null || !before.toString().equals(shortcutNumber)) {
                clearTool();
                refreshContext.run();
                refresh("");
                return;
            }
        }
        commitTool(value);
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
            if (engine()!=null) engine().resetSession(app);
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
        displayed = CandidateRow.empty();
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
        if (emptyTools || hasSelection) displayed = CandidateRow.empty();
        else if (!numberRun.isEmpty() && current.raw.isEmpty()) {
            displayed = CandidateRow.empty();
            addShortcuts(displayed);
        } else displayed = CandidateRow.borrow(current.result.words, null);
        view.setState(current.display(),displayed.labels(),null,
                (current.loading || current.conversions>0) && !hasSelection && !emptyTools);
        view.setComposeCursor(current.caret);
        view.setHighlightFirst(!current.raw.isEmpty());
        view.setPrivacy(privacyActive());
        if (view.isMore()) {
            if (current.loading || current.conversions>0) view.waitForMore();
            else if (displayed.size() == 0) closeMore();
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
            if (!writeMirror(ic,extension.display(),extension.caret)) return;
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
        final CommitQueue.Slot slot=outQ.reserve(takeRelocation());
        current.reserve(main,new LanguageSession.Conversion() {
            public void ready(LanguageEngine.Result result) {
                if (!fieldActive || field!=session) return;
                // Keep punctuation and subsequent words after this text. Selection, privacy or
                // field changes cannot cause an old suggestion to replace a new composition.
                final String text=caret!=current.selectionId ? "" : epoch!=learningEpoch ? literal : result.conversion;
                if (!slot.complete(text,null,new Runnable() { public void run() {
                    if (current!=extension || boundary!=current.boundaryId) return;
                    current.accepted(text,false,false,false,
                            personal && epoch==learningEpoch && allowLearning());
                } })) return;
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
        Engine e = engine();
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
                        && !outQ.busy() && editorEmpty(ic)) {
                    if (!repeatDelete) {
                        // 引用卡片、附件等由编辑器维护，文本长度为零时仍需收到一次退格。
                        // 同一次长按清空内容后的连发只在本地停住，避免误删引用。
                        onTool("tools");
                        sendDel();
                    }
                    repeatReachedEnd = true;
                    return;
                }
                if (isT9()) {
                    String unlocked = PinyinDraft.unlock(input, cur);
                    if (!unlocked.equals(input)) {
                        input = unlocked;
                        cur = -1;
                        update(ic);
                        return;
                    }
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
                worker.execute(new Runnable() { public void run() { if (engine() != null) engine().setContext(ctx); } });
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
            final Engine current=engine();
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

    private VoiceInput voice;
    private boolean voiceHeld;

    private boolean voiceAllowed() {
        return MicSource.allowed(this);
    }

    @Override public boolean voiceReady() {
        return configured && fieldActive && !secureField && !hasSelection
                && getSharedPreferences("settings",MODE_PRIVATE).getBoolean(VoiceInput.SPACE,true)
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
            Intent page=new Intent(this,SettingsActivity.class).putExtra(SettingsTab.EXTRA,SettingsTab.INPUT.id);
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

    private List<String> emojiMore = java.util.Collections.emptyList();

    private boolean suggestEmoji() { return optEmojiCand && !secureField && !privacyActive(); }

    private void emojiForContext(EmojiSuggestions pool) {
        if (!suggestEmoji()) return;
        InputConnection ic = getCurrentInputConnection();
        CharSequence before = ic == null ? null : ic.getTextBeforeCursor(6, 0);
        if (before != null) pool.suffix(before.toString(), 0);
    }

    // —— 中文全键下的英文候选：字母串像英文单词时（hello、okay、computer…）插入英文词 ——
    private boolean allowMixed() {
        return optZhEn && chinese && mode.equals("qwerty") && !secureField && pendingLocal.isEmpty();
    }

    private int englishShift() { return habitAdapt() ? habits.englishShift() : 0; }

    private void pickZhEn(InputConnection ic, final String w) {
        // Selection of an English alternative is a Chinese keyboard preference.
        final HabitReceipt habit = new HabitReceipt();
        cur = -1; input = ""; clearPicks(); candsFor = "";
        simple = new ArrayList<>();
        candKind = KIND_ENGINE;
        displayed = CandidateRow.empty();
        OutputEditor site=new OutputEditor(ic);
        emitAccepted(w,englishAccepted(w,habit));
        if (!site.current()) return;
        ++querySeq;
        cands = new ArrayList<>();
        refresh("");
    }

    private Runnable englishAccepted(final String word,final HabitReceipt habit) {
        return new Runnable() { public void run() {
            refreshContext.run();
            if (habit.valid()) {
                LearnedEdit edit=new LearnedEdit(word,word,null);
                if (edit.confirmed) { edit.spelling=habits.pickedEnglish(); habitChanged(); }
            }
        } };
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

    static File enUserFile(android.content.Context c) { return LocalRecords.enUserFile(c); }
    static EnglishEngine english() { return DecoderResources.english(); }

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
        EnglishEngine g=english();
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
        EnglishEngine g = english();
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
            OutputEditor site=new OutputEditor(ic);
            if (span.literal(ic,raw,at,word,trail,pairEnabled() ? editing : null,site)
                    && site.current() && emoji && learn && epoch==learningEpoch && allowLearning())
                noteExpression(word,false,selection);
        } });
        prepareKeys();
    }

    /** Only a tap is allowed to change an existing word. Space, punctuation,
     * Enter, hiding and switching retain the exact letters already written. */
    private void enFinish(InputConnection ic,String choice,boolean space) {
        final boolean picked=choice!=null;
        final String w=picked ? choice : enWord;
        final EnglishEngine g = english();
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
                OutputEditor site=new OutputEditor(ic);
                if (picked) {
                    noteOwnEdit();
                    accepted=!protectedEditor() && (raw.isEmpty() ? writeTracked(ic,committed,null)
                            : span.replace(ic,raw,at,committed,committed.length(),trail,site));
                } else {
                    accepted=!protectedEditor() && at==raw.length() && span.caret(ic,raw)==at;
                    // A literal Space is still a keystroke even if the editor
                    // filtered, moved or refused to expose the previous word.
                    if (space && !writeTracked(ic," ",null)) accepted=false;
                }
                if (!site.current()) return;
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
                LocalRecords.changedEnglish();
                if (scope!=languageEpoch) return;
                keyState.forgetReceipt();
                if (keysAtStart == keyEpoch && keyMode() == KeyPredictor.ENGLISH && personalizedKeys() && !typed.isEmpty()) {
                    keyState.accepted(KeyPredictor.ENGLISH, typed, habits);
                    HabitStore.changed();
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
        EnglishEngine g = english();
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
    private void ensureModeData() {
        if (!chinese || secureField) return;
        if (mode.equals("wubi") && ShapeResources.wubi() == null && !wubiLoading) {
            wubiLoading = true;
            worker.execute(new Runnable() {
                public void run() {
                    try { ShapeResources.loadWubi(ShurufaIME.this); }
                    catch (Throwable err) { loadError = "五笔码表加载失败：" + err; }
                    wubiLoading = false;
                }
            });
        }
        if (mode.equals("stroke") && ShapeResources.strokes()==null && !strokesLoading) {
            strokesLoading=true;
            worker.execute(new Runnable() { public void run() {
                try { ShapeResources.loadStrokes(ShurufaIME.this); }
                catch (Throwable err) { loadError="笔画表加载失败："+err; }
                main.post(new Runnable() { public void run() {
                    strokesLoading=false;
                    if (ShapeResources.strokes()==null || !waitingStrokes || !fieldActive || secureField || !isStroke() || input.isEmpty()) return;
                    lookupShape();
                    refresh("");
                } });
            } });
        }
        if (isHand()) handwriting.prepare();
    }

    // ================= 九键 =================

    private void t9Key(InputConnection ic, char d) {
        Engine e = engine();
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
        if (engine() == null || !isT9()) return;
        String locked = PinyinDraft.lock(input, syl);
        if (locked.equals(input)) return;
        input = locked;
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

    private boolean strokesLoading;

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
            StrokeTable table=ShapeResources.strokes();
            if (table==null) { waitingStrokes=true; return; }
            ShapeCandidates.stroke(table, input, simple, simpleHints);
            return;
        }
        WubiTable t = ShapeResources.wubi();
        if (t != null) ShapeCandidates.wubi(t, input, optWubiHint, simple, simpleHints);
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
                    if (ShapeResources.wubi()==null) { emit(raw); refresh(""); return; }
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
        final ShapeReceipt receipt=new ShapeReceipt("",predict);
        final CommitQueue.Slot slot=outQ.reserve(takeRelocation());
        worker.execute(new Runnable() { public void run() {
            String decoded=stroke ? StrokeTable.faces(raw) : raw;
            try {
                if (stroke) {
                    StrokeTable table=ShapeResources.strokes();
                    if (table!=null) {
                        List<StrokeTable.Item> found=table.lookup(raw,1);
                        if (!found.isEmpty()) decoded=found.get(0).text;
                        else if (!rawOnMiss) decoded="";
                    }
                } else if (ShapeResources.wubi()!=null) decoded=ShapeResources.wubi().resolveBuffered(raw);
            }
            catch (RuntimeException ignored) { /* Do not leave a gap in the ordered output queue. */ }
            final String value=decoded;
            main.post(new Runnable() { public void run() {
                if (field!=session || !fieldActive) return;
                slot.complete(value,null,receipt.of(value));
            } });
        } });
    }

    private void wubiKey(InputConnection ic, String L) {
        WubiTable t = ShapeResources.wubi();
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
    private final class ShapeReceipt {
        final String code, keyboard=mode;
        final boolean predict, moved=nextRelocation!=null;
        final int scope=languageEpoch, epoch=learningEpoch, practice=habitEpoch;

        /** Created before the relocation is handed to the queue. */
        ShapeReceipt(String code,boolean predict) { this.code=code; this.predict=predict; }

        Runnable of(final String text) {
            return new Runnable() { public void run() {
                if (scope!=languageEpoch || !chinese || !keyboard.equals(mode)) return;
                if (epoch==learningEpoch && practice==habitEpoch) acceptShape(text,code);
                if (!outQ.isEmpty() || hasDraft()) return;
                setContextAsync(getCurrentInputConnection(),moved ? null : text);
                if (predict) showPredictions();
            } };
        }
    }

    private boolean commitShape(InputConnection ic,String text,boolean predict,boolean word) {
        main.removeCallbacks(hwTimeout);
        TapCommit relocation=nextRelocation;
        final String code=word && candKind==KIND_WUBI && keyMode()==KeyPredictor.WUBI && personalizedKeys() ? input : "";
        boolean queued=!outQ.isEmpty();
        // The connection can be replaced before clear() starts another batch.
        OutputEditor site=new OutputEditor(ic);
        if (!queued && !site.current()) return false;
        if (queued) {
            ShapeReceipt receipt=new ShapeReceipt(code,predict);
            outQ.text(text,word ? null : "",takeRelocation(),receipt.of(text));
        } else if (relocation!=null) {
            nextRelocation=null;
            if (!relocation.apply(ic,text,new Runnable() {
                public void run() { acceptShape(text,code); }
            })) { if (site.current()) refresh(""); return false; }
        } else {
            if (!write(site,text,word ? null : "")) { if (site.current()) refresh(""); return false; }
            if (site.current()) acceptShape(text,code);
        }
        // The write itself can start another field, whose draft stays untouched.
        if (!site.current()) return false;
        cur=-1;
        draftOrigin=null;
        if (!queued) noteOwnEdit();
        enLastWord=null;
        Engine e = engine();
        if (e != null && !queued) {
            setContextAsync(ic,relocation==null ? text : null);
            LocalRecords.changedChinese();
        }
        input = "";
        simple = new ArrayList<>();
        simpleHints = new ArrayList<>();
        if (isHand()) {
            ++querySeq;
            if (view != null) view.clearInk();
        }
        candKind = KIND_ENGINE;
        updates.idle();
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
                HabitStore.changed();
            }
        }
    }

    // ================= 手写 =================

    @Override
    public void onStrokes(final List<float[]> strokes, final float side) {
        main.removeCallbacks(hwTimeout);
        if (secureField || !fieldActive || !isHand()) return;
        closeMore();
        // Erasing the last stroke also invalidates any pending auto-commit.
        final int seq=++querySeq;
        if (strokes.isEmpty()) {
            draftOrigin=null;
            simple = new ArrayList<>(); simpleHints = new ArrayList<>();
            candKind = KIND_ENGINE; refresh(""); return;
        }
        trackDraft();
        cancelEditorPrediction();
        activePrediction = -1;
        inkRequest=seq;
        InputConnection ic=getCurrentInputConnection();
        CharSequence before=ic==null || privacyActive() ? null : ic.getTextBeforeCursor(16,0);
        handwriting.recognize(strokes,side,before==null ? "" : before.toString(),
                resources.waitingForChinese(),new HandwritingWorker.Request() {
            public boolean getAsBoolean() { return seq==querySeq; }
            public void completed(List<String> labels,String error) {
                if (error!=null) loadError=error;
                publishHand(seq,labels);
            }
        });
    }

    private void publishHand(final int seq, final List<String> out) {
        final List<String> labels = ShapeResources.readings().hints(out);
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
    private void showHandNext(OutputEditor site, final List<String> alts) {
        if (!site.current()) return;
        final Engine e = engine();
        CharSequence b = privacyActive() ? null : site.ic.getTextBeforeCursor(16, 0);
        if (!site.current()) return;
        final String ctx = b == null ? "" : b.toString();
        simple = new ArrayList<>(alts);
        // Only the alternatives were drawn by the user. Next-word
        // predictions, emoji and symbols have no handwriting label.
        simpleHints = ShapeResources.readings().hints(alts);
        handAlt = alts.size();
        candKind = KIND_HAND_DONE;
        refresh("");
        if (!site.current()) return;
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
                        simpleHints = ShapeResources.readings().hints(alts);
                        if (!alts.isEmpty()) while (simpleHints.size() < l.size()) simpleHints.add("");
                        refresh("");
                    }
                });
            }
        });
    }

    /** 点了下一字候选：接着上屏，再给下一轮下一字 */
    private void commitHandNext(InputConnection ic, String ch) {
        OutputEditor site=new OutputEditor(ic);
        if (commitHand(site,ch)) showHandNext(site,new ArrayList<String>());
    }

    /** False if the text was refused, or if the write or its confirmation left
     * this editor. The caller must then leave the keyboard alone. */
    private boolean commitHand(OutputEditor site, final String text) {
        if (!write(site,text,null) || !site.current()) return false;
        final Engine e = engine();
        final int epoch = learningEpoch;
        final boolean learn = allowLearning();
        if (e!=null) {
            final LearnedEdit edit=new LearnedEdit(text,text,e);
            if (!site.current()) return false;
            onEngine(new Runnable() { public void run() { edit.learned=e.commitTracked(text,learn && edit.confirmed && epoch==learningEpoch); } });
        }
        lastHw = text;
        LocalRecords.changedChinese();
        return true;
    }

    /** 停笔超时：首选上屏、清空书写板，候选保留以便改选 */
    private void hwAutoCommit() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || candKind != KIND_HAND || simple.isEmpty() || !isHand()
                || !fieldActive || secureField || view != null && view.isMore()) return;
        // 改选只留前 5 个识别结果，后面接下一字预测
        List<String> alts=new ArrayList<>(simple.subList(0, Math.min(5, simple.size())));
        OutputEditor site=new OutputEditor(ic);
        if (!commitHand(site,alts.get(0))) return;
        if (view != null) view.clearInk();
        showHandNext(site,alts);
    }

    /** 用户改选了自动上屏的字：替换掉它 */
    private void replaceHw(InputConnection ic, int index) {
        if (index >= simple.size()) return;
        replaceHw(ic,simple.get(index),true);
    }

    private void replaceHw(InputConnection ic,String pick,boolean word) {
        // Any call below can make the host leave this editor before it returns.
        OutputEditor site=new OutputEditor(ic);
        final String previous = lastHw;
        if (previous==null || previous.isEmpty() || !site.current()) return;
        final int window=previous.length()+16;
        String before=textBefore(ic,window);
        if (!site.current() || before==null || !before.endsWith(previous)) return;
        if (!ic.deleteSurroundingText(previous.length(), 0) || !site.current()) return;
        String rest=textBefore(ic,window);
        if (!site.current() || deletionIgnored(before,rest,previous.length(),window)) return;
        final String left = seedChinese() ? textBefore(ic,Engine.CONTEXT_CHARS) : null;
        boolean ok=false, broken=false;
        try { ok=write(site,pick,word ? null : ""); }
        catch (RuntimeException failed) { broken=true; }
        if (!site.current()) return;
        if (!ok) {
            // Put the old character back unless the refused text arrived anyway.
            // An exception says nothing about that, so then the text must prove it.
            String now=textBefore(ic,window);
            if (now==null || rest==null ? !broken : now.equals(rest)) {
                try { write(site,previous,null); }
                catch (RuntimeException ignored) { }
            }
            return;
        }
        final Engine e = engine();
        final int epoch = learningEpoch;
        final boolean learn = allowLearning();
        if (e!=null) {
            final LearnedEdit edit=new LearnedEdit(pick,pick,e);
            // Its read can switch fields too. Keep the old context out of the next one.
            if (!site.current()) return;
            onEngine(new Runnable() { public void run() {
                if (learn && edit.confirmed && epoch==learningEpoch) e.unlearnLast(previous);
                e.setContext(left==null ? "" : left);
                edit.learned=e.commitTracked(pick,word && learn && edit.confirmed && epoch==learningEpoch);
            } });
        }
        LocalRecords.changedChinese();
        lastHw = pick;
        simple = new ArrayList<>();
        candKind = KIND_ENGINE;
        if (e != null) showPredictions(); else refresh("");
    }

    /** Null if the editor does not expose its text. */
    private static String textBefore(InputConnection ic,int count) {
        try {
            CharSequence text=ic.getTextBeforeCursor(count,0);
            return text==null ? null : text.toString();
        } catch (RuntimeException | AbstractMethodError unsupported) { return null; }
    }

    /** True only if the text proves that an acknowledged deletion did nothing.
     * A full window of one repeated character looks the same either way. */
    private static boolean deletionIgnored(String before,String after,int count,int window) {
        return before.equals(after) && (before.length()<window
                || !before.regionMatches(0,before,count,before.length()-count));
    }

    private void commitRaw(InputConnection ic) {
        final Engine e = engine();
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
        final Engine e = engine();
        if (e != null) worker.execute(new Runnable() { public void run() { e.cancelPending(); } });
        updates.idle();
    }

    private boolean seedChinese() {
        return fieldActive && editorSeed && textKeys && chinese && !hasSelection && !privacyActive();
    }

    /** 读取光标前文本，在引擎线程上设为上文（extra：刚上屏、可能还没反映到编辑框里的文字） */
    private void setContextAsync(InputConnection ic) { setContextAsync(ic, null); }

    private void setContextAsync(InputConnection ic, String extra) {
        final Engine e = engine();
        if (e == null) return;
        CharSequence b = seedChinese() ? ic.getTextBeforeCursor(Engine.CONTEXT_CHARS, 0) : null;
        String t = b == null ? "" : b.toString();
        if (extra != null && !t.endsWith(extra)) t += extra;
        final String ctx = t;
        onEngine(new Runnable() { public void run() { e.setContext(ctx); } });
    }

    /** 在引擎线程上执行（与查询同一线程、按顺序），主线程从不等待引擎 */
    private void onEngine(final Runnable r) {
        if (engine() == null) return;
        worker.execute(r);
    }

    private void update(final InputConnection ic) {
        final Engine e = engine();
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
        final PinyinCandidates query = PinyinCandidates.live(mode, in, t9);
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
                // 第一阶段：n-gram 结果，马上显示
                final List<Engine.Candidate> r = query.lookup(e);
                final List<String> syl = query.syllables(e);
                final String display = query.display(e, r);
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
                    final String display2 = query.display(e, r2);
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

    /** 输入行显示位置 → 输入串位置（跳过自动插入的分隔符） */
    static int rawIndex(String shown, String raw, int idx) {
        return TextEditing.rawIndex(shown,raw,idx,false);
    }

    private void showResult(List<Engine.Candidate> r, String in, String display, List<String> syl, boolean t9) {
        if (!in.equals(input)) return;
        Engine active=engine();
        if (!r.isEmpty() && active != null && !active.current(r.get(0))) {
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
        if (ic == null) return;
        CandidateRow.Choice picked = displayed.choice(index);
        if (picked == null) return;
        switch (picked.kind) {
            case SHORTCUT:
                pickShortcut(ic, picked.value);
                return;
            case EMOJI:
                pickEmojiCandidate(ic, picked.value);
                return;
            case ENGLISH:
                if (candKind == KIND_ENGINE && allowMixed() && input.equals(candsFor)) pickZhEn(ic, picked.value);
                return;
            case SYMBOL:
                if (candKind == KIND_HAND_DONE) replaceHw(ic, picked.value, false);
                else if (candKind == KIND_WUBI || candKind == KIND_HAND) commitShape(ic, picked.value, true, false);
                return;
            case ORIGINAL:
                index = picked.sourceIndex;
                break;
        }
        if (extensionActive()) { pickLanguage(index); return; }
        if (candKind == KIND_HAND_DONE) {
            if (handAlt >= 0 && index >= handAlt && index < simple.size()) commitHandNext(ic, simple.get(index));
            else replaceHw(ic, index);
            return;
        }
        if (candKind == KIND_EN && index < simple.size()) { enPick(ic,simple.get(index)); return; }
        if (candKind == KIND_EN_PRED && index < simple.size()) { enFinish(ic,simple.get(index),true); return; }
        if (candKind != KIND_ENGINE) { commitSimple(ic, index, true); return; }
        if (index >= cands.size()) return;
        pickEngine(ic, cands.get(index), candsFor);
    }

    /** 选一个引擎候选（候选栏或展开选词表）；forInput 是这批候选对应的输入 */
    private void pickEngine(final InputConnection ic, final Engine.Candidate c, String forInput) {
        final Engine e = engine();
        if (ic == null || e == null) return;
        if (c.prediction && (!input.isEmpty() || !chinese || privacyActive())) return;
        if (!e.current(c)) {
            if (input.isEmpty()) showPredictions(); else update(ic);
            return;
        }
        if (!c.prediction && (forInput.isEmpty() || !input.startsWith(forInput))) return;
        if (c.requiresSameInput() && !forInput.equals(input)) return;
        final String in = CodeKeys.query(mode,input);
        String remaining = PinyinDraft.remaining(input, c.consumed);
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
            OutputEditor site=new OutputEditor(ic);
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
                    LocalRecords.changedChinese();
                }
                onEngine(new Runnable() { public void run() {
                    Engine.SelectResult result=e.select(in,c,confirmed && epoch==learningEpoch,alternative);
                    if (confirmed) edit.learned=result.learned;
                } });
            } });
            if (site.current()) showPredictions();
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
        final Engine e=engine();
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
            OutputEditor site=new OutputEditor(getCurrentInputConnection());
            // Also changes in onStartInput, before the next batch begins.
            final int generation=deleteViewGeneration;
            // A successful binder call alone does not tell us if an editor's
            // length limit, filter or read-only state rejected the change.
            EditorDeletion.Snapshot after=site.current() && allowLearning() && !secureField && !verificationHint
                    && !assistBlocked && !ReviewHistory.sensitive(word)
                    ? EditorDeletion.read(site.ic,Math.max(48,committed.length())) : null;
            // The read can restart the session, even with the same connection
            // and editor info. The trail then belongs to the new one.
            confirmed=after!=null && site.current() && generation==deleteViewGeneration
                    && trail.add(after,word,committed,this);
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
                LocalRecords.changedChinese();
                onEngine(new Runnable() { public void run() {
                    engine.revise(learned,kept);
                    if (next!=null && next.engine==engine) engine.link(next.learned,original,restore);
                } });
            }
            if (intact==restore) return;
            intact=restore;
            if (practice==habitEpoch) {
                if (keys!=null && keys.change(restore)) HabitStore.changed();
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
                    LocalRecords.changedEnglish();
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
        final Engine owner=engine();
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
                    && (owner==engine() || owner==null && selected.isEmpty())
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
                    if ((protectedEditor() || !englishSpan.replace(ic,old,from,english,to,trail,new OutputEditor(ic)))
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
        if (draft!=null && sameEditor(ic)) draft.keep(ic);
    }

    private EditorRelocation.Origin draftOrigin;
    private TapCommit nextRelocation;
    private boolean movingDraft, editingAtTap;

    /** False if the editor was left while it took an edit inside the word. */
    private boolean writeMirror(InputConnection ic,String word,int caret) {
        noteOwnEdit();
        if (editingAtTap && draftOrigin!=null && caret>=0 && caret<word.length()
                && !protectedEditor() && sameEditor(ic)) {
            OutputEditor site=new OutputEditor(ic);
            boolean edited=draftOrigin.editInside(ic,word,caret,site);
            if (!site.current()) return false;
            if (!edited) editingAtTap=false;
        } else {
            editingAtTap=false;
            ic.setComposingText(word,1);
        }
        return true;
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
            final OutputEditor site=new OutputEditor(ic);
            if (route.apply(ic,word,false,trail,site,accepted)) return true;
            if (backup!=null && inputViewStarted && generation==deleteViewGeneration && keyboard==languageEpoch
                    && !hasDraft() && outQ.isEmpty() && site.current() && !protectedEditor()
                    && route.unchanged(ic) && site.current())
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

    private void finishDetachedSpan(OutputEditor site) {
        editingAtTap=false;
        try { site.ic.finishComposingText(); }
        catch (RuntimeException | AbstractMethodError unsupported) { }
        if (!site.current()) return;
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
        if (!inputViewStarted || !configured || movingDraft || settling || outQ.delivering() || hasSelection
                || oldStart<0 || oldEnd<0 || tap<0 || oldStart==tap && oldEnd==tap) return false;
        InputConnection ic=getCurrentInputConnection();
        if (!sameEditor(ic)) return false;
        if (!outQ.isEmpty()) {
            // A second tap while decoding changes only the destination. The
            // old insertion site stays bound to the original editor contents.
            TapCommit pending=outQ.nextTarget();
            if (pending!=null && !protectedEditor()) {
                EditorRelocation old=pending.route;
                EditorRelocation next=EditorRelocation.at(ic,old.origin,old.span,tap);
                if (next!=null) pending.route=next;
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
        // If the app leaves this editor during one of the calls below, the
        // callback is used up and the next editor keeps its own state.
        OutputEditor site=new OutputEditor(ic);
        movingDraft=true;
        try {
            EditorRelocation move=protectedEditor() || local && action==CompositionExit.KEEP
                    ? null : EditorRelocation.at(ic,origin,span,tap);
            if (!site.current()) return true;
            if (!local && move==null) {
                // An app may clear or replace its contents without moving
                // focus. Never replay an unverified word over its new text.
                finishDetachedSpan(site);
            } else if (action==CompositionExit.KEEP) {
                if (!local) {
                    if (tap>=origin.start && tap<=move.end()) {
                        // Editing inside the visible word keeps the same span.
                        boolean marked=candStart==origin.start && candEnd==move.end()
                                || markSpan(ic,origin.start,move.end());
                        if (!site.current()) return true;
                        if (marked) {
                            editingAtTap=tap!=move.end();
                            int caret=editingAtTap ? tap-origin.start : -1;
                            extension.caret=caret;
                            drawLanguage();
                            anotherEdit();
                            return true;
                        }
                        finishDetachedSpan(site);
                    } else {
                        noteOwnEdit();
                        boolean moved=move.apply(ic,"",true,trail,site,null);
                        if (!site.current()) return true;
                        if (moved) extension.caret=-1;
                        else finishDetachedSpan(site);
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
            if (!site.current()) return true;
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
        if (!enWord.isEmpty() && !movingDraft && !outQ.busy()) {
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
                final Engine e=engine();
                if (e!=null) {
                    onEngine(new Runnable() { public void run() { e.setContext(""); } });
                }
                refresh("");
            }
            if (displayed.count(Kind.SHORTCUT) > 0 && (!hasSelection || !input.isEmpty())) refresh("");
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
            EnglishEngine g = english();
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
        final Engine e = engine();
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
    // 先后、重入和取消由 CommitQueue 决定，这里只核对输入框、写入并处理回执。

    private final CommitQueue<TapCommit> outQ = new CommitQueue<>(new CommitQueue.Host<TapCommit>() {
        public CommitQueue.Editor<TapCommit> open() { return new OutputEditor(getCurrentInputConnection()); }
        public void idle() { updates.idle(); }
    });

    /** An editor and the output batch it was opened in. A new session always
     * clears outQ, so current() after a write covers the field and the session. */
    private final class OutputEditor implements CommitQueue.Editor<TapCommit>, java.util.function.BooleanSupplier {
        final InputConnection ic;
        final int batch=outQ.batch();

        OutputEditor(InputConnection ic) { this.ic=ic; }

        // A deferred conversion may finish between onStartInput and
        // onStartInputView, before the next session number is assigned.
        public boolean current() {
            return batch==outQ.batch() && ic==getCurrentInputConnection() && sameEditor(ic);
        }

        /** The same check, for edits that know nothing about the service. */
        public boolean getAsBoolean() { return current(); }

        public void write(CommitQueue.Text<TapCommit> o) {
            if (o.text==null) return;
            if (o.target!=null) {
                if (protectedEditor()) return;
                noteOwnEdit();
                o.target.apply(ic,o.text,o.accepted);
                if (!settling && current()) afterRelocation(ic);
                return;
            }
            if (o.text.isEmpty()) return;
            boolean ok=writeTracked(ic,o.text,o.replacing);
            // commitText can switch the field or session before it returns.
            if (!current()) return;
            if (!ok) {
                if (!chinese) forgetEnglishPrediction(true);
                setContextAsync(ic);
                refreshContext.run();
                return;
            }
            if (seedChinese() && !extensionActive() && input.isEmpty() && o.replacing==null)
                expectedAdvance=o.text.length();
            if (o.accepted!=null) o.accepted.run();
        }

        public void drained() {
            if (extensionActive() && !extension.raw.isEmpty()) ic.setComposingText(extension.display(),1);
            if (current() && outQ.isEmpty() && !settling) trackDraft();
        }
    }

    /** The tap target belongs to the next text only. Key actions leave it alone. */
    private TapCommit takeRelocation() {
        TapCommit target=nextRelocation;
        nextRelocation=null;
        return target;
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
        boolean typed=replacing!=null && TextEditing.punctuation(text) && pairEnabled();
        outQ.text(text,typed ? replacing : null,takeRelocation(),accepted);
    }

    private boolean write(OutputEditor site, String text, String replacing) {
        if (!site.current()) return false;
        if (replacing!=null && TextEditing.punctuation(text) && pairEnabled())
            return editing.type(site.ic,text,replacing,site);
        return site.ic.commitText(text,1);
    }
    private void emitAction(Runnable r) { outQ.action(r); }

    private boolean writeTracked(InputConnection ic,String text,String replacing) {
        OutputEditor site=new OutputEditor(ic);
        noteOwnEdit();
        // An explicit selection may be overwritten instead of
        // backspaced. Check both sides before touching its receipts.
        EditorDeletion.Snapshot before=(hasSelection || movedInField) && !trail.empty()
                && !secureField && !privacyActive() ? EditorDeletion.local(ic) : null;
        boolean ok = write(site,text,replacing);
        if (!site.current()) return ok;
        if (ok && before!=null) {
            EditorDeletion.Snapshot after=EditorDeletion.read(ic,text.length()+64);
            trail.replace(before,after,text);
            movedInField=after!=null && after.text.length()>after.to;
        }
        if (ok) hasSelection=false;
        return ok;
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
        // A first-choice exit always uses the same ranking. The flag controls
        // next-word suggestions only. Raw and discard exits do not come here.
        final boolean mixed = cur < 0 && candKind == KIND_ENGINE && allowMixed();
        Engine active = engine();
        if (outQ.isEmpty() && (view == null || !view.holding()) && input.equals(candsFor)
                && PinyinCandidates.canConfirm(displayed, cands, input, mixed)
                && active != null && active.current(cands.get(0))) {
            OutputEditor site=new OutputEditor(getCurrentInputConnection());
            onCandidate(0);
            // What follows belongs to the field this word was typed in.
            if (!site.current()) return;
            if (!predict) { cands = new ArrayList<>(); refresh(""); }
            if (then != null) then.run();
            return;
        }
        final String keyboard=mode, raw=input;
        final int shift=mixed ? englishShift() : 0;
        final String in = CodeKeys.query(keyboard,raw), pre = pendingLocal;
        final HabitReceipt habit = continueHabit();
        final int epoch = learningEpoch;
        final boolean learn = allowLearning(), t9 = isT9();
        privateComposition = false;
        final int sess = session, scope=languageEpoch;
        final CommitQueue.Slot slot = outQ.reserve(takeRelocation());
        // 这段到此为止：主线程立即清空，后面的按键属于下一段
        input = ""; clearPicks(); candsFor = ""; afterQuery = null; suggestedPinyin = ""; cur = -1;
        cands = new ArrayList<>();
        ++querySeq;
        if (view != null) view.setT9Syllables(null);
        refresh("");
        worker.execute(new Runnable() {
            public void run() {
                if (sess != session) return;
                final Engine e = engine();
                StringBuilder out = new StringBuilder(pre);
                String rem = in;
                Engine.SelectResult selected = null;
                boolean pickedEnglish=false;
                if (e != null) e.t9 = t9;
                for (int guard = 0; e != null && !rem.isEmpty() && guard < 32; guard++) {
                    List<Engine.Candidate> r = e.query(rem, true);
                    if (r.isEmpty() || r.get(0).consumed == 0) { e.cancelPending(); break; }
                    Engine.Candidate c = r.get(0);
                    if (guard==0 && mixed && !c.prediction && MixedCandidates.rank(raw,e,english(),shift).confirmsInput()) {
                        e.cancelPending();
                        pickedEnglish=true;
                        out.append(raw);
                        rem="";
                        break;
                    }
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
                final boolean english=pickedEnglish;
                final Engine.SelectResult receipt = selected;
                final String text = out.toString();
                main.post(new Runnable() {
                    public void run() {
                        if (sess != session) return;   // 已换了输入框：丢弃
                        final Runnable accepted = english ? englishAccepted(text,habit) : new Runnable() { public void run() {
                            if (receipt == null || !learn || epoch != learningEpoch || !learnOk) return;
                            final LearnedEdit edit=new LearnedEdit(text,text,e);
                            if (!edit.confirmed) return;
                            edit.accept(habit);
                            LocalRecords.changedChinese();
                            boolean current=scope==languageEpoch;
                            onEngine(new Runnable() { public void run() {
                                if (epoch==learningEpoch) {
                                    e.acknowledge(receipt,current);
                                    edit.learned=receipt.learned;
                                }
                            } });
                        } };
                        if (!slot.complete(text,null,accepted)) return;
                        if (!english && scope==languageEpoch && predict && input.isEmpty() && outQ.isEmpty() && candKind == KIND_ENGINE && chinese) showPredictions();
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
        final Engine e = engine();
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
        prepareKeys();
        if (!toolCode.isEmpty()) { drawTool(); return; }
        if (extensionActive()) { drawLanguage(); return; }
        boolean phonetic = !input.isEmpty() && cur < 0 && chinese && !secureField
                && candKind == KIND_ENGINE && !isShape() && !isHand() && engine() != null;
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
            else if (candKind == KIND_HAND_DONE) {
                // This read can open another field, which draws its own row.
                final int field=session;
                emojiForContext(pool);
                if (field!=session) return;
            }
            CandidateRow row = CandidateRow.borrow(simple, simpleHints);
            if ((candKind == KIND_WUBI || candKind == KIND_HAND || candKind == KIND_HAND_DONE && handAlt > 0)
                    && !simple.isEmpty() && !privacyActive() && !secureField
                    && getSharedPreferences("settings", MODE_PRIVATE).getBoolean("symbol_cand", true))
                ShapeCandidates.insertSymbol(row, pool);
            emojiMore = pool.empty() ? java.util.Collections.<String>emptyList()
                    : pool.insert(row, recentFor(false), candKind == KIND_HAND_DONE ? 1 : 2);
            displayed = row;
            if (handGrid != null) view.setHandCandidates(row.labels(), row.hints());
            else view.setState(isStroke() ? StrokeTable.faces(input) : isShape() ? input : enComp ? enWord : "",
                    row.labels(), row.hints(), row.size() == 0 && awaitingCandidates());
            view.setComposeCursor(enComp ? enCur : isShape() && !input.isEmpty() ? cur : -1);
            view.setHighlightFirst(candKind != KIND_EN_PRED && candKind != KIND_EN);
            view.setPrivacy(privacyActive());
            if (shape && view.isMore()) view.showShapeMore();
            if (enComp && view.isMore() && enResult!=null) showLanguageMore(enResult);
            return;
        }
        // 旧行里的英文、补全和表情占位也要一起保留，避免每个按键都经历“先删再插”。
        boolean typing = !input.isEmpty() && engine() != null && !input.equals(candsFor);
        if (typing && !privacyActive() && !view.isMore()) {
            String shown = codes!=null ? codes.show(input) : phonetic ? pinyin.show(input, null, isT9()) : input;
            view.setState(pendingLocal + shown, java.util.Collections.<String>emptyList(), null, true);
            view.setComposeCursor(cur >= 0 ? pendingLocal.length() + (codes!=null ? codes.shown(input,cur) : cur) : -1);
            view.setPrivacy(false);
            return;
        }
        CandidateRow row = PinyinCandidates.row(cands, candsFor, I18n.t("补"));
        if (allowMixed() && !cands.isEmpty() && !cands.get(0).prediction && input.equals(candsFor))
            PinyinCandidates.insertEnglish(row, cands, input, engine(), english(), englishShift());
        EmojiSuggestions pool = new EmojiSuggestions();
        boolean prediction = !cands.isEmpty() && cands.get(0).prediction;
        if (suggestEmoji()) {
            if (prediction) emojiForContext(pool);
            else if (pendingLocal.isEmpty() && input.equals(candsFor)) {
                Engine engine = engine();
                String typed = CodeKeys.query(mode,input);
                boolean single = !isT9() && engine != null && engine.isFullPinyin(typed)
                        && engine.segmentRaw(typed).indexOf('\'') < 0;
                pool.typed(cands, typed, single);
            }
        }
        emojiMore = java.util.Collections.emptyList();
        if (!pool.empty()) {
            List<String> recent = recentFor(false);
            int at = prediction ? 2 : PinyinCandidates.emojiPosition(row, cands, pool, recent,
                    habitAdapt() ? habits.emojiPenalty(1.6) : 1.6);
            if (cands.size() >= 3 && cands.get(2).reserveThird) at = Math.max(3, at);
            emojiMore = pool.insert(row, recent, at);
        }
        String shown = codes!=null ? codes.show(input) : phonetic ? pinyin.show(input, input.equals(candsFor) ? suggestedPinyin : null, isT9()) : input;
        String comp = input.isEmpty() ? "" : pendingLocal + shown;
        if (engine() == null && !input.isEmpty()) comp = (codes!=null ? codes.show(input) : input) + I18n.t("   正在加载词库…");
        addShortcuts(row);
        displayed = row;
        view.setState(comp, row.labels(), row.hints(), row.size() == 0 && comp.isEmpty() && awaitingCandidates());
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
        KeyPredictor keys=KeyModels.select(layout==KeyPredictor.ENGLISH);
        keyState.prepare(keys, layout, keyPrefix(), personalizedKeys() ? habits : null, optEnDict ? english() : null, ShapeResources.wubi());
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
            Engine active=engine();
            if (chinese && active!=null && cur<0 && candKind==KIND_ENGINE && input.equals(candsFor)
                    && !cands.isEmpty() && input.length()==prefix.length())
                mass=active.keyMass(cands.get(0),layout==KeyPredictor.T9);
            if (!chinese && enCur<0 && optEnPredict && optEnDict && !enPrivateSpan && enWord.length()==prefix.length()) {
                if (candKind==KIND_EN_PRED && enWord.isEmpty()) mass=enFirstKeys;
                else if (candKind==KIND_EN && enResult!=null) mass=enResult.prior;
            }
            return KeyPredictor.withWords(prior,mass,layout,prefix.length());
        }
        if (layout == KeyPredictor.T9 || layout == KeyPredictor.WUBI) return prior;
        // 开始加载、推理尚未完成或模型不可用时，沿用轻量前缀统计。
        Engine e = engine();
        if (!chinese) { EnglishEngine g = optEnDict ? english() : null; return g == null ? null : g.nextLetterPrior(prefix); }
        return e == null ? null : e.nextLetterPrior(prefix);
    }

    // ================= 顶栏工具 / 剪贴板 =================

    // —— 展开选词表：按拼音分组的完整候选（"全部" + 开头 k 个音节恰好匹配的词） ——
    // 同一段输入的初排、重排和分组共用一页。切换输入、收起或换编辑框即失效，
    // 即使两次输入文字和分组标签都相同，旧任务也不能覆盖新一页。
    private volatile MorePage morePage;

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
            return PinyinCandidates.labels(g.items, raw);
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
                if (emojiMore.size() > displayed.count(Kind.EMOJI) && suggestEmoji()) {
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
                    if (!active() || engine() != e || requested!=snapshot || groups.get(0).items!=snapshot) return;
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
        Engine e = engine();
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
                String raw = CodeKeys.original(mode, input);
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
                Intent langs=new Intent(this,SettingsActivity.class).putExtra(SettingsTab.EXTRA,SettingsTab.INPUT.id);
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
                    view.showHandMore(handGrid, ShapeResources.readings().hints(handGrid));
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
                else {
                    OutputEditor site=new OutputEditor(editor);
                    if (!commitShape(editor, word, true, true) && site.current()) scheduleHandCommit();
                }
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
                Engine active=engine();
                if (active != null && !source.isEmpty() && active.current(source.get(0)))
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
                else { clips.expire(); view.setClipOff(!clips.enabled()); view.showClipboard(clips); }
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
                qi.putExtra(SettingsTab.EXTRA, SettingsTab.HOME.id);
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
                view.showClipboard(clips);
                break;
        }
    }

    @Override
    public void onClip(int index) {
        anotherEdit();
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || !fieldActive || privacyActive()) return;
        String s=clips.selection(index);
        if (s==null) { view.showClipboard(clips); return; }
        if (freshPaste != null) hidePaste(true);
        insertPlain(ic, s);
        view.hidePanel();
    }

    private ClipboardHistory clips;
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
        applyPrefs(engine());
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
        onEngine(new Runnable() { public void run() { if (engine()!=null) engine().resetSession(field == null ? "" : field.packageName); } });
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
            resources.ensure();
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
        resources.ensure();
    }

    private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
        public void onSharedPreferenceChanged(SharedPreferences p, String key) {
            // SharedPreferences can notify the option keys before REVISION.
            // Let the revision handler finish a disappearing keyboard first.
            if (("neural".equals(key) || "en_predict".equals(key)
                    || "touch_prior".equals(key) || PredictionPrefs.key("en","touch_prior").equals(key))
                    && InputChoices.managed(p) && (!fieldActive || secureField || InputChoices.enabled(p,chinese ? mode : "english")))
                resources.ensure();
            if (InputChoices.REVISION.equals(key)) updateChoices(p,true);
            else if (LanguagePacks.REVISION.equals(key)) {
                if (InputChoices.managed(p)) updateChoices(p,false);
                resources.ensure(); // An English update can leave every option unchanged.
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
                EnglishEngine english=english();
                if (english!=null) DecoderOptions.english(english,p);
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
                if ("habit_clear_epoch".equals(key)) habits=HabitStore.reset(ShurufaIME.this,worker);
                applyPrefs(engine());
                if (fieldActive && chinese && candKind == KIND_ENGINE && !secureField && !input.isEmpty())
                    update(getCurrentInputConnection());
            }
            if ("theme_mode".equals(key) && view != null) view.reloadTheme();
            if ("ui_language".equals(key) && view!=null) { view.reloadTheme(); view.reloadKeys(); }
            if ("clip_max".equals(key) || "clip_ttl".equals(key)) clips.expire();   // 设置页已确认，立即按新规则删除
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
                applyPrefs(engine());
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
                    || ("privacy".equals(key) && clips.enabled())) clipBoundary(privacyActive());
            if (("clip_record".equals(key) && !clips.enabled()) || "clip_clear_epoch".equals(key)) {
                clips.clear();
                if (view != null && view.isClipboard()) view.hidePanel();
            }
        }
    };

    private void loadClips() {
        clips=new ClipboardHistory(this,worker);
        clips.load();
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

    private void captureClip(boolean catchUp) {
        if (!pasteWindow || !fieldActive || clipboard == null || secureField) return;
        boolean history = !privacyActive() && clips.enabled(), quick = pasteAllowed(), code=verificationAllowed();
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
            else if (copied <= after || copied > now || now - copied >= clips.ttl()) return;
            prefs.edit().putLong("clip_after", copied).apply();
            CharSequence t = d.getItemAt(0).coerceToText(this);
            if (!clips.record(t,copied)) return;
            if (view != null && view.isClipboard()) view.showClipboard(clips);
        } catch (RuntimeException ignored) {
            // 权限收回或来源应用无法提供数据时，不再显示上一次的文本。
            hidePaste(false);
        }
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
        HabitStore.detach(habitListener);
        updates.idle();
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
