package com.shurufa.ime;

import android.os.Handler;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

/** 真实引擎，合成编辑器。用闩锁控制回调顺序，不根据机器快慢设断言。 */
final class ExpandedCandidateTests {
    private static int at(int group, String word) {
        int i = view.groups.get(group).indexOf(word);
        check(i >= 0, "missing expanded choice " + group + " " + word);
        return i;
    }

    private static void repeatedInitials() throws Exception {
        normal();
        type("shsh");
        flush();
        CountDownLatch gate = pause();
        try {
            int count = view.resets;
            ime.onTool("expand");
            check(view.isMore() && !view.loading && view.groups.get(0).get(0).equals(first()),
                    "open immediately from the strip while the worker is busy");
            int i = at(0,"说");
            view.browsing = true;
            ime.onTool("more:0:" + i);
            check(view.loading && ime.editor.fixed.isEmpty(), "partial pick defers commit");
            ime.onTool("more:0:" + i);
            ime.onCandidate(0);
            Handler.expire();
            check(view.isMore() && view.resets == count+2 && view.selected == 0 && !view.browsing
                    && view.groups.get(0).isEmpty() && view.loading, "slow query clears stale hits and resets both columns");
        } finally { gate.countDown(); }
        settled();
        check(view.composing.equals("说sh") && view.groups.size()==1 && !view.loading
                && first().equals(view.groups.get(0).get(0)), "identical labels, new page, correct remainder");
        ime.onTool("more:0:" + at(0,"是"));
        settled();
        check(!view.isMore() && ime.editor.fixed.equals("说是") && !view.highlight && !view.candidates.isEmpty(),
                "finish once and return to contextual predictions");
        finish();
    }

    private static void delayedGroups() throws Exception {
        normal();
        type("nihao");
        flush();
        CountDownLatch gate = pause();
        int count = view.resets;
        try {
            ime.onTool("expand");
            check(view.groups.size()==1 && !view.groups.get(0).isEmpty(),"initial page before exact groups");
            ime.onTool("expand");
            check(!view.isMore(), "close synchronously");
        } finally { gate.countDown(); }
        settled();
        check(!view.isMore(),"delayed task cannot reopen a closed panel");
        gate = pause();
        try {
            ime.onTool("expand");
            view.browsing = true;
        } finally { gate.countDown(); }
        settled();
        check(view.isMore() && view.resets==count+2 && view.browsing, "adding tabs does not disturb browsing");
        int ni = view.groupLabels.indexOf("ni");
        check(ni>0, "exact prefix group");
        ime.onTool("moretab:"+ni);
        int old = at(ni,"你");
        ime.onTool("more:"+ni+":"+old);
        flush();
        check(!view.loading && view.selected==0 && !view.browsing && view.resets==count+3
                && view.composing.equals("你hao") && view.groups.get(0).get(0).equals(first()),
                "first and neural results share a new page");
        Handler.expire(); flush();
        check(!view.loading && view.resets==count+3 && view.groupLabels.contains("hao"),
                "late progress timer cannot remove a ready page");
        ime.onTool("more:0:"+at(0,"好"));
        settled();
        check(ime.editor.fixed.equals("你好") && first().equals("请问") && !view.isMore(),
                "two segment commit and contextual continuation");
        finish();

        normal();
        type("nihao"); flush();
        gate = pause();
        try {
            ime.onTool("expand");
            ime.onFinishInput();
            start(PASSWORD,0);
            ime.onTool("more:0:0");
        } finally { gate.countDown(); }
        settled();
        check(!view.isMore() && view.candidates.isEmpty() && ime.editor.fixed.isEmpty(),"discard previous field page");
        finish();

        ime.prefs.putString("mode","t9");
        normal();
        for (char c : Engine.toT9("nihao").toCharArray()) ime.onKey("T"+c);
        flush(); ime.onTool("expand"); flush();
        int initial = view.resets;
        check(view.groups.size()==1 && view.groups.get(0).contains("你好"), "T9 expanded page");
        ime.onKey("DEL"); flush();
        check(!view.loading && view.resets==initial+1 && view.groups.get(0).get(0).equals(first()),"T9 delete refresh");
        ime.onTool("expand");
        finish();

        normal();
        for (char c : Engine.toT9("ren").toCharArray()) ime.onKey("T"+c);
        settled(); ime.onTool("expand"); settled();
        int ren = view.groupLabels.indexOf("ren");
        check(ren>0 && view.groups.get(ren).contains("仁") && !view.groups.get(ren).contains("盆"),
                "T9 open one exact reading among shared codes");
        ime.onTool("moretab:"+ren);
        ime.onTool("more:"+ren+":"+at(ren,"紝"));
        settled();
        check(ime.editor.fixed.equals("紝") && !view.isMore(), "commit rare character from T9 reading tab");
        finish(); ime.prefs.putString("mode","qwerty");
    }

