package com.shurufa.ime;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Per-snapshot word search, independent of the sentence model and UI.
 * Hits belong to a single lookup and can be re-ranked on the display copy. */
abstract class ExactWords {
    static final int KNOWN = 16, SUPPORTED = 32, NOMINAL = 64, TOPIC = 128;

    abstract List<Hit> lookup(String input, boolean nine);
    abstract List<Hit> initials(String input, boolean nine, int first);
    abstract List<Hit> fieldInitials(String input);
    abstract List<Hit> vowelInitials(String code);
    abstract List<Hit> mixed(String input, Map<String, Short> syllableIds);
    abstract List<Hit> pickedTerms(String prefix, String code, boolean nine);
    abstract List<Hit> digitOpenings(String code, int n, int limit);
    abstract List<Hit> shortTerms(String code);
    // The session supplies one immutable exclusion snapshot per lookup.
    // An index can be shared by sessions with different preferences.
    abstract List<Hit> compounds(String code, boolean nine, String[] syllables, String head, Set<String> blocked);
    abstract boolean contextualize(List<Hit> hits, String context, boolean initials, boolean shortDigits);
    // Score only verified replacements in the selected host's own sentence
    // model. Non-finite deltas veto a hidden or already attested fragment.
    interface Scorer {
        double delta(String joined, int start, int end);
    }
    abstract List<Hit> embedded(String word, String code, String[] parts, byte[] edges, Scorer model);
    abstract boolean preferTerm(List<Hit> hits, String head, int keys, boolean nine, boolean aligned,
                               double perChar, boolean assembled, boolean compound, boolean allowSpecialist);
    // Wire order is part of JNI ABI 4. The host alone can reject an
    // unattested conversion or confirm a model-generated expansion.
    enum Mode { LETTERS, RANKED_REPLY, DIGITS, DIGITS_SHORT_HEAD, MIXED, MIXED_INITIAL_HEAD }
    enum Order { KEEP, LEAD, CHECK_DIGITS, CHECK_MIXED }
    enum Reply { NONE, QUANTITY, CHECK_STEM, CHECK_MODIFIER }
    abstract Order initialOrder(List<Hit> hits, String text, int keys, Mode mode, double cost,
                                boolean corrected, boolean onPage);
    abstract Reply shortReply(String text, String other);
    abstract boolean specialist(String word);
    abstract boolean technicalPair(String head, String alternative, boolean embedded);
    abstract boolean fieldContext(String context);

    static boolean colloquial(String text) {
        return !text.isEmpty() && ("我你咱您谁哎哦嗯".indexOf(text.charAt(0)) >= 0
                || "吧吗呢呀啊哦啦么嘛".indexOf(text.charAt(text.length() - 1)) >= 0);
    }

    static boolean conversational(String text) {
        return !text.isEmpty() && ("我你他她它咱谁您嗯".indexOf(text.charAt(0)) >= 0
                || "吧啊呢吗呀哦嘛啦么了".indexOf(text.charAt(text.length() - 1)) >= 0);
    }

    // Restrict this to an actual word stem in the last 32 characters.
    static boolean sharesOpening(String context, String term) {
        if (term.length() < 3) return false;
        for (int i = context.length() - 2, stop = Math.max(0, context.length() - 32); i >= stop; --i)
            if (context.charAt(i) == term.charAt(0) && context.charAt(i + 1) == term.charAt(1)) return true;
        return false;
    }

    static int initialBase(int weight, boolean supported, boolean nominal, boolean topic, boolean knownThree) {
        return Math.min(80, weight) + (supported ? 12 : 0) + (nominal ? 7 : 0) + (topic ? 9 : 0)
                + (knownThree ? 4 : 0);
    }

    static int initialPriority(int base, int references, int familiar, int traffic) {
        return base + (references == 0 ? 0 : (14 + 9 * references) * (4 - traffic) / 4)
                + (familiar == 0 ? 0 : 11 + 7 * familiar);
    }

    static final class Hit {
        final String text, reading;
        final int weight, references, familiar, traffic, omitted;
        // Nonzero only for a verified PXT record, never for a join.
        final int record;
        private final int scores;
        // Scoring hint for a generated compound. Outside the packed PXT2 flags.
        private static final int TECHNICAL_PAIR = 1 << 14;
        final boolean known, supported, nominal, topic, joined, technical;
        // Lookups materialize fresh hits. This hint belongs to this query only.
        int contextFit;

        Hit(String text, String reading, int weight, int tag) {
            this(text, reading, weight, tag, 0);
        }

        Hit(String text, String reading, int weight, int tag, int omitted) {
            this(text, reading, weight, tag, omitted, 0, 0);
        }

        Hit(String text, String reading, int weight, int tag, int omitted, int record, int scores) {
            this.record = record;
            this.scores = scores;
            this.omitted = omitted;
            this.text = text;
            this.reading = reading;
            this.weight = weight;
            references = (tag >>> 8) & 3;
            familiar = (tag >>> 10) & 3;
            traffic = (tag >>> 12) & 3;
            known = (tag & KNOWN) != 0;
            supported = (tag & SUPPORTED) != 0;
            nominal = (tag & NOMINAL) != 0;
            topic = (tag & TOPIC) != 0;
            joined = reading.indexOf('/') >= 0;
            technical = (tag & TECHNICAL_PAIR) != 0;
        }

        static Hit inSentence(String text, String reading, int score, boolean confirmed, boolean topical, boolean technical) {
            return new Hit(text, reading, score, (confirmed ? SUPPORTED : 0) | (topical ? TOPIC : 0)
                    | (technical ? TECHNICAL_PAIR : 0));
        }

        // As in the native engine, 8 units represent one doubling of
        // frequency. Prefer longer terms that are hard to enter in pieces.
        int prefixScore(int margin, String head) {
            int units = text.length() + (topic ? 1 : 0) + (known ? 0 : 1) - (head.startsWith(text) ? 1 : 0);
            return weight + 8 * units + Math.min(margin, 12);
        }

        int baseScore() {
            if (record != 0) return scores & 255;
            return initialBase(weight, supported, nominal, topic, known && text.length() == 3);
        }

        int termScore() {
            return record == 0 ? initialPriority(baseScore(), references, 0, 0) : (scores >>> 8) & 255;
        }

        int initialScore() {
            return record == 0 ? initialPriority(baseScore(), references, familiar, traffic) : scores >>> 16;
        }

        int prior() {
            return Math.min(weight, 84) / 3 + (supported ? 8 : 0) + (nominal ? 5 : 0) + (topic ? 13 : 0);
        }

        boolean aligned(String[] syllables, int from, int end) {
            if (text.length() != end - from) return false;
            int pos = 0;
            for (int i = from; i < end; i++) {
                pos += syllables[i].length();
                if (i + 1 == end) return pos == reading.length();
                if (pos >= reading.length() || reading.charAt(pos++) != ' ') return false;
            }
            return false;
        }
    }
}
