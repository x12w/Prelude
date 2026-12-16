package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Check Space decisions on the very same original words before and after a merge. */
public final class EnglishDeltaTest {
    static EnglishEngine read(Path folder) throws Exception {
        EnglishEngine engine = new EnglishEngine();
        try (InputStream words = Files.newInputStream(folder.resolve("en_words.tsv"));
             InputStream pairs = Files.newInputStream(folder.resolve("en_bigram.tsv"))) {
            engine.load(words, pairs);
        }
        return engine;
    }

    static String commit(EnglishEngine e, String word) {
        String correction = e.autoCorrect(word, "");
        return correction == null ? word : correction;
    }

    // Diagnostic only. Keep the same words, model and empty learning data.
    // An isolated target has the entire follower count for this previous word.
    // Batch unrelated contexts, but evaluate alternatives to the same word separately.
    static void isolate(Path merged, Path delta, Path assets) throws Exception {
        List<String> pairs = Files.readAllLines(delta.resolve("en_bigram.tsv"));
        List<List<String>> batches = new ArrayList<>();
        Map<String, Integer> order = new HashMap<>();
        for (String pair : pairs) {
            String left = pair.split("\t")[0];
            int i = order.getOrDefault(left, 0);
            if (i == batches.size()) batches.add(new ArrayList<>());
            batches.get(i).add(pair);
            order.put(left, i + 1);
        }
        List<String> all = Files.readAllLines(merged.resolve("en_bigram.tsv"));
        if (!new HashSet<>(all).containsAll(pairs)) throw new AssertionError("missing pair in merge");
        EnglishEngine live = read(merged);
        try (InputStream model = Files.newInputStream(assets.resolve("daily-en.bin"))) {
            live.loadDaily(model);
        }
        System.out.println("first\tnext\tmerged_rank\tisolation_rank\tisolation_top5");
        for (List<String> batch : batches) {
            Set<String> active = new HashSet<>();
            for (String pair : batch) active.add(pair.split("\t")[0]);
            StringBuilder table = new StringBuilder();
            for (String line : all) {
                if (!active.contains(line.substring(0, line.indexOf('\t')))) table.append(line).append('\n');
            }
            for (String pair : batch) table.append(pair).append('\n');
            EnglishEngine one = new EnglishEngine();
            try (InputStream words = Files.newInputStream(merged.resolve("en_words.tsv"));
                 InputStream model = Files.newInputStream(assets.resolve("daily-en.bin"))) {
                one.load(words, new ByteArrayInputStream(table.toString().getBytes(StandardCharsets.UTF_8)));
                one.loadDaily(model);
            }
            for (String pair : batch) {
                String[] p = pair.split("\t");
                int before = live.predict(p[0], 12).indexOf(p[1]) + 1;
                List<String> result = one.predict(p[0], 12);
                int after = result.indexOf(p[1]) + 1;
                System.out.println(String.join("\t", p[0], p[1], String.valueOf(before), String.valueOf(after),
                        String.join(" | ", result.subList(0, Math.min(result.size(), 5)))));
            }
            one.loadDaily(null);
        }
        live.loadDaily(null);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 4 && args[0].equals("--phrases")) {
            isolate(Paths.get(args[1]), Paths.get(args[2]), Paths.get(args[3]));
            return;
        }
        if (args.length != 3) throw new IllegalArgumentException(
                "baseDir mergedDir deltaDir | --phrases mergedDir deltaDir predictionDir");
        Path base = Paths.get(args[0]);
        EnglishEngine old = read(base), added = read(Paths.get(args[1]));
        List<String> entries = Files.readAllLines(base.resolve("en_words.tsv"));
        int lost = 0, restored = 0, baseline = 0, changed = 0;
        for (String row : entries) {
            String word = row.split("\t")[0];
            if (!old.known(word) || !added.known(word)) throw new AssertionError(word);
            String a = commit(old, word), b = commit(added, word);
            if (!a.equals(word)) baseline++;
            if (!a.equals(b)) {
                System.out.println(word + "\t" + a + "\t" + b);
                changed++;
                if (a.equals(word)) lost++;
                if (b.equals(word)) restored++;
            }
        }
        System.out.printf(Locale.ROOT, "base=%d prior_substitutions=%d changed=%d regressed=%d restored=%d%n",
                entries.size(), baseline, changed, lost, restored);
        if (lost != 0) throw new AssertionError("new Space substitutions");
        List<String> newEntries = Files.readAllLines(Paths.get(args[2], "en_words.tsv"));
        int avoided = 0;
        for (String row : newEntries) {
            String w = row.split("\t")[0];
            if (old.known(w) || !added.known(w)) throw new AssertionError(w);
            if (!commit(old, w).equals(w)) avoided++;
            for (boolean privacy : new boolean[]{false, true}) {
                added.privacy = privacy;
                for (String form : new String[]{w, Character.toUpperCase(w.charAt(0)) + w.substring(1),
                        w.toUpperCase(Locale.ROOT)}) {
                    if (!commit(added, form).equals(form)) throw new AssertionError(form);
                }
            }
        }
        System.out.printf(Locale.ROOT, "additions=%d prevented=%d new_substitutions=0 (3 cases, 2 privacy modes)%n",
                newEntries.size(), avoided);
    }
}
