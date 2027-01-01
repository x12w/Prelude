package com.shurufa.ime;

import android.os.Handler;
import android.os.Looper;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

/** 逐键驱动真实服务。先排空两次排序，再明确推进停顿定时器，不依赖测试机器的速度。 */
final class PinyinLineTests {
    private static void umlautE() throws Exception {
        for (String[] example : new String[][]{
                {"nue","虐"}, {"lue","略"}, {"nve","虐"}, {"lve","略"},
                {"nue'dai","虐待"}, {"gong'lue","攻略"}, {"nu'er","女儿"}}) {
            normal();
            type(example[0].replace("'","")); settled();
            check(view.composing.equals(example[0]) && first().equals(example[1]),
                    "ue line "+example[0]+" → "+view.composing+" "+first());
            ime.onKey("SPACE"); settled();
            check(ime.editor.fixed.equals(example[1]) && view.composing.isEmpty(), "ue commit "+example[0]);
            finish(); ShurufaIME.engine().user.clear();
        }
        normal();
        type("lu"); ime.onKey("SEP"); type("e"); settled();
        check(view.composing.equals("lu'e") && first().equals("绿萼"), "manual break before e");
        finish(); ShurufaIME.engine().user.clear();

        ime.prefs.putString("mode","t9");
        for (String[] example : new String[][]{{"nue","虐"}, {"lue","略"}}) {
            normal();
            String code=Engine.toT9(example[0]);
            for (char digit:code.toCharArray()) ime.onKey("T"+digit);
            settled();
            List<String> labels=ShurufaIME.engine().t9Syllables(code,new int[1]);
            check(labels.contains(example[0]) && !labels.contains(example[0].replace('u','v')),
                    "one selectable T9 spelling "+labels);
            ime.onKey("PY:"+example[0]); settled();
            check(first().equals(example[1]) && view.composing.startsWith(example[0]), "T9 lock "+example[0]);
            ime.onKey("SPACE"); settled();
            check(ime.editor.fixed.equals(example[1]), "T9 commit "+example[0]);
            finish(); ShurufaIME.engine().user.clear();
        }
        ime.prefs.putString("mode","qwerty");
    }

