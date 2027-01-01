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
    static CountDownLatch block() {
        CountDownLatch gate=new CountDownLatch(1);
        languages.execute(()->{try{gate.await(8,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}});
        return gate;
    }
    static void conversion() throws Exception {
        check(ScriptInput.roma("がっこうキョウしぇふ").equals("gakkoukyoushefu"),
                "mixed kana, doubled consonant and contracted readings");
        check(ScriptInput.roma("んあンヤっんッー").equals("nnannyaxtunxtu-"),
                "syllabic n and small tsu boundaries");
        check(ScriptInput.roma("A東京🗼・ゃっ").equals("A東京🗼・xyaxtu"),
                "non-kana, isolated small kana and trailing small tsu");
        start(TYPE_CLASS_TEXT,0); ready();
        CountDownLatch delayed=block();
        type("gakkou"); ime.onKey("SPACE"); type("nihongo"); ime.onKey("SPACE"); ime.onKey("。");
        check(ime.editor.fixed.isEmpty(),"ordered conversion holds punctuation");
        delayed.countDown(); ready(); ready();
        check(ime.editor.fixed.equals("学校日本語。"),"rapid conversions "+ime.editor.fixed);
        finish();
        start(TYPE_CLASS_TEXT,0); ready();
        type("konn"); ready();
        check(first().equals("こんにちは"),"short Japanese prefix");
        ime.onKey("SPACE"); ready();
        check(!ime.editor.fixed.isEmpty() && !ime.editor.fixed.equals("こんにちは"),
                "Space must not implicitly accept an untyped ending");
        finish();
        start(TYPE_CLASS_TEXT,0); ready();
        delayed=block();
        type("gakkou"); ime.onKey("SPACE"); type("neko");
        delayed.countDown(); ready(); ready();
        check(ime.editor.fixed.equals("学校") && ime.editor.composing.equals("ねこ"),
                "preserve next composing text");
        finish();
        start(TYPE_CLASS_TEXT,0); ready();
        delayed=block();
        type("gakkou"); ime.onKey("SPACE");
        start(PASSWORD,0); type("x");
        delayed.countDown(); ready();
        check(ime.editor.fixed.equals("x"),"reserved conversion retired with editor");
        finish();
    }
    static void practice(LanguageProfile p) throws Exception {
        android.content.Context c=new android.content.Context();
        c.prefs.putBoolean("predict_empty",false).putBoolean("touch_prior",false)
                .putBoolean("emoji_cand",false).putBoolean(LanguageSession.LEARN,true)
                .putBoolean(LanguageSession.COMPLETE,false);
        TrialTyping t=new TrialTyping(c,true);
        String raw=p.japanese()?"konn":"bonj";
        String complete=p.japanese()?"こんにちは":"bonjour";
        TrialTyping.Result s=t.input("MODE:"+p.mode,null,null);
        check(s.labels.isEmpty() && s.prior==null,"practice respects empty and touch options");
        for (char key:raw.toCharArray()) s=t.input(""+key,s,null);
        check(!s.labels.contains(complete),"practice completion off");
        c.prefs.putBoolean(LanguageSession.COMPLETE,true);
        s=t.input("DEL",s,null);
        s=t.input(raw.substring(raw.length()-1),s,null);
        check(s.labels.contains(complete),"practice completion on");
        if (p.japanese()) {
            s=t.input("SPACE",s,null);
            check(s.text.equals("こん"),"practice Space omits untyped ending");
            s=t.input("RESET",s,null);
            for (char key:"kyo".toCharArray()) s=t.input(""+key,s,null);
            s=t.input("MOVE:-1",s,null);
            check(s.composing.equals("きょ") && s.caret==1,"practice caret between contracted kana");
            s=t.input("a",s,null);
            check(s.composing.equals("きあょ") && s.caret==2,"practice insert between contracted kana");
        } else {
            s=t.input("PICK:"+s.labels.indexOf(complete),s,null);
            check(s.text.equals("bonjour ") && !s.labels.isEmpty(),"practice selection space and follow-up");
            s=t.input("!",s,null);
            check(s.text.equals("bonjour!"),"practice punctuation consumes automatic space");
            s=t.input("RESET",s,null);
            for (char key:"merci".toCharArray()) s=t.input(""+key,s,null);
            check(!s.labels.contains("🙏"),"practice emoji option");
            s=t.input("SPACE",s,null);
            check(s.labels.contains("beaucoup"),"practice dialog");
            s=t.input("RESET",s,null);
            for (char key:"cafe".toCharArray()) s=t.input(""+key,s,null);
            s=t.input("CARET:2",s,null);
            s=t.input("r",s,null);
            check(s.composing.equals("carfe") && s.caret==3,"practice edit in place");
        }
        check(c.prefs.getString("language_counts_"+p.code,"").isEmpty(),"practice never learns");
    }

    static void scoped(Path path) throws Exception {
        android.content.SharedPreferences old=new android.content.SharedPreferences();
        old.putBoolean("predict_start",false).putBoolean("instant_learning",false)
                .putBoolean(LanguageSession.LEARN,true).putBoolean("emoji_cand",false);
        PredictionPrefs.migrate(old);
        old.putBoolean("predict_start",true).putBoolean("predict_empty",true)
                .putBoolean("instant_learning",true).putBoolean("emoji_cand",true);
        PredictionPrefs.migrate(old);
        check(!PredictionPrefs.enabled(old,"ko","predict_empty") && !PredictionPrefs.enabled(old,"ru","emoji_cand")
                && !PredictionPrefs.enabled(old,"fr",LanguageSession.LEARN)
                && !PredictionPrefs.enabled(old,"en",PredictionPrefs.KEY_LEARNING),
                "upgrade keeps effective opt-outs across new Chinese choices");
        old.putBoolean(PredictionPrefs.key("ko",LanguageSession.LEARN),true);
        LanguageSession k=new LanguageSession(LanguageProfile.forCode("ko").get(0),old);
        LanguageSession f=new LanguageSession(LanguageProfile.forCode("fr").get(0),old);
        check(k.learn() && !f.learn(),"explicit opt-in applies to one language");
        k.accepted("안녕",true,false,true,true);
        old.putString("language_counts_fr","1\tbonjour\n");
        PredictionPrefs.clearPack(old,"ko");
        k.changed(PredictionPrefs.key("ko",PredictionPrefs.CLEAR));
        k.accepted("친구",true,false,true,true);
        check(old.getString("language_counts_ko","").equals("1\t친구\n")
                && old.getString("language_counts_fr","").equals("1\tbonjour\n"),"scoped clear resets cache without affecting siblings");

        LanguagePacks.testing=LanguageTest.load(path,"fr");
        LanguageProfile p=LanguageProfile.forCode("fr").get(0);
        android.content.SharedPreferences s=ime.prefs;
        s.putString("mode",p.mode).putBoolean("predict_empty",true);
        PredictionPrefs.migrate(s);
        s.putBoolean("touch_prior",false).putBoolean("correction",false).putBoolean("predict_empty",false)
                .putBoolean("instant_learning",false).putBoolean("habit_adapt",false);
        start(TYPE_CLASS_TEXT,0); ready();
        check(!view.candidates.isEmpty() && ime.keyPrior()!=null,"Chinese switches independent from French");
        s.putBoolean(PredictionPrefs.key("fr","predict_empty"),false); ready();
        check(view.candidates.isEmpty() && ime.keyPrior()!=null,"French empty predictions independent from keys");
        type("bonj"); ready();
        check(view.candidates.contains("bonjour"),"live French prefix");
        s.putBoolean(PredictionPrefs.key("ko",LanguageSession.COMPLETE),false); ready();
        check(view.candidates.contains("bonjour"),"other language does not invalidate suggestions");
        s.putBoolean(PredictionPrefs.key("fr",LanguageSession.COMPLETE),false); ready();
        check(!view.candidates.contains("bonjour"),"target language hides incomplete candidates");
        s.putBoolean(PredictionPrefs.key("fr",LanguageSession.COMPLETE),true)
                .putBoolean(PredictionPrefs.key("fr","touch_prior"),false); ready();
        check(view.candidates.contains("bonjour") && ime.keyPrior()==null,"target language touch prior off");
        s.putBoolean(PredictionPrefs.key("fr","touch_prior"),true);
        ime.onKey("LANG"); type("te"); ready();
        check(ime.keyPrior()!=null && ShurufaIME.english().correction,"English correction and touch independent from Chinese");
        s.putBoolean(PredictionPrefs.key("en","touch_prior"),false).putBoolean(PredictionPrefs.key("en","correction"),false);
        ready();
        check(ime.keyPrior()==null && !ShurufaIME.english().correction,"live English switches");
        ime.onKey("LANG"); type("bonjor"); ready();
        check(view.candidates.contains("bonjour") && ime.keyPrior()!=null,"switching back restores French choices");
        finish();
        s.putBoolean(PredictionPrefs.key("fr",LanguageSession.LEARN),true);
        start(TYPE_CLASS_TEXT,0); type("bonj"); ready();
        ime.onCandidate(view.candidates.indexOf("bonjour")); ready();
        check(s.getString("language_counts_fr","").contains("bonjour"),"French explicit learning independent from Chinese");
        PredictionPrefs.clearPack(s,"fr"); ready();
        ime.onKey("DEL"); ready();
        check(s.getString("language_counts_fr","").isEmpty(),"backspace cannot restore a cleared preference");
        finish();
        android.content.Context c=new android.content.Context();
        PredictionPrefs.migrate(c.prefs);
        c.prefs.putBoolean(PredictionPrefs.key("fr",LanguageSession.COMPLETE),false);
        TrialTyping t=new TrialTyping(c,true);
        TrialTyping.Result r=t.input("MODE:"+p.mode,null,null);
        for (char key:"bonj".toCharArray()) r=t.input(""+key,r,null);
        check(!r.labels.contains("bonjour"),"scoped trial uses the same setting");
    }

    private static void glyphs(String code) throws Exception {
        String[] row=null;
        for (String[] values:new String[][]{
                {"ja","ぷらす","まいなす","いこーる","ぱーせんと","ぶた"},
                {"ko","더하기","빼기","등호","퍼센트","돼지"},
                {"es","mas","menos","igual","porcentaje","cerdo"},
                {"fr","plus","moins","egal","pourcentage","cochon"},
                {"de","plus","minus","gleich","prozent","schwein"},
                {"pt","mais","menos","igual","porcentagem","porco"},
                {"ru","плюс","минус","равно","процент","свинья"}})
            if (code.equals(values[0])) row=values;
        String sym=PredictionPrefs.key(code,"symbol_cand"),emoji=PredictionPrefs.key(code,"emoji_cand");
        String memory="language_counts_"+code;
        ime.prefs.putBoolean(sym,true).putBoolean(emoji,true).putString(memory,"");
        for (LanguageProfile p:LanguageProfile.forCode(code)) {
            ime.prefs.putString("mode",p.mode);
            for (int i=1;i<=5;i++) {
                String raw=p.kana() ? row[i] : ScriptInput.fold(code,row[i]);
                String glyph=new String[]{"","+","-","=","%","🐖"}[i];
                start(TYPE_CLASS_TEXT,0); type(raw); ready();
                int index=view.candidates.indexOf(glyph);
                check(index>0,p.mode+" missing "+glyph+" for "+raw+" "+view.candidates);
                if (i==1 || i==5) {
                    String toggle=i==1 ? sym : emoji;
                    ime.prefs.putBoolean(toggle,false); ready();
                    check(!view.candidates.contains(glyph) && !view.composing.isEmpty(),p.mode+" live opt-out");
                    ime.prefs.putBoolean(toggle,true); ready();
                    check(view.candidates.contains(glyph),p.mode+" live restore");
                }
                if (i==1) {
                    ime.onTool("expand");
                    check(view.more && view.groups.get(0).indexOf(glyph)>0,p.mode+" symbol expansion");
                    ime.onTool("more:0:"+view.groups.get(0).indexOf(glyph));
                } else ime.onCandidate(view.candidates.indexOf(glyph));
                ready();
                check(ime.editor.fixed.equals(glyph) && ime.editor.composing.isEmpty(),p.mode+" literal without space "+glyph);
                check(ime.prefs.getString(memory,"").isEmpty(),p.mode+" no automatic word learning");
                finish();
            }
            String plus=p.kana() ? row[1] : ScriptInput.fold(code,row[1]);
            start(TYPE_CLASS_TEXT,PRIVATE); type(plus); ready();
            check(!view.candidates.contains("+"),p.mode+" no private literals");
            finish();
            start(TYPE_CLASS_TEXT,0); type(plus); ready(); ime.onKey("SPACE"); ready();
            check(!ime.editor.fixed.contains("+"),p.mode+" space remains a word");
            finish();
            android.content.Context c=new android.content.Context();
            TrialTyping trial=new TrialTyping(c,false);
            TrialTyping.Result r=trial.input("MODE:"+p.mode,null,null);
            for (char key:plus.toCharArray()) r=trial.input(""+key,r,null);
            check(r.labels.contains("+"),p.mode+" symbol practice");
            r=trial.input("PICK:"+r.labels.indexOf("+"),r,null);
            check(r.text.equals("+"),p.mode+" trial selection");
        }
        ime.prefs.edit().remove(sym).remove(emoji).apply();
    }

    private static String owner(String mode) {
        LanguageProfile p=LanguageProfile.get(mode);
        return p!=null ? p.code : mode.equals("english") ? "en" : "zh";
    }
    private static String draft(String layout) {
        LanguageProfile p=LanguageProfile.get(layout);
        if (p!=null) {
            String keys=p.kana() ? "か" : p.japanese() ? "ka" : p.korean() ? "dk" : p.code.equals("ru") ? "пр" : "si";
            type(keys);
            return ScriptInput.compose(p.code,keys);
        }
        switch(layout) {
            case "qwerty": type("nihao"); break;
            case "t9": ime.onKey("T6"); ime.onKey("T4"); break;
            case "wubi": type("lk"); break;
            case "double": type("nihc"); break;
            case "zhuyin": type("ㄋㄧˇㄏㄠˇ"); break;
            case "stroke": for (char x:"3121534".toCharArray()) ime.onKey("S"+x); break;
            case "english": type("bit"); return "bit";
            default: return "";
        }
        return null;
    }
    private static void switching() throws Exception {
        java.lang.reflect.Method language=ShurufaIME.class.getDeclaredMethod("keyboardLanguage");
        language.setAccessible(true);
        String[] layouts=KeyboardLayout.modes();
        int n=0;
        for (String m:layouts) ime.prefs.putString(ExpressionHistory.key(owner(m),false),owner(m));
        for (boolean fast:new boolean[]{false,true})
        for (String source:layouts) for (String target:layouts) if (!source.equals(target)) {
            String edge=source+" -> "+target+" fast="+fast;
            ime.prefs.putString("mode",source.equals("english")?"qwerty":source)
                    .putBoolean("start_english",source.equals("english"));
            start(TYPE_CLASS_TEXT,0); ready();
            check(owner(source).equals(language.invoke(ime)),edge+" source language");
            ime.editor.fixed="!";
            CountDownLatch lang=block(),core=pause();
            String previous, next=null;
            try {
                previous=draft(source);
                ime.onTool("mode:"+target);
                check(owner(target).equals(language.invoke(ime)),edge+" keyboard language");
                check(target.equals(view.nativeMode ? view.layout : "english"),edge+" visible layout");
                check(view.composing.isEmpty(),edge+" stale draft "+view.composing);
                if (fast) next=draft(target);
            } finally {core.countDown();lang.countDown();}
            ready();
            boolean english=target.equals("english");
            if (!fast || english) check(ime.editor.composing.isEmpty(),edge+" stale editor "+ime.editor.composing);
            // Even while the previous engine is blocked, English writes
            // directly after (and never over) its pending output.
            String whole=ime.editor.fixed;
            if (fast && english) {
                check(whole.endsWith(next),edge+" missing literal "+whole);
                whole=whole.substring(0,whole.length()-next.length());
            }
            check(previous==null ? whole.startsWith("!") && whole.length()>1
                    : whole.equals("!"+previous),edge+" dropped/duplicate input "+ime.editor.fixed);
            if (source.equals("double") || source.equals("zhuyin")) check(whole.equals("!你好"),edge+" incomplete source: "+whole);
            if (source.equals("stroke")) check(whole.equals("!我"),edge+" incomplete source: "+whole);
            ime.onTool("emoji");
            check(view.emojiRecent!=null && view.emojiRecent.equals(java.util.Collections.singletonList(owner(target))),
                    edge+" expression leak "+view.emojiRecent);
            ime.onTool("emoji");
            if (!fast) { next=draft(target); ready(); }
            if (english) check(ime.editor.fixed.equals(whole+next) && ime.editor.composing.isEmpty(),
                    edge+" English should be literal "+ime.editor.fixed);
            check(next==null ? !view.composing.isEmpty() : view.composing.equals(next),
                    edge+" expected "+next+" got "+view.composing);
            if (target.equals("double")) check("ni'hao".equals(view.composing) && view.candidates.contains("你好"),edge+" target "+view.composing+" "+view.candidates);
            if (target.equals("zhuyin")) check("ㄋㄧ'ㄏㄠ".equals(view.composing) && view.candidates.contains("你好"),edge+" target "+view.composing+" "+view.candidates);
            if (target.equals("stroke")) check("丿一丨一乛丿丶".equals(view.composing) && view.candidates.contains("我"),edge+" target "+view.composing+" "+view.candidates);
            LanguageProfile p=LanguageProfile.get(target);
            if (p!=null) {
                float[] prior=ime.keyPrior();
                check(prior==null || prior.length==p.letters.length(),edge+" previous prior");
            }
            ime.onKey("CLEAR");
            finish(); n++;
        }
        ime.prefs.putBoolean("start_english",false);
        System.out.println("PASS "+n+" ordered layout transitions (normal & overlapping) for "+layouts.length+" keyboards");
    }

    private static java.util.LinkedHashSet<String> names(String... modes) {
        return new java.util.LinkedHashSet<>(java.util.Arrays.asList(modes));
    }

    private static void chosen() throws Exception {
        android.content.SharedPreferences p=ime.prefs;
        p.putBoolean("onboarded",true).putBoolean("start_english",false);
        InputChoices.bootstrap(p);
        check(InputChoices.modes(p).length==21 && InputChoices.codes(p).size()==9,
                "upgrade keeps previously available methods");
        for (String id:KeyboardLayout.modes()) {
            LanguageProfile profile=LanguageProfile.get(id);
            boolean added=profile!=null ? profile.supplemental
                    : java.util.Arrays.asList("double","zhuyin","stroke").contains(id);
            check(InputChoices.enabled(p,id)!=added,"upgrade selection "+id);
            if (added) check(InputChoices.setLayout(p,id,true),"opt in "+id);
        }
        switching();
        String[] methods=InputChoices.modes(p);
        InputChoices.activate(p,methods[0]);
        java.util.List<String> defaults=InputChoices.quick(p);
        check(defaults.size()==9 && defaults.get(0).equals(methods[0]),"one preferred layout per language");
        start(TYPE_CLASS_TEXT,0); ready();
        for (int i=0;i<defaults.size();i++) {
            ime.onKey("LANG"); ready();
            String target=defaults.get((i+1)%defaults.size());
            check(target.equals(view.nativeMode ? view.layout : "english"),"default tap "+target);
        }
        finish();
        check(InputChoices.setQuick(p,java.util.Arrays.asList(methods)),"custom cycle with all variants");
        start(TYPE_CLASS_TEXT,0); ready();
        for (int i=0;i<methods.length;i++) {
            ime.onKey("LANG"); ready();
            String target=methods[(i+1)%methods.length];
            check(target.equals(view.nativeMode ? view.layout : "english"),"cycle through "+target);
            check(InputChoices.primary(p).equals(methods[0]),"quick switch stays temporary");
        }
        finish();
        InputChoices.setQuick(p,null);
        for (String first:methods) {
            check(InputChoices.activate(p,first),"select "+first);
            KeyboardGuideState all=new KeyboardGuideState(p);
            check(all.primary().equals(first) && all.trialMode().equals(first) && all.order().size()==11,
                    "selected keyboard starts multilingual practice "+first);
            java.util.HashSet<String> done=new java.util.HashSet<>();
            for (int task:all.order()) {
                all.practice(task,all.passed());
                if (task!=KeyboardGuideState.DIGITS && task!=KeyboardGuideState.SYMBOLS)
                    check(done.add(InputChoices.owner(all.trialMode())),"no repeated language "+first);
                check(all.check(all.target(task),false)==KeyboardGuideState.MATCH && all.done(task),"target "+task);
            }
            check(all.allDone() && done.equals(InputChoices.codes(p)) && all.next()==-1,"every selected language "+first);
            for (String id:methods) {
                all.practice(all.practiceWith(id),all.passed());
                check(all.trialMode().equals(id) && InputChoices.primary(p).equals(first),"trial preserves primary "+first);
            }
        }
        String korean=LanguageProfile.forCode("ko").get(0).mode;
        check(InputChoices.save(p,"ko",names(korean),false,false,false),"raw Korean keyboard");
        for (String code:InputChoices.codes(p)) if (!code.equals("ko"))
            check(InputChoices.disable(p,code,false),"disable "+code);
        check(new KeyboardConsistency(p).total()==1 && InputChoices.modes(p).length==1,"check only selected");
        start(TYPE_CLASS_TEXT,0); ready();
        check(ShurufaIME.engine()==null && ShurufaIME.english()==null,"release other dictionaries");
        type("dkssud"); ready();
        check(view.candidates.isEmpty() && ime.keyPrior()==null && ime.editor.composing.equals("안녕"),
                "Korean script without prediction");
        ime.onTool("mode:english"); ready();
        check(ime.editor.composing.equals("안녕") && view.nativeMode,"disabled keyboard kept out");
        check(InputChoices.setQuick(p,java.util.Collections.emptyList()),"tap for menu");
        ime.onKey("LANG"); ready();
        check(ime.editor.composing.equals("안녕") && view.nativeMode,"menu keeps current composition");
        InputChoices.setQuick(p,null);
        ime.onKey("SPACE"); ready();
        check(ime.editor.fixed.equals("안녕 "),"raw Hangul commit");
        finish();
        for (int flags=0;flags<8;flags++) {
            boolean dictionary=(flags&1)!=0, model=(flags&2)!=0, keys=(flags&4)!=0;
            check(InputChoices.save(p,"ko",names(korean),dictionary,model,keys)==(!model||dictionary),
                    "independent Korean resources "+flags);
            if (model&&!dictionary) continue;
            start(TYPE_CLASS_TEXT,0); type("dkssud"); ready();
            check(dictionary==view.candidates.contains("안녕") && (ime.keyPrior()!=null)==keys,"ko flags "+flags);
            check(ShurufaIME.engine()==null && ShurufaIME.english()==null,"only ko loaded "+flags);
            if (dictionary) {
                Field net=LanguageEngine.class.getDeclaredField("probs"); net.setAccessible(true);
                check((net.get(LanguagePacks.installed.get("ko"))!=null)==model,"ko network "+flags);
            }
            finish();
        }
        KeyboardGuideState guide=new KeyboardGuideState(p);
        check(guide.primary().equals(korean) && !guide.shown(KeyboardGuideState.ENGLISH)
                && guide.next()==KeyboardGuideState.DIGITS,"no practice with unselected methods");
        check(!InputChoices.disable(p,"ko",false),"settings keeps a usable keyboard");
        // A compatible pack can disappear while the editor is still visible.
        java.util.List<LanguageProfile> layouts=LanguageProfile.forCode("ko");
        start(TYPE_CLASS_TEXT,0); type("dkssud"); ready();
        LanguageProfile.register("ko",layouts.subList(1,layouts.size()));
        p.putInt(LanguagePacks.REVISION,1); ready();
        check(!view.configured && InputChoices.primary(p).isEmpty() && ime.editor.fixed.equals("안녕")
                && ime.editor.composing.isEmpty(),"missing sole layout preserves typed text and opens setup");
        type("zzz"); ready();
        check(ime.editor.fixed.equals("안녕") && ime.editor.composing.isEmpty(),"no unchosen substitute");
        LanguageProfile.register("ko",layouts);
        p.putInt(LanguagePacks.REVISION,2); ready();
        type("dkssud"); ready();
        check(view.configured && view.layout.equals(korean) && ime.editor.composing.equals("안녕"),
                "repair restores the selected keyboard in the same field");
        check(InputChoices.save(p,"en",names("english"),false,false,false),"add fallback");
        LanguageProfile.register("ko",layouts.subList(1,layouts.size()));
        p.putInt(LanguagePacks.REVISION,3); ready(); type("abc"); ready();
        check(!view.nativeMode && InputChoices.primary(p).equals("english")
                && ime.editor.fixed.equals("안녕안녕abc"),"missing active layout falls back only to selected English");
        LanguageProfile.register("ko",layouts);
        p.putInt(LanguagePacks.REVISION,4); ready();
        check(!view.nativeMode && InputChoices.primary(p).equals("english"),"repair keeps usable fallback active");
        check(InputChoices.setQuick(p,java.util.Arrays.asList("english",korean)),"manual choice");
        ime.onKey("LANG"); ready();
        check(view.layout.equals(korean),"manual switch to Korean");
        type("dkssud"); ready();
        check(InputChoices.disable(p,"ko",false),"suspend active extension");
        ready();
        check(!view.nativeMode && ime.editor.composing.isEmpty()
                && ime.editor.fixed.endsWith("abc안녕"),"switch completes last Korean word once");
        check(!InputChoices.enabled(p,korean) && !InputChoices.quick(p).contains(korean),"no shortcut into paused pack");
        check(InputChoices.resume(p,"ko") && InputChoices.quick(p).contains(korean),"resume selected layout");
        InputChoices.forget(p,"ko");
        check(!InputChoices.uses(p,"ko") && InputChoices.saved(p,"ko").isEmpty()
                && !p.getString(InputChoices.TAP,"").contains(korean) && !InputChoices.resume(p,"ko"),
                "a fresh download cannot reactivate an uninstalled pack");
        finish();
    }

    private static void dragAndTap(String code,String keys) throws Exception {
        for (int action=0;action<4;action++) {
            ime.prefs.putInt(CompositionExit.MOVE,action);
            start(TYPE_CLASS_TEXT,0); ready();
            ime.editor.fixed="ab"; ime.editor.after="cd";
            type(keys); ready();
            String shown=ScriptInput.compose(code,keys);
            int end=2+shown.length();
            ime.onUpdateSelection(2,2,end,end,2,end);
            check(ime.editor.composing.equals(shown) && ime.hasDraft(),code+" own composing callback");
            DeletePreview.Source drag=ime.beginDeletePreview(false);
            for (int n:new int[]{1,4,2,0,64,1}) {
                String result=ScriptInput.compose(code,keys.substring(0,Math.max(0,keys.length()-n)));
                check(drag.at(n).line.text.equals(result) && ime.editor.composing.equals(shown),
                        code+" reversible script preview "+n);
            }
            String commit=action==0 ? first() : action==1 ? keys : "";
            int tap=action%2==0 ? 1 : end+1;
            check(ime.editor.setSelection(tap,tap),"native caret");
            ime.onUpdateSelection(end,end,tap,tap,-1,-1); ready();
            check(ime.editor.fixed.equals(tap==1?"a":"ab"+commit+"c")
                    && ime.editor.after.equals(tap==1?"b"+commit+"cd":"d")
                    && ime.editor.composing.equals(action==3?shown:""),code+" tap "+action
                    +" "+ime.editor.fixed+"|"+ime.editor.composing+"|"+ime.editor.after);
            if (action==3) {
                ime.onKey("DEL_LEFT:2"); ready();
                check(ime.editor.composing.equals(ScriptInput.compose(code,keys.substring(0,keys.length()-2))),
                        code+" edit after move");
                ime.onKey(DeleteSwipe.RESTORE); ready();
                check(ime.editor.composing.equals(shown),code+" recover at new location");
            }
            finish();
        }
        ime.prefs.edit().remove(CompositionExit.MOVE).apply();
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
            if (code.equals("fr") || code.equals("ja")) practice(p);
            ime.prefs.putString("mode",p.mode).putBoolean("predict_empty",false);
            dragAndTap(code,keys);
            for (int action=0;action<3;action++) {
                for (boolean hide:new boolean[]{false,true}) {
                    String event=hide?CompositionExit.HIDE:CompositionExit.SWITCH;
                    ime.prefs.putInt(event,action);
                    start(TYPE_CLASS_TEXT,0); type(keys); ready();
                    String expected=action==0 ? first() : action==1 ? keys : "";
                    if (hide) {
                        ime.onTool("hide"); ime.onFinishInputView(false); ime.onWindowHidden();
                    } else ime.onKey("LANG");
                    ready();
                    check(ime.editor.fixed.equals(expected) && ime.editor.composing.isEmpty(),
                            code+" "+event+" "+action+" "+ime.editor.fixed);
                    finish();
                }
            }
            ime.prefs.putInt(CompositionExit.HIDE,0).putInt(CompositionExit.SWITCH,0);
            start(TYPE_CLASS_TEXT,0); ready();
            check(view.candidates.isEmpty(),code+" empty predictions off");
            type(keys); ready();
            check(view.composing.equals(ScriptInput.compose(code,keys)),code+" composing "+view.composing);
            check(view.composing.equals(ime.editor.composing),code+" editor composing");
            String shown=view.composing;
            ime.onKey(DeleteSwipe.LEFT+"1"); ready();
            check(!ime.editor.composing.equals(shown) && ime.editor.fixed.isEmpty(),code+" swipe edits local script");
            ime.onKey(DeleteSwipe.RESTORE); ready();
            check(ime.editor.composing.equals(shown) && view.composing.equals(shown),code+" script undo");
            ime.onKey(DeleteSwipe.ALL); ready();
            check(ime.editor.composing.isEmpty() && ime.editor.fixed.isEmpty(),code+" clear only composition");
            ime.onKey(DeleteSwipe.RESTORE); ready();
            check(ime.editor.composing.equals(shown),code+" restore raw keys and recompute");
            ime.onCursorMove(-1); ready();
            check(view.composeCursor==shown.length()-1 && ime.editor.composing.equals(shown),code+" visible caret");
            check(ime.keyPrior()==null,code+" do not use word-final prior in the middle");
            ime.onCursorMove(1); ready();
            check(view.composeCursor==shown.length() && ime.editor.composing.equals(shown),code+" move to end");
            ime.prefs.putInt(LanguagePacks.REVISION,ime.prefs.getInt(LanguagePacks.REVISION,0)+1);
            check(view.composing.equals(ime.editor.composing) && ime.editor.fixed.isEmpty()
                    && !view.composing.isEmpty(),code+" unrelated install keeps current draft");
            LanguagePacks.testing=LanguageTest.load(path,code);
            ime.prefs.putInt(LanguagePacks.REVISION,ime.prefs.getInt(LanguagePacks.REVISION,0)+1);
            ready();
            check(view.composing.equals(ime.editor.composing) && !view.composing.isEmpty()
                    && ime.editor.fixed.isEmpty(),code+" active layout update keeps current draft");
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
            if (!code.equals("ja")) {
                check(ime.editor.fixed.equals(word) && ime.prefs.getString("language_counts_"+code,"").equals(record),
                        code+" removing only the auto-space keeps the selected word");
                ime.onKey("DEL"); ready();
            }
            check(ime.prefs.getString("language_counts_"+code,"").isEmpty(),code+" undo selection");
            ime.onKey(DeleteSwipe.RESTORE); ready();
            check(ime.editor.fixed.equals(word) && ime.prefs.getString("language_counts_"+code,"").equals(record),
                    code+" restoring the word restores its count exactly once");
            ime.onKey(DeleteSwipe.ALL); ready();
            check(ime.editor.fixed.isEmpty() && ime.prefs.getString("language_counts_"+code,"").isEmpty(),
                    code+" clear removes the restored selection again");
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
            if (code.equals("fr")) {
                ime.prefs.putBoolean(LanguageSession.LEARN,true);
                start(TYPE_CLASS_TEXT,0); type("coeur"); ready();
                check(view.candidates.contains("❤️"),"common heart in inline suggestions");
                ime.onTool("expand");
                check(view.groups.size()==2 && view.groups.get(1).size()>2
                        && view.groups.get(1).get(0).equals("❤️"),"expanded emoji ordered by sense");
                String chosen=view.groups.get(1).get(2);
                ime.onTool("more:1:2"); ready();
                check(ime.editor.fixed.equals(chosen),"expanded emoji commits without space");
                check(ime.prefs.getString("language_counts_fr","").contains(chosen),"emoji preference");
                finish(); start(TYPE_CLASS_TEXT,0); type("coeur"); ready();
                check(view.candidates.indexOf(chosen)==1,"promote selected emoji");
                finish();
                start(TYPE_CLASS_TEXT,0); type("BONJ"); ready();
                int bonjour=view.candidates.indexOf("BONJOUR");
                check(bonjour>=0,"uppercase suggestion");
                ime.onCandidate(bonjour); ready();
                String memory=ime.prefs.getString("language_counts_fr","");
                check(memory.contains("bonjour") && !memory.contains("BONJOUR")
                        && ime.editor.fixed.equals("BONJOUR "),"canonical learning key and visible casing");
                ime.prefs.putBoolean(LanguageSession.LEARN,false);
                ime.prefs.putString("language_counts_fr","");
                finish();
                start(TYPE_CLASS_TEXT,0); type("bonj"); ready();
                ime.prefs.putBoolean(LanguageSession.COMPLETE,false); ready();
                check(!view.candidates.contains("bonjour") && view.composing.equals("bonj"),"live completion off");
                ime.prefs.putBoolean(LanguageSession.COMPLETE,true); ready();
                check(view.candidates.contains("bonjour"),"live completion on");
                finish();
            }
            if (code.equals("ja")) {
                conversion();
                ime.prefs.putString("mode",LanguageProfile.forCode("ja").get(1).mode);
                start(TYPE_CLASS_TEXT,0); type("か゛っこう"); ready();
                check(first().equals("学校"),"kana voicing and gemination");
                ime.onKey("SPACE"); ready();
                check(ime.editor.fixed.equals("学校"),"Japanese conversion");
                finish();
            }
            glyphs(code);
            LanguagePacks.installed.put(code,LanguagePacks.testing);
            System.out.println(code+" editor ok");
        }
        switching();
        scoped(path);
        chosen();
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
