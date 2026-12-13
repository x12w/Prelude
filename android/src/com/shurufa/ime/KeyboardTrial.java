package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 复用正式键盘的触摸、按键反馈和候选栏，所有试打文本只流向页面内的 TextView。 */
final class KeyboardTrial implements KeyboardView.Listener {
    private final PreludeUi ui;
    private final KeyboardView keys;
    private final TextView output;
    final KeyboardDock dock;
    private final TrialTyping typing;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PinyinLine pinyin;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private TrialTyping.Result shown = new TrialTyping.Result();
    private boolean chinese = true;
    private volatile boolean closed;
    private int sequence;

    KeyboardTrial(PreludeUi ui, TextView output, KeyboardSize size, Skin.Profile profile) {
        this.ui = ui;
        this.output = output;
        Context c = ui.ctx;
        SharedPreferences prefs = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        typing = new TrialTyping(c.getApplicationContext(), prefs.getBoolean("correction", true));
        keys = new KeyboardView(c, this);
        pinyin = new PinyinLine(main, new Runnable() {
            public void run() { keys.setComposingOnly(pinyin.text()); }
        });
        keys.setTrial();
        keys.setFeedback(prefs.getInt("vib", 2), prefs.getInt("vib_mode", 0), prefs.getBoolean("key_sound", false));
        keys.setPreview(profile);
        dock = new KeyboardDock(c, keys, size);
        changeMode(prefs.getString("mode", "qwerty"));
        final CharSequence hint = output.getHint();
        output.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { dock.setVisibility(View.VISIBLE); output.setHint(hint); }
        });
    }

    void preview(Skin.Profile profile) { keys.setPreview(profile); }

    void clear() {
        keys.hidePanel();
        keys.clearInk();
        output.setText("");
        send("RESET", null);
    }

    void close() {
        closed = true;
        pinyin.clear();
        main.removeCallbacksAndMessages(null);
        worker.shutdownNow();
    }

    private void changeMode(String mode) {
        // 试打不能用全屏书写层遮住滑块，手写统一在键盘内完成。
        if (mode.equals("fullhand")) mode = "hand";
        chinese = true;
        keys.setChinese(true);
        keys.hidePanel();
        keys.clearInk();
        keys.setMode(mode);
        send("MODE:" + mode, null);
    }

    private void send(final String key, final List<float[]> strokes) {
        if (closed) return;
        pinyin.cancel();
        final int ticket = ++sequence;
        final TrialTyping.Result visible = shown;
        worker.execute(new Runnable() {
            public void run() {
                if (closed) return;
                try {
                    final TrialTyping.Result next = typing.input(key, visible, strokes);
                    main.post(new Runnable() { public void run() {
                        if (closed || ticket != sequence) return;
                        shown = next;
                        output.setText(next.text);
                        String line = next.composing;
                        if (next.pinyinInput.isEmpty() || next.caret >= 0) pinyin.clear();
                        else line = pinyin.show(next.pinyinInput, line, next.t9);
                        keys.setState(line, next.labels, next.hints);
                        keys.setComposeCursor(next.caret);
                        keys.setT9Syllables(next.syllables);
                        if (next.labels.isEmpty()) keys.showToolsNow();
                    } });
                } catch (Exception | LinkageError error) {
                    main.post(new Runnable() { public void run() {
                        if (closed || ticket != sequence) return;
                        pinyin.clear();
                        keys.setState("", null);
                        keys.showToolsNow();
                        android.widget.Toast.makeText(ui.ctx, "暂时无法加载试打候选", android.widget.Toast.LENGTH_SHORT).show();
                    } });
                }
            }
        });
    }

    public void onKey(String code) {
        if (code.equals("SHIFT")) { keys.toggleShift(); return; }
        if (code.equals("HW_DOWN")) return;
        if (code.equals("SYM")) { keys.showSymbols(); return; }
        if (code.equals("LANG")) { chinese = !chinese; keys.setChinese(chinese); keys.hidePanel(); }
        if ((code.equals("DEL") || code.equals("DEL_REPEAT")) && keys.undoStroke()) return;
        if (code.equals("CLEAR") || code.equals("SPACE") || code.equals("ENTER") || code.equals("LANG")) keys.clearInk();
        if (keys.isMore()) keys.hidePanel();
        if (code.length() == 1 && Character.isLetter(code.charAt(0))) keys.consumeShift();
        send(code, null);
    }

    public void onCandidate(int index) {
        keys.hidePanel();
        keys.clearInk();
        send("PICK:" + index, null);
    }

    public void onTool(String tool) {
        if ("mode".equals(tool)) {
            String[] labels = new String[4];
            int selected = -1;
            for (int i = 0; i < labels.length; i++) {
                labels[i] = KeyboardView.MODES[i][1];
                if (chinese && keys.getMode().equals(KeyboardView.MODES[i][0])) selected = i;
            }
            ui.choice("试打布局", labels, selected, new PreludeUi.OnPick() {
                public void pick(int i) { changeMode(KeyboardView.MODES[i][0]); }
            }).show();
        } else if ("emoji".equals(tool)) {
            if (keys.isEmoji()) keys.hidePanel(); else keys.showEmoji();
        } else if ("hide".equals(tool)) {
            dock.setVisibility(View.GONE);
            output.setHint("点此继续试打");
        } else if ("expand".equals(tool)) {
            if (keys.isMore()) keys.hidePanel();
            else keys.showMore(Collections.singletonList("全部"), Collections.<List<String>>singletonList(shown.labels), 0);
        } else if (tool.startsWith("more:0:")) onCandidate(Integer.parseInt(tool.substring(7)));
        else if ("tools".equals(tool)) onKey("CLEAR");
    }

    public void onComposeTap(int index) {
        if (!pinyin.text().isEmpty()) index = ShurufaIME.rawIndex(pinyin.text(), shown.pinyinInput, index);
        send("CARET:" + index, null);
    }
    public void onStrokes(List<float[]> strokes, float side) { send("INK", strokes); }
    public void onClip(int index) { }
    public float[] keyPrior() { return null; }
}
