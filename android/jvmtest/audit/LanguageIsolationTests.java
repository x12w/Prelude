package com.shurufa.ime;

import android.content.SharedPreferences;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

final class LanguageIsolationTests {
    private static void expressions() {
        SharedPreferences p=new SharedPreferences();
        p.putString("emoji_recent","🧪").putString("kaomoji_recent","QAQ");
        String[] all={"zh","en","ja","ko","es","fr","de","pt","ru"};
        String[] items={"🐱","🕊️","⛩️","☀️","🐯","🐨","🐠","🐶","🐷"};
        for (int i=0;i<all.length;i++) {
            String code=all[i];
            check(ExpressionHistory.read(p,code,false).isEmpty()
                    && ExpressionHistory.read(p,code,true).isEmpty(),"no guessing an owner for old expressions "+code);
            ExpressionHistory.Selection pick=new ExpressionHistory.Selection(p,code);
            pick.accept(p,items[i],false);
            pick.accept(p,Kaomoji.CATS[1][i],true);
        }
        for (int i=0;i<all.length;i++) {
            String code=all[i];
            check(ExpressionHistory.read(p,code,false).equals(Collections.singletonList(items[i]))
                    && ExpressionHistory.read(p,code,true).equals(Collections.singletonList(Kaomoji.CATS[1][i])),
                    "independent recently used expressions "+code);
        }
        ExpressionHistory.Selection stale=new ExpressionHistory.Selection(p,"en");
        ExpressionHistory.clear(p,"en");
        check(stale.accept(p,"🐶",false)==null && ExpressionHistory.read(p,"en",true).isEmpty()
                && ExpressionHistory.read(p,"en",false).isEmpty(),"delayed English receipt cannot undo a clear");
        check(ExpressionHistory.read(p,"zh",false).equals(Collections.singletonList("🐱"))
                && ExpressionHistory.read(p,"ko",true).size()==1,"clear English respects Chinese and Korean");
        p.putString("language_counts_fr","2\tsalut\n7\tmerci\n").putString("language_counts_es","3\tsalut\n");
        LanguageSession.forget(p,"fr","salut");
        check(LanguageSession.savedCounts(p,"fr").size()==1 && LanguageSession.savedCounts(p,"fr").get("merci")==7
                && LanguageSession.savedCounts(p,"es").get("salut")==3,"forget one learned word within language");
    }

    private static void keys() {
        SharedPreferences p=new SharedPreferences();
        p.edit().putFloat("touch_ox",.22f).putFloat("touch_oy",.11f).apply();
        TouchCalibration live=new TouchCalibration(p);
        check(live.current("english").offsetX==0 && live.current("qwerty").offsetY==0,
                "unscoped legacy calibration ignored");
        for (int i=0;i<80;i++) {
            live.observe("english",.22,-.09);
            live.observe("qwerty",-.09,.11);
            live.observe("wubi",.09,.14);
        }
        for (TouchCalibration c:Arrays.asList(live,new TouchCalibration(p))) {
            check(c.current("english").offsetX>.15 && c.current("english").offsetY<0
                    && c.current("qwerty").offsetX<0 && c.current("wubi").offsetY>0,
                    "different offsets before and after keyboard recreation");
        }
        TouchCalibration.clearLanguage(p,true);
        check(live.current("english").offsetX==0 && live.current("wubi").offsetY>0
                && new TouchCalibration(p).current("qwerty").offsetX<0,"clear English calibration only");
        KeyCounts stats=new KeyCounts();
        KeyCounts.Receipt en=stats.observe(KeyPredictor.ENGLISH,"hello");
        stats.clearLanguage(false);
        en.undo();
        Properties data=new Properties();
        stats.write(data);
        check(data.isEmpty(),"clearing Chinese does not invalidate an English undo");
    }

