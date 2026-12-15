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
            float room = getWidth() - 24 * dp;
            if (room > 0 && h >= 34 * dp) {
                text.setColor((kb.hintColor() & 0x00FFFFFF) | 0x99000000);
                text.setTextSize(14 * dp);
                float width = text.measureText(label);
                if (hint == null && width > room) {
                    label = I18n.t("手写板");
                    width = text.measureText(label);
                }
                if (width > room) text.setTextSize(text.getTextSize() * room / width);
                c.drawText(label, (getWidth() - text.measureText(label)) / 2, h - 18 * dp, text);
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

    @Override public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                kb.overlayDown();
                cur.clear(); cur.add(x); cur.add(y);
                break;
            case MotionEvent.ACTION_MOVE:
                int m = cur.size();
                if (m >= 2 && Math.hypot(x - cur.get(m - 2), y - cur.get(m - 1)) > 2 * dp) { cur.add(x); cur.add(y); }
                break;
            case MotionEvent.ACTION_UP:
                if (!cur.isEmpty()) {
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
