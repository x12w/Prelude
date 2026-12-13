package com.shurufa.ime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;

import java.util.ArrayList;
import java.util.List;

/**
 * 键盘整体自绘。上方 48dp 顶栏：没在打字时是功能按钮，打字时换成拼音 + 候选词。
 * 下方是按键区 / 剪贴板面板 / 符号面板（同样高度，互相切换）。
 * 辅助符号可长按或上划输入。键盘与设置页共用配色，触摸判定仍按原始键位。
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

    // —— 自定义皮肤 ——
    private Skin skin;
    private final Path keyClip = new Path();
    private final Paint iconPaintPlain = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Rect coverSrc = new Rect();
    private final RectF coverDst = new RectF();

    /** 重新读皮肤（设置页预览调用；键盘每次显示时按版本号检查） */
    private static final int LIGHT_TEXT = 0xFFFFFFFF, DARK_TEXT = 0xFF1A1A1A;
    /** 按背景亮度选深/浅文字：亮背景用深字 */
    private static int onLum(float l) { return l > 0.55f ? DARK_TEXT : LIGHT_TEXT; }
    /** 候选栏/工具栏这类没有按键底的文字：手动指定优先，否则有背景图时按顶部亮度自动选 */
    private int barFg() {
        if (skin == null || !skin.on) return theme.text;
        if (skin.textColor != 0) return skin.textColor == 1 ? LIGHT_TEXT : DARK_TEXT;
        if (skin.barLum >= 0) return onLum(skin.barLum);
        return theme.text;
    }
    private int barDim() { return barFg() == theme.text ? theme.dim : (barFg() & 0x00FFFFFF) | 0xB0000000; }

    /** 浅色/深色模式改了：重新取色 */
    public void reloadTheme() {
        theme = previewProfile != null ? new PreludeUi(getContext(), previewProfile.palette) : new PreludeUi(getContext());
        if (getParent() instanceof KeyboardDock) ((KeyboardDock) getParent()).refreshBackground();
        invalidate();
    }

    public void reloadSkin() {
        if (previewProfile != null) { setPreview(previewProfile); return; }
        skin = Skin.load(getContext()); invalidate();
    }

    /** 设置页预览：固定显示某套方案（配色 + 图片），不跟随当前方案 */
    private Skin.Profile previewProfile;
    private boolean trial;

    /** 试打页不提供真实剪贴板、隐私开关或悬浮窗口等会影响输入法会话的工具。 */
    void setTrial() {
        trial = true;
        layout(getWidth());
        invalidate();
    }
    public void setPreview(Skin.Profile p) {
        previewProfile = p;
        theme = new PreludeUi(getContext(), p.palette);
        skin = Skin.load(getContext(), p);
        if (getParent() instanceof KeyboardDock) ((KeyboardDock) getParent()).refreshBackground();
        invalidate();
    }

    /** 背景图按"居中裁剪"铺满整个键盘 */
    private void drawCover(Canvas c, Bitmap b) {
        float vw = getWidth(), vh = getHeight(), bw = b.getWidth(), bh = b.getHeight();
        float k = Math.max(vw / bw, vh / bh);
        float sw = vw / k, sh = vh / k;
        coverSrc.set(Math.round((bw - sw) / 2), Math.round((bh - sh) / 2), Math.round((bw + sw) / 2), Math.round((bh + sh) / 2));
        coverDst.set(0, 0, vw, vh);
        c.drawBitmap(b, coverSrc, coverDst, iconPaintPlain);
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) return;
        Context ctx = getContext();
        if (previewProfile != null) return;
        if (skin == null || skin.version != Skin.version(ctx)) reloadSkin();
        if (theme == null || PreludeUi.paletteOf(ctx) != theme.palette || PreludeUi.isDark(ctx) != theme.dark) {
            reloadTheme();
        }
        if (getParent() instanceof KeyboardDock) ((KeyboardDock) getParent()).refreshBackground();
        if (ctx instanceof InputMethodService) {
            Window window = ((InputMethodService) ctx).getWindow().getWindow();
            if (window != null) {
                window.setNavigationBarColor(theme.keyboard);
                View decor = window.getDecorView();
                int flags = decor.getSystemUiVisibility();
                // SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR 从 API 26 开始可用。
                decor.setSystemUiVisibility(theme.dark ? flags & ~0x10 : flags | 0x10);
            }
        }
    }

    // —— 品牌图标（白色 PNG 作为蒙版，按主题着色）——
    private final java.util.HashMap<String, android.graphics.Bitmap> icons = new java.util.HashMap<>();
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    private final android.util.SparseArray<android.graphics.ColorFilter> tints = new android.util.SparseArray<>();
    private final RectF iconTarget = new RectF();
    private final Rect symbolBounds = new Rect();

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
        android.graphics.ColorFilter filter = tints.get(color);
        if (filter == null) {
            filter = new android.graphics.PorterDuffColorFilter(color, android.graphics.PorterDuff.Mode.SRC_IN);
            tints.put(color, filter);
        }
        iconPaint.setColorFilter(filter);
        iconTarget.set(cx - h, cy - h, cx + h, cy + h);
        c.drawBitmap(b, null, iconTarget, iconPaint);
        return true;
    }

    /** 功能键对应的图标名，没有则显示文字 */
    /** 快速输入图标：与品牌线性图标同粗细的闪电（套在圆角框里） */
    private void drawQuickIcon(Canvas c, float cx, float cy, int color, float scale) {
        float u = dp * scale;
        stroke.setColor(color);
        stroke.setStrokeWidth(1.8f * u);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        c.drawRoundRect(cx - 9.5f * u, cy - 9.5f * u, cx + 9.5f * u, cy + 9.5f * u, 4.5f * u, 4.5f * u, stroke);
        Path b = new Path();
        b.moveTo(cx + 1.5f * u, cy - 6.5f * u);
        b.lineTo(cx - 3.5f * u, cy + 1f * u);
        b.lineTo(cx + 0.5f * u, cy + 1f * u);
        b.lineTo(cx - 1.5f * u, cy + 6.5f * u);
        b.lineTo(cx + 3.5f * u, cy - 1f * u);
        b.lineTo(cx - 0.5f * u, cy - 1f * u);
        b.close();
        c.drawPath(b, stroke);
    }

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

    // 符号走键盘上的"符"键，顶栏这格给快速输入
    private static final String[] TOOLS = {"mode", "clipboard", "quick", "emoji", "privacy", "float", "settings", "hide"};
    /** 输入方式：id、名称、卡片上的字 */
    static final String[][] MODES = {{"qwerty", "全键拼音", "拼"}, {"t9", "九键拼音", "九"}, {"wubi", "五笔", "五"}, {"hand", "手写", "写"}, {"fullhand", "全屏手写", "全"}};
    // 五笔 86 键名字根（a..z，z 为学习键）
    private static final String[] WUBI_ROOT = "工 子 又 大 月 土 王 目 水 日 口 田 山 已 火 之 金 白 木 禾 立 女 人 纟 言 ？".split(" ");
    private static final String[] T9_LETTERS = {"", "", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ"};
    private static final String[] T9_PUNCT = "， 。 ？ ！ … ： ； 、 ～ @".split(" ");
    private static final String[] SYM_TABS = {"常用", "数字", "中文", "英文", "数学", "序号", "箭头", "😀"};   // 最后一个切到表情面板
    private static final String[][] SYMS = {
            "， 。 ？ ！ 、 ： ； “ ” ‘ ’ （ ） 《 》 … — ～ · @ # % & * + - = / \\ ¥".split(" "),
            "1 2 3 4 5 6 7 8 9 0 . , : / + - × ÷ = % ( ) ° ¥ $ € # @ * ~".split(" "),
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
    private PreludeUi theme;
    private final List<List<Key>> rows = new ArrayList<>();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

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

    private static final int PANEL_KEYS = 0, PANEL_CLIP = 1, PANEL_SYM = 2, PANEL_MODE = 3, PANEL_EMOJI = 4, PANEL_QUICK = 5, PANEL_MORE = 6;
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
                listener.onKey("DEL_REPEAT");
                handler.postDelayed(this, 60);
            }
        }
    };
    private final Runnable longPress = new Runnable() {
        public void run() {
            if (pressed != null && pressed.alt != null) {
                altShown = true;
                if (vibLevel > 0) { if (haptics == null) haptics = new Haptics(getContext()); haptics.tap(KeyboardView.this, Math.min(3, vibLevel + 1), vibMode); }
                invalidate();
            }
        }
    };

    private final float barH, pad;
    private float rowH;

    public KeyboardView(Context ctx, Listener l) {
        super(ctx);
        final Paint glyphPaint = new Paint();
        Emoji.glyph = new Emoji.Glyph() { public boolean has(String e) { return glyphPaint.hasGlyph(e); } };
        try { animScale = android.provider.Settings.Global.getFloat(ctx.getContentResolver(), android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f); } catch (Throwable ignored) { }   // 系统关闭动画时不做过渡
        listener = l;
        dp = ctx.getResources().getDisplayMetrics().density;
        barH = KeyboardSize.BAR * dp; rowH = KeyboardSize.BASE_ROW * dp; pad = KeyboardSize.PAD * dp;
        theme = new PreludeUi(ctx);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        for (int i = 0; i < toolRects.length; i++) toolRects[i] = new RectF();
        buildRows();
    }

    /** 实际使用的布局：英文时总是全键 */
    private String layoutName() { return !chinese ? "qwerty" : isFullHand() ? "hand" : mode; }
    /** 全屏手写：键盘部分与手写相同，另外由输入法在键盘上方叠一层透明书写区（HandOverlay） */
    public boolean isFullHand() { return chinese && "fullhand".equals(mode); }
    private boolean handLayout() { return layoutName().equals("hand"); }
    /** 键盘区行数：手写书写板加高到 4 行 */
    int keyRows() {
        if (isFullHand()) return panel == PANEL_KEYS ? 1 : 4;   // 全屏手写：键盘只剩一行按键，打开面板时临时恢复高度
        return handLayout() ? 5 : 4;
    }
    private void shapeChanged() { requestLayout(); if (shapeListener != null) shapeListener.run(); }
    int keyboardColor() { return theme.keyboard; }
    int heightFor(float row) { return (int) (barH + row * keyRows() + pad * 2); }
    public int desiredHeight() { return heightFor(rowH); }

    /** 由 KeyboardDock 在测量子视图之前调用。绘制、命中和触摸纠错统一使用 rowH。 */
    void prepareDockedRow(float row) {
        if (rowH == row) return;
        rowH = row;
        layout(getWidth());
        invalidate();
    }

    // —— 悬浮键盘：宽度由外层决定，按键行高按比例缩小 ——
    private boolean floatingOn = false;
    public boolean isFloating() { return floatingOn; }
    public void setFloating(boolean on, float rowScale) {
        float nh = KeyboardSize.BASE_ROW * dp * (on ? rowScale : 1f);
        if (on == floatingOn && Math.abs(nh - rowH) < 0.5f) return;
        floatingOn = on;
        rowH = nh;
        layout(getWidth());
        requestLayout();
        invalidate();
    }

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

    private int touchLearned;
    private static boolean touchLoaded;

    private void loadTouchOffset() {
        if (touchLoaded) return;
        touchLoaded = true;
        android.content.SharedPreferences p = getContext().getSharedPreferences("settings", Context.MODE_PRIVATE);
        TouchModel.offsetX = p.getFloat("touch_ox", 0f);
        TouchModel.offsetY = p.getFloat("touch_oy", 0f);
    }

    private void saveTouchOffset() {
        getContext().getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putFloat("touch_ox", (float) TouchModel.offsetX).putFloat("touch_oy", (float) TouchModel.offsetY).apply();
    }

    /** 设置"按键字母显示"：true 时字母键显示大写（输入仍按大写键状态） */
    private boolean upperLabels() {
        return getContext().getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("key_upper", false);
    }

    /** 设置改了大小写显示等：重建按键 */
    public void reloadKeys() { buildRows(); requestLayout(); invalidate(); }

    private void buildRows() {
        loadTouchOffset();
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
                String code = shift ? s.toUpperCase() : s;
                String label = shift || upperLabels() ? s.toUpperCase() : s;
                String alt = i == 0 ? String.valueOf(ROW1_ALT.charAt(k)) : i == 1 ? (chinese ? ROW2_ALT_CN : ROW2_ALT_EN)[k] : (chinese ? ROW3_ALT_CN : ROW3_ALT_EN)[k];
                Key key = new Key(label, code, alt, 1f, false);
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
        // 1 键是分词，和其他数字键同样式；所有数字键长按/上划输入对应数字
        for (int d = 1; d <= 9; d++) {
            int idx = d - 1;
            Key k = new Key(d == 1 ? "分词" : upperLabels() ? T9_LETTERS[d] : T9_LETTERS[d].toLowerCase(), "T" + d, String.valueOf(d), 1, false).at(1.2f + idx % 3, idx / 3, 1, 1);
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
        if (isFullHand()) {
            // 全屏手写：书写全在上方整块画布，键盘只留一行按键（宽度合计 10 个单位）
            String[][] ks = {{chinese ? "中" : "En", "LANG", "1.1"}, {"符", "SYM", "1.1"}, {"，", "，", "0.9"}, {"空格", "SPACE", "2.3"},
                    {"。", "。", "0.9"}, {"⌫", "DEL", "1.2"}, {"重写", "CLEAR", "1.2"}, {"⏎", "ENTER", "1.3"}};
            float fx = 0;
            for (String[] k : ks) {
                float wgt = Float.parseFloat(k[2]);
                boolean func = !k[1].equals("SPACE") && !k[1].equals("，") && !k[1].equals("。");
                all.add(new Key(k[0], k[1], null, wgt, func).at(fx, 0, wgt, 1));
                fx += wgt;
            }
            rows.add(all);
            return;
        }
        all.add(new Key("⌫", "DEL", null, 1, true).at(8.4f, 0, 1.6f, 2));
        all.add(new Key("重写", "CLEAR", null, 1, true).at(8.4f, 2, 1.6f, 2));
        float x = 0;
        for (Key k : bottomRow()) { all.add(k.at(x, 4, k.weight, 1)); x += k.weight; }
        rows.add(all);
    }

    public void setMode(String m) {
        if (m == null) m = "qwerty";
        if (m.equals(mode)) return;
        mode = m;
        clearInk();
        t9Syl = new ArrayList<>();
        buildRows();
        requestLayout();
        invalidate();
        if (shapeListener != null) shapeListener.run();
    }

    /** 键盘高度或是否全屏手写变化时通知输入法（调整叠加书写层） */
    private Runnable shapeListener;
    public void setShapeListener(Runnable r) { shapeListener = r; }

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
        inkChanged();
        lastStrokeEnd = System.currentTimeMillis();
        listener.onStrokes(relStrokes(), strokeSide());
        invalidate();
        return true;
    }

    public void clearInk() { ink.clear(); curStroke.clear(); lastStrokeEnd = 0; invalidate(); inkChanged(); }

    /** 全屏手写时字的大小不固定，side 传 -1 让识别前按笔迹外框归一化 */
    private float strokeSide() { return isFullHand() ? -1 : padRect.height(); }

    // —— 全屏手写：叠加层的笔画用本视图坐标（键盘上方为负 y）——
    private Runnable inkListener;
    public void setInkListener(Runnable r) { inkListener = r; }
    private void inkChanged() { if (inkListener != null) inkListener.run(); }
    public List<float[]> inkStrokes() { return ink; }
    public int inkColor() { return theme.accent; }
    public int hintColor() { return theme.dim; }
    public void overlayDown() { listener.onKey("HW_DOWN"); }
    public void overlayStroke(float[] pts) {
        if (pts.length < 2) return;
        ink.add(pts);
        lastStrokeEnd = System.currentTimeMillis();
        listener.onStrokes(relStrokes(), strokeSide());
        invalidate();
        inkChanged();
    }

    public void showModes() { panel = PANEL_MODE; invalidate(); if (isFullHand()) shapeChanged(); }
    // —— emoji 面板 ——
    private int emojiTab = 1;
    private List<String> recentEmoji = new ArrayList<>();
    public void setRecentEmoji(List<String> r) { recentEmoji = r == null ? new ArrayList<String>() : r; if (panel == PANEL_EMOJI) invalidate(); }
    public void showEmoji() { panel = PANEL_EMOJI; panelScroll = 0; emojiTab = recentEmoji.isEmpty() ? 1 : 0; invalidate(); if (isFullHand()) shapeChanged(); }
    public boolean isEmoji() { return panel == PANEL_EMOJI; }
    private boolean gridPanel() { return panel == PANEL_SYM || panel == PANEL_EMOJI; }
    private String[] gridTabs() { return panel == PANEL_EMOJI ? Emoji.TABS : SYM_TABS; }
    private int gridTab() { return panel == PANEL_EMOJI ? emojiTab : symTab; }
    private final java.util.HashMap<Integer, String[]> emojiShown = new java.util.HashMap<>();
    private String[] gridItems() {
        if (panel != PANEL_EMOJI) return SYMS[symTab];
        if (emojiTab == 0) return recentEmoji.toArray(new String[0]);
        String[] f = emojiShown.get(emojiTab);
        if (f == null) {   // 去掉系统字体显示不了的表情
            ArrayList<String> l = new ArrayList<>();
            for (String e : Emoji.CATS[emojiTab]) if (Emoji.canShow(e)) l.add(e);
            emojiShown.put(emojiTab, f = l.toArray(new String[0]));
        }
        return f;
    }
    public boolean isModes() { return panel == PANEL_MODE; }

    public void setChinese(boolean c) { chinese = c; shift = false; capsLock = false; buildRows(); requestLayout(); invalidate(); if (shapeListener != null) shapeListener.run(); }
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

    /** 仅更新拼音行，保留候选滚动位置、手势和正在进行的候选过渡。 */
    void setComposingOnly(String value) {
        if (secure || composing.isEmpty() || composeCursor >= 0 || value.equals(composing)) return;
        composing = value;
        invalidate();
    }

    // —— 候选栏 → 工具栏的切换延后：删光拼音、上屏、重新联想等时候选会短暂为空，
    //    这里先保留旧候选（不可点），短时间内来了新候选就直接过渡，真的没有才切回工具栏，避免闪一下工具栏 ——
    private static final long TOOLS_HOLD_MS = 260;
    private boolean holdingCands = false;
    private final Runnable releaseHold = new Runnable() { public void run() {
        if (!holdingCands) return;
        holdingCands = false;
        candidates = new ArrayList<>(); hints = new ArrayList<>(); candAnimStart = 0; candScroll = 0;
        invalidate();
    } };
    /** 立即切到工具栏（用户主动点"更多"、换输入框等，不需要延后） */
    public void showToolsNow() { removeCallbacks(releaseHold); if (holdingCands) releaseHold.run(); }
    boolean holding() { return holdingCands; }
    /** 联想结果还在路上：把保留时间延长到 ms（结果到了或确认为空时由输入法结束保留） */
    public void extendHold(long ms) { if (holdingCands) { removeCallbacks(releaseHold); postDelayed(releaseHold, ms); } }

    public void setState(String composing, List<String> cands, List<String> hints) {
        if (secure) { composing = null; cands = null; hints = null; }
        List<String> next = cands == null ? new ArrayList<String>() : cands;
        boolean toTools = (composing == null || composing.isEmpty()) && next.isEmpty();
        if (toTools && !secure && panel == PANEL_KEYS && (!candidates.isEmpty() || holdingCands) && isAttachedToWindow()) {
            if (!holdingCands) { holdingCands = true; postDelayed(releaseHold, TOOLS_HOLD_MS); }
            this.composing = ""; composeCursor = -1;   // 输入行清掉，候选先留着
            invalidate();
            return;
        }
        if (holdingCands) { holdingCands = false; removeCallbacks(releaseHold); }
        // 有旧候选、也有新候选且内容变了：做一次淡入淡出过渡（滚动过的候选栏不做，避免错位）
        if (!candidates.isEmpty() && !next.isEmpty() && !next.equals(candidates) && candScroll == 0 && panel == PANEL_KEYS) {
            oldCands = candidates; oldHints = this.hints; oldHighlight = highlightFirst;
            candAnimStart = android.os.SystemClock.uptimeMillis();
        } else candAnimStart = 0;
        this.composing = composing == null ? "" : composing;
        this.candidates = next;
        this.hints = hints == null ? new ArrayList<String>() : hints;
        candScroll = 0;
        invalidate();
    }

    public void showClipboard(List<String> items) { clips = items; panel = PANEL_CLIP; panelScroll = 0; invalidate(); if (isFullHand()) shapeChanged(); }
    public void showSymbols() { panel = PANEL_SYM; panelScroll = 0; invalidate(); if (isFullHand()) shapeChanged(); }
    public void hidePanel() { boolean was = panel != PANEL_KEYS; panel = PANEL_KEYS; invalidate(); if (was && isFullHand()) shapeChanged(); }
    public boolean isClipboard() { return panel == PANEL_CLIP; }
    private boolean clipOff = false;   // 剪贴板记录未开启：面板给出"开启"入口
    public void setClipOff(boolean off) { clipOff = off; if (panel == PANEL_CLIP) invalidate(); }
    // —— 快速输入面板（与剪贴板面板同样式）——
    private List<String> quick = new ArrayList<>();
    public void showQuick(List<String> items) { quick = items; panel = PANEL_QUICK; panelScroll = 0; invalidate(); if (isFullHand()) shapeChanged(); }
    public boolean isQuick() { return panel == PANEL_QUICK; }
    private boolean listPanel() { return panel == PANEL_CLIP || panel == PANEL_QUICK; }

    // —— 展开选词表（左：拼音分组；右：网格候选） ——
    private List<String> moreLabels = new ArrayList<>();
    private List<List<String>> moreItems = new ArrayList<>();
    private int moreSel = 0;
    private float moreLeftScroll = 0, moreLeftH = 0;
    private final ArrayList<RectF> moreTabRects = new ArrayList<>(), moreCellRects = new ArrayList<>();
    private final RectF moreDel = new RectF(), moreBack = new RectF(), moreRect = new RectF();
    private int pressedMore = -1;

    public void showMore(List<String> labels, List<List<String>> items, int sel) {
        boolean same = panel == PANEL_MORE && labels.equals(moreLabels);
        moreLabels = labels; moreItems = items; moreSel = Math.max(0, Math.min(sel, labels.size() - 1));
        if (!same) { panelScroll = 0; moreLeftScroll = 0; }
        panel = PANEL_MORE;
        invalidate();
        if (isFullHand()) shapeChanged();
    }
    public boolean isMore() { return panel == PANEL_MORE; }
    private float moreLeftW() { return 78 * dp; }

    private void drawMore(Canvas c) {
        float top = barH, w = getWidth(), h = getHeight(), lw = moreLeftW();
        float btnH = 44 * dp;
        // 左列底色
        paint.setColor(PreludeUi.blend(theme.keyboard, theme.key, .55f));
        c.drawRect(0, top, lw, h, paint);
        // 底部：删除、返回
        moreDel.set(6 * dp, h - 2 * btnH - 6 * dp, lw - 6 * dp, h - btnH - 8 * dp);
        moreBack.set(6 * dp, h - btnH - 4 * dp, lw - 6 * dp, h - 6 * dp);
        for (RectF r : new RectF[]{moreDel, moreBack}) {
            boolean t = activePointer >= 0 && touchArea == 3 && r.contains(downX, downY);
            paint.setColor(t ? theme.keyPressed : theme.keyFunc);
            c.drawRoundRect(r, 12 * dp, 12 * dp, paint);
        }
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setTextSize(15 * dp);
        textPaint.setColor(theme.text);
        drawCenter(c, "⌫", moreDel);
        drawCenter(c, "返回", moreBack);
        // 分组标签（可滚动）
        float listBottom = moreDel.top - 4 * dp;
        c.save();
        c.clipRect(0, top, lw, listBottom);
        moreTabRects.clear();
        float y = top + 4 * dp - moreLeftScroll;
        textPaint.setTextSize(14 * dp);
        for (int i = 0; i < moreLabels.size(); i++) {
            RectF r = new RectF(4 * dp, y, lw - 4 * dp, y + 42 * dp);
            moreTabRects.add(r);
            if (i == moreSel) {
                paint.setColor(theme.tonal);
                c.drawRoundRect(r, 12 * dp, 12 * dp, paint);
            }
            textPaint.setColor(i == moreSel ? theme.accent : barFg());
            textPaint.setTypeface(i == moreSel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            String label = moreLabels.get(i);
            CharSequence el = TextUtils.ellipsize(label, new TextPaint(textPaint), r.width() - 8 * dp, TextUtils.TruncateAt.END);
            drawCenter(c, el.toString(), r);
            y += 44 * dp;
        }
        moreLeftH = y + moreLeftScroll - top;
        c.restore();
        // 右侧网格
        c.save();
        c.clipRect(lw, top, w, h);
        moreCellRects.clear();
        List<String> items = moreSel < moreItems.size() ? moreItems.get(moreSel) : new ArrayList<String>();
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setTextSize(18 * dp);
        float x0 = lw + 6 * dp, x = x0, cellH = 46 * dp, gap = 5 * dp;
        y = top + 6 * dp - panelScroll;
        for (int i = 0; i < items.size(); i++) {
            String s = items.get(i);
            float cw = Math.max(52 * dp, textPaint.measureText(s) + 26 * dp);
            cw = Math.min(cw, w - x0 - 6 * dp);
            if (x + cw > w - 6 * dp && x > x0) { x = x0; y += cellH + gap; }
            RectF r = new RectF(x, y, x + cw, y + cellH);
            moreCellRects.add(r);
            if (r.bottom > top && r.top < h) {
                boolean t = i == pressedMore && !dragging;
                paint.setColor(t ? theme.keyPressed : theme.key);
                paint.setAlpha(skinAlpha());
                c.drawRoundRect(r, 12 * dp, 12 * dp, paint);
                paint.setAlpha(255);
                textPaint.setColor(theme.text);
                CharSequence el = TextUtils.ellipsize(s, new TextPaint(textPaint), r.width() - 16 * dp, TextUtils.TruncateAt.END);
                drawCenter(c, el.toString(), r);
            }
            x += cw + gap;
        }
        panelContentH = y + cellH + panelScroll - top + 8 * dp;
        if (items.isEmpty()) {
            textPaint.setColor(barDim());
            textPaint.setTextSize(14 * dp);
            String tip = "没有候选";
            c.drawText(tip, lw + (w - lw - textPaint.measureText(tip)) / 2, top + 60 * dp, textPaint);
        }
        c.restore();
    }

    private int skinAlpha() { return skin != null && skin.on && skin.img[0] != null ? 200 : 255; }

    private void drawCenter(Canvas c, String s, RectF r) {
        c.drawText(s, r.centerX() - textPaint.measureText(s) / 2, centerY(r), textPaint);
    }
    public boolean isSymbols() { return panel == PANEL_SYM; }

    private boolean showingCandidates() { return !composing.isEmpty() || !candidates.isEmpty() || holdingCands; }
    /** 候选栏正显示候选（重新联想时据此决定是否先保留旧显示） */
    public boolean showingCandidatesNow() { return !candidates.isEmpty() && panel == PANEL_KEYS; }
    /** 保留候选显示、清掉输入行（删光拼音后等联想结果时用） */
    public void holdCandidates() { if (!composing.isEmpty()) { composing = ""; composeCursor = -1; invalidate(); } }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        setMeasuredDimension(MeasureSpec.getSize(wSpec), desiredHeight());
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
            if (isFullHand()) padRect.setEmpty();
            else padRect.set(pad + pad, y + pad, pad + 8.4f * gu - pad, y + 4 * rowH - pad);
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
        // 模式键显示当前布局，其余按钮均匀分配剩余宽度，整列都能响应点击。
        float first = Math.min(90 * dp, w * (isFullHand() ? .34f : .255f));
        float step = (w - first - 12 * dp) / (toolRects.length - 1);
        toolRects[0].set(6 * dp, 0, 6 * dp + first, barH);
        for (int i = 1; i < toolRects.length; i++) {
            float left = 6 * dp + first + (i - 1) * step;
            toolRects[i].set(left, 0, left + step, barH);
            if (trial) {
                if (TOOLS[i].equals("hide")) toolRects[i].set(w - 46 * dp, 0, w, barH);
                else if (TOOLS[i].equals("emoji")) toolRects[i].set(w - 92 * dp, 0, w - 46 * dp, barH);
                else toolRects[i].setEmpty();
            }
        }
        // 符号面板底栏
        symBottom.clear();
        float by = barH + pad + rowH * (keyRows() - 1);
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
        if (skin != null && skin.on && skin.img[0] != null) drawCover(c, skin.img[0]);
        else c.drawColor(theme.keyboard);
        if (showingCandidates()) drawCandidates(c); else drawToolbar(c);
        if (listPanel()) drawClipboard(c);
        else if (gridPanel()) drawSymbols(c);
        else if (panel == PANEL_MODE) drawModes(c);
        else if (panel == PANEL_MORE) drawMore(c);
        else drawKeys(c);
    }

    private String modeLabel() {
        if (!chinese) return "英文";
        switch (mode) {
            case "t9": return "九键";
            case "hand": return "手写";
            case "fullhand": return "全屏手写";
            case "wubi": return "五笔";
            default: return "全拼";
        }
    }

    private void drawToolbar(Canvas c) {
        if (secure) {
            // 密码框：顶栏明确提示已自动进入隐私保护，只保留收起按钮
            RectF last = toolRects[TOOLS.length - 1];
            RectF pill = new RectF(10 * dp, barH / 2 - 16 * dp, last.left - 6 * dp, barH / 2 + 16 * dp);
            paint.setColor(theme.tonal);
            c.drawRoundRect(pill, 16 * dp, 16 * dp, paint);
            drawBrandIcon(c, "privacy_on", pill.left + 20 * dp, pill.centerY(), 20, theme.accent);
            textPaint.setTypeface(PreludeUi.MEDIUM);
            textPaint.setTextSize(13.5f * dp);
            textPaint.setColor(theme.onTonal);
            c.drawText("密码输入 · 不显示候选，不记录", pill.left + 36 * dp, centerY(pill), textPaint);
            boolean p = pressedTool == TOOLS.length - 1;
            drawBrandIcon(c, "collapse", last.centerX(), last.centerY() + dp, 23, p ? barFg() : barDim());
            return;
        }
        if (trial) {
            textPaint.setTypeface(Typeface.DEFAULT);
            textPaint.setTextSize(13 * dp);
            textPaint.setColor(barDim());
            String hint = getParent() instanceof KeyboardDock && ((KeyboardDock) getParent()).constrained()
                    ? "已适配屏幕高度" : "试打不留记录";
            float left = toolRects[0].right;
            float room = getWidth() - 92 * dp - left;
            if (textPaint.measureText(hint) <= room)
                c.drawText(hint, left + (room - textPaint.measureText(hint)) / 2, centerY(toolRects[0]), textPaint);
        }
        for (int i = 0; i < TOOLS.length; i++) {
            RectF r = toolRects[i];
            if (r.isEmpty()) continue;
            float x = r.centerX(), y = r.centerY() + dp;
            boolean active = (TOOLS[i].equals("privacy") && privacyOn) || (TOOLS[i].equals("clipboard") && panel == PANEL_CLIP) || (TOOLS[i].equals("quick") && panel == PANEL_QUICK)
                    || (TOOLS[i].equals("symbols") && panel == PANEL_SYM) || (TOOLS[i].equals("emoji") && panel == PANEL_EMOJI) || (TOOLS[i].equals("mode") && panel == PANEL_MODE);
            if (i == 0 || i == pressedTool || active) {
                float half = i == 0 ? r.width() * .5f - 3 * dp : Math.min(19 * dp, r.width() * .5f);
                paint.setColor(i == pressedTool ? theme.keyPressed : active ? theme.accent : theme.tonal);
                c.drawRoundRect(x - half, y - 17 * dp, x + half, y + 17 * dp, 20 * dp, 20 * dp, paint);
            }
            int tint = i == pressedTool ? barFg() : active ? theme.onAccent : i == 0 ? theme.onTonal : barDim();
            if (i == 0) {
                textPaint.setTypeface(PreludeUi.MEDIUM);
                textPaint.setTextSize(14 * dp);
                textPaint.setColor(tint);
                String label = modeLabel();
                float start = x - (textPaint.measureText(label) + 17 * dp) / 2;
                c.drawText(label, start, centerY(r) + dp, textPaint);
                float arrow = start + textPaint.measureText(label) + 11 * dp;
                stroke.setColor(tint);
                stroke.setStrokeWidth(1.8f * dp);
                float direction = (active ? -1 : 1) * dp;
                c.drawLine(arrow - 4 * dp, y - 2 * direction, arrow, y + 2 * direction, stroke);
                c.drawLine(arrow, y + 2 * direction, arrow + 4 * dp, y - 2 * direction, stroke);
                continue;
            }
            String name = TOOLS[i].equals("hide") ? "collapse" : TOOLS[i].equals("privacy") && privacyOn ? "privacy_on" : TOOLS[i];
            if (TOOLS[i].equals("float")) {
                if (floatingOn) {
                    paint.setColor(theme.accent);
                    c.drawRoundRect(x - 19 * dp, y - 17 * dp, x + 19 * dp, y + 17 * dp, 20 * dp, 20 * dp, paint);
                }
                drawFloatIcon(c, x, y, floatingOn ? theme.onAccent : tint);
            }
            else if (TOOLS[i].equals("quick")) drawQuickIcon(c, x, y, tint, 1f);
            else drawBrandIcon(c, name, x, y, 23, tint);
        }
    }

    // 绘制与触控共用原点、字号和字重。长串输入时优先让编辑光标留在可见范围内。
    private float composeOrigin;

    private void composeFont() {
        textPaint.setTextSize(14 * dp);
        textPaint.setTypeface(PreludeUi.MEDIUM);
    }

    private int composeIndexAt(float x) {
        composeFont();
        float rel = x - composeOrigin;
        float previous = 0;
        for (int i = 1; i <= composing.length(); i++) {
            float right = textPaint.measureText(composing, 0, i);
            if (rel < (previous + right) * .5f) return i - 1;
            previous = right;
        }
        return composing.length();
    }

    /** 候选栏最右侧固定的收起按钮（打字时也在） */
    private final RectF hideRect = new RectF();
    private float hideW() { return 46 * dp; }
    /** 正在输入且有候选时，收起按钮左边放"展开选词表"按钮 */
    private float moreW() { return !composing.isEmpty() && (!candidates.isEmpty() || panel == PANEL_MORE) && !secure ? 42 * dp : 0; }
    private float composeBottomFor() { return composing.isEmpty() ? 0 : 18 * dp; }

    /** 不在组合时（联想、手写改选），收起按钮左边放"更多"按钮（与打字时的展开按钮同一位置），点了回到工具栏。
     *  候选从同一个起点、同一条中线排列，有无输入切换时候选位置不跳动 */
    private final RectF toolsRect = new RectF();
    private boolean toolsOn() { return composing.isEmpty(); }
    private float candListRight = Float.MAX_VALUE;   // 候选可见区域右边界（右侧按钮的独立区域不属于候选）
    private float toolsW() { return 0; }
    private static final float CAND_TOP_DP = 18;   // 候选行上沿：始终给输入行留位置
    private float candMidY() { return (CAND_TOP_DP * dp + barH) / 2 + dp; }

    private void drawCandidates(Canvas c) {
        hideRect.set(getWidth() - hideW(), 0, getWidth(), barH);
        float listRight = hideRect.left;
        if (toolsOn()) {
            toolsRect.set(hideRect.left - 42 * dp, 0, hideRect.left, barH);
            listRight = toolsRect.left;
            boolean t = activePointer >= 0 && touchArea == 1 && toolsRect.contains(downX, downY);
            paint.setColor(PreludeUi.blend(theme.keyboard, theme.dim, .25f));
            c.drawRect(toolsRect.left, candMidY() - 9 * dp, toolsRect.left + dp, candMidY() + 9 * dp, paint);
            // 关闭候选栏（回到工具栏）：× 图标
            Paint xp = new Paint(Paint.ANTI_ALIAS_FLAG);
            xp.setStyle(Paint.Style.STROKE); xp.setStrokeWidth(2.2f * dp); xp.setStrokeCap(Paint.Cap.ROUND);
            xp.setColor(t ? theme.text : theme.dim);
            float xc = toolsRect.centerX(), yc = candMidY(), r = 6 * dp;
            c.drawLine(xc - r, yc - r, xc + r, yc + r, xp);
            c.drawLine(xc - r, yc + r, xc + r, yc - r, xp);
        } else toolsRect.setEmpty();
        if (moreW() > 0) {
            moreRect.set(hideRect.left - moreW(), composeBottomFor(), hideRect.left, barH);
            listRight = moreRect.left;
        } else moreRect.setEmpty();
        c.save();
        candListRight = listRight;
        c.clipRect(0, 0, listRight, barH);
        drawCandidateList(c);
        c.restore();
        if (moreW() > 0) {
            // 展开选词表按钮：向下箭头，展开时为向上
            boolean t = activePointer >= 0 && touchArea == 1 && moreRect.contains(downX, downY);
            paint.setColor(PreludeUi.blend(theme.keyboard, theme.dim, .25f));
            c.drawRect(moreRect.left, candMidY() - 9 * dp, moreRect.left + dp, candMidY() + 9 * dp, paint);
            float cx = moreRect.centerX(), cy = candMidY(), a = 6 * dp;
            Paint sp = new Paint(Paint.ANTI_ALIAS_FLAG);
            sp.setStyle(Paint.Style.STROKE); sp.setStrokeWidth(2.2f * dp); sp.setStrokeCap(Paint.Cap.ROUND); sp.setStrokeJoin(Paint.Join.ROUND);
            sp.setColor(panel == PANEL_MORE ? theme.accent : t ? theme.text : theme.dim);
            Path ar = new Path();
            float d = panel == PANEL_MORE ? -1 : 1;
            ar.moveTo(cx - a, cy - a * .45f * d); ar.lineTo(cx, cy + a * .45f * d); ar.lineTo(cx + a, cy - a * .45f * d);
            c.drawPath(ar, sp);
        }
        // 收起按钮：左侧细分隔线 + 图标
        paint.setColor(PreludeUi.blend(theme.keyboard, theme.dim, .25f));
        c.drawRect(hideRect.left, candMidY() - 9 * dp, hideRect.left + dp, candMidY() + 9 * dp, paint);
        boolean touching = activePointer >= 0 && touchArea == 1 && hideRect.contains(downX, downY);
        drawBrandIcon(c, "collapse", hideRect.centerX() + dp, candMidY(), 22, touching ? theme.text : theme.dim);
    }

    private void drawCandidateList(Canvas c) {
        candRects.clear();
        composeBottom = 0;
        if (!composing.isEmpty()) {
            composeFont();
            boolean editing = composeCursor >= 0;
            float caret = editing ? textPaint.measureText(composing, 0, Math.min(composeCursor, composing.length())) : 0;
            // 展开按钮出现后，可见区域比收起按钮左侧再窄 42dp。滚动和裁剪使用同一右边界。
            float width = Math.max(dp, candListRight - 20 * dp);
            float overflow = Math.max(0, textPaint.measureText(composing) - width);
            float scroll = editing ? Math.min(overflow, Math.max(0, caret - width * .55f)) : overflow;
            composeOrigin = 15 * dp - scroll;
            composeBottom = 18 * dp;
            c.save();
            c.clipRect(10 * dp, 0, candListRight, composeBottom);
            textPaint.setColor(editing ? theme.accent : barDim());
            c.drawText(composing, composeOrigin, 14.5f * dp, textPaint);
            if (editing) {
                float cx = composeOrigin + caret;
                paint.setColor(theme.accent);
                c.drawRoundRect(cx - dp, 2 * dp, cx + dp, 17 * dp, dp, dp, paint);
            }
            c.restore();
        }
        float top = composeBottom;
        float t = candAnimProgress();
        // 过渡动画只做横向伸缩：每个位置的宽度从旧候选过渡到新候选，文字在原位交叉淡变，没有竖向移动
        float x = drawCandMorph(c, top, t);
        candContentWidth = x + candScroll;
        if (t < 1) postInvalidateOnAnimation();
    }

    // —— 候选栏过渡动画：减轻每次按键时候选整体跳变的闪烁感 ——
    private static final long CAND_ANIM_MS = 170;
    private List<String> oldCands = new ArrayList<>(), oldHints = new ArrayList<>();
    private boolean oldHighlight;
    private long candAnimStart = 0;
    private float animScale = 1f;

    private float candAnimProgress() {
        if (candAnimStart == 0 || animScale <= 0) return 1;
        float t = (android.os.SystemClock.uptimeMillis() - candAnimStart) / (CAND_ANIM_MS * animScale);
        if (t >= 1) { candAnimStart = 0; return 1; }
        float u = 1 - t;
        return 1 - u * u * u;   // ease-out cubic
    }

    private static String hintAt(List<String> h, int i) { return i < h.size() ? h.get(i) : ""; }

    private float itemWidth(String s, String hint, boolean bold) {
        textPaint.setTextSize(18 * dp);
        textPaint.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        float w = textPaint.measureText(s);
        if (!hint.isEmpty()) { textPaint.setTextSize(11 * dp); w += textPaint.measureText(hint) + 4 * dp; textPaint.setTextSize(18 * dp); }
        return Math.max(43 * dp, w + 24 * dp);
    }

    /** 画一行候选。t<1 时按位置把旧候选宽度插值到新候选宽度（多出来的位置从 0 展开或收到 0）。返回行末 x */
    private float drawCandMorph(Canvas c, float top, float t) {
        boolean anim = t < 1;
        List<String> list = candidates, olds = anim ? oldCands : candidates;
        int n = Math.max(list.size(), olds.size());
        float x = 7 * dp + toolsW() - candScroll;
        float cy = candMidY();
        float halfH = 15 * dp;
        float drawTop = CAND_TOP_DP * dp;   // 文字中线按固定的上沿算；点击区域从 top 开始
        for (int i = 0; i < n; i++) {
            boolean hasNew = i < list.size(), hasOld = anim && i < olds.size();
            String sN = hasNew ? list.get(i) : "", hN = hasNew ? hintAt(hints, i) : "";
            String sO = hasOld ? olds.get(i) : "", hO = hasOld ? hintAt(oldHints, i) : "";
            boolean firstN = hasNew && i == 0 && highlightFirst, firstO = hasOld && i == 0 && oldHighlight;
            float wN = hasNew ? itemWidth(sN, hN, firstN) : 0, wO = hasOld ? itemWidth(sO, hO, firstO) : 0;
            float w = !anim ? wN : hasNew && hasOld ? wO + (wN - wO) * t : hasNew ? wN * t : wO * (1 - t);
            boolean same = !anim || (hasNew && hasOld && sN.equals(sO) && hN.equals(hO) && firstN == firstO);
            RectF target = new RectF(x, drawTop, x + w, barH);
            // 短候选的文字应完整可见（左右各有 12dp 内边距），长词可滑动阅读。
            // 保留每个候选的序号和完整行宽，左右滑动后仍可看到并点选。
            float visible = Math.min(x + w, candListRight) - Math.max(0, x);
            boolean drawable = visible >= Math.min(w - 6 * dp, 54 * dp) && visible > .5f;
            if (hasNew) candRects.add(drawable ? new RectF(x, top, x + w, barH) : new RectF());
            if (drawable) {
                boolean touching = hasNew && activePointer >= 0 && touchArea == 1 && !dragging && downX >= x && downX < x + w && downX < candListRight && downY >= top && downY <= barH;
                float pillA = firstN && (firstO || same) ? 1 : firstN ? t : firstO ? 1 - t : 0;
                if (pillA > 0.01f || touching) {
                    paint.setColor(firstN ? touching ? theme.accentPressed : theme.accent : firstO ? theme.accent : theme.keyPressed);
                    paint.setAlpha((int) (android.graphics.Color.alpha(paint.getColor()) * (touching ? 1 : pillA)));
                    c.drawRoundRect(x, cy - halfH, x + w, cy + halfH, Math.min(halfH, w / 2), Math.min(halfH, w / 2), paint);
                    paint.setAlpha(255);
                }
                c.save();
                c.clipRect(x, top, x + w, barH);
                // 文字切换：旧字淡出并逐渐模糊，新字由模糊变清晰淡入（API 28 以下只交叉淡变）
                if (hasNew) drawCandText(c, sN, hN, firstN, x, w, target, same ? 1 : t, same ? 0 : 1 - t);
                if (hasOld && !same) drawCandText(c, sO, hO, firstO, x, w, target, 1 - t, t);
                c.restore();
            }
            x += w;
        }
        return x;
    }

    private static final int BLUR_STEPS = 6;
    private final android.graphics.MaskFilter[] blurs = new android.graphics.MaskFilter[BLUR_STEPS + 1];

    /** blur 0..1 → 量化后的模糊滤镜（最大 3.5dp）；硬件加速下 BlurMaskFilter 需 API 28+ */
    private android.graphics.MaskFilter blurFor(float blur) {
        if (android.os.Build.VERSION.SDK_INT < 28 || blur <= 0.05f) return null;
        int k = Math.min(BLUR_STEPS, Math.round(blur * BLUR_STEPS));
        if (k == 0) return null;
        if (blurs[k] == null) blurs[k] = new android.graphics.BlurMaskFilter(3.5f * dp * k / BLUR_STEPS, android.graphics.BlurMaskFilter.Blur.NORMAL);
        return blurs[k];
    }

    private void drawCandText(Canvas c, String s, String hint, boolean first, float x, float w, RectF target, float a, float blur) {
        if (a <= 0.01f) return;
        textPaint.setMaskFilter(blurFor(blur));
        textPaint.setTextSize(18 * dp);
        textPaint.setTypeface(first ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        float labelW = textPaint.measureText(s), hintW = 0;
        if (!hint.isEmpty()) {
            textPaint.setTextSize(11 * dp);
            hintW = textPaint.measureText(hint) + 4 * dp;
            textPaint.setTextSize(18 * dp);
        }
        float start = x + (w - labelW - hintW) / 2;
        float base = centerY(target) + dp;
        textPaint.setColor(first ? theme.onAccent : barFg());
        textPaint.setAlpha((int) (android.graphics.Color.alpha(textPaint.getColor()) * a));
        c.drawText(s, start, base, textPaint);
        if (!hint.isEmpty()) {
            textPaint.setTextSize(11 * dp);
            textPaint.setTypeface(Typeface.DEFAULT);
            textPaint.setColor(first ? theme.onAccent : barDim());
            textPaint.setAlpha((int) (android.graphics.Color.alpha(textPaint.getColor()) * a));
            c.drawText(hint, start + labelW + 4 * dp, base, textPaint);
            textPaint.setTextSize(18 * dp);
        }
        textPaint.setAlpha(255);
        textPaint.setMaskFilter(null);
    }

    /** 中文标点自带排版留白，按实际字形居中，保留原始上屏字符。 */
    private void drawSymbol(Canvas c, String s, float x, float y) {
        textPaint.getTextBounds(s, 0, s.length(), symbolBounds);
        c.drawText(s, x - symbolBounds.exactCenterX(), y - symbolBounds.exactCenterY(), textPaint);
    }

    private void fitLabel(String label, float pixels) {
        float width = textPaint.measureText(label);
        if (width > pixels && pixels > 0) textPaint.setTextSize(textPaint.getTextSize() * pixels / width);
    }

    private void drawKey(Canvas c, Key k, boolean isPressed) {
        boolean enter = k.code.equals("ENTER");
        boolean space = k.code.equals("SPACE");
        boolean highlighted = enter || (k.code.equals("SHIFT") && shift);
        float rad = (enter || space ? 22 : k.func ? 16 : 11) * dp;
        int surface = highlighted ? theme.accent : k.func ? theme.keyFunc : theme.key;
        if (isPressed) surface = highlighted ? theme.accentPressed : theme.keyPressed;
        int keyStyle = skin != null ? skin.style : 0;
        if (keyStyle == 2) rad = Math.min(k.rect.height() / 2f, rad * 1.9f);   // 圆润：大圆角
        else if (keyStyle == 1 && !highlighted && !isPressed) {
            // 扁平：字母键无底色，功能键只留浅色底
            surface = k.func || space ? (theme.keyFunc & 0x00FFFFFF) | 0x66000000 : 0;
        }
        int fg = theme.text, fgDim = theme.dim;
        int iconColor = highlighted ? theme.onAccent : theme.onTonal;
        Bitmap kimg = null;
        if (skin != null && skin.on) {
            kimg = skin.img[enter ? 4 : space ? 3 : k.func ? 2 : 1];
            boolean auto = false;
            if (skin.textColor != 0) fg = skin.textColor == 1 ? LIGHT_TEXT : DARK_TEXT;
            else if (kimg != null && skin.lum[enter ? 4 : space ? 3 : k.func ? 2 : 1] >= 0) {
                fg = onLum(skin.lum[enter ? 4 : space ? 3 : k.func ? 2 : 1]); auto = true;   // 按键图片：按图片亮度
            } else if (skin.img[0] != null && kimg == null && skin.keyAlpha < 100 && skin.lum[0] >= 0) {
                // 半透明按键：按"按键底色 × 透明度 + 背景"混合后的亮度选字色
                float a = skin.keyAlpha / 100f;
                int sc = highlighted ? theme.accent : k.func ? theme.keyFunc : theme.key;
                float keyL = (0.2126f * ((sc >> 16) & 255) + 0.7152f * ((sc >> 8) & 255) + 0.0722f * (sc & 255)) / 255f;
                float mix = a * keyL + (1 - a) * skin.lum[0];
                if (!highlighted || a < 0.5f) { fg = onLum(mix); auto = true; }
            }
            if (skin.textColor != 0 || auto) {
                fgDim = (fg & 0x00FFFFFF) | 0xB0000000;
                if (!highlighted || kimg != null || skin.textColor != 0) iconColor = fg;
            }
            if (skin.img[0] != null && kimg == null)   // 有背景图时按键半透明，透出背景
                surface = (surface & 0x00FFFFFF) | ((Math.round(skin.keyAlpha * 2.55f) & 0xFF) << 24);
        }
        if (kimg != null) {
            // 按键图片：铺满按键并裁成圆角，按下时盖一层按下色
            c.save();
            keyClip.reset();
            keyClip.addRoundRect(k.rect, rad, rad, Path.Direction.CW);
            c.clipPath(keyClip);
            c.drawBitmap(kimg, null, k.rect, iconPaintPlain);
            if (isPressed) { paint.setColor((theme.keyPressed & 0x00FFFFFF) | 0x80000000); c.drawRect(k.rect, paint); }
            c.restore();
        } else if ((surface >>> 24) != 0) {
            paint.setColor(surface);
            c.drawRoundRect(k.rect, rad, rad, paint);
        }
        String ic = keyIcon(k);
        if (ic != null && drawBrandIcon(c, ic, k.rect.centerX(), k.rect.centerY(), enter ? 26 : 23, iconColor)) return;
        if (k.code.equals("BACK")) {
            // 返回键：与其他功能键一致用线性图标（左箭头），不用文字
            float cx = k.rect.centerX(), cy = k.rect.centerY(), a = 8 * dp;
            stroke.setColor(iconColor);
            stroke.setStrokeWidth(2 * dp);
            c.drawLine(cx - a, cy, cx + a, cy, stroke);
            c.drawLine(cx - a, cy, cx - a + 6 * dp, cy - 6 * dp, stroke);
            c.drawLine(cx - a, cy, cx - a + 6 * dp, cy + 6 * dp, stroke);
            return;
        }
        textPaint.setColor(k.func ? iconColor : fg);
        float h = k.rect.height(), w = k.rect.width(), cx = k.rect.centerX(), cy = k.rect.centerY();
        if (k.sub != null && k.code.startsWith("T")) {
            textPaint.setTypeface(PreludeUi.MEDIUM);
            textPaint.setTextSize(Math.min(12 * dp, h * .29f));
            textPaint.setColor(fgDim);
            drawSymbol(c, k.sub, cx, cy - Math.min(h * .26f, 12 * dp));
            textPaint.setTextSize(Math.min(17 * dp, h * .40f));
            fitLabel(k.label, w - 6 * dp);
            textPaint.setColor(fg);
            c.drawText(k.label, cx - textPaint.measureText(k.label) / 2, centerY(k.rect) + Math.min(h * .15f, 7 * dp), textPaint);
            return;
        }
        if (k.sub != null) {
            // 五笔三层标记分别定位，横屏极矮时优先保留字母和字根。
            boolean hint = k.alt != null && h >= 34 * dp;
            textPaint.setTypeface(PreludeUi.MEDIUM);
            textPaint.setTextSize(Math.min(18 * dp, h * (hint ? .37f : .49f)));
            fitLabel(k.label, w - 4 * dp);
            c.drawText(k.label, cx - textPaint.measureText(k.label) / 2, cy + (hint ? .065f : -.035f) * h, textPaint);
            textPaint.setTypeface(Typeface.DEFAULT);
            textPaint.setTextSize(Math.min(11 * dp, h * (hint ? .26f : .33f)));
            textPaint.setColor(fgDim);
            drawSymbol(c, k.sub, cx, cy + .30f * h);
            if (hint) {
                textPaint.setTextSize(Math.min(9 * dp, h * .21f));
                drawSymbol(c, k.alt, cx + Math.min(5 * dp, w * .18f), cy - .34f * h);
            }
            return;
        }
        boolean small = k.func || space;
        textPaint.setTextSize(small ? Math.min(14 * dp, h * .48f)
                : Math.min(22 * dp, Math.min(h * .51f, w * .86f)));
        textPaint.setTypeface(small ? PreludeUi.MEDIUM : Typeface.DEFAULT);
        fitLabel(k.label, w - 3 * dp);
        if (!small && k.alt == null) {
            drawSymbol(c, k.label, k.rect.centerX(), k.rect.centerY());
            return;
        }
        float tw = textPaint.measureText(k.label);
        if (space) textPaint.setColor(fgDim);
        c.drawText(k.label, cx - tw / 2f, centerY(k.rect) + (k.alt != null ? Math.min(5 * dp, h * .13f) : 0), textPaint);
        if (k.alt != null) {
            textPaint.setTypeface(Typeface.DEFAULT);
            textPaint.setTextSize(Math.min(10.5f * dp, h * .26f));
            textPaint.setColor(fgDim);
            drawSymbol(c, k.alt, cx, k.rect.top + Math.min(9 * dp, h * .20f));
        }
    }

    private void drawKeys(Canvas c) {
        String ln = layoutName();
        if (ln.equals("t9")) drawT9Column(c);
        if (ln.equals("hand")) drawPad(c);
        for (List<Key> row : rows) for (Key k : row) drawKey(c, k, k == pressed);
        if (pressed != null && !pressed.func && pressed.label.length() == 1 && !secure) {
            String show = altShown ? pressed.alt : pressed.code.length() == 1 && Character.isLetter(pressed.code.charAt(0)) ? pressed.code : pressed.label;
            RectF b = new RectF(pressed.rect.left - 4 * dp, pressed.rect.top - 54 * dp, pressed.rect.right + 4 * dp, pressed.rect.top - 4 * dp);
            paint.setColor(0x25000000);
            c.drawRoundRect(new RectF(b.left, b.top + 2 * dp, b.right, b.bottom + 2 * dp), 14 * dp, 14 * dp, paint);
            // 上划或长按时，按键气泡变为实心主题色
            paint.setColor(altShown ? theme.accent : theme.tonal);
            c.drawRoundRect(b, 14 * dp, 14 * dp, paint);
            if (!altShown) {
                stroke.setColor(theme.accent);
                stroke.setStrokeWidth(1.5f * dp);
                c.drawRoundRect(new RectF(b.left + 0.75f * dp, b.top + 0.75f * dp, b.right - 0.75f * dp, b.bottom - 0.75f * dp), 14 * dp, 14 * dp, stroke);
            }
            textPaint.setTextSize(26 * dp);
            textPaint.setColor(altShown ? theme.onAccent : theme.accent);
            float tw = textPaint.measureText(show);
            c.drawText(show, b.centerX() - tw / 2f, centerY(b), textPaint);
        }
    }

    /** 九键左侧：有数字串时列出可选拼音，否则是常用标点 */
    private void drawT9Column(Canvas c) {
        float rad = 17 * dp;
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
            if (t9Syl.isEmpty()) drawSymbol(c, s, r.centerX(), r.centerY());
            else {
                textPaint.setTextSize(16 * dp);
                fitLabel(s, r.width() - 6 * dp);
                c.drawText(s, r.centerX() - textPaint.measureText(s) / 2, centerY(r), textPaint);
            }
        }
        t9ContentH = items.size() * ih;
        c.restore();
    }

    private void drawPad(Canvas c) {
        float rad = 20 * dp;
        paint.setColor(theme.key);
        c.drawRoundRect(padRect, rad, rad, paint);
        stroke.setColor(theme.accent);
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

    private void drawPanelHeader(Canvas c, RectF back, String title, float headH) {
        textPaint.setTypeface(PreludeUi.MEDIUM);
        textPaint.setTextSize(16 * dp);
        textPaint.setColor(barFg());
        back.set(4 * dp, barH, 46 * dp + textPaint.measureText(title), barH + headH);
        stroke.setColor(barFg());
        stroke.setStrokeWidth(1.8f * dp);
        float cy = back.centerY();
        c.drawLine(15 * dp, cy, 29 * dp, cy, stroke);
        c.drawLine(15 * dp, cy, 21 * dp, cy - 6 * dp, stroke);
        c.drawLine(15 * dp, cy, 21 * dp, cy + 6 * dp, stroke);
        c.drawText(title, 40 * dp, centerY(back), textPaint);
    }

    private void drawModes(Canvas c) {
        float headH = 40 * dp;
        drawPanelHeader(c, modeBack, "输入方式", headH);
        modeRects.clear();
        float gx = 9 * dp, gy = barH + headH + 4 * dp, gap = 7 * dp;
        int cols = MODES.length > 4 ? 3 : 2, rowsN = (MODES.length + cols - 1) / cols;
        float width = (getWidth() - gx * 2 - gap * (cols - 1)) / cols;
        float height = (getHeight() - gy - 10 * dp - gap * (rowsN - 1)) / rowsN;
        for (int i = 0; i < MODES.length; i++) {
            float x = gx + (i % cols) * (width + gap), y = gy + (i / cols) * (height + gap);
            RectF r = new RectF(x, y, x + width, y + height);
            modeRects.add(r);
            boolean selected = chinese && MODES[i][0].equals(mode);
            paint.setColor(selected ? theme.tonal : theme.key);
            c.drawRoundRect(r, 18 * dp, 18 * dp, paint);
            float iconW = Math.min(width * .31f, 56 * dp);
            textPaint.setTypeface(PreludeUi.MEDIUM);
            textPaint.setTextSize(15 * dp);
            textPaint.setColor(selected ? theme.onTonal : theme.text);
            String title = MODES[i][1];
            if (height < 48 * dp) {
                c.drawText(title, r.centerX() - textPaint.measureText(title) / 2, centerY(r), textPaint);
            } else if (cols == 3) {
                // 三列时图标在上、文字在下
                iconW = Math.min(Math.min(width * .42f, 50 * dp), (height - 30 * dp) * 1.2f);
                KeyboardArt.draw(c, paint, theme, MODES[i][0], r.centerX(), r.centerY() - 10 * dp, iconW, false);
                c.drawText(title, r.centerX() - textPaint.measureText(title) / 2, r.centerY() + iconW * .26f + 12 * dp, textPaint);
            } else {
                float tx = r.centerX() - (iconW + 12 * dp + textPaint.measureText(title)) / 2;
                KeyboardArt.draw(c, paint, theme, MODES[i][0], tx + iconW / 2, r.centerY(), iconW, false);
                c.drawText(title, tx + iconW + 12 * dp, centerY(r), textPaint);
            }
            if (selected && height >= 48 * dp) {
                float cx = r.right - 14 * dp, cy = r.top + 14 * dp;
                paint.setColor(theme.accent);
                c.drawCircle(cx, cy, 8 * dp, paint);
                stroke.setColor(theme.onAccent);
                stroke.setStrokeWidth(1.6f * dp);
                c.drawLine(cx - 3.5f * dp, cy, cx - dp, cy + 2.5f * dp, stroke);
                c.drawLine(cx - dp, cy + 2.5f * dp, cx + 4 * dp, cy - 2.5f * dp, stroke);
            }
        }
        textPaint.setTypeface(Typeface.DEFAULT);
    }

    private void drawSymbols(Canvas c) {
        float w = getWidth(), top = barH, tabH = 40 * dp;
        // 分类标签（胶囊）
        symTabRects.clear();
        textPaint.setTextSize(13.5f * dp);
        String[] tabs = gridTabs();
        int curTab = gridTab();
        boolean emo = panel == PANEL_EMOJI;
        float tabW = (w - 16 * dp) / tabs.length;
        for (int i = 0; i < tabs.length; i++) {
            RectF r = new RectF(8 * dp + i * tabW + 2 * dp, top + 6 * dp, 8 * dp + (i + 1) * tabW - 2 * dp, top + tabH - 4 * dp);
            symTabRects.add(r);
            if (i == curTab) {
                paint.setColor(theme.tonal);
                c.drawRoundRect(r, r.height() / 2, r.height() / 2, paint);
            }
            textPaint.setColor(i == curTab ? theme.accent : barDim());
            textPaint.setTypeface(i == curTab ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            textPaint.setTextSize((emo && i > 0 ? 17 : 13.5f) * dp);
            float tw = textPaint.measureText(tabs[i]);
            c.drawText(tabs[i], r.centerX() - tw / 2, centerY(r), textPaint);
        }
        // 符号网格
        float gridTop = top + tabH, gridBottom = barH + pad + rowH * (keyRows() - 1);
        c.save();
        c.clipRect(0, gridTop, w, gridBottom);
        symRects.clear();
        String[] syms = gridItems();
        int cols = emo ? 8 : symTab == 1 ? 10 : 8;
        float cw = (w - 12 * dp) / cols, ch = (gridBottom - gridTop) / 3;
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setTextSize((emo ? 24 : 19) * dp);
        if (emo && syms.length == 0) {
            textPaint.setTextSize(14 * dp);
            textPaint.setColor(barDim());
            String tip = "还没有最近使用的表情";
            c.drawText(tip, (w - textPaint.measureText(tip)) / 2, (gridTop + gridBottom) / 2, textPaint);
        }
        for (int i = 0; i < syms.length; i++) {
            float x = 6 * dp + (i % cols) * cw, y = gridTop + (i / cols) * ch - panelScroll;
            RectF r = new RectF(x + 3 * dp, y + 3 * dp, x + cw - 3 * dp, y + ch - 3 * dp);
            symRects.add(r);
            if (!emo || i == pressedSym) {   // 表情不画底块，按下时才显示
                paint.setColor(i == pressedSym ? theme.keyPressed : theme.key);
                c.drawRoundRect(r, 12 * dp, 12 * dp, paint);
            }
            textPaint.setColor(theme.text);
            drawSymbol(c, syms[i], r.centerX(), r.centerY());
        }
        panelContentH = ((syms.length + cols - 1) / cols) * ch;
        c.restore();
        for (Key k : symBottom) drawKey(c, k, k == pressed);
    }

    private void drawClipboard(Canvas c) {
        float top = barH, w = getWidth(), bottom = getHeight();
        float headH = 40 * dp;
        boolean q = panel == PANEL_QUICK;
        List<String> items = q ? quick : clips;
        drawPanelHeader(c, clipBack, q ? "快速输入" : "剪贴板", headH);
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setTextSize(14 * dp);
        boolean offTip = !q && clipOff && !secure && !privacyOn;
        String act = q ? "管理" : offTip ? "开启" : "清空";
        boolean showAct = q || offTip || !clips.isEmpty();
        float tw = textPaint.measureText(act);
        clipClear.set(w - tw - 36 * dp, top + 6 * dp, w - 10 * dp, top + headH - 4 * dp);
        if (showAct) {
            paint.setColor(theme.tonal);
            c.drawRoundRect(clipClear, clipClear.height() / 2, clipClear.height() / 2, paint);
        }
        textPaint.setColor(theme.accent);
        if (showAct) c.drawText(act, clipClear.centerX() - tw / 2, centerY(clipClear), textPaint);

        c.save();
        c.clipRect(0, top + headH, w, bottom);
        clipRects.clear();
        float y = top + headH - panelScroll;
        if (items.isEmpty()) {
            textPaint.setColor(barDim());
            String s = q ? "点右上角\u201c管理\u201d添加邮箱、手机号等常用文本"
                    : secure ? "密码框中不显示剪贴板" : privacyOn ? "隐私模式下不记录剪贴板"
                    : clipOff ? "剪贴板记录未开启，点右上角\u201c开启\u201d" : "暂无记录，复制的文字会出现在这里";
            if (q) drawQuickIcon(c, w / 2, top + headH + 55 * dp, theme.accent, 1.3f);
            else drawBrandIcon(c, "clipboard", w / 2, top + headH + 55 * dp, 30, theme.accent);
            c.drawText(s, (w - textPaint.measureText(s)) / 2f, top + headH + 95 * dp, textPaint);
        }
        textPaint.setTextSize(15 * dp);
        for (String s : items) {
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
        float[] prior = ln.equals("qwerty") ? listener.keyPrior() : null;
        char ch = TouchModel.decodeAdjusted(kx, ky, prior);
        // 只在触摸纠错开启、非密码框/隐私时（prior 不为空）学习个人触点偏移
        if (ch != 0 && prior != null && TouchModel.learn(kx, ky, ch) && ++touchLearned % 40 == 0) saveTouchOffset();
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

    /** 悬浮键盘图标：屏幕框 + 里面一块浮起的小键盘 */
    private void drawFloatIcon(Canvas c, float x, float y, int color) {
        stroke.setColor(color);
        stroke.setStrokeWidth(1.8f * dp);
        c.drawRoundRect(x - 10 * dp, y - 9 * dp, x + 10 * dp, y + 9 * dp, 3 * dp, 3 * dp, stroke);
        paint.setColor(color);
        c.drawRoundRect(x - 6 * dp, y - 1 * dp, x + 6 * dp, y + 5.5f * dp, 1.5f * dp, 1.5f * dp, paint);
        c.drawRoundRect(x - 3 * dp, y - 4.5f * dp, x + 3 * dp, y - 3 * dp, dp, dp, paint);
    }

    private int toolAt(float x, float y) {
        for (int i = 0; i < toolRects.length; i++) if (toolRects[i].contains(x, y)) return secure && i != toolRects.length - 1 ? -1 : i;
        return -1;
    }

    private Key symBottomAt(float x, float y) {
        for (Key k : symBottom) if (k.rect.contains(x, y)) return k;
        return null;
    }

    // ================= 按键反馈 =================

    private int vibLevel = 2;          // 0 关 1 轻 2 中 3 强
    private int vibMode = Haptics.AUTO;
    private boolean keySound = false;
    private Haptics haptics;
    private android.media.AudioManager audio;

    public void setFeedback(int vib, int mode, boolean sound) { vibLevel = vib; vibMode = mode; keySound = sound; }

    /** 按下即反馈：振动（系统触感优先，见 Haptics）+ 可选按键音 */
    private void feedback(String code) {
        if (vibLevel > 0) {
            if (haptics == null) haptics = new Haptics(getContext());
            haptics.tap(this, vibLevel, vibMode);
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

    @Override protected void onDetachedFromWindow() {
        handler.removeCallbacks(repeat);
        handler.removeCallbacks(longPress);
        showToolsNow();
        activePointer = -1;
        pressed = null;
        altShown = false;
        super.onDetachedFromWindow();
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
                } else if (touchArea == 3 && panel == PANEL_MORE) {
                    pressedMore = -1;
                    if (x >= moreLeftW()) for (int i = 0; i < moreCellRects.size(); i++) if (moreCellRects.get(i).contains(x, y)) pressedMore = i;
                } else if (touchArea == 3 && gridPanel()) {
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
                        if (isFullHand()) { curStroke.add(x); curStroke.add(y); }   // 全屏手写可写出书写板
                        else {
                            curStroke.add(Math.max(padRect.left, Math.min(padRect.right, x)));
                            curStroke.add(Math.max(padRect.top, Math.min(padRect.bottom, y)));
                        }
                    }
                } else if (touchArea == 4 && dragging) {
                    pressedT9 = -1;
                    t9Scroll = Math.max(0, Math.min(t9Scroll - (y - lastY), Math.max(0, t9ContentH - t9Col.height())));
                } else if (touchArea == 1 && showingCandidates() && dragging && downX < candListRight) {   // 从右侧按钮按下的不滚动候选
                    candScroll = Math.max(0, Math.min(candScroll - (x - lastX), Math.max(0, candContentWidth - getWidth() + hideW() + moreW() + (toolsOn() ? 42 * dp : 0) + 16 * dp)));
                } else if (touchArea == 3 && dragging && panel == PANEL_MORE) {
                    pressedMore = -1;
                    if (downX < moreLeftW()) {
                        float view = moreDel.top - 4 * dp - barH;
                        moreLeftScroll = Math.max(0, Math.min(moreLeftScroll - (y - lastY), Math.max(0, moreLeftH - view)));
                    } else {
                        panelScroll = Math.max(0, Math.min(panelScroll - (y - lastY), Math.max(0, panelContentH - (getHeight() - barH))));
                    }
                } else if (touchArea == 3 && dragging && pressed == null) {
                    pressedSym = -1;
                    float view = gridPanel() ? pad + rowH * (keyRows() - 1) - 40 * dp : getHeight() - barH - 40 * dp;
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
                        inkChanged();
                        lastStrokeEnd = System.currentTimeMillis();
                        listener.onStrokes(relStrokes(), strokeSide());
                    }
                } else if (touchArea == 4) {
                    if (!dragging && pressedT9 >= 0 && pressedT9 < t9Rects.size()) {
                        feedback(null);
                        if (t9Syl.isEmpty()) listener.onKey(T9_PUNCT[pressedT9]);
                        else listener.onKey("PY:" + t9Syl.get(pressedT9));
                    }
                    pressedT9 = -1;
                } else if (touchArea == 3 && panel == PANEL_MORE) {
                    if (!dragging) {
                        if (moreDel.contains(x, y) && moreDel.contains(downX, downY)) { feedback("DEL"); listener.onKey("DEL"); }
                        else if (moreBack.contains(x, y) && moreBack.contains(downX, downY)) { feedback(null); hidePanel(); }
                        else if (x < moreLeftW()) {
                            for (int i = 0; i < moreTabRects.size(); i++) if (moreTabRects.get(i).contains(x, y) && y < moreDel.top) {
                                moreSel = i; panelScroll = 0; feedback(null); listener.onTool("moretab:" + i); break;
                            }
                        } else if (pressedMore >= 0 && pressedMore < moreCellRects.size() && moreCellRects.get(pressedMore).contains(x, y)) {
                            feedback(null);
                            listener.onTool("more:" + moreSel + ":" + pressedMore);
                        }
                    }
                    pressedMore = -1;
                } else if (touchArea == 3 && panel == PANEL_MODE && !dragging) {
                    if (modeBack.contains(x, y)) hidePanel();
                    else for (int i = 0; i < modeRects.size(); i++) if (modeRects.get(i).contains(x, y)) {
                        feedback(null);
                        listener.onTool("mode:" + MODES[i][0]);
                        break;
                    }
                } else if (touchArea == 1) {
                    if (showingCandidates() && hideRect.contains(downX, downY)) {
                        if (hideRect.contains(x, y)) { feedback(null); listener.onTool("hide"); }
                    } else if (showingCandidates() && moreW() > 0 && moreRect.contains(downX, downY)) {
                        if (moreRect.contains(x, y)) { feedback(null); listener.onTool("expand"); }
                    } else if (showingCandidates() && toolsOn() && toolsRect.contains(downX, downY)) {
                        if (toolsRect.contains(x, y)) { feedback(null); listener.onTool("tools"); }
                    } else if (showingCandidates() && !dragging && !composing.isEmpty() && y < composeBottom && x < candListRight) {
                        listener.onComposeTap(composeIndexAt(x));
                    } else if (showingCandidates()) {
                        if (!dragging) for (int i = 0; i < candRects.size(); i++) {
                            if (!holdingCands && x < candListRight && candRects.get(i).contains(x, y)) { listener.onCandidate(i); break; }
                        }
                    } else {
                        int t = toolAt(x, y);
                        if (t >= 0 && t == pressedTool) {
                            feedback(null);
                            listener.onTool(TOOLS[t]);
                        }
                    }
                } else if (touchArea == 3 && panel == PANEL_QUICK && !dragging) {
                    if (clipBack.contains(x, y)) hidePanel();
                    else if (clipClear.contains(x, y)) listener.onTool("quick_manage");
                    else for (int i = 0; i < clipRects.size(); i++) {
                        if (clipRects.get(i).contains(x, y) && y > barH + 40 * dp) { feedback(null); listener.onTool("quick:" + i); break; }
                    }
                } else if (touchArea == 3 && panel == PANEL_CLIP && !dragging) {
                    if (clipBack.contains(x, y)) listener.onTool("clipboard");
                    else if (clipOff && !secure && !privacyOn && clipClear.contains(x, y)) listener.onTool("clip_enable");
                    else if (!clips.isEmpty() && clipClear.contains(x, y)) listener.onTool("clip_clear");
                    else for (int i = 0; i < clipRects.size(); i++) {
                        if (clipRects.get(i).contains(x, y) && y > barH + 40 * dp) { listener.onClip(i); break; }
                    }
                } else if (touchArea == 3 && gridPanel()) {
                    if (pressed != null) {
                        Key k = pressed;
                        if (k.code.equals("BACK")) hidePanel();
                        else if (!k.code.equals("DEL")) listener.onKey(k.code);
                    } else if (!dragging) {
                        for (int i = 0; i < symTabRects.size(); i++) if (symTabRects.get(i).contains(x, y)) {
                            if (panel == PANEL_EMOJI) emojiTab = i;
                            else if (i == SYM_TABS.length - 1) { showEmoji(); break; }
                            else symTab = i;
                            panelScroll = 0;
                        }
                        String[] items = gridItems();
                        if (pressedSym >= 0 && pressedSym < items.length && symRects.get(pressedSym).contains(x, y) && y > barH + 40 * dp) {
                            feedback(null);
                            listener.onKey(panel == PANEL_EMOJI ? "EMO:" + items[pressedSym] : items[pressedSym]);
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