    private static void editor() throws Exception {
        ime.prefs.putString("mode","qwerty").putBoolean("zh_en_cand",true);
        normal();
        EnglishEngine g=ShurufaIME.english();
        g.clearUser(); g.learn(null,"zextestword");
        check(g.rank("zextestword")==0 && g.dictionaryRank("zextestword")==Integer.MAX_VALUE
                && g.dictionaryCompletions("zextestword",6).isEmpty(),"Chinese lookup cannot read English records");
        ExpressionHistory.clear(ime.prefs,"zh");
        ExpressionHistory.clear(ime.prefs,"en");
        type("zextestword"); settled();
        check(!view.candidates.contains("zextestword"),"no learned English suggestion in Chinese");
        ime.onKey("CLEAR"); type("hello"); settled();
        check(view.candidates.contains("hello"),"bundled English dictionary remains available");
        ime.onCandidate(view.candidates.indexOf("hello")); settled();
        check(!g.hasUserWord("hello"),"Chinese mixed suggestion never trains English");
        ime.onKey("EMO:🐱"); ime.onKey("KAO:QAQ"); settled();
        ime.onKey("LANG"); ime.onTool("emoji");
        check(view.emojiRecent.isEmpty() && view.faceRecent.isEmpty(),"no Chinese panel contents in English");
        ime.onTool("emoji");
        ime.onKey("EMO:🌹"); ime.onKey("KAO:(T_T)"); settled();
        ime.onKey("LANG"); ime.onTool("emoji");
        check(view.emojiRecent.equals(Collections.singletonList("🐱")) && view.faceRecent.equals(Collections.singletonList("QAQ")),
                "Chinese recents restored independently");
        ime.onTool("emoji"); finish();
        normal(); ime.onKey("LANG"); ime.onTool("emoji");
        check(view.emojiRecent.equals(Collections.singletonList("🌹")) && view.faceRecent.equals(Collections.singletonList("(T_T)")),
                "English lists restored on reopening");
        ExpressionHistory.clear(ime.prefs,"en");
        check(view.emojiRecent.isEmpty() && view.faceRecent.isEmpty(),"clear updates a visible panel");
        ime.onTool("emoji"); finish();
        g.clearUser();
        normal(); ime.editor.fixed="bonjour "; ime.onKey("LANG");
        type("hello"); ime.onKey("SPACE"); type("world"); ime.onKey("SPACE"); settled(); finish();
        check(savedEnglish().stream().noneMatch(x->x.startsWith("B\tbonjour "))
                && savedEnglish().stream().anyMatch(x->x.startsWith("B\thello world\t")),
                "learn pairs only within accepted English text");
        java.lang.reflect.Field prior=ShurufaIME.class.getDeclaredField("enPrev");
        prior.setAccessible(true);
        normal(); ime.onKey("LANG");
        type("hello"); ime.onKey("SPACE"); type("world"); ime.onKey("SPACE"); settled();
        check("hello world".equals(prior.get(ime)),"two accepted English words in the same field");
        ime.onKey("DEL"); settled();
        check(prior.get(ime)==null,"backspace discards the optimistic English context");
        finish();
        normal(); ime.onKey("LANG");
        type("hello"); ime.onKey("SPACE"); settled();
        check("hello".equals(prior.get(ime)),"fresh field starts with its own word");
        ime.onUpdateSelection(6,6,0,1,-1,-1);
        check(prior.get(ime)==null,"selection invalidates English predictions");
        finish();
        normal(); ime.onKey("LANG");
        type("hello"); ime.onKey("SPACE"); settled();
        Field lastEdit=ShurufaIME.class.getDeclaredField("lastOwnEdit");
        lastEdit.setAccessible(true);
        lastEdit.setLong(ime,android.os.SystemClock.uptimeMillis());
        ime.onUpdateSelection(5,5,6,6,-1,-1);
        check("hello".equals(prior.get(ime)),"one space acknowledges replaced English composition");
        lastEdit.setLong(ime,android.os.SystemClock.uptimeMillis());
        ime.onUpdateSelection(6,6,0,0,-1,-1);
        check(prior.get(ime)==null,"fast cursor move retires English phrase");
        finish();
        normal(); ime.onKey("LANG"); ime.editor.accepts=false;
        try {
            type("hello"); ime.onKey("SPACE"); settled();
            check(prior.get(ime)==null && ime.editor.fixed.isEmpty(),"a refused edit cannot seed the next word");
        } finally { ime.editor.accepts=true; finish(); }
        normal();
        CountDownLatch gate=pause();
        try {
            type("nihao"); ime.onKey("LANG"); type("pig"); ime.onCandidate(view.candidates.indexOf("🐖"));
            ime.onKey("LANG");
        } finally { gate.countDown(); }
        settled();
        check(ime.editor.fixed.equals("你好🐖"),"ordered delayed multilingual commit "+ime.editor.fixed);
        check(ExpressionHistory.read(ime.prefs,"en",false).contains("🐖")
                && !ExpressionHistory.read(ime.prefs,"zh",false).contains("🐖"),"delayed emoji belongs to original language");
        finish();
        g.clearUser();
        ShurufaIME.engine().user.clear();
        ExpressionHistory.clear(ime.prefs,"zh");
        ExpressionHistory.clear(ime.prefs,"en");
    }

