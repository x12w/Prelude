package com.shurufa.ime;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Properties;

/**
 * 输入习惯引擎：只统计次数（不存任何文字），按指数衰减（约 140 次上屏减半），据此微调预测：
 * 常用简拼/缺省输入 → 提高声母对齐候选的权重，正常全拼仍保持原有排序。
 * 常选纠错候选 → 纠错更积极；常点/从不点表情、英文候选 → 调整它们在候选中的位置。
 * 密码框、隐私模式、关闭学习时不记录。
 */
final class InputHabits {
    final KeyCounts keys = new KeyCounts();
    static final double DECAY = 0.995;
    static final int MIN_EVENTS = 30;          // 少于这么多次上屏时不调整
    static final int KIND_PURE = 0, KIND_MIXED = 1, KIND_FULL = 2, KIND_UNKNOWN = 3;

    /** 一次上屏可以分几次选词，只传递音节计数，不保留按键或文字。 */
    static final class Spelling {
        int syllables, omitted;
        boolean corrected, unknown, nonFirst;

        void add(String raw, String reading, boolean correction, boolean completion, int rank) {
            add(raw,reading,correction,completion,rank,false);
        }

        void add(String raw, String reading, boolean correction, boolean completion, int rank, boolean nine) {
            String[] parts = reading.split("'");
            syllables += parts.length;
            corrected |= correction;
            nonFirst |= rank != 0;
            if (correction || completion || reading.isEmpty()) { unknown = true; return; }
            int matched = WordPack.initialCount(raw, parts, false, nine);
            if (matched < 0) unknown = true;
            else omitted += matched;
        }

        int kind() {
            if (unknown || syllables == 0) return KIND_UNKNOWN;
            if (omitted == 0) return KIND_FULL;
            return omitted == syllables ? KIND_PURE : KIND_MIXED;
        }
    }

    double total, pure, mixed, full, firstPick, corrected, syllables, t9;
    double emojiShown, emojiPicked, enShown, enPicked;
    double nineSamples, nineOmitted;
    int events;   // 未衰减的累计次数（只用于显示）

    private void decay() {
        total *= DECAY; pure *= DECAY; mixed *= DECAY; full *= DECAY; firstPick *= DECAY;
        corrected *= DECAY; syllables *= DECAY; t9 *= DECAY;
        nineSamples *= DECAY; nineOmitted *= DECAY;
    }

    /** 选了一个覆盖整段输入的拼音候选 */
    synchronized void commit(int kind, int rank, boolean wasCorrected, int sylCount, boolean isT9, boolean emojiOffered, boolean enOffered) {
        decay();
        total += 1;
        if (!isT9) {
            if (kind == KIND_PURE) pure += 1;
            else if (kind == KIND_MIXED) mixed += 1;
            else if (kind == KIND_FULL) full += 1;
        } else {
            t9 += 1;
            if (kind != KIND_UNKNOWN) {
                nineSamples += 1;
                if (kind != KIND_FULL) nineOmitted += 1;
            }
        }
        if (rank == 0) firstPick += 1;
        if (wasCorrected) corrected += 1;
        syllables += Math.max(1, sylCount);
        if (emojiOffered) { emojiShown = emojiShown * DECAY + 1; emojiPicked *= DECAY; }
        if (enOffered) { enShown = enShown * DECAY + 1; enPicked *= DECAY; }
        events++;
    }

    synchronized void pickedEmoji() { emojiShown = emojiShown * DECAY + 1; emojiPicked = emojiPicked * DECAY + 1; events++; }
    synchronized void pickedEnglish() { enShown = enShown * DECAY + 1; enPicked = enPicked * DECAY + 1; events++; }

    boolean confident() { return total >= MIN_EVENTS * 0.8 && events >= MIN_EVENTS; }

    /** 全键里简拼（纯声母 + 混合缺省）占比 */
    double abbrevShare() {
        double q = pure + mixed + full;
        return q <= 0 ? 0 : (pure + mixed) / q;
    }

    double pureShare() {
        double q = pure + mixed + full;
        return q <= 0 ? 0 : pure / q;
    }

    /** 样本不足或偶尔省略时不动排序，随着近期占比连续增加，恢复全拼后自然回落。 */
    synchronized double initialPreference() {
        if (!confident() || pure + mixed + full < MIN_EVENTS * 0.8 || pure + mixed < 5) return 0;
        return clamp((abbrevShare() - 0.15) / 0.50, 0, 1);
    }

    synchronized double ninePreference() {
        if (!confident() || nineSamples < MIN_EVENTS * .8 || nineOmitted < 5) return 0;
        return clamp((nineOmitted/nineSamples - .15)/.50, 0, 1);
    }

    /** 纠错罚分调整：常选纠错候选时纠错更积极（最多 −1.5） */
    synchronized double fuzzyDelta() {
        if (!confident()) return 0;
        double rate = corrected / total;
        return rate > 0.06 ? -clamp((rate - 0.06) * 15, 0, 1.5) : 0;
    }

