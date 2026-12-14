package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

import static android.text.InputType.TYPE_CLASS_TEXT;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

final class ChatTests {
    private static void resource() throws Exception {
        List<String> lex = Arrays.asList("好好", "哈哈");
        String header = "PreludeChat1\t2\t1\t0\n", row = "1\t" + "哈哈".hashCode() + "\t18\t17\n";
        for (String data : new String[]{"", header, header + "1\t1\t18\t17\n", header + row + row,
                header.replace("\t2", "\t4") + row, header + row.replace("18", "32"),
                header + row.replace("17", "19"), header + row.replace("17", "abc")}) {
            try {
                ChatPrior.read(new ByteArrayInputStream(data.getBytes(StandardCharsets.US_ASCII)), lex, 2, null, null);
                throw new AssertionError("bad prior accepted");
            } catch (IOException good) { check(true, "reject bad resource"); }
        }
        ChatPrior prior = ChatPrior.read(new ByteArrayInputStream((header + row).getBytes(StandardCharsets.US_ASCII)), lex, 2, null, null);
        check(prior.bonus("好好", -15, true) == 0 && prior.bonus("哈哈", -10, true) > prior.bonus("哈哈", -10, false),
                "only verified words get start counts");
    }

    private static void repairs(Engine e) {
        e.user.clear();
        e.resetSession("");
        e.privacy = e.t9 = false;
        e.correction = e.enhanceIncomplete = e.offerCompletions = true;
        for (String[] pair : new String[][]{{"niha", "你好"}, {"jinti", "今天"}, {"zaosha", "早上"},
                {"mingtia", "明天"}, {"wansha", "晚上"}, {"wji", "忘记"}, {"nhao", "你好"},
                {"nihoa", "你好"}, {"zhonguo", "中国"}, {"zaijain", "再见"}, {"shennme", "什么"},
                {"xhuan", "喜欢"}, {"shi", "是"}, {"shenmo", "什么"}, {"qtia", "其他"}}) {
            List<Engine.Candidate> initial = e.query(pair[0], false);
            List<Engine.Candidate> finalList = e.rerankCopy(initial);
            Engine.Candidate top = finalList.get(0);
            check(top.text.equals(pair[1]) && top.consumed == pair[0].length(),
                    "chat word " + pair[0] + " actual " + top.text);
            check(e.query(pair[0]).get(0).text.equals(top.text), "same direct result " + pair[0]);
            check(!top.completion && !top.isSymbol(), "full coverage " + pair[0]);
            if (pair[0].equals("nhao")) check(!top.corrected && top.omitted > 0, "true mixed spelling");
            if (pair[0].equals("nihoa")) check(top.corrected && top.omitted == 0, "edit not an abbreviation");
        }
        for (String[] row : new String[][]{{"zsh", "早上好"}, {"wsh", "晚上好"}, {"njh", "那就好"},
                {"xwh", "下午好"}, {"zyxx", "注意休息"}, {"hh", "哈哈"}}) {
            List<Engine.Candidate> choices = e.rerankCopy(e.query(row[0], false));
            List<String> text = PredictionTests.text(choices);
            int index = text.indexOf(row[1]);
            check(index >= 0 && index < 5 && text.lastIndexOf(row[1]) == index, "chat phrase " + row[0]);
            check(row[1].equals(e.select(row[0], choices.get(index), false).commit), "exact phrase from pieces");
            e.resetSession("");
        }
        List<Engine.Candidate> firstPass = e.query("hh", false);
        e.preferChat = false;
        check(!e.query("hh").get(0).text.equals("哈哈"), "formal text uses general word priors");
        check(PredictionTests.text(e.query("hh")).equals(PredictionTests.text(e.rerankCopy(firstPass))),
                "switch takes effect during ranking");
        check(e.query("nihoa").get(0).text.equals("你好") && e.query("niha").get(0).text.equals("你好"),
                "repair and tail work independently of chat");
        e.preferChat = true;
        for (String input : new String[]{"buhun", "qiongya", "wanshan", "nihao", "wanshang", "jintian"}) {
            e.enhanceIncomplete = false;
            String expected = e.query(input).get(0).text;
            e.enhanceIncomplete = true;
            check(e.query(input).get(0).text.equals(expected), "preserve complete spelling " + input);
        }
        List<String> valid = PredictionTests.text(e.query("wanshan"));
        check(valid.get(0).equals("完善") && valid.subList(0, 4).contains("晚上"), "protect exact and keep alternate");
        for (Engine.Candidate c : e.query("ni'ho'a"))
            check(!c.text.equals("你好") || c.consumed < "ni'ho'a".length(), "preserve explicit boundary");
        List<Engine.Candidate> before = e.query("nihoa", false);
        e.correction = false;
        List<Engine.Candidate> noEdits = e.query("nihoa");
        for (Engine.Candidate c : noEdits)
            check(!c.text.equals("你好") || c.consumed < 5, "disable edits, keep genuine prefix");
        check(PredictionTests.text(noEdits).equals(PredictionTests.text(e.rerankCopy(before))), "disable edits live");
        check(e.query("niha").get(0).text.equals("你好"), "tail independent of edit switch");
        for (String[] row : new String[][]{{"nv","女"}, {"nver","女儿"}, {"qinglv","情侣"}, {"qinglu","情侣"},
                {"nv'ren","女人"}, {"lvse","绿色"}, {"lanlv","蓝绿"}, {"lvshi","律师"}, {"lvyou","旅游"},
                {"lvy","旅游"}, {"lu","路"}}) {
            Engine.Candidate candidate = e.query(row[0]).get(0);
            check(candidate.text.equals(row[1]) && !candidate.corrected, "standard umlaut " + row[0]);
        }
        check(!PredictionTests.text(e.query("lv")).contains("路") && !PredictionTests.text(e.query("nv")).contains("怒"),
                "ü is not plain u");
        e.correction = true;
        e.privacy = true;
        e.enhanceIncomplete = false;
        List<String> baseline = PredictionTests.text(e.query("niha"));
        e.enhanceIncomplete = true;
        check(baseline.equals(PredictionTests.text(e.query("niha"))), "private bypass");
        e.privacy = false;
    }

