package com.shurufa.ime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;

public final class NetworkTest {
    private static void bad(byte[] data, boolean keys) throws Exception {
        try { new LanguageNetwork(data, keys ? 26 : 45000, keys); }
        catch (IOException rejected) { return; }
        throw new AssertionError("malformed tensors accepted");
    }

    static void check(Path work, String name) throws Exception {
        Path pack = work.resolve("pack");
        boolean keys = name.equals("keys");
        byte[] data = Files.readAllBytes(pack.resolve(name + ".bin"));
        int classes = keys ? Files.readAllLines(pack.resolve("alphabet.txt")).get(0).length() : 45000;
        LanguageNetwork net = new LanguageNetwork(data, classes, keys);
        double max = 0;
        int rows = 0;
        for (String row : Files.readAllLines(work.resolve(name + ".vectors"))) {
            String[] s = row.split(" ");
            if (s.length != net.window + 1 + net.size - 2 || !s[net.window].equals("|"))
                throw new AssertionError("bad reference");
            int[] ids = new int[net.window];
            for (int i = 0; i < ids.length; i++) ids[i] = Integer.parseInt(s[i]);
            float[] p = net.next(ids);
            double total = 0;
            for (int i = 0; i < p.length; i++) {
                max = Math.max(max, Math.abs(p[i] - Double.parseDouble(s[net.window+1+i])));
                total += p[i];
            }
            if (!(Math.abs(total - 1) < 1e-5)) throw new AssertionError("normalization");
            rows++;
        }
        if (rows != 16 || !(max < .00001)) throw new AssertionError(name + " max error " + max);
        System.out.println(work.getFileName() + " " + name + " " + rows + " max=" + max);
        bad(Arrays.copyOf(data, data.length-1), keys);
        bad(Arrays.copyOf(data, data.length+1), keys);
        for (int i : new int[]{0, 4, 8, 12, 16, 20}) {
            byte[] bytes = data.clone();
            bytes[i] = 127;
            bad(bytes, keys);
        }
    }

    public static void main(String[] args) throws Exception {
        for (String arg : args) {
            check(Paths.get(arg), "words");
            check(Paths.get(arg), "keys");
        }
    }
}
