package com.shurufa.ime;

import android.os.Handler;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

/** 用真实词库和合成编辑框核对符号位置、上屏、作废，以及等待联想期间的顶栏。 */
final class SymbolCandidateTests {
    private static Engine.Candidate symbol(List<Engine.Candidate> list, String label) {
        Engine.Candidate found = null;
        for (Engine.Candidate item : list) {
            if (item.isSymbol()) {
                check(found == null, "only one symbol per reading");
                found = item;
            }
        }
        check(label == null ? found == null : found != null && label.equals(found.text), "symbol " + label);
        return found;
    }

    private static void mapping(Engine e) throws Exception {
        java.util.List<String> ascii=Arrays.asList(SymbolPalette.page(3,false));
        for (char ch=33;ch<127;ch++) if (!Character.isLetterOrDigit(ch))
            check(ascii.contains(String.valueOf(ch)), "ASCII symbol "+ch);
        check(Arrays.asList(SymbolPalette.page(6,false)).contains("§"),"section sign retained");
        for (boolean latin:new boolean[]{false,true}) {
            for (int tab=0;tab<7;tab++) {
                List<String> values=Arrays.asList(SymbolPalette.page(tab,latin));
                check(!values.contains("") && new java.util.HashSet<>(values).size()==values.size(),
                        "unique symbols "+tab);
                if (tab==0 || tab==1 || tab==3 || tab==4) {
                    int caret=values.indexOf("^");
                    check(caret>=0 && caret<(tab==1 ? 20 : 16),"caret first two rows "+tab);
                }
            }
        }
        check("^".equals(SymbolNames.find("en","caret")) && "^".equals(SymbolNames.find("zh","次方")),
                "localized caret names");
        for (String[] lang:new String[][]{{"en","caret"},{"ja","kyaretto"},{"ko","zofjt"},
                {"es","circunflejo"},{"fr","circonflexe"},{"de","zirkumflex"},{"pt","circunflexo"},
                {"ru","циркумфлекс"}})
            check("^".equals(SymbolNames.find(lang[0],lang[1])),"caret name "+lang[0]);
        for (String[] pair : new String[][] {
                {"jia","+"}, {"jian","-"}, {"dengyu","="}, {"baifenbi","%"},
                {"cifang","^"}, {"cifanghao","^"}, {"miyunsuan","^"}, {"charuhao","^"}, {"charufu","^"}, {"tuozifu","^"}, {"fanyinhao","`"}, {"shugang","|"},
                {"jiahao","+"}, {"jianhao","-"}, {"denghao","="}, {"baifenzhi","%"},
                {"baifenhao","%"}, {"cheng","×"}, {"chuyi","÷"}, {"budengyu","≠"},
                {"dayudengyu","≥"}, {"xiaoyu","<"}, {"tanhao","！"}, {"wenhao","？"},
                {"shengluehao","……"}, {"shenglvehao","……"},
                {"genhao","√"}, {"qianfenhao","‰"}, {"sheshidu","℃"}, {"xiegang","/"},
                {"fanzhe","NONE"}, {"youjiantou","→"}, {"aite","@"}}) {
            for (boolean nine : new boolean[]{false,true}) {
                e.t9 = nine;
                String raw = nine ? Engine.toT9(pair[0]) : pair[0];
                String want = pair[1].equals("NONE") ? null : pair[1];
                List<Engine.Candidate> list = e.query(raw, false);
                Engine.Candidate item = symbol(list, want);
                if (want == null) continue;
                int at = list.indexOf(item);
                check(at >= 1 && at <= 2 && item.consumed == raw.length() && !item.corrected && !item.completion,
                        "visible manual symbol, " + raw);
                List<Engine.Candidate> reranked = e.rerankCopy(list);
                check(symbol(reranked, want) == reranked.get(at), "rerank cannot move symbol " + raw);
                e.offerSymbols = false;
                List<Engine.Candidate> normal = e.query(raw, false);
                check(list.size() == normal.size() + 1 && !e.current(item), "opt out " + raw);
                for (int i = 0; i < Math.min(8,normal.size()); i++)
                    check(normal.get(i).text.equals(list.get(i < at ? i : i+1).text), "unchanged neighbors " + raw);
                e.offerSymbols = true;
            }
        }
        e.t9 = true;
        for (String s : Arrays.asList("deng'98","3364'yu'","deng'yu'","3364198"))
            symbol(e.query(s,false),"=");
        symbol(e.query("lia'",false),null);
        symbol(e.query("lian'",false),null);
        symbol(e.query("jia'",false),"+");
        e.t9 = false;
        for (String s : Arrays.asList("j","ji","ji'a","j'ia","jia'","jiaren","dengy","baifen","jialing","ji!a","jiaa","baifenb","jiah"))
            symbol(e.query(s,false),null);
        symbol(e.query("bai'fen'bi"), "%");
        for (String raw : Arrays.asList("yuanzhoulv", "yuan'zhou'lv", "yuanzhoulu", "yuan'zhou'lu")) {
            List<Engine.Candidate> pi = e.query(raw);
            check(!pi.get(0).isSymbol() && pi.indexOf(symbol(pi, "π")) == 1, "manual name and pi "+raw);
            if (raw.equals("yuan'zhou'lv"))
                check(e.select(raw,pi.get(0),false).commit.equals("圆周率"), "fallback name instead of auto symbol");
        }
        e.resetSession("");
        symbol(e.expand("deng'yu").get(0).items,"=");
        symbol(e.query(""),null);
        Engine.Candidate plus=symbol(e.query("jia"),"+");
        check(e.select("jiaoren",plus).commit==null && e.select("jiaa",plus).commit==null
                && e.select("jie",plus).commit==null,"stale symbol must not eat replacement or extra input");
        Engine.Candidate ni = null;
        for (Engine.Candidate c : e.expand("nijia").get(0).items)
            if (c.text.equals("你") && c.consumed==2) {ni=c;break;}
        check(ni!=null && e.select("nijia",ni).remaining.equals("jia"),"segment prefix");
        Engine.SelectResult selected=e.select("jia",symbol(e.query("jia"),"+"));
        check("你+".equals(selected.commit) && e.pendingText().isEmpty(),"keep chosen prefix once");
        check(e.user.records().isEmpty() && e.user.wordCount()==0,"mixed symbol is not trained");
        e.resetSession("");
    }