    private static void recent(Engine e) throws Exception {
        UserModel u = new UserModel();
        long t = now();
        u.learnWord(null, "设计", "", t);
        u.chose("设计", 2, t);
        double first = u.choiceBoost(2, t).get("设计");
        check(u.choiceBoost(1, t).isEmpty() && u.choiceBoost(4, t).isEmpty(), "choice kind isolation");
        check(Math.abs(u.choiceBoost(2, t + 172800).get("设计") * 2 - first) < .001, "two day decay");
        for (int i = 0; i < 32; i++) u.chose("设计", 1, t);
        check(Math.abs(u.choiceBoost(2, t).get("设计") * 2 - first) < .001, "32 choice decay");
        check(u.choiceBoost(1, t).get("设计") <= 4.5 && u.choiceBoost(1, t+30*86400).isEmpty(), "bounded recency");
        double last = u.choiceBoost(1, t).get("设计");
        UserModel.Choice again = u.chose("设计", 1, t+500);
        u.undoChoice(again);
        check(u.choiceBoost(1, t).get("设计") == last, "undo over existing score");
        check(u.chose("从未确认", 1, t) == null, "only words with active counts");
        File f = new File(ime.getFilesDir(), "choices-test.tsv");
        u.save(f);
        String sample = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        check(sample.contains("C\t2\t设计\t") && !sample.contains("sheji")
                && sample.split("\nC\t", -1).length == 3, "only two aggregated scores, no raw keys");
        u.clear(); u.load(f); u.load(f);
        check(Math.abs(u.choiceBoost(2, now()).get("设计") - first / 2) < .001, "round trip without duplication");
        u.forgetWord("设计");
        check(u.choiceBoost(2, t).isEmpty() && u.choiceBoost(1,t).isEmpty(), "forget all kinds");
        u.load(f); u.clear();
        check(u.choiceBoost(2, t).isEmpty(), "clear recency");
        for (int i=0; i<192; i++) {
            String w = "字" + (char)('一' + i);
            u.learnWord(null, w, "", t);
            u.chose(w, 2, t);
        }
        java.util.Map<String, Double> old = u.choiceBoost(2, t);
        u.learnWord(null, "临时", "", t);
        UserModel.Choice receipt = u.chose("临时", 2, t);
        check(old.size() == 192 && u.choiceBoost(2, t).size() == 192 && u.choiceBoost(2,t).containsKey("临时"), "bounded scores");
        u.undoChoice(receipt);
        check(u.choiceBoost(2,t).equals(old), "undo at capacity restores evicted score and decay step");
        check(f.delete(), "remove sandbox file");

        e.user.clear();
        ime.prefs.putBoolean("instant_learning", true).putString("mode", "qwerty");
        normal(); type("hh"); settled();
        check(first().equals("哈哈"), "chat priority on by default");
        ime.prefs.putBoolean("prefer_chat", false); settled();
        check(!e.preferChat && !first().equals("哈哈"), "live switch for formal spelling");
        ime.prefs.putBoolean("prefer_chat", true); settled();
        check(e.preferChat && first().equals("哈哈"), "live switch back to chat");
        finish();
        normal();
        type("sj"); flush();
        int id = view.candidates.indexOf("设计");
        check(id > 0, "real alternate");
        ime.onCandidate(id); settled();
        check(ime.editor.fixed.equals("设计") && e.user.choiceBoost(2, now()).containsKey("设计"), "accepted alternate");
        ime.onKey("DEL"); settled();
        check(!e.user.knows("设计") && e.user.choiceBoost(2, now()).isEmpty(), "immediate delete undoes boost");
        finish();
        normal(); type("sj"); flush();
        ime.editor.accepts = false;
        ime.onCandidate(view.candidates.indexOf("设计")); settled();
        check(!e.user.knows("设计") && e.user.choiceBoost(2, now()).isEmpty(), "rejected alternate");
        finish();
        normal(); enter("sj"); settled();
        check(e.user.choiceBoost(2, now()).isEmpty(), "automatic selection only learns usual counts");
        finish();
        e.user.clear();
        ime.prefs.putBoolean("instant_learning", false);
        normal(); type("sj"); flush(); ime.onCandidate(view.candidates.indexOf("设计")); settled();
        check(e.user.choiceBoost(2, now()).isEmpty(), "review-first blocks recency");
        finish();
        e.user.clear();
    }

