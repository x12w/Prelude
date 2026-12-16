package com.shurufa.ime;

import java.io.File;
import java.io.FileInputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;

import static android.text.InputType.TYPE_CLASS_TEXT;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;
import static com.shurufa.ime.InputHabits.*;

final class InitialsTests {
    private static void styles() {
        for (String[] p : new String[][] {
                {"nh", "ni'hao", "2"}, {"n'h","ni'hao","2"}, {"ni'h","ni'hao","1"},
                {"nhao","ni'hao","1"}, {"nih","ni'hao","1"}, {"nihao","ni'hao","0"},
                {"zhgr","zhong'guo'ren","3"}, {"zgr","zhong'guo'ren","3"},
                {"zguoren","zhong'guo'ren","1"}, {"zhonggr","zhong'guo'ren","2"},
                {"bzhd","bu'zhi'dao","3"}, {"wshm","wei'shen'me","3"},
                {"chf","chi'fan","2"}, {"s'hao","shi'hao","1"}, {"zhang","zi'hang","1"},
                {"nihap","ni'hao","-1"}, {"nih'a","ni'hao","-1"}, {"niha","ni'hao","-1"},
                {"n'ha'o","ni'hao","-1"}, {"n''h","ni'hao","-1"}, {"ni","ni'hao","-1"},
                {"nihao","ni'hao'ma","-1"}, {"sh","zhi","-1"}, {"gg","zhong'guo","-1"},
                {"en","ng","-1"}, {"944","zhi","-1"}, {"a","ai","-1"}, {"n","n","0"}
        }) check(WordPack.initialCount(p[0],p[1].split("'")) == Integer.parseInt(p[2]), "initials " + Arrays.toString(p));

        for (String[] pair : new String[][] {
                {"64","2"}, {"64426","0"}, {"6426","1"}, {"ni'426","0"},
                {"mi'426","-1"}, {"6414","1"}, {"6442","-1"}})
            check(WordPack.initialCount(pair[0],new String[]{"ni","hao"},false,true)==Integer.parseInt(pair[1]),
                    "nine-key abbreviation count "+pair[0]);
        Spelling span = new Spelling();
        span.add("zh", "zhong", false, false, 0);
        span.add("g", "guo", false, false, 0);
        check(span.kind()==KIND_PURE && span.syllables==2, "retroflex counts once");
        span.add("ren", "ren", false, false, 2);
        check(span.kind()==KIND_MIXED && span.nonFirst, "partial selections form a single mixed sample");
        for (boolean c : new boolean[]{false,true}) {
            Spelling h = new Spelling();
            h.add("nh", "ni'hao", c, !c, 0);
            check(h.kind()==KIND_UNKNOWN, "corrections and completions don't train initials");
        }
    }

    private static void adaptation() throws Exception {
        InputHabits h = new InputHabits();
        for (int i=0; i<MIN_EVENTS-1; ++i) h.commit(KIND_MIXED,0,false,2,false,false,false);
        check(h.initialPreference()==0, "cold start");
        h.commit(KIND_PURE,0,false,2,false,false,false);
        check(h.initialPreference()==1, "repeated initials increase weight");
        check(h.initialKeyPreference()==0,"mixed spellings do not imply consecutive initials");
        InputHabits keys=new InputHabits();
        for (int i=0;i<MIN_EVENTS-1;i++) keys.commit(KIND_PURE,0,false,3,false,false,false);
        check(keys.initialKeyPreference()==0,"no key adaptation before threshold");
        keys.commit(KIND_PURE,0,false,3,false,false,false);
        check(keys.initialKeyPreference()==1,"consecutive initials affect second key");
        for (int i=0;i<250;i++) keys.commit(KIND_MIXED,0,false,3,false,false,false);
        check(keys.initialKeyPreference()==0 && keys.initialPreference()==1,"switching back to mixed spellings");
        keys.clearLanguage(false);
        check(keys.initialKeyPreference()==0 && keys.initialPreference()==0,"clearing habits clears both");
        for (int i=0; i<50; ++i) h.commit(KIND_FULL,0,false,2,false,false,false);
        check(h.initialPreference()>0 && h.initialPreference()<1, "mixed habits reduce bias progressively");
        File path = new File(ime.getFilesDir(),"initials-counters");
        h.save(path);
        InputHabits restored = InputHabits.load(path);
        check(Math.abs(restored.initialPreference()-h.initialPreference())<1e-4,"restart keeps learned weight");
        Properties properties = new Properties();
        try (FileInputStream file = new FileInputStream(path)) { properties.load(file); }
        for (String key : properties.stringPropertyNames())
            check(Double.isFinite(Double.parseDouble(properties.getProperty(key))), "numeric counters only");
        for (int i=0; i<250; ++i) restored.commit(KIND_FULL,0,false,2,false,false,false);
        check(restored.initialPreference()==0, "returning to full pinyin removes bias");
        InputHabits other = new InputHabits();
        for (int i=0; i<100; ++i) other.commit(KIND_UNKNOWN,0,false,2,i%2==0,false,false);
        for (int i=0; i<10; ++i) other.commit(KIND_PURE,0,false,2,false,false,false);
        check(other.initialPreference()==0 && other.full==0 && other.mixed==0, "T9 and uncertain inputs do not satisfy sample threshold");
        check(other.ninePreference()==0,"nine-key uncertain inputs do not train initials");
        for (int i=0;i<40;i++) other.commit(KIND_PURE,0,false,2,true,false,false);
        check(other.ninePreference()==1 && other.initialPreference()==0,"separate mode preference");
        other.save(path); other=InputHabits.load(path);
        check(other.ninePreference()==1 && other.initialPreference()==0,"separate mode persisted");
        for (int i=0;i<250;i++) other.commit(KIND_FULL,0,false,2,true,false,false);
        check(other.ninePreference()==0,"nine-key preference decays");
    }

