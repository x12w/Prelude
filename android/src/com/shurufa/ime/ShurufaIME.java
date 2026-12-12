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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 输入法服务：把按键事件交给引擎，把候选/上屏结果交给编辑框。 */
public final class ShurufaIME extends InputMethodService implements KeyboardView.Listener {
    private static volatile Engine shared;         // 进程内共享，避免重复加载词库
    private static volatile String loadError = null;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private KeyboardView view;
    private String input = "";
    private List<Engine.Candidate> cands = new ArrayList<>();
    private boolean chinese = true;
    private boolean fieldPrivacy = false;
    private boolean dirty = false;
    private int querySeq = 0;
    // 输入方式：qwerty 全键拼音 / t9 九键拼音 / wubi 五笔 / hand 手写
    private String mode = "qwerty";
    private static volatile WubiTable wubi;
    private static volatile Handwriting hw;
    private static volatile boolean wubiLoading, hwLoading;
    private static final int KIND_ENGINE = 0, KIND_WUBI = 1, KIND_HAND = 2, KIND_HAND_DONE = 3, KIND_EN = 4, KIND_EN_PRED = 5;
    private static volatile EnglishEngine en;
    private String enWord = "";       // 正在输入的英文单词
    private boolean enAutoSpace = false;
    private String lastHw = "";   // 手写自动上屏的字（用户改选时替换它）
    private final Runnable hwTimeout = new Runnable() {
        public void run() { hwAutoCommit(); }
    };
    private int candKind = KIND_ENGINE;
    private List<String> simple = new ArrayList<>();   // 五笔 / 手写候选
    private List<String> simpleHints = new ArrayList<>();
    private String t9Display = "";

    static File userFile(android.content.Context c) { return new File(c.getFilesDir(), "user.tsv"); }

    static Engine engine() { return shared; }