    private static void editor() throws Exception {
        ime.prefs.putBoolean("instant_learning",true);
        ime.prefs.putBoolean("emoji_cand",false);
        for (String[] p : new String[][]{{"jia","+"},{"jian","-"},{"dengyu","="},{"baifenbi","%"}}) {
            normal(); type(p[0]); flush();
            int index=view.candidates.indexOf(p[1]);
            check(index>0 && index<4 && view.hints.get(index).isEmpty(),"visible symbol "+p[0]+" "+view.candidates);
            ime.onCandidate(index); settled();
            check(ime.editor.fixed.equals(p[1]) && view.composing.isEmpty(),"tap literal, no original "+p[0]);
            finish();
        }
        check(ShurufaIME.engine().user.records().isEmpty() && ShurufaIME.engine().user.wordCount()==0,
                "do not train on symbol tap");
        normal(); type("jia"); flush(); String before=first();
        ime.prefs.putBoolean("symbol_cand",false); settled();
        check(!view.candidates.contains("+") && before.equals(first()),"independent switch");
        ime.prefs.putBoolean("symbol_cand",true); settled();
        check(view.candidates.contains("+"),"re-enable");
        ime.onKey("SPACE"); settled(); check(ime.editor.fixed.equals(before),"space unchanged");
        finish();
        ime.prefs.putBoolean("emoji_cand",true);
        normal();
        StringBuilder symbols = new StringBuilder();
        for (String[] pair : new String[][]{{"jia","+"},{"jian","-"},{"dengyu","="},{"baifenbi","%"}}) {
            type(pair[0]); flush();
            int index = pair[0].startsWith("jia") ? 2 : 1;
            check(pair[1].equals(view.candidates.get(index)), "literal before emoji "+pair[0]+" "+view.candidates);
            ime.onCandidate(index); settled();
            symbols.append(pair[1]);
            check(ime.editor.fixed.equals(symbols.toString()), "tap exact symbol with emoji enabled");
        }
        finish();
        normal(); type("jia"); flush();
        int old=view.candidates.indexOf("+");
        CountDownLatch gate=pause();
        try { type("ren"); ime.onCandidate(old); check(ime.editor.fixed.isEmpty(),"stale displayed symbol"); }
        finally { gate.countDown(); }
        settled();
        check(!view.candidates.contains("+"),"longer word replaces symbol");
        finish();
        normal(); type("jia"); flush();
        ime.onTool("expand"); flush();
        int at=view.groups.get(0).indexOf("+");
        check(at>0,"expanded symbols");
        ime.onTool("more:0:"+at); settled();
        check(ime.editor.fixed.equals("+"),"expanded selection"); finish();
        ime.prefs.putString("mode","t9");
        normal();
        for(char d : "336498".toCharArray()) ime.onKey("T"+d);
        flush();
        ime.onKey("PY:deng"); flush();
        int equal=view.candidates.indexOf("=");
        check(equal>0,"nine locked reading");
        ime.onCandidate(equal); settled(); check(ime.editor.fixed.equals("="),"nine selection");
        finish(); ime.prefs.putString("mode","qwerty");
        normal(); type("ni"); settled();
        String beforePad = view.composing;
        ime.onKey("NUM"); settled();
        check(view.numeric && beforePad.equals(view.composing) && ime.editor.fixed.isEmpty(), "open num without committing");
        ime.onKey("SYM"); settled();
        check(!view.numeric && ime.editor.fixed.isEmpty(), "symbol panel after numbers");
        finish();
        start(PASSWORD,0); ime.onKey("NUM"); settled();
        check(view.numeric && ime.editor.fixed.isEmpty(), "number key never commits NUM in password field");
        ime.onKey("SYM"); type("jia"); settled();
        check(view.candidates.isEmpty() && ime.editor.fixed.equals("jia"),"password no symbol");
        finish();
        ime.prefs.putBoolean("instant_learning",false);
        ShurufaIME.engine().user.clear();
    }

