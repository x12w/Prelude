package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

final class IncompleteTests {
    private static List<String> snapshot(List<Engine.Candidate> items) {
        List<String> result = new ArrayList<>();
        for (Engine.Candidate c : items) {
            if (!Double.isFinite(c.score)) throw new AssertionError("non-finite score for " + c.text);
            result.add(c.text + "/" + c.consumed + "/" + c.score);
        }
        return result;
    }

    private static void weights(Engine e) throws Exception {
        String data = new String(Files.readAllBytes(Paths.get(System.getProperty("prediction"),
                "incomplete.tsv")), StandardCharsets.US_ASCII);
        check(e.incompleteRanker != null && e.enhanceIncomplete, "bundled incomplete ranker loaded");
        IncompleteRanker hard = IncompleteRanker.read(new ByteArrayInputStream(
                data.getBytes(StandardCharsets.US_ASCII)), true);
        IncompleteRanker.Input input = new IncompleteRanker.Input("nhao", false, false, 4, 1, 0, false, 0);
        IncompleteRanker.Input frequent = new IncompleteRanker.Input("nhao", false, false, 4, 1, 0, false, 1);
        IncompleteRanker.Input blank = new IncompleteRanker.Input("sji", false, true, 4, 0, .1, false, 0);
        double p = e.incompleteRanker.weight(input);
        check(p > 0 && p < e.incompleteRanker.weight(frequent) && p != hard.weight(input), "continuous calibrated weight");
        check(e.incompleteRanker.weight(blank) == 0, "empty ambiguous correction is protected");
        for (String broken : new String[] {"", "PreludeIncomplete2\n", data + "bad\n", data.split("\n")[0],
                data.replaceFirst("rank\\t[^\\t]+", "rank"), data.replaceFirst("rank\\t[^\\t]+", "rank\tNaN"),
                data.replaceFirst("route\\t[^\\t]+", "route\t1e50"), data.replaceFirst("route\\t[^\\t]+", "route\tX")}) {
            try {
                IncompleteRanker.read(new ByteArrayInputStream(broken.getBytes(StandardCharsets.US_ASCII)), false);
                throw new AssertionError("accepted malformed ranker");
            } catch (IOException expected) { check(true, "reject broken weights"); }
        }
    }

    private static void shapes(Engine e) {
        String[] hello = {"ni", "hao"};
        for (String raw : new String[]{"nha", "niha", "n'ha", "ni'ha"}) {
            check(WordPack.initialCount(raw, hello) < 0, "tail isn't habit evidence " + raw);
            check(WordPack.initialCount(raw, hello, true) > 0, "real last prefix " + raw);
        }
        for (String raw : new String[]{"ni'ah", "n'ah", "ni'h'a", "iha", "nha'", "nihaox"})
            check(WordPack.initialCount(raw, hello, true) < 0, "never cross a boundary or skip a letter " + raw);
        for (String raw : new String[]{"nha", "zhgr", "nhao", "nh", "n'h", "sji", "zhonggr", "wshm"}) {
            check(e.mayBeIncomplete(raw), "eligible spelling " + raw);
        }
        // ni ha is also a valid full spelling. A possible tail must not override a complete parse.
        for (String raw : new String[]{"", "s", "shi", "niha", "xian", "xi'an", "shijie", "women", "en", "shenmo"}) {
            check(!e.mayBeIncomplete(raw), "protect full parse or short input " + raw);
        }
    }