    private static Engine.Candidate match(List<Engine.Candidate> list, String word, String code) {
        for (Engine.Candidate c : list)
            if (c.text.equals(word) && c.consumed==code.length() && !c.completion) return c;
        throw new AssertionError("missing complete candidate " + code + " " + word);
    }

    private static void scoring(Engine e) throws Exception {
        e.t9 = false; e.privacy = false; e.setContext(""); e.user.clear();
        for (String[] p : new String[][] {
                {"nih","你好"}, {"nhao","你好"}, {"nh","你好"}, {"n'h","你好"},
                {"bzd","不知道"}, {"bzhd","不知道"}, {"zhgr","中国人"}, {"wshm","为什么"},
                {"zhonggr","中国人"}, {"wsm","为什么"}, {"chf","吃饭"}
        }) {
            e.initialPreference = 0;
            double before = match(e.query(p[0],false),p[1],p[0]).score;
            e.initialPreference = 1;
            List<Engine.Candidate> raw=e.query(p[0],false);
            double after = match(raw,p[1],p[0]).score;
            check(after>before && after-before<=4, "bounded boost " + p[0]);
            match(e.rerankCopy(raw),p[1],p[0]);
        }
        e.initialPreference = 0;
        List<String> normal = PredictionTests.text(e.query("sji"));
        e.initialPreference = 1;
        List<String> frequent = PredictionTests.text(e.query("sji"));
        check(normal.indexOf("设计") > 0 && frequent.get(0).equals("设计"),
                "s+ji should outrank fuzzy shi for a frequent abbreviation user");
        e.initialPreference = 0;
        check(normal.equals(PredictionTests.text(e.query("sji"))), "switching off restores the cached input ranking");
        for (String q : new String[]{"nihao","woaini","xian","xi'an","shi","women","xiexie","zhongguo","en","shenmo"}) {
            for (boolean nine : new boolean[]{false,true}) {
                e.t9=nine;
                String code=nine ? Engine.toT9(q) : q;
                e.initialPreference=0;
                List<Engine.Candidate> before=e.query(code);
                e.initialPreference=1;
                List<Engine.Candidate> after=e.query(code);
                check(PredictionTests.text(before).equals(PredictionTests.text(after)), "preserve " + code);
                for (int i=0; i<Math.min(5,before.size()); i++)
                    check(before.get(i).score==after.get(i).score, "unchanged scores " + code);
            }
        }
        e.t9=false; e.privacy=true;
        e.initialPreference=0;
        double base=match(e.query("nhao",false),"你好","nhao").score;
        e.initialPreference=1;
        check(base==match(e.query("nhao",false),"你好","nhao").score, "privacy ignores learned preference");
        e.privacy=false; e.initialPreference=0;

        WordPack.Term term = new WordPack.Term("星河工坊","xing he gong fang",65);
        WordPack pack = new WordPack(1,"",Collections.singletonList(term));
        for (String q : new String[]{"xhgongf","xinghgf","xhegf","x'h'gong'f","xhgfang","xinghegongfang"})
            check(pack.mixedMatches(q).contains(term), "mixed hot word " + q);
        check(pack.mixedMatches("yhgf").isEmpty() && pack.mixedMatches("xhgfz").isEmpty(),"no wrong or trailing initial");
        e.install(pack);
        match(e.query("xhegf"),"星河工坊","xhegf");
        e.install(WordPack.EMPTY);
        check(!PredictionTests.text(e.query("xhegf")).contains("星河工坊"),"removed pack immediately stops contributing");
    }

