package com.shurufa.ime;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 在相同的候选顺序上，成对比较已有词频学习与附加改选权重。每个样本重新开始。 */
public final class ChoiceEval {
    private static List<Engine.Candidate> query(Engine e, String code) {
        e.resetSession("");
        List<Engine.Candidate> fast = e.query(code, false);
        List<Engine.Candidate> ranked = e.rerankCopy(fast);
        return ranked == null ? fast : ranked;
    }

    private static int find(List<Engine.Candidate> cs, String code, String target) {
        for (int i = 0; i < cs.size(); i++) {
            Engine.Candidate c = cs.get(i);
            if (c.text.equals(target) && c.consumed == code.length()
                    && !c.isSymbol() && !c.completion && c.entries.length == 1) return i;
        }
        return -1;
    }

    private static void replay(Engine e, String code, String target, int original,
                               boolean recent, int[] counts, int offset) {
        e.user.clear();
        List<Engine.Candidate> list = query(e, code);
        int index = find(list, code, target);
        if (index != original) throw new AssertionError("different starting ranks");
        for (int n = 0; n < 3 && index >= 0; n++) {
            Engine.SelectResult result = e.select(code, list.get(index), true, recent && index != 0);
            if (!target.equals(result.commit)) throw new AssertionError("failed to commit");
            list = query(e, code);
            index = find(list, code, target);
            if (index == 0) counts[offset + n]++;
        }
    }

    public static void main(String[] args) throws Exception {
        Engine e = PredictionEval.load(args);
        e.recordHistory = e.reviewFirst = false;
        Map<String, int[]> totals = new LinkedHashMap<>();
        for (String row : Files.readAllLines(Paths.get(args[1]))) {
            String[] p = row.split("\t", -1);
            if (!p[0].equals("start") || !p[1].matches("initials|mixed|full|t9")) continue;
            e.t9 = p[1].equals("t9");
            String code = e.t9 ? Engine.toT9(p[3]) : p[3];
            int[] stats = totals.computeIfAbsent(p[1], name -> new int[7]);
            e.user.clear();
            int initial = find(query(e, code), code, p[4]);
            if (initial < 1 || initial >= 10) continue;
            stats[0]++;
            replay(e, code, p[4], initial, false, stats, 1);
            replay(e, code, p[4], initial, true, stats, 4);
        }
        System.out.println("task\tpairs\tbase1\tbase2\tbase3\trecent1\trecent2\trecent3");
        for (Map.Entry<String, int[]> entry : totals.entrySet()) {
            System.out.print(entry.getKey());
            for (int value : entry.getValue()) System.out.print("\t" + value);
            System.out.println();
        }
        if (e.neural.lastError != null) throw new IllegalStateException(e.neural.lastError);
        e.neural.close();
    }
}