    private static void trial() throws Exception {
        android.content.Context context = new android.content.Context();
        TrialTyping typing = new TrialTyping(context,true);
        TrialTyping.Result r = null;
        for(char c : "baifenbi".toCharArray()) r = typing.input(String.valueOf(c),r,null);
        check(r.labels.indexOf("%")>0,"preview symbols");
        r=typing.input("PICK:"+r.labels.indexOf("%"),r,null);
        check(r.text.equals("%") && r.composing.isEmpty(),"preview exact commit");
        r=typing.input("MODE:t9",r,null);
        for(char c : "5426".toCharArray()) r=typing.input("T"+c,r,null);
        check(r.labels.indexOf("-")>0,"preview nine symbols");
        r=typing.input("PICK:"+r.labels.indexOf("-"),r,null);
        check(r.text.equals("%-"),"preview nine literal");
    }

    private static void transitions() throws Exception {
        normal();
        for (String input : new String[]{"haha", "ha"}) {
            List<String> labels = new java.util.ArrayList<>(view.candidates);
            int transitions = view.toolTransitions;
            CountDownLatch wait = pause();
            try {
                type(input);
                Handler.expire();
                check(!labels.isEmpty() && view.holding() && view.candidates.equals(labels)
                        && view.toolTransitions==transitions, "keep entire last row during query, including emoji");
                ime.onCandidate(0);
                check(ime.editor.fixed.isEmpty(), "cannot select a held row");
            } finally { wait.countDown(); }
            settled();
            check(!view.holding() && !view.candidates.isEmpty() && view.toolTransitions==transitions, "replace held row");
        }
        finish(); normal();
        for(String k : new String[]{"。","！","EMO:😄","？","LIT:'","。"}) {
            int count=view.toolTransitions;
            CountDownLatch gate=pause();
            try {
                ime.onKey(k);
                check(view.holding() && view.showingCandidatesNow(),"stay on strip for "+k);
                Handler.expire(); Handler.expire(); // 模拟超出旧延时上限，工作队列仍被占用
                check(view.holding() && view.toolTransitions==count,"no timed flash for "+k);
            } finally { gate.countDown(); }
            settled();
            if(k.equals("。")||k.equals("！")||k.equals("？"))
                check(!view.holding() && view.toolTransitions==count && !view.candidates.isEmpty(),"direct handoff "+k);
            if(view.candidates.isEmpty()){finish();normal();}
        }
        finish(); normal();
        type("jia"); flush();
        int n=view.toolTransitions;
        ime.onKey("。"); settled();
        check(view.toolTransitions==n && ime.editor.fixed.endsWith("。"),"punctuation after word");
        CountDownLatch blocked=pause();
        try {
            type("nihao"); ime.onKey("SPACE"); Handler.expire();
            check(view.holding() && view.toolTransitions==n, "space pending");
            ime.onKey("！"); ime.onKey("？"); Handler.expire();
            check(view.holding() && view.toolTransitions==n,"multiple queued edits");
        } finally { blocked.countDown(); }
        settled();
        check(view.toolTransitions==n && !view.candidates.isEmpty() && !view.holding(),"one continuous strip");
        blocked=pause();
        try {
            ime.onKey("。"); Handler.expire(); ime.onTool("tools");
            check(!view.showingCandidatesNow(),"manual close while waiting");
        } finally { blocked.countDown(); }
        settled();check(view.candidates.isEmpty(),"no delayed reopen");
        ime.prefs.putString("quick_texts","你好。");
        ime.onTool("quick:0"); settled();
        check(ime.editor.fixed.endsWith("你好。") && !view.candidates.isEmpty(), "new quick input resumes after dismissal");
        ime.prefs.putString("quick_texts","");
        ime.prefs.putBoolean("clip_record",true);
        ime.clipboardService.simulate(new android.content.ClipData("合成测试。",false)); flush();
        int count = view.toolTransitions;
        ime.onClip(0); settled();
        check(ime.editor.fixed.endsWith("合成测试。") && !view.candidates.isEmpty() && view.toolTransitions == count,
                "clipboard to suggestions without flashing");
        ime.onTool("clip_clear"); ime.prefs.putBoolean("clip_record",false);
        finish(); normal(); ime.onKey("。"); ime.onKey("j"); flush();
        check(!view.holding() && view.composing.equals("j"),"new letter supersedes handoff");
        ime.onKey("DEL"); Handler.expire(); flush();
        check(!view.holding() && !view.candidates.isEmpty(),"clear spelling, no stuck hold");
        finish(); normal(); ime.onKey("。");
        start(PASSWORD,0); settled();
        check(!view.showingCandidatesNow(),"no stale content on protected field");
        finish(); normal();
        ime.prefs.putBoolean("predict_start",false); ime.onKey("。"); settled();
        check(!view.showingCandidatesNow(),"actually empty prediction ends hold");
        ime.prefs.putBoolean("predict_start",true);finish();
    }

    static void run() throws Exception {
        int start=checks;
        mapping(ShurufaIME.engine());
        editor();trial();transitions();
        System.out.println("Symbol candidates / candidate bar "+(checks-start)+" assertions");
    }
}
