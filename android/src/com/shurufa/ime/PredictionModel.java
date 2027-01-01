package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Small context model. Keys are suffixes of the text, not app IDs or editor contents.
 * A reviewed model is rebuilt from a bounded snapshot, never merged back into its input. */
final class PredictionModel {
    static final PredictionModel EMPTY = new PredictionModel();
    static final String START = LearningPolicy.START;
    // The common case is a single continuation. A hash table per suffix costs
    // more memory than the counts. General buckets contain at most 24 distinct words.
    static final class Bucket {
        String[] words = new String[1];
        int[] counts = new int[1];
        int size, total;
        void add(String word, int weight) {
            total += weight;
            for (int i=0; i<size; ++i) if (words[i].equals(word)) {
                counts[i] += weight;
                return;
            }
            if (size == words.length) {
                words = java.util.Arrays.copyOf(words, size * 2);
                counts = java.util.Arrays.copyOf(counts, size * 2);
            }
            words[size] = word;
            counts[size++] = weight;
        }

        int count(String word) {
            for (int i=0; i<size; ++i) if (words[i].equals(word)) return counts[i];
            return 0;
        }
    }

    private final Map<String, Bucket> links = new HashMap<>();
    WordPack terms = WordPack.EMPTY;

    private void add(String prefix, String word, int n) {
        if (word.isEmpty() || word.length() > 8 || n <= 0) return;
        Bucket b = links.get(prefix);
        if (b == null) { b = new Bucket(); links.put(prefix, b); }
        b.add(word, n);
    }

    /** Binned transitions of public dictionary entries. No source sentences. */
    static PredictionModel readLinks(InputStream in, List<String> lex, int base) throws IOException {
        PredictionModel model = new PredictionModel();
        BufferedReader lines = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        try {
            String header = lines.readLine();
            String[] head = header == null ? new String[0] : header.split("\t", -1);
            if (head.length != 3 || !"PreludeLinks1".equals(head[0]) || Integer.parseInt(head[1]) != base)
                throw new IOException("聊天联想与词典不匹配");
            int n = Integer.parseInt(head[2]);
            if (n < 1 || n > 64000 || base > lex.size()) throw new IOException("聊天联想条数异常");
            int previous = -1;
            for (int i=0; i<n; i++) {
                String line = lines.readLine();
                if (line == null || line.length() > 64) throw new IOException("聊天联想记录异常");
                String[] p = line.split("\t", -1);
                if (p.length != 5) throw new IOException("聊天联想字段数异常");
                int from = Integer.parseInt(p[0]), to = Integer.parseInt(p[2]), level = Integer.parseInt(p[4]);
                if (from < previous || from >= base || to < 0 || to >= base || level < 6 || level > 21
                        || (from < 0 ? 0 : lex.get(from).hashCode()) != Integer.parseInt(p[1])
                        || lex.get(to).hashCode() != Integer.parseInt(p[3]))
                    throw new IOException("聊天联想校验失败");
                String key = from < 0 ? START : lex.get(from), word = lex.get(to);
                Bucket b = model.links.get(key);
                if (b != null && (b.count(word) > 0 || b.size >= (from < 0 ? 64 : 20)))
                    throw new IOException("聊天联想重复或超限");
                model.add(key, word, 1 << (level-1));
                previous = from;
            }
            if (lines.readLine() != null) throw new IOException("聊天联想有多余记录");
            return model;
        } catch (NumberFormatException ex) { throw new IOException("聊天联想格式错误", ex); }
    }

    void dialogue(String context, Map<String, Double> scores) {
        boolean start = atStart(context);
        String text = context.trim();
        for (int n = start ? 0 : Math.min(4, text.length()); n >= (start ? 0 : 1); --n) {
            Bucket b = links.get(start ? START : text.substring(text.length()-n));
            if (b != null) {
                double scale = n == 1 ? .054 : .14;
                for (int i=0; i<b.size; i++) {
                    // The start bucket is ordered by distinct-dialogue support.
                    // Compress the two leading pronouns so that other common
                    // openings can compete with the built-in greetings.
                    double p = start
                            ? Math.min(.11, Math.sqrt((double)b.counts[i] / b.total
                                    / (3 + .5 * Math.max(0,i-2))))
                            : scale * b.counts[i] / (b.total + 560);
                    boost(scores, b.words[i], p);
                }
                break;
            }
        }
    }

