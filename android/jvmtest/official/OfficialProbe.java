package com.shurufa.ime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;

public class OfficialProbe {
    static int assertions;

    static void ok(boolean condition, String message) {
        ++assertions;
        if (!condition) throw new AssertionError(message);
    }

    static OfficialWords.Manifest parse(String name, String[][] keys) throws IOException {
        byte[] raw = Files.readAllBytes(Paths.get(name));
        return OfficialWords.parse(OfficialWords.Manifest.payload(raw, keys), "beta", false);
    }

    static void reject(String name, String[][] keys) throws IOException {
        try { parse(name, keys); }
        catch (IOException rejected) {
            ok(true, name);
            return;
        }
        throw new AssertionError(name + " accepted");
    }

    public static void main(String[] args) throws Exception {
        String[][] keys = {{args[1], args[0]}};
        byte[] bytes = Files.readAllBytes(Paths.get(args[2]));
        WordPack pack = WordPack.parse(bytes);
        OfficialWords.Manifest m = parse("good.json", keys);
        ok(m.channel.equals("beta") && m.serial == 1 && m.version == pack.version
                && m.count == pack.terms.size() && m.size == bytes.length, "good fields");
        ok(m.notes.startsWith("首个"), "notes utf8");
        for (String name : new String[]{"tamper.json", "unknown.json", "dup.json"}) reject(name, keys);
        reject("good.json", OfficialWords.KEYS);
        ok(WordPack.sha256(bytes).equals(m.sha256), "whole pack digest");
        WordPack local = WordPack.parse(bytes);
        ok(WordPack.merge(WordPack.EMPTY, pack) == pack && WordPack.merge(local, pack).terms.size() == m.count, "merge");
        System.out.println("PASS " + assertions + " assertions");
    }
}
