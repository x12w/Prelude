package com.shurufa.ime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Exercise the Android reader on every local unsigned content file. */
public final class ChineseReplay {
    public static void main(String[] args) throws Exception {
        Path folder = Paths.get(args[0]);
        InterestCatalog.Directory index = new InterestCatalog.Directory(
                Files.readAllBytes(folder.resolve("catalog.tsv")));
        int count = 0;
        for (InterestCatalog.Item item : index.items.values()) {
            byte[] raw = Files.readAllBytes(folder.resolve(item.sha + ".pdi"));
            InterestCatalog.Content parsed = new InterestCatalog.Content(item, raw);
            count += parsed.words.size();
        }
        if (count != Integer.parseInt(args[1])) throw new AssertionError("missing rows");
    }
}
