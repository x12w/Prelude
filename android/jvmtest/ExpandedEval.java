package com.shurufa.ime;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** 对照两个版本展开候选所需的额外引擎时间，不计候选条已有的解码和界面绘制。 */
public final class ExpandedEval {
    private static final String[] CASES = {
            "shishi", "nihaoshijie", "zhongguoren", "woaini", "daming", "datian", "changan",
            "jiaotong", "xiexieni", "nihaoma", "gongzuo", "jintiandatianqi", "shanghaitianqi",
            "beijingdaxue", "zheshishenme", "qingwen", "women", "doukeyi", "xuexi", "dajiahao", "zhonghua"
    };

    public static void main(String[] args) throws Exception {
        Path data = Paths.get(args[0]), prediction = Paths.get(args[1]);
        Engine e = new Engine();
        try (InputStream lex = Files.newInputStream(data.resolve("lexicon.tsv"));
             InputStream bi = Files.newInputStream(data.resolve("bigram.tsv"));
             InputStream links = Files.newInputStream(prediction.resolve("context.tsv"));
             InputStream words = Files.newInputStream(prediction.resolve("words.tsv"));
             InputStream rules = Files.newInputStream(prediction.resolve("spellings.tsv"));
             InputStream rare = Files.newInputStream(prediction.resolve("rare.tsv"))) {
            e.load(lex, bi);
            e.loadPrediction(links, words);
            e.loadSpellings(rules);
            e.loadRare(rare);
        }
        // 0.1.46 重新生成“全部”，0.1.47 直接使用现有候选，只需补充分组。
        Method expand;
        try { expand = Engine.class.getDeclaredMethod("expandPrefixes", String.class); }
        catch (NoSuchMethodException old) { expand = Engine.class.getMethod("expand", String.class); }
        e.neural = new Neural(Files.readAllBytes(data.resolve("lm/model.onnx")),
                new String(Files.readAllBytes(data.resolve("lm/vocab.txt")), "UTF-8"));
        try {
            for (int i=0; i<16; i++) e.query(i%2==0 ? "nhao" : "ceshijieguo");
            double[] times = new double[CASES.length];
            int before = e.entryCount();
            for (int i=0; i<CASES.length; i++) {
                e.setContext("");
                e.query(CASES[i]);
                long t = System.nanoTime();
                List<?> groups = (List<?>) expand.invoke(e, CASES[i]);
                times[i] = (System.nanoTime()-t) / 1e6;
                if (groups.isEmpty()) throw new AssertionError(CASES[i]);
            }
            Arrays.sort(times);
            System.out.printf(Locale.ROOT, "%s n=%d median=%.3f ms p90=%.3f ms added=%d%n",
                    expand.getName(), times.length, times[times.length/2], times[times.length*9/10],
                    e.entryCount()-before);
        } finally { e.neural.close(); }
    }
}
