package com.shurufa.ime;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * 键盘整体自绘。上方 48dp 顶栏：没在打字时是功能按钮，打字时换成拼音 + 候选词。
 * 下方是按键区，或剪贴板面板（同样高度，互相切换）。
 * 颜色集中在 Theme 里，后续皮肤接口直接替换这组值（对应架构文档中的主题规范）。
 */
public final class KeyboardView extends View {
    public interface Listener {
        void onKey(String code);
        void onCandidate(int index);
        void onTool(String tool);
        void onClip(int index);
    }

    static final class Theme {
        int bg, key, keyFunc, keyPressed, text, textDim, accent, candHighlight, shadow, divider;
        static Theme of(boolean dark) {
            Theme t = new Theme();
            if (dark) {
                t.bg = 0xFF1C1C1E; t.key = 0xFF3A3A3C; t.keyFunc = 0xFF2C2C2E; t.keyPressed = 0xFF545458;
                t.text = 0xFFF2F2F7; t.textDim = 0xFF8E8E93; t.accent = 0xFF5E9EFF; t.candHighlight = 0x335E9EFF;
                t.shadow = 0xFF000000; t.divider = 0xFF2C2C2E;
            } else {
                t.bg = 0xFFF0F1F4; t.key = 0xFFFFFFFF; t.keyFunc = 0xFFD8DBE0; t.keyPressed = 0xFFC7CBD1;
                t.text = 0xFF1C1C1E; t.textDim = 0xFF8A8A8E; t.accent = 0xFF2F6FED; t.candHighlight = 0x1A2F6FED;
                t.shadow = 0x1F000000; t.divider = 0xFFE2E4E8;
            }
            return t;
        }
    }

    private static final class Key {
        final String label, code; final float weight; final boolean func;
        final RectF rect = new RectF();
        Key(String l, String c, float w, boolean f) { label = l; code = c; weight = w; func = f; }
    }

    private static final String[] TOOLS = {"clipboard", "privacy", "settings", "hide"};

    private final Listener listener;
    private final float dp;
    private final Theme theme;
    private final List<List<Key>> rows = new ArrayList<>();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private String composing = "";
    private List<String> candidates = new ArrayList<>();
    private final ArrayList<RectF> candRects = new ArrayList<>();
    private final RectF[] toolRects = new RectF[TOOLS.length];
    private float candScroll = 0, candContentWidth = 0;
    private boolean chinese = true, shift = false, privacyOn = false;

    private boolean clipMode = false;
    private List<String> clips = new ArrayList<>();
    private final ArrayList<RectF> clipRects = new ArrayList<>();
    private final RectF clipBack = new RectF(), clipClear = new RectF();
    private float clipScroll = 0, clipContentH = 0;

    private Key pressed = null;
    private int pressedTool = -1;
    private float downX, downY, lastX, lastY;
    private int touchArea = 0; // 1 顶栏 2 按键 3 剪贴板
    private boolean dragging = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable repeat = new Runnable() {
        public void run() {
            if (pressed != null && pressed.code.equals("DEL")) {
                listener.onKey("DEL");
                handler.postDelayed(this, 60);
            }
        }
    };

    private final float barH, rowH, pad;

    public KeyboardView(Context ctx, Listener l) {
        super(ctx);
        listener = l;
        dp = ctx.getResources().getDisplayMetrics().density;
        barH = 48 * dp; rowH = 54 * dp; pad = 3 * dp;
        boolean dark = (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        theme = Theme.of(dark);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        for (int i = 0; i < toolRects.length; i++) toolRects[i] = new RectF();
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
        layout(getWidth());
    }

    public void setChinese(boolean c) { chinese = c; shift = false; buildRows(); invalidate(); }
    public void toggleShift() { shift = !shift; buildRows(); invalidate(); }
    public boolean isShift() { return shift; }
    public void setPrivacy(boolean on) { privacyOn = on; invalidate(); }

    public void setState(String composing, List<String> cands) {
        this.composing = composing == null ? "" : composing;
        this.candidates = cands == null ? new ArrayList<String>() : cands;
        candScroll = 0;
        invalidate();
    }

    public void showClipboard(List<String> items) {
        clips = items;
        clipMode = true;
        clipScroll = 0;
        invalidate();
    }

    public void hideClipboard() { clipMode = false; invalidate(); }
    public boolean isClipboard() { return clipMode; }

    private boolean showingCandidates() { return !composing.isEmpty() || !candidates.isEmpty(); }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        setMeasuredDimension(MeasureSpec.getSize(wSpec), (int) (barH + rowH * 4 + pad * 2));
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) { layout(w); }

