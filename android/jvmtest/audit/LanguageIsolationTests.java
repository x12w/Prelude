package com.shurufa.ime;

import android.content.SharedPreferences;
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

    static void run() throws Exception {
        int start=checks;
        expressions(); keys(); editor();
        System.out.println("Language isolation "+(checks-start)+" assertions");
    }
}
