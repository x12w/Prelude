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

    private static void choose(String reading, String word) throws Exception {
        int group = view.groupLabels.indexOf(reading);
        check(group > 0, "missing " + reading + " in " + view.groupLabels);
        ime.onTool("moretab:" + group);
        ime.onTool("more:" + group + ":" + at(group, word));
        settled();
    }

    private static void ambiguousOpening() throws Exception {
        Engine e = ShurufaIME.engine();
        // xian is also xi + an. T9 has several hundred complete homophones
        // for these digits. Locking xi must still give all of its characters.
        for (int mode = 0; mode < 3; mode++) {
            ime.prefs.putString("mode",mode == 0 ? "qwerty" : "t9");
            normal();
            if (mode == 0) type("xian");
            else for (char d : Engine.toT9("xian").toCharArray()) ime.onKey("T" + d);
            settled();
            if (mode == 2) { ime.onKey("PY:xi"); settled(); }
            ime.onTool("expand"); settled();
            for (int pass = 0; pass < 2; pass++) {
                check(view.groupLabels.contains("xian") == (mode != 2),
                        "respect locked reading " + view.groupLabels);
                choose("xi", "汐");
                check(ime.editor.fixed.isEmpty() && e.pendingText().equals("汐")
                        && view.groupLabels.contains("an"), "retain an after xi");
                if (pass == 0) {
                    ime.onKey("DEL"); settled();
                    check(e.pendingText().isEmpty() && ime.editor.fixed.isEmpty()
                            && view.groupLabels.contains("xi"), "undo restores the same reading and keys");
                }
            }
            choose("an", "安");
            check(ime.editor.fixed.equals("汐安") && !view.isMore(), "commit the two parts once");
            finish();
            e.user.clear();
        }
        ime.prefs.putString("mode","qwerty");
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

    private static void correctionAndCut() throws Exception {
        Engine e = ShurufaIME.engine();
        normal(); type("qianga"); settled();
        String automatic = first(), shortLabel = "强 · qiang";
        int cut = view.candidates.indexOf(shortLabel);
        check(cut > 0 && view.candidates.contains("强"), "distinguish a repair from its literal opening");
        ime.onCandidate(cut); settled();
        check(e.pendingText().equals("强") && view.composing.endsWith("a") && ime.editor.fixed.isEmpty(),
                "short label picks just qiang");
        ime.onKey("DEL"); settled();
        check(e.pendingText().isEmpty() && view.candidates.contains(shortLabel), "undo restores both choices");
        ime.onTool("expand"); settled();
        check(at(0,shortLabel) > 0, "same key hint in the expanded grid");
        ime.onTool("more:0:" + at(0,"强")); settled();
        check(ime.editor.fixed.equals("强") && e.pendingText().isEmpty(), "the correction still commits all keys");
        finish();
        e.user.clear();
        normal(); type("qianga"); settled();
        check(first().equals(automatic), "opening the grid did not change the default");
        ime.onKey("SPACE"); settled();
        check(ime.editor.fixed.equals(automatic), "space keeps the automatic choice");
        finish();
        e.user.clear();
    }

    private static void mixedFallback() throws Exception {
        Engine e = ShurufaIME.engine();
        e.t9 = false;
        for (String[] test : new String[][]{
                {"kongh","deqxiang","箜篌"}, {"ryuan","dzhaop","蝾螈"},
                {"lvb","zhijfang","铝箔"}, {"lci","feigh","鸬鹚"},
                {"sm","","榫卯"}, {"ry","","蝾螈"}}) {
            String raw = test[0] + test[1];
            e.resetSession("example.chat"); e.setContext("");
            List<Engine.Candidate> quick = e.query(raw,false), ranked = e.rerankCopy(quick);
            Engine.Candidate pick = null;
            for (List<Engine.Candidate> row : java.util.Arrays.asList(quick,ranked)) {
                int index = PredictionTests.text(row).indexOf(test[2]);
                check(index >= 0 && index < (test[1].isEmpty() ? 200 : 54), "missing short word " + raw);
                pick = row.get(index);
                check(pick.consumed == test[0].length(), "short word consumed the following syllable " + raw);
            }
            Engine.SelectResult result = e.selectDeferred(raw,pick,false);
            check(test[1].equals(result.remaining) && test[2].equals(result.commit == null
                    ? e.pendingText() : result.commit), "mixed prefix selection " + raw);
        }
        e.resetSession("example.chat"); e.setContext("");
    }

    private static void alternateBoundaries() throws Exception {
        Engine e = ShurufaIME.engine();
        String raw = "shxinyaoyi";
        normal(); type(raw); settled();
        String label = view.candidates.contains("是 · s") ? "是 · s" : "是 · sh";
        int index = view.candidates.indexOf(label);
        check(index > 0 && view.candidates.contains("是"), "separate s and sh without changing the glyph");
        ime.onCandidate(index); settled();
        String rest = raw.substring(label.endsWith("sh") ? 2 : 1);
        check(e.pendingText().equals("是") && view.composing.replace("'","").endsWith(rest)
                && ime.editor.fixed.isEmpty(), "consume only the indicated letters");
        ime.onKey("DEL"); settled();
        check(e.pendingText().isEmpty() && view.candidates.contains(label), "undo restores both initial lengths");
        finish();
        ime.prefs.putString("mode","t9");
        normal();
        for (char digit : ("9" + Engine.toT9("hao")).toCharArray()) ime.onKey("T" + digit);
        settled(); ime.onTool("expand"); settled();
        int regular = view.groupLabels.indexOf("x"), extra = view.groupLabels.indexOf("x 生僻");
        check(regular > 0 && extra > regular, "direct access to the supplemental initial characters");
        String glyph = view.groups.get(extra).get(0);
        check(!view.groups.get(regular).contains(glyph), "no repeated initial items in the supplemental tab");
        choose("x 生僻", glyph);
        check(e.pendingText().equals(glyph) && view.groupLabels.contains("hao") && ime.editor.fixed.isEmpty(),
                "supplemental T9 initial leaves the next full spelling");
        ime.onKey("DEL"); settled();
        check(e.pendingText().isEmpty() && view.groupLabels.contains("x 生僻"), "undo restores the T9 groups");
        finish();
        ime.prefs.putString("mode","qwerty");
        e.user.clear();
    }

    private static void abbreviatedPairs() throws Exception {
        Engine e = ShurufaIME.engine();
        e.t9 = true;
        for (String[] example : new String[][]{
                {"kh","yzxc","箜篌"}, {"lc","zsby","鸬鹚"}, {"ry","zxyz","蝾螈"}}) {
            e.resetSession("example.chat"); e.setContext("");
            String suffix = Engine.toT9(example[1]), raw = Engine.toT9(example[0]) + suffix;
            List<Engine.Candidate> quick = e.query(raw, false), ranked = e.rerankCopy(quick);
            if (ranked == null) ranked = quick;
            Engine.Candidate pick = null;
            for (List<Engine.Candidate> row : java.util.Arrays.asList(quick, ranked)) {
                List<String> words = PredictionTests.text(row);
                int index = words.indexOf(example[2]);
                check(index >= 0 && index < 200 && index == words.lastIndexOf(example[2]),
                        "unique abbreviated pair " + raw + " " + example[2]);
                pick = row.get(index);
                check(pick.consumed == 2, "two initials must consume exactly two keys");
            }
            check(e.selectDeferred(raw, pick, false).remaining.equals(suffix)
                    && e.pendingText().equals(example[2]), "abbreviated pair leaves its suffix");
            e.undoPendingPick();
            check(e.pendingText().isEmpty(), "abbreviated pair undo");
        }
        e.resetSession("example.chat"); e.setContext("");
        ime.prefs.putString("mode","t9");
        normal();
        for (char digit : Engine.toT9("khyzxc").toCharArray()) ime.onKey("T" + digit);
        settled(); ime.onTool("expand"); settled();
        ime.onTool("more:0:" + at(0,"箜篌")); settled();
        check(e.pendingText().equals("箜篌") && ime.editor.fixed.isEmpty(), "pair tap stays provisional");
        ime.onKey("DEL"); settled();
        check(e.pendingText().isEmpty() && view.groups.get(0).contains("箜篌")
                && ime.editor.fixed.isEmpty(), "pair undo restores the uncommitted digits");
        finish();
        ime.prefs.putString("mode","qwerty");
        e.user.clear();
    }

    private static void rareInitials() throws Exception {
        for (boolean nine : new boolean[]{false,true}) {
            Engine e = new Engine();
            e.load(bytes("发\tfa\t1000\n好\thao\t1000\n"),bytes(""));
            e.loadRare(bytes("fiao\t覅\n"));
            e.t9 = nine;
            String rest = nine ? "426" : "hao";
            String raw = (nine ? "3" : "f") + rest;
            int before = e.entryCount();
            Engine.Candidate pick = null;
            for (Engine.Group tab : e.expand(raw)) if (tab.label.equals("f"))
                for (Engine.Candidate c : tab.items) if (c.text.equals("覅")) pick = c;
            check(pick != null && pick.consumed == 1 && e.entryCount() == before,
                    "rare-only reading available by initial " + raw);
            check(e.selectDeferred(raw + "x",pick,false).remaining.equals(raw + "x")
                    && e.pendingText().isEmpty(), "a stale initial must not consume an edited key");
            check(e.selectDeferred(raw,pick,false).remaining.equals(rest) && e.pendingText().equals("覅"),
                    "only consume the first initial " + raw);
            e.undoPendingPick();
            check(e.pendingText().isEmpty() && e.user.recordCount() == 0, "undo leaves no training data");
            raw = "fiao'" + rest;
            pick = null;
            for (Engine.Group tab : e.expand(raw)) if (tab.label.equals("fiao"))
                for (Engine.Candidate c : tab.items) if (c.text.equals("覅")) pick = c;
            check(pick != null && e.selectDeferred(raw,pick,false).remaining.equals(rest),
                    "complete rare opening and separator " + raw);
            check("覅好".equals(e.selectDeferred(rest,e.query(rest).get(0),false).commit),
                    "commit a rare-only spelling once");
        }
    }

    // No dictionary contains every name. Whatever the prediction, each part of
    // a long input can be picked in turn, on the strip or in a reading tab.
    private static void pieceByPiece() throws Exception {
        Engine e = ShurufaIME.engine();
        String[][] cases = {
                {"wo zuo tian zai lu xiao chi de fan", "我昨天在陆筱吃的饭"},
                {"ta shuo ping zhan te bie hao wan", "他说軿谵特别好玩"},
                {"jin tian wan shang hui jia de shi hou qing bang wo qu chao shi mai yi juan ju yi xi bao xian mo",
                        "今天晚上回家的时候请帮我去超市买一卷聚乙烯保鲜膜"},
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
            check(head>=0 && head<9 && repair>=0 && repair<18,"missing opening repair "+raw+" "+head+"/"+repair);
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

    // Replaying a phrase can change its best nine-key homophone. The learned
    // opening must remain selectable even when the entire phrase is second
    // or has dropped out of the sentence beam.
    private static void learnedCompoundOpening() throws Exception {
        normal();
        Engine e = ShurufaIME.engine();
        boolean review = e.reviewFirst;
        String raw = Engine.toT9("juyixibaoxianmo"), tail = Engine.toT9("baoxianmo");
        try {
            e.user.clear();
            e.resetSession("example.chat");
            e.t9 = true;
            e.setContext("");
            e.reviewFirst = true;
            List<String> reviewed = PredictionTests.text(e.query(raw));
            e.privacy = true;
            List<String> restricted = PredictionTests.text(e.query(raw));
            e.reviewFirst = e.privacy = false;
            long now = System.currentTimeMillis() / 1000;
            for (int count = 1; count <= 12; count++) {
                for (String w : new String[]{"聚", "乙烯", "聚乙烯", "保鲜膜", "聚乙烯保鲜膜"})
                    e.user.learnWord(null, w, "example.chat", now);
                if (count != 5 && count != 12) continue;
                for (boolean rerank : new boolean[]{false, true}) {
                    e.resetSession("example.chat");
                    e.setContext("");
                    List<Engine.Candidate> first = e.query(raw, false);
                    List<String> snapshot = PredictionTests.text(first);
                    List<Engine.Candidate> row = rerank ? e.rerankCopy(first) : first;
                    check(row != null && snapshot.equals(PredictionTests.text(first)), "independent learned cuts");
                    List<String> words = PredictionTests.text(row);
                    int i = words.indexOf("聚乙烯");
                    check(i >= 0 && i < 9 && i == words.lastIndexOf("聚乙烯"),
                            "learned opening stays on the first page " + count + " rerank=" + rerank);
                    Engine.Candidate selected = row.get(i);
                    check(selected.consumed == 6 && e.pinyinOf(selected).equals("ju'yi'xi"),
                            "recovered prefix matches the original digits");
                    check(tail.equals(e.selectDeferred(raw, selected, false).remaining)
                            && e.pendingText().equals("聚乙烯"), "learned prefix leaves the exact suffix");
                    if (!rerank) {
                        e.undoPendingPick();
                        check(e.pendingText().isEmpty(), "undo a multi-entry learned opening");
                    } else {
                        List<Engine.Candidate> next = e.query(tail);
                        int j = PredictionTests.text(next).indexOf("保鲜膜");
                        check(j >= 0 && j < 9 && "聚乙烯保鲜膜".equals(e.select(tail, next.get(j), false).commit),
                                "finish a learned compound once");
                    }
                }
            }
            e.resetSession("example.chat");
            e.setContext("");
            e.reviewFirst = true;
            check(reviewed.equals(PredictionTests.text(e.query(raw))), "review mode ignores unapproved counts");
            e.privacy = true;
            check(restricted.equals(PredictionTests.text(e.query(raw))), "private opening ignores live counts");
        } finally {
            e.cancelPending();
            e.user.clear();
            e.privacy = e.t9 = false;
            e.reviewFirst = review;
            e.setContext("");
        }
    }

    private static void privateDictionaryRerank() throws Exception {
        normal();
        Engine e = ShurufaIME.engine();
        e.user.clear();
        e.privacy = true;
        try {
            for (boolean nine : new boolean[]{false, true}) {
                e.t9 = nine;
                for (String code : new String[]{"ningmengsuanna", "ning'meng'suan'na"}) {
                    String raw = nine ? Engine.toT9(code) : code;
                    e.setContext("");
                    List<Engine.Candidate> quick = e.query(raw, false);
                    List<String> before = PredictionTests.text(quick);
                    List<Engine.Candidate> ranked = e.rerankCopy(quick);
                    check(ranked != null && before.equals(PredictionTests.text(quick)),
                            "private rerank leaves the visible row untouched " + raw);
                    for (List<Engine.Candidate> row : java.util.Arrays.asList(quick, ranked)) {
                        List<String> words = PredictionTests.text(row);
                        int i = words.indexOf("柠檬酸钠");
                        check(i >= 0 && i < 9 && i == words.lastIndexOf("柠檬酸钠")
                                && row.get(i).consumed == raw.length(), "private exact term " + raw);
                    }
                    int pick = PredictionTests.text(ranked).indexOf("柠檬酸钠");
                    check("柠檬酸钠".equals(e.select(raw, ranked.get(pick), false).commit),
                            "private exact term commits once " + raw);
                }
            }
        } finally {
            e.cancelPending();
            e.t9 = false;
            e.privacy = false;
            e.setContext("");
        }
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

    private static TrialTyping.Result trialKeys(TrialTyping trial, String code, boolean nine) throws Exception {
        TrialTyping.Result row=trial.input("MODE:"+(nine ? "t9" : "qwerty"), null, null);
        row=trial.input("RESET", row, null);
        for (char key : (nine ? Engine.toT9(code) : code).toCharArray())
            row=trial.input((nine ? "T" : "") + key, row, null);
        return row;
    }

    private static String trialGroupTap(TrialTyping trial, TrialTyping.Result row, String text, int count) {
        List<Engine.Group> groups=trial.expand(row);
        for (int g=0; g<groups.size(); g++) {
            List<Engine.Candidate> list=groups.get(g).items;
            for (int j=0; j<list.size(); j++) {
                Engine.Candidate c=list.get(j);
                if (c.text.equals(text) && c.consumed==count) return "PICK:"+(g+1)+":"+j;
            }
        }
        throw new AssertionError("missing "+text+" in preview for "+row.keys);
    }

    private static void trialOpenings() throws Exception {
        TrialTyping trial=new TrialTyping(ime, true);
        TrialTyping.Result row=trialKeys(trial,"huafenchi",false);
        check(row.labels.contains("化粪池"), "offline preview includes the exact term");
        row=trialKeys(trial, "shxinyaoyi", false);
        List<String> display=row.displayLabels();
        int i=display.indexOf("是 · s");
        if (i<0) i=display.indexOf("是 · sh");
        check(i>=0 && row.labels.get(i).equals("是"), "trial hint stays out of inserted text");
        String remaining=row.keys.substring(row.words.get(i).consumed);
        row=trial.input("PICK:"+i,row,null);
        check(row.prefix.equals("是") && row.keys.equals(remaining), "trial cut consumes the indicated keys");
        for (boolean nine : new boolean[]{false,true}) {
            StringBuilder longCode=new StringBuilder("fiaoyige");
            for (int word=0; word<13; word++) longCode.append("nihao");
            row=trialKeys(trial,longCode.toString(),nine);
            String raw=nine ? Engine.toT9(longCode.toString()) : longCode.toString();
            check(row.text.isEmpty() && row.keys.equals(raw), "long preview stays editable past key 64");
            check(!row.words.isEmpty(), "long preview keeps the leading cuts");
            for (Engine.Candidate c : row.words)
                check(c.consumed>0 && c.consumed<64, "no guess across the cut");
            String rareTap=trialGroupTap(trial,row,"覅",4);
            row=trial.input(rareTap,row,null);
            check(row.prefix.equals("覅") && row.keys.equals(raw.substring(4)), "preview keeps the full draft tail");
            row=trial.input("DEL",row,null);
            check(row.prefix.isEmpty() && row.keys.equals(raw) && row.text.isEmpty(), "undo across the search window");
            row=trialKeys(trial,"fiaoyige",nine);
            String tap=trialGroupTap(trial,row,"覅",4);
            TrialTyping.Result picked=trial.input(tap,row,null);
            check(picked.prefix.equals("覅") && picked.keys.equals(nine ? Engine.toT9("yige") : "yige"),
                    "trial group pick keeps unchosen keys, nine="+nine);
            check(trial.expand(row).isEmpty() && trial.input(tap,row,null)==picked,
                    "stale expanded page ignored after a pick");
            int one=picked.labels.indexOf("一个");
            check(one>=0, "trial suffix candidates");
            TrialTyping.Result complete=trial.input("PICK:"+one,picked,null);
            check(complete.text.equals("覅一个") && complete.prefix.isEmpty() && complete.keys.isEmpty(),
                    "trial commits once, nine="+nine);
        }
    }

    static void run() throws Exception {
        int before = checks;
        repeatedInitials();
        delayedGroups();
        ambiguousOpening();
        correctionAndCut();
        rarePrefixes();
        rareInitials();
        mixedFallback();
        alternateBoundaries();
        abbreviatedPairs();
        pieceByPiece();
        learnedCompoundOpening();
        privateDictionaryRerank();
        exactTermAndBoundary();
        trialOpenings();
        newPhrase();
        ShurufaIME.engine().user.clear();
        System.out.println("Expanded candidates " + (checks-before) + " assertions");
    }
}