    private static ByteArrayInputStream bytes(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void rarePrefixes() throws Exception {
        Engine e = new Engine();
        e.load(bytes("是\tshi\t1000\n好\thao\t1000\n时\tshi\t80\n"), bytes(""));
        e.loadRare(bytes("hao\t号\nshi\t是 适 识 适\nshi hao\t嗜好\n"));
        int before = e.entryCount();
        List<Engine.Group> groups = e.expand("shihao");
        check(groups.size()==3 && groups.get(2).label.equals("shi"),"prefixes including rare-only group");
        List<Engine.Candidate> shi = groups.get(2).items;
        check(shi.size()==4 && new HashSet<>(PredictionTests.text(shi)).size()==4, "deduplicated exact and rare");
        check(e.entryCount()==before && e.expand("shihao").size()==3 && e.entryCount()==before, "opening never grows indexes");
        Engine.Candidate selected = shi.get(PredictionTests.text(shi).indexOf("适"));
        check(e.pinyinOf(selected).equals("shi") && selected.consumed==3, "rare prefix length");
        check(e.select("shihao",selected,false).remaining.equals("hao") && e.entryCount()==before+1,
                "only selected rare prefix enters the index");
        check(e.select("hao",e.query("hao").get(0),false).commit.equals("适好"),"rare prefix commits once");
        Engine.Candidate whole = e.expand("shihao").get(1).items.get(0);
        check(e.select("shihao",whole,true).commit.equals("嗜好"),"rare whole group commits once");
        check(PredictionTests.text(e.query("shihao")).contains("嗜好"), "learned reading remains available");
        e.privacy=true;
        check(e.select("shihao",selected,false).remaining.equals("shihao") && e.pendingText().isEmpty(),
                "private field rejects stale rare selection");
    }

    private static void newPhrase() throws Exception {
        Engine e=ShurufaIME.engine();
        ime.prefs.putString("mode","qwerty").putBoolean("instant_learning",true)
                .putBoolean("record_chinese",true);
        e.user.clear();
        normal();
        type("shunen"); settled(); ime.onTool("expand"); settled();
        check(view.groupLabels.contains("shu") && view.groupLabels.contains("shun"),
                "both initial readings accessible before learning "+view.groupLabels);
        int shu=view.groupLabels.indexOf("shu");
        ime.onTool("moretab:"+shu);
        ime.onTool("more:"+shu+":"+at(shu,"舒")); settled();
        check(view.composing.equals("舒nen"),"selecting shu preserves nen: "+view.composing);
        ime.onTool("more:0:"+at(0,"嫩")); settled();
        check(ime.editor.fixed.equals("舒嫩") && "shu nen".equals(e.user.phraseSnapshot().get("舒嫩")),
                "approved segmentation follows selected words");
        finish();
        normal(); type("shunen"); settled();
        check(first().equals("舒嫩") && view.composing.equals("shu'nen"),"learned first + display "+first()+" "+view.composing);
        ime.onTool("expand"); settled();
        check(view.groupLabels.indexOf("shu nen")==1 && view.groups.get(1).contains("舒嫩")
                && view.groupLabels.indexOf("shu")<view.groupLabels.indexOf("shun"),"learned tabs "+view.groupLabels);
        check(!view.groupLabels.contains("shun en"),"no label from a competing reading");
        finish();
        normal(); type("shu"); ime.onKey("SEP"); ime.onKey("SEP"); type("nen"); settled();
        check(view.composing.equals("shu'nen"),"no double manual separators");
        ime.onTool("expand"); settled();
        check(view.groupLabels.contains("shu") && view.groupLabels.contains("shu nen")
                && !view.groupLabels.contains("shun"),"explicit boundary in expanded view "+view.groupLabels);
        shu=view.groupLabels.indexOf("shu");
        ime.onTool("moretab:"+shu); ime.onTool("more:"+shu+":"+at(shu,"舒")); settled();
        check(view.composing.equals("舒nen"),"separator consumed once");
        finish();
        normal(); type("shun"); ime.onKey("SEP"); type("en"); settled();
        ime.onTool("expand"); settled();
        check(!view.groupLabels.contains("shu nen") && !view.groups.get(0).contains("舒嫩")
                && view.composing.equals("shun'en"),"manual split beats learned one");
        finish();
        e.user.clear();
        ime.prefs.putBoolean("instant_learning",false);
    }

    static void run() throws Exception {
        int before = checks;
        repeatedInitials();
        delayedGroups();
        rarePrefixes();
        newPhrase();
        ShurufaIME.engine().user.clear();
        System.out.println("Expanded candidates " + (checks-before) + " assertions");
    }
}
