package com.shurufa.ime;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Offline paired evaluation using the application's parser, merged packs and Chinese decoder. */
public final class DomainEval {
    static final class Probe {
        final String kind, code, target;
        Probe(String kind, String code, String target) {
            this.kind = kind; this.code = code; this.target = target;
        }
        boolean t9() { return kind.endsWith("t9"); }
        String key() { return (t9() ? "9" : "q") + code; }
        int rank(List<String> results) {
            int pos = results.indexOf(target);
            return pos < 0 ? 0 : pos + 1;
        }
    }

    // Retain positions of partial matches, but never count one as a hit.
    static List<String> query(Engine e, Probe probe) {
        e.setContext("");
        e.t9 = probe.t9();
        List<String> answers = new ArrayList<>();
        for (Engine.Candidate c : e.query(probe.code)) {
            answers.add(c.consumed == probe.code.length() ? c.text : "");
            if (answers.size() == 5) break;
        }
        return answers;
    }

    static void add(List<Probe> list, WordPack.Term t, String prefix) {
        list.add(new Probe(prefix + "full", t.full, t.word));
        list.add(new Probe(prefix + "initial", t.initials, t.word));
        String mixed = t.syllables[0] + t.initials.substring(1);
        list.add(new Probe(prefix + "mixed", mixed, t.word));
        list.add(new Probe(prefix + "t9", Engine.toT9(t.full), t.word));
    }

    static List<Probe> common(Path lexicon, int count) throws IOException {
        List<Probe> list = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (count == 0) return list;
        try (BufferedReader br = Files.newBufferedReader(lexicon, StandardCharsets.UTF_8)) {
            for (String line; (line = br.readLine()) != null; ) {
                String[] f = line.split("\t");
                if (f[0].length() < 2 || !WordPack.validReading(f[0], f[1]) || !seen.add(f[0])) continue;
                add(list, new WordPack.Term(f[0], f[1], 1), "common_");
                if (seen.size() == count) break;
            }
        }
        if (seen.size() != count) throw new IOException("not enough common probes");
        return list;
    }

    // Only for a missed continuous spelling. In nine-key mode lock the first syllable.
    static Probe separated(Probe p, WordPack pack) {
        WordPack.Term t = pack.byWord(p.target);
        String first = t.syllables[0];
        String separated = p.t9() ? first + "'" + Engine.toT9(t.full.substring(first.length()))
                                  : t.reading.replace(' ', '\'');
        return new Probe("split_" + p.kind, separated, t.word);
    }

    static String first(List<String> a) { return a.isEmpty() ? "" : a.get(0); }
    public static void main(String[] args) throws Exception {
        if (args.length < 3) throw new IllegalArgumentException("project_root output.tsv input.tsv ...");
        Path root = Paths.get(args[0]), data = root.resolve("data"), pred = root.resolve("prediction");
        List<Probe> general = common(data.resolve("lexicon.tsv"), Integer.getInteger("common", 250));
        // In addition to a fixed control sample, check common words sharing these exact keys.
        Map<String,List<Probe>> rivals = new HashMap<>();
        for (Probe a : common(data.resolve("lexicon.tsv"), Integer.getInteger("rivals", 15000))) {
            if (a.kind.equals("common_full") || a.kind.equals("common_t9")) {
                Probe b = new Probe(a.kind.replace("common_", "rival_"), a.code, a.target);
                rivals.computeIfAbsent(b.key(), key -> new ArrayList<>()).add(b);
            }
        }
        Engine engine = PredictionEval.load(new String[] {data.toString(), "-", pred.toString()});
        byte[] packed = Files.readAllBytes(pred.resolve("official.tsv"));
        int[] v = new int[1];
        TreeMap<String, int[]> rows = WordPack.rows2(packed, v);
        WordPack official = WordPack.fromRows2(v[0], WordPack.sha256(packed), rows);
        Map<String,List<String>> baseline = new HashMap<>();
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(Paths.get(args[1]), StandardCharsets.UTF_8))) {
            out.println("file\tsha256\tmode\ttarget\tcode\tbefore\tafter\told_first\tnew_first");
            for (int i = 2; i < args.length; ++i) {
                Path p = Paths.get(args[i]);
                byte[] bytes = Files.readAllBytes(p);
                WordPack pack = WordPack.parse(bytes);
                String digest = WordPack.sha256(bytes);
                ArrayList<Probe> tasks = new ArrayList<>();
                for (WordPack.Term t : pack.terms) add(tasks, t, "");
                Set<Probe> controls = new LinkedHashSet<>();
                for (Probe task : tasks) {
                    if (!task.kind.equals("full") && !task.kind.equals("t9")) continue;
                    for (Probe r : rivals.getOrDefault(task.key(), Collections.emptyList()))
                        if (!task.target.equals(r.target) && pack.byWord(r.target) == null) controls.add(r);
                }
                tasks.addAll(general);
                tasks.addAll(controls);
                engine.install(WordPack.merge(WordPack.EMPTY, official));
                for (Probe task : tasks) baseline.computeIfAbsent(task.key(), key -> query(engine, task));
                engine.install(WordPack.merge(pack, official));
                Map<String,List<String>> cache = new HashMap<>();
                for (Probe task : tasks) {
                    List<String> before = baseline.get(task.key());
                    List<String> after = cache.computeIfAbsent(task.key(), key -> query(engine, task));
                    out.println(String.join("\t", p.getFileName().toString(), digest, task.kind, task.target, task.code,
                            String.valueOf(task.rank(before)), String.valueOf(task.rank(after)), first(before), first(after)));
                    if ((task.kind.equals("full") || task.kind.equals("t9")) && task.rank(after) == 0) {
                        Probe split = separated(task, pack);
                        List<String> result = cache.computeIfAbsent(split.key(), key -> query(engine, split));
                        out.println(String.join("\t", p.getFileName().toString(), digest, split.kind, split.target,
                                split.code, "0", String.valueOf(split.rank(result)), "", first(result)));
                    }
                }
                if (out.checkError()) throw new IOException("write failed");
                System.err.println(p.getFileName()+" "+pack.terms.size()+" terms, "+tasks.size()+" probes");
            }
            if (engine.neural != null && engine.neural.lastError != null)
                throw new IllegalStateException(engine.neural.lastError);
        } finally {
            if (engine.neural != null) engine.neural.close();
        }
    }
}
