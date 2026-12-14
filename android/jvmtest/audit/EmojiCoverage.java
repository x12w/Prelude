package com.shurufa.ime;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import static android.text.InputType.TYPE_CLASS_TEXT;
import static com.shurufa.ime.ImeProbe.*;

/** Replay CLDR test keywords on the editor stub, with actual IME candidate assembly. */
public final class EmojiCoverage {
    private static String key(String s) { return s.replace("\uFE0F", "").replace("\uFE0E", ""); }

    private static boolean hit(List<String> labels, Set<String> wanted, int end) {
        for (int i = 0; i < Math.min(end, labels.size()); i++)
            if (wanted.contains(key(labels.get(i)))) return true;
        return false;
    }

    public static void main(String[] args) throws Exception {
        Field f = ShurufaIME.class.getDeclaredField("worker");
        f.setAccessible(true);
        worker = (ExecutorService) f.get(ime);
        try {
            ime.onCreate();
            view = (KeyboardView)ime.onCreateInputView();
            flush();
            if (ShurufaIME.engine() == null || ShurufaIME.engine().neural == null)
                throw new IllegalStateException("models not loaded");
            HashSet<String> universe = new HashSet<>();
            for (String row : Files.readAllLines(new File(System.getProperty("emoji"), "emoji.tsv").toPath())) {
                if (row.startsWith("#")) continue;
                for (String g : row.split("\t")[1].split(" ")) universe.add(key(g));
            }
            ime.prefs.putBoolean("emoji_cand", true).putBoolean("instant_learning", false).putString("mode", "qwerty");
            int n = 0, front = 0, strip = 0, reachable = 0, cluster = 0, moreThanTwo = 0;
            for (String row : Files.readAllLines(Paths.get(args[0]))) {
                String[] t = row.split("\t");
                Set<String> wanted = new HashSet<>();
                for (String g : t[1].split(" ")) wanted.add(key(g));
                start(TYPE_CLASS_TEXT, 0); flush();
                type(t[0]); flush();
                ++n;
                int pos = -10, count = 0;
                boolean grouped = false;
                for (int i = 0; i < view.candidates.size(); ++i) {
                    if (!universe.contains(key(view.candidates.get(i)))) continue;
                    if (i - pos < 4) grouped = true;
                    pos = i; ++count;
                }
                if (grouped) cluster++;
                if (Boolean.getBoolean("details") && (grouped || !hit(view.candidates, wanted, Integer.MAX_VALUE)))
                    System.out.println((grouped ? "close " : "miss ") + t[0] + " " + wanted + " " + view.candidates.subList(0,Math.min(7,view.candidates.size())));
                if (count > 2) moreThanTwo++;
                if (hit(view.candidates, wanted, 5)) front++;
                if (hit(view.candidates, wanted, Integer.MAX_VALUE)) { strip++; reachable++; }
                else {
                    ime.onTool("expand"); flush();
                    int tab = view.groupLabels.indexOf("表情");
                    if (tab >= 0 && hit(view.groups.get(tab), wanted, Integer.MAX_VALUE)) reachable++;
                    else if (Boolean.getBoolean("details")) System.out.println("absent " + t[0] + " " + wanted);
                }
                ime.onFinishInput(); flush();
            }
            if (ShurufaIME.engine().neural.lastError != null) throw new IllegalStateException("neural scoring");
            System.out.println("queries\tfirst5\tstrip\tstrip_or_group\tclose_pairs\tmore_than_2");
            System.out.printf("%d\t%d\t%d\t%d\t%d\t%d%n", n, front, strip, reachable, cluster, moreThanTwo);
        } finally {
            worker.shutdownNow();
        }
    }
}
