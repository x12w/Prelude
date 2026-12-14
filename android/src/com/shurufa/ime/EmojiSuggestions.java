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
        for (String e : Emoji.forWord(text)) add(e, score);
    }

    // 一个字只在主词或明确的量词之后兜底，避免把任意句尾的“好”“我”映成表情。
    void suffix(String text, double score) {
        for (int n = Math.min(6, text.length()); n >= 2; n--) {
            word(text.substring(text.length() - n), score);
            if (!hits.isEmpty()) return;
        }
        int len = text.length();
        if (len > 1 && "只杯朵条颗匹束辆块碗瓶棵".indexOf(text.charAt(len - 2)) >= 0)
            add(Emoji.homophone(text.substring(len - 1)), score);
    }

    void simple(String text) { word(text, 0); }

    void typed(List<Engine.Candidate> words, String code, boolean single) {
        if (words.isEmpty() || code.isEmpty()) return;
        double lead = words.get(0).score;
        for (int k = 0; k < Math.min(2, words.size()); k++) {
            Engine.Candidate c = words.get(k);
            if (c.consumed == code.length() && !c.isSymbol() && !c.completion && !c.prediction)
                word(c.text, Math.min(lead - .45 * k, c.score));
        }
        // 精确的多音节关键词即使未进入首屏文字候选，也有机会出现。九键仅接收唯一的整词读音。
        for (String w : Emoji.keywords(code)) word(w, lead - .85);
        if (hits.isEmpty() && words.get(0).consumed == code.length() && !words.get(0).completion)
            suffix(words.get(0).text, lead - 1);
        if (single) {
            for (int k = 2; k < Math.min(24, words.size()); k++) {
                Engine.Candidate c = words.get(k);
                if (c.consumed != code.length() || c.text.length() != 1 || c.prediction
                        || c.corrected || c.completion || c.isSymbol()) continue;
                add(Emoji.homophone(c.text), lead - 1.25 - .10 * k);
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
        for (Hit h : sorted) h.boost = 0;
        for (int i = 0; i < Math.min(32, recent.size()); i++) {
            Hit hit = hits.get(Emoji.key(recent.get(i)));
            if (hit != null && hit.boost == 0) hit.boost = 1.2 * (1 - i / 32.0);
        }
        Collections.sort(sorted, new Comparator<Hit>() {
            public int compare(Hit a, Hit b) { return Double.compare(b.score + b.boost, a.score + a.boost); }
        });
        for (Hit h : sorted) {
            out.all.add(h.glyph);
            if (out.all.size() >= MAX_EXPANDED) break;
        }
        int p = Math.max(afterLiteral, Math.min(textCount, firstPosition));
        for (int i = 0; i < Math.min(MAX_INLINE, out.all.size()) && p <= textCount + i; i++, p += GAP) {
            out.inline.add(out.all.get(i));
            out.positions[i] = p;
        }
        return out;
    }

    boolean empty() { return hits.isEmpty(); }

    double strongest() {
        double best = Double.NEGATIVE_INFINITY;
        for (Hit h : hits.values()) best = Math.max(best, h.score);
        return best;
    }
}
