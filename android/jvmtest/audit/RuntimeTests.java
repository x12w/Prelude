package com.shurufa.ime;

import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import static android.text.InputType.TYPE_CLASS_TEXT;
import static com.shurufa.ime.ImeProbe.*;

/** Production IME, controlled worker scheduling and a private directory for failing writes. */
public final class RuntimeTests {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static String commit(String word, boolean early, boolean follow) throws Exception {
        return commit(word, "SPACE", early, follow);
    }

    private static String commit(String word, String key, boolean early, boolean follow) throws Exception {
        start(TYPE_CLASS_TEXT,0); flush();
        CountDownLatch gate=early ? pause() : null;
        try {
            type(word);
            if (!early) flush();
            ime.onKey(key);
            if (follow) { type("nihao"); ime.onKey("SPACE"); }
        } finally {
            if (gate!=null) gate.countDown();
        }
        flush();
        String text=ime.editor.fixed;
        ime.onFinishInput(); flush();
        return text;
    }

    private static void mixed() throws Exception {
        ime.prefs.putBoolean("habit_adapt",false);
        for (String word:new String[]{"hello","world","computer","nihao","comput","women"}) {
            String settled=commit(word,false,false), early=commit(word,true,false);
            check(early.equals(settled),word+" fast="+early+" visible="+settled);
            if (word.equals("hello") || word.equals("world") || word.equals("computer"))
                check(early.equals(word),"English priority for "+word);
        }
        check(commit("hello",true,true).equals("hello你好"),"FIFO after English first");
        // Implicit confirmation uses the same first choice while a lookup is
        // queued. Raw Enter, explicit discard and explicit original stay separate.
        for (String key : new String[]{"。", "LANG", "EMO:🐖", "ENTER"}) {
            String suffix = key.equals("。") ? key : key.startsWith("EMO:") ? "🐖" : "";
            for (String word : new String[]{"hello", "nihao"}) {
                String expected = (key.equals("ENTER") || word.equals("hello") ? word : "你好") + suffix;
                for (boolean early : new boolean[]{true, false}) {
                    String text = commit(word, key, early, false);
                    check(expected.equals(text), key + " " + word + " early=" + early + " got " + text);
                }
            }
        }
        for (boolean early : new boolean[]{true, false}) {
            ime.prefs.putInt(CompositionExit.SWITCH, CompositionExit.DISCARD);
            check(commit("hello", "LANG", early, false).isEmpty(), "discard mixed input");
            ime.prefs.putInt(CompositionExit.SWITCH, CompositionExit.RAW);
            check("nihao".equals(commit("nihao", "LANG", early, false)), "original on switch");
        }
        ime.prefs.edit().remove(CompositionExit.SWITCH).apply();
        ime.prefs.putBoolean("zh_en_cand",false);
        String chinese=commit("hello",false,false);
        check(!chinese.equals("hello") && commit("hello",true,false).equals(chinese),"disabled mixed mode");
        ime.prefs.putBoolean("zh_en_cand",true);
        ime.prefs.putBoolean("habit_adapt",true);
        start(TYPE_CLASS_TEXT,0); flush();
        CountDownLatch gate=pause();
        try {
            type("hello"); ime.onKey("SPACE");
            start(PASSWORD,0);
        } finally { gate.countDown(); }
        flush();
        check(ime.editor.fixed.isEmpty(),"stale commit in another field");
        ime.onFinishInput(); flush();
    }

