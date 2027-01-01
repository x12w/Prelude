package com.shurufa.ime;

import java.util.regex.Pattern;

/** SDK-only implementation of the same filter, evidence and training contract. */
final class JavaLearning extends LearningPolicy {
    private static final class Filters {
        static final Pattern HAN = Pattern.compile("[一-鿿]{2," + LearningRules.MAX_REVIEW_CHARS + "}");
        static final Pattern BLOCK = Pattern.compile(LearningRules.EXCLUSIONS
                + "|[" + LearningRules.NUMERALS + "]{3,}|(.)\\1\\1", Pattern.DOTALL);
    }

    @Override boolean blocked(String text) {
        return Filters.BLOCK.matcher(text).find();
    }

    @Override boolean allowedPhrase(String text) {
        return Filters.HAN.matcher(text).matches() && !blocked(text);
    }

    @Override double decay(double count, long age, double half) {
        return count * Math.pow(0.5, age / half);
    }

    @Override double gain(Evidence p, double lm, double half, double word, double pair, double scene,
                          double cap, boolean digit, boolean tail) {
        double a = word * p.wordTotal / (p.wordTotal + half);
        double b = pair * p.pairTotal / (p.pairTotal + half);
        double c = scene * p.sceneTotal / (p.sceneTotal + half);
        double mixed = a * p.word + b * p.pair + c * p.scene;
        double gain = Math.log((1 - a - b - c) * Math.exp(lm) + mixed) - lm;
        double used = p.word * p.wordTotal;
        if (digit && !tail && p.pair == 0) used -= .7 * Math.min(1., used);
        gain = Math.min(gain, cap * used);
        return tail && gain > 0 && p.pair == 0 ? Math.min(.32, .12 * gain) : gain;
    }

    private int units(long now, long approvedAt) {
        if (approvedAt <= 0 || now <= 0) return 0;
        double days = Math.max(0L, now - approvedAt) / (double) DAY_MILLIS;
        return (int)Math.round(64 * Math.pow(.5, days / LearningRules.HALF_LIFE_DAYS));
    }

    @Override void examples(String text, String reading, long approvedAt, String previous,
                            long previousAt, long now, Samples out) {
        int n = units(now, approvedAt);
        if (n == 0 || !eligible(text)) return;
        if (!SpellingMatcher.validReading(text, reading.replace('/', ' '))) reading = "";
        if (!reading.isEmpty() && text.length() <= 8) out.phrase(text, reading, n);
        int count = Math.min(n, units(now, previousAt));
        if (count > 0 && eligible(previous)) {
            int end = reading.isEmpty() ? Math.min(text.length(), 4) : reading.split("/")[0].split(" ").length;
            if (end <= 8) {
                String target = text.substring(0, end);
                for (int length = 1; length <= Math.min(5, previous.length()); ++length)
                    out.next(previous.substring(previous.length() - length), target, count);
            }
        }
        int start = 0;
        // Unknown pronunciations can contribute to continuations, never to pinyin lookup.
        String[] chunks = reading.isEmpty() ? new String[0] : reading.split("/");
        for (String chunk : chunks) {
            int end = start + chunk.split(" ").length;
            if (end > text.length()) break;
            // A word selected inside a longer sentence is weaker evidence than an
            // explicit standalone choice. Never invent cross-boundary pinyin.
            if (end - start >= 2 && end - start <= 8 && end - start < text.length() && n >= 8)
                out.phrase(text.substring(start, end), chunk, n / 8);
            if (start == 0 && end <= 4) out.next(START, text.substring(0, end), n);
            for (int i = Math.max(1, Math.max(start, end - 8)); i < end; i++) {
                for (int size = 1; size <= Math.min(5, i); size++)
                    out.next(text.substring(i - size, i), text.substring(i, end), n);
            }
            start = end;
        }
        if (chunks.length == 0) {
            for (int i = 1; i < text.length(); i++) {
                out.next(text.substring(Math.max(0, i - 5), i), text.substring(i, Math.min(i + 2, text.length())), n);
            }
        }
    }
}