    private static void verifyWordKeys(int mode,String prefix) throws Exception {
        settled();
        Field pool=KeyPredictor.class.getDeclaredField("THREAD");
        pool.setAccessible(true);
        java.util.concurrent.FutureTask<Void> done=new java.util.concurrent.FutureTask<>(()->null);
        ((java.util.concurrent.Executor)pool.get(null)).execute(done);
        done.get(20,java.util.concurrent.TimeUnit.SECONDS);
        Field keyState=ShurufaIME.class.getDeclaredField("keyState");
        keyState.setAccessible(true);
        float[] base=((KeyPredictor.State)keyState.get(ime)).current(mode,prefix);
        check(base!=null,"ready key prior "+mode+" "+prefix);
        float[] saved=base.clone();
        float[] weighted=ime.keyPrior();
        check(weighted!=null && !Arrays.equals(base,weighted),"visible candidates affect keys "+mode+" "+prefix);
        double sum=0;
        for (float v:weighted) sum+=v;
        check(Math.abs(1-sum)<.0001 && Arrays.equals(base,saved)
                && Arrays.equals(weighted,ime.keyPrior()),"immutable normalized key prior");
    }

    private static void contextKeys() throws Exception {
        EditorInfo info=new EditorInfo();
        info.inputType=InputType.TYPE_CLASS_TEXT;
        Engine engine=ShurufaIME.engine();
        ime.prefs.putBoolean("predict_next",true).putBoolean("touch_prior",true)
                .putBoolean("prefer_chat",true).putBoolean("instant_learning",false);
        for (String layout:new String[]{"qwerty","t9","english"}) {
            boolean english=layout.equals("english"), nine=layout.equals("t9");
            ime.prefs.putString("mode",nine ? "t9" : "qwerty").putBoolean("start_english",english);
            ime.editor=new InputConnection();
            ime.editor.fixed=english ? "when you have a minute could you please give me a "
                    : "明天出门记得一定要注意";
            ime.onStartInputView(info,false);
            int mode=english ? KeyPredictor.ENGLISH : nine ? KeyPredictor.T9 : KeyPredictor.PINYIN;
            verifyWordKeys(mode,"");
            if (!english) {
                Engine.Candidate row=engine.predictNext(3).get(0);
                check(engine.keyMass(row,nine)!=null && engine.keyMass(row,!nine)==null,"key layout isolation");
                engine.offerNext=false;
                check(engine.keyMass(row,nine)==null,"prediction toggle retires contextual keys");
                engine.offerNext=true;
                engine.setContext("今天是个好日子");
                check(engine.keyMass(row,nine)==null,"earlier editor key distribution expires");
                engine.setContext(ime.editor.fixed);
            }
            if (nine) ime.onKey("T2"); else type(english ? "c" : "a");
            verifyWordKeys(mode,english ? "c" : nine ? "2" : "a");
            ime.prefs.putBoolean("privacy",true); settled();
            check(ime.keyPrior()==null,"private span has no word keys");
            finish();
            check(ime.keyPrior()==null,"inactive field has no word keys");
            ime.prefs.putBoolean("privacy",false);
        }
        ime.prefs.edit().remove("start_english").remove("instant_learning").putString("mode","qwerty").apply();
    }

    private static void earlyCompletions() throws Exception {
        Engine e=ShurufaIME.engine();
        String prefix="明天出门记得一定要注意";
        EditorInfo info=new EditorInfo();
        info.inputType=InputType.TYPE_CLASS_TEXT;
        ime.prefs.putString("mode","qwerty").putBoolean("predict_next",true)
                .putBoolean("predict_complete",true).putBoolean("prefer_chat",true)
                .putBoolean("incomplete_rank",true);
        ime.editor=new InputConnection();
        ime.editor.fixed=prefix;
        ime.onStartInputView(info,false); settled();
        for (boolean nine:new boolean[]{false,true}) {
            e.t9=nine;
            for (String letters:new String[]{"a","an"}) {
                String code=nine ? Engine.toT9(letters) : letters;
                java.util.List<Engine.Candidate> first=e.query(code,false);
                java.util.List<Engine.Candidate> ranked=e.rerankCopy(first);
                Engine.Candidate offered=ranked.get(2);
                check(!ranked.get(0).completion && offered.completion && offered.text.equals("安全")
                        && offered.consumed==code.length(),"contextual expansion "+code);
                check(e.current(offered),"current expansion "+code);
                e.offerCompletions=false;
                check(!e.current(offered) && e.selectDeferred(code,offered,false).commit==null,
                        "cannot accept expansion after disabling "+code);
                for (Engine.Candidate item:e.rerankCopy(first))
                    check(!item.completion,"no expansion in a delayed pass "+code);
                e.offerCompletions=true;
                e.offerNext=false;
                check(!e.current(offered),"old expansion expires with predictions "+code);
                if (code.length()==1) for (Engine.Candidate item:e.rerankCopy(first))
                    check(!item.completion,"no contextual expansion when predictions off "+code);
                e.offerNext=true;
            }
        }
        e.t9=false;
        type("a"); settled();
        String automatic=view.candidates.get(0);
        check(!automatic.equals("安全") && view.candidates.indexOf("安全")==2,"tap-only expansion shown in IME " + view.candidates + " ctx=" + ime.editor.fixed);
        ime.onKey("SPACE"); settled();
        check(ime.editor.fixed.equals(prefix+automatic),"space keeps direct spelling");
        finish();
        ime.editor=new InputConnection();
        ime.editor.fixed=prefix;
        ime.onStartInputView(info,false); settled();
        type("a"); settled(); ime.onCandidate(view.candidates.indexOf("安全")); settled();
        check(ime.editor.fixed.equals(prefix+"安全"),"manual tap commits the whole expansion once");
        // Model two callbacks inside the debounce interval, first the IME
        // insertion and then a jump to another line with a different topic.
        int end=ime.editor.fixed.length();
        Field lastEdit=ShurufaIME.class.getDeclaredField("lastOwnEdit");
        lastEdit.setAccessible(true);
        lastEdit.setLong(ime,android.os.SystemClock.uptimeMillis());
        ime.onUpdateSelection(prefix.length(),prefix.length(),end,end,-1,-1);
        settled();
        check(!view.candidates.isEmpty(),"insertion acknowledgement keeps candidates");
        String earlier="我今天准备和朋友一起去看";
        ime.editor.fixed=earlier;
        lastEdit.setLong(ime,android.os.SystemClock.uptimeMillis());
        ime.onUpdateSelection(end,end,earlier.length(),earlier.length(),-1,-1);
        settled();
        Field field=Engine.class.getDeclaredField("context");
        field.setAccessible(true);
        check(earlier.equals(field.get(e)),"rapid movement after a commit uses the new cursor position");
        finish();
        e.user.clear();
    }