    /** The service side of CommitQueue: editor checks, receipts and failing writes. */
    private static void orderedOutput() throws Exception {
        start(TYPE_CLASS_TEXT,0); flush();
        CountDownLatch gate=pause();
        try {
            type("hello"); ime.onKey("SPACE");
            ime.onKey("。"); ime.onKey("DEL");
            type("nihao"); ime.onKey("SPACE");
            check(ime.editor.fixed.isEmpty(),"nothing passes the pending conversion");
        } finally { gate.countDown(); }
        flush();
        check(ime.editor.fixed.equals("hello你好"),"queued backspace removes only the punctuation: "+ime.editor.fixed);
        ime.onFinishInput(); flush();

        // The connection changes before the service is told about a new field,
        // so the session number alone cannot reject the late conversion.
        UserModel user=ShurufaIME.engine().user;
        user.clear();
        start(TYPE_CLASS_TEXT,0); flush();
        InputConnection own=ime.editor, other=new InputConnection();
        gate=pause();
        try {
            type("nihao"); ime.onKey("SPACE");
            ime.editor=other; ime.onKey("。");
            ime.editor=own;
        } finally { gate.countDown(); }
        flush();
        check(own.fixed.isEmpty() && other.fixed.isEmpty(),"cancelled conversion written");
        check(!user.knows("你好"),"cancelled conversion learned");
        type("nihao"); flush(); ime.onKey("SPACE"); flush();
        check(own.fixed.equals("你好") && other.fixed.isEmpty(),"input continues after cancellation");
        ime.onFinishInput(); flush();

        user.clear();
        boolean[] fail={true};
        EditorInfo info=new EditorInfo(); info.inputType=TYPE_CLASS_TEXT;
        ime.editor=new InputConnection() {
            @Override public boolean commitText(CharSequence text,int position) {
                if (fail[0]) { fail[0]=false; throw new IllegalStateException("editor failed"); }
                return super.commitText(text,position);
            }
        };
        ime.onStartInputView(info,false); flush();
        gate=pause();
        try { type("nihao"); ime.onKey("SPACE"); ime.onKey("。"); }
        finally { gate.countDown(); }
        boolean thrown=false;
        try { flush(); }
        catch (IllegalStateException expected) { thrown="editor failed".equals(expected.getMessage()); }
        check(thrown,"editor exception reported");
        flush();
        ime.onKey("！"); flush();
        check(ime.editor.fixed.equals("。！"),"queue continues in order after an exception: "+ime.editor.fixed);
        check(!user.knows("你好"),"failed write learned");
        ime.onFinishInput(); flush();
    }

    /** The application runs host while it is taking the first text. */
    private static InputConnection during(Runnable host) {
        return new InputConnection() {
            private boolean done;
            @Override public boolean commitText(CharSequence text,int position) {
                boolean ok=super.commitText(text,position);
                if (!done) { done=true; host.run(); }
                return ok;
            }
        };
    }

    private static void switchedWhileWriting() throws Exception {
        UserModel user=ShurufaIME.engine().user;
        Field selection=ShurufaIME.class.getDeclaredField("hasSelection"); selection.setAccessible(true);
        for (boolean typed:new boolean[]{true,false}) {
            user.clear();
            InputConnection next=new InputConnection();
            EditorInfo first=new EditorInfo(), second=new EditorInfo();
            first.inputType=second.inputType=TYPE_CLASS_TEXT;
            if (!typed) { next.selected="ab"; second.initialSelEnd=2; }
            InputConnection old=during(() -> {
                ime.onFinishInput();
                ime.editor=next;
                ime.onStartInputView(second,false);
                if (typed) ime.onKey("！");
            });
            ime.editor=old;
            ime.onStartInputView(first,false); flush();
            CountDownLatch gate=pause();
            try { type("nihao"); ime.onKey("SPACE"); ime.onKey("。"); }
            finally { gate.countDown(); }
            flush();
            check(old.fixed.equals("你好"),"rest of the old batch dropped: "+old.fixed);
            check(next.fixed.equals(typed ? "！" : ""),"only new keys in the new field: "+next.fixed);
            check(!user.historyNewestFirst().contains("你好"),"old receipt learned in the new session");
            check(typed || selection.getBoolean(ime),"old write reset the selection of the new session");
            ime.onFinishInput(); flush();
        }

        // A key arriving during the write is no reason to lose the receipt.
        user.clear();
        EditorInfo info=new EditorInfo(); info.inputType=TYPE_CLASS_TEXT;
        ime.editor=during(() -> ime.onKey("。"));
        ime.onStartInputView(info,false); flush();
        CountDownLatch gate=pause();
        try { type("nihao"); ime.onKey("SPACE"); }
        finally { gate.countDown(); }
        flush();
        check(ime.editor.fixed.equals("你好。"),"key during a write: "+ime.editor.fixed);
        check(user.historyNewestFirst().contains("你好"),"valid receipt kept");
        ime.onFinishInput(); flush();
    }

    /** Leaves for another field during one chosen call, then counts late calls. */
    private static final class Rewriting extends InputConnection {
        static final int NEVER=0, READ=1, DELETE=2, REST=3, WRITE=4, REFUSE=5, CONFIRM=6;
        int when, late;
        Runnable host;
        boolean deleted, left, hideRest, refuse, lie, crash;

        Rewriting(String text) { fixed=text; }

