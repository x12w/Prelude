package com.shurufa.ime;

import java.util.*;

/** Regression checks for the change from an empty composing line to real keys. */
public final class ContextContinuationTest {
    private static int checks;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private static WordPack.Term term(String text, String py, int weight) {
        check(WordPack.validReading(text, py), "invalid test reading " + text);
        return new WordPack.Term(text, py, weight);
    }

    private static WordPack pack(WordPack.Term... terms) {
        return new WordPack(1, "test", Arrays.asList(terms));
    }

    private static void match() {
        WordPack.Term t = term("雾谷星槎", "wu gu xing cha", 75);
        for (String code : Arrays.asList("x", "xi", "xin", "xing", "xingc", "xingch", "xingcha",
                                         "xc", "xch", "xcha")) {
            check(t.continues(2, code, false), "prefix " + code);
            check(t.continues(2, Engine.toT9(code), true), "numeric prefix " + code);
        }
        for (String code : Arrays.asList("", "gu", "xic", "xinga", "xingchaa", "xingz"))
            check(!t.continues(2, code, false), "unrelated keys " + code);
        check(!t.continues(0, "w", false) && !t.continues(4, "c", false), "invalid cuts");
        check(WordPack.initialCount("xin", new String[]{"xing", "cha"}, true, false) < 0,
                "ordinary paths still need every syllable");
        check(WordPack.initialCount("xc", new String[]{"xing", "cha"}) == 2, "normal initials");
        check(term("双向暗恋", "shuang xiang an lian", 72).continues(2, "al", false),
                "abbreviated vowel");
        WordPack.Term alias = term("战术略图", "zhan shu lve tu", 76);
        for (String key : Arrays.asList("lu", "lv", "lue", "lve", "luet"))
            check(alias.continues(2, key, false), "umlaut " + key);
        check(!alias.continues(2, "lvety", false), "unrelated vowel");

        WordPack terms = pack(t, term("雾谷星桥", "wu gu xing qiao", 60),
                term("雾谷小径", "wu gu xiao jing", 30));
        PredictionModel.Endings hits = PredictionModel.continuations(WordPack.EMPTY, terms, "去雾谷", "x", false);
        check(hits != null && hits.best[0].word.equals("星槎") && hits.best[1].word.equals("星桥"),
                "bounded alternatives");
        check(hits.best[0].reading.equals("xing cha"), "strip the committed reading");
        check(hits.best[2] == null, "crowded long context");
        PredictionModel.Endings shortPrefix = PredictionModel.continuations(WordPack.EMPTY, terms, "雾谷", "x", false);
        check(shortPrefix.best[2].word.equals("小径"), "shared initial at third rank");
        PredictionModel.Endings tied = new PredictionModel.Endings("x", false);
        for (WordPack.Term item : terms.terms) tied.offer(item, 2, .05);
        tied.offer(term("雾谷星河", "wu gu xing he", 70), 2, .05);
        tied.offer(terms.terms.get(1), 2, .09);
        tied.offer(t, 2, .01);
        check(tied.best[0].word.equals("星桥") && tied.best[1].word.equals("星槎")
                && tied.best[2].word.equals("小径"), "stable ties and distinct suffixes");
        Map<String, Double> hints = new HashMap<>();
        PredictionModel.addEndings(terms, "去雾谷", hints, true);
        check(hints.get("星槎") == hits.best[0].weight, "same dictionary evidence on both sides");
        hits = PredictionModel.continuations(WordPack.EMPTY, terms, "雾谷", "xq", false);
        check(hits != null && hits.best[0].word.equals("星桥") && hits.best[1] == null, "refined typing");
        WordPack publicTerms = pack(term("谷星槎", "gu xing cha", 80)).markOfficial();
        check(PredictionModel.continuations(WordPack.EMPTY, publicTerms, "峡谷", "x", false) == null,
                "one-character public overlap");
        WordPack shortTerm = pack(term("书荒", "shu huang", 61));
        check(PredictionModel.continuations(WordPack.EMPTY, shortTerm, "书", "h", false) != null,
                "a one-character anchor can be the entire context");
        check(PredictionModel.continuations(WordPack.EMPTY, shortTerm, "图书", "h", false) == null,
                "do not promote a single character from the end of an unrelated word");
    }

