package com.shurufa.ime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Read-only offline replay with the Android loaders and production prediction code. */
public final class InterestReplay {
    private static final String[] NONE = {};
    private final String code;
    private final List<String> words, pairs;
    private LanguageEngine worker;
    private LanguageProfile profile;
    private EnglishEngine english;

    private InterestReplay(String code, Path work) throws Exception {
        this.code = code;
        words = Files.readAllLines(work.resolve("words"));
        pairs = Files.readAllLines(work.resolve("pairs"));
    }

    private void record(String scope, String test, String input, String expected,
                        List<String> results, boolean registered, String space, String state) {
        int rank = registered ? results.indexOf(expected) + 1 : 0;
        String mode = profile == null ? "en" : profile.mode;
        String suggestions = String.join(" | ", results.subList(0, Math.min(5, results.size())));
        System.out.println(String.join("\t", mode, scope, test, input, expected,
                Integer.toString(rank), suggestions, space, state));
    }

    private void word(String scope, String test, String raw, String w, String state) {
        if (english != null) {
            List<String> hits = new ArrayList<>();
            for (EnglishEngine.Suggestion s : english.suggest(raw, "", 12)) hits.add(s.word);
            // An exact literal pinned in the view does not prove a dictionary hit.
            LanguageEngine.Result strip = EnglishCandidates.build(english, raw, "", true,
                    false, false, false, Collections.emptyList());
            List<String> candidates = test.equals("full") ? hits : strip.words;
            record(scope, test, raw, w, candidates, hits.contains(w), strip.conversion, state);
            return;
        }
        for (int i=0; i<raw.length(); i++) {
            if (!ScriptInput.canType(profile, raw.substring(i,i+1)))
                throw new IllegalArgumentException("untypable key " + code + " " + w + " " + raw);
        }
        LanguageEngine.Result r = worker.predict(profile, raw, NONE, Collections.emptyMap(),
                true, true, false);
        record(scope, test, raw, w, r.words, w.equals(r.known.get(w)), r.conversion, state);
    }

    private void run() {
        for (String line : words) {
            String[] f = line.split("\t", -1);
            String scope = f[0], w = f[1], spell = f[2], raw = f[3];
            String state = "ok";
            if (profile != null) {
                String runtime = ScriptInput.fold(code, spell);
                if (!raw.equals(runtime)) throw new AssertionError(w + " " + raw + " <> " + runtime);
                if (profile.korean()) {
                    if (!f[4].equals(ScriptInput.initials(w))) throw new AssertionError("initials " + w);
                    if (!w.equals(ScriptInput.compose(code,raw))) state = "composition";
                }
                if (profile.kana()) raw = spell;
                if (profile.japanese() && !runtime.equals(ScriptInput.strokes(code, raw)))
                    state = "conversion";
            }
            word(scope, "full", raw, w, state);
            boolean local = scope.equals("new") || scope.equals("old");
            if (!local) continue;
            if (raw.length() > 1) {
                int end = Math.min(raw.length()-1, (3 * raw.length()+4)/5);
                word(scope, "prefix60", raw.substring(0, end), w, "ok");
                word(scope, "minus1", raw.substring(0, raw.length()-1), w, "ok");
            }
            if (profile != null && profile.korean() && w.length() >= 2 && w.length() <= 9)
                word(scope, "initials", f[4], w, "ok");
            if (profile != null && !profile.japanese() && !profile.korean() && !raw.equals(spell))
                word(scope, "marked", spell, w, "ok");
        }
        for (String line : pairs) {
            String[] f = line.split("\t", -1);
            String scope = f[0], a = f[1], b = f[2];
            if (english != null) {
                record(scope, "next", a, b, english.predict(a, 12), true, "", "ok");
                if (scope.equals("prior_pairs")) continue;
                String prefix = b.substring(0, Math.min(2, b.length()-1));
                LanguageEngine.Result r = EnglishCandidates.build(english, prefix, a, true,
                        false, false, false, Collections.emptyList());
                record(scope, "nextPrefix", a + " " + prefix, b, r.words, true, "", "ok");
            } else {
                LanguageEngine.Result r = worker.predict(profile, "", new String[]{a},
                        Collections.emptyMap(), true, true, false);
                record(scope, "next", a, b, r.words, b.equals(r.known.get(b)), "", "ok");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args[0]);
        Path work = Paths.get(args[1]);
        String code = args[2];
        int version = Integer.parseInt(args[3]);
        byte[] bytes = Files.readAllBytes(work.resolve(args[4]));
        String sha = LanguageArchive.digest(bytes);
        InterestReplay replay = new InterestReplay(code, work);
        if (code.equals("en")) {
            EnglishArchive data = new EnglishArchive(name ->
                    Files.newInputStream(root.resolve(name.equals("daily-en.bin")
                            ? "prediction" : "android/models").resolve(name)), version, sha, bytes);
            data.verify();
            replay.english = data.open(true);
            try {
                replay.run();
            } finally {
                replay.english.loadDaily(null);
            }
        } else {
            LanguageArchive data = new LanguageArchive(code, version, sha, bytes);
            replay.worker = new LanguageEngine(data);
            for (LanguageProfile p : data.profiles) {
                replay.profile = p;
                replay.run();
                replay.worker.clearContext();
            }
        }
        if (System.out.checkError()) throw new java.io.IOException("replay output");
    }
}