        private void at(int step) {
            if (left) late++;
            else if (host!=null && when==step) {
                Runnable leave=host;
                host=null;
                leave.run();
                left=true;
            }
        }
        @Override public CharSequence getTextBeforeCursor(int n,int flags) {
            CharSequence text=super.getTextBeforeCursor(n,flags);
            at(deleted ? REST : READ);
            return deleted && hideRest ? null : text;
        }
        @Override public boolean deleteSurroundingText(int n,int right) {
            boolean ok=super.deleteSurroundingText(n,right);
            deleted=true;
            at(DELETE);
            return ok;
        }
        @Override public boolean commitText(CharSequence text,int position) {
            boolean no=refuse || when==REFUSE, broken=crash;
            refuse=crash=false;
            if (!no && !broken || lie) super.commitText(text,position);
            at(no ? REFUSE : WRITE);
            if (broken) throw new IllegalStateException("editor failed");
            return !no;
        }
        // The confirmation of a learned commit reads this first.
        @Override public android.view.inputmethod.SurroundingText getSurroundingText(int n,int right,int flags) {
            android.view.inputmethod.SurroundingText text=super.getSurroundingText(n,right,flags);
            at(CONFIRM);
            return text;
        }
    }

    private static Field state(String name) throws Exception {
        Field field=ShurufaIME.class.getDeclaredField(name); field.setAccessible(true);
        return field;
    }

    private static Field lastHw() throws Exception { return state("lastHw"); }

    private static boolean noTrail() throws Exception { return ((CommitTrail)state("trail").get(ime)).empty(); }

    private static void open(InputConnection editor) throws Exception {
        EditorInfo info=new EditorInfo(); info.inputType=TYPE_CLASS_TEXT;
        ime.editor=editor;
        ime.onStartInputView(info,false); flush();
    }

    private static void repick(Rewriting editor) throws Exception {
        java.lang.reflect.Method replace=ShurufaIME.class.getDeclaredMethod("replaceHw",
                InputConnection.class,String.class,boolean.class);
        replace.setAccessible(true);
        lastHw().set(ime,"牛");
        replace.invoke(ime,editor,"午",true); flush();
    }

    private static void rewritten(Rewriting editor,String expected,boolean replaced,String why) throws Exception {
        open(editor);
        repick(editor);
        check(editor.fixed.equals(expected),why+": "+editor.fixed);
        check(lastHw().get(ime).equals(replaced ? "午" : "牛"),why+" changed the pending character");
        ime.onFinishInput(); flush();
    }

    private static void handReplacement() throws Exception {
        UserModel user=ShurufaIME.engine().user;
        user.clear();
        Rewriting editor=new Rewriting("甲牛"); editor.acceptsDelete=false;
        rewritten(editor,"甲牛",false,"refused deletion");
        editor=new Rewriting("甲牛"); editor.ignoreDelete=true;
        rewritten(editor,"甲牛",false,"ignored deletion");
        editor=new Rewriting("牛牛"); editor.ignoreDelete=true;
        rewritten(editor,"牛牛",false,"ignored deletion next to the same character");
        editor=new Rewriting("甲牛"); editor.refuse=true;
        rewritten(editor,"甲牛",false,"refused text restores the old character");
        check(!user.historyNewestFirst().contains("午") && !user.knows("午"),"failed replacement learned");
        editor=new Rewriting("甲牛"); editor.refuse=editor.lie=true;
        rewritten(editor,"甲午",false,"text that arrived is not followed by the old character");
        editor=new Rewriting("甲牛"); editor.crash=true;
        rewritten(editor,"甲牛",false,"exception restores the old character");
        editor=new Rewriting("甲牛"); editor.crash=editor.lie=true;
        rewritten(editor,"甲午",false,"exception after the text arrived");
        editor=new Rewriting("甲牛"); editor.crash=editor.hideRest=true;
        rewritten(editor,"甲",false,"exception without readable text is not guessed");
        check(!user.knows("午"),"failed write learned");

        rewritten(new Rewriting("甲牛"),"甲午",true,"replacement");
        rewritten(new Rewriting("牛牛"),"牛午",true,"only the last of two equal characters");
        String many=String.join("",java.util.Collections.nCopies(40,"牛"));
        rewritten(new Rewriting(many),many.substring(1)+"午",true,"long run of one character");
        editor=new Rewriting("甲牛"); editor.hideRest=true;
        rewritten(editor,"甲午",true,"unreadable text after the deletion");

        user.clear();
        // The last round leaves during a write that also throws.
        String[] kept={"","甲牛","甲","甲","甲午","甲","甲午","甲"};
        for (int when=Rewriting.READ;when<kept.length;when++) {
            InputConnection next=new InputConnection(); next.fixed="new"; next.after="!";
            EditorInfo second=new EditorInfo(); second.inputType=TYPE_CLASS_TEXT;
            editor=new Rewriting("甲牛");
            open(editor);
            editor.crash=when>Rewriting.CONFIRM;
            editor.when=editor.crash ? Rewriting.WRITE : when;
            editor.host=() -> {
                ime.onFinishInput();
                ime.editor=next;
                ime.onStartInputView(second,false);
            };
            repick(editor);
            check(editor.left && editor.fixed.equals(kept[when]),"old field after leaving at "+when+": "+editor.fixed);
            check(editor.late==0,"old connection used after leaving at "+when);
            check(next.fixed.equals("new") && next.after.equals("!"),"new field changed at "+when);
            check(!"午".equals(lastHw().get(ime)),"old replacement pending in the new field at "+when);
            check(!user.historyNewestFirst().contains("午") && !user.knows("午"),"learned after leaving at "+when);
            check(noTrail(),"old record in the new session at "+when);
            ime.onFinishInput(); flush();
        }

        // The entry itself rejects a site that is already stale.
        InputConnection old=new InputConnection();
        open(old);
        Class<?> type=Class.forName("com.shurufa.ime.ShurufaIME$OutputEditor");
        java.lang.reflect.Constructor<?> create=type.getDeclaredConstructor(ShurufaIME.class,InputConnection.class);
        create.setAccessible(true);
        Object site=create.newInstance(ime,old);
        java.lang.reflect.Method write=ShurufaIME.class.getDeclaredMethod("write",type,String.class,String.class);
        write.setAccessible(true);
        check((Boolean)write.invoke(ime,site,"甲",null) && old.fixed.equals("甲"),"write to the current site");
        open(new InputConnection());
        check(!(Boolean)write.invoke(ime,site,"乙",null) && old.fixed.equals("甲") && ime.editor.fixed.isEmpty(),
                "write to a stale site");
        ime.onFinishInput(); flush();
    }

