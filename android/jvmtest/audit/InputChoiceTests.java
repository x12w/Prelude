package com.shurufa.ime;

import android.content.SharedPreferences;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.concurrent.ExecutorService;

import static android.content.res.AssetManager.opened;
import static android.text.InputType.TYPE_CLASS_TEXT;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

public final class InputChoiceTests {
    private static void unfinished(SharedPreferences p) throws Exception {
        final String sw=CompositionExit.SWITCH, hide=CompositionExit.HIDE;
        final String[] outcomes={"你好","nihao",""};
        check(CompositionExit.read(p,sw)==0 && CompositionExit.read(p,hide)==0,"default first choice");
        for(int item=0;item<3;item++) {
            int other=(item+1)%3;
            p.edit().putInt(sw,item).putInt(hide,other).apply();
            check(InputChoices.activate(p,"qwerty"),"prepare switching");
            normal();
            type("nihao"); settled();
            ime.onKey("LANG"); settled();
            check(ime.editor.fixed.equals(outcomes[item]) && !view.nativeMode,"switch "+item+" "+ime.editor.fixed);
            finish(); normal();
            type("nihao"); settled();
            ime.onTool("hide"); ime.onFinishInputView(false); ime.onWindowHidden(); settled();
            check(ime.editor.fixed.equals(outcomes[other]),"hide once "+other+" "+ime.editor.fixed);
            finish(); normal();
            type("nihao"); settled();
            ime.onFinishInputView(false); ime.onWindowHidden(); settled();
            check(ime.editor.fixed.equals(outcomes[other]),"system back "+other+" "+ime.editor.fixed);
            finish(); normal();
            type("nihao"); settled();
            ime.onTool("mode:t9"); settled();
            check(ime.editor.fixed.equals(outcomes[item]),"layout menu "+item);
            finish(); normal();
            for(char n:"64426".toCharArray()) ime.onKey("T"+n);
            settled();
            String expected=item==0 ? first() : item==1 ? "64426" : "";
            ime.onTool("mode:qwerty"); settled();
            check(ime.editor.fixed.equals(expected),"nine key "+item+" "+ime.editor.fixed);
            finish(); normal();
            ime.onKey("LANG"); type("Teh"); settled();
            String eng="Teh";
            check(ime.editor.composing.isEmpty() && ime.editor.fixed.equals(eng),"English already inserted");
            ime.onKey("LANG"); settled();
            check(ime.editor.fixed.equals(eng) && ime.editor.composing.isEmpty(),
                    "English switch "+item+" "+ime.editor.fixed);
            finish(); normal();
            ime.onKey("LANG"); type("Teh"); settled();
            ime.onFinishInputView(false); ime.onWindowHidden(); settled();
            check(ime.editor.fixed.equals(eng) && ime.editor.composing.isEmpty(),
                    "English close "+other+" "+ime.editor.fixed);
            finish(); normal();
            java.util.concurrent.CountDownLatch gate=pause();
            try { type("nihao"); ime.onKey("LANG"); type("X"); } finally { gate.countDown(); }
            settled();
            check(ime.editor.fixed.equals(outcomes[item]+"X") && ime.editor.composing.isEmpty(),"queued switch "+item);
            finish();
        }
        p.edit().putInt(sw,1).putInt(hide,2).apply();
        normal(); type("xi'an"); ime.onKey("LANG"); settled();
        check("xi'an".equals(ime.editor.fixed),"preserve typed separators");
        finish(); normal(); type("v1+2"); ime.onKey("LANG"); settled();
        check("v1+2".equals(ime.editor.fixed),"literal tool code");
        finish(); normal(); type("nihao"); settled();
        ime.editor=new android.view.inputmethod.InputConnection();
        ime.onFinishInputView(false); ime.onWindowHidden(); settled();
        check(ime.editor.fixed.isEmpty() && ime.editor.composing.isEmpty(),"old editor must not target new field");
        finish();
        p.edit().putInt(sw,0).putInt(hide,0).apply();
        normal();
        java.util.concurrent.CountDownLatch gate=pause();
        try {
            type("nihao"); ime.onTool("hide");
            ime.editor=new android.view.inputmethod.InputConnection();
            ime.onStartInput(new android.view.inputmethod.EditorInfo(),false);
        } finally { gate.countDown(); }
        settled();
        check(ime.editor.fixed.isEmpty(),"queued conversion cannot cross onStartInput");
        finish(); normal(); ime.onTool("hide"); settled();
        check(ime.editor.fixed.isEmpty(),"never accept starter on hide");
        finish();
    }
    private static LinkedHashSet<String> modes(String... values) {
        return new LinkedHashSet<>(Arrays.asList(values));
    }
    private static float[] keyScores() throws Exception {
        settled();
        Field field=KeyPredictor.class.getDeclaredField("THREAD");
        field.setAccessible(true);
        ((ExecutorService)field.get(null)).submit(()->{}).get(10,java.util.concurrent.TimeUnit.SECONDS);
        return ime.keyPrior();
    }
    private static void verify() throws Exception {
        SharedPreferences old=new SharedPreferences();
        old.putBoolean("onboarded",true).putBoolean("neural",false).putString("mode","wubi")
                .putBoolean("start_english",true).putBoolean("touch_prior",false);
        InputChoices.bootstrap(old);
        check(InputChoices.primary(old).equals("english") && InputChoices.modes(old).length==6,
                "upgrade preserves active keyboard");
        check(!InputChoices.option(old,"en",InputChoices.KEYS) && !InputChoices.option(old,"zh",InputChoices.CANDIDATES),
                "upgrade preserves prediction opt-outs");
        check(InputChoices.quick(old).equals(Arrays.asList("wubi","english")),"respect prior Chinese method");
        shortcutTests();
        SharedPreferences p=ime.prefs;
        InputChoices.bootstrap(p);
        check(InputChoices.modes(p).length==0 && InputChoices.primary(p).isEmpty(),"nothing enabled");
        check(p.getString("mode",null)==null && InputChoices.resources(p)==0,"no preset resources");
        check(!InputChoices.save(p,"zh",modes("qwerty"),false,false,false),"decline a broken Pinyin setup");
        check(!InputChoices.save(p,"zh",modes("english"),true,false,false),"foreign method rejected");
        check(!InputChoices.save(p,"zh",modes("hand"),false,false,true),"handwriting does not use key predictions");
        check(!InputChoices.save(p,"zh",modes("qwerty","ext.ms.fake"),true,true,true),"no unknown keyboard");
        check(!InputChoices.save(p,"en",modes("english"),false,true,true),"no model without dictionary");
        check(!InputChoices.activate(p,"english") && !InputChoices.activate(p,"qwerty"),"no implicit activation");
        ime.onCreate();
        view=(KeyboardView)ime.onCreateInputView();
        start(TYPE_CLASS_TEXT,0); type("hello"); settled();
        check(!view.configured && ime.editor.fixed.isEmpty() && ime.editor.composing.isEmpty()
                && opened.isEmpty(),"unconfigured keyboard does not process input or load assets "+opened);
        finish();

        TrialTyping demo=new TrialTyping(ime,false);
        for (String layout:new String[]{"qwerty","wubi","hand"}) {
            demo.input("MODE:"+layout,null,null);
            TrialTyping.Result result=layout.equals("hand")
                    ? demo.input("INK",null,java.util.Collections.singletonList(new float[]{2,5,127,4}))
                    : demo.input("a",null,null);
            check(opened.isEmpty() && result.labels.isEmpty() && result.prior==null,
                    "inactive layout editor avoids dictionary and model access "+layout);
        }
        check(InputChoices.save(p,"en",modes("english"),false,false,false),"English raw input");
        InputChoices.bootstrap(p);
        check(InputChoices.primary(p).equals("english") && p.getString("mode",null)==null,
                "English alone has no Chinese companion");
        KeyboardGuideState guide=new KeyboardGuideState(p);
        check(guide.drafts.modes.length==1 && guide.page().mode.equals("english")
                && guide.target(0).equals("hello") && guide.save(p),"English-only setup");
        check(guide.check("HELLO",false)==KeyboardGuideState.MATCH && guide.next()==KeyboardGuideState.DIGITS,
                "only chosen practice");
        start(TYPE_CLASS_TEXT,0); type("Hello"); settled();
        check(view.configured && ime.editor.fixed.equals("Hello") && view.candidates.isEmpty()
                && ime.keyPrior()==null && ShurufaIME.english()==null && ShurufaIME.engine()==null,
                "raw input and models off");
        finish();
        check(!opened.contains("lexicon.tsv") && !opened.contains("en_words.tsv") && !opened.contains("keys.onnx"),
                "raw mode avoids dictionaries and both models "+opened);

        check(InputChoices.save(p,"en",modes("english"),false,false,true),"keys only");
        normal(); type("Th");
        float[] th=keyScores();
        check(ime.editor.fixed.equals("Th") && ime.editor.composing.isEmpty() && view.candidates.isEmpty()
                && th!=null && !opened.contains("en_words.tsv"),"direct English uses key model only");
        type("e");
        float[] the=keyScores();
        check(the!=null && !Arrays.equals(th,the),"raw English key prefix changes prior");
        ime.onKey("DEL");
        check(Arrays.equals(th,keyScores()) && ime.editor.fixed.equals("Th"),"erase last raw key");
        ime.onKey("SPACE");
        float[] empty=keyScores();
        check(empty!=null && !Arrays.equals(th,empty),"space ends direct prefix");
        type("Th");
        check(Arrays.equals(th,keyScores()),"prefix restored");
        p.putBoolean("privacy",true);
        check(keyScores()==null,"direct prefix discarded on privacy change");
        p.putBoolean("privacy",false);
        check(Arrays.equals(empty,keyScores()),"direct prefix cannot reappear");
        finish();

        java.util.concurrent.CountDownLatch coldEnglish=pause();
        check(InputChoices.save(p,"en",modes("english"),true,false,false),"English base only");
        try {
            start(TYPE_CLASS_TEXT,0); type("hello");
            check(ime.editor.fixed.equals("hello") && ime.editor.composing.isEmpty(),"English opening prefix");
        } finally { coldEnglish.countDown(); }
        settled();
        check(view.candidates.contains("hello") && ime.keyPrior()==null && ShurufaIME.engine()==null,"English independent");
        ime.onKey("SPACE"); settled(); finish();
        check(opened.contains("en_words.tsv") && !opened.contains("en_bigram.tsv") && !opened.contains("lexicon.tsv"),
                "English dictionary only "+opened);
        EnglishEngine restored=new EnglishEngine(); restored.loadUser(ShurufaIME.enUserFile(ime));
        check(restored.userWords().size()==1 && restored.userWords().get(0)[0].equals("hello")
                && !ShurufaIME.userFile(ime).exists(),"English-only learning survives reload without a Chinese user file");
        check(InputChoices.save(p,"en",modes("english"),true,true,true),"English both models");
        normal(); type("hel"); settled();
        check(opened.contains("en_bigram.tsv") && opened.contains("keys.onnx") && !opened.contains("model.onnx")
                && ime.keyPrior()!=null && ShurufaIME.engine()==null,"English keys and next words independently "+opened);
        finish();

        normal(); type("Teh"); settled();
        check(InputChoices.save(p,"en",modes("english"),false,false,false),"turn dictionary off mid-word");
        type("AB"); settled();
        check(ime.editor.fixed.equals("TehAB") && ime.editor.composing.isEmpty() && view.candidates.isEmpty()
                && ime.keyPrior()==null,"finish English literally when removing resources");
        finish();
        check(InputChoices.save(p,"en",modes("english"),true,true,true),"restore English");
        check(InputChoices.save(p,"zh",modes("t9","qwerty"),true,false,false),"two Chinese methods");
        check(InputChoices.primary(p).equals("english") && InputChoices.activate(p,"qwerty"),"selection stays explicit");
        normal(); type("nihao"); settled();
        check(DecoderResources.chineseReady(),"initial dictionary attachments complete");
        check(ShurufaIME.engine()!=null && ShurufaIME.engine().neural==null
                && !opened.contains("model.onnx") && ime.keyPrior()==null && first().equals("你好"),
                "Pinyin without neural model "+opened);
        check(InputChoices.setQuick(p,Arrays.asList("english","t9")),"omit current keyboard from custom cycle");
        settled();
        check(ime.editor.fixed.isEmpty() && first().equals("你好"),"editing shortcuts does not commit a word");
        ime.onKey("LANG"); settled();
        check(!view.nativeMode && ime.editor.fixed.equals("你好") && InputChoices.primary(p).equals("qwerty"),
                "finish draft before switching");
        ime.onTool("mode:hand"); check(!view.nativeMode,"ignore disabled handwriting");
        ime.onTool("mode:t9"); settled();
        check(view.nativeMode && view.layout.equals("t9") && InputChoices.primary(p).equals("t9"),"menu persists");
        finish();
        unfinished(p);
        InputChoices.setQuick(p,null);
        check(InputChoices.activate(p,"qwerty"),"prepare pending phonetic input");
        normal(); settled();
        java.util.concurrent.CountDownLatch typing=pause();
        try {
            type("nihao");
            check(InputChoices.disable(p,"zh",false),"suspend during pending phonetic lookup");
            type("ABC");
        } finally { typing.countDown(); }
        settled();
        check((ime.editor.fixed+ime.editor.composing).equals("你好ABC") && !view.nativeMode && ShurufaIME.engine()==null,
                "finalize Pinyin before dropping the dictionary "+ime.editor.fixed+"/"+ime.editor.composing);
        finish();
        check(!DecoderResources.chineseReady(),"no ready flag after dictionary retirement");
        check(InputChoices.resume(p,"zh"),"resume suspended Chinese");
        check(InputChoices.disable(p,"en",false),"disable English");
        check(InputChoices.save(p,"zh",modes("qwerty"),true,true,true),"Chinese models");
        normal(); type("ni"); settled();
        check(ShurufaIME.engine().neural!=null && ShurufaIME.english()==null && ime.keyPrior()!=null
                && opened.contains("model.onnx"),"Chinese isolated");
        finish();
        check(!opened.contains("nine-initials.bin") && !opened.contains("nine-order.bin")
                && !opened.contains("nine-short.bin") && !opened.contains("nine-phrases.bin"),
                "full keyboard alone should not load digit resources");
        check(InputChoices.save(p,"zh",modes("qwerty","t9"),true,true,true)
                && InputChoices.activate(p,"t9"),"activate nine-key with candidate predictions");
        normal();
        for (char key:Engine.toT9("wmyqqcfb").toCharArray()) ime.onKey("T"+key);
        settled();
        int index=view.candidates.indexOf("我们一起去吃饭吧");
        check(opened.contains("nine-initials.bin") && opened.contains("nine-order.bin")
                && opened.contains("nine-short.bin") && opened.contains("nine-phrases.bin")
                && index>=0 && index<5,"deferred nine-key reply "+view.candidates);
        ime.onCandidate(index);
        settled();
        check(ime.editor.fixed.equals("我们一起去吃饭吧") && ime.editor.composing.isEmpty(),
                "commit all nine-key initials exactly once");
        finish();
        check(InputChoices.setLayout(p,"t9",false),"retire only the digit keyboard");
        normal(); settled();
        Field encoder=Engine.class.getDeclaredField("nineInitials");
        encoder.setAccessible(true);
        check(ShurufaIME.engine().neural!=null && encoder.get(ShurufaIME.engine())==null,
                "retire digit resources while keeping the full keyboard model");
        finish();
        check(InputChoices.save(p,"zh",modes("qwerty"),true,false,false),"toggle off");
        normal(); type("ni"); settled();
        check(ShurufaIME.engine().neural==null && ime.keyPrior()==null,"live model retirement");
        finish();
        check(!InputChoices.disable(p,"zh",false),"settings retains usable input");
        coldShapes(p);
        android.content.res.AssetManager.unavailable="en_words.tsv";
        try {
            check(InputChoices.save(p,"en",modes("english"),true,true,false),"English selection");
            check(InputChoices.save(p,"zh",modes("qwerty"),true,false,false) && InputChoices.activate(p,"qwerty"),
                    "select Chinese");
            normal(); type("nihao"); settled();
            check(ShurufaIME.english()==null && first().equals("你好"),"one dictionary failure stays local");
            finish();
        } finally { android.content.res.AssetManager.unavailable=null; }
        check(InputChoices.activate(p,"english"),"return to English");
        normal(); type("hello"); settled();
        check(view.candidates.contains("hello") && ShurufaIME.engine()!=null,"cold retry recovers English only");
        finish();
        LanguagePacks.testEnglish="local-test";
        check(InputChoices.save(p,"en",modes("english"),true,true,true),"separate English model");
        normal(); type("hel"); settled();
        KeyPredictor previous=KeyModels.downloaded();
        check(previous!=null && previous.available(),"English revision loaded");
        finish();
        android.content.res.AssetManager.unavailable="en_words.tsv";
        try {
            LanguagePacks.testEnglish="";
            p.edit().putInt(LanguagePacks.REVISION,p.getInt(LanguagePacks.REVISION,0)+1).apply();
            normal(); settled();
            check(!previous.available() && KeyModels.downloaded()==null && ShurufaIME.english()==null,
                    "no stale English model when restoring built-in data fails");
            check(previous.next(KeyPredictor.ENGLISH,"","h")==null,"pending key request cancelled");
            finish();
        } finally { android.content.res.AssetManager.unavailable=null; }
        normal(); type("hello"); settled();
        check(ShurufaIME.english()!=null && view.candidates.contains("hello"),"offline retry after removal");
        finish();
        System.out.println("PASS "+checks+" explicit input setup and isolated asset checks");
    }

