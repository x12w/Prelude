package com.shurufa.ime;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;

/** Dictionary recall only. The readings come from the dictionary itself. */
public final class PackEval {
    static void measure(Engine e, String stage, WordPack pack) {
        for (String task : new String[]{"full", "initials", "mixed", "t9", "prefix", "next"}) {
            int one=0, three=0, five=0, found=0;
            e.t9 = task.equals("t9");
            for (WordPack.Term term : pack.terms) {
                String code = term.full;
                String target = term.word;
                String context = "";
                if (task.equals("initials")) code = term.initials;
                if (task.equals("mixed")) code = term.syllables[0] + term.initials.substring(1);
                if (e.t9) code = Engine.toT9(code);
                if (task.equals("prefix")) code = term.syllables[0];
                if (task.equals("next")) {
                    context = target.substring(0, target.length()/2);
                    target = target.substring(context.length());
                    code = "";
                }
                e.setContext(context);
                List<Engine.Candidate> candidates = e.query(code);
                for (int i=0; i<candidates.size(); i++) {
                    Engine.Candidate candidate = candidates.get(i);
                    if (candidate.text.equals(target) && candidate.consumed==code.length()) {
                        if (i==0) one++;
                        if (i<3) three++;
                        if (i<5) five++;
                        found++;
                        if (!code.isEmpty() && !target.equals(e.select(code, candidate, false).commit))
                            throw new AssertionError("selection differs from displayed dictionary result");
                        break;
                    }
                }
            }
            System.out.printf(Locale.ROOT, "%s\t%s\t%d\t%d\t%d\t%d\t%d%n",
                    stage, task, pack.terms.size(), one, three, five, found);
        }
    }

    public static void main(String[] args) throws Exception {
        Path data = Paths.get(args[0]), prediction = Paths.get(args[1]);
        Engine e = new Engine();
        try (InputStream lex = Files.newInputStream(data.resolve("lexicon.tsv"));
             InputStream bi = Files.newInputStream(data.resolve("bigram.tsv"));
             InputStream rules = Files.newInputStream(prediction.resolve("spellings.tsv"));
             InputStream context = Files.newInputStream(prediction.resolve("context.tsv"));
             InputStream terms = Files.newInputStream(prediction.resolve("words.tsv"))) {
            e.load(lex, bi);
            e.loadSpellings(rules);
            e.loadPrediction(context, terms);
        }
        e.neural = new Neural(Files.readAllBytes(data.resolve("lm/model.onnx")),
                new String(Files.readAllBytes(data.resolve("lm/vocab.txt")), StandardCharsets.UTF_8));
        WordPack pack = WordPack.parse(Files.readAllBytes(Paths.get(args[2])));
        System.out.println("stage\ttask\tn\ttop1\ttop3\ttop5\tfound");
        measure(e, "before", pack);
        e.install(pack);
        measure(e, "after", pack);
        if (e.neural.lastError != null) throw new IllegalStateException(e.neural.lastError);
    }
}
