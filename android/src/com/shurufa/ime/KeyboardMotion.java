package com.shurufa.ime;

import java.util.Arrays;
import java.util.List;

/** 键盘过渡只影响绘制。候选换字从第一帧起就清晰可读，连续输入不反复启动过渡。 */
final class KeyboardMotion {
    static final int ROW_MS = 94, PANEL_MS = 122, KEY_MS = 82;
    private static final int VISIBLE = 16;
    private final float[] painted = new float[VISIBLE], from = new float[VISIBLE];
    private long lastChange = -1, rowStart = -1;

    static float remaining(long now, long start, int duration, float scale) {
        if (start < 0 || now < start || scale <= 0) return 0;
        float left = 1 - (now - start) / (duration * scale);
        return left > 0 ? left * left * left : 0;
    }

    void reset() {
        Arrays.fill(painted, 0);
        rowStart = lastChange = -1;
    }

    void changed(long now, boolean animate) {
        if (animate && (lastChange < 0 || now - lastChange >= ROW_MS)) {
            System.arraycopy(painted, 0, from, 0, VISIBLE);
            rowStart = now;
        } else if (!animate || now - lastChange > 24) {
            rowStart = -1;
        }
        // 同一次输入的首屏和神经结果通常只相隔一帧。沿用第一次起点。
        lastChange = now;
    }

    float row(long now, float scale) { return remaining(now, rowStart, ROW_MS, scale); }

    float width(int index, float wanted, float dp, float left) {
        if (index >= VISIBLE) return wanted;
        float diff = from[index] - wanted;
        float offset = left == 0 || from[index] == 0 ? 0 : Math.max(-4 * dp, Math.min(9 * dp, diff)) * left;
        return painted[index] = wanted + offset;
    }

    void finishRow(int count) {
        if (count < VISIBLE) Arrays.fill(painted, count, VISIBLE, 0);
    }

    /** 抬手时按按下时屏幕上实际绘制的文字及补全标记查找。若已消失或换码就取消。 */
    static final class Press {
        final String label, hint, code;
        final int index;

        Press(List<String> labels, List<String> hints, String input, int index) {
            this.index = index;
            label = labels.get(index);
            hint = hintAt(hints, index);
            code = input.replace("'", "");
        }

        private static String hintAt(List<String> hints, int i) {
            return hints == null || i >= hints.size() ? "" : hints.get(i);
        }

        private boolean same(List<String> labels, List<String> hints, int i) {
            return i < labels.size() && label.equals(labels.get(i)) && hint.equals(hintAt(hints, i));
        }

        int resolve(List<String> labels, List<String> hints, String input) {
            if (!code.equals(input.replace("'", ""))) return -1;
            if (same(labels, hints, index)) return index;
            for (int i = 0; i < labels.size(); i++) if (same(labels, hints, i)) return i;
            return -1;
        }
    }
}
