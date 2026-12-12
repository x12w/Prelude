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
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * 键盘整体自绘。上方 48dp 顶栏：没在打字时是功能按钮，打字时换成拼音 + 候选词。
 * 下方是按键区 / 剪贴板面板 / 符号面板（同样高度，互相切换）。
 * 字母键右上角带符号：长按或上划输入。字母判定使用 TouchModel（位置 + 拼音先验）。
 * 视觉：Prelude 品牌（branding/final）；留白与排版参考 Claude 前端，色调容器、胶囊按钮参考 Monica Pass（Material 3 Expressive）。
 */
public final class KeyboardView extends View {
    public interface Listener {
        void onKey(String code);
        void onCandidate(int index);
        void onTool(String tool);
        void onClip(int index);
        /** 下一个字母的概率（26 维），没有时返回 null */
        float[] keyPrior();
    }

    /** 主题：对应 docs/architecture.md 第 6 节的 palette 字段 */
    /** 主题：取自 branding/final/tokens/tokens.json（Prelude） */
    static final class Theme {
        int bg, key, keyFunc, keyPressed, text, textDim, accent, accentText, onAccent, tonal, candHighlight, shadow, iconFunc, toolbarIcon;
        static Theme of(boolean dark) {
            Theme t = new Theme();
            if (dark) {
                // 深色：中性深灰为主，蓝色只用于回车与开启态；功能键图标浅蓝
                t.bg = 0xFF1C1C1E; t.key = 0xFF2C2C2E; t.keyFunc = 0xFF3A3A3C; t.keyPressed = 0xFF48484A;
                t.text = 0xFFF2F2F2; t.textDim = 0xFF9A9AA0; t.accent = 0xFF2F6BFF; t.accentText = 0xFF7FB2FF; t.onAccent = 0xFFFFFFFF;
                t.tonal = 0xFF1E2A47; t.candHighlight = 0x402F6BFF; t.shadow = 0x66000000; t.iconFunc = 0xFF7FB2FF; t.toolbarIcon = 0xFF9A9AA0;
            } else {
                t.bg = 0xFFE6ECF5; t.key = 0xFFFFFFFF; t.keyFunc = 0xFFD3DCEA; t.keyPressed = 0xFFC3CFE2;
                t.text = 0xFF13213F; t.textDim = 0xFF5E6B82; t.accent = 0xFF2F6BFF; t.accentText = 0xFF2F6BFF; t.onAccent = 0xFFFFFFFF;
                t.tonal = 0xFFDCE6FF; t.candHighlight = 0x262F6BFF; t.shadow = 0x14000000; t.iconFunc = 0xFF13213F; t.toolbarIcon = 0xFF5E6B82;
            }
            return t;
        }
    }

    // —— 品牌图标（白色 PNG 作为蒙版，按主题着色）——
    private final java.util.HashMap<String, android.graphics.Bitmap> icons = new java.util.HashMap<>();
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    private android.graphics.Bitmap icon(String name) {
        if (!icons.containsKey(name)) {
            int id = getResources().getIdentifier("ic_kb_" + name, "drawable", getContext().getPackageName());
            icons.put(name, id == 0 ? null : android.graphics.BitmapFactory.decodeResource(getResources(), id));
        }
        return icons.get(name);
    }

    private boolean drawBrandIcon(Canvas c, String name, float cx, float cy, float sizeDp, int color) {
        android.graphics.Bitmap b = icon(name);
        if (b == null) return false;
        float h = sizeDp * dp / 2;
        iconPaint.setColorFilter(new android.graphics.PorterDuffColorFilter(color, android.graphics.PorterDuff.Mode.SRC_IN));
        c.drawBitmap(b, null, new RectF(cx - h, cy - h, cx + h, cy + h), iconPaint);
        return true;
    }

    /** 功能键对应的图标名，没有则显示文字 */
    private String keyIcon(Key k) {
        switch (k.code) {
            case "DEL": return "backspace";
            case "ENTER": return "enter";
            case "SHIFT": return shift ? "shift_on" : "shift";
            case "LANG": return chinese ? "lang_zh" : "lang_en";
            case "SYM": return "symbols";
            default: return null;
        }
    }

    private static final class Key {
        final String label, code, alt; final float weight; final boolean func;
        final RectF rect = new RectF();
        Key(String l, String c, String alt, float w, boolean f) { label = l; code = c; this.alt = alt; weight = w; func = f; }
    }