    private static void swipeTests() {
        java.util.List<String> grid=Arrays.asList("a","b","c","d","e","f","g","h","i","j","k");
        ModeSwipe swipe=new ModeSwipe();
        check(ModeSwipe.columns(2,false)==2 && ModeSwipe.columns(2,true)==1,"vertical bilingual swipe");
        swipe.start(Arrays.asList("a","b"),"a",1,6,0);
        swipe.move(0,17);
        check(swipe.preview()==null,"normal menu keeps its drag threshold");
        swipe.move(1,17,true);
        check("b".equals(swipe.preview()),"short downward travel from bottom row");
        swipe.move(1,6,true);
        check(swipe.preview()==null,"held switch ignores finger jitter");
        swipe.start(grid,"e",3,9,0);
        int[][] moves={{0,30},{0,-30},{-40,4},{40,0},{15,15},{24,-24},{3,7}};
        String[] expected={"h","b","d","f",null,null,null};
        for (int i=0;i<moves.length;i++) {
            swipe.move(moves[i][0],moves[i][1]);
            check(java.util.Objects.equals(expected[i],swipe.preview()),"physical direction "+i);
        }
        swipe.start(grid,"i",3,9,0);
        swipe.move(90,0);
        check(swipe.preview()==null,"no row wrap");
        swipe.move(0,100);
        check(swipe.preview()==null,"no empty cells");
        swipe.start(grid,"g",3,9,0);
        swipe.move(0,50);
        check("j".equals(swipe.preview()) && swipe.page(0)==1,"cross page");
        check(!swipe.valid(grid.subList(0,10),"g",3,9,0) && !swipe.valid(grid,"g",3,6,0)
                && !swipe.valid(grid,"h",3,9,0),"stale grid");
        swipe.move(0,0);
        check(swipe.preview()==null && swipe.page(0)==0,"return to cancel");
        swipe.start(grid,"k",3,9,0);
        swipe.move(0,-40);
        check(swipe.preview()==null,"off the active page");
        swipe.start(grid,"k",3,9,1);
        swipe.move(0,-42);
        check("h".equals(swipe.preview()),"up from last page");
        swipe.cancel();
        swipe.move(33,0);
        check(swipe.preview()==null,"cancel");
    }

