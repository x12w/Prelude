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
    static final String START = "*";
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

    /** Use the segmentation actually selected. For legacy rows recover it from the system lexicon. */
    static PredictionModel train(ReviewHistory.Snapshot data, Engine engine) {
        if (data.selected.isEmpty()) return EMPTY;
        PredictionModel model = new PredictionModel();
        Map<String, Integer> weight = new HashMap<>();
        for (ReviewHistory.Row row : data.selected) {
            String text = row.text;
            if (!ReviewHistory.eligible(text)) continue;
            double age = Math.max(0L, data.trainedAt - row.approvedAt) / (double) ReviewHistory.DAY;
            int n = (int) Math.round(64 * Math.pow(.5, age / 30));
            if (n == 0) continue;
            String reading = row.reading.isEmpty() ? engine.inferReading(text) : row.reading;
            collect(weight, text, reading, n);
            // Only connect consecutive IME commits when both rows are still authorized.
            ReviewHistory.Row prev = data.preceding.get(row);
            if (prev != null && ReviewHistory.eligible(prev.text)) {
                double prevAge = Math.max(0L, data.trainedAt - prev.approvedAt) / (double) ReviewHistory.DAY;
                int count = Math.min(n, (int) Math.round(64 * Math.pow(.5, prevAge / 30)));
                int end = reading.isEmpty() ? Math.min(text.length(), 4) : reading.split("/")[0].split(" ").length;
                String target = text.substring(0, end);
                for (int length = 1; length <= Math.min(5, prev.text.length()); ++length)
                    model.add(prev.text.substring(prev.text.length()-length), target, count);
            }
            int start = 0;
            // Unknown pronunciations can contribute to continuations, never to pinyin lookup.
            String[] chunks = reading.isEmpty() ? new String[0] : reading.split("/");
            for (String chunk : chunks) {
                int end = start + chunk.split(" ").length;
                if (end > text.length()) break;
                // A word selected inside a longer sentence is weaker evidence than an
                // explicit standalone choice. Never invent cross-boundary pinyin.
                if (end - start < text.length()) collect(weight, text.substring(start, end), chunk, n / 8);
                if (start == 0 && end <= 4) model.add(START, text.substring(0, end), n);
                for (int i = Math.max(1, start); i < end; i++) {
                    for (int size = 1; size <= Math.min(5, i); size++)
                        model.add(text.substring(i-size,i), text.substring(i,end), n);
                }
                start = end;
            }
            if (chunks.length == 0) {
                for (int i = 1; i < text.length(); i++) {
                    model.add(text.substring(Math.max(0, i - 5), i), text.substring(i, Math.min(i + 2, text.length())), n);
                }
            }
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

    static void addEndings(WordPack pack, String ctx, Map<String, Double> hints, boolean strong) {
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
                boost(hints, term.word.substring(n), Math.min(.65, p));
            }
        }
    }
}
