package com.shurufa.ime;

import android.os.Handler;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
        check(view.composing.equals("说sh") && view.groupLabels.contains("sh") && !view.loading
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
        check(view.groupLabels.contains("ni") && view.groups.get(0).contains("你好"), "T9 expanded page");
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

    // No dictionary contains every name. Whatever the prediction, each part of
    // a long input can be picked in turn, on the strip or in a reading tab.
    private static void pieceByPiece() throws Exception {
        Engine e = ShurufaIME.engine();
        String[][] cases = {
                {"wo zuo tian zai lu xiao chi de fan", "我昨天在陆筱吃的饭"},
                {"ta shuo ping zhan te bie hao wan", "他说軿谵特别好玩"},
                {"zhe ge zi nian wu zhe yan dui bu dui", "这个字念吴哲俨对不对"}};
        for (String[] test : cases) for (int mode=0; mode<4; mode++) {
            e.resetSession("example.chat"); e.setContext("");
            e.t9 = mode==1;
            StringBuilder typed = new StringBuilder();
            String[] syllables = test[0].split(" ");
            for (int i=0;i<syllables.length;i++) {
                String part = syllables[i];
                if (mode==2 && "ta te zai de dui".contains(part)) part = part.substring(0,1);
                if (mode==3 && i>0) typed.append('\'');
                typed.append(e.t9 ? Engine.toT9(part) : part);
                syllables[i] = part;
            }
            String raw = typed.toString();
            int at=0;
            while (at<test[1].length()) {
                List<Engine.Candidate> first = e.query(raw,false), row = e.rerankCopy(first);
                if (row==null) row = first;
                for (List<Engine.Candidate> list : java.util.Arrays.asList(first,row)) {
                    check(list.size()<=e.maxCandidates+Engine.MAX_EXACT_TAIL,"bounded strip "+raw);
                    HashSet<String> seen = new HashSet<>();
                    for (Engine.Candidate c : list)
                        check(seen.add(c.text+c.consumed) && c.consumed>0 && c.consumed<=raw.length(),"unique pieces "+raw+" "+c.text);
                }
                ArrayList<Engine.Candidate> all = new ArrayList<>(row);
                for (Engine.Group g : e.expandPrefixes(raw,row)) all.addAll(g.items);
                Engine.Candidate best=null;
                String rest=null;
                for (Engine.Candidate c : all) {
                    if (c.completion || c.isSymbol() || !test[1].startsWith(c.text,at)
                            || best!=null && best.text.length()>=c.text.length()) continue;
                    StringBuilder tail = new StringBuilder();
                    for (int i=at+c.text.length();i<syllables.length;i++) {
                        if (mode==3 && tail.length()>0) tail.append('\'');
                        tail.append(e.t9 ? Engine.toT9(syllables[i]) : syllables[i]);
                    }
                    if (!raw.substring(c.consumed).replaceFirst("^'","").equals(tail.toString())) continue;
                    best=c;
                    rest=tail.toString();
                }
                check(best!=null,"cannot continue "+raw+" with "+test[1].substring(at));
                Engine.SelectResult pick = e.selectDeferred(raw,best,false);
                at+=best.text.length();
                check(pick.remaining.equals(rest) && (at<test[1].length() ? pick.commit==null : test[1].equals(pick.commit)),
                        "piece keeps the other keys "+raw+" "+best.text+" "+pick.remaining+" "+pick.commit);
                raw=rest;
            }
        }
        e.t9=false;
        e.resetSession("example.chat"); e.setContext("");
        // Common characters of the first syllable come before the long tail.
        List<String> strip = PredictionTests.text(e.query("wozuotianzailuxiaochidefan"));
        for (String text : new String[]{"我","我昨天","握","窝"}) check(strip.indexOf(text)>=0 && strip.indexOf(text)<60,"opening "+text);

        // The same glyph for z and zhe must consume zhe on both frames.
        // For xi + an vs xian keep both complete cuts within reach.
        for (String[] test : new String[][]{{"zhe","gehaowanma","着"},
                {"xi","anrenzhang","西"},{"xian","renzhang","先"}}) {
            for (boolean rerank : new boolean[]{false,true}) {
                e.resetSession("example.chat");
                e.setContext("");
                String raw=test[0]+test[1];
                List<Engine.Candidate> first=e.query(raw,false);
                List<Engine.Candidate> row=rerank ? e.rerankCopy(first) : first;
                int index=PredictionTests.text(row).indexOf(test[2]);
                check(index>=0 && index<200 && row.get(index).consumed==test[0].length(),
                        "wrong opening "+raw+" "+test[2]+" rerank="+rerank);
                Engine.SelectResult pick=e.selectDeferred(raw,row.get(index),false);
                check(pick.commit==null && test[1].equals(pick.remaining),"wrong unselected suffix "+raw);
            }
        }

        // Adding many exact spellings must not push the usable prefix past
        // the expanded strip, or replace it with a one-initial homograph.
        for (String[] test : new String[][]{{"一只眼","jinh","shiming","睛"},
                {"","dan","dezouqu","胆"},{"","zgufang","zhongshenghuo","住房"}}) {
            e.resetSession("example.chat");
            e.setContext(test[0]);
            String raw = test[1]+test[2];
            List<Engine.Candidate> row = e.rerankCopy(e.query(raw,false));
            Engine.Candidate prefix=null;
            for (int i=0;i<Math.min(200,row.size());i++) {
                Engine.Candidate c=row.get(i);
                if (c.text.equals(test[3]) && c.consumed==test[1].length()) { prefix=c; break; }
            }
            check(prefix!=null,"usable prefix missing "+raw+" "+test[3]);
            Engine.SelectResult pick = e.selectDeferred(raw,prefix,false);
            check(pick.commit==null && pick.remaining.equals(test[2]),"prefix consumed next keys "+raw);
            e.cancelPending();
        }
        // Correct the whole opening phrase before accepting the first
        // character leaves an unrecognizable typo at the start of the tail.
        for (String[] test : new String[][]{{"fenssn","xingtigao","分散"},
                {"youqiguo","demazenmeyang","有去过"}}) {
            e.resetSession("example.chat");
            e.setContext("");
            String raw = test[0]+test[1];
            List<Engine.Candidate> row = e.rerankCopy(e.query(raw,false));
            List<String> text = PredictionTests.text(row);
            int head = text.indexOf(test[2].substring(0,1)), repair = text.indexOf(test[2]);
            check(head>=0 && head<9 && repair>=0 && repair<18,"missing opening repair "+raw);
            Engine.Candidate phrase = row.get(repair);
            check(phrase.consumed==test[0].length(),"opening repair consumed next syllable "+raw);
            Engine.SelectResult pick = e.selectDeferred(raw,phrase,false);
            check(pick.commit==null && test[1].equals(pick.remaining),"opening repair tail "+raw);
            e.cancelPending();
        }
        // Full and nine-key spellings should retain the sentence shortlist
        // and still let the user commit a prefix without paging.
        for (String[] test : new String[][]{
                {"它们经过加密","gengnanbeijianshi","更难被监视","更难","gengnan"},
                {"","924746892644862436494664","在收养过程中","在","924"}}) {
            e.resetSession("example.chat");
            e.setContext(test[0]);
            e.t9 = Character.isDigit(test[1].charAt(0));
            List<Engine.Candidate> row = e.rerankCopy(e.query(test[1],false));
            int full = PredictionTests.text(row).indexOf(test[2]);
            int cut = PredictionTests.text(row).indexOf(test[3]);
            check(full>=0 && full<5 && row.get(full).consumed==test[1].length(),"lost sentence "+test[1]);
            check(cut>=0 && cut<9 && row.get(cut).consumed==test[4].length(),"lost piece "+test[1]);
        }
        e.t9=false;
        e.setContext("");
    }

    private static void exactTermAndBoundary() throws Exception {
        Engine e = ShurufaIME.engine();
        e.user.clear();
        ime.prefs.putString("mode","qwerty");
        normal();
        for (String left : new String[]{"", "污水"}) {
            e.setContext(left);
            for (String code : new String[]{"huafenchi", "hua'fen'chi", "huafchi", "huafenchiwo", "huaf"}) {
                List<Engine.Candidate> quick = e.query(code, false);
                List<String> original = PredictionTests.text(quick);
                List<Engine.Candidate> ranked = e.rerankCopy(quick);
                check(ranked != null && original.equals(PredictionTests.text(quick)), "independent rerank " + code);
                for (List<Engine.Candidate> row : java.util.Arrays.asList(quick, ranked, e.query(code))) {
                    List<String> words = PredictionTests.text(row);
                    if (code.replace("'","").equals("huafenchi")) {
                        int at = words.indexOf("化粪池");
                        check(at >= 0 && at < 5 && at == words.lastIndexOf("化粪池")
                                && row.get(at).consumed == code.length(), "exact term lost or duplicated " + code);
                    }
                    int i = words.indexOf("化");
                    check(i >= 0 && !row.get(i).corrected, "literal prefix beats the huaf repair " + code);
                    Engine.SelectResult pick = e.selectDeferred(code, row.get(i), false);
                    check(pick.commit == null && pick.remaining.equals(code.substring(code.indexOf('f')))
                            && e.pendingText().equals("化"), "lost initial " + code + " -> " + pick.remaining);
                    e.cancelPending();
                }
            }
        }
        e.setContext("");
        List<Engine.Candidate> books = e.query("huaxueshu", false);
        List<String> homophones = PredictionTests.text(e.rerankCopy(books));
        check(homophones.contains("化学书") && homophones.indexOf("滑雪术") > 1,
                "restore the other exact homophone without treating it as unique");
        check(!PredictionTests.text(e.query("hu'a'fen'chi")).contains("化粪池"),
                "do not cross a manual break inside hua");
        check(PredictionTests.text(e.query("huuafenchi")).contains("化粪池"),
                "a genuinely doubled key can still be repaired");
        finish();

        normal();
        type("huafenchi"); settled();
        check(view.candidates.indexOf("化粪池") >= 0 && view.candidates.indexOf("化粪池") < 5,
                "whole term on the settled strip");
        ime.onTool("expand"); settled();
        ime.onTool("more:0:" + at(0,"化")); settled();
        check(view.composing.equals("化fen'chi") && first().equals("粪池") && ime.editor.fixed.isEmpty(),
                "preserve f and offer the matching suffix " + view.composing);
        ime.onKey("DEL"); settled();
        check(view.composing.equals("hua'fen'chi") && e.pendingText().isEmpty(), "undo restores original input");
        if (!view.isMore()) { ime.onTool("expand"); settled(); }
        ime.onTool("more:0:" + at(0,"化")); settled();
        ime.onTool("more:0:" + at(0,"粪")); settled();
        check(view.composing.equals("化粪chi") && first().equals("池"), "second verified prefix");
        ime.onTool("more:0:" + at(0,"池")); settled();
        check(ime.editor.fixed.equals("化粪池") && !view.isMore(), "commit three pieces once");
        finish();
        e.user.clear();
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
        pieceByPiece();
        exactTermAndBoundary();
        newPhrase();
        ShurufaIME.engine().user.clear();
        System.out.println("Expanded candidates " + (checks-before) + " assertions");
    }
}
