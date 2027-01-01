package com.shurufa.ime;

/**
 * 触摸纠错：把触点判给哪个字母键 = 空间似然（以键中心为均值的高斯）× 语言先验（下一个字母的概率）。
 * 坐标以"键宽"为单位：第 1 行 q 的中心在 (0,0)，第 2 行整体右移 0.5，第 3 行右移 1.5。
 * 点在键中心附近时直接判给该键，只有落在键边缘时先验才会起作用。
 */
public final class TouchModel {
    static final double SIGMA = 0.45, LAMBDA = 0.6, SURE = 0.3;
    /** 触点空间标准差以当前键的宽高为单位。平滑极端概率，避免冷门键失去边缘。 */
    static double edgeScore(double x, double y, float prior, boolean english, boolean nine) {
        double spread = english ? .30 : .25;
        return -(x*x + y*y)/(2*spread*spread) + Math.log((nine ? .005 : .001) + Math.max(0, prior));
    }

    /** 个人触点偏移（单位：键宽/行高）：有人习惯按偏下、偏右，按实际落点慢慢学，最多 ±0.35 */
    // An instance belongs to one keyboard. Scratch keyboards and other languages
    // never share the in-memory calibration.
    double offsetX, offsetY;
    static final double OFFSET_RATE = 0.02, OFFSET_MAX = 0.35;

    /** 先扣掉个人偏移再判定 */
    public char decodeAdjusted(double x, double y, float[] prior) {
        return decode(x - offsetX, y - offsetY, prior);
    }

    /** 判定出 c 后学习偏移：只用离键中心不远（0.6 键宽内）的触点，纠错改判的不学 */
    public boolean learn(double x, double y, char c) {
        KeyGeometry.Center p = KeyGeometry.center(c);
        if (p == null) return false;
        double rx = x - p.x, ry = y - p.y;
        return learnRelative(rx, ry);
    }

    boolean learnRelative(double rx, double ry) {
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
            KeyGeometry.Center p = KeyGeometry.center(c);
            double dx = x - p.x, dy = y - p.y;
            double d2 = dx * dx + dy * dy;
            if (d2 < SURE * SURE) return c;
            if (d2 > 1.5 * 1.5) continue;
            double s = -d2 / (2 * SIGMA * SIGMA) + (prior == null ? 0 : LAMBDA * Math.log(prior[c - 'a']));
            if (s > bestScore) { bestScore = s; best = c; }
        }
        return best;
    }
}