    private static Engine.Candidate find(List<Engine.Candidate> row, String text, int length) {
        Engine.Candidate found = null;
        for (int i = 0; i < Math.min(row.size(), 12); i++) {
            Engine.Candidate c = row.get(i);
            if (c.consumed != length || !text.equals(c.text)) continue;
            check(found == null, "duplicate " + text);
            found = c;
        }
        return found;
    }

    private static List<Engine.Candidate> ranked(Engine e, String code) {
        List<Engine.Candidate> first = e.query(code, false);
        check(!first.isEmpty() && !first.get(0).completion, "unsafe first frame " + code);
        List<Engine.Candidate> next = e.rerankCopy(first);
        if (next == null) return first;
        check(!next.isEmpty() && !next.get(0).completion, "unsafe rerank " + code);
        return next;
    }

    private static Engine.Candidate offer(Engine e, String code, String target) {
        List<Engine.Candidate> first = e.query(code, false);
        Engine.Candidate hit = find(first, target, code.length());
        check(hit != null && hit.completion && !hit.prediction && first.indexOf(hit) >= 2,
                "missing tap on first frame " + code);
        List<Engine.Candidate> snapshot = new ArrayList<>(first);
        List<Engine.Candidate> row = e.rerankCopy(first);
        check(snapshot.equals(first), "mutated first frame");
        if (row == null) row = first;
        hit = find(row, target, code.length());
        check(hit != null && hit.completion && !hit.prediction && row.indexOf(hit) >= 2 && e.current(hit),
                "missing tap on second frame " + code);
        return hit;
    }

    private static void replay(Engine e) {
        for (boolean nine : new boolean[]{false, true}) {
            e.t9 = nine;
            String code = nine ? Engine.toT9("x") : "x";
            e.setContext("");
            e.setContext("去雾谷");
            Engine.Candidate cold = offer(e, code, "星槎");
            check("xing'cha".equals(e.pinyinOf(cold)), "reading from the source term");
            check(find(e.predictNext(12), "星槎", 0) != null, "offered at zero keys");
            Engine.Candidate warm = offer(e, code, "星槎");
            String different = nine ? "2" : "b";
            check(e.selectDeferred(different, warm, false).commit == null, "stale same-length keys");
            Engine.SelectResult sel = e.selectDeferred(code, warm, false);
            check("星槎".equals(sel.commit) && sel.remaining.isEmpty(), "only commit the missing suffix");
            e.setContext("去雾谷");
            for (String py : new String[]{"x", "xi", "xin", "xing", "xingc", "xingch", "xingcha",
                                         "xc", "xch", "xcha"}) {
                String keys = nine ? Engine.toT9(py) : py;
                Engine.Candidate c = find(ranked(e, keys), "星槎", keys.length());
                check(c != null && !c.prediction && "xing'cha".equals(e.pinyinOf(c)), "lost at " + keys);
            }
            check(find(ranked(e, different), "星槎", 1) == null, "key mismatch");
            String separated = code + (nine ? "1" : "'");
            check(find(ranked(e, separated), "星槎", separated.length()) == null, "locked boundary");
            e.setContext("去雾谷。");
            check(find(ranked(e, code), "星槎", 1) == null, "sentence boundary");
            e.setContext("别处");
            check(find(ranked(e, code), "星槎", 1) == null, "unrelated context");
        }
        e.t9 = false;
        e.setContext("自主");
        Engine.Candidate complete = find(ranked(e, "wansa"), "完赛", 5);
        check(complete != null, "a shorter cut suppressed the complete spelling");
        Engine.SelectResult selected = e.selectDeferred("wansa", complete, false);
        check("完赛".equals(selected.commit) && selected.remaining.isEmpty(), "leftover letter");
        e.setContext("书山");
        Engine.Candidate poly = offer(e, "c", "重云");
        check("chong'yun".equals(e.pinyinOf(poly)), "polyphonic character");
        check(find(ranked(e, "z"), "重云", 1) == null, "wrong onset");
        e.setContext("去雾谷");
        List<Engine.Candidate> src = e.query("x", false);
        List<Engine.Candidate> filtered = new ArrayList<>();
        for (Engine.Candidate c : src) if (!c.completion) filtered.add(c);
        List<Engine.Candidate> out = e.rerankCopy(filtered);
        check(out == null || find(out, "星槎", 1) == null, "filtered completion reappeared");
        e.setContext("换了话题");
        check(e.rerankCopy(src) == null, "stale context during rerank");
    }