    private static final java.util.List<String> SHAPES=java.util.Arrays.asList("牛","午","生","年","朱","失","先");
    private static final java.util.List<float[]> INK=java.util.Collections.singletonList(new float[]{1,1,9,9});
    private static final int ENGINE=0, HAND=2, DONE=3;   // ShurufaIME.KIND_*

    /** Commits 牛 by the pause timer, or as a tapped next character. */
    private static void handCommit(Rewriting editor,boolean auto) throws Exception {
        // Set directly, so the saved keyboard choice and the CNN stay out of it.
        // A new session reads the saved mode again.
        state("mode").set(ime,"hand");
        state("simple").set(ime,new java.util.ArrayList<>(SHAPES));
        state("candKind").setInt(ime,auto ? HAND : DONE);
        state("handAlt").setInt(ime,auto ? -1 : 0);
        lastHw().set(ime,"旧");
        view.setInk(auto ? INK : java.util.Collections.<float[]>emptyList());
        java.lang.reflect.Method entry=auto ? ShurufaIME.class.getDeclaredMethod("hwAutoCommit")
                : ShurufaIME.class.getDeclaredMethod("commitHandNext",InputConnection.class,String.class);
        entry.setAccessible(true);
        if (auto) entry.invoke(ime); else entry.invoke(ime,editor,"牛");
        flush();
    }

