package com.shurufa.ime;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/** No real user data. Test grant, refresh and revoke through the production storage path. */
public final class LearningEval {
    private static final long NOW = 1700000000000L;
    private final Engine engine = new Engine();
    private static final class Stats {
        int n, one, three, five;
        void add(int i) {
            n++;
            if (i == 0) one++;
            if (i < 3) three++;
            if (i < 5) five++;
        }
    }
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private List<String> measure(String cohort, String stage, List<String[]> tasks) {
        Map<String, Stats> stats = new LinkedHashMap<>();
        ArrayList<String> signatures = new ArrayList<>();
        for (String[] p : tasks) {
            engine.setContext(p[2]);
            List<Engine.Candidate> candidates = p[3].isEmpty() ? engine.predictNext(12) : engine.query(p[3]);
            int rank = Integer.MAX_VALUE;
            StringBuilder signature = new StringBuilder();
            for (int i = 0; i < candidates.size(); i++) {
                Engine.Candidate c = candidates.get(i);
                if (c.text.equals(p[4]) && c.consumed == p[3].length()) rank = Math.min(rank, i);
                signature.append(c.text).append('/').append(c.consumed).append('\t');
            }
            signatures.add(signature.toString());
            stats.computeIfAbsent(p[1], k -> new Stats()).add(rank);
        }
        for (Map.Entry<String, Stats> item : stats.entrySet()) {
            Stats s = item.getValue();
            System.out.printf(Locale.ROOT, "%s\t%s\t%s\t%d\t%d\t%d\t%d%n",
                    cohort, stage, item.getKey(), s.n, s.one, s.three, s.five);
        }
        if (engine.neural != null && engine.neural.lastError != null)
            throw new IllegalStateException(engine.neural.lastError);
        return signatures;
    }

    private void run(String name, List<String[]> data, File snapshot) throws Exception {
        UserModel u = engine.user;
        u.clear(); engine.resetSession("benchmark");
        List<String[]> test = new ArrayList<>(), history = new ArrayList<>();
        for (String[] p : data) {
            if (p[1].equals("approve") || p[1].equals("skip")) history.add(p);
            else test.add(p);
        }
        List<String> base = measure(name, "before", test);
        List<ReviewHistory.Row> selected = new ArrayList<>();
        for (String[] p : history) {
            ReviewHistory.Row r = u.learnSentence(p[2], p[3], null);
            require(r != null && ReviewHistory.eligible(r.text) && !r.reading.isEmpty(), "invalid test row");
            if (p[1].equals("approve")) selected.add(r);
        }
        require(base.equals(measure(name, "pending", test)), "pending history changed candidate lists");
        // A new user may confirm just a few records. Compare nested subsets of the same
        // history, in deterministic order, at the same simulated time.
        int approved = 0;
        for (int size : new int[] {16, 128}) {
            if (size >= selected.size()) break;
            require(u.updateReviewed(snapshot, selected.subList(approved, size), true, 0, NOW), "partial approval");
            require(u.reviewed().selected.size() == size, "partial approval changed other grants");
            measure(name, "first" + size, test);
            approved = size;
        }
        require(u.updateReviewed(snapshot, selected.subList(approved, selected.size()), true, 0, NOW), "approve");
        measure(name, "approved", test);
        u.clear(); u.load(snapshot);
        require(u.reviewed().selected.size() == selected.size(), "wrong grant count after restart");
        require(u.updateReviewed(snapshot, null, false, 7, NOW + 7*ReviewHistory.DAY), "weekly update");
        require(u.reviewed().selected.size() == selected.size(), "weekly update changed grants");
        measure(name, "weekly", test);
        // Simulate no new approvals on a separate branch. Restore day 7 before the
        // revocation check so that we really revoke records with nonzero weights.
        File aged = new File(snapshot.getParentFile(), "aged.tsv");
        for (int days : new int[] {30, 90, 240}) {
            require(u.updateReviewed(aged, null, false, 7, NOW + days * ReviewHistory.DAY), "weight update");
            u.clear(); u.load(aged);
            require(u.reviewed().selected.size() == selected.size(), "decay changed grants");
            List<String> current = measure(name, "day" + days, test);
            if (days == 240) require(base.equals(current), "rounded zero weights changed predictions");
        }
        u.clear(); u.load(snapshot);
        require(u.reviewed().trainedAt == NOW + 7*ReviewHistory.DAY, "day 7 snapshot changed");
        require(u.updateReviewed(snapshot, u.reviewed().selected, false, 0, NOW + 8*ReviewHistory.DAY), "revoke");
        u.clear(); u.load(snapshot);
        require(base.equals(measure(name, "revoked", test)), "revocation did not restore candidate lists");
    }

    public static void main(String[] args) throws Exception {
        Path data = Paths.get(args[0]), model = Paths.get(args[1]);
        LearningEval runner = new LearningEval();
        Engine e = runner.engine;
        e.reviewFirst = true;
        try (InputStream lex = Files.newInputStream(data.resolve("lexicon.tsv"));
             InputStream bi = Files.newInputStream(data.resolve("bigram.tsv"));
             InputStream rules = Files.newInputStream(model.resolve("spellings.tsv"));
             InputStream context = Files.newInputStream(model.resolve("context.tsv"));
             InputStream words = Files.newInputStream(model.resolve("words.tsv"))) {
            e.load(lex, bi);
            e.loadSpellings(rules);
            e.loadPrediction(context, words);
        }
        if (!Boolean.getBoolean("basic")) {
            e.neural = new Neural(Files.readAllBytes(data.resolve("lm/model.onnx")),
                    new String(Files.readAllBytes(data.resolve("lm/vocab.txt")), StandardCharsets.UTF_8));
        }
        Map<String, List<String[]>> cohorts = new LinkedHashMap<>();
        for (String line : Files.readAllLines(Paths.get(args[2]))) {
            String[] p = line.split("\t", -1);
            require(p.length == 5, "expected 5 fields");
            cohorts.computeIfAbsent(p[0], k -> new ArrayList<>()).add(p);
        }
        System.out.println("cohort\tstage\ttask\tn\ttop1\ttop3\ttop5");
        for (Map.Entry<String, List<String[]>> group : cohorts.entrySet())
            runner.run(group.getKey(), group.getValue(), new File(args[3], "synthetic.tsv"));
    }
}
