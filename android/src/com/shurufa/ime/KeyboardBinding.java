package com.shurufa.ime;

import android.view.MotionEvent;

/** View-scoped subscription. A key must keep its identity from pointer-down
 * through release. The old arrangement also survives an unfinished spelling. */
final class KeyboardBinding implements KeyboardExtensions.Listener, Runnable {
    private final KeyboardView view;
    private KeyboardExtensions source;
    private KeyboardExtension layout, style;
    private boolean pending, touching, posted;

    KeyboardBinding(KeyboardView view) { this.view = view; }

    void attach() {
        source = KeyboardExtensions.get(view.getContext());
        source.observe(this);
    }

    void detach() {
        if (source != null) source.detach(this);
        source = null;
        view.removeCallbacks(this);
        pending = posted = touching = false;
    }

    @Override public void changed(KeyboardShelf layouts, KeyboardShelf styles) {
        layout = layouts.active;
        style = styles.active;
        pending = true;
        if (!touching && !view.hasUnfinishedInput()) run();
    }

    void touch(int action) {
        if (action == MotionEvent.ACTION_DOWN) touching = true;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            touching = false;
            schedule();
        }
    }

    void afterFrame() {
        if (pending && !touching && !view.hasUnfinishedInput()) schedule();
    }

    private void schedule() {
        if (pending && !posted) posted = view.post(this);
    }

    @Override public void run() {
        posted = false;
        if (!pending || touching || view.hasUnfinishedInput()) return;
        pending = false;
        view.useExtensions(layout, style);
    }
}
