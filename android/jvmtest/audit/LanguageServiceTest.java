package com.shurufa.ime;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import static android.text.InputType.TYPE_CLASS_TEXT;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

public final class LanguageServiceTest {
    static ExecutorService languages;
    static void ready() throws Exception {
        settled();
        languages.submit(()->{}).get(15,TimeUnit.SECONDS);
        settled();
    }
    static void run(Path path) throws Exception {
        ime.onCreate(); view=(KeyboardView)ime.onCreateInputView();
        ready();
        for (String[] sample : new String[][]{
                {"ja","kyouhatenki","今日は天気"},{"ko","dkssud","안녕"},{"es","espanol","español"},
                {"fr","bonjor","bonjour"},{"de","strasse","Straße"},{"pt","coracao","coração"},
                {"ru","прив","привет"}}) {
            String code=sample[0], keys=sample[1], word=sample[2];
            LanguagePacks.testing=LanguageTest.load(path,code);
            LanguageProfile p=LanguageProfile.forCode(code).get(0);
            ime.prefs.putString("mode",p.mode).putBoolean("predict_empty",false);
            start(TYPE_CLASS_TEXT,0); ready();
            check(view.candidates.isEmpty(),code+" empty predictions off");
            type(keys); ready();
            check(view.composing.equals(ScriptInput.compose(code,keys)),code+" composing "+view.composing);
            check(view.composing.equals(ime.editor.composing),code+" editor composing");
            check(first().equals(word),code+" first "+first());
            check(ime.keyPrior()!=null && ime.keyPrior().length==p.letters.length(),code+" touch prior");
            ime.onTool("expand");
            check(view.more && view.groups.get(0).get(0).equals(word),code+" expanded");
            int resets=view.resets;
            ime.onTool("more:0:0"); ready();
            check(ime.editor.fixed.equals(word+(code.equals("ja")?"":" ")),code+" commit "+ime.editor.fixed);
            check(view.more && !view.loading && view.resets>resets,code+" expanded follow-up");
            check(ime.prefs.getString("language_counts_"+code,"").isEmpty(),code+" default no learning");
            ime.onTool("expand");
            ime.onKey("LANG"); type("test"); ime.onKey("LANG"); ready();
            check(ime.editor.fixed.endsWith("test"),code+" to English and back");
            type(keys); ime.onKey("DEL"); ready();
            check(view.composing.equals(ScriptInput.compose(code,keys.substring(0,keys.length()-1))),code+" backspace");
            ime.onKey("CLEAR"); ready();
            check(ime.editor.composing.isEmpty(),code+" clear");
            finish();
            ime.prefs.putBoolean(LanguageSession.LEARN,true);
            start(TYPE_CLASS_TEXT,0); type(keys); ready();
            ime.onCandidate(0); ready();
            String record=ime.prefs.getString("language_counts_"+code,"");
            if(!code.equals("ja")) check(record.contains(word),code+" selected word");
            ime.onKey("DEL"); ready();
            check(ime.prefs.getString("language_counts_"+code,"").isEmpty(),code+" undo selection");
            finish();
            start(TYPE_CLASS_TEXT,PRIVATE); type(keys); ready();
            check(ime.keyPrior()==null && view.privacy,code+" no private prior");
            ime.onCandidate(0); ready();
            check(ime.prefs.getString("language_counts_"+code,"").isEmpty() && view.candidates.isEmpty(),
                    code+" no private follow-up or records");
            finish();
            CountDownLatch gate=new CountDownLatch(1);
            languages.execute(()->{try{gate.await(8,TimeUnit.SECONDS);}catch(Exception ignored){}});
            start(TYPE_CLASS_TEXT,0); type(keys);
            start(PASSWORD,0); type("xyz"); gate.countDown(); ready();
            check(ime.editor.fixed.equals("xyz") && view.candidates.isEmpty() && ime.keyPrior()==null,
                    code+" stale field");
            finish();
            ime.prefs.putBoolean(LanguageSession.LEARN,false);
            if(code.equals("ja")) {
                ime.prefs.putString("mode",LanguageProfile.forCode("ja").get(1).mode);
                start(TYPE_CLASS_TEXT,0); type("か゛っこう"); ready();
                check(first().equals("学校"),"kana voicing and gemination");
                ime.onKey("SPACE"); ready();
                check(ime.editor.fixed.equals("学校"),"Japanese conversion");
                finish();
            }
            System.out.println(code+" editor ok");
        }
        System.out.println("PASS "+checks+" downloaded IME assertions");
    }
    public static void main(String[] args) throws Exception {
        Field f=ShurufaIME.class.getDeclaredField("worker");
        f.setAccessible(true); worker=(ExecutorService)f.get(null);
        Field l=LanguageSession.class.getDeclaredField("TASKS");
        l.setAccessible(true); languages=(ExecutorService)l.get(null);
        try {run(Paths.get(args[0]));} finally {ime.onDestroy();worker.shutdownNow();languages.shutdownNow();}
    }
}
