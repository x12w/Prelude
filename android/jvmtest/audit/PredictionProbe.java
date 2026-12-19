package com.shurufa.ime;

import android.content.ClipData;
import android.os.Handler;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static android.text.InputType.*;
import static com.shurufa.ime.ImeProbe.*;

/** End-to-end assertions against the IME worker, with an isolated, synthetic editor. */
public final class PredictionProbe {
    static final int PRIVATE = 0x01000000;
    static int checks;
    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        ++checks;
    }
    static void settled() throws Exception { flush(); Handler.expire(); flush(); }
    static void normal() throws Exception { start(TYPE_CLASS_TEXT,0); settled(); }
    static void finish() throws Exception { ime.onFinishInput(); settled(); }
    static void enter(String code) throws Exception { type(code); flush(); ime.onKey("SPACE"); flush(); }
    static String first() { return view.candidates.isEmpty() ? "" : view.candidates.get(0); }

    static void imeTests() throws Exception {
        CountDownLatch gate = pause();
        ime.onCreate();
        view = (KeyboardView)ime.onCreateInputView();
        start(TYPE_CLASS_TEXT,0); type("nihao"); ime.onKey("SPACE");
        gate.countDown(); settled();
        check(ime.editor.fixed.equals("你好"), "cold start lost text " + ime.editor.fixed);
        Engine e = ShurufaIME.engine();
        check(e.neural != null && !e.reviewFirst, "neural model and default instant learning");
        check(e.user.records().size()==1 && e.user.reviewed().selected.isEmpty(), "cold start history");
        finish(); e.user.clear();
        ime.prefs.putBoolean("instant_learning",false);   // 以下按"仅授权学习"测试

        for (String[] pair : new String[][]{{"shenmo","什么","shen me"},{"en","嗯",""},{"enen","嗯嗯","ng ng"}}) {
            normal(); type(pair[0]); flush();
            check(view.composing.replace("'","").equals(pair[0]) && first().equals(pair[1]),
                    "keep original spelling while typing "+pair[0]);
            ime.onKey("SPACE"); settled();
            check(ime.editor.fixed.equals(pair[1]) && view.composing.isEmpty(), "commit alternate "+pair[0]);
            List<ReviewHistory.Row> rows=e.user.records();
            check(pair[2].isEmpty() ? rows.isEmpty() : rows.size()==1 && rows.get(0).reading.equals(pair[2]),
                    "canonical history, never record single characters "+pair[0]);
            finish(); e.user.clear();
        }

        normal();
        check(!view.candidates.isEmpty() && !view.highlight, "starters are not auto-selected");
        ime.onKey("SPACE"); settled();
        check(ime.editor.fixed.equals(" "), "space must not select a starter");
        finish(); normal();
        int pick = view.candidates.indexOf("你好");
        check(pick>=0, "common starter");
        ime.onCandidate(pick); settled();
        check(ime.editor.fixed.equals("你好") && first().equals("请问"), "tap starter and follow-up " + ime.editor.fixed + " " + view.candidates);
        ime.onKey("。"); settled();
        check(first().equals("我"), "sentence boundary");
        type("bei"); flush();
        int at = view.candidates.indexOf("北京");
        int emo = 0;   // 表情候选不算位置（同音字可能带出表情，如 杯→🥛）
        for (int k = 0; k < at; k++) { int cp = view.candidates.get(k).codePointAt(0); if (cp >= 0x2600 && (cp < 0x4E00 || cp > 0x9FFF)) emo++; }
        check(at>=0 && at-emo>=3 && at-emo<5 && view.hints.get(at).equals("补"), "completion position " + view.candidates);
        String direct = first();
        ime.onKey("SPACE"); flush();
        check(ime.editor.fixed.equals("你好。" + direct), "space uses direct match");
        finish(); normal(); type("bei"); flush();
        ime.onCandidate(view.candidates.indexOf("北京")); settled();
        check(ime.editor.fixed.equals("北京") && view.composing.isEmpty(), "explicit completion");
        check(e.user.wordCount()==0 && e.user.reviewed().selected.isEmpty(), "no unconfirmed tuning");
        List<ReviewHistory.Row> recorded = e.user.records();
        check(recorded.get(0).reading.equals("bei jing"), "exact selected reading recorded");

        finish(); normal();
        ime.editor.fixed = "我想喝";
        ime.onUpdateSelection(0,0,3,3,-1,-1); settled();
        check(view.candidates.contains("咖啡"), "existing context " + view.candidates);
        ime.onUpdateSelection(3,3,0,3,-1,-1); settled();
        check(view.candidates.isEmpty(), "nonempty selection suppresses suggestions");
        finish(); normal();
        gate = pause(); type("nihao");
        ime.onCandidate(0);
        check(ime.editor.fixed.isEmpty(), "stale starter while typing");
        gate.countDown(); flush();
        check(first().equals("你好"), "arrival of typed result");
        ime.onTool("privacy"); flush();
        ime.onKey("SPACE"); settled();
        check(ime.editor.fixed.equals("你好") && view.candidates.isEmpty(), "private keeps direct input only");
        check(e.user.records().equals(recorded), "private toggle must not train");
        ime.onTool("privacy"); finish();
        for (int kind : new int[]{PASSWORD, TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_WEB_PASSWORD,TYPE_CLASS_NUMBER | TYPE_NUMBER_VARIATION_PASSWORD}) {
            start(kind,0); settled(); type("nihao"); flush();
            check(view.candidates.isEmpty() && ime.keyPrior()==null && ime.editor.fixed.equals("nihao"), "protected editor " + kind);
            check(ime.editor.reads==0, "password context read");
            finish();
        }
        EditorInfo info = new EditorInfo(); info.inputType=TYPE_CLASS_TEXT; info.hintText="请输入验证码";
        ime.editor=new InputConnection(); ime.onStartInputView(info,false); settled();
        check(view.privacy && view.candidates.isEmpty(), "sensitive hint");
        ime.prefs.putBoolean("privacy",true).putBoolean("privacy",false); settled();
        check(e.privacy && view.privacy && view.candidates.isEmpty(), "field privacy survives preference changes");
        enter("nihao");
        check(ime.editor.reads==0 && e.user.records().equals(recorded), "hint context and history");
        finish();
        start(TYPE_CLASS_TEXT,PRIVATE); settled(); enter("women"); ime.onKey("DEL"); settled();
        check(e.user.records().equals(recorded) && view.candidates.isEmpty(), "private undo is isolated");
        finish(); normal();
        ime.editor.accepts=false;
        enter("nihao");
        check(e.user.records().equals(recorded), "rejected editor commit");
        gate=pause(); type("nihao"); ime.onKey("SPACE"); gate.countDown(); flush();
        check(e.user.records().equals(recorded), "rejected deferred editor commit");
        for (boolean available : new boolean[]{false,true}) {
            finish(); normal();
            if (available) { type("nihao"); flush(); }
            gate = pause();
            if (!available) type("nihao");
            ime.onKey("SPACE"); ime.onTool("privacy"); ime.onTool("privacy");
            gate.countDown(); settled();
            check(ime.editor.fixed.equals("你好"), "switching privacy must not drop accepted text");
            check(e.user.records().equals(recorded), "privacy boundary invalidates deferred learning " + available);
        }
        finish(); normal(); gate=pause(); type("nihao"); ime.onKey("SPACE");
        ime.onFinishInput(); start(TYPE_CLASS_TEXT,0); gate.countDown(); settled();
        check(ime.editor.fixed.isEmpty() && e.user.records().equals(recorded), "cross-field cancelled input");
        finish();

        for (String suffix : new String[]{"SPACE","!","ENTER"}) {
            String expected = suffix.equals("SPACE") ? "你好ok " : suffix.equals("!") ? "你好ok!" : "你好ok";
            for (boolean blocked : new boolean[]{false,true}) {
                normal(); gate=blocked ? pause() : null; type("nihao");
                if (!blocked) flush();
                ime.onKey("LANG"); type("ok"); ime.onKey(suffix);
                if (blocked) gate.countDown();
                settled();
                check(ime.editor.fixed.equals(expected), "mixed input order " + suffix + " " + blocked + " " + ime.editor.fixed);
                finish();
            }
        }
        e.user.clear();
        ime.prefs.putBoolean("record_chinese",false).putBoolean("predict_start",false)
                .putBoolean("predict_next",false).putBoolean("predict_complete",false);
        normal(); check(view.candidates.isEmpty(), "starters disabled");
        type("bei"); flush(); check(!view.candidates.contains("北京"), "completion disabled");
        ime.onKey("CLEAR"); enter("nihao"); settled();
        check(view.candidates.isEmpty() && e.user.records().isEmpty(), "recording and next disabled");
        finish();
        ime.prefs.putBoolean("record_chinese",true).putBoolean("predict_start",true)
                .putBoolean("predict_next",true).putBoolean("predict_complete",true);
        normal(); enter("nihao"); ime.onKey("DEL"); settled();
        check(e.user.records().isEmpty(), "undo removes only this history row");
        finish(); ime.prefs.putBoolean("instant_learning",true); normal(); enter("women");
        check(e.user.wordCount()>0, "optional live frequency mode");
        finish(); ime.prefs.putBoolean("instant_learning",false);
        e.user.clear();
        // 中文全键下的英文候选
        normal(); type("hello"); settled();
        check(first().equals("hello"), "zh-en exact long word first " + view.candidates);
        ime.onKey("SPACE"); settled();
        check(ime.editor.fixed.equals("hello"), "zh-en space commits english " + ime.editor.fixed);
        finish();
        normal(); type("okay"); settled();
        check(view.candidates.indexOf("okay") == 1, "zh-en short word second " + view.candidates);
        ime.onCandidate(1); settled();
        check(ime.editor.fixed.equals("okay"), "zh-en pick " + ime.editor.fixed);
        finish();
        normal(); type("women"); settled();
        check(view.candidates.indexOf("women") >= 3 && first().equals("我们"), "zh-en pinyin keeps chinese first " + view.candidates);
        ime.onKey("SPACE"); settled();
        check(ime.editor.fixed.equals("我们"), "zh-en pinyin space " + ime.editor.fixed);
        finish();
        normal(); type("nihao"); settled();
        check(!view.candidates.contains("nihao"), "zh-en no english for pinyin");
        ime.onKey("CLEAR"); finish();
        ime.prefs.putBoolean("zh_en_cand", false); normal(); type("hello"); settled();
        check(!view.candidates.contains("hello"), "zh-en switch off");
        ime.prefs.putBoolean("zh_en_cand",true); settled();
        check(view.candidates.contains("hello"),"re-enable English suggestions during composition");
        ime.prefs.putBoolean("zh_en_cand",false).putBoolean("show_hide_key",false); settled();
        check(!view.candidates.contains("hello") && !view.hideKey, "hide English and collapse control live");
        ime.prefs.putBoolean("show_hide_key",true);
        check(view.hideKey, "restore collapse control");
        ime.onKey("CLEAR"); finish(); ime.prefs.putBoolean("zh_en_cand", true);
        e.user.clear();
        System.out.println("IME assertions " + checks);
    }

    static void englishCase() throws Exception {
        int initial=checks;
        Locale old=Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr","TR"));
            check(EnglishEngine.matchCase("iP","iphone").equals("iPhone")
                    && EnglishEngine.matchCase("GitH","github").equals("GitHub"),"keep case of mixed prefixes");
            check(EnglishEngine.matchCase("I","i'm",true).equals("I'M")
                    && EnglishEngine.matchCase("I","i'm").equals("I'm")
                    && EnglishEngine.matchCase("I'","i'm").equals("I'm")
                    && EnglishEngine.matchCase("IN","inside").equals("INSIDE"),"capital I, title and lock use English casing");
            check(ShurufaIME.english().known("INSIDE") && ShurufaIME.english().autoCorrect("tEh",null)==null,
                    "case-insensitive lookup without auto-correcting identifiers");
        } finally { Locale.setDefault(old); }
        ime.prefs.putBoolean("start_english",true).putBoolean("key_upper",true).putBoolean("key_upper_english",true);
        normal();
        check(!view.isShift(),"fixed uppercase preference does not activate shift");
        ime.onKey("SHIFT"); type("W");
        check(!view.isShift() && view.candidates.contains("We") && !view.candidates.contains("WE"),
                "one-shot shift, capitalized completions "+view.candidates);
        ime.onKey("DEL"); ime.onKey("SHIFT"); ime.onKey("SHIFT"); type("W");
        check(view.isCapsLock() && view.candidates.contains("WE") && !view.candidates.contains("We"),
                "locked from the first letter "+view.candidates);
        type("E"); ime.onKey("SPACE"); settled();
        check(view.isCapsLock() && "WE ".equals(ime.editor.fixed) && !first().isEmpty()
                && first().toUpperCase(Locale.ROOT).equals(first()),"locked continuations "+view.candidates);
        ime.onKey("SHIFT");
        check(!view.isShift() && !first().isEmpty() && Character.isLowerCase(first().charAt(0)),"unlock changes next words live");
        ime.onKey("SHIFT");
        String next=first();
        check(Character.isUpperCase(next.charAt(0)),"one-shot applies to next candidate");
        ime.onCandidate(0); settled();
        check(!view.isShift() && ime.editor.fixed.equals("WE "+next+" "),"picking the next word consumes one-shot");
        finish();
        normal(); type("iPhone"); ime.onKey("SPACE"); type("GitHub"); ime.onKey("SPACE"); settled();
        check("iPhone GitHub ".equals(ime.editor.fixed),"mixed-case literal survives space and autocorrection");
        finish();
        start(TYPE_CLASS_TEXT|TYPE_TEXT_FLAG_CAP_SENTENCES,0); settled();
        check(view.isShift() && !view.isCapsLock(),"honor sentence capitalization at first open");
        ime.onKey("SHIFT"); type("a");
        check(!view.isShift() && "a".equals(ime.editor.fixed) && ime.editor.composing.isEmpty(),"manual cancellation at start");
        finish();
        ime.prefs.putBoolean("en_autocap",false);
        start(TYPE_CLASS_TEXT|TYPE_TEXT_FLAG_CAP_SENTENCES,0); settled();
        check(!view.isShift(),"sentence capitalization opt-out");
        finish();
        ime.prefs.edit().remove("start_english").remove("key_upper").remove("key_upper_english").remove("en_autocap").apply();
        ShurufaIME.english().clearUser();
        System.out.println("English case "+(checks-initial)+" assertions");
    }

    static void numberPad() throws Exception {
        for(int type:new int[]{TYPE_CLASS_NUMBER,TYPE_CLASS_PHONE,TYPE_CLASS_NUMBER|TYPE_NUMBER_VARIATION_PASSWORD}) {
            start(type,0); settled();
            check(view.numeric, "numeric input opens keypad");
            type("1234567890"); ime.onKey("DEL"); settled();
            check(ime.editor.fixed.equals("123456789") && !view.candidates.contains("123456789"),
                    "numeric field literal digits and delete");
            finish();
        }
        normal(); check(!view.numeric, "text field leaves numeric panel");
        type("nihao"); ime.onKey("NUM"); settled();
        check(view.numeric && !view.composing.isEmpty(), "opening number pad keeps composing text");
        type("12.3"); settled();
        check(ime.editor.fixed.equals("你好12.3") && view.numeric, "digits ordered after pending phrase");
        finish(); ShurufaIME.engine().user.clear();
    }

    static void blankOptions() throws Exception {
        normal();
        ime.prefs.putBoolean("predict_empty",false); settled();
        check(view.candidates.isEmpty() && !view.holding(), "hide starters immediately");
        finish(); normal();
        check(view.candidates.isEmpty() && !view.holding(), "open directly on toolbar");
        type("nihao"); settled();
        check(first().equals("你好"),"typing still works");
        ime.onKey("SPACE"); settled();
        check(!view.candidates.isEmpty(), "non-empty context continues");
        ime.onKey("。"); settled();
        check(!view.candidates.isEmpty(),"start after punctuation still enabled");
        finish(); normal();
        ime.editor.fixed=" \u3000\t"; ime.onUpdateSelection(0,0,3,3,-1,-1); settled();
        check(view.candidates.isEmpty(),"blank whitespace stays on toolbar");
        ime.prefs.putBoolean("predict_start",false).putBoolean("predict_empty",true); settled();
        check(!view.candidates.isEmpty(),"empty option independent from punctuation");
        ime.prefs.putBoolean("predict_start",true);
        CountDownLatch gate=pause();
        try { ime.prefs.putBoolean("predict_empty",false).putBoolean("predict_empty",true).putBoolean("predict_empty",false); }
        finally { gate.countDown(); }
        settled(); check(view.candidates.isEmpty() && !view.holding(),"late predictions do not reopen blank keyboard");
        finish(); ime.prefs.putBoolean("predict_empty",true);
        ShurufaIME.engine().user.clear();
    }

    static void deletion() throws Exception {
        normal();
        check(!view.candidates.isEmpty(), "blank field has sentence starters");
        ime.editor.quote=true;
        ime.onKey("DEL"); ime.onKey("DEL_REPEAT"); settled();
        check(view.candidates.isEmpty() && ime.editor.deletes==1 && ime.editor.deleteUps==1 && !ime.editor.quote,
                "fresh empty delete dismisses starters and sends one key pair for editor quotation");
        ime.onUpdateSelection(1,1,0,0,-1,-1); settled();
        check(view.candidates.isEmpty(),"late selection update does not undo dismissal");
        type("ni"); settled();
        check(!view.candidates.isEmpty(),"new input reopens candidates");
        ime.onKey("DEL"); ime.onKey("DEL_REPEAT"); ime.onKey("DEL_REPEAT"); settled();
        check(!view.candidates.isEmpty() && view.composing.isEmpty(),"held delete clears spelling but keeps starters");
        ime.onKey("DEL"); settled();
        check(view.candidates.isEmpty(),"separate delete after hold");
        finish(); normal();
        ime.editor.fixed="你好"; ime.editor.quote=true;
        ime.onKey("DEL"); ime.onKey("DEL_REPEAT");
        for (int i=0;i<5;i++) ime.onKey("DEL_REPEAT");
        settled();
        check(ime.editor.fixed.isEmpty() && !view.candidates.isEmpty() && ime.editor.deletes==2 && ime.editor.quote,
                "repeat past last editor character never closes candidates");
        ime.onKey("DEL"); settled();
        check(view.candidates.isEmpty() && !ime.editor.quote && ime.editor.deletes==3 && ime.editor.deleteUps==3,
                "next fresh press dismisses editor quotation");
        ime.editor.quote=true; ime.onKey("DEL"); settled();
        check(!ime.editor.quote && ime.editor.deletes==4,"works when tools already visible");
        ime.onKey("LANG"); ime.editor.quote=true; ime.onKey("DEL"); settled();
        check(!ime.editor.quote && ime.editor.deletes==5,"English empty delete reaches host");
        ime.onKey("LANG");
        finish(); normal();
        ime.editor.fixed="我"; ime.onKey("DEL"); settled();
        check(!view.candidates.isEmpty(),"single last deletion leaves tools hidden");
        ime.onKey("DEL"); settled();
        check(view.candidates.isEmpty(),"fresh delete after last character");
        finish(); normal(); ime.editor.after="文";
        ime.onKey("DEL"); settled();
        check(ime.editor.deletes==1,"cursor at start is not empty");
        ime.editor.after=null; ime.onKey("DEL"); settled();
        check(ime.editor.deletes==2,"unknown after cursor falls through");
        ime.editor.after=""; ime.editor.selected="全选"; ime.onKey("DEL");
        check(ime.editor.deletes==3 && ime.editor.selected.isEmpty(),"selected text is deleted normally");
        finish(); normal(); type("n"); ime.onKey("DEL"); ime.onKey("DEL"); settled();
        check(view.candidates.isEmpty(),"queued prediction cancelled after second delete");
        finish(); start(PASSWORD,0); ime.onKey("DEL"); ime.onKey("DEL_REPEAT"); settled();
        check(ime.editor.reads==0 && ime.editor.deletes==2,"password delete never reads context");
        finish(); start(TYPE_CLASS_TEXT,PRIVATE); ime.onKey("DEL"); settled();
        check(ime.editor.reads==0 && ime.editor.deletes==1,"private delete never reads context");
        finish();
    }

    static void publishing() throws Exception {
        Engine e = ShurufaIME.engine();
        Field habits = ShurufaIME.class.getDeclaredField("habits");
        habits.setAccessible(true);
        InputHabits h = (InputHabits) habits.get(null);
        int count = h.events;
        normal(); ime.editor.accepts=false;
        enter("nihao"); enter("hello");
        CountDownLatch gate = pause();
        type("nihao"); ime.onKey("SPACE"); gate.countDown(); settled();
        check(h.events == count, "rejected fast, settled and English commits must not train habits");
        finish(); normal(); gate = pause();
        type("nihao"); ime.onKey("SPACE"); gate.countDown(); settled();
        check("你好".equals(ime.editor.fixed) && h.events == ++count, "accepted deferred commit counted once");
        finish(); normal(); enter("nihao");
        check(h.events == ++count, "accepted direct commit counted once");
        finish(); normal(); gate = pause(); type("nihao"); ime.onKey("SPACE");
        ime.prefs.putBoolean("habit_adapt",false).putBoolean("habit_adapt",true);
        gate.countDown(); settled();
        check(h.events == count, "temporary habit opt-out revokes in-flight edit");
        finish();
        e.user.clear();
        byte[] full = "PreludeWords2\t1\t1\n班味\tban wei\t60\t1\n".getBytes(StandardCharsets.UTF_8);
        WordPack pack = WordPack.fromRows2(1,WordPack.sha256(full),WordPack.rows2(full,null));
        for (String op : new String[]{"tap","SPACE","，","deferred","switch","t9"}) {
            boolean t9 = op.equals("t9");
            ime.prefs.putString("mode", t9 ? "t9" : "qwerty");
            ShurufaIME.installUpdate(WordPack.EMPTY,null,-1,false); settled();
            normal();
            if (t9) for (char digit:Engine.toT9("banwei").toCharArray()) ime.onKey("T"+digit);
            else type("banwei");
            settled();
            String shown=first();
            check(!shown.isEmpty() && !shown.equals("班味"), "fixture before install " + op + " " + shown);
            if (op.equals("deferred")) {
                ime.onKey("CLEAR");
                gate=pause(); type("banwei"); ime.onKey("SPACE");
            }
            ShurufaIME.installUpdate(pack,null,-1,false); Handler.drain();
            if (op.equals("switch")) {
                finish();
                check(ime.editor.fixed.isEmpty(), "no commit on field switch");
            } else {
                if (op.equals("deferred")) gate.countDown();
                else if (op.equals("tap")) ime.onCandidate(0);
                else ime.onKey(t9 ? "SPACE" : op);
                settled();
                check(ime.editor.fixed.equals(shown+(op.equals("，")?"，":"")),
                        "installed mid-composition " + op + " shown " + shown + " committed " + ime.editor.fixed);
                finish();
            }
            ime.prefs.putString("mode","qwerty");
            normal(); type("banwei"); settled();
            check(first().equals("班味"), "next composition uses latest snapshot " + op + " " + first());
            ShurufaIME.installUpdate(WordPack.EMPTY,null,-1,true); settled();
            check(!first().equals("班味"), "revoked pack invalidates active candidates");
            finish(); e.user.clear();
        }
    }

    static void clips() throws Exception {
        normal(); ime.prefs.putBoolean("clip_record",true);
        ime.clipboardService.simulate(new ClipData("sample-public",false)); flush();
        start(TYPE_CLASS_TEXT,PRIVATE); settled();
        ime.onTool("clipboard"); check(view.clips.isEmpty(), "private clipboard panel");
        ime.clipboardService.simulate(new ClipData("sample-private",false)); flush();
        finish(); normal(); ime.onWindowShown(); ime.onTool("clipboard"); flush();
        check(view.clips.equals(Collections.singletonList("sample-public")), "no undated private clip recovery");
        ime.onTool("clip_clear"); flush();
        ClipData d=new ClipData("new-ordinary",false);
        ime.prefs.putLong("clip_after",System.currentTimeMillis()-1000);
        d.copied=System.currentTimeMillis();
        ime.clipboardService.sample=d; ime.onWindowShown(); ime.onTool("clipboard"); flush();
        check(view.clips.contains("new-ordinary"), "new timestamped clip after consent");
        ime.onTool("clip_clear"); ime.onWindowShown(); ime.onTool("clipboard"); flush();
        check(view.clips.isEmpty(), "no revival after clear");
        ime.clipboardService.simulate(new ClipData("sensitive",true));
        ime.onTool("clipboard"); flush();
        check(view.clips.isEmpty(), "no flagged clip");
        check(ShurufaIME.clipPreview("\u0014-\u0014-\u0014-").equals("[表情][表情][表情]")
                && ShurufaIME.clipPreview("[拥抱]🤗").equals("[拥抱]🤗"), "face markers are readable only in preview");
        // 控制符与后一个字符合为表情标记，不能对上屏内容调用 trim()。
        for (String raw : Arrays.asList("[拥抱][拥抱][拥抱]", "\u0014-\u0014-\u0014-",
                "\u0014-[拥抱][拥抱]", " \t\\n\r\n[拥抱]🤗  ", "\u0014\r\u0014\t\u0014\n")) {
            ime.clipboardService.simulate(new ClipData(raw,false)); flush();
            java.lang.reflect.Method reload=ShurufaIME.class.getDeclaredMethod("loadClips");
            reload.setAccessible(true); reload.invoke(ime);
            ime.onTool("clipboard");
            check(!view.clips.isEmpty() && view.clips.get(0).equals(raw), "clipboard round trip preserves all characters");
            ime.editor.fixed="";
            ime.onClip(0); settled();
            check(ime.editor.fixed.equals(raw),"paste must keep initial face marker and whitespace");
        }
        ime.prefs.putBoolean("clip_record",false); flush();
        check(!new File(ime.getFilesDir(),"clips.txt").exists(), "disable removes clipboard file");
        check(ShurufaIME.engine().user.records().isEmpty(), "clipboard never becomes a training record");
        finish();
    }

    static void serviceSwitch() throws Exception {
        Engine engine = ShurufaIME.engine();
        engine.user.clear();
        normal();
        type("nihao"); flush();
        CountDownLatch gate = pause();
        ShurufaIME replacement = new ShurufaIME();
        try {
            ime.onCandidate(0);
            check(ime.editor.fixed.equals("你好"), "accepted before service switch");
            // Simulate Android switching IMEs while the final learning and save are queued.
            ime.onDestroy();
            replacement.onCreate();
            KeyboardView next = (KeyboardView)replacement.onCreateInputView();
            replacement.editor = new InputConnection();
            EditorInfo info = new EditorInfo(); info.inputType = TYPE_CLASS_TEXT;
            replacement.onStartInputView(info, false);
            gate.countDown(); settled();
            UserModel disk = new UserModel();
            disk.load(ShurufaIME.userFile(replacement));
            check(disk.records().size() == 1 && disk.records().get(0).text.equals("你好")
                    && disk.reviewed().selected.isEmpty(), "teardown preserves exactly one pending row");
            check(ShurufaIME.engine() == engine && replacement.editor.fixed.isEmpty()
                    && next.candidates.get(0).equals("我"), "new service reuses engine with no stale context");
            gate = pause();
            for (char c : "women".toCharArray()) replacement.onKey(String.valueOf(c));
            replacement.onKey("SPACE");
        } finally {
            try { replacement.onDestroy(); }
            finally { gate.countDown(); }
        }
        settled();
        check(replacement.editor.fixed.isEmpty() && ShurufaIME.engine().user.records().size() == 1,
                "no late commit or learning after teardown");
    }

    public static void main(String[] args) throws Exception {
        Field f = ShurufaIME.class.getDeclaredField("worker");
        f.setAccessible(true); worker = (ExecutorService) f.get(ime);
        try {
            imeTests(); englishCase(); EnglishCandidateTests.run(); LanguageIsolationTests.run(); SymbolCandidateTests.run(); EditingTests.run(); ExpandedCandidateTests.run(); InitialsTests.run(); IncompleteTests.run(); ChatTests.run(); EmojiTests.run(); PinyinLineTests.run(); publishing(); deletion(); clips(); blankOptions(); numberPad();
            ToolsTests.run(); DualPredictionTests.run(); FreshPasteTests.run(); VerificationTests.run();
            KeyboardLayoutTests.run(); KeyboardBatchTests.run(); KeyboardBoardTests.run();
            WindowTests.run();
            CustomizationTests.run(ShurufaIME.engine(), Paths.get(System.getProperty("prediction")));
            PredictionTests.run(ShurufaIME.engine(), ime.getFilesDir(), Paths.get(System.getProperty("prediction")));
            serviceSwitch();
            System.out.println("PASS " + checks + " assertions");
        } finally { worker.shutdownNow(); }
    }
}
