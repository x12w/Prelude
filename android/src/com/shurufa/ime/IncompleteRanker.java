package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 完整度分类 + 非完整拼音条件排序。小模型只接收数字，复用通用模型的一次批量前向。
 * 特征顺序同时供离线训练使用。改变含义、次序或缩放时须升级格式并重新训练。
 */
final class IncompleteRanker {
    static final String FORMAT = "PreludeIncomplete1";
    static final int ROUTE = 11, RANK = 20;
    private final double[] route, rank;
    private final boolean hardSwitch;

    private IncompleteRanker(double[] route, double[] rank, boolean hardSwitch) {
        this.route = route;
        this.rank = rank;
        this.hardSwitch = hardSwitch;
    }

    // 仅由应用内置资源加载。硬切换仅用于桌面端做同权重对照。
    static IncompleteRanker read(InputStream in, boolean hardSwitch) throws IOException {
        BufferedReader lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII));
        if (!FORMAT.equals(lines.readLine())) throw new IOException("简拼模型版本不匹配");
        double[] route = row(lines.readLine(), "route", ROUTE);
        double[] rank = row(lines.readLine(), "rank", RANK);
        if (lines.readLine() != null) throw new IOException("简拼模型有多余行");
        return new IncompleteRanker(route, rank, hardSwitch);
    }

    private static double[] row(String line, String name, int count) throws IOException {
        String[] cols = line == null ? new String[0] : line.split("\t", -1);
        if (cols.length != count + 1 || !name.equals(cols[0])) throw new IOException("简拼模型参数数目错误");
        double[] weights = new double[count];
        for (int i = 0; i < count; i++) {
            try { weights[i] = Double.parseDouble(cols[i + 1]); }
            catch (NumberFormatException bad) { throw new IOException("简拼模型参数损坏", bad); }
            if (!Double.isFinite(weights[i]) || Math.abs(weights[i]) > 16)
                throw new IOException("简拼模型参数越界");
        }
        return weights;
    }

    // 与候选一起传到第二阶段，不依赖下一次输入的原码、上下文或习惯。
    static final class Input {
        final double[] features;
        final boolean pure, blank, tail, trailing;
        final int leading;
        final double habit;

        boolean keepFirst() { return blank && pure && leading <= 2; }

        Input(String code, boolean tail, boolean blank, int matches, int leading,
              double gap, boolean trailing, double habit) {
            int vowels = 0;
            for (int i = 0; i < code.length(); i++) if ("aeiouv".indexOf(code.charAt(i)) >= 0) vowels++;
            this.pure = Engine.isPureInitials(code);
            this.blank = blank;
            this.tail = tail;
            this.trailing = trailing;
            this.leading = leading;
            this.habit = habit;
            features = new double[] {
                1, pure ? 1 : 0, tail ? 1 : 0, code.indexOf('\'') >= 0 ? 1 : 0,
                Math.min(code.length()-2, 5), Math.min(matches, 8), leading == 0 ? 0 : 1,
                Math.min(7, Math.max(0, gap)), blank ? 1 : 0, trailing ? 1 : 0, Math.min(vowels, 5)
            };
        }
    }

    private static double dot(double[] weights, double[] x) {
        double sum = 0;
        for (int i = 0; i < weights.length; i++) sum += weights[i] * x[i];
        return sum;
    }

    private static double clip(double x, double bound) { return Math.max(-bound, Math.min(bound, x)); }

    double weight(Input in) {
        // 尾音前缀的证据弱于首选纠错。例如 qtia 可由 qita 交换相邻两键得到。
        if (in.leading == 0 && in.trailing) return 0;
        double p = 1 / (1 + Math.exp(-dot(route, in.features)));
        p += .5 * in.habit * p * (1 - p);
        if (hardSwitch) p = p >= .5 ? 1 : 0;
        if (in.blank && in.leading == 0) p *= in.habit;
        return p * (in.blank ? .20 : .95);
    }

    static double[] features(Engine engine, Input in, Engine.Candidate c, double neural,
                             Neural.BoundaryScores ends, int index) {
        int len = c.text.length(), entries = c.entries.length;
        double lm = c.lmPart, d = clip(neural - lm, 7);
        double uni = engine.unigram(c.text), hint = engine.contextBonus(c.text, lm);
        double first = engine.unigram(c.text.substring(0, 1));
        double last = engine.unigram(c.text.substring(len - 1));
        double head = ends.first[index];
        return new double[] {
            // 词频、语言模型、解码路径与声母对齐方式。
            1, entries == 1 ? 1 : 0, clip(lm + 10 + 2 * (len - 2), 5), d,
            clip(neural / len + 6, 5), clip(c.score - lm + 1, 5),
            clip(entries - 1, 5), clip(Math.max(0, c.omitted) - 1, 5),
            hint, entries == 1 ? Math.max(0, lm - uni) : 0,
            clip(first + 8, 5), clip(last + 8, 5), in.tail ? 1 : 0, in.blank ? d : 0,
            // 首字和末字相对各自的常见程度提升了多少，以及首字之后的平均分。
            clip(head - first, 6), clip(ends.last[index] - last, 6),
            clip((neural - head) / (len - 1) + 5, 5), clip(head + 6, 5),
            ends.contextChars == 1 ? d : 0, ends.contextChars >= 5 ? d : 0
        };
    }

    // 专用分数 = 通用分数 + 训练得到的修正量。只修正整段匹配，不把词频叠加两次。
    double adjustment(Input in, Engine.Candidate c, double[] x) {
        double delta = dot(rank, x);
        // 不为多省略一个韵母而拆散本来完整的音节，例如 s+ban 与 s+ba+n。
        if (!in.pure && in.leading > 0 && c.omitted > in.leading)
            delta -= 2 * (c.omitted - in.leading);
        return clip(delta, 6);
    }
}