    private static final String[] TOOLS = {"clipboard", "symbols", "privacy", "settings", "hide"};
    private static final String[] SYM_TABS = {"常用", "中文", "英文", "数学", "序号", "箭头"};
    private static final String[][] SYMS = {
            "， 。 ？ ！ 、 ： ； “ ” ‘ ’ （ ） 《 》 … — ～ · @ # % & * + - = / \\ ¥".split(" "),
            "， 。 ？ ！ 、 ： ； “ ” ‘ ’ （ ） 【 】 《 》 〈 〉 「 」 『 』 … — ～ · ￥ 〔 〕 ﹏".split(" "),
            ", . ? ! : ; ' \" ( ) [ ] { } < > @ # $ % ^ & * _ - + = / \\ | ` ~".split(" "),
            "+ − × ÷ = ≠ ≈ ± < > ≤ ≥ ∞ √ ∑ ∏ ∫ π ° ‰ % ∈ ∪ ∩ ∵ ∴ ∠ ⊥ ∥ ≡".split(" "),
            "① ② ③ ④ ⑤ ⑥ ⑦ ⑧ ⑨ ⑩ Ⅰ Ⅱ Ⅲ Ⅳ Ⅴ Ⅵ Ⅶ Ⅷ Ⅸ Ⅹ ⑴ ⑵ ⑶ ⑷ ⑸ ⅰ ⅱ ⅲ ⅳ ⅴ".split(" "),
            "← → ↑ ↓ ↖ ↗ ↘ ↙ ⇐ ⇒ ★ ☆ ● ○ ■ □ ▲ △ ◆ ◇ ✓ ✗ ♥ ♡ ♪ ※ § № ℃ ™".split(" "),
    };
    // 字母键上的符号：中文 / 英文
    private static final String ROW1_ALT = "1234567890";
    private static final String[] ROW2_ALT_CN = "@ # ¥ % & * （ ） “".split(" ");
    private static final String[] ROW2_ALT_EN = "@ # $ % & * ( ) \"".split(" ");
    private static final String[] ROW3_ALT_CN = "、 … ： ； ？ ！ ～".split(" ");
    private static final String[] ROW3_ALT_EN = "- _ : ; ? ! ~".split(" ");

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

    private static final int PANEL_KEYS = 0, PANEL_CLIP = 1, PANEL_SYM = 2;
    private int panel = PANEL_KEYS;
    private List<String> clips = new ArrayList<>();
    private final ArrayList<RectF> clipRects = new ArrayList<>();
    private final RectF clipBack = new RectF(), clipClear = new RectF();
    private float panelScroll = 0, panelContentH = 0;
    private int symTab = 0;
    private final ArrayList<RectF> symTabRects = new ArrayList<>();
    private final ArrayList<RectF> symRects = new ArrayList<>();
    private final ArrayList<Key> symBottom = new ArrayList<>();

