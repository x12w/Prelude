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
    private static final class Bucket {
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
    double transition(String prev, String word, double lm) {
        if (prev == null) return 0;
        Bucket bucket = links.get(prev);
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
                double p = (n == 1 ? .011 : n == 2 ? .067 : .16) * (strong ? 1.6 : 1);
                p *= (term.weight / 30.0) / Math.sqrt(matches.size());
                boost(hints, term.word.substring(n), Math.min(.65, p));
            }
        }
    }
}
