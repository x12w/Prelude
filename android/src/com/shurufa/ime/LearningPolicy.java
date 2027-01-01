package com.shurufa.ime;

import java.util.Arrays;

/** Stateless computations. The session owns consent, timestamps and undo.
 * Age and half-life use the same unit. Approved rows use milliseconds. */
abstract class LearningPolicy {
    static final long DAY_MILLIS = 86400000L;
    static final String START = "*";

    static final class Evidence {
        final double word, wordTotal, pair, pairTotal, scene, sceneTotal;
        Evidence(double word, double wordTotal, double pair, double pairTotal, double scene, double sceneTotal) {
            this.word = word;
            this.wordTotal = wordTotal;
            this.pair = pair;
            this.pairTotal = pairTotal;
            this.scene = scene;
            this.sceneTotal = sceneTotal;
        }
    }

    // One entry per aggregate, local to one scorer. Key by the numeric
    // arguments to decay, never by a mutable record or by editor text.
    final class Decay {
        private double count, half, value;
        private long age;

        double read(double number, long elapsed, double halfLife) {
            if (elapsed <= 0 || number == 0) return number;
            if (elapsed != age || number != count || halfLife != half) {
                value = decay(number, elapsed, halfLife);
                count = number;
                age = elapsed;
                half = halfLife;
            }
            return value;
        }

        void clear() { age = 0; count = half = value = 0; }
    }

    // Scores for unobserved words recur within a search. Reuse only exact
    // inputs: replacing log(rest * exp(lm)) - lm with log(rest) can change a
    // tie on the first page. Store numbers only, never words or editor text.
    private final class UnseenGains {
        private static final int SLOTS = 512;
        private final long[] keys = new long[SLOTS];
        private final double[] values = new double[SLOTS];
        private final byte[] flags = new byte[SLOTS];
        private Evidence source;
        private double h, wu, wb, ws, limit;

        double get(Evidence p, double lm, double half, double word, double pair, double scene,
                   double cap, boolean digit, boolean tail) {
            // A new evidence object means at least one total changed or the
            // session cleared its scorer. Zero marks an unused slot.
            if (source != p || half != h || word != wu || pair != wb || scene != ws || cap != limit) {
                Arrays.fill(flags, (byte) 0);
                source = p;
                h = half; wu = word; wb = pair; ws = scene; limit = cap;
            }
            long bits = Double.doubleToLongBits(lm);
            int hash = Long.hashCode(bits);
            int slot = (hash ^ (hash >>> 16)) & (SLOTS - 1);
            byte mode = (byte) (1 + (digit ? 1 : 0) + (tail ? 2 : 0));
            if (flags[slot] != mode || keys[slot] != bits) {
                values[slot] = gain(p, lm, half, word, pair, scene, cap, digit, tail);
                keys[slot] = bits;
                flags[slot] = mode;
            }
            return values[slot];
        }
    }

    // One scorer per engine. Allocate the bounded table only after the
    // session has personal evidence and actually requests a missing word.
    final class Scoring {
        final Decay words = new Decay(), pairs = new Decay(), scenes = new Decay();
        private Evidence unseen;
        private UnseenGains cache;

        Evidence sample(double u, double nu, double b, double nb, double s, double ns) {
            if (u != 0 || b != 0 || s != 0) return new Evidence(u, nu, b, nb, s, ns);
            if (unseen == null || nu != unseen.wordTotal || nb != unseen.pairTotal || ns != unseen.sceneTotal)
                unseen = new Evidence(0, nu, 0, nb, 0, ns);
            return unseen;
        }

        double score(Evidence p, double lm, double half, double word, double pair, double scene,
                     double cap, boolean digit, boolean tail) {
            if (p != unseen)
                return gain(p, lm, half, word, pair, scene, cap, digit, tail);
            if (cache == null) cache = new UnseenGains();
            return cache.get(p, lm, half, word, pair, scene, cap, digit, tail);
        }

        void clear() {
            words.clear(); pairs.clear(); scenes.clear();
            unseen = null;
            if (cache != null) cache.source = null;
        }
    }

    interface Samples {
        void phrase(String text, String reading, int count);
        void next(String before, String word, int count);
    }

    final boolean sensitive(String text) {
        return text != null && !text.isEmpty() && blocked(text);
    }

    final boolean eligible(String text) {
        return text != null && text.length() >= 2 && text.length() <= LearningRules.MAX_REVIEW_CHARS
                && allowedPhrase(text);
    }

    abstract boolean blocked(String text);
    abstract boolean allowedPhrase(String text);
    abstract double decay(double count, long age, double half);
    abstract double gain(Evidence p, double lm, double half, double word, double pair, double scene,
                         double cap, boolean digit, boolean tail);
    abstract void examples(String text, String reading, long approvedAt, String previous,
                           long previousAt, long now, Samples out);
}
