package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 从固定的公开语料任务提取训练特征。与实际键盘共用召回、完整度判断、拼音对齐和两路打分特征。
 * 不加载用户状态或外部词包。输出仅含数值，不包含上下文、原按键或词条。
 */
public final class IncompleteTraining {
    private static void vector(StringBuilder line, double[] x) {
        for (double value : x) line.append('\t').append((float) value);
    }

    private static boolean extract(Engine e, String row, BufferedWriter out) throws IOException {
        String[] fields = row.split("\t", -1);
        if (fields.length != 5 || !fields[0].equals("cc0-train")) throw new IOException("只接受 CC0 训练集");
        String kind = fields[1], context = fields[2], code = fields[3], target = fields[4];
        if (!e.mayBeIncomplete(code)) return false;
        e.setContext(context);
        List<Engine.Candidate> beam = new ArrayList<>();
        for (Engine.Candidate c : e.query(code, false)) {
            if (!c.isSymbol() && !c.completion) beam.add(c);
            if (beam.size() == e.rerankTop) break;
        }
        IncompleteRanker.Input profile = e.incompleteInput(code, beam);
        if (profile == null) return false;
        boolean omitted = !(kind.equals("full") || kind.equals("edit") || kind.equals("single"));
        int index = -1;
        String[] items = new String[beam.size()];
        for (int i = 0; i < items.length; i++) {
            Engine.Candidate c = beam.get(i);
            items[i] = c.evalText;
            if (c.text.equals(target) && c.consumed == code.length()) index = i;
        }
        StringBuilder line = new StringBuilder();
        line.append(omitted ? 1 : 0).append('\t').append(index);
        vector(line, profile.features);
        // 未召回的目标仍提供完整度标签，但绝不拿错误候选代替目标训练排序。
        if (index >= 0) {
            String left = context.substring(Math.max(0, context.length() - e.nnContextChars));
            Neural.BoundaryScores ends = new Neural.BoundaryScores(items.length, left.length());
            float[] scores = e.neural.scoreBatch(left, items, ends);
            if (scores == null) throw new IOException(e.neural.lastError);
            double scale = Engine.typedScale(items[0].length(), scores[0]);
            for (int i = 0; i < items.length; i++) {
                Engine.Candidate c = beam.get(i);
                double normal = c.score + e.typedAdjustment(c, scores[i], scale);
                line.append('\t').append((float) normal);
                vector(line, c.omitted == 0 ? ZERO : IncompleteRanker.features(e, profile, c, scores[i], ends, i));
            }
        }
        out.write(line.toString());
        out.newLine();
        return true;
    }

    private static final double[] ZERO = new double[IncompleteRanker.RANK];

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("data prediction train.tsv features.tsv");
        Path data = Paths.get(args[0]), prediction = Paths.get(args[1]);
        Engine e = new Engine();
        e.reviewFirst = true;
        try (InputStream lexicon = Files.newInputStream(data.resolve("lexicon.tsv"));
             InputStream bigram = Files.newInputStream(data.resolve("bigram.tsv"));
             InputStream links = Files.newInputStream(prediction.resolve("context.tsv"));
             InputStream terms = Files.newInputStream(prediction.resolve("words.tsv"));
             InputStream rules = Files.newInputStream(prediction.resolve("spellings.tsv"))) {
            e.load(lexicon, bigram);
            e.loadPrediction(links, terms);
            e.loadSpellings(rules);
        }
        int rows = 0, accepted = 0;
        e.neural = new Neural(Files.readAllBytes(data.resolve("lm/model.onnx")),
                new String(Files.readAllBytes(data.resolve("lm/vocab.txt")), StandardCharsets.UTF_8));
        try (BufferedReader input = Files.newBufferedReader(Paths.get(args[2]), StandardCharsets.UTF_8);
             BufferedWriter output = Files.newBufferedWriter(Paths.get(args[3]), StandardCharsets.US_ASCII)) {
            output.write(IncompleteRanker.FORMAT + "\t" + IncompleteRanker.ROUTE + "\t" + IncompleteRanker.RANK);
            output.newLine();
            for (String row; (row = input.readLine()) != null;) {
                if (extract(e, row, output)) accepted++;
                if (++rows % 4000 == 0) System.out.println("inputs=" + rows + " routed=" + accepted);
            }
        } finally {
            e.neural.close();
        }
        System.out.println("complete inputs=" + rows + " routed=" + accepted);
    }
}
