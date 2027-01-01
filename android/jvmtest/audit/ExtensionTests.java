package com.shurufa.ime;

import android.content.SharedPreferences;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.stream.Stream;
import static com.shurufa.ime.KeyboardExtension.Kind;

public final class ExtensionTests {
    private static int checks;
    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
        checks++;
    }

    private interface Task { void run() throws IOException; }
    private static void reject(Task task) {
        try { task.run(); throw new AssertionError("unexpectedly accepted extension"); }
        catch (IOException ok) { checks++; }
    }

    private static KeyboardExtension parse(String value) throws IOException {
        return KeyboardExtension.parse(value.getBytes(StandardCharsets.UTF_8));
    }

    private static void layout(KeyboardExtension ext) {
        for (Map.Entry<String, Map<String, String>> group : ext.positions.entrySet()) {
            String mode = group.getKey();
            KeyboardLayout base = KeyboardLayout.read(new SharedPreferences(), mode);
            String saved = base.encode();
            KeyboardLayout mapped = KeyboardOverlay.apply(base, ext);
            check(mapped != base && mapped.problem() == null, "unusable layout " + mode + " " + ext.id);
            check(saved.equals(base.encode()), "extension changed base");
            check(mapped.size == base.size && mapped.tools == base.tools, "changed unrelated options");
            for (String slot : base.cells.keySet()) {
                String key = group.getValue().getOrDefault(slot, slot);
                KeyboardLayout.Box b = base.cells.get(slot);
                KeyboardLayout.Box next = mapped.cells.get(key);
                if (!ext.weights.containsKey(mode) || !group.getValue().containsKey(slot))
                    check(b.equals(next), "changed unrelated geometry");
                check(key.equals(mapped.at(next.x, next.y + next.h/2))
                        && key.equals(mapped.at(next.right()-1, next.y + next.h/2)), "hit differs from " + key);
            }
            base.cells.remove(group.getValue().keySet().iterator().next());
            check(KeyboardOverlay.apply(base, ext) == base, "partial layout overlay");
        }
    }

    private static void widths() throws IOException {
        KeyboardLayout base = KeyboardLayout.read(new SharedPreferences(), "qwerty");
        KeyboardExtension ext = parse("PreludeLayout1\treach\t1\tReach\nqwerty\tq w r\tw q r\t110 90 110\n");
        KeyboardLayout board = KeyboardOverlay.apply(base, ext);
        KeyboardLayout.Box left = board.cells.get("w"), right = board.cells.get("q");
        check(left.w > base.cells.get("q").w && left.right() == right.x, "missing weight");
        check(left.x == base.cells.get("q").x && right.right() == base.cells.get("w").right(), "run boundary");
        check(base.cells.get("r").equals(board.cells.get("r")), "crossed unselected key");
        check("w".equals(board.at(right.x - 1, left.y)) && "q".equals(board.at(right.x, left.y)), "hit boundary");
        KeyboardLayout.Box first = base.cells.get("q");
        base.cells.put("q", new KeyboardLayout.Box(first.x, first.y, first.w-5, first.h));
        board = KeyboardOverlay.apply(base, ext);
        check(board.cells.get("w").right() + 5 == board.cells.get("q").x, "split gap vanished");
    }

    public static void main(String[] args) throws Exception {
        widths();
        Path src = Paths.get(args[0]), temp = Files.createDirectory(Paths.get(args[1]));
        for (String row : Files.readAllLines(src.resolve("cases.tsv"), StandardCharsets.UTF_8)) {
            String[] test = row.split("\t", 2);
            String value = test[1].replace("\\n", "\n").replace("\\r", "\r");
            boolean success;
            try { parse(value); success = true; } catch (IOException expected) { success = false; }
            check(success == test[0].equals("ok"), "parser mismatch " + row);
        }
        reject(() -> KeyboardExtension.parse(new byte[KeyboardExtension.LIMIT + 1]));
        reject(() -> KeyboardExtension.parse(new byte[]{(byte)0xc1, (byte)0xbf}));
        try (Stream<Path> files = Files.list(src.resolve("examples"))) {
            for (Path file : (Iterable<Path>)files::iterator) {
                KeyboardExtension ext = KeyboardExtension.parse(Files.readAllBytes(file));
                if (ext.kind == Kind.LAYOUT) layout(ext);
                else check(ext.light != null && ext.dark != null, "missing colors");
            }
        }
        String doc = "PreludeLayout1\ttest\t1\tDemo\nqwerty\ta b\tb a\n";
        KeyboardExtension first = parse(doc);
        KeyboardExtension second = parse(doc.replace("\t1\t", "\t2\t"));
        KeyboardExtension other = parse(doc.replace("test", "other"));
        KeyboardShelf empty = KeyboardShelf.empty(Kind.LAYOUT);
        KeyboardShelf two = empty.install(first).install(other);
        two.save(temp.toFile());
        KeyboardShelf cold = KeyboardShelf.read(temp.toFile(), Kind.LAYOUT);
        check(cold.active.id.equals(other.id) && cold.installed.size() == 2, "activation lost");
        KeyboardShelf upgraded = cold.install(second);
        reject(() -> upgraded.install(first));
        reject(() -> upgraded.install(parse(second.document.replace("Demo", "Other"))));
        reject(() -> upgraded.select("absent"));
        reject(() -> upgraded.remove("absent"));
        reject(() -> KeyboardShelf.empty(Kind.STYLE).install(first));
        check(upgraded.remove(other.id).active == second, "inactive removal disabled selection");
        check(upgraded.remove(second.id).active == null, "active removal left a selection");
        upgraded.select(null).save(temp.toFile());
        KeyboardShelf paused = KeyboardShelf.read(temp.toFile(), Kind.LAYOUT);
        check(paused.active == null && paused.installed.size() == 2, "pause did not survive reload");
        check(paused.select(first.id).active.version == 2, "did not retain upgraded version");
        Path selected = temp.resolve("keyboard-layout.v1");
        reject(() -> two.save(selected.toFile()));
        check(KeyboardShelf.read(temp.toFile(), Kind.LAYOUT).active == null, "failed write escaped");
        Files.write(selected, new byte[]{1,2,3});
        KeyboardShelf broken = KeyboardShelf.read(temp.toFile(), Kind.LAYOUT);
        check(broken.damaged && broken.active == null, "did not fall back after corruption");
        check(!KeyboardShelf.read(temp.toFile(), Kind.STYLE).damaged, "failure crossed type boundary");
        empty.save(temp.toFile());
        check(!Files.exists(selected), "did not uninstall");
        KeyboardShelf full = empty;
        for (int i = 0; i < KeyboardShelf.CAPACITY; i++) full = full.install(parse(doc.replace("test", "x" + i)));
        KeyboardShelf complete = full;
        reject(() -> complete.install(first));
        System.out.println("PASS " + checks + " keyboard extension checks");
    }
}
