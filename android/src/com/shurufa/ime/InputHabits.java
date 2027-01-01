package com.shurufa.ime;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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

        Spelling() { }
        Spelling(Spelling earlier) {
            syllables=earlier.syllables;
            omitted=earlier.omitted;
            corrected=earlier.corrected;
            unknown=earlier.unknown;
            nonFirst=earlier.nonFirst;
        }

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
    private final ArrayList<Receipt> edits=new ArrayList<>();

    /** Replay only the later counters after a selection edit. Replacing the
     * aggregate with an older snapshot would erase unrelated choices. */
    final class Receipt {
        private final Runnable increment;
        private double[] before;
        private int count;
        private boolean active=true;

        Receipt(Runnable increment) {
            this.increment=increment;
            if (edits.size()>=128) edits.remove(0);
            edits.add(this);
            apply();
        }

        private void apply() {
            before=values();
            count=events;
            if (active) increment.run();
        }

        boolean change(boolean restore) {
            synchronized (InputHabits.this) {
                int start=edits.indexOf(this);
                if (start<0 || active==restore) return false;
                active=restore;
                setValues(before);
                events=count;
                for (int i=start;i<edits.size();i++) edits.get(i).apply();
                return true;
            }
        }
    }

    synchronized void finishEdits() {
        edits.clear();
        keys.finishEdits();
    }

    synchronized void clearLanguage(boolean english) {
        keys.clearLanguage(english);
        if (english) return;
        edits.clear();
        // enShown/enPicked describe English alternatives in the Chinese candidate bar.
        total=pure=mixed=full=firstPick=corrected=syllables=t9=0;
        emojiShown=emojiPicked=enShown=enPicked=nineSamples=nineOmitted=0;
        events=0;
    }

    private void decay() {
        total *= DECAY; pure *= DECAY; mixed *= DECAY; full *= DECAY; firstPick *= DECAY;
        corrected *= DECAY; syllables *= DECAY; t9 *= DECAY;
        nineSamples *= DECAY; nineOmitted *= DECAY;
    }

    /** 选了一个覆盖整段输入的拼音候选 */
    synchronized Receipt commit(int kind, int rank, boolean wasCorrected, int sylCount, boolean isT9, boolean emojiOffered, boolean enOffered) {
        return new Receipt(new Runnable() { public void run() {
            countChoice(kind,rank,wasCorrected,sylCount,isT9,emojiOffered,enOffered);
        } });
    }

    private void countChoice(int kind,int rank,boolean wasCorrected,int sylCount,boolean isT9,boolean emojiOffered,boolean enOffered) {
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

    synchronized Receipt pickedEmoji() {
        return new Receipt(new Runnable() { public void run() {
            emojiShown=emojiShown*DECAY+1; emojiPicked=emojiPicked*DECAY+1; events++;
        } });
    }
    synchronized Receipt pickedEnglish() {
        return new Receipt(new Runnable() { public void run() {
            enShown=enShown*DECAY+1; enPicked=enPicked*DECAY+1; events++;
        } });
    }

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

    // A mixed abbreviation often starts with a full syllable. Only a
    // preference for pure initials justifies expecting another onset now.
    synchronized double initialKeyPreference() {
        if (!confident() || pure + mixed + full < MIN_EVENTS * .8 || pure < 5) return 0;
        return clamp((pureShare() - .15) / .50, 0, 1);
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

    private static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }

    // —— 读写：只有计数 ——
    private static final String[] KEYS = {"total", "pure", "mixed", "full", "firstPick", "corrected", "syllables", "t9",
            "emojiShown", "emojiPicked", "enShown", "enPicked", "nineSamples", "nineOmitted"};

    private double[] values() {
        return new double[]{total, pure, mixed, full, firstPick, corrected, syllables, t9, emojiShown, emojiPicked, enShown, enPicked,
                nineSamples, nineOmitted};
    }

    private void setValues(double[] v) {
        total=v[0]; pure=v[1]; mixed=v[2]; full=v[3]; firstPick=v[4]; corrected=v[5];
        syllables=v[6]; t9=v[7]; emojiShown=v[8]; emojiPicked=v[9]; enShown=v[10]; enPicked=v[11];
        nineSamples=Math.min(t9,v[12]); nineOmitted=Math.min(nineSamples,v[13]);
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
        h.setValues(v);
        try { h.events = Math.max(0, Integer.parseInt(p.getProperty("events", "0"))); } catch (NumberFormatException e) { h.events = 0; }
        return h;
    }

    // A reset of one language must preserve unsaved counts for the other.
    // Write the proposed state before changing counts or undo receipts.
    synchronized void saveCleared(File f,boolean english) throws IOException {
        InputHabits next=new InputHabits();
        if (english) {
            next.setValues(values());
            next.events=events;
        }
        Properties counts=new Properties();
        keys.write(counts);
        next.keys.read(counts);
        next.keys.clearLanguage(english);
        next.save(f);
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