    private void layout(int w) {
        if (w == 0) return;
        float unit = (w - pad * 2) / 10f;
        float y = barH + pad;
        for (List<Key> row : rows) {
            float total = 0;
            for (Key k : row) total += k.weight;
            float x = pad + (w - pad * 2 - total * unit) / 2f;
            for (Key k : row) {
                k.rect.set(x + pad, y + pad, x + k.weight * unit - pad, y + rowH - pad);
                x += k.weight * unit;
            }
            y += rowH;
        }
        // 顶栏工具：左侧三个，收起键盘靠右
        float s = 44 * dp;
        for (int i = 0; i < 3; i++) toolRects[i].set(8 * dp + i * (s + 6 * dp), 2 * dp, 8 * dp + i * (s + 6 * dp) + s, barH - 2 * dp);
        toolRects[3].set(w - 8 * dp - s, 2 * dp, w - 8 * dp, barH - 2 * dp);
    }

    private float centerY(RectF r) { return r.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f; }

    @Override
    protected void onDraw(Canvas c) {
        c.drawColor(theme.bg);
        if (showingCandidates()) drawCandidates(c); else drawToolbar(c);
        if (clipMode) drawClipboard(c); else drawKeys(c);
    }

    private void drawToolbar(Canvas c) {
        for (int i = 0; i < TOOLS.length; i++) {
            RectF r = toolRects[i];
            boolean active = (TOOLS[i].equals("privacy") && privacyOn) || (TOOLS[i].equals("clipboard") && clipMode);
            if (i == pressedTool || active) {
                paint.setColor(active ? theme.candHighlight : theme.keyPressed);
                c.drawRoundRect(r, 10 * dp, 10 * dp, paint);
            }
            drawIcon(c, TOOLS[i], r.centerX(), r.centerY(), active ? theme.accent : theme.textDim);
        }
    }

    /** 线性图标，统一 1.8dp 线宽 */
    private void drawIcon(Canvas c, String name, float cx, float cy, int color) {
        stroke.setColor(color);
        stroke.setStrokeWidth(1.8f * dp);
        float u = dp;
        Path p = new Path();
        switch (name) {
            case "clipboard":
                c.drawRoundRect(new RectF(cx - 7 * u, cy - 8 * u, cx + 7 * u, cy + 9 * u), 2.5f * u, 2.5f * u, stroke);
                c.drawRoundRect(new RectF(cx - 3.5f * u, cy - 10 * u, cx + 3.5f * u, cy - 6 * u), 1.5f * u, 1.5f * u, stroke);
                c.drawLine(cx - 3.5f * u, cy - 1 * u, cx + 3.5f * u, cy - 1 * u, stroke);
                c.drawLine(cx - 3.5f * u, cy + 3.5f * u, cx + 1.5f * u, cy + 3.5f * u, stroke);
                break;
            case "privacy":
                c.drawRoundRect(new RectF(cx - 7 * u, cy - 2 * u, cx + 7 * u, cy + 9 * u), 2.5f * u, 2.5f * u, stroke);
                p.moveTo(cx - 4 * u, cy - 2 * u);
                p.lineTo(cx - 4 * u, cy - 5 * u);
                p.arcTo(new RectF(cx - 4 * u, cy - 9 * u, cx + 4 * u, cy - 1 * u), 180, 180);
                p.lineTo(cx + 4 * u, cy - 2 * u);
                c.drawPath(p, stroke);
                c.drawLine(cx, cy + 2.5f * u, cx, cy + 4.5f * u, stroke);
                break;
            case "settings":
                c.drawCircle(cx, cy, 3 * u, stroke);
                for (int k = 0; k < 8; k++) {
                    double a = Math.PI * k / 4;
                    c.drawLine(cx + (float) Math.cos(a) * 6.5f * u, cy + (float) Math.sin(a) * 6.5f * u,
                            cx + (float) Math.cos(a) * 9 * u, cy + (float) Math.sin(a) * 9 * u, stroke);
                }
                c.drawCircle(cx, cy, 6.5f * u, stroke);
                break;
            case "hide":
                p.moveTo(cx - 7 * u, cy - 3 * u);
                p.lineTo(cx, cy + 4 * u);
                p.lineTo(cx + 7 * u, cy - 3 * u);
                c.drawPath(p, stroke);
                break;
        }
    }