    static PredictionModel read(InputStream in, InputStream words) throws IOException {
        PredictionModel m = new PredictionModel();
        BufferedReader lines = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        Map<String, String> dictionary = new HashMap<>();
        String line;
        while ((line = lines.readLine()) != null) {
            String[] p = line.split("\t", -1);
            if (p.length != 3) throw new IOException("上下文表格式错误");
            String word = dictionary.get(p[1]);
            if (word == null) { word = p[1]; dictionary.put(word, word); }
            try { m.add(p[0], word, Integer.parseInt(p[2])); }
            catch (NumberFormatException malformed) { throw new IOException("上下文计数格式错误"); }
        }
        m.terms = WordPack.parse(WordPack.readBytes(words));
        return m;
    }

    private static void collect(Map<String,Integer> weight, String text, String reading, int n) {
        if (n <= 0 || text.length() < 2 || text.length() > 8 || reading.isEmpty()) return;
        String key = text + "|" + reading.replace('/', ' ');
        Integer previous = weight.get(key);
        weight.put(key, Math.min(512, (previous == null ? 0 : previous) + n));
    }

    /** Use the selected segmentation. For legacy rows recover it from the system lexicon. */
    static PredictionModel train(ReviewHistory.Snapshot data, Engine engine) {
        return train(data, engine, DecoderBackend.LEARNING);
    }

    static PredictionModel train(ReviewHistory.Snapshot data, Engine engine, LearningPolicy policy) {
        if (data.selected.isEmpty()) return EMPTY;
        PredictionModel model = new PredictionModel();
        Map<String, Integer> weight = new HashMap<>();
        LearningPolicy.Samples samples = new LearningPolicy.Samples() {
            @Override public void phrase(String text, String reading, int n) {
                collect(weight, text, reading, n);
            }
            @Override public void next(String before, String word, int n) {
                model.add(before, word, n);
            }
        };
        for (ReviewHistory.Row row : data.selected) {
            if (!row.approved() || !policy.eligible(row.text)) continue;
            String reading = row.reading;
            if (reading.isEmpty() && engine != null) reading = engine.inferReading(row.text);
            ReviewHistory.Row prev = data.preceding.get(row);
            if (prev != null && !policy.eligible(prev.text)) prev = null;
            policy.examples(row.text, reading, row.approvedAt,
                    prev == null ? null : prev.text, prev == null ? 0 : prev.approvedAt, data.trainedAt, samples);
        }
        List<WordPack.Term> entries = new ArrayList<>();
        for (Map.Entry<String, Integer> e : weight.entrySet()) {
            String key = e.getKey();
            int split = key.indexOf('|');
            entries.add(new WordPack.Term(key.substring(0, split), key.substring(split + 1), e.getValue()));
        }
        model.terms = new WordPack(0, "", entries);
        return model;
    }

    static boolean atStart(String text) {
        for (int i = text.length() - 1; i >= 0; --i) {
            char c = text.charAt(i);
            if ("。！？!?；;…\r\n".indexOf(c) >= 0) return true;
            if (!Character.isWhitespace(c) && "”’」』".indexOf(c) < 0) return false;
        }
        return true;
    }

    /** Back off from long suffixes. Evidence from shorter overlapping keys is not counted twice. */
    void hints(String context, Map<String, Double> scores, boolean personal, boolean next) {
        if (atStart(context)) {
            Bucket b = links.get(START);
            if (b != null) score(b, scores, 1, personal, true, next);
            return;
        }
        String text = context.trim();
        if (!personal && next) {
            int begin = text.length();
            while (begin > 0 && text.length()-begin <= 8 && "，。！？：；、,.!?:; \n".indexOf(text.charAt(begin-1)) < 0) begin--;
            if (text.length()-begin <= 8) {
                Bucket shortPhrase = links.get("!" + text.substring(begin));
                if (shortPhrase != null) for (int i = 0; i < shortPhrase.size; i++)
                    boost(scores, shortPhrase.words[i], .0038 * shortPhrase.counts[i]);
            }
        }
        for (int size = 1; size <= Math.min(6, text.length()); size++) {
            Bucket b = links.get(text.substring(text.length()-size));
            if (b != null) score(b, scores, size, personal, false, next);
        }
    }

    // Small, capped in-sentence signal. Never update counts during decoding.
    Bucket transitions(String prev) {
        return prev == null ? null : links.get(prev);
    }

    double transition(String prev, String word, double lm) {
        return transitionScore(transitions(prev), word, lm);
    }

    static double transitionScore(Bucket bucket, String word, double lm) {
        if (bucket == null) return 0;
        int n = bucket.count(word);
        if (n == 0) return 0;
        return Math.min(1.8, .32 * Math.log1p((double) n / (bucket.total + 100) / Math.max(.00001, Math.exp(lm))));
    }