    /** 表情排序罚分（默认 1.6）：常点表情的人更靠前，从不点的人更靠后 */
    double emojiPenalty(double base) {
        if (emojiShown < 20) return base;
        double rate = emojiPicked / emojiShown;
        return base - clamp((rate - 0.05) * 8, -0.8, 1.0);
    }

    /** 英文候选位置偏移：−1 前移一位，+1 后移一位 */
    int englishShift() {
        if (enShown < 20) return 0;
        double rate = enPicked / enShown;
        return rate > 0.15 ? -1 : rate < 0.02 ? 1 : 0;
    }

    double avgSyllables() { return total <= 0 ? 0 : syllables / total; }

    String describe() {
        if (events == 0) return "还没有统计数据，打字一段时间后显示";
        StringBuilder b = new StringBuilder();
        double q = pure + mixed + full;
        if (q >= 1) {
            b.append(String.format(Locale.ROOT, "全拼 %d%% · 混拼 %d%% · 纯声母 %d%%",
                    Math.round(100 * full / q), Math.round(100 * mixed / q), Math.round(100 * pure / q)));
        }
        if (t9 >= 1 && total > 0) b.append(b.length() > 0 ? "\n" : "").append(String.format(Locale.ROOT, "九键 %d%%", Math.round(100 * t9 / total)));
        if (total > 0) b.append(b.length() > 0 ? "\n" : "").append(String.format(Locale.ROOT, "首选命中 %d%% · 平均每次 %.1f 个音节",
                Math.round(100 * firstPick / total), avgSyllables()));
        if (!confident()) {
            if (b.length() > 0) b.append("\n");
            b.append("正在积累拼音样本，暂用默认拼音排序");
        } else {
            if (initialPreference() > 0) b.append("\n常用简拼，优先显示声母匹配的候选");
            else if (q < MIN_EVENTS * 0.8) b.append("\n全键拼音样本还不够，保持默认排序");
            else b.append("\n保持默认拼音排序");
            if (ninePreference()>0) b.append("\n九键常用简拼，提高省略韵母的候选权重");
            if (fuzzyDelta() < -0.1) b.append(" · 纠错更积极");
            int en = englishShift();
            if (en < 0) b.append(" · 英文候选前移");
            else if (en > 0) b.append(" · 英文候选后移");
            if (emojiShown >= 20) {
                double p = emojiPenalty(1.6);
                if (p < 1.4) b.append(" · 表情更靠前");
                else if (p > 1.8) b.append(" · 表情更靠后");
            }
        }
        return b.toString();
    }

    private static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }

    // —— 读写：只有计数 ——
    private static final String[] KEYS = {"total", "pure", "mixed", "full", "firstPick", "corrected", "syllables", "t9",
            "emojiShown", "emojiPicked", "enShown", "enPicked", "nineSamples", "nineOmitted"};

    private double[] values() {
        return new double[]{total, pure, mixed, full, firstPick, corrected, syllables, t9, emojiShown, emojiPicked, enShown, enPicked,
                nineSamples, nineOmitted};
    }

    static InputHabits load(File f) {
        InputHabits h = new InputHabits();
        if (f == null || !f.exists()) return h;
        Properties p = new Properties();
        try (InputStreamReader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8)) { p.load(r); }
        catch (IOException | IllegalArgumentException e) { return h; }
        h.keys.read(p);
        double[] v = new double[KEYS.length];
        for (int i = 0; i < KEYS.length; i++) {
            try { v[i] = Math.max(0, Double.parseDouble(p.getProperty(KEYS[i], "0"))); } catch (NumberFormatException e) { v[i] = 0; }
            if (Double.isNaN(v[i]) || Double.isInfinite(v[i])) v[i] = 0;
        }
        h.total = v[0]; h.pure = v[1]; h.mixed = v[2]; h.full = v[3]; h.firstPick = v[4]; h.corrected = v[5];
        h.syllables = v[6]; h.t9 = v[7]; h.emojiShown = v[8]; h.emojiPicked = v[9]; h.enShown = v[10]; h.enPicked = v[11];
        h.nineSamples = Math.min(h.t9,v[12]); h.nineOmitted = Math.min(h.nineSamples,v[13]);
        try { h.events = Math.max(0, Integer.parseInt(p.getProperty("events", "0"))); } catch (NumberFormatException e) { h.events = 0; }
        return h;
    }

    void save(File f) throws IOException {
        Properties p = new Properties();
        keys.write(p);
        double[] v;
        int count;
        synchronized (this) {
            v = values();
            count = events;
        }
        for (int i = 0; i < KEYS.length; i++) p.setProperty(KEYS[i], String.format(Locale.ROOT, "%.4f", v[i]));
        p.setProperty("events", String.valueOf(count));
        File tmp = new File(f.getPath() + ".tmp");
        try (OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) { p.store(w, null); }
        if (!tmp.renameTo(f)) throw new IOException("save habits");
    }
}
