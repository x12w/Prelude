package com.shurufa.ime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;

/** Check exact surface entry and separately show the cost of dropping accents or capitals. */
public final class RetiredInputTest {
    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args[0]);
        List<String> cases = Files.readAllLines(Paths.get(args[1]));
        System.out.println("code\tlayout\tword\tkind\tkeys\tshown\trank\tspace\tknown\ttop5");
        for (String code : LanguageProfile.FIRST) {
            if (cases.stream().noneMatch(line -> line.startsWith(code + "\t"))) continue;
            LanguageEngine engine = LanguageTest.load(root, code);
            for (LanguageProfile p : LanguageProfile.forCode(code)) {
                for (String row : cases) {
                    if (!row.startsWith(code + "\t")) continue;
                    String word = row.split("\t")[1];
                    String folded = ScriptInput.fold(code, word);
                    String exact = p.korean() ? folded : word;
                    if (!word.equals(ScriptInput.compose(code, exact))) throw new AssertionError(word);
                    emit(engine, p, word, "exact", exact);
                    if (!exact.equals(folded)) emit(engine, p, word, "simplified", folded);
                }
            }
        }
    }

    private static void emit(LanguageEngine engine, LanguageProfile p, String word, String kind, String raw) {
        for (int i = 0; i < raw.length(); i++) {
            if (!ScriptInput.canType(p, raw.substring(i, i + 1))) throw new AssertionError(raw);
        }
        LanguageEngine.Result r = engine.predict(p, raw, new String[0], Collections.emptyMap(), true, true, true);
        int rank = r.words.indexOf(word) + 1;
        System.out.println(String.join("\t", p.code, p.mode, word, kind, raw, ScriptInput.compose(p.code, raw),
                Integer.toString(rank), r.conversion, Boolean.toString(r.known.containsKey(word)),
                String.join(" | ", r.words.subList(0, Math.min(5, r.words.size())))));
    }
}