    private static void sharedKey(Engine e) {
        e.install(pack(term("雾谷星槎", "wu gu xing cha", 75), term("雾谷星桥", "wu gu xing qiao", 69),
                term("雾谷星河", "wu gu xing he", 65), term("雾谷星海", "wu gu xing hai", 60)));
        e.setContext("雾谷");
        for (boolean nine : new boolean[]{false, true}) {
            e.t9 = nine;
            String key = nine ? "9" : "x";
            Engine.Candidate c = offer(e, key, "星河");
            check("星河".equals(e.selectDeferred(key, c, false).commit), "third continuation tap");
            e.setContext("雾谷");
            List<Engine.Candidate> row = ranked(e, key);
            check(find(row, "星海", 1) == null, "too many alternatives");
        }
        e.t9 = false;
        e.install(pack(term("雾谷星槎", "wu gu xing cha", 75), term("雾谷星桥", "wu gu xing qiao", 69),
                term("雾谷星河", "wu gu xing he", 8)));
        check(find(ranked(e, "x"), "星河", 1) == null, "weak third alternative");
    }

    private static void switches(Engine e, WordPack terms) {
        e.t9 = false;
        e.setContext("雾谷");
        for (int i = 0; i < 7; i++) {
            Engine.Candidate old = offer(e, "x", "星槎");
            switch (i) {
                case 0: e.offerNext = false; break;
                case 1: e.offerCompletions = false; break;
                case 2: e.enhanceIncomplete = false; break;
                case 3: e.preferChat = false; break;
                case 4: e.privacy = true; break;
                case 5: e.install(WordPack.EMPTY); break;
                case 6: e.t9 = true; break;
            }
            check(!e.current(old) && e.selectDeferred("x", old, false).commit == null, "stale tap " + i);
            if (!e.t9) check(find(ranked(e, "x"), "星槎", 1) == null, "disabled context " + i);
            e.offerNext = e.offerCompletions = e.enhanceIncomplete = e.preferChat = true;
            e.privacy = e.t9 = false;
            e.install(terms);
            e.setContext("雾谷");
        }
        Set<String> saved = WordPack.suppressedWords;
        try {
            for (String blocked : new String[]{"雾谷星槎", "星槎"}) {
                WordPack.suppressedWords = Collections.singleton(blocked);
                check(find(ranked(e, "x"), "星槎", 1) == null, "suppressed " + blocked);
            }
        } finally { WordPack.suppressedWords = saved; }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("DATA PREDICTION");
        match();
        Engine e = PredictionEval.load(new String[]{args[0], "-", args[1]});
        try {
            WordPack terms = pack(term("雾谷星槎", "wu gu xing cha", 74),
                    term("自主完赛", "zi zhu wan sai", 61), term("书山重云", "shu shan chong yun", 73));
            e.install(terms);
            replay(e);
            switches(e, terms);
            sharedKey(e);
            e.install(WordPack.EMPTY);
            e.setContext("随机");
            Engine.Candidate play = offer(e, "b", "播放");
            check(e.selectDeferred("x", play, false).commit == null, "changed keys after short context");
            check(find(ranked(e, "bo"), "播放", 2) != null, "short context at second key");
            e.setContext("我想");
            for (String code : Arrays.asList("zh", "ch", "sh", "shi", "nihao")) {
                List<Engine.Candidate> on = e.query(code);
                e.enhanceIncomplete = false;
                List<Engine.Candidate> off = e.query(code);
                e.enhanceIncomplete = true;
                check(on.size() == off.size(), "incomplete switch changed " + code);
                for (int i = 0; i < Math.min(12, on.size()); i++)
                    check(on.get(i).text.equals(off.get(i).text) && on.get(i).consumed == off.get(i).consumed,
                            "incomplete switch moved " + code);
            }
            check(e.user.wordCount() == 0 && e.user.recordCount() == 0, "unexpected learning");
            check(e.neural != null && e.neural.lastError == null, "neural model unavailable");
        } finally {
            e.loadDaily(null);
            if (e.neural != null) e.neural.close();
        }
        System.out.println("PASS " + checks + " continuation checks");
    }
}