    @Override
    public void onCreate() {
        super.onCreate();
        loadClips();
        mode = getSharedPreferences("settings", MODE_PRIVATE).getString("mode", "qwerty");
        clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard != null) clipboard.addPrimaryClipChangedListener(clipListener);
        if (shared == null) {
            worker.execute(new Runnable() {
                public void run() { load(); }
            });
        }
    }

    private void load() {
        long t0 = System.currentTimeMillis();
        try {
            Engine e = new Engine();
            e.load(getAssets().open("lexicon.tsv"), getAssets().open("bigram.tsv"));
            e.user.load(userFile(this));
            e.restorePhrases();
            try {
                byte[] model = readAll(getAssets().open("model.onnx"));
                String vocab = new String(readAll(getAssets().open("vocab.txt")), "UTF-8");
                e.neural = new Neural(model, vocab);
            } catch (Throwable nnErr) {
                loadError = "神经模型未加载：" + nnErr.getMessage();
            }
            applyPrefs(e);
            shared = e;
            try {
                EnglishEngine g = new EnglishEngine();
                g.load(getAssets().open("en_words.tsv"), getAssets().open("en_bigram.tsv"));
                g.loadUser(enUserFile(this));
                en = g;
                applyPrefs(e);
            } catch (Throwable enErr) { loadError = "英文词库未加载：" + enErr.getMessage(); }
            final long ms = System.currentTimeMillis() - t0;
            main.post(new Runnable() {
                public void run() { refresh("词库已加载（" + ms + "ms）"); }
            });
        } catch (Throwable err) {
            loadError = "加载失败：" + err;
            main.post(new Runnable() {
                public void run() { refresh(loadError); }
            });
        }
    }

    static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toByteArray();
    }

    private void applyPrefs(Engine e) {
        SharedPreferences p = getSharedPreferences("settings", MODE_PRIVATE);
        e.privacy = p.getBoolean("privacy", false) || fieldPrivacy;
        e.alpha = p.getBoolean("neural", true) ? 0.3 : 0.0;
        e.correction = p.getBoolean("correction", true);
        EnglishEngine g = en;
        if (g != null) { g.privacy = e.privacy; g.correction = e.correction; }
    }

    @Override
    public View onCreateInputView() {
        view = new KeyboardView(this, this);
        view.setChinese(chinese);
        view.setMode(mode);
        refresh(shared == null ? "正在加载词库…" : "");
        return view;
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        int cls = info.inputType & InputType.TYPE_MASK_CLASS;
        int var = info.inputType & InputType.TYPE_MASK_VARIATION;
        boolean password = (cls == InputType.TYPE_CLASS_TEXT && (var == InputType.TYPE_TEXT_VARIATION_PASSWORD
                || var == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || var == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
                || (cls == InputType.TYPE_CLASS_NUMBER && var == InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        // 隐私：密码框、应用要求不学习（如无痕模式）时自动开启
        fieldPrivacy = password || (info.imeOptions & 0x1000000 /* IME_FLAG_NO_PERSONALIZED_LEARNING (API 26) */) != 0;
        boolean wantChinese = !(password || cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE
                || var == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS || var == InputType.TYPE_TEXT_VARIATION_URI);
        chinese = wantChinese;
        mode = getSharedPreferences("settings", MODE_PRIVATE).getString("mode", "qwerty");
        ensureModeData();
        if (view != null) { view.setChinese(chinese); view.setMode(mode); view.hidePanel(); view.clearInk(); }
        simple = new ArrayList<>();
        candKind = KIND_ENGINE;
        t9Display = "";
        enWord = "";
        enAutoSpace = false;
        if (!clipFile().exists()) clips.clear(); // 设置页清空过
        input = "";
        Engine e = shared;
        if (e != null) {
            applyPrefs(e);
            e.setScene(info.packageName);
            e.cancelPending();
        }
        refresh(fieldPrivacy ? "隐私模式：本次输入不学习" : "");
    }

    @Override
    public void onFinishInput() {
        super.onFinishInput();
        input = "";
        cands = new ArrayList<>();
        saveIfDirty();
    }

    private void saveIfDirty() {
        final Engine e = shared;
        if (e == null || !dirty) return;
        dirty = false;
        worker.execute(new Runnable() {
            public void run() {
                try { e.user.save(userFile(ShurufaIME.this)); } catch (Exception ignored) { }
                EnglishEngine g = en;
                if (g != null) try { g.save(enUserFile(ShurufaIME.this)); } catch (Exception ignored) { }
            }
        });
    }

    // ================= 按键 =================

    @Override
    public void onKey(String code) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        Engine e = shared;
        if (!chinese && englishKey(ic, code)) return;
        if (code.equals("'") && chinese && !input.isEmpty() && !isWubi()) code = "SEP";
        if (candKind == KIND_HAND_DONE && !code.equals("HW_DOWN")) { candKind = KIND_ENGINE; simple = new ArrayList<>(); }
        if (code.startsWith("PY:")) { lockT9Syllable(ic, code.substring(3)); return; }
        if (code.length() == 2 && code.charAt(0) == 'T' && Character.isDigit(code.charAt(1))) { t9Key(ic, code.charAt(1)); return; }
        switch (code) {
            case "CLEAR":
                input = "";
                if (e != null) e.cancelPending();
                ic.setComposingText("", 1);
                ic.finishComposingText();
                simple = new ArrayList<>();
                cands = new ArrayList<>();
                if (view != null) { view.clearInk(); view.setT9Syllables(null); }
                refresh("");
                return;
            case "HW_DOWN":
                main.removeCallbacks(hwTimeout);
                return;
            case "LANG":
                if (!input.isEmpty()) commitRaw(ic);
                chinese = !chinese;
                view.setChinese(chinese);
                simple = new ArrayList<>();
                candKind = KIND_ENGINE;
                if (!chinese) enMaybeCapitalize(ic);
                refresh(chinese ? "中文" : "English");
                return;
            case "SHIFT":
                view.toggleShift();
                return;
            case "SYM":
                view.showSymbols();
                return;
            case "DEL":
                if (isHand() && view.undoStroke()) return;
                if (isT9() && input.endsWith("'") && input.length() >= 2 && Character.isLetter(input.charAt(input.length() - 2))) {
                    // 删除已选定的拼音：还原成数字
                    int st = input.length() - 1;
                    while (st > 0 && Character.isLetter(input.charAt(st - 1))) st--;
                    input = input.substring(0, st) + Engine.toT9(input.substring(st, input.length() - 1));
                    update(ic);
                    return;
                }
                if (!input.isEmpty()) {
                    input = input.substring(0, input.length() - 1);
                    if (isWubi()) { wubiRequery(ic); return; }
                    if (input.isEmpty() && e != null) e.cancelPending();
                    update(ic);
                } else {
                    ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL));
                    ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL));
                    if (!cands.isEmpty() && cands.get(0).prediction) { cands = new ArrayList<>(); refresh(""); }
                }
                return;
            case "SPACE":
                if ((candKind == KIND_WUBI || candKind == KIND_HAND) && !simple.isEmpty() && (isWubi() ? !input.isEmpty() : isHand())) { commitSimple(ic, 0, true); return; }
                if (isWubi() && !input.isEmpty()) { onKey("CLEAR"); return; }
                if (!input.isEmpty()) { if (!cands.isEmpty()) onCandidate(0); else commitRaw(ic); }
                else ic.commitText(" ", 1);
                return;
            case "ENTER":
                if (!input.isEmpty()) { commitRaw(ic); return; }
                EditorInfo ei = getCurrentInputEditorInfo();
                int action = ei == null ? EditorInfo.IME_ACTION_NONE : ei.imeOptions & EditorInfo.IME_MASK_ACTION;
                if (ei != null && (ei.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0
                        && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
                    ic.performEditorAction(action);
                } else {
                    ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
                    ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER));
                }
                return;
            case "SEP":
                if (!input.isEmpty() && !input.endsWith("'")) { input += "'"; update(ic); }
                return;
        }
        if (code.length() == 1 && Character.isLetter(code.charAt(0)) && code.charAt(0) < 128) {
            if (!chinese) {
                ic.commitText(code, 1);
                if (view.isShift()) view.toggleShift();
                return;
            }
            if (isWubi()) { wubiKey(ic, code.toLowerCase()); return; }
            if (e == null) { refresh(loadError != null ? loadError : "正在加载词库…"); return; }
            if (input.isEmpty()) {
                // 新的一段输入：读取光标前文本作为上文（前缀文本）
                CharSequence before = ic.getTextBeforeCursor(32, 0);
                e.setContext(before == null ? "" : before.toString());
            }
            input += code;
            update(ic);
            return;
        }
        // 标点
        if ((candKind == KIND_WUBI || candKind == KIND_HAND) && !simple.isEmpty() && (!input.isEmpty() || isHand())) commitSimple(ic, 0, false);
        else if (isWubi() && !input.isEmpty()) { input = ""; ic.setComposingText("", 1); ic.finishComposingText(); }
        else if (!input.isEmpty() && !cands.isEmpty()) onCandidate(0);
        else if (!input.isEmpty()) commitRaw(ic);
        ic.commitText(code, 1);
        if (e != null) e.commitText(code);
        cands = new ArrayList<>();
        simple = new ArrayList<>();
        if (view != null) view.clearInk();
        refresh("");
    }

    // ================= 英文 =================

    static File enUserFile(android.content.Context c) { return new File(c.getFilesDir(), "en_user.tsv"); }
    static EnglishEngine english() { return en; }

    /** 英文模式下处理按键；返回 false 表示交给通用逻辑（功能键等） */
    private boolean englishKey(InputConnection ic, String code) {
        EnglishEngine g = en;
        boolean letter = code.length() == 1 && (Character.isLetter(code.charAt(0)) || (code.equals("'") && !enWord.isEmpty())) && code.charAt(0) < 128;
        if (letter) {
            if (view.isShift()) view.toggleShift();
            if (g == null) { ic.commitText(code, 1); return true; }
            enAutoSpace = false;
            enWord += code;
            ic.setComposingText(enWord, 1);
            enSuggest();
            return true;
        }
        switch (code) {
            case "DEL":
                enAutoSpace = false;
                if (enWord.isEmpty()) {
                    if (candKind == KIND_EN_PRED) { simple = new ArrayList<>(); candKind = KIND_ENGINE; refresh(""); }
                    return false;
                }
                enWord = enWord.substring(0, enWord.length() - 1);
                ic.setComposingText(enWord, 1);
                if (enWord.isEmpty()) { ic.finishComposingText(); simple = new ArrayList<>(); candKind = KIND_ENGINE; refresh(""); }
                else enSuggest();
                return true;
            case "SPACE":
                if (!enWord.isEmpty()) { enCommit(ic, simple.isEmpty() ? enWord : simple.get(0), true); return true; }
                ic.commitText(" ", 1);
                enAutoSpace = false;
                enMaybeCapitalize(ic);
                return true;
            case "LANG": case "ENTER":
                if (!enWord.isEmpty()) enCommit(ic, enWord, false);
                return false;
            case "SHIFT": case "SYM": case "CLEAR": case "HW_DOWN":
                return false;
        }
        if (code.length() > 2) return false;
        // 标点：先按空格规则上屏当前单词（含自动改正），吃掉自动加的空格
        if (!enWord.isEmpty()) enCommit(ic, simple.isEmpty() ? enWord : simple.get(0), false);
        else if (enAutoSpace && ".,?!;:".contains(code)) {
            CharSequence b = ic.getTextBeforeCursor(1, 0);
            if (b != null && b.toString().equals(" ")) ic.deleteSurroundingText(1, 0);
        }
        ic.commitText(code, 1);
        enAutoSpace = false;
        simple = new ArrayList<>();
        candKind = KIND_ENGINE;
        refresh("");
        return true;
    }

    private String enPrevWord(InputConnection ic) {
        CharSequence b = ic.getTextBeforeCursor(48, 0);
        if (b == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("([A-Za-z']+)[\\s]*$").matcher(b.toString());
        return m.find() ? m.group(1).toLowerCase() : null;
    }

    /** 候选：第一个是空格要上屏的词（自动改正结果或原词） */
    private void enSuggest() {
        EnglishEngine g = en;
        InputConnection ic = getCurrentInputConnection();
        if (g == null || ic == null) return;
        String prev = enPrevWord(ic);
        String ac = g.autoCorrect(enWord, prev);
        ArrayList<String> out = new ArrayList<>();
        ArrayList<String> hints = new ArrayList<>();
        if (ac != null) out.add(EnglishEngine.matchCase(enWord, ac));
        out.add(enWord);
        for (EnglishEngine.Suggestion sg : g.suggest(enWord, prev, 12)) {
            String w = EnglishEngine.matchCase(enWord, sg.word);
            if (!out.contains(w) && !w.equalsIgnoreCase(enWord)) out.add(w);
        }
        for (String w : out) hints.add("");
        simple = out;
        simpleHints = hints;
        candKind = KIND_EN;
        refresh("");
    }

    private void enCommit(InputConnection ic, String w, boolean space) {
        EnglishEngine g = en;
        String prev = enPrevWord(ic);
        ic.commitText(w, 1);
        if (g != null) { synchronized (g) { g.learn(prev, w); } dirty = true; }
        enWord = "";
        if (space) { ic.commitText(" ", 1); enAutoSpace = true; }
        enPredict(w);
    }

    private void enPredict(String last) {
        EnglishEngine g = en;
        simple = new ArrayList<>();
        simpleHints = new ArrayList<>();
        candKind = KIND_ENGINE;
        if (g != null && last != null && enAutoSpace) {
            for (String w : g.predict(last.toLowerCase(), 10)) simple.add(w.equals("i") ? "I" : w);
            if (!simple.isEmpty()) candKind = KIND_EN_PRED;
        }
        refresh("");
    }

    /** 句首自动大写 */
    private void enMaybeCapitalize(InputConnection ic) {
        EditorInfo ei = getCurrentInputEditorInfo();
        if (ei == null || (ei.inputType & InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) == 0 || view == null) return;
        CharSequence b = ic.getTextBeforeCursor(3, 0);
        String t = b == null ? "" : b.toString();
        boolean start = t.trim().isEmpty() || t.matches(".*[.!?]\\s+$");
        if (start != view.isShift()) view.toggleShift();
    }

    private boolean isT9() { return chinese && mode.equals("t9"); }
    private boolean isWubi() { return chinese && mode.equals("wubi"); }
    private boolean isHand() { return chinese && mode.equals("hand"); }

    private void ensureModeData() {
        if (mode.equals("wubi") && wubi == null && !wubiLoading) {
            wubiLoading = true;
            worker.execute(new Runnable() {
                public void run() {
                    try { WubiTable t = new WubiTable(); t.load(getAssets().open("wubi.tsv")); wubi = t; }
                    catch (Throwable err) { loadError = "五笔码表加载失败：" + err; }
                    wubiLoading = false;
                }
            });
        }
        if (mode.equals("hand") && hw == null && !hwLoading) {
            hwLoading = true;
            worker.execute(new Runnable() {
                public void run() {
                    try { Handwriting h = new Handwriting(); h.load(getAssets().open("hw.bin")); hw = h; }
                    catch (Throwable err) { loadError = "手写模型加载失败：" + err; }
                    hwLoading = false;
                }
            });
        }
    }

    // ================= 九键 =================

    private void t9Key(InputConnection ic, char d) {
        Engine e = shared;
        if (e == null) { refresh(loadError != null ? loadError : "正在加载词库…"); return; }
        if (d == '1') { if (!input.isEmpty() && !input.endsWith("'")) { input += "'"; update(ic); } return; }
        if (input.isEmpty()) {
            CharSequence before = ic.getTextBeforeCursor(32, 0);
            e.setContext(before == null ? "" : before.toString());
        }
        input += d;
        update(ic);
    }

    /** 选定左侧拼音：把对应的数字换成字母并加分隔 */
    private void lockT9Syllable(InputConnection ic, String syl) {
        Engine e = shared;
        if (e == null || input.isEmpty()) return;
        int[] span = new int[1];
        synchronized (e) { e.t9 = true; e.t9Syllables(input, span); }
        int st = span[0];
        int en = Math.min(input.length(), st + syl.length());
        String rest = input.substring(en);
        input = input.substring(0, st) + syl + (rest.startsWith("'") ? "" : "'") + rest;
        update(ic);
    }

    // ================= 五笔 =================

    private void wubiKey(InputConnection ic, String L) {
        WubiTable t = wubi;
        if (t == null) { ensureModeData(); refresh("正在加载五笔码表…"); return; }
        String next = input + L;
        if (input.length() >= 4 || !t.hasPrefix(next)) {
            // 第五码或空码：先上屏当前首选，再以这个键开始新的编码
            if (!input.isEmpty() && !simple.isEmpty()) commitSimple(ic, 0, false);
            input = "";
            next = L;
            if (!t.hasPrefix(next)) { ic.setComposingText("", 1); ic.finishComposingText(); refresh(""); return; }
        }
        input = next;
        List<WubiTable.Item> items = t.lookup(input, 40);
        simple = new ArrayList<>();
        simpleHints = new ArrayList<>();
        for (WubiTable.Item it : items) { simple.add(it.text); simpleHints.add(it.rest); }
        candKind = KIND_WUBI;
        if (input.length() == 4 && t.exactCount(input) == 1) { commitSimple(ic, 0, true); return; }
        ic.setComposingText(input, 1);
        refresh("");
    }

    private void wubiRequery(InputConnection ic) {
        WubiTable t = wubi;
        simple = new ArrayList<>();
        simpleHints = new ArrayList<>();
        if (t != null && !input.isEmpty()) for (WubiTable.Item it : t.lookup(input, 40)) { simple.add(it.text); simpleHints.add(it.rest); }
        candKind = KIND_WUBI;
        ic.setComposingText(input, 1);
        if (input.isEmpty()) ic.finishComposingText();
        refresh("");
    }

    /** 上屏五笔 / 手写候选，并给出联想 */
    private void commitSimple(InputConnection ic, int i, boolean predict) {
        main.removeCallbacks(hwTimeout);
        if (i >= simple.size()) return;
        String text = simple.get(i);
        ic.commitText(text, 1);
        Engine e = shared;
        if (e != null) {
            synchronized (e) {
                if (input.isEmpty() || isWubi()) {
                    CharSequence before = ic.getTextBeforeCursor(32, 0);
                    e.setContext(before == null ? "" : before.toString());
                }
            }
            dirty = true;
        }
        input = "";
        simple = new ArrayList<>();
        simpleHints = new ArrayList<>();
        if (isHand() && view != null) view.clearInk();
        candKind = KIND_ENGINE;
        if (predict && e != null) showPredictions();
        else { cands = new ArrayList<>(); refresh(""); }
    }

    // ================= 手写 =================

    @Override
    public void onStrokes(final List<float[]> strokes, final float side) {
        main.removeCallbacks(hwTimeout);
        final Handwriting h = hw;
        if (h == null) { ensureModeData(); refresh("正在加载手写模型…"); return; }
        if (strokes.isEmpty()) { simple = new ArrayList<>(); candKind = KIND_ENGINE; refresh(""); return; }
        InputConnection ic = getCurrentInputConnection();
        CharSequence before = ic == null ? null : ic.getTextBeforeCursor(10, 0);
        final String ctx = before == null ? "" : before.toString();
        final Engine e = shared;
        final int seq = ++querySeq;
        worker.execute(new Runnable() {
            public void run() {
                final List<Handwriting.Result> r = h.classify(Handwriting.centerX(strokes, side), side, side, 30);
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
                main.post(new Runnable() {
                    public void run() {
                        if (seq != querySeq) return;
                        simple = out;
                        simpleHints = new ArrayList<>();
                        candKind = KIND_HAND;
                        cands = new ArrayList<>();
                        refresh("");
                        main.removeCallbacks(hwTimeout);
                        main.postDelayed(hwTimeout, getSharedPreferences("settings", MODE_PRIVATE).getInt("hw_delay", 800));
                    }
                });
            }
        });
    }

    static final double HW_LM_WEIGHT = 0.2;

    /** 停笔超时：首选上屏、清空书写板，候选保留以便改选 */
    private void hwAutoCommit() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || candKind != KIND_HAND || simple.isEmpty() || !isHand()) return;
        lastHw = simple.get(0);
        ic.commitText(lastHw, 1);
        Engine e = shared;
        if (e != null) synchronized (e) { e.commitText(lastHw); }
        dirty = true;
        if (view != null) view.clearInk();
        candKind = KIND_HAND_DONE;
        refresh("");
    }

    /** 用户改选了自动上屏的字：替换掉它 */
    private void replaceHw(InputConnection ic, int index) {
        if (index >= simple.size()) return;
        String pick = simple.get(index);
        CharSequence before = ic.getTextBeforeCursor(lastHw.length(), 0);
        if (before != null && before.toString().equals(lastHw)) ic.deleteSurroundingText(lastHw.length(), 0);
        ic.commitText(pick, 1);
        Engine e = shared;
        if (e != null) synchronized (e) {
            CharSequence ctx = ic.getTextBeforeCursor(32, 0);
            e.setContext(ctx == null ? "" : ctx.toString());
        }
        lastHw = pick;
        simple = new ArrayList<>();
        candKind = KIND_ENGINE;
        if (e != null) showPredictions(); else refresh("");
    }

    private void commitRaw(InputConnection ic) {
        Engine e = shared;
        String shown = isT9() && !t9Display.isEmpty() ? t9Display : input;
        String text = (e == null ? "" : e.pendingText()) + shown.replace("'", "");
        simple = new ArrayList<>();
        candKind = KIND_ENGINE;
        t9Display = "";
        if (view != null) view.setT9Syllables(null);
        ic.commitText(text, 1);
        if (e != null) e.cancelPending();
        input = "";
        cands = new ArrayList<>();
        refresh("");
    }

    private void update(final InputConnection ic) {
        final Engine e = shared;
        final String in = input;
        final String pend = e == null ? "" : e.pendingText();
        final boolean t9 = isT9();
        candKind = KIND_ENGINE;
        if (!t9) { ic.setComposingText(pend + in.replace("'", ""), 1); t9Display = ""; }
        if (in.isEmpty()) {
            t9Display = "";
            if (view != null) view.setT9Syllables(null);
            ic.finishComposingText();
            ic.commitText("", 1);
            cands = new ArrayList<>();
            refresh("");
            return;
        }
        final int seq = ++querySeq;
        worker.execute(new Runnable() {
            public void run() {
                long t = System.nanoTime();
                final List<Engine.Candidate> r;
                final List<String> syl;
                String disp = "";
                synchronized (e) {
                    e.t9 = t9;
                    r = e.query(in);
                    syl = t9 ? e.t9Syllables(in, new int[1]) : null;
                    if (!r.isEmpty()) {
                        Engine.Candidate top = r.get(0);
                        disp = e.pinyinOf(top);
                        if (top.consumed < in.length()) disp += "'" + in.substring(top.consumed).replaceAll("^'+", "");
                    } else disp = in;
                }
                final String display = disp;
                final long ms = (System.nanoTime() - t) / 1000000;
                main.post(new Runnable() {
                    public void run() {
                        if (seq != querySeq) return; // 已有更新的输入
                        cands = r;
                        // 自动分词：输入行显示首选候选的拼音切分（由历史和上文决定）
                        t9Display = display;
                        if (t9) {
                            ic.setComposingText(pend + display.replace("'", ""), 1);
                            if (view != null) view.setT9Syllables(syl);
                        }
                        refresh(ms + "ms");
                    }
                });
            }
        });
    }

    @Override
    public void onCandidate(int index) {
        final InputConnection ic = getCurrentInputConnection();
        if (ic != null && candKind == KIND_HAND_DONE) { replaceHw(ic, index); return; }
        if (ic != null && candKind == KIND_EN && index < simple.size()) { enCommit(ic, simple.get(index), true); return; }
        if (ic != null && candKind == KIND_EN_PRED && index < simple.size()) { enAutoSpace = true; enCommit(ic, simple.get(index), true); return; }
        if (ic != null && candKind != KIND_ENGINE) { commitSimple(ic, index, true); return; }
        final Engine e = shared;
        if (ic == null || e == null || index >= cands.size()) return;
        Engine.Candidate c = cands.get(index);
        if (c.prediction) {
            ic.commitText(c.text, 1);
            synchronized (e) { e.commitText(c.text); }
            dirty = true;
            showPredictions();
            return;
        }
        Engine.SelectResult r;
        synchronized (e) { r = e.select(input, c); }
        if (r.commit != null) {
            ic.commitText(r.commit, 1);
            input = "";
            dirty = true;
            showPredictions();
        } else {
            input = r.remaining;
            update(ic);
        }
    }

    private void showPredictions() {
        final Engine e = shared;
        candKind = KIND_ENGINE;
        if (view != null) view.setT9Syllables(null);
        final int seq = ++querySeq;
        cands = new ArrayList<>();
        refresh("");
        worker.execute(new Runnable() {
            public void run() {
                final List<Engine.Candidate> p;
                synchronized (e) { p = e.predictNext(12); }
                main.post(new Runnable() {
                    public void run() {
                        if (seq != querySeq || !input.isEmpty()) return;
                        cands = p;
                        refresh(p.isEmpty() ? "" : "联想");
                    }
                });
            }
        });
    }

    private void refresh(String status) {
        if (view == null) return;
        if (candKind != KIND_ENGINE) {
            view.setState(isWubi() ? input : "", simple, simpleHints);
            view.setHighlightFirst(candKind != KIND_EN_PRED);
            view.setPrivacy(privacyActive());
            return;
        }
        ArrayList<String> labels = new ArrayList<>();
        for (Engine.Candidate c : cands) labels.add(c.text);
        String shown = !t9Display.isEmpty() ? t9Display : input;
        String comp = input.isEmpty() ? "" : (shared == null ? "" : shared.pendingText()) + shown;
        if (shared == null && !input.isEmpty()) comp = input + "   正在加载词库…";
        view.setState(comp, labels);
        view.setHighlightFirst(true);
        view.setPrivacy(privacyActive());
    }

    private boolean privacyActive() {
        return fieldPrivacy || getSharedPreferences("settings", MODE_PRIVATE).getBoolean("privacy", false);
    }

    @Override
    public float[] keyPrior() {
        Engine e = shared;
        if (!chinese) { EnglishEngine g = en; return g == null ? null : g.nextLetterPrior(enWord); }
        return e == null || !mode.equals("qwerty") ? null : e.nextLetterPrior(input);
    }

    // ================= 顶栏工具 / 剪贴板 =================

    @Override
    public void onTool(String tool) {
        if (tool.startsWith("mode:")) {
            InputConnection ic = getCurrentInputConnection();
            if (ic != null && !input.isEmpty()) onKey("CLEAR");
            mode = tool.substring(5);
            getSharedPreferences("settings", MODE_PRIVATE).edit().putString("mode", mode).apply();
            ensureModeData();
            if (!chinese) { chinese = true; view.setChinese(true); }
            view.setMode(mode);
            view.hidePanel();
            simple = new ArrayList<>();
            candKind = KIND_ENGINE;
            refresh("");
            return;
        }
        switch (tool) {
            case "hide":
                requestHideSelf(0);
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
                if (shared != null) applyPrefs(shared);
                refresh("");
                break;
            }
            case "clipboard":
                if (view.isClipboard()) view.hidePanel();
                else { captureClip(); view.showClipboard(clips); }
                break;
            case "symbols":
                if (view.isSymbols()) view.hidePanel(); else view.showSymbols();
                break;
            case "mode":
                if (view.isModes()) view.hidePanel(); else view.showModes();
                break;
            case "clip_clear":
                clips.clear();
                saveClips();
                view.showClipboard(clips);
                break;
        }
    }

    @Override
    public void onClip(int index) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || index >= clips.size()) return;
        String s = clips.get(index);
        ic.commitText(s, 1);
        view.hidePanel();
    }

    private final ArrayList<String> clips = new ArrayList<>();
    private ClipboardManager clipboard;
    private final ClipboardManager.OnPrimaryClipChangedListener clipListener = new ClipboardManager.OnPrimaryClipChangedListener() {
        public void onPrimaryClipChanged() { captureClip(); }
    };

    private File clipFile() { return new File(getFilesDir(), "clips.txt"); }

    /** 记录当前剪贴板（隐私模式下不记录；最多 30 条，重复的移到最前） */
    private void captureClip() {
        if (clipboard == null || privacyActive() || !getSharedPreferences("settings", MODE_PRIVATE).getBoolean("clip_record", true)) return;
        try {
            ClipData d = clipboard.getPrimaryClip();
            if (d == null || d.getItemCount() == 0) return;
            CharSequence t = d.getItemAt(0).coerceToText(this);
            if (t == null) return;
            String s = t.toString().trim();
            if (s.isEmpty() || s.length() > 5000) return;
            clips.remove(s);
            clips.add(0, s);
            while (clips.size() > 30) clips.remove(clips.size() - 1);
            saveClips();
        } catch (SecurityException ignored) {
            // 非当前输入法时系统不允许读剪贴板
        }
    }

    private void saveClips() {
        final ArrayList<String> copy = new ArrayList<>(clips);
        worker.execute(new Runnable() {
            public void run() {
                try {
                    java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(clipFile()), "UTF-8");
                    for (String c : copy) w.write(c.replace("\\", "\\\\").replace("\n", "\\n") + "\n");
                    w.close();
                } catch (Exception ignored) { }
            }
        });
    }

    private void loadClips() {
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(clipFile()), "UTF-8"));
            String l;
            while ((l = r.readLine()) != null) {
                StringBuilder b = new StringBuilder();
                for (int i = 0; i < l.length(); i++) {
                    char c = l.charAt(i);
                    if (c == '\\' && i + 1 < l.length()) { char n = l.charAt(++i); b.append(n == 'n' ? '\n' : n); }
                    else b.append(c);
                }
                if (b.length() > 0) clips.add(b.toString());
            }
            r.close();
        } catch (Exception ignored) { }
    }

    @Override
    public void onDestroy() {
        if (clipboard != null) clipboard.removePrimaryClipChangedListener(clipListener);
        saveIfDirty();
        worker.shutdown();
        super.onDestroy();
    }
}