    private Key pressed = null;
    private int pressedTool = -1, pressedSym = -1;
    private boolean altShown = false, altCommitted = false;
    private float downX, downY, lastX, lastY;
    private int touchArea = 0; // 1 顶栏 2 按键 3 面板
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
    private final Runnable longPress = new Runnable() {
        public void run() {
            if (pressed != null && pressed.alt != null) {
                altShown = true;
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                invalidate();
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
            if (i == 2) row.add(new Key(chinese ? "分词" : (shift ? "⇧" : "⇪"), chinese ? "SEP" : "SHIFT", null, 1.5f, true));
            for (int k = 0; k < r[i].length(); k++) {
                String s = String.valueOf(r[i].charAt(k));
                String label = (!chinese && shift) ? s.toUpperCase() : s;
                String alt = i == 0 ? String.valueOf(ROW1_ALT.charAt(k)) : i == 1 ? (chinese ? ROW2_ALT_CN : ROW2_ALT_EN)[k] : (chinese ? ROW3_ALT_CN : ROW3_ALT_EN)[k];
                row.add(new Key(label, label, alt, 1f, false));
            }
            if (i == 2) row.add(new Key("⌫", "DEL", null, 1.5f, true));
            rows.add(row);
        }
        ArrayList<Key> last = new ArrayList<>();
        last.add(new Key(chinese ? "中" : "En", "LANG", null, 1.3f, true));
        last.add(new Key("符", "SYM", null, 1.2f, true));
        last.add(new Key(chinese ? "，" : ",", chinese ? "，" : ",", null, 1f, false));
        last.add(new Key(chinese ? "空格" : "space", "SPACE", null, 4f, false));
        last.add(new Key(chinese ? "。" : ".", chinese ? "。" : ".", null, 1f, false));
        last.add(new Key("⏎", "ENTER", null, 1.5f, true));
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

    public void showClipboard(List<String> items) { clips = items; panel = PANEL_CLIP; panelScroll = 0; invalidate(); }
    public void showSymbols() { panel = PANEL_SYM; panelScroll = 0; invalidate(); }
    public void hidePanel() { panel = PANEL_KEYS; invalidate(); }
    public boolean isClipboard() { return panel == PANEL_CLIP; }
    public boolean isSymbols() { return panel == PANEL_SYM; }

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
        float s = 40 * dp;
        for (int i = 0; i < 4; i++) toolRects[i].set(10 * dp + i * (s + 8 * dp), (barH - s) / 2, 10 * dp + i * (s + 8 * dp) + s, (barH + s) / 2);
        toolRects[4].set(w - 10 * dp - s, (barH - s) / 2, w - 10 * dp, (barH + s) / 2);
        // 符号面板底栏
        symBottom.clear();
        float by = barH + pad + rowH * 3;
        String[][] b = {{"返回", "BACK", "1.6"}, {"空格", "SPACE", "4.8"}, {"⌫", "DEL", "1.8"}, {"⏎", "ENTER", "1.8"}};
        float x = pad;
        for (String[] k : b) {
            Key key = new Key(k[0], k[1], null, Float.parseFloat(k[2]), !k[1].equals("SPACE"));
            key.rect.set(x + pad, by + pad, x + key.weight * unit - pad, by + rowH - pad);
            x += key.weight * unit;
            symBottom.add(key);
        }
    }

    private float centerY(RectF r) { return r.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f; }

    @Override
    protected void onDraw(Canvas c) {
        c.drawColor(theme.bg);
        if (showingCandidates()) drawCandidates(c); else drawToolbar(c);
        if (panel == PANEL_CLIP) drawClipboard(c);
        else if (panel == PANEL_SYM) drawSymbols(c);
        else drawKeys(c);
    }

    private void drawToolbar(Canvas c) {
        for (int i = 0; i < TOOLS.length; i++) {
            RectF r = toolRects[i];
            boolean active = (TOOLS[i].equals("privacy") && privacyOn) || (TOOLS[i].equals("clipboard") && panel == PANEL_CLIP)
                    || (TOOLS[i].equals("symbols") && panel == PANEL_SYM);
            if (i == pressedTool || active) {
                paint.setColor(active ? theme.tonal : theme.keyPressed);
                c.drawRoundRect(r, r.height() / 2, r.height() / 2, paint); // 胶囊
            }
            String n = TOOLS[i].equals("hide") ? "collapse" : TOOLS[i].equals("privacy") && privacyOn ? "privacy_on" : TOOLS[i];
            int col = active ? theme.accentText : theme.toolbarIcon;
            if (!drawBrandIcon(c, n, r.centerX(), r.centerY(), 24, col)) drawIcon(c, TOOLS[i], r.centerX(), r.centerY(), col);
        }
    }

    /** 线性图标，统一 1.8dp 线宽、圆头 */
    private void drawIcon(Canvas c, String name, float cx, float cy, int color) {
        stroke.setColor(color);
        stroke.setStrokeWidth(1.8f * dp);
        float u = dp;
        Path p = new Path();
        switch (name) {
            case "clipboard":
                c.drawRoundRect(new RectF(cx - 7 * u, cy - 8 * u, cx + 7 * u, cy + 9 * u), 3 * u, 3 * u, stroke);
                c.drawRoundRect(new RectF(cx - 3.5f * u, cy - 10 * u, cx + 3.5f * u, cy - 6 * u), 1.5f * u, 1.5f * u, stroke);
                c.drawLine(cx - 3.5f * u, cy - 1 * u, cx + 3.5f * u, cy - 1 * u, stroke);
                c.drawLine(cx - 3.5f * u, cy + 3.5f * u, cx + 1.5f * u, cy + 3.5f * u, stroke);
                break;
            case "symbols":
                textPaint.setColor(color);
                textPaint.setTextSize(17 * dp);
                textPaint.setTypeface(Typeface.DEFAULT_BOLD);
                float tw = textPaint.measureText("#");
                c.drawText("#", cx - tw / 2, cy - (textPaint.descent() + textPaint.ascent()) / 2f, textPaint);
                textPaint.setTypeface(Typeface.DEFAULT);
                break;
            case "privacy":
                c.drawRoundRect(new RectF(cx - 7 * u, cy - 2 * u, cx + 7 * u, cy + 9 * u), 3 * u, 3 * u, stroke);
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
        for (int i = 0; i < candidates.size(); i++) {
            String s = candidates.get(i);
            textPaint.setTypeface(i == 0 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            float w = textPaint.measureText(s) + 24 * dp;
            RectF r = new RectF(x, top + 3 * dp, x + w, barH - 3 * dp);
            candRects.add(r);
            if (r.right > 0 && r.left < getWidth()) {
                if (i == 0) {
                    paint.setColor(theme.candHighlight);
                    c.drawRoundRect(r, r.height() / 2, r.height() / 2, paint);
                }
                textPaint.setColor(i == 0 ? theme.accentText : theme.text);
                c.drawText(s, x + 12 * dp, centerY(r), textPaint);
            }
            x += w;
        }
        candContentWidth = x + candScroll;
    }

    private void drawKey(Canvas c, Key k, boolean isPressed) {
        float rad = 7 * dp;
        paint.setColor(theme.shadow);
        c.drawRoundRect(new RectF(k.rect.left, k.rect.top + 1 * dp, k.rect.right, k.rect.bottom + 1 * dp), rad, rad, paint);
        boolean enter = k.code.equals("ENTER");
        int bgc = enter ? theme.accent : (k.func ? theme.keyFunc : theme.key);
        if (isPressed) bgc = enter ? 0xFF1A3FB8 : theme.keyPressed;
        paint.setColor(bgc);
        c.drawRoundRect(k.rect, rad, rad, paint);
        String ic = keyIcon(k);
        int iconColor = enter ? theme.onAccent : (k.code.equals("SHIFT") && shift ? theme.accent : theme.iconFunc);
        if (ic != null && drawBrandIcon(c, ic, k.rect.centerX(), k.rect.centerY(), 24, iconColor)) return;
        textPaint.setColor(enter ? theme.onAccent : theme.text);
        boolean small = k.label.length() > 1 && !k.label.equals("⌫") && !k.label.equals("⏎");
        textPaint.setTextSize((small ? 14 : 20) * dp);
        textPaint.setTypeface(Typeface.DEFAULT);
        float tw = textPaint.measureText(k.label);
        c.drawText(k.label, k.rect.centerX() - tw / 2f, centerY(k.rect) + (k.alt != null ? 1.5f * dp : 0), textPaint);
        if (k.alt != null) {
            textPaint.setTextSize(9.5f * dp);
            textPaint.setColor(theme.textDim);
            float aw = textPaint.measureText(k.alt);
            c.drawText(k.alt, k.rect.right - aw - 4 * dp, k.rect.top + 11 * dp, textPaint);
        }
    }

    private void drawKeys(Canvas c) {
        for (List<Key> row : rows) for (Key k : row) drawKey(c, k, k == pressed);
        if (pressed != null && !pressed.func && pressed.label.length() == 1) {
            String show = altShown ? pressed.alt : pressed.label;
            RectF b = new RectF(pressed.rect.left - 4 * dp, pressed.rect.top - 54 * dp, pressed.rect.right + 4 * dp, pressed.rect.top - 4 * dp);
            paint.setColor(theme.shadow);
            c.drawRoundRect(new RectF(b.left, b.top + 2 * dp, b.right, b.bottom + 2 * dp), 14 * dp, 14 * dp, paint);
            paint.setColor(altShown ? theme.accent : theme.key);
            c.drawRoundRect(b, 14 * dp, 14 * dp, paint);
            textPaint.setTextSize(26 * dp);
            textPaint.setColor(altShown ? theme.onAccent : theme.text);
            float tw = textPaint.measureText(show);
            c.drawText(show, b.centerX() - tw / 2f, centerY(b), textPaint);
        }
    }

    private void drawSymbols(Canvas c) {
        float w = getWidth(), top = barH, tabH = 40 * dp;
        // 分类标签（胶囊）
        symTabRects.clear();
        textPaint.setTextSize(13.5f * dp);
        float tabW = (w - 16 * dp) / SYM_TABS.length;
        for (int i = 0; i < SYM_TABS.length; i++) {
            RectF r = new RectF(8 * dp + i * tabW + 2 * dp, top + 6 * dp, 8 * dp + (i + 1) * tabW - 2 * dp, top + tabH - 4 * dp);
            symTabRects.add(r);
            if (i == symTab) {
                paint.setColor(theme.tonal);
                c.drawRoundRect(r, r.height() / 2, r.height() / 2, paint);
            }
            textPaint.setColor(i == symTab ? theme.accentText : theme.textDim);
            textPaint.setTypeface(i == symTab ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            float tw = textPaint.measureText(SYM_TABS[i]);
            c.drawText(SYM_TABS[i], r.centerX() - tw / 2, centerY(r), textPaint);
        }
        // 符号网格
        float gridTop = top + tabH, gridBottom = barH + pad + rowH * 3;
        c.save();
        c.clipRect(0, gridTop, w, gridBottom);
        symRects.clear();
        String[] syms = SYMS[symTab];
        int cols = 8;
        float cw = (w - 12 * dp) / cols, ch = 46 * dp;
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setTextSize(19 * dp);
        for (int i = 0; i < syms.length; i++) {
            float x = 6 * dp + (i % cols) * cw, y = gridTop + (i / cols) * ch - panelScroll;
            RectF r = new RectF(x + 3 * dp, y + 3 * dp, x + cw - 3 * dp, y + ch - 3 * dp);
            symRects.add(r);
            paint.setColor(i == pressedSym ? theme.keyPressed : theme.key);
            c.drawRoundRect(r, 12 * dp, 12 * dp, paint);
            textPaint.setColor(theme.text);
            float tw = textPaint.measureText(syms[i]);
            c.drawText(syms[i], r.centerX() - tw / 2, centerY(r), textPaint);
        }
        panelContentH = ((syms.length + cols - 1) / cols) * ch;
        c.restore();
        for (Key k : symBottom) drawKey(c, k, k == pressed);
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
        float tw = textPaint.measureText("清空");
        clipClear.set(w - tw - 36 * dp, top + 6 * dp, w - 10 * dp, top + headH - 4 * dp);
        if (!clips.isEmpty()) {
            paint.setColor(theme.tonal);
            c.drawRoundRect(clipClear, clipClear.height() / 2, clipClear.height() / 2, paint);
        }
        textPaint.setColor(clips.isEmpty() ? theme.textDim : theme.accentText);
        c.drawText("清空", clipClear.centerX() - tw / 2, centerY(clipClear), textPaint);

        c.save();
        c.clipRect(0, top + headH, w, bottom);
        clipRects.clear();
        float y = top + headH - panelScroll;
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
            c.drawRoundRect(r, 16 * dp, 16 * dp, paint);
            textPaint.setColor(theme.text);
            CharSequence el = TextUtils.ellipsize(s.replace('\n', ' '), new TextPaint(textPaint), r.width() - 32 * dp, TextUtils.TruncateAt.END);
            c.drawText(el.toString(), r.left + 16 * dp, centerY(r), textPaint);
            y += 56 * dp;
        }
        panelContentH = y + panelScroll - (top + headH) + 8 * dp;
        c.restore();
    }

    // ================= 触摸 =================

    /** 字母键用触摸模型判定（位置 + 拼音先验），功能键按矩形判定 */
    private Key keyAt(float x, float y) {
        for (List<Key> row : rows) for (Key k : row) {
            if (k.func || k.label.length() != 1 || !Character.isLetter(k.label.charAt(0))) {
                if (k.rect.contains(x, y)) return k;
            }
        }
        List<Key> r0 = rows.get(0);
        float unit = r0.get(1).rect.centerX() - r0.get(0).rect.centerX();
        float kx = (x - r0.get(0).rect.centerX()) / unit;
        float ky = (y - r0.get(0).rect.centerY()) / rowH;
        if (ky < -0.7f || ky > 2.7f) return nearest(x, y);
        char ch = TouchModel.decode(kx, ky, chinese ? listener.keyPrior() : null);
        if (ch == 0) return nearest(x, y);
        for (List<Key> row : rows) for (Key k : row) if (!k.func && k.label.equalsIgnoreCase(String.valueOf(ch))) return k;
        return nearest(x, y);
    }

    private Key nearest(float x, float y) {
        Key best = null;
        float bd = Float.MAX_VALUE;
        for (List<Key> row : rows) for (Key k : row) {
            float dx = k.rect.centerX() - x, dy = k.rect.centerY() - y;
            float d = dx * dx + dy * dy;
            if (d < bd) { bd = d; best = k; }
        }
        return best;
    }

    private int toolAt(float x, float y) {
        for (int i = 0; i < toolRects.length; i++) if (toolRects[i].contains(x, y)) return i;
        return -1;
    }

    private Key symBottomAt(float x, float y) {
        for (Key k : symBottom) if (k.rect.contains(x, y)) return k;
        return null;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = x; downY = lastY = y; dragging = false; altShown = false;
                touchArea = y < barH ? 1 : (panel == PANEL_KEYS ? 2 : 3);
                if (touchArea == 1 && !showingCandidates()) {
                    pressedTool = toolAt(x, y);
                } else if (touchArea == 2) {
                    pressed = keyAt(x, y);
                    if (pressed != null) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        if (pressed.code.equals("DEL")) { listener.onKey("DEL"); handler.postDelayed(repeat, 400); }
                        else if (pressed.alt != null) handler.postDelayed(longPress, 350);
                    }
                } else if (touchArea == 3 && panel == PANEL_SYM) {
                    pressed = symBottomAt(x, y);
                    if (pressed != null && pressed.code.equals("DEL")) { listener.onKey("DEL"); handler.postDelayed(repeat, 400); }
                    if (pressed == null) {
                        pressedSym = -1;
                        for (int i = 0; i < symRects.size(); i++) if (symRects.get(i).contains(x, y)) pressedSym = i;
                    }
                }
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (Math.abs(x - downX) > 8 * dp || Math.abs(y - downY) > 8 * dp) dragging = true;
                if (touchArea == 1 && showingCandidates() && dragging) {
                    candScroll = Math.max(0, Math.min(candScroll - (x - lastX), Math.max(0, candContentWidth - getWidth() + 16 * dp)));
                } else if (touchArea == 3 && dragging && pressed == null) {
                    pressedSym = -1;
                    float view = panel == PANEL_SYM ? rowH * 3 - 40 * dp : getHeight() - barH - 40 * dp;
                    panelScroll = Math.max(0, Math.min(panelScroll - (y - lastY), Math.max(0, panelContentH - view)));
                } else if (touchArea == 2 && pressed != null && pressed.alt != null && downY - y > 24 * dp) {
                    // 上划：显示并输入符号
                    if (!altShown) { altShown = true; handler.removeCallbacks(longPress); }
                } else if (touchArea == 2 && pressed != null && !pressed.code.equals("DEL") && !altShown && pressed.alt == null) {
                    Key k = keyAt(x, y);
                    if (k != pressed) pressed = k;
                }
                lastX = x; lastY = y;
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
                handler.removeCallbacks(repeat);
                handler.removeCallbacks(longPress);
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
                } else if (touchArea == 3 && panel == PANEL_CLIP && !dragging) {
                    if (clipBack.contains(x, y)) listener.onTool("clipboard");
                    else if (clipClear.contains(x, y)) listener.onTool("clip_clear");
                    else for (int i = 0; i < clipRects.size(); i++) {
                        if (clipRects.get(i).contains(x, y) && y > barH + 40 * dp) { listener.onClip(i); break; }
                    }
                } else if (touchArea == 3 && panel == PANEL_SYM) {
                    if (pressed != null) {
                        Key k = pressed;
                        if (k.code.equals("BACK")) hidePanel();
                        else if (!k.code.equals("DEL")) listener.onKey(k.code);
                    } else if (!dragging) {
                        for (int i = 0; i < symTabRects.size(); i++) if (symTabRects.get(i).contains(x, y)) { symTab = i; panelScroll = 0; }
                        if (pressedSym >= 0 && symRects.get(pressedSym).contains(x, y) && y > barH + 40 * dp) {
                            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                            listener.onKey(SYMS[symTab][pressedSym]);
                        }
                    }
                } else if (touchArea == 2 && pressed != null) {
                    Key k = pressed;
                    pressed = null;
                    if (altShown && k.alt != null) listener.onKey(k.alt);
                    else if (!k.code.equals("DEL")) listener.onKey(k.code);
                }
                pressed = null;
                pressedTool = -1;
                pressedSym = -1;
                altShown = false;
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                handler.removeCallbacks(repeat);
                handler.removeCallbacks(longPress);
                pressed = null;
                pressedTool = -1;
                pressedSym = -1;
                altShown = false;
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }
}
