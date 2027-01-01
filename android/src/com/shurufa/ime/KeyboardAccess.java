package com.shurufa.ime;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Bundle;
import android.util.SparseArray;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.Button;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Virtual controls for one drawn keyboard. No input connection, learning,
 * document or clipboard access. A node exists only while the corresponding
 * item is visible. Old IDs are never reassigned to a different action.
 */
@SuppressWarnings("deprecation") // obtain() and parent bounds support API 26.
final class KeyboardAccess extends AccessibilityNodeProvider {
    interface Surface {
        void describe(KeyboardAccess tree);
    }

    private static final int NONE = Integer.MIN_VALUE;
    private final View view;
    private final Surface surface;
    private final AccessibilityManager manager;
    private final int[] origin = new int[2];
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final SparseArray<Item> byId = new SparseArray<>();
    private LinkedHashMap<String, Item> items = new LinkedHashMap<>();
    private LinkedHashMap<String, Item> building;
    private int sequence, focused = NONE, hovered = NONE;

    private static final class Item {
        final int id;
        final String label;
        final Rect bounds;
        final Runnable tap, hold;

        Item(int id, String label, Rect bounds, Runnable tap, Runnable hold) {
            this.id = id;
            this.label = label;
            this.bounds = bounds;
            this.tap = tap;
            this.hold = hold;
        }
    }

    KeyboardAccess(View view, Surface surface) {
        this.view = view;
        this.surface = surface;
        manager = view.getContext().getSystemService(AccessibilityManager.class);
        ring.setStyle(Paint.Style.STROKE);
    }

    void add(String token, String label, RectF rect, Runnable tap) {
        add(token, label, rect, tap, null);
    }

    void add(String token, String label, RectF rect, Runnable tap, Runnable hold) {
        if (label == null || label.isEmpty() || rect.isEmpty() || building.containsKey(token)) return;
        Rect bounds = new Rect();
        rect.roundOut(bounds);
        if (!bounds.intersect(0, 0, view.getWidth(), view.getHeight())) return;
        Item previous = items.get(token);
        int id = previous == null ? ++sequence : previous.id;
        building.put(token, new Item(id, label, bounds, tap, hold));
    }

    private boolean refresh() {
        if (building != null) return false;
        building = new LinkedHashMap<>();
        surface.describe(this);
        boolean changed = building.size() != items.size();
        byId.clear();
        for (String key : building.keySet()) {
            Item item = building.get(key), old = items.get(key);
            byId.put(item.id, item);
            if (old == null || !old.label.equals(item.label) || !old.bounds.equals(item.bounds)
                    || (old.hold == null) != (item.hold == null)) changed = true;
        }
        items = building;
        building = null;
        if (byId.get(hovered) == null) hovered = NONE;
        if (focused != NONE && byId.get(focused) == null) {
            int old = focused;
            focused = NONE;
            event(old, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED);
        }
        return changed;
    }

