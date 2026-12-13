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
 * 常用简拼/缺省输入 → 降低简拼罚分；几乎只打全拼 → 略提高简拼罚分，让精确全拼匹配更靠前；
 * 常选纠错候选 → 纠错更积极；常点/从不点表情、英文候选 → 调整它们在候选中的位置。
 * 密码框、隐私模式、关闭学习时不记录。
 */
final class InputHabits {
    static final double DECAY = 0.995;
    static final int MIN_EVENTS = 30;          // 少于这么多次上屏时不调整
    static final int KIND_PURE = 0, KIND_MIXED = 1, KIND_FULL = 2;

    double total, pure, mixed, full, firstPick, corrected, syllables, t9;
    double emojiShown, emojiPicked, enShown, enPicked;
    int events;   // 未衰减的累计次数（只用于显示）

    private void decay() {
        total *= DECAY; pure *= DECAY; mixed *= DECAY; full *= DECAY; firstPick *= DECAY;
        corrected *= DECAY; syllables *= DECAY; t9 *= DECAY;
    }

    /** 选了一个覆盖整段输入的拼音候选 */
    void commit(int kind, int rank, boolean wasCorrected, int sylCount, boolean isT9, boolean emojiOffered, boolean enOffered) {
        decay();
        total += 1;
        if (!isT9) {
            if (kind == KIND_PURE) pure += 1; else if (kind == KIND_MIXED) mixed += 1; else full += 1;
        } else t9 += 1;
        if (rank == 0) firstPick += 1;
        if (wasCorrected) corrected += 1;
        syllables += Math.max(1, sylCount);
        if (emojiOffered) { emojiShown = emojiShown * DECAY + 1; emojiPicked *= DECAY; }
        if (enOffered) { enShown = enShown * DECAY + 1; enPicked *= DECAY; }
        events++;
    }

    void pickedEmoji() { emojiShown = emojiShown * DECAY + 1; emojiPicked = emojiPicked * DECAY + 1; events++; }
    void pickedEnglish() { enShown = enShown * DECAY + 1; enPicked = enPicked * DECAY + 1; events++; }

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

    /** 加到简拼罚分上的量：常简拼为负（最多 −0.8）；HabEval：首音节全拼+声母 top1 40.0→42.5%，全拼不变 */
    double abbrevDelta() {
        if (!confident() || pure + mixed + full < MIN_EVENTS * 0.6) return 0;
        return clamp((0.15 - abbrevShare()) * 3, -0.8, 0);   // 实测提高罚分对全拼首选无益（88.3%→88.3%），只做降低
    }

    /** 纠错罚分调整：常选纠错候选时纠错更积极（最多 −1.5） */
    double fuzzyDelta() {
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
            b.append(String.format(Locale.ROOT, "全拼 %d%% · 缺省 %d%% · 纯声母 %d%%",
                    Math.round(100 * full / q), Math.round(100 * mixed / q), Math.round(100 * pure / q)));
        }
        if (t9 >= 1 && total > 0) b.append(b.length() > 0 ? "\n" : "").append(String.format(Locale.ROOT, "九键 %d%%", Math.round(100 * t9 / total)));
        if (total > 0) b.append(b.length() > 0 ? "\n" : "").append(String.format(Locale.ROOT, "首选命中 %d%% · 平均每次 %.1f 个音节",
                Math.round(100 * firstPick / total), avgSyllables()));
        if (!confident()) b.append("\n再打 ").append(Math.max(1, MIN_EVENTS - events)).append(" 次后开始按习惯调整");
        else {
            double d = abbrevDelta();
            b.append("\n").append(d < -0.1 ? "习惯缺省输入：简拼候选更靠前" : abbrevShare() < 0.05 ? "习惯完整输入：保持全拼精确匹配优先" : "全拼和简拼混用：保持默认排序");
            if (fuzzyDelta() < -0.1) b.append("；纠错更积极");
            int en = englishShift();
            if (en < 0) b.append("；英文候选前移");
            else if (en > 0) b.append("；英文候选后移");
            if (emojiShown >= 20) {
                double p = emojiPenalty(1.6);
                if (p < 1.4) b.append("；表情更靠前");
                else if (p > 1.8) b.append("；表情更靠后");
            }
        }
        return b.toString();
    }

    private static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }

    // —— 读写：只有计数 ——
    private static final String[] KEYS = {"total", "pure", "mixed", "full", "firstPick", "corrected", "syllables", "t9",
            "emojiShown", "emojiPicked", "enShown", "enPicked"};

    private double[] values() {
        return new double[]{total, pure, mixed, full, firstPick, corrected, syllables, t9, emojiShown, emojiPicked, enShown, enPicked};
    }

    static InputHabits load(File f) {
        InputHabits h = new InputHabits();
        if (f == null || !f.exists()) return h;
        Properties p = new Properties();
        try (InputStreamReader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8)) { p.load(r); }
        catch (IOException e) { return h; }
        double[] v = new double[KEYS.length];
        for (int i = 0; i < KEYS.length; i++) {
            try { v[i] = Math.max(0, Double.parseDouble(p.getProperty(KEYS[i], "0"))); } catch (NumberFormatException e) { v[i] = 0; }
            if (Double.isNaN(v[i]) || Double.isInfinite(v[i])) v[i] = 0;
        }
        h.total = v[0]; h.pure = v[1]; h.mixed = v[2]; h.full = v[3]; h.firstPick = v[4]; h.corrected = v[5];
        h.syllables = v[6]; h.t9 = v[7]; h.emojiShown = v[8]; h.emojiPicked = v[9]; h.enShown = v[10]; h.enPicked = v[11];
        try { h.events = Math.max(0, Integer.parseInt(p.getProperty("events", "0"))); } catch (NumberFormatException e) { h.events = 0; }
        return h;
    }

    void save(File f) throws IOException {
        Properties p = new Properties();
        double[] v = values();
        for (int i = 0; i < KEYS.length; i++) p.setProperty(KEYS[i], String.format(Locale.ROOT, "%.4f", v[i]));
        p.setProperty("events", String.valueOf(events));
        File tmp = new File(f.getPath() + ".tmp");
        try (OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) { p.store(w, null); }
        if (!tmp.renameTo(f)) throw new IOException("save habits");
    }
}
