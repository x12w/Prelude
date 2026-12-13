package com.shurufa.ime;

/**
 * 触摸纠错：把触点判给哪个字母键 = 空间似然（以键中心为均值的高斯）× 语言先验（下一个字母的概率）。
 * 坐标以"键宽"为单位：第 1 行 q 的中心在 (0,0)，第 2 行整体右移 0.5，第 3 行右移 1.5。
 * 点在键中心附近时直接判给该键，只有落在键边缘时先验才会起作用。
 */
public final class TouchModel {
    static final double SIGMA = 0.45, LAMBDA = 0.6, SURE = 0.3;
    /** 下一个键概率低于这个值时，键中心的"必中区"也让位给概率高的邻键（等于放大高概率键的判定区） */
    static final double SURE_FLOOR = 0.02;
    /** 个人触点偏移（单位：键宽/行高）：有人习惯按偏下、偏右，按实际落点慢慢学，最多 ±0.35 */
    static volatile double offsetX, offsetY;
    static final double OFFSET_RATE = 0.02, OFFSET_MAX = 0.35;

    /** 先扣掉个人偏移再判定 */
    public static char decodeAdjusted(double x, double y, float[] prior) {
        return decode(x - offsetX, y - offsetY, prior);
    }

    /** 判定出 c 后学习偏移：只用离键中心不远（0.6 键宽内）的触点，纠错改判的不学 */
    public static boolean learn(double x, double y, char c) {
        float[] p = Engine.keyPos(c);
        if (p == null) return false;
        double rx = x - p[0], ry = y - p[1];
        double ex = rx - offsetX, ey = ry - offsetY;
        if (ex * ex + ey * ey >= 0.36) return false;
        offsetX = clamp(offsetX + OFFSET_RATE * (rx - offsetX));
        offsetY = clamp(offsetY + OFFSET_RATE * (ry - offsetY));
        return true;
    }

    private static double clamp(double v) { return Math.max(-OFFSET_MAX, Math.min(OFFSET_MAX, v)); }

    public static char decode(double x, double y, float[] prior) {
        char best = 0;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (char c = 'a'; c <= 'z'; c++) {
            float[] p = Engine.keyPos(c);
            double dx = x - p[0], dy = y - p[1];
            double d2 = dx * dx + dy * dy;
            if (d2 < SURE * SURE && (prior == null || prior[c - 'a'] >= SURE_FLOOR)) return c;
            if (d2 > 1.5 * 1.5) continue;
            double s = -d2 / (2 * SIGMA * SIGMA) + (prior == null ? 0 : LAMBDA * Math.log(prior[c - 'a']));
            if (s > bestScore) { bestScore = s; best = c; }
        }
        return best;
    }
}