    static void run() throws Exception {
        int before = checks;
        String locked = PinyinDraft.lock("64'426", "ni");
        check(locked.equals("ni'426") && PinyinDraft.lock(locked,"hao").equals("ni'hao'"), "lock adjacent T9 syllables");
        check(PinyinDraft.lock(locked,"ni").equals(locked) && PinyinDraft.lock("642","nihao").equals("642"),
                "stale syllable cannot consume different or missing keys");
        check(PinyinDraft.unlock("ni'hao'",-1).equals(locked) && PinyinDraft.unlock("ni'hao'",4).equals("ni'hao'"),
                "unlock the trailing syllable only from its end");
        check(PinyinDraft.remaining("ni''hao",2).equals("hao") && PinyinDraft.remaining("ni",9).isEmpty(),
                "partial pick keeps unconsumed keys");
        check(CodeKeys.original("t9","ni'hao'").equals("64426") && CodeKeys.original("qwerty","ni'hao").equals("ni'hao"),
                "a locked syllable has a different physical representation");
        String longKeys = String.join("", java.util.Collections.nCopies(16, "nihao'"));
        PinyinCandidates preview = PinyinCandidates.preview("qwerty", longKeys);
        check(preview.query.length() == 59 && preview.raw.equals(longKeys) &&
                PinyinCandidates.live("qwerty", longKeys, false).query.equals(longKeys),
                "bound preview work at a separator without altering the live draft");
        String digits = String.join("", java.util.Collections.nCopies(80, "6"));
        PinyinCandidates nine = PinyinCandidates.preview("t9", digits);
        check(nine.nine && nine.query.length() == 64 && nine.raw.equals(digits)
                && PinyinCandidates.previewCapacity("t9") == 256
                && PinyinCandidates.previewCapacity("double") == 32,
                "nine-key trial keeps all raw keys even if there is no separator");
        int[] draws = {0};
        PinyinLine line = new PinyinLine(new Handler(Looper.getMainLooper()), () -> draws[0]++);
        line.show("fangan", "fan'gan", false);
        line.show("fangan", "fang'an", false);
        check(line.text().equals("fangan"), "two rankings must not confirm one another");
        Handler.expire();
        check(line.text().equals("fang'an") && draws[0]==1, "settle once with latest reading");
        check(line.show("fangana", null, false).equals("fang'ana"), "append without dropping marks");
        line.show("fangana", "fan'ga'na", false);
        check(line.show("fangan", null, false).equals("fang'an"), "backspace keeps visible prefix");
        Handler.expire();
        check(draws[0]==1, "backspace cancels stale result");
        check(line.show("fang", null, false).equals("fang"), "no trailing auto separator");
        check(line.show("fang'", "fang", false).equals("fang'"), "explicit trailing separator");
        check(line.show("fang'an", "fangan", false).equals("fang'an"), "explicit split wins");
        line.clear();
        line.show("niha", "ni'ha", false);
        check(line.show("nihao", "ni'hao", false).equals("ni'hao"), "stable prefix before idle");
        line.show("nihaom", "n'i'hao'm", false);
        check(line.text().equals("ni'haom"), "conflict must not move visible split");
        line.clear();
        Handler.expire();
        check(line.text().isEmpty() && draws[0]==1, "discard pending line on clear");
        check(line.show("743666", "shen'mo", true).equals("shenmo"), "T9 letters arrive without waiting");
        Handler.expire();
        check(line.text().equals("shen'mo"), "T9 settled");
        check(line.show("74366", null, true).equals("shen'm"), "T9 trim");
        check(line.show("shen'66", "shen'mo", true).equals("shen'mo"), "locked T9 syllable");
        line.show("shen'66744", "shen'mo'shi", true);
        check(line.text().equals("shen'moshi"), "locked T9 still defers automatic suffix");
        Handler.expire();
        check(line.text().equals("shen'mo'shi"), "locked T9 suffix settles");
        line.clear();
        line.show("74",null,true);
        check(line.show("743",null,true).equals("743"),"no lost digit while waiting for first result");
        line.show("743666","shen'mo",true);
        check(line.show("shen'66",null,true).equals("shen'mo"),"no raw digit flash when locking");
        check(line.show("743666",null,true).equals("shenmo"),"remove manual mark when unlocking");
        line.clear();
        line.show("shen'","shen'",true);
        check(line.show("shen'6",null,true).equals("shen'"),"locked letters do not blink to a mixed digit input");
        line.clear();

        for (String raw : new String[]{"nihaoshijie","weishenmo","changan","nihaowoxiangwenyixia"}) {
            normal();
            String previous = "";
            for (int i = 1; i <= raw.length(); i++) {
                String prefix = raw.substring(0, i);
                ime.onKey(prefix.substring(i-1));
                check(view.composing.equals(previous+prefix.charAt(i-1)), "immediate echo "+prefix);
                flush();
                check(view.composing.replace("'","").equals(prefix), "letters after rerank "+prefix);
                int last = previous.lastIndexOf('\'');
                check(view.composing.startsWith(previous.substring(0,last+1)), "no backwards jump "+prefix);
                previous = view.composing;
            }
            List<String> cands = view.candidates;
            Handler.expire();
            check(cands == view.candidates && !cands.isEmpty(), "settling must not replace candidates");
            if (raw.equals("weishenmo")) check(view.composing.equals("wei'shen'mo"), "keep entered spelling");
            finish();
        }
        for (boolean pause : new boolean[]{false,true}) {
            normal(); type("wpmen"); flush();
            if (pause) Handler.expire();
            check(view.composing.equals(pause ? "w'p'men" : "wpmen"), "tap the line actually shown");
            ime.onComposeTap(pause ? 3 : 2); ime.onKey("DEL"); type("o"); settled();
            check(view.composing.equals("women") && view.composeCursor==2 && first().equals("我们"),
                    "cursor mapping before and after split");
            finish();
        }
        normal(); type("nihao"); flush();
        check(first().equals("你好"), "candidate available before timer");
        ime.onKey("SPACE"); settled();
        check(ime.editor.fixed.equals("你好") && view.composing.isEmpty(), "no late text after commit");
        type("nihao"); flush(); ime.onKey("CLEAR"); settled();
        check(view.composing.isEmpty(), "no late text after clear");
        CountDownLatch gate = pause();
        try {
            type("xi"); ime.onKey("SEP"); type("an");
            check(view.composing.equals("xi'an"), "manual separator is synchronous");
        } finally { gate.countDown(); }
        settled();
        check(view.composing.equals("xi'an"), "manual separator survives ranking");
        ime.onKey("CLEAR"); type("nihao"); flush();
        start(PASSWORD,0); settled();
        check(view.secure && view.composing.isEmpty(), "no pending text in password field");
        finish(); ShurufaIME.engine().user.clear();
        ime.prefs.putString("mode","t9");
        normal();
        for (char digit:Engine.toT9("shenmo").toCharArray()) { ime.onKey("T"+digit); flush(); }
        check(view.composing.replace("'","").equals("shenmo") && first().equals("什么"),
                "T9 candidates before the idle timer");
        ime.onKey("PY:shen");
        check(view.composing.equals("shen'mo"),"immediate T9 lock with partial suffix");
        settled();
        check(view.composing.equals("shen'mo") && first().equals("什么"),"T9 settled after lock");
        ime.onKey("SPACE"); settled();
        check(ime.editor.fixed.equals("什么") && view.composing.isEmpty(),"no late T9 split after commit");
        finish(); ShurufaIME.engine().user.clear();
        ime.prefs.putString("mode","qwerty");
        umlautE();
        System.out.println("Pinyin line assertions " + (checks-before));
    }
}