    private static void handCommits() throws Exception {
        UserModel user=ShurufaIME.engine().user;
        for (boolean auto:new boolean[]{true,false}) {
            String entry=auto ? "timer " : "next ";
            user.clear();
            Rewriting editor=new Rewriting("甲");
            open(editor);
            handCommit(editor,auto);
            check(editor.fixed.equals("甲牛") && "牛".equals(lastHw().get(ime)),entry+"commit: "+editor.fixed);
            check(user.knows("牛") && !noTrail(),entry+"commit not learned");
            check(view.inkStrokes().isEmpty() && state("candKind").getInt(ime)==DONE,entry+"ink or row after commit");
            java.util.List<?> row=(java.util.List<?>)state("simple").get(ime);
            check(state("handAlt").getInt(ime)==(auto ? 5 : 0)
                    && (!auto || row.subList(0,5).equals(SHAPES.subList(0,5))),entry+"alternatives: "+row);
            ime.onFinishInput(); flush();

            user.clear();
            editor=new Rewriting("甲"); editor.refuse=true;
            open(editor);
            handCommit(editor,auto);
            check(editor.fixed.equals("甲") && "旧".equals(lastHw().get(ime)),entry+"refusal changed the pending character");
            check(!user.knows("牛") && noTrail(),entry+"refusal learned");
            check(state("candKind").getInt(ime)==(auto ? HAND : DONE) && SHAPES.equals(state("simple").get(ime))
                    && view.inkStrokes().isEmpty()!=auto,entry+"refusal changed the keyboard");
            view.clearInk();
            ime.onFinishInput(); flush();

            // READ is the context for the next character, after a valid receipt.
            for (int when:new int[]{Rewriting.WRITE,Rewriting.REFUSE,Rewriting.CONFIRM,Rewriting.READ}) {
                user.clear();
                InputConnection next=new InputConnection(); next.fixed="new";
                EditorInfo second=new EditorInfo(); second.inputType=TYPE_CLASS_TEXT;
                editor=new Rewriting("甲");
                open(editor);
                editor.when=when;
                editor.host=() -> {
                    ime.onFinishInput();
                    ime.editor=next;
                    ime.onStartInputView(second,false);
                    view.setInk(INK);
                };
                handCommit(editor,auto);
                String at=entry+"leaving at "+when;
                check(editor.left && editor.late==0,at+" used the old connection: "+editor.late);
                check(editor.fixed.equals(when==Rewriting.REFUSE ? "甲" : "甲牛") && next.fixed.equals("new"),at+" text");
                check(!view.inkStrokes().isEmpty(),at+" cleared the new keyboard");
                check(state("candKind").getInt(ime)==ENGINE,at+" replaced the new candidates");
                check(noTrail(),at+" left a record in the new session");
                if (when!=Rewriting.READ)
                    check("旧".equals(lastHw().get(ime)) && !user.knows("牛"),at+" accepted the old commit");
                view.clearInk();
                ime.onFinishInput(); flush();
            }
        }

        // The same connection and the same EditorInfo can serve another session.
        for (int entry=0;entry<3;entry++) for (boolean view:new boolean[]{true,false}) {
            user.clear();
            Rewriting editor=new Rewriting(entry==2 ? "甲牛" : "甲");
            open(editor);
            EditorInfo same=ime.getCurrentInputEditorInfo();
            editor.when=Rewriting.CONFIRM;
            editor.host=() -> {
                if (view) ime.onStartInputView(same,false); else ime.onStartInput(same,true);
            };
            if (entry==2) repick(editor); else handCommit(editor,entry==0);
            String at="reused editor, entry "+entry+" view="+view;
            check(editor.left && noTrail(),at+" kept the old record");
            check(!user.knows("牛") && !user.knows("午"),at+" learned");
            if (view) check(state("candKind").getInt(ime)==ENGINE
                    && (entry==2 ? "牛" : "旧").equals(lastHw().get(ime)),at+" continued the old commit");
            ime.onFinishInput(); flush();
        }
    }

    private static void retry() throws Exception {
        Path path=ShurufaIME.userFile(ime).toPath();
        Path temp=path.resolveSibling("user.tsv.tmp");
        Files.deleteIfExists(path);
        ShurufaIME.engine().user.clear();
        Files.createDirectory(temp);
        check(commit("nihao",false,false).equals("你好"),"commit before failed save");
        check(!Files.exists(path),"injected write failure");
        Files.deleteIfExists(temp);
        start(TYPE_CLASS_TEXT,0); flush(); ime.onFinishInput(); flush();
        check(Files.isRegularFile(path),"missing retry without further edits");
        UserModel copy=new UserModel(); copy.load(path.toFile());
        check(copy.historyNewestFirst().contains("你好"),"retry persisted edit");
    }

    private static void saveOrder() throws Exception {
        PendingSave edits=new PendingSave();
        java.util.ArrayDeque<Runnable> queue=new java.util.ArrayDeque<>();
        edits.changed();
        edits.enqueue(queue::add,edits::changed);
        queue.remove().run();
        check(edits.pending(),"old success cannot acknowledge newer edit");
        edits.enqueue(queue::add,() -> { throw new IOException("full"); });
        queue.remove().run();
        check(edits.pending(),"failed write remains pending");
        edits.enqueue(queue::add,() -> { throw new AssertionError("discarded save"); });
        edits.discard();
        queue.remove().run();
        check(!edits.pending(),"discard invalidates pending writes");
    }

    private static void retryOtherStores() throws Exception {
        Path english=LocalRecords.enUserFile(ime).toPath();
        Path habits=HabitStore.file(ime).toPath();
        for (Path path:new Path[]{english,habits}) {
            Files.deleteIfExists(path);
            Path temp=Files.createDirectory(path.resolveSibling(path.getFileName()+".tmp"));
            Files.createFile(temp.resolve("keep"));
        }
        start(EMAIL,0); flush();
        type("autumn"); ime.onKey("SPACE"); flush(); ime.onFinishInput(); flush();
        commit("nihao",false,false);
        check(!Files.exists(english) && !Files.exists(habits),"independent injected failures");
        for (Path path:new Path[]{english,habits}) {
            Path temp=path.resolveSibling(path.getFileName()+".tmp");
            Files.delete(temp.resolve("keep"));
            Files.delete(temp);
        }
        start(TYPE_CLASS_TEXT,0); flush(); ime.onFinishInput(); flush();
        check(Files.isRegularFile(english) && savedEnglish().stream().anyMatch(s -> s.contains("autumn")),
                "retry English records");
        check(InputHabits.load(habits.toFile()).events>0,"retry habits");
    }