    void reset() {
        items.clear();
        byId.clear();
        int old = focused;
        focused = hovered = NONE;
        if (old != NONE) event(old, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED);
        event(HOST_VIEW_ID, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
    }

    void draw(Canvas canvas, float dp) {
        if (manager == null || !manager.isEnabled()) {
            if (byId.size() > 0) reset();
            return;
        }
        if (refresh()) event(HOST_VIEW_ID, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        Item item = byId.get(focused);
        if (item == null) return;
        RectF box = new RectF(item.bounds);
        box.inset(2*dp, 2*dp);
        ring.setColor(0xffffffff);
        ring.setStrokeWidth(4*dp);
        canvas.drawRoundRect(box, 6*dp, 6*dp, ring);
        ring.setColor(0xff185abc);
        ring.setStrokeWidth(2*dp);
        canvas.drawRoundRect(box, 6*dp, 6*dp, ring);
    }

    private void event(int id, int type) {
        ViewParent parent = view.getParent();
        if (parent == null || manager == null || !manager.isEnabled()) return;
        AccessibilityEvent event = AccessibilityEvent.obtain(type);
        if (id == HOST_VIEW_ID) {
            event.setSource(view);
            event.setContentChangeTypes(AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE);
        } else {
            event.setSource(view, id);
            event.setClassName(Button.class.getName());
        }
        event.setPackageName(view.getContext().getPackageName());
        event.setEnabled(view.isEnabled());
        // Do not put the input or candidate into the event payload.
        parent.requestSendAccessibilityEvent(view, event);
    }

    @Override public AccessibilityNodeInfo createAccessibilityNodeInfo(int id) {
        if (id == HOST_VIEW_ID) {
            refresh();
            AccessibilityNodeInfo root = AccessibilityNodeInfo.obtain(view);
            view.onInitializeAccessibilityNodeInfo(root);
            for (Item item : items.values()) root.addChild(view, item.id);
            return root;
        }
        Item item = byId.get(id);
        if (item == null) return null;
        AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain();
        info.setSource(view, id);
        info.setParent(view);
        info.setClassName(Button.class.getName());
        info.setPackageName(view.getContext().getPackageName());
        info.setContentDescription(item.label);
        info.setBoundsInParent(item.bounds);
        Rect screen = new Rect(item.bounds);
        view.getLocationOnScreen(origin);
        screen.offset(origin[0], origin[1]);
        info.setBoundsInScreen(screen);
        info.setEnabled(view.isEnabled());
        info.setVisibleToUser(view.isShown() && view.getWindowVisibility() == View.VISIBLE);
        info.setClickable(true);
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
        if (item.hold != null) {
            info.setLongClickable(true);
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK);
        }
        info.setAccessibilityFocused(id == focused);
        info.addAction(id == focused ? AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
                : AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS);
        return info;
    }

    @Override public AccessibilityNodeInfo findFocus(int kind) {
        return kind == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY ? createAccessibilityNodeInfo(focused) : null;
    }

    @Override public List<AccessibilityNodeInfo> findAccessibilityNodeInfosByText(String text, int id) {
        refresh();
        List<AccessibilityNodeInfo> result = new ArrayList<>();
        for (Item item : items.values()) {
            if ((id == HOST_VIEW_ID || item.id == id) && item.label.contains(text))
                result.add(createAccessibilityNodeInfo(item.id));
        }
        return result;
    }

    @Override public boolean performAction(int id, int action, Bundle args) {
        if (id == HOST_VIEW_ID) return view.performAccessibilityAction(action, args);
        if (!view.isEnabled() || !view.isShown() || view.getWindowVisibility()!=View.VISIBLE) return false;
        // The candidate list or layout may have changed since the last draw.
        refresh();
        Item item = byId.get(id);
        if (item == null) return false;
        switch (action) {
            case AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS:
                if (focused == id) return false;
                if (focused != NONE) event(focused, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED);
                focused = id;
                view.invalidate();
                event(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED);
                return true;
            case AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS:
                if (focused != id) return false;
                focused = NONE;
                view.invalidate();
                event(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED);
                return true;
            case AccessibilityNodeInfo.ACTION_CLICK:
            case AccessibilityNodeInfo.ACTION_LONG_CLICK:
                boolean hold = action == AccessibilityNodeInfo.ACTION_LONG_CLICK;
                Runnable run = hold ? item.hold : item.tap;
                if (run == null) return false;
                run.run();
                event(id, hold ? AccessibilityEvent.TYPE_VIEW_LONG_CLICKED : AccessibilityEvent.TYPE_VIEW_CLICKED);
                return true;
            default: return false;
        }
    }

    boolean hover(MotionEvent e) {
        if (manager == null || !manager.isTouchExplorationEnabled()) return false;
        int next = NONE;
        if (e.getActionMasked() != MotionEvent.ACTION_HOVER_EXIT) {
            refresh();
            for (Item item : items.values()) {
                if (item.bounds.contains((int)e.getX(), (int)e.getY())) { next = item.id; break; }
            }
        }
        int old = hovered;
        if (old == next) return next != NONE;
        hovered = next;
        if (next != NONE) event(next, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER);
        if (old != NONE) event(old, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT);
        return true;
    }
}