    private static void window(Engine e) throws Exception {
        final long minute=60_000_000_000L;
        ConversationWindow recent=new ConversationWindow();
        check(recent.record(0,"设计",Arrays.asList("设计"),null,true,1)==null,"off by default");
        recent.configure(5);
        int ticket=recent.generation();
        check(recent.record(ticket,"验证码",Arrays.asList("验证","码"),null,true,1)==null,"sensitive whole pick");
        recent.record(ticket,"设计",Arrays.asList("设计"),null,true,1);
        double fresh=recent.read(null,true,1).gain("设计",false);
        double midway=recent.read(null,true,2*minute).gain("设计",false);
        check(fresh>midway && midway>0 && fresh<1 && recent.read(null,true,2*minute).gain("设计",true)==0,
                "continuous time weight and unresolved final");
        Object last=recent.record(ticket,"方案",Arrays.asList("方案"),"设计",false,2*minute);
        java.util.Map<String,Double> weights=new java.util.HashMap<>();
        recent.read("其他",false,2*minute).suggest(weights);
        check(weights.isEmpty(),"no unrelated next term");
        recent.read("设计",false,2*minute).suggest(weights);
        check(weights.containsKey("方案"),"recent transition");
        recent.undo(last);
        check(recent.read(null,true,2*minute).gain("方案",false)==0,"undo recent term");
        weights.clear(); recent.read(null,true,3*minute).suggest(weights);
        check(weights.containsKey("设计"),"reuse recent opening");
        check(recent.read(null,true,5*minute+1)==ConversationWindow.Evidence.EMPTY,"exact window expires");
        recent.configure(15);
        check(recent.record(ticket,"方案",Arrays.asList("方案"),null,true,6*minute)==null,"stale ticket rejected");
        for (int n=0; n<55; n++)
            recent.record(recent.generation(),n==0 ? "你好" : "再见",Arrays.asList(n==0 ? "你好" : "再见"),null,true,n);
        check(recent.read(null,true,56).gain("你好",false)==0 && recent.read(null,true,56).gain("再见",false)<=1.35,
                "bounded buffer and saturated boost");
        recent.forget("再见");
        check(recent.read(null,true,57)==ConversationWindow.Evidence.EMPTY,"forget all matches");
        ime.prefs.putBoolean("instant_learning",true).putBoolean("record_chinese",true)
                .putBoolean("privacy",false).putInt(ConversationWindow.PREF,5);
        normal(); type("sj"); flush();
        int at=view.candidates.indexOf("设计");
        check(at>=0,"term visible for window test");
        ime.onCandidate(at); settled();
        check(e.conversation.read(null,true,System.nanoTime()).gain("设计",false)>0,"receipted selection");
        ime.onKey("DEL"); settled();
        check(e.conversation.read(null,true,System.nanoTime()).gain("设计",false)==0,"backspace undoes window");
        finish(); e.user.clear();
        normal(); type("sj"); flush();
        ime.editor.accepts=false;
        ime.onCandidate(view.candidates.indexOf("设计")); settled();
        check(e.conversation.read(null,true,System.nanoTime())==ConversationWindow.Evidence.EMPTY,"rejected editor");
        finish();
        for (String key : Arrays.asList("instant_learning","record_chinese","privacy","field",ConversationWindow.PREF)) {
            e.user.clear(); normal(); type("sj"); flush();
            ime.onCandidate(view.candidates.indexOf("设计")); settled();
            check(e.conversation.read(null,true,System.nanoTime()).gain("设计",false)>0,"fresh before "+key);
            if (key.equals("field")) { finish(); normal(); }
            else if (key.equals(ConversationWindow.PREF)) ime.prefs.putInt(key,0);
            else ime.prefs.putBoolean(key,key.equals("privacy"));
            settled();
            check(e.conversation.read(null,true,System.nanoTime())==ConversationWindow.Evidence.EMPTY,"boundary "+key);
            finish();
            ime.prefs.putBoolean("instant_learning",true).putBoolean("record_chinese",true)
                    .putBoolean("privacy",false).putInt(ConversationWindow.PREF,5);
        }
        e.user.clear(); ime.prefs.putInt(ConversationWindow.PREF,0).putBoolean("instant_learning",false);
    }

    private static long now() { return System.currentTimeMillis() / 1000; }

    static void run() throws Exception {
        int old = checks;
        resource(); repairs(ShurufaIME.engine()); recent(ShurufaIME.engine()); window(ShurufaIME.engine());
        System.out.println("Conversation and learning " + (checks - old) + " assertions");
    }
}