    private static void editor(Engine e) throws Exception {
        File file = ShurufaIME.habitsFile(ime);
        ime.prefs.putLong("habit_clear_epoch",31L).putBoolean("habit_adapt",true);
        ime.prefs.putBoolean("instant_learning",false);
        normal();
        enter("nihao");
        enter("nihap");
        enter("shenmo");
        type("bei"); flush();
        int completion=view.candidates.indexOf("北京");
        check(completion>0,"completion is available");
        ime.onCandidate(completion); settled();
        finish();
        InputHabits h = InputHabits.load(file);
        check(h.events==4 && h.pure==0 && h.mixed==0 && h.full<=1,"only confirmed spelling is counted");

        ime.prefs.putLong("habit_clear_epoch",32L);
        normal();
        for (int action:new int[]{CompositionExit.RAW,CompositionExit.DISCARD}) {
            ime.prefs.putInt(CompositionExit.SWITCH,action);
            type("shsh"); flush(); ime.onTool("expand"); flush();
            int first=view.groups.get(0).indexOf("说");
            check(first>=0,"partial for switch");
            ime.onTool("more:0:"+first); flush();
            ime.onKey("LANG"); settled();
            check(ime.editor.fixed.equals(action==CompositionExit.RAW?"说sh":"说"),
                    "retain partial conversion "+action+" "+ime.editor.fixed);
            check(!file.exists(),"do not learn discarded or literal suffix");
            finish(); normal();
        }
        ime.prefs.putInt(CompositionExit.SWITCH,CompositionExit.FIRST);
        type("shsh"); flush(); ime.onTool("expand"); flush();
        int i=view.groups.get(0).indexOf("说");
        check(i>=0,"partial initial selection");
        ime.onTool("more:0:"+i); flush();
        check(!file.exists(), "partial selection does not persist");
        ime.onTool("more:0:"+view.groups.get(0).indexOf("是")); settled();
        finish();
        h=InputHabits.load(file);
        check(h.events==1 && h.pure==1 && h.syllables==2,"one confirmed sample across two picks");
        normal();
        CountDownLatch gate = pause();
        try { type("bzd"); ime.onKey("SPACE"); } finally { gate.countDown(); }
        settled(); finish(); h=InputHabits.load(file);
        check(h.events==2 && h.pure>1.9 && h.syllables>4.9,"fast space also uses selected reading");
        normal();
        for(int n=0; n<27; n++) enter("nih");
        check(e.initialPreference==0,"insufficient accepted samples");
        enter("nhao");
        check(e.initialPreference>0,"preference takes effect on the threshold commit");
        finish();
        h=InputHabits.load(file);
        check(h.events==30 && h.mixed>25 && h.initialPreference()>0,"persisted aggregate on field exit");
        ime.prefs.putBoolean("habit_adapt",false);
        normal(); enter("bzd"); finish();
        check(e.initialPreference==0 && InputHabits.load(file).events==30, "disabled means no reading or writing habits");
        ime.prefs.putBoolean("habit_adapt",true);
        start(TYPE_CLASS_TEXT,PRIVATE); settled(); enter("nh"); finish();
        check(e.initialPreference==0 && InputHabits.load(file).events==30, "no-personalization field");
        normal();
        check(e.initialPreference>0,"ordinary input restores learned weight");
        ime.prefs.putLong("habit_clear_epoch",33L);
        settled(); finish();
        check(e.initialPreference==0 && !file.exists(),"clearing also cancels pending saves");
        e.user.clear();
    }

    static void run() throws Exception {
        int old = checks;
        styles();
        adaptation();
        scoring(ShurufaIME.engine());
        editor(ShurufaIME.engine());
        System.out.println("Initials / habits " + (checks-old) + " assertions");
    }
}