    private void drawCandidates(Canvas c) {
        candRects.clear();
        float top = 0;
        if (!composing.isEmpty()) {
            textPaint.setTextSize(12 * dp);
            textPaint.setTypeface(Typeface.DEFAULT);
            textPaint.setColor(theme.textDim);
            c.drawText(composing, 14 * dp, 14 * dp, textPaint);
            top = 12 * dp;
        }
        textPaint.setTextSize(18 * dp);
        float x = 6 * dp - candScroll;
        RectF row = new RectF(0, top + 2 * dp, 0, barH - 2 * dp);
        for (int i = 0; i < candidates.size(); i++) {
            String s = candidates.get(i);
            textPaint.setTypeface(i == 0 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            float w = textPaint.measureText(s) + 22 * dp;
            RectF r = new RectF(x, row.top, x + w, row.bottom);
            candRects.add(r);
            if (r.right > 0 && r.left < getWidth()) {
                if (i == 0) {
                    paint.setColor(theme.candHighlight);
                    c.drawRoundRect(r, 8 * dp, 8 * dp, paint);
                }
                textPaint.setColor(i == 0 ? theme.accent : theme.text);
                c.drawText(s, x + 11 * dp, centerY(r), textPaint);
            }
            x += w;
        }
        candContentWidth = x + candScroll;
    }

    private void drawKeys(Canvas c) {
        textPaint.setTypeface(Typeface.DEFAULT);
        for (List<Key> row : rows) {
            for (Key k : row) {
                paint.setColor(theme.shadow);
                c.drawRoundRect(new RectF(k.rect.left, k.rect.top + 1.2f * dp, k.rect.right, k.rect.bottom + 1.2f * dp), 7 * dp, 7 * dp, paint);
                paint.setColor(k == pressed ? theme.keyPressed : (k.func ? theme.keyFunc : theme.key));
                c.drawRoundRect(k.rect, 7 * dp, 7 * dp, paint);
                textPaint.setColor(theme.text);
                boolean small = k.label.length() > 1 && !k.label.equals("⌫") && !k.label.equals("⏎");
                textPaint.setTextSize((small ? 14 : 20) * dp);
                float tw = textPaint.measureText(k.label);
                c.drawText(k.label, k.rect.centerX() - tw / 2f, centerY(k.rect), textPaint);
            }
        }
        if (pressed != null && !pressed.func && pressed.label.length() == 1) {
            RectF b = new RectF(pressed.rect.left - 4 * dp, pressed.rect.top - 52 * dp, pressed.rect.right + 4 * dp, pressed.rect.top - 4 * dp);
            paint.setColor(theme.shadow);
            c.drawRoundRect(new RectF(b.left, b.top + 2 * dp, b.right, b.bottom + 2 * dp), 9 * dp, 9 * dp, paint);
            paint.setColor(theme.key);
            c.drawRoundRect(b, 9 * dp, 9 * dp, paint);
            textPaint.setTextSize(26 * dp);
            textPaint.setColor(theme.text);
            float tw = textPaint.measureText(pressed.label);
            c.drawText(pressed.label, b.centerX() - tw / 2f, centerY(b), textPaint);
        }
    }

    private void drawClipboard(Canvas c) {
        float top = barH, w = getWidth(), bottom = getHeight();
        float headH = 40 * dp;
        textPaint.setTypeface(Typeface.DEFAULT_BOLD);
        textPaint.setTextSize(15 * dp);
        textPaint.setColor(theme.text);
        clipBack.set(4 * dp, top, 120 * dp, top + headH);
        c.drawText("‹  剪贴板", 14 * dp, centerY(clipBack), textPaint);
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setTextSize(14 * dp);
        textPaint.setColor(clips.isEmpty() ? theme.textDim : theme.accent);
        float tw = textPaint.measureText("清空");
        clipClear.set(w - tw - 28 * dp, top, w - 4 * dp, top + headH);
        c.drawText("清空", w - tw - 16 * dp, centerY(clipClear), textPaint);

        c.save();
        c.clipRect(0, top + headH, w, bottom);
        clipRects.clear();
        float y = top + headH - clipScroll;
        if (clips.isEmpty()) {
            textPaint.setColor(theme.textDim);
            String s = privacyOn ? "隐私模式下不记录剪贴板" : "复制的内容会出现在这里";
            c.drawText(s, (w - textPaint.measureText(s)) / 2f, top + headH + 60 * dp, textPaint);
        }
        textPaint.setTextSize(15 * dp);
        for (String s : clips) {
            RectF r = new RectF(10 * dp, y + 4 * dp, w - 10 * dp, y + 52 * dp);
            clipRects.add(r);
            paint.setColor(theme.key);
            c.drawRoundRect(r, 10 * dp, 10 * dp, paint);
            textPaint.setColor(theme.text);
            String one = s.replace('\n', ' ');
            CharSequence el = TextUtils.ellipsize(one, new android.text.TextPaint(textPaint), r.width() - 28 * dp, TextUtils.TruncateAt.END);
            c.drawText(el.toString(), r.left + 14 * dp, centerY(r), textPaint);
            y += 56 * dp;
        }
        clipContentH = y + clipScroll - (top + headH) + 8 * dp;
        c.restore();
    }

    private Key keyAt(float x, float y) {
        Key best = null;
        float bd = Float.MAX_VALUE;
        for (List<Key> row : rows) for (Key k : row) {
            if (y < k.rect.top - pad * 2 || y > k.rect.bottom + pad * 2) continue;
            if (x >= k.rect.left - pad && x <= k.rect.right + pad) return k;
            float d = Math.abs(k.rect.centerX() - x);
            if (d < bd) { bd = d; best = k; }
        }
        return best;
    }

    private int toolAt(float x, float y) {
        for (int i = 0; i < toolRects.length; i++) if (toolRects[i].contains(x, y)) return i;
        return -1;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = x; downY = lastY = y; dragging = false;
                touchArea = y < barH ? 1 : (clipMode ? 3 : 2);
                if (touchArea == 1 && !showingCandidates()) {
                    pressedTool = toolAt(x, y);
                    invalidate();
                } else if (touchArea == 2) {
                    pressed = keyAt(x, y);
                    if (pressed != null) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        if (pressed.code.equals("DEL")) { listener.onKey("DEL"); handler.postDelayed(repeat, 400); }
                    }
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (Math.abs(x - downX) > 8 * dp || Math.abs(y - downY) > 8 * dp) dragging = true;
                if (touchArea == 1 && showingCandidates() && dragging) {
                    candScroll = Math.max(0, Math.min(candScroll - (x - lastX), Math.max(0, candContentWidth - getWidth() + 16 * dp)));
                    invalidate();
                } else if (touchArea == 3 && dragging) {
                    float max = Math.max(0, clipContentH - (getHeight() - barH - 40 * dp));
                    clipScroll = Math.max(0, Math.min(clipScroll - (y - lastY), max));
                    invalidate();
                } else if (touchArea == 2 && pressed != null && !pressed.code.equals("DEL")) {
                    Key k = keyAt(x, y);
                    if (k != pressed) { pressed = k; invalidate(); }
                }
                lastX = x; lastY = y;
                return true;
            case MotionEvent.ACTION_UP:
                handler.removeCallbacks(repeat);
                if (touchArea == 1) {
                    if (showingCandidates()) {
                        if (!dragging) for (int i = 0; i < candRects.size(); i++) {
                            if (candRects.get(i).contains(x, y)) { listener.onCandidate(i); break; }
                        }
                    } else {
                        int t = toolAt(x, y);
                        if (t >= 0 && t == pressedTool) {
                            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                            listener.onTool(TOOLS[t]);
                        }
                    }
                } else if (touchArea == 3 && !dragging) {
                    if (clipBack.contains(x, y)) listener.onTool("clipboard");
                    else if (clipClear.contains(x, y)) listener.onTool("clip_clear");
                    else for (int i = 0; i < clipRects.size(); i++) {
                        if (clipRects.get(i).contains(x, y) && y > barH + 40 * dp) { listener.onClip(i); break; }
                    }
                } else if (touchArea == 2 && pressed != null) {
                    Key k = pressed;
                    pressed = null;
                    if (!k.code.equals("DEL")) listener.onKey(k.code);
                }
                pressed = null;
                pressedTool = -1;
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                handler.removeCallbacks(repeat);
                pressed = null;
                pressedTool = -1;
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }
}