    private static byte[] tiny(int cost) throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try (DataOutputStream out=new DataOutputStream(bytes)) {
            out.writeInt(0x57583031); out.writeInt(1); out.writeInt(1); out.writeInt(1);
            out.writeChar('中'); out.writeByte(cost);
            for (int i=0;i<2;i++) { out.writeShort(1); out.writeByte(0); out.writeShort(1); out.writeByte(cost); }
        }
        return bytes.toByteArray();
    }

    private static SentencePrior sentence(Engine engine) throws Exception {
        Field f=Engine.class.getDeclaredField("sentence"); f.setAccessible(true);
        return (SentencePrior)f.get(engine);
    }

    private static ExactWords exact(Engine engine) throws Exception {
        Field field = Engine.class.getDeclaredField("exactWords");
        field.setAccessible(true);
        return (ExactWords)field.get(engine);
    }

    private static byte[] singleEntry() throws IOException {
        String text = "蓝锚纸鸢";
        String[] readings = {"lan", "mao", "zhi", "yuan"};
        int bucket = Engine.toT9("lanmaozhiyuan").hashCode() * 0x9e3779b9 >>> 16;
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(content)) {
            out.writeShort(4); out.writeShort(4);
            for (String sound : readings) { out.writeByte(sound.length()); out.writeBytes(sound); }
            for (int i = 0; i < 4; i++) { out.writeChar(text.charAt(i)); out.writeShort(i); }
            for (int i = 0; i <= 65536; i++) out.writeInt(i <= bucket ? 0 : 10);
            out.writeByte(4 | 16 | 32); out.writeByte(188);
            for (int i = 0; i < 4; i++) out.writeShort(i);
        }
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(content.toByteArray());
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(result)) {
            out.writeBytes("PXT1"); out.writeInt(content.size()); out.writeInt((int)crc.getValue());
            content.writeTo(out);
        }
        return result.toByteArray();
    }

    private static void localFiles() throws Exception {
        Engine engine = ShurufaIME.engine();
        ExactWords old = exact(engine);
        SentencePrior original = sentence(engine);
        check(old != null && original != null, "missing bundled predictions");
        LocalPrediction<ExactWords> index = PredictionFiles.EXACT;
        LocalPrediction<SentencePrior> model = PredictionFiles.SENTENCE;
        byte[] packed = singleEntry();
        LocalPrediction<ExactWords>.Preview preview = index.read(new ByteArrayInputStream(packed));
        start(TYPE_CLASS_TEXT,0); flush(); type("nihao"); flush();
        String visible = view.candidates.get(0);
        preview.install(ime);
        model.read(new ByteArrayInputStream(tiny(16))).install(ime);
        model.read(new ByteArrayInputStream(tiny(32))).install(ime);
        PredictionDelivery.words(WordPack.EMPTY, true);
        flush();
        check(exact(engine) == old && sentence(engine) == original, "premature component publication");
        ime.onKey("SPACE"); flush();
        check(ime.editor.fixed.equals(visible), "local component changed a pending commit");
        check(sentence(engine).score(0, "中") == -2, "last update for a component wins");
        ExactWords now = exact(engine);
        check(now != old && preview.digest.equals(index.status()), "separate component lost");
        String keys = "lanmaozhiyuan";
        check(now.lookup(keys, false).get(0).text.equals("蓝锚纸鸢") &&
                now.lookup(Engine.toT9(keys), true).get(0).text.equals("蓝锚纸鸢"), "new exact index not used");
        ime.onFinishInput(); flush();
        Engine other = new Engine();
        PredictionFiles.attach(ime, other);
        check(exact(other) == now && sentence(other).score(0, "中") == -2, "verified immutable index not shared");
        byte[] broken = packed.clone(); broken[broken.length - 1] ^= 1;
        for (byte[] invalid : new byte[][]{broken, tiny(16), new byte[0], java.util.Arrays.copyOf(packed, 128)}) {
            try { index.read(new ByteArrayInputStream(invalid)).install(ime); throw new AssertionError("bad PXT accepted"); }
            catch (IOException expected) { }
        }
        check(exact(engine) == now && index.status().equals(preview.digest), "invalid PXT replaced a valid index");
        Path file = ime.getFilesDir().toPath().resolve("exact.local");
        byte[] stored = Files.readAllBytes(file);
        stored[stored.length - 1] ^= 1;
        Files.write(file, stored);
        index.attach(ime, other);
        check(exact(other) == old && LocalPrediction.DAMAGED.equals(index.status()), "corrupt index fallback");
        check(exact(engine) == now && sentence(other).score(0, "中") == -2, "corruption escaped its slot");
        index.restore(ime); flush();
        check(exact(engine) == old && !Files.exists(file) && sentence(engine).score(0, "中") == -2, "independent index restore");
        model.restore(ime); flush();
        check(sentence(engine) == original, "independent model restore");
    }

    private static void models() throws Exception {
        Engine engine=ShurufaIME.engine();
        SentencePrior initial=sentence(engine);
        check(initial!=null && LocalPrediction.BUNDLED.equals(PredictionFiles.SENTENCE.status()),"bundled sentence model");
        Neural old=engine.neural, replacement=ModelAssets.builtin(ime);
        LocalPrediction<SentencePrior>.Preview first=PredictionFiles.SENTENCE.read(new ByteArrayInputStream(tiny(16)));
        LocalPrediction<SentencePrior>.Preview second=PredictionFiles.SENTENCE.read(new ByteArrayInputStream(tiny(32)));
        start(TYPE_CLASS_TEXT,0); flush(); type("nihao"); flush();
        String visible=view.candidates.get(0);
        first.install(ime);
        PredictionDelivery.model(WordPack.EMPTY,replacement,0,false);
        second.install(ime);
        PredictionDelivery.words(WordPack.EMPTY,false);
        flush();
        check(sentence(engine)==initial && engine.neural==old,"models pinned during composition");
        check(view.candidates.get(0).equals(visible),"candidate preserved during switch");
        ime.onKey("SPACE"); flush();
        check(ime.editor.fixed.equals(visible),"displayed candidate confirmed");
        check(sentence(engine).score(0,"中")==-2 && engine.neural==replacement,"independent slots, latest wins");
        ime.onFinishInput(); flush();
        Path file=ime.getFilesDir().toPath().resolve("sentence.local");
        byte[] saved=Files.readAllBytes(file);
        Engine cold=new Engine();
        PredictionFiles.SENTENCE.attach(ime,cold);
        check(sentence(cold).score(0,"中")==-2 && second.digest.equals(PredictionFiles.SENTENCE.status()),"cold reload");
        for (byte[] invalid:new byte[][]{new byte[0],new byte[6*1024*1024+1],java.util.Arrays.copyOf(tiny(1),30),
                java.util.Arrays.copyOf(tiny(1),32)}) {
            try {
                PredictionFiles.SENTENCE.read(new ByteArrayInputStream(invalid)).install(ime);
                throw new AssertionError("accepted invalid WX01");
            } catch (IOException expected) { }
        }
        Path temp=file.resolveSibling("sentence.local.tmp");
        Files.createDirectory(temp);
        try {
            first.install(ime);
            throw new AssertionError("write should have failed");
        } catch (IOException expected) { }
        finally { Files.delete(temp); }
        flush();
        check(java.util.Arrays.equals(saved,Files.readAllBytes(file)) && sentence(engine).score(0,"中")==-2,
                "invalid replacement keeps disk and live models");
        saved[saved.length-1]^=1;
        Files.write(file,saved);
        PredictionFiles.SENTENCE.attach(ime,cold);
        check(LocalPrediction.DAMAGED.equals(PredictionFiles.SENTENCE.status()) &&
                sentence(cold).score(0,"你好")==initial.score(0,"你好"),"corrupted valid WX01 rejected");
        start(TYPE_CLASS_TEXT,0); flush(); type("nihao"); flush();
        PredictionFiles.SENTENCE.restore(ime);
        Neural pending=ModelAssets.builtin(ime);
        PredictionDelivery.model(WordPack.EMPTY,pending,0,false);
        PredictionDelivery.words(WordPack.EMPTY,true); flush();
        check(sentence(engine).score(0,"中")==-2 && engine.neural==replacement,
                "urgent words do not promote a queued character or neural model");
        ime.onKey("CLEAR"); flush();
        check(sentence(engine).score(0,"你好")==initial.score(0,"你好") && !Files.exists(file)
                && engine.neural==pending,
                "clear releases pending restore");
        ime.onFinishInput(); flush();
    }

    private static void restartDuringReset() throws Exception {
        android.content.Context context=new android.content.Context();
        File file=HabitStore.file(context);
        InputHabits old=new InputHabits();
        old.commit(InputHabits.KIND_FULL,1,false,2,false,false,false);
        old.save(file);
        java.util.ArrayDeque<Runnable> waiting=new java.util.ArrayDeque<>();
        check(HabitStore.attach(context,null).events>0,"old habits present");
        HabitStore.reset(context,waiting::add);
        check(HabitStore.attach(context,null).events==0,
                "a replacement service cannot resurrect records before deletion");
        waiting.remove().run();
        check(!file.exists(),"the queued reset deletes the old file");
    }

    private static void habitReset() throws Exception {
        InputHabits current=HabitStore.current(ime);
        current.keys.observe(KeyPredictor.PINYIN,"nihao");
        current.keys.observe(KeyPredictor.ENGLISH,"hello");
        HabitStore.changed();
        int before=current.events;
        check(before>0,"received Chinese choices");
        java.util.ArrayDeque<Runnable> waiting=new java.util.ArrayDeque<>();
        HabitStore.save(ime,waiting::add);
        File file=HabitStore.file(ime);
        Path blocker=Files.createDirectory(new File(file+".tmp").toPath());
        try {
            check(!HabitStore.clearLanguage(ime,false) && current.events==before,
                    "a failed reset must leave the active counters untouched");
        } finally { Files.delete(blocker); }
        check(HabitStore.clearLanguage(ime,false) && current.events==0,"clear Chinese counters");
        waiting.remove().run();
        InputHabits saved=InputHabits.load(file);
        java.util.Properties keys=new java.util.Properties();
        saved.keys.write(keys);
        check(saved.events==0 && !keys.containsKey("key_counts_"+KeyPredictor.PINYIN)
                && keys.containsKey("key_counts_"+KeyPredictor.ENGLISH),
                "reset invalidates older saves and keeps pending English data");
        check(HabitStore.clearLanguage(ime,true),"clear English counters");
        keys.clear();
        InputHabits.load(file).keys.write(keys);
        check(keys.isEmpty(),"both languages cleared");
    }

    private static void clipboard() throws Exception {
        android.content.Context context=new android.content.Context();
        context.prefs.putBoolean("clip_record",true);
        context.prefs.edit().putInt("clip_max",2).apply();
        java.util.ArrayDeque<Runnable> waiting=new java.util.ArrayDeque<>();
        ClipboardHistory history=new ClipboardHistory(context,waiting::add);
        long now=System.currentTimeMillis();
        check(history.record("test clip",now),"clipboard entry added");
        history.refresh();
        check(history.size()==1,"pending clipboard edit must survive an editor switch");
        context.prefs.edit().putInt("clip_clear_epoch",1).apply();
        ClipboardHistory.removeFile(context);
        waiting.remove().run();
        check(ClipboardHistory.timestamps(context).isEmpty(),"settings clear invalidates the queued write");

        history=new ClipboardHistory(context,waiting::add);
        history.load();
        check(!history.record("123456",now) && history.isEmpty(),"do not record short numbers");
        history.record("first",now-3);
        history.record("second",now-2);
        history.record("third",now-1);
        history.record("second",now);
        while (!waiting.isEmpty()) waiting.remove().run();
        history.load();
        check(history.size()==2 && "second".equals(history.selection(0)) && "third".equals(history.selection(1))
                && ClipboardHistory.timestamps(context).equals(java.util.Arrays.asList(now,now-1)),
                "history keeps text and timestamps paired when reordered and truncated");
        history.record("old",now-4000000L);
        check(history.selection(0)==null && history.size()==1,"expired entries are never inserted");
        context.prefs.putBoolean("clip_record",false);
        while (!waiting.isEmpty()) waiting.remove().run();
        check(!new File(context.getFilesDir(),"clips.txt").exists(),"disable removes pending records");
    }

    private static void settingsRoutes() {
        SettingsTab[] legacy = {SettingsTab.HOME, SettingsTab.INPUT, SettingsTab.RECORDS,
                SettingsTab.APPEARANCE, SettingsTab.PREDICTION};
        for (int i=0;i<legacy.length;i++) {
            check(legacy[i].id == i && SettingsTab.fromId(i) == legacy[i],"legacy destination "+i);
            check(legacy[i].acceptsLanguage() == (i == 1 || i == 4),"language detail owner "+i);
        }
        check(SettingsTab.fromId(-1) == SettingsTab.HOME && SettingsTab.fromId(999) == SettingsTab.HOME,
                "invalid saved destination");
    }

    public static void main(String[] args) throws Exception {
        settingsRoutes();
        Field f=ShurufaIME.class.getDeclaredField("worker"); f.setAccessible(true);
        worker=(ExecutorService)f.get(null);
        try {
            restartDuringReset();
            ime.onCreate(); view=(KeyboardView)ime.onCreateInputView(); flush();
            mixed(); orderedOutput(); switchedWhileWriting(); handReplacement(); handCommits(); retry(); saveOrder(); retryOtherStores(); habitReset(); models(); localFiles(); clipboard();
            System.out.println("✓ mixed candidates, ordered commits, failed-save retry, habit reset, model and PXT hot swap, fallback and clipboard");
        } finally { ime.onDestroy(); worker.shutdownNow(); }
    }
}