    private static void score(Bucket b, Map<String, Double> dst, int len, boolean personal, boolean start, boolean next) {
        double ratio = personal ? (start ? .35 : len == 1 ? .53 : 1.3)
                 : start ? 1 : next ? (len == 1 ? .025 : len == 2 ? .30 : 1.0)
                : (len == 1 ? .29 : len == 2 ? .95 : 1.75);
        double prior = personal ? 24 : start ? 0 : 54;
        for (int i=0; i<b.size; ++i)
            boost(dst, b.words[i], ratio * b.counts[i] / (b.total + prior));
    }

    static void boost(Map<String, Double> map, String key, double score) {
        Double old = map.get(key);
        if (old == null || score > old) map.put(key, score);
    }

    // A typed continuation needs the reading of the suffix as it occurs
    // in the source term. Looking it up as a standalone word loses both
    // out-of-vocabulary terms and contextual readings of polyphonic characters.
    static final class Ending {
        final String word, reading;
        final double weight;
        final int entry, prefixChars;

        Ending(String word, int entry, double weight) {
            this.word = word;
            this.entry = entry;
            this.reading = null;
            this.prefixChars = 0;
            this.weight = weight;
        }

        Ending(WordPack.Term term, int n, String word, double weight) {
            int start = 0;
            for (int i = 0; i < n; i++) start += term.syllables[i].length()+1;
            this.word = word;
            this.reading = term.reading.substring(start);
            this.prefixChars = n;
            this.entry = -1;
            this.weight = weight;
        }
    }

    // Bound the number of alternatives even when many selected packs
    // share a prefix. A second spelling of the same text gets no extra slot.
    static final class Endings {
        final String code;
        final boolean nine;
        final Ending[] best = new Ending[3];

        Endings(String code, boolean nine) {
            this.code = code;
            this.nine = nine;
        }

        void offer(WordPack.Term term, int n, double mass) {
            int at = 0;
            while (at < best.length && best[at] != null && mass <= best[at].weight) at++;
            if (at == best.length || !term.continues(n, code, nine)) return;
            String suffix = term.word.substring(n);
            if (WordPack.suppressedWords.contains(suffix) || WordPack.suppressedWords.contains(term.word)) return;
            for (int i = 0; i < at; i++) if (suffix.equals(best[i].word)) return;
            // Preserve the order of ties. A stronger spelling replaces an older
            // copy of the same word, even if their ranks differ.
            Ending insert = new Ending(term, n, suffix, mass);
            for (; at < best.length; at++) {
                Ending old = best[at];
                best[at] = insert;
                if (old == null || suffix.equals(old.word)) break;
                insert = old;
            }
        }
    }

    static Endings continuations(WordPack general, WordPack selected, String ctx, String code, boolean nine) {
        if (ctx.isEmpty() || code.isEmpty() || code.length() > WordPack.MAX_CODE || atStart(ctx)
                || general.terms.isEmpty() && selected.terms.isEmpty()) return null;
        Endings result = new Endings(code, nine);
        addEndings(selected, ctx, null, true, result);
        addEndings(general, ctx, null, false, result);
        // An isolated word prefix can justify a third strong alternative.
        // A phrase at the end of a longer sentence may already be complete.
        Ending third = result.best[2];
        if (third != null && (third.prefixChars != ctx.length() || third.weight < .04)) result.best[2] = null;
        return result.best[0] == null ? null : result;
    }

    static void addEndings(WordPack pack, String ctx, Map<String, Double> hints, boolean strong) {
        addEndings(pack, ctx, hints, strong, null);
    }

    private static void addEndings(WordPack pack, String ctx, Map<String, Double> hints,
                                   boolean strong, Endings typed) {
        if (pack.terms.isEmpty()) return;
        for (int n = 1; n <= Math.min(ctx.length(), 7); n++) {
            List<WordPack.Term> matches = pack.after(ctx.substring(ctx.length()-n));
            if (matches.isEmpty()) continue;
            for (WordPack.Term term : matches) {
                // A single shared character often ends an unrelated word.
                // Require two for longer public terms. Explicit local packs
                // retain their one-character completions.
                if (n==1 && term.word.length()>2 && (!strong || term.official)) continue;
                double p = (n == 1 ? .011 : n == 2 ? .067 : .16) * (strong ? 1.6 : 1);
                p *= (term.weight / 30.0) / Math.sqrt(matches.size());
                if (typed == null) boost(hints, term.word.substring(n), Math.min(.65, p));
                else {
                    // A lone shared character at the end of a longer phrase
                    // easily crosses word boundaries. With many packs enabled
                    // require specific support, and never use it for a lone Han.
                    boolean overlap = n == 1 && ctx.length() > 1;
                    if (overlap && (term.word.length() == 2 || p < .015)) continue;
                    if (p >= .002) typed.offer(term, n, Math.min(.65, p));
                }
            }
        }
    }
}
