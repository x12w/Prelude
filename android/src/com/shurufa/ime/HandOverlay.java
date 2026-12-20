package com.shurufa.ime;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;

/**
 * 全屏手写的透明书写层：位于键盘上方，覆盖应用界面。
 * 笔画换算到 KeyboardView 坐标（本层底边 = 键盘顶边，所以 y 减去本层高度）后交给键盘统一识别和绘制。
 */
final class HandOverlay extends View {
    private final KeyboardView kb;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ArrayList<Float> cur = new ArrayList<>();
    private final float dp;
    private String hint;

    void setHint(String value) {
        hint = value;
        invalidate();
    }

    HandOverlay(Context c, KeyboardView kb) {
        super(c);
        this.kb = kb;
        dp = c.getResources().getDisplayMetrics().density;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        text.setTextSize(14 * dp);
    }

    @Override protected void onDraw(Canvas c) {
        int h = getHeight();
        stroke.setColor(kb.inkColor());
        stroke.setStrokeWidth(4.5f * dp);
        if (kb.inkStrokes().isEmpty() && cur.isEmpty()) {
            // The IME can outlive a change of UI language. Guide and editor
            // previews provide their own instructions for the smaller pad.
            String label = hint == null ? I18n.t("在整个屏幕上书写") : hint;
            float room = getWidth() - 40 * dp;
            if (!label.isEmpty() && room > 0 && h >= 34 * dp) {
                text.setTextSize(14 * dp);
                float width = text.measureText(label);
                if (hint == null && width > room) {
                    label = I18n.t("手写板");
                    width = text.measureText(label);
                }
                if (width > room) text.setTextSize(text.getTextSize() * room / width);
                // The host can draw text or a photo under the transparent
                // writing surface. Keep the hint readable until pen-down.
                float left = (getWidth() - text.measureText(label)) / 2;
                text.setColor(kb.handHintSurface() | 0xFF000000);
                c.drawRoundRect(left - 11 * dp, h - 33 * dp, getWidth() - left + 11 * dp, h - 6 * dp,
                        13.5f * dp, 13.5f * dp, text);
                text.setColor(kb.handHintText());
                c.drawText(label, left, h - 19.5f * dp - (text.ascent() + text.descent()) / 2, text);
            }
        }
        for (float[] st : kb.inkStrokes()) draw(c, st, h, 0);
        if (cur.size() >= 2) {
            float[] a = new float[cur.size()];
            for (int i = 0; i < a.length; i++) a[i] = cur.get(i);
            draw(c, a, 0, 0);
        }
    }

    private void draw(Canvas c, float[] st, float dy, int unused) {
        Path p = new Path();
        p.moveTo(st[0], st[1] + dy);
        for (int i = 2; i + 1 < st.length; i += 2) p.lineTo(st[i], st[i + 1] + dy);
        if (st.length == 2) p.lineTo(st[0] + 0.5f, st[1] + dy);
        c.drawPath(p, stroke);
    }

    // Android may batch multiple positions in one MOVE or deliver the
    // endpoint of a quick flick only in UP. Preserve both on either surface.
    static void samples(ArrayList<Float> path, MotionEvent event, int pointer,
                        android.graphics.RectF bounds, float dp) {
        if (path.size() < 2) return;
        int n = event.getHistorySize();
        for (int i = 0; i <= n; i++) {
            float x = i < n ? event.getHistoricalX(pointer, i) : event.getX(pointer);
            float y = i < n ? event.getHistoricalY(pointer, i) : event.getY(pointer);
            if (bounds != null) {
                x = Math.max(bounds.left, Math.min(bounds.right, x));
                y = Math.max(bounds.top, Math.min(bounds.bottom, y));
            }
            int m = path.size();
            float dx = x - path.get(m - 2), dy = y - path.get(m - 1);
            float step = (i == n && event.getActionMasked() == MotionEvent.ACTION_UP ? .5f : 2) * dp;
            if (dx * dx + dy * dy > step * step) { path.add(x); path.add(y); }
        }
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                kb.overlayDown();
                cur.clear(); cur.add(x); cur.add(y);
                break;
            case MotionEvent.ACTION_MOVE:
                samples(cur, e, 0, null, dp);
                break;
            case MotionEvent.ACTION_UP:
                if (!cur.isEmpty()) {
                    samples(cur, e, 0, null, dp);
                    float h = getHeight();
                    float[] a = new float[cur.size()];
                    for (int i = 0; i < a.length; i += 2) { a[i] = cur.get(i); a[i + 1] = cur.get(i + 1) - h; }
                    cur.clear();
                    kb.overlayStroke(a);
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                cur.clear();
                break;
        }
        invalidate();
        return true;
    }
}