    private static void ranking(Engine e) {
        e.setContext("");
        // 改为口语首选时，原来常见的书面候选仍应留在前三。
        for (String[] row : new String[][]{{"sq", "事情", "时期"}, {"xl", "心里", "下来"},
                {"hh", "哈哈", "好好"}, {"jw", "今晚", "较为"}, {"mt", "明天", "每天"}}) {
            List<String> words = PredictionTests.text(e.query(row[0]));
            check(words.get(0).equals(row[1]) && words.subList(0, 3).contains(row[2]), "spoken lead " + row[0]);
        }
        for (String code : new String[]{"xg", "tc", "lq", "n'h", "shj"}) {
            e.enhanceIncomplete = false;
            String top = e.query(code).get(0).text;
            e.enhanceIncomplete = true;
            check(top.equals(e.query(code).get(0).text), "preserve ambiguous empty lead " + code);
        }
        e.setContext("其后逐渐普及于");
        check("其他".equals(e.query("qtia").get(0).text), "transposition wins over speculative tail");
        e.setContext("我想");
        e.enhanceIncomplete = false;
        List<String> ordinary = snapshot(e.query("hj"));
        e.enhanceIncomplete = true;
        List<Engine.Candidate> raw = e.query("hj", false);
        List<String> old = snapshot(raw);
        List<Engine.Candidate> after = e.rerankCopy(raw);
        check("回家".equals(after.get(0).text), "context guides hj");
        check(!ordinary.equals(snapshot(after)), "specialist changes ranking");
        check(old.equals(snapshot(raw)), "delayed ranking never mutates the visible candidates");
        check(snapshot(after).equals(snapshot(e.query("hj"))), "single and deferred passes agree");
        e.enhanceIncomplete = false;
        check(ordinary.equals(snapshot(e.rerankCopy(raw))), "disable between decoding and neural ranking");
        e.enhanceIncomplete = true;

        e.setContext("");
        e.enhanceIncomplete = false;
        List<String> beforeTail = snapshot(e.query("niha"));
        e.enhanceIncomplete = true;
        List<Engine.Candidate> tail = e.query("niha");
        check("你好".equals(tail.get(0).text) && tail.get(0).omitted < 0
                && !tail.get(0).corrected, "valid final syllable can also be unfinished");
        check(!beforeTail.equals(snapshot(tail)), "ambiguous tail uses enhancement");
        e.offerCompletions = false;
        check(!"你好".equals(e.query("niha").get(0).text) || e.query("niha").get(0).corrected,
                "tail respects the completion setting");
        e.offerCompletions = true;
        e.setContext("我想");
        for (String code : new String[]{"nihao", "shi", "xian", "xi'an", "shenmo", "en",
                "zh", "sh", "ch", "zhongguo", "jia", "baifenbi", "dengyu"}) {
            for (boolean t9 : new boolean[]{false, true}) {
                e.t9 = t9;
                String input = t9 ? Engine.toT9(code) : code;
                e.enhanceIncomplete = false;
                List<String> before = snapshot(e.query(input));
                e.enhanceIncomplete = true;
                if (!t9) {
                    check(before.equals(snapshot(e.query(input))), "untouched " + input);
                } else {
                    // One nine-key code may be both full and abbreviated.
                    // Explicit syllable locks remain authoritative, and toggling
                    // while the deferred pass is queued must re-decode in that mode.
                    List<Engine.Candidate> quick=e.query(input,false);
                    check(snapshot(e.rerankCopy(quick)).equals(snapshot(e.query(input))),"T9 two passes "+input);
                    e.enhanceIncomplete=false;
                    check(before.equals(snapshot(e.rerankCopy(quick))), "T9 cannot show stale specialist "+input);
                    e.enhanceIncomplete=true;
                }
            }
        }
        e.t9 = false;
        e.privacy = true;
        e.initialPreference = 1;
        e.enhanceIncomplete = false;
        List<String> hidden = snapshot(e.query("hj"));
        e.enhanceIncomplete = true;
        check(hidden.equals(snapshot(e.query("hj"))), "private field bypasses specialist");
        e.privacy = false;
        e.initialPreference = 0;
        IncompleteRanker saved = e.incompleteRanker;
        e.incompleteRanker = null;
        check(ordinary.equals(snapshot(e.query("hj"))), "missing weights keep existing ranking");
        e.incompleteRanker = saved;
        double alpha = e.alpha;
        e.alpha = 0;
        List<Engine.Candidate> fast = e.query("hj", false);
        check(snapshot(fast).equals(snapshot(e.query("hj"))) && e.rerankCopy(fast) == null,
                "no extra neural pass with smart ranking off");
        e.alpha = alpha;
        e.setContext("");
    }

    private static void editor(Engine e) throws Exception {
        normal();
        ime.editor.fixed = "我想";
        e.setContext("我想");
        type("hj"); settled();
        check(first().equals("回家"), "keyboard uses specialist");
        ime.prefs.putBoolean("incomplete_rank", false); settled();
        check(!e.enhanceIncomplete && !first().equals("回家"), "live disable uses normal model");
        ime.prefs.putBoolean("incomplete_rank", true); settled();
        check(e.enhanceIncomplete && first().equals("回家"), "live re-enable");
        ime.prefs.putBoolean("neural", false); settled();
        check(e.alpha == 0 && e.rerankCopy(e.query("hj", false)) == null, "smart ranking controls both");
        ime.prefs.putBoolean("neural", true); settled();
        check(e.alpha > 0 && first().equals("回家"), "recover with same input");
        finish();
    }

    static void run() throws Exception {
        int old = checks;
        Engine e = ShurufaIME.engine();
        e.user.clear();
        e.t9 = e.privacy = false;
        e.initialPreference = 0;
        weights(e);
        shapes(e);
        ranking(e);
        editor(e);
        System.out.println("Incomplete ranking " + (checks-old) + " assertions");
    }
}
