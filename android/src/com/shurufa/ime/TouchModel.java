package com.shurufa.ime;

/**
 * 触摸纠错：把触点判给哪个字母键 = 空间似然（以键中心为均值的高斯）× 语言先验（下一个字母的概率）。
 * 坐标以"键宽"为单位：第 1 行 q 的中心在 (0,0)，第 2 行整体右移 0.5，第 3 行右移 1.5。
 * 点在键中心附近时直接判给该键，只有落在键边缘时先验才会起作用。
 */
public final class TouchModel {
    static final double SIGMA = 0.45, LAMBDA = 0.6, SURE = 0.3;

    public static char decode(double x, double y, float[] prior) {
        char best = 0;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (char c = 'a'; c <= 'z'; c++) {
            float[] p = Engine.keyPos(c);
            double dx = x - p[0], dy = y - p[1];
            double d2 = dx * dx + dy * dy;
            if (d2 < SURE * SURE) return c;
            if (d2 > 1.5 * 1.5) continue;
            double s = -d2 / (2 * SIGMA * SIGMA) + (prior == null ? 0 : LAMBDA * Math.log(prior[c - 'a']));
            if (s > bestScore) { bestScore = s; best = c; }
        }
        return best;
    }
}
