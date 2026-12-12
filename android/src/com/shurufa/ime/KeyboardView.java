package com.shurufa.ime;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * 键盘 + 候选栏，全部自绘。布局：组字串(18dp) / 候选栏(44dp) / 4 行按键(各 54dp)。
 * 颜色集中在 Theme 里，后续皮肤接口直接替换这组值（对应架构文档中的主题规范）。
 */
public final class KeyboardView extends View {
    public interface Listener {
        void onKey(String code);
        void onCandidate(int index);
    }

    /** 主题：对应 docs/architecture.md 第 6 节的 palette 字段 */
    static final class Theme {
        int bg, key, keyFunc, keyPressed, text, textDim, accent, candHighlight, shadow;
        static Theme of(boolean dark) {
            Theme t = new Theme();
            if (dark) {
                t.bg = 0xFF1C1C1E; t.key = 0xFF3A3A3C; t.keyFunc = 0xFF2C2C2E; t.keyPressed = 0xFF545458;
                t.text = 0xFFF2F2F7; t.textDim = 0xFF8E8E93; t.accent = 0xFF5E9EFF; t.candHighlight = 0x335E9EFF; t.shadow = 0xFF000000;
            } else {
                t.bg = 0xFFF2F3F5; t.key = 0xFFFFFFFF; t.keyFunc = 0xFFD5D8DD; t.keyPressed = 0xFFC7CBD1;
                t.text = 0xFF1C1C1E; t.textDim = 0xFF8A8A8E; t.accent = 0xFF2F6FED; t.candHighlight = 0x1A2F6FED; t.shadow = 0x22000000;
            }
            return t;
        }
    }

    private static final class Key {
        final String label, code; final float weight; final boolean func;
        final RectF rect = new RectF();
        Key(String l, String c, float w, boolean f) { label = l; code = c; weight = w; func = f; }
    }

    private final Listener listener;
    private final float dp;
    private Theme theme;
    private final List<List<Key>> rows = new ArrayList<>();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private String composing = "";
    private List<String> candidates = new ArrayList<>();
    private final ArrayList<RectF> candRects = new ArrayList<>();
    private float candScroll = 0, candContentWidth = 0;
    private String status = "";
    private boolean chinese = true, shift = false;

    private Key pressed = null;
    private float downX, downY, lastX;
    private boolean inCandBar = false, dragging = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable repeat = new Runnable() {
        public void run() {
            if (pressed != null && pressed.code.equals("DEL")) {
                listener.onKey("DEL");
                handler.postDelayed(this, 60);
            }
        }
    };

    private final float composeH, candH, rowH, pad;

