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

    static File userFile(android.content.Context c) { return new File(c.getFilesDir(), "user.tsv"); }

    static Engine engine() { return shared; }

    @Override
    public void onCreate() {
        super.onCreate();
        loadClips();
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
    }

    @Override
    public View onCreateInputView() {
        view = new KeyboardView(this, this);
        view.setChinese(chinese);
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
        if (view != null) { view.setChinese(chinese); view.hidePanel(); }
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
            }
        });
    }

    // ================= 按键 =================

    @Override
    public void onKey(String code) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        Engine e = shared;
        switch (code) {
            case "LANG":
                if (!input.isEmpty()) commitRaw(ic);
                chinese = !chinese;
                view.setChinese(chinese);
                refresh(chinese ? "中文" : "English");
                return;
            case "SHIFT":
                view.toggleShift();
                return;
            case "SYM":
                view.showSymbols();
                return;
            case "DEL":
                if (!input.isEmpty()) {
                    input = input.substring(0, input.length() - 1);
                    if (input.isEmpty() && e != null) e.cancelPending();
                    update(ic);
                } else {
                    ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL));
                    ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL));
                    if (!cands.isEmpty() && cands.get(0).prediction) { cands = new ArrayList<>(); refresh(""); }
                }
                return;
            case "SPACE":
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
        if (!input.isEmpty() && !cands.isEmpty()) onCandidate(0);
        else if (!input.isEmpty()) commitRaw(ic);
        ic.commitText(code, 1);
        if (e != null) e.commitText(code);
        cands = new ArrayList<>();
        refresh("");
    }

    private void commitRaw(InputConnection ic) {
        Engine e = shared;
        String text = (e == null ? "" : e.pendingText()) + input.replace("'", "");
        ic.commitText(text, 1);
        if (e != null) e.cancelPending();
        input = "";
        cands = new ArrayList<>();
        refresh("");
    }

    private void update(final InputConnection ic) {
        final Engine e = shared;
        final String in = input;
        String pend = e == null ? "" : e.pendingText();
        ic.setComposingText(pend + in.replace("'", ""), 1);
        if (in.isEmpty()) {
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
                synchronized (e) { r = e.query(in); }
                final long ms = (System.nanoTime() - t) / 1000000;
                main.post(new Runnable() {
                    public void run() {
                        if (seq != querySeq) return; // 已有更新的输入
                        cands = r;
                        refresh(ms + "ms");
                    }
                });
            }
        });
    }

    @Override
    public void onCandidate(int index) {
        final InputConnection ic = getCurrentInputConnection();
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
        ArrayList<String> labels = new ArrayList<>();
        for (Engine.Candidate c : cands) labels.add(c.text);
        String comp = input.isEmpty() ? "" : (shared == null ? "" : shared.pendingText()) + input;
        if (shared == null && !input.isEmpty()) comp = input + "   正在加载词库…";
        view.setState(comp, labels);
        view.setPrivacy(privacyActive());
    }

    private boolean privacyActive() {
        return fieldPrivacy || getSharedPreferences("settings", MODE_PRIVATE).getBoolean("privacy", false);
    }

    @Override
    public float[] keyPrior() {
        Engine e = shared;
        return e == null ? null : e.nextLetterPrior(input);
    }

    // ================= 顶栏工具 / 剪贴板 =================

    @Override
    public void onTool(String tool) {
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
        if (clipboard == null || privacyActive()) return;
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
