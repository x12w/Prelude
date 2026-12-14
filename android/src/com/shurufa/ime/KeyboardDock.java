package com.shurufa.ime;

import android.content.Context;
import android.view.ViewGroup;

/** 实际输入窗口和试打页共用。键盘子视图就是有效触摸区域，空白不映射到边缘按键。 */
final class KeyboardDock extends ViewGroup {
    private final KeyboardView keys;
    private final float dp;
    private KeyboardSize size;
    private int limit;
    private boolean constrained;

    KeyboardDock(Context context, KeyboardView keys, KeyboardSize size) {
        super(context);
        this.keys = keys;
        this.size = size;
        dp = getResources().getDisplayMetrics().density;
        limit = heightLimit(getResources().getConfiguration().screenHeightDp);
        addView(keys);
        refreshBackground();
    }

    void refreshBackground() { setBackgroundColor(keys.keyboardColor()); }
    boolean constrained() { return constrained; }
    int heightLimit() { return limit; }

    void setSize(KeyboardSize next) {
        if (size.row == next.row && size.width == next.width && size.bottom == next.bottom && size.align == next.align) return;
        size = next;
        requestLayout();
    }

    // 横屏和分屏时给编辑器留一行文字。
    private int heightLimit(int screenDp) {
        return Math.round(Math.max(180, screenDp - 60) * dp);
    }

    void setViewport(int available) {
        if (available <= 0) return;
        int h = heightLimit(Math.round(available / dp));
        if (h != limit) { limit = h; requestLayout(); }
    }

    void setPreviewLimit(int height) {
        if (height > 0 && height != limit) { limit = height; requestLayout(); }
    }

    int desiredHeight() {
        float row = size.rowPixels(keys.keyRows(), dp, limit);
        int h = keys.heightFor(row);
        return h + size.bottomPixels(h, dp, limit);
    }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        int max = MeasureSpec.getMode(hSpec) == MeasureSpec.UNSPECIFIED ? limit : Math.min(limit, MeasureSpec.getSize(hSpec));
        float row = size.rowPixels(keys.keyRows(), dp, max);
        keys.prepareDockedRow(row);
        int h = keys.heightFor(row);
        int bottom = size.bottomPixels(h, dp, max);
        constrained = row + .5f < size.row * dp || bottom < Math.round(size.bottom * dp);
        keys.measure(MeasureSpec.makeMeasureSpec(size.pixelsWide(w, dp), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
        setMeasuredDimension(w, resolveSize(h + bottom, hSpec));
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int w = keys.getMeasuredWidth(), x = size.leftInset(r - l - w);
        keys.layout(x, 0, x + w, keys.getMeasuredHeight());
    }
}