    private static void shortcutTests() {
        swipeTests();
        SharedPreferences p=new SharedPreferences();
        InputChoices.bootstrap(p);
        check(InputChoices.automatic(p) && InputChoices.quick(p).isEmpty(),"no choices before setup");
        check(InputChoices.needsSetup(p,"qwerty") && !InputChoices.setLayout(p,"qwerty",true),"require lexicon choice");
        check(InputChoices.save(p,"zh",modes("qwerty","t9","hand"),true,true,true)
                && InputChoices.save(p,"en",modes("english"),true,false,false),"test layouts");
        check((InputChoices.resources(p)&InputChoices.ZH_NINE_MODEL)!=0,"enabled nine-key model");
        check(InputChoices.setLayout(p,"t9",false)
                && (InputChoices.resources(p)&InputChoices.ZH_MODEL)!=0
                && (InputChoices.resources(p)&InputChoices.ZH_NINE_MODEL)==0,"no nine-key model for QWERTY");
        check(InputChoices.setLayout(p,"t9",true)
                && (InputChoices.resources(p)&InputChoices.ZH_NINE_MODEL)!=0,"restore nine-key resources");
        check(InputChoices.quick(p).equals(Arrays.asList("qwerty","english")),"one per language");
        InputChoices.activate(p,"t9");
        check(InputChoices.quick(p).equals(Arrays.asList("t9","english")),"menu choice sets preferred");
        int rev=p.getInt(InputChoices.REVISION,0);
        check(InputChoices.setQuick(p,Arrays.asList("t9","english","qwerty"))
                && InputChoices.next(p,"hand").equals("t9")
                && InputChoices.next(p,"qwerty").equals("t9")
                && InputChoices.next(p,"english").equals("qwerty"),"custom order and omitted current");
        check(!InputChoices.setQuick(p,Arrays.asList("hand","hand"))
                && !InputChoices.setQuick(p,Arrays.asList("wubi","ext.xx.unknown"))
                && p.getInt(InputChoices.REVISION,0)==rev,"reject duplicates and unavailable ids");
        check(InputChoices.disable(p,"zh",false) && InputChoices.primary(p).equals("english")
                && InputChoices.modes(p).length==1 && !InputChoices.uses(p,"zh",InputChoices.KEYS)
                && InputChoices.resources(p)==InputChoices.EN && p.getString("mode",null)==null
                && !InputChoices.activate(p,"t9") && !InputChoices.disable(p,"en",false),"pause hides all resources");
        check(InputChoices.setQuick(p,Arrays.asList("english")) && InputChoices.resume(p,"zh")
                && InputChoices.quick(p).equals(Arrays.asList("t9","english","qwerty"))
                && InputChoices.primary(p).equals("english"),"resume restores slots without stealing primary");
        check(InputChoices.setLayout(p,"qwerty",false) && InputChoices.setLayout(p,"t9",false)
                && InputChoices.methods(p,"zh").equals(Arrays.asList("hand"))
                && InputChoices.resources(p)==InputChoices.EN && !InputChoices.uses(p,"zh",InputChoices.CANDIDATES),
                "handwriting cannot keep the phonetic models running");
        check(InputChoices.setLayout(p,"t9",true) && InputChoices.uses(p,"zh",InputChoices.CANDIDATES)
                && InputChoices.quick(p).equals(Arrays.asList("t9","english")),"restore individual model and shortcut");
        check(InputChoices.disable(p,"zh",false) && InputChoices.setLayout(p,"hand",true)
                && !InputChoices.enabled(p,"t9"),"individual enable while paused is selective");
        check(InputChoices.setLayout(p,"english",false) && !InputChoices.setLayout(p,"hand",false),
                "protect last working keyboard");
        check(InputChoices.resume(p,"en") && InputChoices.setQuick(p,java.util.Collections.emptyList())
                && InputChoices.next(p,"hand").equals("hand") && !InputChoices.automatic(p),"empty means menu only");
        check(InputChoices.restoreQuick(p) && InputChoices.quick(p).equals(Arrays.asList("english")),
                "restore only currently enabled shortcuts");
        check(InputChoices.setLayout(p,"t9",true) && InputChoices.quick(p).equals(Arrays.asList("t9","english")),
                "restore suspended slots after leaving menu-only mode");
        check(InputChoices.setQuick(p,null) && InputChoices.hasPrevious(p) && InputChoices.restoreQuick(p)
                && InputChoices.quick(p).equals(Arrays.asList("t9","english")),"preserve custom order across automatic");
        check(InputChoices.setLayout(p,"t9",false),"hide individual before reset");
        p.putString(InputChoices.TAP,"bad,english,english,,ext.xx.unknown");
        check(InputChoices.quick(p).equals(Arrays.asList("english")),"skip unavailable and duplicate ids");
        check(InputChoices.setQuick(p,null) && InputChoices.quick(p).equals(Arrays.asList("hand","english")),
                "reset to automatic");
        check(InputChoices.save(p,"zh",modes("hand"),false,false,false)
                && InputChoices.needsSetup(p,"t9") && !InputChoices.setLayout(p,"t9",true),
                "no auto-enabling dictionary");
        check(InputChoices.save(p,"zh",modes("qwerty"),true,true,false)
                && InputChoices.needsSetup(p,"hand") && !InputChoices.setLayout(p,"hand",true),
                "no auto-enabling handwriting");
    }

