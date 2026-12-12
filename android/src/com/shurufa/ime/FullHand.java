package com.shurufa.ime;

import android.inputmethodservice.InputMethodService;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

/**
 * 全屏手写的窗口布局：根布局 = 透明书写层（HandOverlay）+ 键盘。
 * 书写层高度 = 窗口可见区域（去掉状态栏、导航栏）− 键盘高；应用只让出键盘高度，书写层覆盖在应用上方并接收触摸。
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
        // 窗口延伸到导航栏下面时（部分系统/手势设置），底部让出导航栏高度
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets in) {
                navInset = in.getSystemWindowInsetBottom();
                update(lastSecure);
                return in;
            }
        });
        // 尺寸以窗口实际可见区域为准（不含状态栏和导航栏），布局变化后重新计算
        root.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            public void onGlobalLayout() { update(lastSecure); }
        });
    }

    private int navInset = 0;
    private boolean lastSecure = false;
    private final android.graphics.Rect visible = new android.graphics.Rect();

    View root() { return root; }

    void update(boolean secure) {
        lastSecure = secure;
        boolean on = kb.isFullHand() && !secure;
        int h = 0, padB = 0;
        if (on) {
            int avail;
            if (root.isAttachedToWindow()) {
                root.getWindowVisibleDisplayFrame(visible);   // 屏幕去掉状态栏、导航栏后的区域
                avail = visible.height();
            } else {
                DisplayMetrics dm = ims.getResources().getDisplayMetrics();
                avail = dm.heightPixels - dimen("status_bar_height") - dimen("navigation_bar_height");
            }
            padB = navInset;
            h = Math.max(0, avail - kb.desiredHeight());
        }
        if (root.getPaddingBottom() != padB) root.setPadding(0, 0, 0, padB);
        ViewGroup.LayoutParams lp = overlay.getLayoutParams();
        if (lp.height != h) { lp.height = h; overlay.setLayoutParams(lp); }
        int vis = on ? View.VISIBLE : View.GONE;
        if (overlay.getVisibility() != vis) overlay.setVisibility(vis);
    }

    private int dimen(String name) {
        int id = ims.getResources().getIdentifier(name, "dimen", "android");
        return id > 0 ? ims.getResources().getDimensionPixelSize(id) : 0;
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
