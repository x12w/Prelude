package com.shurufa.ime;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Compare the same curated probes against two versions using actual worker results.
 * Literal input at the front of the strip does not establish a dictionary hit. */
public final class LexiconReplay {
    private static final String[] NONE = {};
    private static String lang, mode;

    private static void emit(String kind, String keys, String gold, List<String> words, boolean registered,
                             String commit) {
        int rank = registered ? words.indexOf(gold) + 1 : 0;
        System.out.println(String.join("\t", lang, mode, kind, keys, gold, Integer.toString(rank),
                String.join(" | ", words.subList(0, Math.min(5, words.size()))), commit));
    }

    private static int prefixSize(String raw) {
        return Math.min(raw.length() - 1, (3 * raw.length() + 4) / 5);
    }

    private static void probe(LanguageEngine engine, LanguageProfile p, String kind, String raw, String word) {
        for (int i = 0; i < raw.length(); i++) {
            if (!ScriptInput.canType(p, raw.substring(i, i + 1)))
                throw new AssertionError(p.mode + " untypeable " + raw);
        }
        LanguageEngine.Result r = engine.predict(p, raw, NONE, Collections.emptyMap(), true, true, true);
        emit(kind, raw, word, r.words, word.equals(r.known.get(word)), r.conversion);
    }

    private static void testWord(LanguageEngine engine, LanguageProfile p, String[] row) {
        String word = row[4], reading = row[5];
        String raw = p.kana() ? reading : ScriptInput.fold(lang, reading);
        if (!row[7].equals("add")) {
            if (row[7].equals("case")) probe(engine, p, "case", raw, word);
            else if (raw.length() > 2) probe(engine, p, "existing", raw, word);
            return;
        }
        if (p.korean() && !ScriptInput.compose(lang, raw).equals(word))
            throw new AssertionError("Korean round trip " + word + " " + raw);
        probe(engine, p, "full", raw, word);
        if (raw.length() > 1) {
            probe(engine, p, "prefix60", raw.substring(0, prefixSize(raw)), word);
            probe(engine, p, "minus1", raw.substring(0, raw.length() - 1), word);
        }
        if (p.korean() && word.length() >= 2 && word.length() <= 9)
            probe(engine, p, "initials", ScriptInput.initials(word), word);
        if (p.japanese() || p.korean()) return;
        if (!raw.equals(reading)) probe(engine, p, "marked", reading, word);
        String upper = raw.toUpperCase(Locale.ROOT);
        LanguageEngine.Result r = engine.predict(p, upper, NONE, Collections.emptyMap(), true, true, false);
        String display = word.toUpperCase(Locale.ROOT);
        emit("caps", upper, display, r.words, word.equals(r.known.get(display)), r.conversion);
    }

    private static void english(EnglishEngine en, String word, String kind, String raw) {
        List<String> suggestions = new ArrayList<>();
        for (EnglishEngine.Suggestion entry : en.suggest(raw, "", 12)) suggestions.add(entry.word);
        LanguageEngine.Result strip = EnglishCandidates.build(en, raw, "", true, false, false, false,
                Collections.emptyList());
        // Full input is normally pinned by the UI. Score the underlying dictionary instead.
        boolean full = kind.equals("full") || kind.equals("existing");
        emit(kind, raw, word, full ? suggestions : strip.words, suggestions.contains(word), strip.conversion);
    }

    private static void runEnglish(Path assets, Path merged, List<String> review, List<String> pairs)
            throws Exception {
        EnglishEngine en = new EnglishEngine();
        mode = "en";
        try (InputStream words = Files.newInputStream(merged.resolve("en_words.tsv"));
             InputStream links = Files.newInputStream(merged.resolve("en_bigram.tsv"));
             InputStream model = Files.newInputStream(assets.resolve("daily-en.bin"))) {
            en.load(words, links);
            en.loadDaily(model);
        }
        for (String line : review) {
            String[] row = line.split("\t");
            String word = row[4];
            if (!row[7].equals("add")) {
                if (word.length() > 2) english(en, word, "existing", word);
                continue;
            }
            english(en, word, "full", word);
            if (word.length() > 1) {
                english(en, word, "prefix60", word.substring(0, prefixSize(word)));
                english(en, word, "minus1", word.substring(0, word.length() - 1));
            }
        }
        for (String line : pairs) if (line.startsWith("en\t")) {
            String[] fields = line.split("\t");
            emit("phrase", fields[1], fields[2], en.predict(fields[1], 12), true, "");
            String prefix = fields[2].substring(0, Math.min(2, fields[2].length() - 1));
            LanguageEngine.Result strip = EnglishCandidates.build(en, prefix, fields[1], true, false,
                    false, false, Collections.emptyList());
            emit("phrasePrefix", fields[1] + " " + prefix, fields[2], strip.words, true, "");
        }
        en.loadDaily(null);
        for (String line : pairs) if (line.startsWith("en\t")) {
            String[] fields = line.split("\t");
            emit("dictionaryPhrase", fields[1], fields[2], en.predict(fields[1], 24), true, "");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException(
                "pack folder containing pack.log, v1/, english/; audit/; phrases.tsv; prediction/");
        Path root = Paths.get(args[0]);
        Path audit = Paths.get(args[1]);
        List<String> pairs = Files.readAllLines(Paths.get(args[2]));
        System.out.println("code\tmode\tkind\tquery\tword\trank\ttop5\tspace");
        for (String code : new String[]{"ja", "ko", "es", "fr", "de", "pt", "ru", "en"}) {
            if (Boolean.getBoolean("englishOnly") && !code.equals("en")) continue;
            lang = code;
            List<String> review = Files.readAllLines(audit.resolve(code + ".tsv"));
            review.remove(0);
            if (code.equals("en")) {
                runEnglish(Paths.get(args[3]), root.resolve("english"), review, pairs);
                continue;
            }
            LanguageEngine engine = LanguageTest.load(root, code);
            for (LanguageProfile p : LanguageProfile.forCode(code)) {
                mode = p.mode;
                for (String line : review) testWord(engine, p, line.split("\t"));
                for (String line : pairs) if (line.startsWith(code + "\t")) {
                    String[] fields = line.split("\t");
                    LanguageEngine.Result r = engine.predict(p, "", new String[]{fields[1]},
                            Collections.emptyMap(), true, true, true);
                    emit("phrase", fields[1], fields[2], r.words, r.known.containsKey(fields[2]), "");
                }
                engine.clearContext();
            }
        }
    }
}