    private static void cursorContext() throws Exception {
        Engine engine=ShurufaIME.engine();
        Field context=Engine.class.getDeclaredField("context");
        context.setAccessible(true);
        Field model=Engine.class.getDeclaredField("daily");
        model.setAccessible(true);
        Field state=DailyWords.class.getDeclaredField("last");
        state.setAccessible(true);
        DailyWords words=(DailyWords)model.get(engine);
        check(words!=null,"bundled whole-word scorer loaded by the service");
        String topic="我今天刚买了明天早上出发的火车票";
        String suffix="，我刚刚已经把要带的行李全都收拾好了，明天早上你要是有空的话，能不能提前半个小时开车送我去";
        String prefix="上面一行是无关的内容。"+topic+suffix;
        EditorInfo info=new EditorInfo();
        info.inputType=InputType.TYPE_CLASS_TEXT;
        ime.prefs.putString("mode","qwerty").putBoolean("predict_next",true);
        ime.editor=new InputConnection();
        ime.editor.fixed=prefix;
        ime.onStartInputView(info,false);
        settled();
        String visible=prefix.substring(prefix.length()-64);
        check(visible.equals(context.get(engine)) && visible.contains("火车票"),
                "initial editor read keeps long context");
        check(((int[])state.get(words)).length>48,"model actually receives more than 48 characters");
        ArrayList<String> expected=new ArrayList<>();
        for (Engine.Candidate c:engine.predictNext(3)) expected.add(c.text);
        check(expected.size()==3 && view.candidates.size()>=3 && expected.equals(view.candidates.subList(0,3)),
                "editor shows the engine's long-context top three");
        ime.onUpdateSelection(prefix.length(),prefix.length(),2,10,-1,-1);
        settled();
        check("".equals(context.get(engine)) && state.get(words)==null && view.candidates.isEmpty(),
                "selection retires both suggestions and cached word scores");
        String moved="我临时买到了回家的飞机票"+suffix;
        ime.editor.fixed=moved;
        ime.onUpdateSelection(2,10,moved.length(),moved.length(),-1,-1);
        settled();
        check(moved.equals(context.get(engine)) && !view.candidates.isEmpty(),"cursor change reads new prefix");
        type("nihao"); settled();
        check(moved.equals(context.get(engine)),"first pinyin input preserves long prefix");
        ime.onKey("CLEAR"); settled();
        ime.prefs.putBoolean("privacy",true); settled();
        check("".equals(context.get(engine)) && state.get(words)==null,"privacy clears previous topic");
        ime.prefs.putBoolean("privacy",false); settled();
        check("".equals(context.get(engine)) && state.get(words)==null,"leaving privacy does not reread old text");
        enter("nihao"); settled();
        check("你好".equals(context.get(engine)),"fresh accepted text starts a new context");
        finish();
        check("".equals(context.get(engine)) && state.get(words)==null,"field end clears daily cache");
        engine.user.clear();
    }

    static void run() throws Exception {
        int start=checks;
        expressions(); keys(); editor(); cursorContext(); earlyCompletions(); contextKeys();
        System.out.println("Language isolation "+(checks-start)+" assertions");
    }
}
