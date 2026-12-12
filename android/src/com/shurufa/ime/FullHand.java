package com.shurufa.ime;

import android.inputmethodservice.InputMethodService;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

/**
 * 全屏手写的窗口布局：根布局 = 透明书写层（HandOverlay）+ 键盘。
 * 书写层高度 = 屏幕高 − 状态栏 − 键盘高；应用只让出键盘高度，书写层覆盖在应用上方并接收触摸。
 */
final class FullHand {
    private final InputMethodService ims;
    private final KeyboardView kb;
    private final LinearLayout root;
    private final HandOverlay overlay;

    FullHand(InputMethodService ims, KeyboardView kb) {
        this.ims = ims;
        this.kb = kb;
        root = new LinearLayout(ims);
        root.setOrientation(LinearLayout.VERTICAL);
        overlay = new HandOverlay(ims, kb);
        overlay.setVisibility(View.GONE);
        root.addView(overlay, new LinearLayout.LayoutParams(-1, 0));
        root.addView(kb, new LinearLayout.LayoutParams(-1, -2));
        kb.setInkListener(new Runnable() { public void run() { overlay.invalidate(); } });
    }

    View root() { return root; }

    void update(boolean secure) {
        boolean on = kb.isFullHand() && !secure;
        int h = 0;
        if (on) {
            DisplayMetrics dm = ims.getResources().getDisplayMetrics();
            int sb = 0, id = ims.getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) sb = ims.getResources().getDimensionPixelSize(id);
            h = Math.max(0, dm.heightPixels - sb - kb.desiredHeight());
        }
        ViewGroup.LayoutParams lp = overlay.getLayoutParams();
        if (lp.height != h) { lp.height = h; overlay.setLayoutParams(lp); }
        overlay.setVisibility(on ? View.VISIBLE : View.GONE);
        overlay.invalidate();
    }

    void insets(InputMethodService.Insets out) {
        if (overlay.getVisibility() != View.VISIBLE || overlay.getHeight() == 0) return;
        int[] loc = new int[2];
        kb.getLocationInWindow(loc);
        out.contentTopInsets = loc[1];
        out.visibleTopInsets = loc[1];
        out.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_FRAME;
    }
}
