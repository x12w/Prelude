package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 复用正式键盘的触摸、按键反馈和候选栏，所有试打文本只流向页面内的 TextView。 */
final class KeyboardTrial implements KeyboardView.Listener {
    interface Host {
        void chooseKeyboard();
        void switchKeyboard(String mode);
    }
    interface Observer { void typed(String text, boolean composing); }
    private Observer observer;
    void observe(Observer observer) { this.observer = observer; }

    private final Host host;
    private final PreludeUi ui;
    final KeyboardView keys;
    private final TrialText output;
    final KeyboardDock dock;
    private final TrialTyping typing;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PinyinLine pinyin;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private TrialTyping.Result shown = new TrialTyping.Result();
    private String active, lastChinese = "qwerty";
    private boolean viaLanguageKey;
    private volatile boolean closed;
    private final Runnable expireUndo=new Runnable() { public void run() {
        if (!canUndoDelete()) { shown.recovery=null; keys.expireDeletePreview(); }
        if (!closed) worker.execute(new Runnable() { public void run() { typing.expireUndo(); } });
    } };
    private int sequence;
    private String hint;

    KeyboardTrial(PreludeUi ui, TrialText output, Host host) {
        this.host = host;
        this.ui = ui;
        this.output = output;
        Context c = ui.ctx;
        SharedPreferences prefs = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        typing = new TrialTyping(c.getApplicationContext(), prefs.getBoolean("correction", true));
        keys = new KeyboardView(c, this);
        pinyin = new PinyinLine(main, new Runnable() {
            public void run() { keys.setComposingOnly(shown.prefix+pinyin.text()); }
        });
        keys.setTrial();
        keys.setFeedback(prefs.getInt("vib", 2), prefs.getInt("vib_mode", 0), prefs.getBoolean("key_sound", false));
        keys.reloadSkin();
        dock = new KeyboardDock(c, keys, KeyboardSize.DEFAULT);
        lastChinese = prefs.getString("mode", "qwerty");
        TrialText.attach(output,new TrialText.Pick() {
            public void at(int index) { send("TEXT_AT:"+index,null); }
        });
        output.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { dock.setVisibility(View.VISIBLE); output.setHint(hint); }
        });
    }

    void setPrimary(String mode) { lastChinese = mode; }

    void setHint(String next) {
        hint = next;
        output.setHint(next);
    }

    void clear() {
        keys.hidePanel();
        keys.clearInk();
        output.present("",0);
        send("RESET", null);
    }

    void close() {
        closed = true;
        observer = null;
        keys.cancelTouch();
        pinyin.clear();
        main.removeCallbacksAndMessages(null);
        worker.shutdownNow();
    }

    void show(KeyboardLayout page) {
        boolean changed = !page.mode.equals(active);
        if (dock.getVisibility() != View.VISIBLE) {
            dock.setVisibility(View.VISIBLE);
            output.setHint(hint);
        }
        if (changed) {
            keys.hidePanel();
            keys.clearInk();
            if (!page.mode.equals("english")) lastChinese = page.mode;
            active = page.mode;
            send("MODE:" + active, null);
        }
        if (viaLanguageKey) page = keys.alignedLayout(page);
        else keys.clearSwitchKey();
        viaLanguageKey = false;
        keys.showDraft(page);
        dock.setSize(page.size);
    }

    private void send(final String key, final List<float[]> strokes) {
        if (closed) return;
        pinyin.cancel();
        final int ticket = ++sequence;
        final TrialTyping.Result visible = shown;
        final long pressedAt=android.os.SystemClock.uptimeMillis();
        worker.execute(new Runnable() {
            public void run() {
                if (closed) return;
                try {
                    final TrialTyping.Result next = typing.input(key, visible, strokes,pressedAt);
                    main.post(new Runnable() { public void run() {
                        if (closed || ticket != sequence) return;
                        if (!shown.prefix.equals(next.prefix)) pinyin.clear();
                        shown = next;
                        main.removeCallbacks(expireUndo);
                        if (next.undoAt>=0) main.postAtTime(expireUndo,next.undoAt+DeleteSwipe.RECOVER_MS);
                        if (next.restoreInk!=null) keys.setTrialInk(next.restoreInk);
                        output.present(next.text,next.textCaret);
                        String line = next.englishSuffix.isEmpty() ? next.composing : next.englishSuffix;
                        if (next.pinyinInput.isEmpty() || next.codes != null || next.caret >= 0) pinyin.clear();
                        else line = pinyin.show(next.pinyinInput, line, next.t9);
                        if (next.strokeCount > 0) keys.setHandCandidates(next.labels, next.hints);
                        else keys.setState(next.prefix+line, next.displayLabels(), next.hints);
                        keys.setHighlightFirst(next.englishSuffix.isEmpty());
                        if (keys.isMore()) {
                            if (next.labels.isEmpty() || next.pinyinInput.isEmpty() && next.language==null && !next.shape()) keys.hidePanel();
                            else expand(next);
                        }
                        keys.setComposeCursor(next.caret<0 ? -1 : next.caret+next.prefix.length());
                        keys.setT9Syllables(next.syllables);
                        keys.setCodeOpen(next.codes==null ? "" : next.codes.openAt(next.keys,next.draftAt));
                        if (next.labels.isEmpty()) keys.showToolsNow();
                        if (observer != null) observer.typed(next.text, !next.composing.isEmpty());
                    } });
                } catch (Exception | LinkageError error) {
                    main.post(new Runnable() { public void run() {
                        if (closed || ticket != sequence) return;
                        pinyin.clear();
                        keys.hidePanel();
                        keys.setState("", null);
                        keys.showToolsNow();
                        android.widget.Toast.makeText(ui.ctx, I18n.t("暂时无法加载试打候选"), android.widget.Toast.LENGTH_SHORT).show();
                    } });
                }
            }
        });
    }

    public boolean hasDraft() { return shown.draft || !keys.inkStrokes().isEmpty(); }
    public boolean canUndoDelete() {
        SharedPreferences prefs=ui.ctx.getSharedPreferences("settings",Context.MODE_PRIVATE);
        return shown.undoAt>=0 && android.os.SystemClock.uptimeMillis()-shown.undoAt<DeleteSwipe.RECOVER_MS
                && DeleteSwipe.allowed(prefs,DeleteSwipe.RESTORE) && !prefs.getBoolean("privacy",false);
    }

    @Override public DeletePreview.Source beginDeletePreview(final boolean restore) {
        if (restore && !canUndoDelete()
                || ui.ctx.getSharedPreferences("settings",Context.MODE_PRIVATE).getBoolean("privacy",false)) return null;
        final TrialTyping.Result start=shown;
        final DeletePreview.Source preview=start.preview(restore);
        return new DeletePreview.Source() {
            public DeletePreview.Frame at(int steps) { return preview.at(steps); }
            public boolean current() { return shown==start && (!restore || canUndoDelete()); }
        };
    }

    public void onKey(String code) {
        if (code.equals("LEFT") || code.equals("RIGHT")) { onCursorMove(code.equals("LEFT") ? -1 : 1); return; }
        if (code.equals("EMOJI")) { onTool("emoji"); return; }
        String tool=KeyboardLibrary.tool(code);
        if (tool!=null) {
            if (tool.equals("mode") || tool.equals("hide")) onTool(tool);
            else android.widget.Toast.makeText(ui.ctx,I18n.t("试打时不打开此工具"),android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (code.equals("SHIFT")) { keys.toggleShift(); return; }
        if (code.equals("HW_DOWN")) return;
        if (code.equals("SYM")) { keys.showSymbols(); return; }
        if (code.equals("NUM")) { keys.showNumbers(); return; }
        if (code.equals("LANG")) {
            if (keys.fixedTrial) { host.chooseKeyboard(); return; }
            SharedPreferences p=ui.ctx.getSharedPreferences("settings",Context.MODE_PRIVATE);
            String target=InputChoices.managed(p) ? InputChoices.next(p,active)
                    : active.equals("english") ? lastChinese : "english";
            if (target.isEmpty() || target.equals(active)) { host.chooseKeyboard(); return; }
            keys.rememberSwitchKey();
            viaLanguageKey = true;
            host.switchKeyboard(target);
            return;
        }
        if ((code.equals("DEL") || code.equals("DEL_REPEAT")) && keys.undoStroke()) return;
        if (code.equals("CLEAR") || code.equals("SPACE") || code.equals("ENTER") || code.equals("LANG")) keys.clearInk();
        if (keys.isMore()) {
            if (code.equals("DEL") || code.equals("DEL_REPEAT")) keys.waitForMore();
            else keys.hidePanel();
        }
        if (code.length() == 1 && Character.isLetter(code.charAt(0))) keys.consumeShift();
        send(code, null);
    }

    public void onCandidate(int index) {
        if (keys.isMore()) keys.waitForMore(); else keys.hidePanel();
        keys.clearInk();
        send("PICK:" + index, null);
    }

    private void expand(TrialTyping.Result result) {
        if (result.strokeCount > 0) keys.showHandMore(result.labels, result.hints);
        else if (result.shape()) keys.showShapeMore();
        else if (result.language!=null && !result.language.emojis.isEmpty())
            keys.showMore(java.util.Arrays.asList("全部","表情"),
                    java.util.Arrays.<List<String>>asList(result.labels,result.language.emojis),0);
        else {
            final List<String> all = result.displayLabels();
            keys.showMore(Collections.singletonList("全部"), Collections.singletonList(all), 0);
            if (result.pinyinInput.isEmpty() || closed) return;
            final int ticket = sequence;
            worker.execute(new Runnable() { public void run() {
                if (closed) return;
                final List<Engine.Group> groups = typing.expand(result);
                if (groups.isEmpty()) return;
                final ArrayList<String> names = new ArrayList<>();
                final ArrayList<List<String>> rows = new ArrayList<>();
                names.add("全部");
                rows.add(all);
                for (Engine.Group group : groups) {
                    names.add(group.label);
                    rows.add(ShurufaIME.candidateLabels(group.items, result.pinyinInput));
                }
                main.post(new Runnable() { public void run() {
                    if (closed || ticket != sequence || result != shown || !keys.isMore()) return;
                    keys.showMore(names, rows, 0, false, false);
                } });
            } });
        }
    }

    public void onTool(String tool) {
        if ("mode".equals(tool)) {
            host.chooseKeyboard();
        } else if ("symbols".equals(tool)) {
            keys.showSymbols();
        } else if ("clipboard".equals(tool) || "privacy".equals(tool) || "float".equals(tool)
                || "settings".equals(tool) || "quick".equals(tool)) {
            android.widget.Toast.makeText(ui.ctx,I18n.t("试打时不打开此工具"),android.widget.Toast.LENGTH_SHORT).show();
        } else if ("emoji".equals(tool)) {
            if (keys.isEmoji()) keys.hidePanel(); else keys.showEmoji();
        } else if ("hide".equals(tool)) {
            send("HIDE",null);
            dock.setVisibility(View.GONE);
            output.setHint(I18n.t("点此继续试打"));
        } else if ("expand".equals(tool)) {
            if (keys.isMore()) keys.hidePanel();
            else expand(shown);
        } else if (tool.startsWith("more:0:")) onCandidate(Integer.parseInt(tool.substring(7)));
        else if (tool.startsWith("more:") && !shown.pinyinInput.isEmpty()) {
            keys.waitForMore();
            send("PICK:"+tool.substring(5),null);
        } else if (tool.startsWith("more:1:")) {
            keys.waitForMore();
            send("PICK_EMO:"+tool.substring(7),null);
        }
        else if ("tools".equals(tool)) onKey("CLEAR");
    }

    public void onCursorMove(int steps) { send("MOVE:"+steps,null); }
    public void onComposeTap(int index) {
        index=Math.max(0,index-shown.prefix.length());
        if (!pinyin.text().isEmpty()) index = TextEditing.rawIndex(pinyin.text(),shown.pinyinInput,index,shown.t9);
        send("CARET:" + index, null);
    }
    public void onStrokes(List<float[]> strokes, float side) { send("INK", strokes); }
    public void onClip(int index) { }
    public float[] keyPrior() { return shown == null ? null : shown.prior; }
}