    private static void coldShapes(SharedPreferences p) throws Exception {
        check(InputChoices.save(p,"en",modes("english"),false,false,false),"raw English for switching");
        check(InputChoices.save(p,"zh",modes("wubi"),true,false,false),"Wubi only");
        p.putBoolean("wubi_auto4",false);
        Field table=ShapeResources.class.getDeclaredField("wubi");
        table.setAccessible(true);
        for (int i=0;i<5;i++) {
            table.set(null,null);
            check(InputChoices.activate(p,"wubi"),"choose Wubi");
            java.util.concurrent.CountDownLatch gate=pause();
            try {
                start(TYPE_CLASS_TEXT,0); type("wqvz"); ime.onKey("DEL"); type("b");
                check(view.composing.equals("wqvb"),"cold Wubi keeps corrected prefix "+view.composing);
                if (i==1) { ime.onKey("SPACE"); ime.onKey("！"); }
                if (i==2) { ime.onKey("LANG"); type("X"); }
                if (i==3) { ime.onKey("SPACE"); start(TYPE_CLASS_TEXT,0); }
                if (i==4) ime.onKey("CLEAR");
            } finally { gate.countDown(); }
            settled();
            if (i==0) check(first().equals("你好") && ime.editor.fixed.isEmpty(),"first Wubi lookup "+view.candidates);
            if (i==1) check(ime.editor.fixed.equals("你好！"),"cold Wubi before punctuation "+ime.editor.fixed);
            if (i==2) check(ime.editor.fixed.equals("你好X") && !view.nativeMode,"cold Wubi switch "+ime.editor.fixed);
            if (i>=3) check(ime.editor.fixed.isEmpty() && view.composing.isEmpty(),"cleared Wubi prefix "+i);
            finish();
        }
        check(InputChoices.save(p,"zh",modes("hand","fullhand"),false,false,false),"handwriting without Pinyin");
        check(InputChoices.activate(p,"hand") && InputChoices.resources(p)==0,"only handwriting");
        check(InputChoices.setQuick(p,Arrays.asList("hand","fullhand","english")),"two handwriting variants");
        java.util.concurrent.CountDownLatch gate=pause();
        java.util.List<float[]> line=java.util.Collections.singletonList(new float[]{29,140,126,139,268,140});
        try {
            start(TYPE_CLASS_TEXT,0);
            ime.onStrokes(line,300);
            ime.onKey("CLEAR");
            ime.onStrokes(line,300);
        } finally { gate.countDown(); }
        flush();
        check(ShurufaIME.engine()==null && !view.candidates.isEmpty(),"first handwriting result "+view.candidates);
        HandwritingTests.pad();
        ime.onKey("LANG"); settled();
        check(view.nativeMode && view.layout.equals("fullhand") && view.candidates.isEmpty(),
                "no late suggestions in full-screen handwriting "+view.layout+view.candidates);
        HandwritingTests.full();
        ime.onKey("LANG"); settled();
        check(!view.nativeMode && view.candidates.isEmpty(),"no late shape suggestions in English");
        finish();
    }

    public static void main(String[] args) throws Exception {
        Field f=ShurufaIME.class.getDeclaredField("worker");
        f.setAccessible(true); worker=(ExecutorService)f.get(null);
        try { verify(); } finally { ime.onDestroy(); worker.shutdownNow(); }
    }
}
