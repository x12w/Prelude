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
        /** 手写：一笔写完后回调，坐标相对书写板左上角，side 为书写板高度 */
        void onStrokes(List<float[]> strokes, float side);
        /** 下一个字母的概率（26 维），没有时返回 null */
        float[] keyPrior();
        /** 点了输入行：index 为点到的字符边界（0..输入行长度） */
        void onComposeTap(int index);
    }

    /** 主题：对应 docs/architecture.md 第 6 节的 palette 字段 */
    /** 主题：取自 branding/final/tokens/tokens.json（Prelude） */
    static final class Theme {
        int bg, key, keyFunc, keyPressed, text, textDim, accent, accentText, onAccent, tonal, candHighlight, shadow, iconFunc, toolbarIcon;
        static Theme of(boolean dark) {
            Theme t = new Theme();
            if (dark) {
                // 深色：中性深灰为主，蓝色只用于回车与开启态；功能键图标浅蓝
                t.bg = 0xFF1C1C1E; t.key = 0xFF2C2C2E; t.keyFunc = 0xFF3A3A3C; t.keyPressed = 0xFF2B3A5C;
                t.text = 0xFFF2F2F2; t.textDim = 0xFF9A9AA0; t.accent = 0xFF2F6BFF; t.accentText = 0xFF7FB2FF; t.onAccent = 0xFFFFFFFF;
                t.tonal = 0xFF1E2A47; t.candHighlight = 0x402F6BFF; t.shadow = 0x66000000; t.iconFunc = 0xFF7FB2FF; t.toolbarIcon = 0xFF9A9AA0;
            } else {
                t.bg = 0xFFE6ECF5; t.key = 0xFFFFFFFF; t.keyFunc = 0xFFD3DCEA; t.keyPressed = 0xFFBFD0F2;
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
            case "SHIFT": return capsLock ? "capslock" : shift ? "shift_on" : "shift";
            case "LANG": return chinese ? "lang_zh" : "lang_en";
            case "SYM": return "symbols";
            default: return null;
        }
    }

    private static final class Key {
        final String label, code, alt; final float weight; final boolean func;
        final RectF rect = new RectF();
        String sub;                 // 副标签：五笔字根 / 九键数字
        float gx, gy, gw, gh;       // 网格布局（九键、手写）；gw=0 表示按行权重排布
        Key(String l, String c, String alt, float w, boolean f) { label = l; code = c; this.alt = alt; weight = w; func = f; }
        Key at(float x, float y, float w, float h) { gx = x; gy = y; gw = w; gh = h; return this; }
    }

    private static final String[] TOOLS = {"mode", "clipboard", "symbols", "privacy", "settings", "hide"};
    /** 输入方式：id、名称、卡片上的字 */
    static final String[][] MODES = {{"qwerty", "全键拼音", "拼"}, {"t9", "九键拼音", "九"}, {"wubi", "五笔", "五"}, {"hand", "手写", "写"}};
    // 五笔 86 键名字根（a..z，z 为学习键）
    private static final String[] WUBI_ROOT = "工 子 又 大 月 土 王 目 水 日 口 田 山 已 火 之 金 白 木 禾 立 女 人 纟 言 ？".split(" ");
    private static final String[] T9_LETTERS = {"", "", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ"};
    private static final String[] T9_PUNCT = "， 。 ？ ！ … ： ； 、 ～ @".split(" ");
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
    private int composeCursor = -1;          // 编辑输入串时的光标位置（-1 表示不在编辑）
    private float composeBottom = 0;         // 输入行的下边界（点击区域）
    private List<String> candidates = new ArrayList<>();
    private List<String> hints = new ArrayList<>();
    private String mode = "qwerty";
    // 九键左侧拼音栏
    private List<String> t9Syl = new ArrayList<>();
    private final RectF t9Col = new RectF();
    private final ArrayList<RectF> t9Rects = new ArrayList<>();
    private float t9Scroll = 0, t9ContentH = 0;
    private int pressedT9 = -1;
    // 手写板
    private final RectF padRect = new RectF();
    private final ArrayList<float[]> ink = new ArrayList<>();
    private final ArrayList<Float> curStroke = new ArrayList<>();
    private long lastStrokeEnd = 0;
    private final ArrayList<RectF> modeRects = new ArrayList<>();
    private final RectF modeBack = new RectF();
    private final ArrayList<RectF> candRects = new ArrayList<>();
    private final RectF[] toolRects = new RectF[TOOLS.length];
    private float candScroll = 0, candContentWidth = 0;
    private boolean chinese = true, shift = false, capsLock = false, privacyOn = false;

    private static final int PANEL_KEYS = 0, PANEL_CLIP = 1, PANEL_SYM = 2, PANEL_MODE = 3;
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
    private int touchArea = 0; // 1 顶栏 2 按键 3 面板 4 九键拼音栏 5 手写板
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

    /** 实际使用的布局：英文时总是全键 */
    private String layoutName() { return chinese ? mode : "qwerty"; }

    private ArrayList<Key> bottomRow() {
        ArrayList<Key> last = new ArrayList<>();
        last.add(new Key(chinese ? "中" : "En", "LANG", null, 1.3f, true));
        last.add(new Key("符", "SYM", null, 1.2f, true));
        last.add(new Key(chinese ? "，" : ",", chinese ? "，" : ",", null, 1f, false));
        last.add(new Key(chinese ? "空格" : "space", "SPACE", null, 4f, false));
        last.add(new Key(chinese ? "。" : ".", chinese ? "。" : ".", null, 1f, false));
        last.add(new Key("⏎", "ENTER", null, 1.5f, true));
        return last;
    }

    private void buildRows() {
        rows.clear();
        String ln = layoutName();
        if (ln.equals("t9")) { buildT9(); layout(getWidth()); return; }
        if (ln.equals("hand")) { buildHand(); layout(getWidth()); return; }
        boolean wubi = ln.equals("wubi");
        String[] r = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
        for (int i = 0; i < 3; i++) {
            ArrayList<Key> row = new ArrayList<>();
            if (i == 2) {
                // 全键（拼音/五笔/英文）统一用大写键：单击下一个字母大写，双击锁定；拼音下长按/上划仍可插入分隔符
                row.add(new Key(shift ? "⇧" : "⇪", "SHIFT", (chinese && !wubi) ? "'" : null, 1.5f, true));
            }
            for (int k = 0; k < r[i].length(); k++) {
                String s = String.valueOf(r[i].charAt(k));
                String label = shift ? s.toUpperCase() : s;
                String alt = i == 0 ? String.valueOf(ROW1_ALT.charAt(k)) : i == 1 ? (chinese ? ROW2_ALT_CN : ROW2_ALT_EN)[k] : (chinese ? ROW3_ALT_CN : ROW3_ALT_EN)[k];
                Key key = new Key(label, label, alt, 1f, false);
                if (wubi) key.sub = WUBI_ROOT[r[i].charAt(k) - 'a'];
                row.add(key);
            }
            if (i == 2) row.add(new Key("⌫", "DEL", null, 1.5f, true));
            rows.add(row);
        }
        rows.add(bottomRow());
        layout(getWidth());
    }

    /** 九键：左侧拼音栏 1.2，中间 3 列数字键，右侧 1.2 功能列；共 5.4 个单位宽 */
    private void buildT9() {
        ArrayList<Key> all = new ArrayList<>();
        all.add(new Key("分词", "T1", null, 1, true).at(1.2f, 0, 1, 1));
        for (int d = 2; d <= 9; d++) {
            int idx = d - 1;
            Key k = new Key(T9_LETTERS[d], "T" + d, null, 1, false).at(1.2f + idx % 3, idx / 3, 1, 1);
            k.sub = String.valueOf(d);
            all.add(k);
        }
        all.add(new Key("⌫", "DEL", null, 1, true).at(4.2f, 0, 1.2f, 1));
        all.add(new Key("重输", "CLEAR", null, 1, true).at(4.2f, 1, 1.2f, 1));
        all.add(new Key("⏎", "ENTER", null, 1, true).at(4.2f, 2, 1.2f, 2));
        all.add(new Key("符", "SYM", null, 1, true).at(0, 3, 1.2f, 1));
        all.add(new Key("中", "LANG", null, 1, true).at(1.2f, 3, 1, 1));
        all.add(new Key("空格", "SPACE", null, 1, false).at(2.2f, 3, 2, 1));
        rows.add(all);
    }

    /** 手写：左侧书写板，右侧删除 / 重写，底行与全键一致 */
    private void buildHand() {
        ArrayList<Key> all = new ArrayList<>();
        all.add(new Key("⌫", "DEL", null, 1, true).at(8.4f, 0, 1.6f, 1.5f));
        all.add(new Key("重写", "CLEAR", null, 1, true).at(8.4f, 1.5f, 1.6f, 1.5f));
        float x = 0;
        for (Key k : bottomRow()) { all.add(k.at(x, 3, k.weight, 1)); x += k.weight; }
        rows.add(all);
    }

    public void setMode(String m) {
        if (m == null) m = "qwerty";
        if (m.equals(mode)) return;
        mode = m;
        clearInk();
        t9Syl = new ArrayList<>();
        buildRows();
        invalidate();
    }

    public String getMode() { return mode; }

    private boolean highlightFirst = true;
    /** 第一个候选是否高亮（空格会上屏它）；联想词不高亮 */
    public void setHighlightFirst(boolean h) { if (h != highlightFirst) { highlightFirst = h; invalidate(); } }

    public void setT9Syllables(List<String> s) { t9Syl = s == null ? new ArrayList<String>() : s; t9Scroll = 0; invalidate(); }

    private ArrayList<float[]> relStrokes() {
        ArrayList<float[]> rel = new ArrayList<>();
        for (float[] st : ink) {
            float[] r = new float[st.length];
            for (int i = 0; i + 1 < st.length; i += 2) { r[i] = st[i] - padRect.left; r[i + 1] = st[i + 1] - padRect.top; }
            rel.add(r);
        }
        return rel;
    }

    /** 删除最后一笔并重新识别；没有笔迹时返回 false */
    public boolean undoStroke() {
        if (ink.isEmpty()) return false;
        ink.remove(ink.size() - 1);
        lastStrokeEnd = System.currentTimeMillis();
        listener.onStrokes(relStrokes(), padRect.height());
        invalidate();
        return true;
    }

    public void clearInk() { ink.clear(); curStroke.clear(); lastStrokeEnd = 0; invalidate(); }

    public void showModes() { panel = PANEL_MODE; invalidate(); }
    public boolean isModes() { return panel == PANEL_MODE; }

    public void setChinese(boolean c) { chinese = c; shift = false; capsLock = false; buildRows(); invalidate(); }
    private long lastShiftTap;
    /** 用户点大写键：单击切换；在已大写状态下 350ms 内再点一次 → 大写锁定；锁定时再点解除 */
    public void toggleShift() {
        long now = android.os.SystemClock.uptimeMillis();
        if (capsLock) { capsLock = false; shift = false; }
        else if (shift && now - lastShiftTap < 350) capsLock = true;
        else shift = !shift;
        lastShiftTap = now;
        buildRows(); invalidate();
    }
    /** 程序设置大写状态（句首自动大写），不影响锁定 */
    public void setShift(boolean on) { if (capsLock || shift == on) return; shift = on; buildRows(); invalidate(); }
    /** 输入一个字母后调用：未锁定时恢复小写 */
    public void consumeShift() { if (shift && !capsLock) { shift = false; buildRows(); invalidate(); } }
    public boolean isCapsLock() { return capsLock; }
    public boolean isShift() { return shift; }
    public void setPrivacy(boolean on) { privacyOn = on; invalidate(); }
    private boolean secure = false;
    /** 密码框：不显示按键气泡、输入行和候选 */
    public void setSecure(boolean on) { secure = on; if (on) { composing = ""; candidates = new ArrayList<String>(); hints = new ArrayList<String>(); } invalidate(); }

    public void setState(String composing, List<String> cands) { setState(composing, cands, null); }

    /** 输入行光标：-1 表示不在编辑状态 */
    public void setComposeCursor(int c) { composeCursor = c; invalidate(); }

    public void setState(String composing, List<String> cands, List<String> hints) {
        if (secure) { composing = null; cands = null; hints = null; }
        this.composing = composing == null ? "" : composing;
        this.candidates = cands == null ? new ArrayList<String>() : cands;
        this.hints = hints == null ? new ArrayList<String>() : hints;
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
        String ln = layoutName();
        if (ln.equals("t9") || ln.equals("hand")) {
            float gu = (w - pad * 2) / (ln.equals("t9") ? 5.4f : 10f);
            for (List<Key> row : rows) for (Key k : row)
                k.rect.set(pad + k.gx * gu + pad, y + k.gy * rowH + pad, pad + (k.gx + k.gw) * gu - pad, y + (k.gy + k.gh) * rowH - pad);
            t9Col.set(pad + pad, y + pad, pad + 1.2f * gu - pad, y + 3 * rowH - pad);
            padRect.set(pad + pad, y + pad, pad + 8.4f * gu - pad, y + 3 * rowH - pad);
        } else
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
        int nt = TOOLS.length - 1;
        for (int i = 0; i < nt; i++) toolRects[i].set(10 * dp + i * (s + 8 * dp), (barH - s) / 2, 10 * dp + i * (s + 8 * dp) + s, (barH + s) / 2);
        toolRects[nt].set(w - 10 * dp - s, (barH - s) / 2, w - 10 * dp, (barH + s) / 2);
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
        else if (panel == PANEL_MODE) drawModes(c);
        else drawKeys(c);
    }

    private void drawToolbar(Canvas c) {
        for (int i = 0; i < TOOLS.length; i++) {
            RectF r = toolRects[i];
            boolean active = (TOOLS[i].equals("privacy") && privacyOn) || (TOOLS[i].equals("clipboard") && panel == PANEL_CLIP)
                    || (TOOLS[i].equals("symbols") && panel == PANEL_SYM) || (TOOLS[i].equals("mode") && panel == PANEL_MODE);
            if (i == pressedTool || active) {
                paint.setColor(active ? theme.tonal : theme.keyPressed);
                c.drawRoundRect(r, r.height() / 2, r.height() / 2, paint); // 胶囊
            }
            String n = TOOLS[i].equals("hide") ? "collapse" : TOOLS[i].equals("privacy") && privacyOn ? "privacy_on"
                    : TOOLS[i].equals("mode") ? (mode.equals("hand") ? "handwrite" : "layout_9key") : TOOLS[i];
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

    /** 输入行上离 x 最近的字符边界 */
    private int composeIndexAt(float x) {
        textPaint.setTextSize(14 * dp);
        textPaint.setTypeface(Typeface.DEFAULT);
        float rel = x - 14 * dp;
        int best = 0; float bd = Float.MAX_VALUE;
        for (int i = 0; i <= composing.length(); i++) {
            float d = Math.abs(textPaint.measureText(composing, 0, i) - rel);
            if (d < bd) { bd = d; best = i; }
        }
        return best;
    }

    private void drawCandidates(Canvas c) {
        candRects.clear();
        float top = 0;
        composeBottom = 0;
        if (!composing.isEmpty()) {
            // 输入行：始终是用户实际按下的字母（纠错只体现在候选里），点一下可以移动光标编辑
            textPaint.setTextSize(14 * dp);
            textPaint.setTypeface(Typeface.DEFAULT);
            boolean editing = composeCursor >= 0;
            textPaint.setColor(editing ? theme.accentText : theme.textDim);
            float base = 15 * dp;
            c.drawText(composing, 14 * dp, base, textPaint);
            if (editing) {
                int cc = Math.min(composeCursor, composing.length());
                float cx = 14 * dp + textPaint.measureText(composing, 0, cc);
                paint.setColor(theme.accent);
                c.drawRect(cx - 0.75f * dp, base - 13 * dp, cx + 0.75f * dp, base + 3 * dp, paint);
            }
            top = 16 * dp;
            composeBottom = top + 2 * dp;
        }
        textPaint.setTextSize(18 * dp);
        float x = 6 * dp - candScroll;
        for (int i = 0; i < candidates.size(); i++) {
            String s = candidates.get(i);
            textPaint.setTypeface(i == 0 && highlightFirst ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            String hint = i < hints.size() ? hints.get(i) : "";
            float tw0 = textPaint.measureText(s);
            float hw = 0;
            if (!hint.isEmpty()) { textPaint.setTextSize(11 * dp); hw = textPaint.measureText(hint) + 3 * dp; textPaint.setTextSize(18 * dp); }
            float w = tw0 + hw + 24 * dp;
            RectF r = new RectF(x, top + 3 * dp, x + w, barH - 3 * dp);
            candRects.add(r);
            if (r.right > 0 && r.left < getWidth()) {
                if (i == 0 && highlightFirst) {
                    paint.setColor(theme.candHighlight);
                    c.drawRoundRect(r, r.height() / 2, r.height() / 2, paint);
                }
                textPaint.setColor(i == 0 && highlightFirst ? theme.accentText : theme.text);
                c.drawText(s, x + 12 * dp, centerY(r), textPaint);
                if (!hint.isEmpty()) {
                    float base = centerY(r);
                    textPaint.setTextSize(11 * dp);
                    textPaint.setTypeface(Typeface.DEFAULT);
                    textPaint.setColor(theme.textDim);
                    c.drawText(hint, x + 12 * dp + tw0 + 3 * dp, base, textPaint);
                    textPaint.setTextSize(18 * dp);
                }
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
        if (k.sub != null && k.code.startsWith("T")) {
            // 九键：字母为主，数字在上方
            textPaint.setTypeface(Typeface.DEFAULT);
            textPaint.setTextSize(11 * dp);
            textPaint.setColor(theme.textDim);
            float dw = textPaint.measureText(k.sub);
            c.drawText(k.sub, k.rect.centerX() - dw / 2f, k.rect.centerY() - 7 * dp, textPaint);
            textPaint.setTextSize(17 * dp);
            textPaint.setColor(theme.text);
            float lw = textPaint.measureText(k.label);
            c.drawText(k.label, k.rect.centerX() - lw / 2f, k.rect.centerY() + 13 * dp, textPaint);
            return;
        }
        if (k.sub != null) {
            // 五笔：字母在上，键名字根在下
            textPaint.setTypeface(Typeface.DEFAULT);
            textPaint.setTextSize(17 * dp);
            float lw = textPaint.measureText(k.label);
            c.drawText(k.label, k.rect.centerX() - lw / 2f, k.rect.centerY() + 1 * dp, textPaint);
            textPaint.setTextSize(10.5f * dp);
            textPaint.setColor(theme.textDim);
            float sw = textPaint.measureText(k.sub);
            c.drawText(k.sub, k.rect.centerX() - sw / 2f, k.rect.bottom - 5 * dp, textPaint);
            if (k.alt != null) {
                textPaint.setTextSize(9.5f * dp);
                float aw = textPaint.measureText(k.alt);
                c.drawText(k.alt, k.rect.right - aw - 4 * dp, k.rect.top + 11 * dp, textPaint);
            }
            return;
        }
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
        String ln = layoutName();
        if (ln.equals("t9")) drawT9Column(c);
        if (ln.equals("hand")) drawPad(c);
        for (List<Key> row : rows) for (Key k : row) drawKey(c, k, k == pressed);
        if (pressed != null && !pressed.func && pressed.label.length() == 1 && !secure) {
            String show = altShown ? pressed.alt : pressed.label;
            RectF b = new RectF(pressed.rect.left - 4 * dp, pressed.rect.top - 54 * dp, pressed.rect.right + 4 * dp, pressed.rect.top - 4 * dp);
            paint.setColor(theme.shadow);
            c.drawRoundRect(new RectF(b.left, b.top + 2 * dp, b.right, b.bottom + 2 * dp), 14 * dp, 14 * dp, paint);
            // 气泡用蓝色系：色调底 + 蓝色描边与字；上划/长按出符号时整块变为实心蓝
            paint.setColor(altShown ? theme.accent : theme.tonal);
            c.drawRoundRect(b, 14 * dp, 14 * dp, paint);
            if (!altShown) {
                stroke.setColor(theme.accent);
                stroke.setStrokeWidth(1.5f * dp);
                c.drawRoundRect(new RectF(b.left + 0.75f * dp, b.top + 0.75f * dp, b.right - 0.75f * dp, b.bottom - 0.75f * dp), 14 * dp, 14 * dp, stroke);
            }
            textPaint.setTextSize(26 * dp);
            textPaint.setColor(altShown ? theme.onAccent : theme.accentText);
            float tw = textPaint.measureText(show);
            c.drawText(show, b.centerX() - tw / 2f, centerY(b), textPaint);
        }
    }

    /** 九键左侧：有数字串时列出可选拼音，否则是常用标点 */
    private void drawT9Column(Canvas c) {
        float rad = 7 * dp;
        paint.setColor(theme.keyFunc);
        c.drawRoundRect(t9Col, rad, rad, paint);
        List<String> items = t9Syl.isEmpty() ? java.util.Arrays.asList(T9_PUNCT) : t9Syl;
        float ih = 40 * dp;
        c.save();
        c.clipRect(t9Col);
        t9Rects.clear();
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setTextSize((t9Syl.isEmpty() ? 18 : 16) * dp);
        for (int i = 0; i < items.size(); i++) {
            float y = t9Col.top + i * ih - t9Scroll;
            RectF r = new RectF(t9Col.left, y, t9Col.right, y + ih);
            t9Rects.add(r);
            if (r.bottom < t9Col.top || r.top > t9Col.bottom) continue;
            if (i == pressedT9) {
                paint.setColor(theme.keyPressed);
                c.drawRoundRect(new RectF(r.left + 3 * dp, r.top + 2 * dp, r.right - 3 * dp, r.bottom - 2 * dp), rad, rad, paint);
            }
            textPaint.setColor(theme.text);
            String s = items.get(i);
            float tw = textPaint.measureText(s);
            c.drawText(s, r.centerX() - tw / 2, centerY(r), textPaint);
        }
        t9ContentH = items.size() * ih;
        c.restore();
    }

    private void drawPad(Canvas c) {
        float rad = 14 * dp;
        paint.setColor(theme.key);
        c.drawRoundRect(padRect, rad, rad, paint);
        // 淡淡的田字格，帮助控制字的大小和位置（以板高为边长的正方形）
        float side = padRect.height(), cx = padRect.centerX();
        stroke.setColor(theme.keyFunc);
        stroke.setStrokeWidth(1 * dp);
        RectF sq = new RectF(cx - side / 2 + 8 * dp, padRect.top + 8 * dp, cx + side / 2 - 8 * dp, padRect.bottom - 8 * dp);
        c.drawRoundRect(sq, 10 * dp, 10 * dp, stroke);
        c.drawLine(sq.centerX(), sq.top + 10 * dp, sq.centerX(), sq.bottom - 10 * dp, stroke);
        c.drawLine(sq.left + 10 * dp, sq.centerY(), sq.right - 10 * dp, sq.centerY(), stroke);
        stroke.setColor(theme.accentText);
        stroke.setStrokeWidth(4.5f * dp);
        for (float[] st : ink) drawInk(c, st);
        if (curStroke.size() >= 2) {
            float[] a = new float[curStroke.size()];
            for (int i = 0; i < a.length; i++) a[i] = curStroke.get(i);
            drawInk(c, a);
        }
    }

    private void drawInk(Canvas c, float[] st) {
        Path p = new Path();
        p.moveTo(st[0], st[1]);
        for (int i = 2; i + 1 < st.length; i += 2) p.lineTo(st[i], st[i + 1]);
        if (st.length == 2) p.lineTo(st[0] + 0.5f, st[1]);
        c.drawPath(p, stroke);
    }

    private void drawModes(Canvas c) {
        float top = barH, w = getWidth(), headH = 40 * dp;
        textPaint.setTypeface(Typeface.DEFAULT_BOLD);
        textPaint.setTextSize(15 * dp);
        textPaint.setColor(theme.text);
        modeBack.set(4 * dp, top, 140 * dp, top + headH);
        c.drawText("‹  输入方式", 14 * dp, centerY(modeBack), textPaint);
        modeRects.clear();
        float gx = 10 * dp, gy = top + headH + 4 * dp, gap = 10 * dp;
        float cw = (w - gx * 2 - gap) / 2, chh = (getHeight() - gy - 12 * dp - gap) / 2;
        for (int i = 0; i < MODES.length; i++) {
            float x = gx + (i % 2) * (cw + gap), y = gy + (i / 2) * (chh + gap);
            RectF r = new RectF(x, y, x + cw, y + chh);
            modeRects.add(r);
            boolean sel = MODES[i][0].equals(mode);
            paint.setColor(sel ? theme.tonal : theme.key);
            c.drawRoundRect(r, 20 * dp, 20 * dp, paint);
            if (sel) {
                stroke.setColor(theme.accent);
                stroke.setStrokeWidth(1.5f * dp);
                c.drawRoundRect(new RectF(r.left + 0.75f * dp, r.top + 0.75f * dp, r.right - 0.75f * dp, r.bottom - 0.75f * dp), 20 * dp, 20 * dp, stroke);
            }
            float cr = Math.min(22 * dp, chh / 2 - 10 * dp);
            float ccx = r.left + 16 * dp + cr, ccy = r.centerY();
            paint.setColor(sel ? theme.accent : theme.keyFunc);
            c.drawCircle(ccx, ccy, cr, paint);
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);
            textPaint.setTextSize(cr * 0.9f);
            textPaint.setColor(sel ? theme.onAccent : theme.text);
            float gw = textPaint.measureText(MODES[i][2]);
            c.drawText(MODES[i][2], ccx - gw / 2, ccy - (textPaint.descent() + textPaint.ascent()) / 2f, textPaint);
            textPaint.setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            textPaint.setTextSize(16 * dp);
            textPaint.setColor(sel ? theme.accentText : theme.text);
            c.drawText(MODES[i][1], ccx + cr + 12 * dp, centerY(r), textPaint);
        }
        textPaint.setTypeface(Typeface.DEFAULT);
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
            String s = secure ? "密码框中不显示剪贴板" : privacyOn ? "隐私模式下不记录剪贴板" : "复制的内容会出现在这里";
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
        String ln = layoutName();
        if (ln.equals("t9") || ln.equals("hand")) {
            for (List<Key> row : rows) for (Key k : row) if (k.rect.contains(x, y)) return k;
            return nearest(x, y);
        }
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
        char ch = TouchModel.decode(kx, ky, ln.equals("qwerty") ? listener.keyPrior() : null);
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

    // ================= 按键反馈 =================

    private int vibLevel = 2;          // 0 关 1 轻 2 中 3 强
    private boolean keySound = false;
    private android.os.Vibrator vibrator;
    private android.media.AudioManager audio;

    public void setFeedback(int vib, boolean sound) { vibLevel = vib; keySound = sound; }

    /** 按下即反馈：振动（API 26+ 用可控强度的 VibrationEffect）+ 可选按键音 */
    private void feedback(String code) {
        if (vibLevel > 0) {
            if (vibrator == null) vibrator = (android.os.Vibrator) getContext().getSystemService(Context.VIBRATOR_SERVICE);
            long ms = vibLevel == 1 ? 12 : vibLevel == 2 ? 22 : 35;
            int amp = vibLevel == 1 ? 90 : vibLevel == 2 ? 190 : 255;
            try {
                Class<?> ve = Class.forName("android.os.VibrationEffect");
                Object eff = ve.getMethod("createOneShot", long.class, int.class).invoke(null, ms, amp);
                vibrator.getClass().getMethod("vibrate", ve).invoke(vibrator, eff);
            } catch (Throwable t) {
                try { vibrator.vibrate(ms); } catch (Throwable ignored) { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, 2); }
            }
        }
        if (keySound) {
            if (audio == null) audio = (android.media.AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
            int fx = code == null ? android.media.AudioManager.FX_KEYPRESS_STANDARD
                    : code.equals("DEL") ? android.media.AudioManager.FX_KEYPRESS_DELETE
                    : code.equals("SPACE") ? android.media.AudioManager.FX_KEYPRESS_SPACEBAR
                    : code.equals("ENTER") ? android.media.AudioManager.FX_KEYPRESS_RETURN : android.media.AudioManager.FX_KEYPRESS_STANDARD;
            audio.playSoundEffect(fx, 0.6f);
        }
    }

    // ================= 多指连按 =================
    // 快速输入时第二根手指常在第一根抬起前落下：此时先结算第一根手指的键，再开始新的按键，避免漏键。
    private int activePointer = -1;

    private void pressKey(float x, float y) {
        downX = lastX = x; downY = lastY = y; dragging = false; altShown = false;
        pressed = keyAt(x, y);
        if (pressed != null) {
            feedback(pressed.code);
            if (pressed.code.equals("DEL")) { listener.onKey("DEL"); handler.postDelayed(repeat, 400); }
            else if (pressed.alt != null) handler.postDelayed(longPress, 350);
        }
    }

    private void releaseKey() {
        handler.removeCallbacks(repeat);
        handler.removeCallbacks(longPress);
        Key k = pressed;
        pressed = null;
        if (k != null) {
            if (altShown && k.alt != null) listener.onKey(k.alt);
            else if (!k.code.equals("DEL")) listener.onKey(k.code);
        }
        altShown = false;
    }

    private boolean inKeyArea(float x, float y) {
        if (y < barH || panel != PANEL_KEYS) return false;
        String ln = layoutName();
        if (ln.equals("t9") && t9Col.contains(x, y)) return false;
        if (ln.equals("hand") && padRect.contains(x, y)) return false;
        return true;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int am = e.getActionMasked();
        if (am == MotionEvent.ACTION_POINTER_DOWN) {
            int pi = e.getActionIndex();
            float nx = e.getX(pi), ny = e.getY(pi);
            if (inKeyArea(nx, ny)) {
                if (touchArea == 2) releaseKey();
                touchArea = 2;
                activePointer = e.getPointerId(pi);
                pressKey(nx, ny);
                invalidate();
            }
            return true;
        }
        if (am == MotionEvent.ACTION_POINTER_UP) {
            if (e.getPointerId(e.getActionIndex()) == activePointer && touchArea == 2) {
                releaseKey();
                touchArea = 0;
                activePointer = -1;
                invalidate();
            }
            return true;
        }
        if (am == MotionEvent.ACTION_DOWN) activePointer = e.getPointerId(0);
        int idx = activePointer < 0 ? -1 : e.findPointerIndex(activePointer);
        if (am == MotionEvent.ACTION_UP && (idx < 0 || e.getPointerId(e.getActionIndex()) != activePointer)) {
            // 抬起的是已结算过的手指
            pressed = null; altShown = false; touchArea = 0; activePointer = -1;
            invalidate();
            return true;
        }
        if (idx < 0) idx = 0;
        float x = e.getX(idx), y = e.getY(idx);
        switch (am) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = x; downY = lastY = y; dragging = false; altShown = false;
                touchArea = y < barH ? 1 : (panel == PANEL_KEYS ? 2 : 3);
                if (touchArea == 2 && layoutName().equals("t9") && t9Col.contains(x, y)) touchArea = 4;
                if (touchArea == 2 && layoutName().equals("hand") && padRect.contains(x, y)) touchArea = 5;
                if (touchArea == 4) {
                    pressedT9 = -1;
                    for (int i = 0; i < t9Rects.size(); i++) if (t9Rects.get(i).contains(x, y)) pressedT9 = i;
                } else if (touchArea == 5) {
                    listener.onKey("HW_DOWN"); // 落笔：取消自动上屏计时
                    curStroke.clear();
                    curStroke.add(x); curStroke.add(y);
                } else if (touchArea == 1 && !showingCandidates()) {
                    pressedTool = toolAt(x, y);
                } else if (touchArea == 2) {
                    pressKey(x, y);
                } else if (touchArea == 3 && panel == PANEL_SYM) {
                    pressed = symBottomAt(x, y);
                    if (pressed != null) feedback(pressed.code);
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
                if (touchArea == 5) {
                    int m = curStroke.size();
                    float px = curStroke.get(m - 2), py = curStroke.get(m - 1);
                    if (Math.hypot(x - px, y - py) > 2 * dp) {
                        curStroke.add(Math.max(padRect.left, Math.min(padRect.right, x)));
                        curStroke.add(Math.max(padRect.top, Math.min(padRect.bottom, y)));
                    }
                } else if (touchArea == 4 && dragging) {
                    pressedT9 = -1;
                    t9Scroll = Math.max(0, Math.min(t9Scroll - (y - lastY), Math.max(0, t9ContentH - t9Col.height())));
                } else if (touchArea == 1 && showingCandidates() && dragging) {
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
                if (touchArea == 5) {
                    if (!curStroke.isEmpty()) {
                        float[] a = new float[curStroke.size()];
                        for (int i = 0; i < a.length; i++) a[i] = curStroke.get(i);
                        ink.add(a);
                        curStroke.clear();
                        lastStrokeEnd = System.currentTimeMillis();
                        listener.onStrokes(relStrokes(), padRect.height());
                    }
                } else if (touchArea == 4) {
                    if (!dragging && pressedT9 >= 0 && pressedT9 < t9Rects.size()) {
                        feedback(null);
                        if (t9Syl.isEmpty()) listener.onKey(T9_PUNCT[pressedT9]);
                        else listener.onKey("PY:" + t9Syl.get(pressedT9));
                    }
                    pressedT9 = -1;
                } else if (touchArea == 3 && panel == PANEL_MODE && !dragging) {
                    if (modeBack.contains(x, y)) hidePanel();
                    else for (int i = 0; i < modeRects.size(); i++) if (modeRects.get(i).contains(x, y)) {
                        feedback(null);
                        listener.onTool("mode:" + MODES[i][0]);
                        break;
                    }
                } else if (touchArea == 1) {
                    if (showingCandidates() && !dragging && !composing.isEmpty() && y < composeBottom) {
                        listener.onComposeTap(composeIndexAt(x));
                    } else if (showingCandidates()) {
                        if (!dragging) for (int i = 0; i < candRects.size(); i++) {
                            if (candRects.get(i).contains(x, y)) { listener.onCandidate(i); break; }
                        }
                    } else {
                        int t = toolAt(x, y);
                        if (t >= 0 && t == pressedTool) {
                            feedback(null);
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
                            feedback(null);
                            listener.onKey(SYMS[symTab][pressedSym]);
                        }
                    }
                } else if (touchArea == 2 && pressed != null) {
                    releaseKey();
                }
                activePointer = -1;
                pressed = null;
                pressedTool = -1;
                pressedSym = -1;
                altShown = false;
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                curStroke.clear();
                pressedT9 = -1;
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
