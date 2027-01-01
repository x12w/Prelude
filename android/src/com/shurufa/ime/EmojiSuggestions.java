package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

/** 搜索范围与横栏名额分开。归一化去重后才按相关性和最近使用排序。 */
final class EmojiSuggestions {
    private static final int MAX_INLINE = 2, GAP = 4, MAX_EXPANDED = 48;
    private final LinkedHashMap<String, Hit> hits = new LinkedHashMap<>();
    private int afterLiteral;

    // 字面符号仍由引擎负责上屏。相同字形（含变体选择符）只留一次，近似表情也与它分开。
    void reserveSymbol(String glyph, int position) {
        hits.remove(Emoji.key(glyph));
        afterLiteral = Math.max(afterLiteral, position + GAP);
    }

    private static final class Hit {
        final String glyph;
        double score, boost;
        Hit(String glyph, double score) { this.glyph = glyph; this.score = score; }
    }

    private void add(String glyph, double weight) {
        if (glyph == null || glyph.isEmpty()) return;
        String key = Emoji.key(glyph);
        Hit old = hits.get(key);
        if (old != null) { old.score = Math.max(old.score, weight); return; }
        if (!Emoji.canShow(glyph)) {
            if (key.equals(glyph) || !Emoji.canShow(key)) return;
            glyph = key;
        }
        hits.put(key, new Hit(glyph, weight));
    }

    private void word(String text, double score) {
        // A primary synonym outranks more distant CLDR associations by default.
        // A recent explicit selection can still bring a secondary variant forward.
        int order = 0;
        for (String e : Emoji.forWord(text)) add(e, score - Math.min(.92, .23 * order++));
    }

    // 一个字只在主词或明确的量词之后兜底，避免把任意句尾的“好”“我”映成表情。
    void suffix(String text, double score) {
        for (int n = Math.min(6, text.length()); n >= 2; n--) {
            word(text.substring(text.length() - n), score);
            if (!hits.isEmpty()) return;
        }
        int len = text.length();
        if (len == 0) return;
        String last = text.substring(len - 1);
        boolean counted = len > 1 && "只杯朵条颗匹束辆块碗瓶棵头".indexOf(text.charAt(len - 2)) >= 0;
        if (Emoji.animalName(last) && (len == 1 || counted || "，。！？、；\n ".indexOf(text.charAt(len - 2)) >= 0))
            word(last, score);
        else if (counted) add(Emoji.homophone(last), score);
    }

    void simple(String text) { word(text, 0); }

    void english(String typed) {
        int n=0;
        for (String glyph:Emoji.forEnglish(typed)) add(glyph,-Math.min(2.4,.26*n++));
    }

    void typed(List<Engine.Candidate> words, String code, boolean single) {
        if (code.isEmpty()) return;
        int length=code.length();
        code=code.replace("'","");
        if (code.isEmpty()) return;
        double lead = words.isEmpty() ? 0 : words.get(0).score;
        for (int k = 0; k < Math.min(2, words.size()); k++) {
            Engine.Candidate c = words.get(k);
            if (c.consumed == length && !c.isSymbol() && !c.completion && !c.prediction)
                word(c.text, Math.min(lead - .45 * k, c.score));
        }
        // An exact noun can be far down the same-sound character list ("住", "主", "猪").
        // Only look up the small curated set and keep related variants together in the pool.
        String noun = Emoji.animalKeyword(code);
        if (noun != null && !noun.isEmpty() && (single || Character.isDigit(code.charAt(0))))
            word(noun, lead - .55);
        // 同一读音的不同含义先于同一动物的第二种画法。个人近期点选仍能改变顺序。
        if (code.equals("zhu") || code.equals("948")) word("祝",lead-.66);
        List<String> named=Emoji.named(code);
        if (!Character.isDigit(code.charAt(0)) || named.size()==1) {
            int n=0;
            for (String glyph : named) add(glyph,lead-.81-.18*Math.min(6,n++));
        }
        // 精确的多音节关键词即使未进入首屏文字候选，也有机会出现。九键仅接收唯一的整词读音。
        int alternative = 0;
        for (String w : Emoji.keywords(code)) word(w, lead - .85 - Math.min(1, .25 * alternative++));
        if (!words.isEmpty() && hits.isEmpty() && words.get(0).consumed == length && !words.get(0).completion)
            suffix(words.get(0).text, lead - 1);
        if (single) {
            for (int k = 2; k < Math.min(24, words.size()); k++) {
                Engine.Candidate c = words.get(k);
                if (c.consumed != length || c.text.length() != 1 || c.prediction
                        || c.corrected || c.completion || c.isSymbol()) continue;
                double score = lead - 1.25 - .10 * k;
                if (Emoji.animalName(c.text)) word(c.text, score);
                else add(Emoji.homophone(c.text), score);
            }
        }
    }

    static final class Ranked {
        final List<String> all = new ArrayList<>();
        final List<String> inline = new ArrayList<>();
        final int[] positions = new int[MAX_INLINE];
    }

    Ranked rank(List<String> recent, int textCount, int firstPosition) {
        Ranked out = new Ranked();
        List<Hit> sorted = new ArrayList<>(hits.values());
        weighRecent(recent);
        Collections.sort(sorted, new Comparator<Hit>() {
            public int compare(Hit a, Hit b) { return Double.compare(b.score + b.boost, a.score + a.boost); }
        });
        for (Hit h : sorted) {
            out.all.add(h.glyph);
            if (out.all.size() >= MAX_EXPANDED) break;
        }
        int p = Math.max(afterLiteral, Math.min(textCount, firstPosition));
        for (int i = 0; i < Math.min(MAX_INLINE, out.all.size()); i++) {
            // Never promote a weak homophone just because there is a second slot.
            if (i > 0) {
                Hit lead = sorted.get(0), next = sorted.get(i);
                double behind = lead.score + lead.boost - next.score - next.boost;
                if (behind > 2.5) break;
                p += GAP + (behind > 1.2 ? 2 : 0);
            }
            if (p > textCount + i) break;
            out.inline.add(out.all.get(i));
            out.positions[i] = p;
        }
        return out;
    }

    List<String> insert(CandidateRow row, List<String> recent, int firstPosition) {
        if (empty()) return Collections.emptyList();
        Ranked matches = rank(recent, row.size(), firstPosition);
        for (int i = 0; i < matches.inline.size(); i++)
            row.insert(matches.positions[i], CandidateRow.Kind.EMOJI, matches.inline.get(i));
        return matches.all;
    }

    boolean empty() { return hits.isEmpty(); }

    private void weighRecent(List<String> recent) {
        for (Hit h : hits.values()) h.boost = 0;
        for (int i = 0; i < Math.min(32, recent.size()); i++) {
            Hit hit = hits.get(Emoji.key(recent.get(i)));
            if (hit != null && hit.boost == 0) hit.boost = 1.4 / (1 + 3 * i);
        }
    }

    double strongest(List<String> recent) {
        weighRecent(recent);
        double best = Double.NEGATIVE_INFINITY;
        for (Hit h : hits.values()) best = Math.max(best, h.score + h.boost);
        return best;
    }
}