    public KeyboardView(Context ctx, Listener l) {
        super(ctx);
        listener = l;
        dp = ctx.getResources().getDisplayMetrics().density;
        composeH = 20 * dp; candH = 44 * dp; rowH = 54 * dp; pad = 3 * dp;
        boolean dark = (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        theme = Theme.of(dark);
        buildRows();
    }

    private void buildRows() {
        rows.clear();
        String[] r = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
        for (int i = 0; i < 3; i++) {
            ArrayList<Key> row = new ArrayList<>();
            if (i == 2) row.add(new Key(chinese ? "分词" : (shift ? "⇧" : "⇪"), chinese ? "SEP" : "SHIFT", 1.5f, true));
            for (char c : r[i].toCharArray()) {
                String s = String.valueOf(c);
                String label = (!chinese && shift) ? s.toUpperCase() : s;
                row.add(new Key(label, label, 1f, false));
            }
            if (i == 2) row.add(new Key("⌫", "DEL", 1.5f, true));
            rows.add(row);
        }
        ArrayList<Key> last = new ArrayList<>();
        last.add(new Key(chinese ? "中" : "En", "LANG", 1.5f, true));
        last.add(new Key(chinese ? "，" : ",", chinese ? "，" : ",", 1f, false));
        last.add(new Key(chinese ? "空格" : "space", "SPACE", 4.5f, false));
        last.add(new Key(chinese ? "。" : ".", chinese ? "。" : ".", 1f, false));
        last.add(new Key("⏎", "ENTER", 2f, true));
        rows.add(last);
        layoutKeys(getWidth());
    }

    public void setChinese(boolean c) { chinese = c; shift = false; buildRows(); invalidate(); }
    public void toggleShift() { shift = !shift; buildRows(); invalidate(); }
    public boolean isShift() { return shift; }

    public void setState(String composing, List<String> cands, String status) {
        this.composing = composing == null ? "" : composing;
        this.candidates = cands == null ? new ArrayList<String>() : cands;
        this.status = status == null ? "" : status;
        candScroll = 0;
        invalidate();
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        int h = (int) (composeH + candH + rowH * 4 + pad * 2);
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) { layoutKeys(w); }

    private void layoutKeys(int w) {
        if (w == 0) return;
        float unit = (w - pad * 2) / 10f;
        float y = composeH + candH + pad;
        for (int i = 0; i < rows.size(); i++) {
            List<Key> row = rows.get(i);
            float total = 0;
            for (Key k : row) total += k.weight;
            float x = pad + (w - pad * 2 - total * unit) / 2f;
            for (Key k : row) {
                k.rect.set(x + pad, y + pad, x + k.weight * unit - pad, y + rowH - pad);
                x += k.weight * unit;
            }
            y += rowH;
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        c.drawColor(theme.bg);
        // 组字串
        textPaint.setColor(theme.textDim);
        textPaint.setTextSize(13 * dp);
        textPaint.setTypeface(Typeface.DEFAULT);
        c.drawText(composing.isEmpty() ? status : composing, 12 * dp, composeH - 4 * dp, textPaint);

        // 候选栏
        candRects.clear();
        textPaint.setTextSize(18 * dp);
        float x = 8 * dp - candScroll;
        float cy = composeH + candH / 2f - (textPaint.descent() + textPaint.ascent()) / 2f;
        for (int i = 0; i < candidates.size(); i++) {
            String s = candidates.get(i);
            float w = textPaint.measureText(s) + 24 * dp;
            RectF r = new RectF(x, composeH + 4 * dp, x + w, composeH + candH - 4 * dp);
            candRects.add(r);
            if (r.right > 0 && r.left < getWidth()) {
                if (i == 0) {
                    paint.setColor(theme.candHighlight);
                    c.drawRoundRect(r, 8 * dp, 8 * dp, paint);
                }
                textPaint.setColor(i == 0 ? theme.accent : theme.text);
                textPaint.setTypeface(i == 0 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                c.drawText(s, x + 12 * dp, cy, textPaint);
            }
            x += w;
        }
        candContentWidth = x + candScroll;

        // 按键
        textPaint.setTypeface(Typeface.DEFAULT);
        for (List<Key> row : rows) {
            for (Key k : row) {
                paint.setColor(theme.shadow);
                RectF sh = new RectF(k.rect.left, k.rect.top + 1.5f * dp, k.rect.right, k.rect.bottom + 1.5f * dp);
                c.drawRoundRect(sh, 7 * dp, 7 * dp, paint);
                paint.setColor(k == pressed ? theme.keyPressed : (k.func ? theme.keyFunc : theme.key));
                c.drawRoundRect(k.rect, 7 * dp, 7 * dp, paint);
                textPaint.setColor(theme.text);
                boolean small = k.label.length() > 1 && !k.label.equals("⌫") && !k.label.equals("⏎");
                textPaint.setTextSize((small ? 14 : 20) * dp);
                float tw = textPaint.measureText(k.label);
                float ty = k.rect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f;
                c.drawText(k.label, k.rect.centerX() - tw / 2f, ty, textPaint);
            }
        }
        // 按键气泡
        if (pressed != null && !pressed.func && pressed.label.length() == 1) {
            RectF b = new RectF(pressed.rect.left - 4 * dp, pressed.rect.top - 52 * dp, pressed.rect.right + 4 * dp, pressed.rect.top - 4 * dp);
            paint.setColor(theme.shadow);
            c.drawRoundRect(new RectF(b.left, b.top + 2 * dp, b.right, b.bottom + 2 * dp), 9 * dp, 9 * dp, paint);
            paint.setColor(theme.key);
            c.drawRoundRect(b, 9 * dp, 9 * dp, paint);
            textPaint.setTextSize(26 * dp);
            textPaint.setColor(theme.text);
            float tw = textPaint.measureText(pressed.label);
            c.drawText(pressed.label, b.centerX() - tw / 2f, b.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f, textPaint);
        }
    }

    private Key keyAt(float x, float y) {
        Key best = null;
        float bd = Float.MAX_VALUE;
        for (List<Key> row : rows) for (Key k : row) {
            if (y < k.rect.top - pad * 2 || y > k.rect.bottom + pad * 2) continue;
            float d = Math.abs(k.rect.centerX() - x);
            if (x >= k.rect.left - pad && x <= k.rect.right + pad) return k;
            if (d < bd) { bd = d; best = k; }
        }
        return best;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = x; downY = y; dragging = false;
                inCandBar = y < composeH + candH;
                if (!inCandBar) {
                    pressed = keyAt(x, y);
                    if (pressed != null) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        if (pressed.code.equals("DEL")) { listener.onKey("DEL"); handler.postDelayed(repeat, 400); }
                    }
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (inCandBar) {
                    if (Math.abs(x - downX) > 8 * dp) dragging = true;
                    if (dragging) {
                        candScroll = Math.max(0, Math.min(candScroll - (x - lastX), Math.max(0, candContentWidth - getWidth() + 16 * dp)));
                        invalidate();
                    }
                    lastX = x;
                } else if (pressed != null && !pressed.code.equals("DEL")) {
                    Key k = keyAt(x, y);
                    if (k != pressed) { pressed = k; invalidate(); }
                }
                return true;
            case MotionEvent.ACTION_UP:
                handler.removeCallbacks(repeat);
                if (inCandBar) {
                    if (!dragging) {
                        for (int i = 0; i < candRects.size(); i++) {
                            if (candRects.get(i).contains(x, y)) { listener.onCandidate(i); break; }
                        }
                    }
                } else if (pressed != null) {
                    Key k = pressed;
                    pressed = null;
                    invalidate();
                    if (!k.code.equals("DEL")) listener.onKey(k.code);
                }
                pressed = null;
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                handler.removeCallbacks(repeat);
                pressed = null;
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }
}
