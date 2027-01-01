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
 * 辅助符号可长按或上划输入。键盘与设置页共用配色，自定义键盘按实际的按键矩形判定触摸。
 */
public final class KeyboardView extends View {
    public interface Listener {
        void onKey(String code);
        void onCandidate(int index);
        void onTool(String tool);
        void onClip(int index);
        /** 手写：一笔写完后回调，坐标相对书写板左上角，side 为书写板高度 */
        void onStrokes(List<float[]> strokes, float side);
        /** 下一键概率。全键 26 维，九键 2 至 9 共 8 维，不可用时返回 null。 */
        float[] keyPrior();
        default boolean learnOffset() { return false; }
        /** The space bar can take dictation now: a model, the permission and the setting are there. */
        default boolean voiceReady() { return false; }
        /** 点了输入行：index 为点到的字符边界（0..输入行长度） */
        void onComposeTap(int index);
        /** Relative grapheme movement, shared by the space bar and the composition line. */
        default void onCursorMove(int steps) { }
        default boolean hasDraft() { return false; }
        default boolean canUndoDelete() { return false; }
        default boolean deletingSelection() { return false; }
        default DeletePreview.Source beginDeletePreview(boolean restore) { return null; }
    }

    // —— 自定义皮肤 ——
    private Skin skin;
    private KeyboardExtension layoutExtension, styleExtension;
    private final KeyboardBinding extensions = new KeyboardBinding(this);
    private KeyMaterial material;
    private EditionMaterial edition() { return material == null ? null : material.edition; }
    private boolean themedBar() {
        return edition() != null && skin.img[0] == null && skin.textColor == 0;
    }
    private boolean liveBlur;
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
        if (themedBar()) return edition().barInk();
        if (skin == null || !skin.on) return theme.text;
        if (skin.textColor != 0) return skin.textColor == 1 ? LIGHT_TEXT : DARK_TEXT;
        if (skin.barLum >= 0) return onLum(skin.barLum);
        return theme.text;
    }
    private int barDim() { return themedBar() ? edition().barMuted() : barFg() == theme.text ? theme.dim : (barFg() & 0x00FFFFFF) | 0xB0000000; }

    /** 风格预设自带颜色，其余样式跟随配色。 */
    private PreludeUi colors() {
        int palette = previewProfile != null ? previewProfile.palette : PreludeUi.paletteOf(getContext());
        return new PreludeUi(getContext(), palette, previewProfile != null ? null : styleExtension, skin == null ? 0 : skin.style);
    }

    /** 浅色/深色模式改了：重新取色 */
    public void reloadTheme() {
        theme = colors();
        material = KeyMaterial.create(theme, skin);
        refreshBackground();
        invalidate();
    }

    public void reloadSkin() {
        if (previewProfile != null) { setPreview(previewProfile); return; }
        skin = styleExtension == null ? Skin.load(getContext()) : Skin.unstyled(getContext());
        theme = colors();
        material = KeyMaterial.create(theme, skin);
        refreshDock();
        invalidate();
    }

    /** 设置页预览：固定显示某套方案（配色 + 图片），不跟随当前方案 */
    private Skin.Profile previewProfile;
    private boolean trial, stillPreview;
    boolean fixedTrial;
    private KeyboardCanvas editor;

    void setEditor(KeyboardCanvas next) {
        if (!trial || editor == next) return;
        cancelDelete();
        cursorSwipe.cancel();
        handler.removeCallbacks(repeat);
        handler.removeCallbacks(longPress);
        pressed = null;
        alternate = null;
        activePointer = -1;
        touchArea = 0;
        if (editor != null) editor.cancel();
        editor = next;
        if (next != null) { hidePanel(); clearInk(); }
        invalidate();
    }

    /** 试打页不提供真实剪贴板、隐私开关或悬浮窗口等会影响输入法会话的工具。 */
    void setTrial() {
        trial = true;
        layout(getWidth());
        invalidate();
    }
    void setStillPreview() {
        stillPreview = true;
        setTrial();
    }

    public void setPreview(Skin.Profile p) {
        previewProfile = p;
        skin = Skin.load(getContext(), p);
        theme = colors();
        material = KeyMaterial.create(theme, skin);
        refreshDock();
        invalidate();
    }

    boolean canBlurDock() {
        return skin != null && Skin.glass(skin.style) && !skin.reduceTransparency && skin.img[0] == null
                && !secure && !privacyOn && !trial && previewProfile == null
                && !floatingOn && !isFullHand() && !useSplit();
    }

    void setLiveBlur(boolean enabled) {
        if (liveBlur == enabled) return;
        liveBlur = enabled;
        invalidate();
    }

    private void refreshDock() {
        if (getParent() instanceof KeyboardDock) ((KeyboardDock) getParent()).refreshBackground();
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
        if (visibility != VISIBLE) {
            if (access != null) access.reset();
            cancelTouch(); resetMotion(); return;
        }
        refreshMotionScale();
        Context ctx = getContext();
        if (previewProfile != null) return;
        if (skin == null || skin.version != Skin.version(ctx)) reloadSkin();
        if (theme == null || PreludeUi.paletteOf(ctx) != theme.palette || PreludeUi.isDark(ctx) != theme.dark) {
            reloadTheme();
        } else refreshBackground();
    }

    private void refreshBackground() {
        refreshDock();
        if (!isAttachedToWindow() || !(getContext() instanceof InputMethodService)) return;
        Window window = ((InputMethodService) getContext()).getWindow().getWindow();
        if (window == null) return;
        window.setNavigationBarColor(keyboardColor());
        if (android.os.Build.VERSION.SDK_INT >= 28)
            window.setNavigationBarDividerColor(android.graphics.Color.TRANSPARENT);
        View decor = window.getDecorView();
        int flags = decor.getSystemUiVisibility();
        decor.setSystemUiVisibility(theme.dark ? flags & ~SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                : flags | SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        decor.invalidate();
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

    boolean drawBrandIcon(Canvas c, String name, float cx, float cy, float sizeDp, int color) {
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
            case "SHIFT": return isCapsLock() ? "capslock" : isShift() ? "shift_on" : "shift";
            case "EMOJI": return "emoji";
            case "HIDE": return "collapse";
            case "PRIVACY": return privacyOn ? "privacy_on" : "privacy";
            case "LANG": return keyboard != null && keyboard.profile != null ? null : chinese ? "lang_zh" : "lang_en";
            default: return KeyboardLibrary.tool(k.code);
        }
    }

    private static final class Key {
        final String label, code;
        final float weight;
        final boolean func;
        final RectF rect = new RectF();
        String sub, alt, hold, up, accents, flick;
        boolean symbolSlot;
        Key(String label, String code, float weight, boolean func) {
            this.label = label; this.code = code; this.weight = weight; this.func = func;
        }
        void symbols(String longPress, String swipeUp) {
            hold = longPress.isEmpty() ? null : longPress;
            up = swipeUp.isEmpty() ? null : swipeUp;
            alt = hold == null ? up == null ? null : "↑" + up :
                    up == null || hold.equals(up) ? hold : hold + "↑" + up;
        }
    }

    // 符号走键盘上的"符"键，顶栏这格给快速输入
    private static final String[] TOOLS = KeyboardTools.IDS;
    private static final int TOOL_NEXT=TOOLS.length+2;
    private final RectF toolMore=new RectF();
    private int toolStart,toolNext,selectedTool=-1;
    private boolean pasteLayout;
    private float pasteLeft,pasteRight;
    private KeyboardTools lastTools;
    private PreludeUi.OnPick toolPreview;

    void previewTools(PreludeUi.OnPick preview,int selected) {
        if (!trial) return;
        toolPreview=preview;
        selectedTool=selected;
        if (preview!=null) hidePanel();
        layoutTools(getWidth());
        if (preview!=null && selected>=0 && toolRects[selected].isEmpty() && !toolMore.isEmpty()) {
            toolStart=Math.max(0,keyboard.tools.index(selected));
            layoutTools(getWidth());
        }
        invalidate();
    }
    /** 输入方式：id、名称、卡片上的字 */
    static final String[][] MODES = {{"qwerty", "全键拼音", "拼"}, {"t9", "九键拼音", "九"}, {"double", "双拼", "双"}, {"stroke", "笔画", "画"}, {"zhuyin", "注音", "ㄅ"}, {"wubi", "五笔", "五"}, {"hand", "手写", "写"}, {"fullhand", "全屏手写", "全"}};
    // 五笔 86 键名字根（a..z，z 为学习键）
    private static final String[] WUBI_ROOT = "工 子 又 大 月 土 王 目 水 日 口 田 山 已 火 之 金 白 木 禾 立 女 人 纟 言 ？".split(" ");
    private final String[] t9Punct = new String[10];
    private static final String[] SYM_ICONS = {"!?", "123", "。，", ".,", "±", "①", "→", "😀"};
    private static final String[] SYM_TABS = {"常用", "数字", "中文", "英文", "数学", "序号", "箭头", "😀"};   // 最后一个切到表情面板
    private KeyboardLayout keyboard;
    private boolean standard;
    private KeyboardSplit split, projected;
    private boolean splitTrial, splitSource;
    private KeyboardSplit.Windows panes;
    private final Path splitClip=new Path();
    private boolean splitEnabled, movable, previewRight, touchingRightBar;
    private int splitGap;
    private KeyboardLayout switchFrom;
    final LanguageKey.Floating floatKey = new LanguageKey.Floating();
    private final java.util.LinkedHashMap<String, Key> keys = new java.util.LinkedHashMap<>();
    private final ShiftState capitals = new ShiftState();

    private final Listener listener;
    private final float dp;
    private PreludeUi theme;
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
    private final RectF languageAction = new RectF();
    private final RectF previousLanguages = new RectF(), nextLanguages = new RectF();
    private int languagePage, languagePages, languageCols, languageCapacity;
    private final ModeSwipe modeSwipe = new ModeSwipe();
    private int heldSwitchPointer = -1;
    private float switchRawX, switchRawY;
    private final RectF languageGrid = new RectF();
    private List<String> languageModes = java.util.Collections.emptyList();
    private boolean swipeEnabled;
    private final ArrayList<String> languageItems = new ArrayList<>();
    private final RectF modeBack = new RectF();
    private final ArrayList<RectF> candRects = new ArrayList<>();
    private final RectF[] toolRects = new RectF[TOOLS.length];
    private float candScroll = 0, candContentWidth = 0;
    private boolean chinese = true, privacyOn = false;

    private static final int PANEL_KEYS = 0, PANEL_CLIP = 1, PANEL_SYM = 2, PANEL_MODE = 3, PANEL_EMOJI = 4, PANEL_QUICK = 5, PANEL_MORE = 6, PANEL_NUMBERS = 7, PANEL_VOICE = 8;
    private int panel = PANEL_KEYS;
    private List<String> clips = new ArrayList<>();
    private final ArrayList<RectF> clipRects = new ArrayList<>();
    private final RectF clipBack = new RectF(), clipClear = new RectF();
    private float panelScroll = 0, panelContentH = 0;
    private int symTab = 0;
    private String symbolLanguage;
    private final ArrayList<RectF> symTabRects = new ArrayList<>();
    private final ArrayList<RectF> symRects = new ArrayList<>();
    private final ArrayList<Key> symBottom = new ArrayList<>();
    private final ArrayList<Key> numberPad = new ArrayList<>();
    private String utility = "";
    private static final String[] NUMBER_KEYS = {
            "+", "1", "2", "3", "DEL",
            "-", "4", "5", "6", "*",
            "/", "7", "8", "9", "SPACE",
            "BACK", "SYM", "0", ".", "ENTER"
    };

    private Key pressed = null;
    private int pressedTool = -1, pressedSym = -1;
    private String alternate;
    private boolean accentPopup, flickPopup;
    private final Runnable showFlick = new Runnable() {
        public void run() {
            if (!secure && pressed!=null && pressed.flick!=null) {
                flickPopup=true;
                invalidate();
            }
        }
    };
    private float accentStart, accentStep;
    private int accentIndex, accentDirection;
    private float downX, downY, lastX, lastY;
    private int touchArea = 0; // 1 顶栏 2 按键 3 面板 4 九键拼音栏 5 手写板
    private boolean dragging = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final DeleteSwipe deletion=new DeleteSwipe();
    private DeletePreview.Source deleteSource;
    private DeletePreview.Frame deleteFrame;
    private boolean previewStarted;
    private int previewSteps;
    private final TextPaint deleteFont=new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Path deleteSelection=new Path();
    private android.text.StaticLayout deleteLine;
    private float deleteX,deleteY;
    private boolean deleteDraft;
    private final Runnable repeat = new Runnable() {
        public void run() {
            String code=deletion.repeat();
            if (code==null) return;
            listener.onKey(code);
            if (deletion.armed()) handler.postDelayed(this,60);
        }
    };
    private final Runnable longPress = new Runnable() {
        public void run() {
            if (!secure && pressed!=null && pressed.code.equals("LANG") && pressed.hold==null
                    && alternate==null && touchArea==2 && activePointer>=0) {
                int pointer=activePointer;
                cancelTouch(); // the later UP must not also cycle to the next keyboard
                listener.onTool("mode");
                if (isModes() && !Float.isNaN(switchRawX) && menuPrefs().getBoolean(ModeSwipe.QUICK,false)) {
                    // Arm before the next draw. A quick release can arrive in the same frame.
                    heldSwitchPointer=pointer;
                    prepareLanguageGrid();
                    modeSwipe.start(languageModes,activeLanguage(),languageCols,languageCapacity,languagePage);
                }
                invalidate();
                return;
            }
            if (pressed != null && pressed.hold != null) {
                alternate = pressed.hold;
                if (pressed.accents != null && !secure) {
                    accentPopup = true;
                    int count = pressed.accents.length();
                    float min=bankLeft(pressed), max=min+bankWidth();
                    accentStep = Math.min(38*dp,(max-min-6*dp)/count);
                    accentDirection = pressed.rect.centerX() < (min+max)*.5f ? 1 : -1;
                    float left = pressed.rect.centerX()-accentStep*(accentDirection==1 ? .5f : count-.5f);
                    accentStart = Math.max(min+3*dp,Math.min(left,max-3*dp-count*accentStep));
                    accentIndex = 0;
                }
                if (vibLevel > 0) { if (haptics == null) haptics = new Haptics(getContext()); haptics.tap(KeyboardView.this, Math.min(3, vibLevel + 1), vibMode); }
                invalidate();
            }
        }
    };

    private final float barH, pad;
    private float rowH;

    public KeyboardView(Context ctx, Listener l) {
        super(ctx);
        calibration=new TouchCalibration(ctx.getSharedPreferences("settings",Context.MODE_PRIVATE));
        final Paint glyphPaint = new Paint();
        Emoji.glyph = new Emoji.Glyph() { public boolean has(String e) { return glyphPaint.hasGlyph(e); } };
        refreshMotionScale();
        showHideKey = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("show_hide_key", true);
        listener = l;
        dp = ctx.getResources().getDisplayMetrics().density;
        expressions = new ExpressionPanel(this, dp);
        voice = new VoicePanel(this, dp);
        barH = KeyboardSize.BAR * dp; rowH = KeyboardSize.BASE_ROW * dp; pad = KeyboardSize.PAD * dp;
        theme = new PreludeUi(ctx);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        for (int i = 0; i < toolRects.length; i++) toolRects[i] = new RectF();
        readSplit();
        buildRows();
    }

    /** 实际使用的布局：英文时总是全键 */
    private String layoutName() { return !chinese ? "qwerty" : isFullHand() ? "hand" : mode; }
    /** 全屏手写：键盘部分与手写相同，另外由输入法在键盘上方叠一层透明书写区（HandOverlay） */
    public boolean isFullHand() { return chinese && "fullhand".equals(mode); }
    int keyRows() { return isFullHand() && panel != PANEL_KEYS ? 4 : keyboard.rows; }
    KeyboardSize sizePreference() { return keyboard.size; }
    KeyboardLayout.Box languageBox() { return keyboard.cells.get("LANG"); }

    private void shapeChanged() { requestLayout(); if (shapeListener != null) shapeListener.run(); }
    int keyboardColor() { return material == null ? theme.keyboard : material.baseColor; }
    int heightFor(float row) { return (int) (barH + row * keyRows() + pad * 2); }
    public int desiredHeight() { return heightFor(rowH); }

    /** 由 KeyboardDock 在测量子视图之前调用。绘制、命中和触摸纠错统一使用 rowH。 */
    void prepareDockedRow(float row) {
        if (rowH == row) return;
        rowH = row;
        layout(getWidth());
        invalidate();
    }

    private void readSplit() {
        android.content.SharedPreferences p=getContext().getSharedPreferences("settings",Context.MODE_PRIVATE);
        splitEnabled=p.getBoolean(KeyboardSplit.ENABLED,false);
        splitGap=p.getInt(KeyboardSplit.GAP,KeyboardSplit.DEFAULT_GAP);
        movable=p.getInt(KeyboardSplit.POSITION,KeyboardSplit.ATTACHED)==KeyboardSplit.MOVABLE;
        previewRight=p.getInt(KeyboardSplit.HEADER,0)==1;
    }

    void reloadSplit() {
        cancelTouch();
        readSplit();
        reloadLayout();
    }

    boolean canSplit() {
        return keyboard!=null && canSplit(keyboard);
    }

    private boolean canSplit(KeyboardLayout target) {
        android.content.res.Configuration cfg=getResources().getConfiguration();
        return !trial && editor==null && previewProfile==null
                && target.splitCapable() && cfg.screenWidthDp>=KeyboardSplit.MIN_WIDTH
                && cfg.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE;
    }

    boolean useSplit() { return splitEnabled && canSplit(); }
    void syncSplitSource() {
        if (!trial && keyboard!=null && splitSource!=useSplit()) reloadLayout();
    }
    void splitTrial(boolean on) { splitTrial=trial && on; }
    KeyboardSplit editorProjection(KeyboardLayout base) {
        if (!splitTrial || getWidth()==0) return null;
        return split!=null && split.source==base ? split :
                new KeyboardSplit(base,Math.round(getWidth()/dp),splitGap);
    }
    boolean splitMovable() { return movable; }
    boolean headerRight() { return previewRight; }

    KeyboardSplit splitLayout(int width,int paneDp) {
        int span=Math.round(width/dp);
        if (projected==null || projected.source!=keyboard || projected.widthDp!=span || projected.percent!=splitGap
                || projected.paneDp!=paneDp)
            projected=new KeyboardSplit(keyboard,span,splitGap,paneDp);
        return projected;
    }

    void headerBounds(Rect r) {
        if (panes==null) r.set(0,0,getWidth(),Math.min(getHeight(),Math.round(barH)));
        else r.set(panes.barX(),panes.barY(),panes.barX()+panes.pane,panes.barY()+panes.bar);
    }

    private int barWidth() { return panes==null ? getWidth() : 2*panes.pane; }
    private int bankWidth() { return panes==null ? getWidth() : panes.pane; }
    private int bankLeft(Key key) { return panes==null ? 0 : panes.x(key.rect.centerX()>=panes.width*.5f); }

    private KeyboardLayout visibleLayout(int width) {
        if (splitTrial) split=splitLayout(width,0);
        else if (panes==null || panes.layout.source!=keyboard || width!=panes.width) {
            split=null;
            keys.remove(KeyboardSplit.RIGHT_SPACE);
            return keyboard;
        } else split=panes.layout;
        if (split.page.cells.containsKey(KeyboardSplit.RIGHT_SPACE)) {
            if (!keys.containsKey(KeyboardSplit.RIGHT_SPACE)) {
                Key k=makeKey("SPACE",false);
                k.symbols(keyboard.symbols.effective("SPACE",KeyboardSymbols.HOLD),
                        keyboard.symbols.effective("SPACE",KeyboardSymbols.UP));
                keys.put(KeyboardSplit.RIGHT_SPACE,k);
            }
        } else keys.remove(KeyboardSplit.RIGHT_SPACE);
        return split.page;
    }

    // —— 悬浮键盘：宽度由外层决定，按键行高按比例缩小 ——
    private boolean floatingOn = false;
    public boolean isFloating() { return floatingOn; }
    float floatingPitch() { return rowH; }
    void beginWindowResize() {
        cancelTouch();
        floatKey.clear();
        resetMotion();
        pressedMore=-1;
        laidOutMore=null;
    }
    void setFloating(boolean on, float nh) { setFloating(on,nh,null); }
    void setFloating(boolean on,float nh,KeyboardSplit.Windows next) {
        if (on==floatingOn && rowH==nh && (next==panes || next!=null && next.same(panes))) return;
        if ((panes==null)!=(next==null) || panes!=null && next.pane!=panes.pane) {
            resetMotion();
            if ((panes==null)!=(next==null)) candScroll=0;
            laidOutMore=null;
            pressedMore=-1;
        }
        panes=next;
        floatingOn = on;
        if (!on || useSplit()) floatKey.clear();
        rowH = nh;
        layout(getWidth());
        requestLayout();
        invalidate();
    }

    private final TouchCalibration calibration;

    /** 拼音和五笔可以固定键帽，直接输入的字母跟随大小写状态。 */
    private boolean upperLabels() {
        return KeyboardLayout.upperLabels(getContext().getSharedPreferences("settings", Context.MODE_PRIVATE),keyboard.mode);
    }

    /** 设置改了大小写显示等：重建按键 */
    public void reloadKeys() { buildRows(); requestLayout(); invalidate(); }

    void reloadLayout() {
        floatKey.clear();
        switchFrom = null;
        keyboard = null;
        clearInk();
        reloadKeys();
    }

    boolean hasUnfinishedInput() { return listener != null && listener.hasDraft(); }

    void useExtensions(KeyboardExtension layout, KeyboardExtension style) {
        if (styleExtension != style) {
            styleExtension = style;
            reloadSkin();
            reloadTheme();
        }
        if (layoutExtension != layout) {
            layoutExtension = layout;
            if (access != null) access.reset();
            reloadLayout();
            shapeChanged();
        }
    }

    /** 草稿仅在试打视图生效，绝不写回实际输入法配置。 */
    void showDraft(KeyboardLayout draft) {
        if (!trial) return;
        if (keyboard == null || !keyboard.mode.equals(draft.mode)) {
            capitals.reset();
            resetCandidateSurface();
            clearInk();
            setT9Syllables(null);
        }
        chinese = !draft.mode.equals("english");
        mode = chinese ? draft.mode : "qwerty";
        keyboard = draft;
        standard = draft.standard();
        reloadKeys();
    }

    private void buildRows() {
        String active = chinese ? mode : "english";
        String owner = InputChoices.owner(active);
        if (!owner.equals(symbolLanguage)) {
            // Don't carry a manually selected symbol tab across languages.
            symbolLanguage=owner;
            symTab=0;
        }
        if (keyboard == null || !keyboard.mode.equals(active)) {
            android.content.SharedPreferences prefs=getContext().getSharedPreferences("settings",Context.MODE_PRIVATE);
            KeyboardLayout target = KeyboardLayout.read(prefs,active);
            splitSource=splitEnabled && canSplit(target);
            KeyboardLayout custom=splitSource ? KeyboardSplit.custom(prefs,target) : null;
            keyboard = KeyboardOverlay.apply(custom != null ? custom : alignedLayout(target), layoutExtension);
            standard = keyboard.standard();
        }
        keys.clear();
        boolean upper = upperLabels();
        if (active.equals("t9")) {
            for (int i = 0; i < t9Punct.length; i++) t9Punct[i] = keyboard.symbols.get("R" + i, KeyboardSymbols.TAP);
        }
        for (String id : keyboard.cells.keySet()) {
            if (id.equals(KeyboardLayout.PAD) || id.equals(KeyboardLayout.RAIL)) continue;
            Key k = makeKey(id, upper);
            if (id.equals("SHIFT") && active.equals("qwerty")) k.symbols("'", "'");
            else k.symbols(keyboard.symbols.effective(id, KeyboardSymbols.HOLD), keyboard.symbols.effective(id, KeyboardSymbols.UP));
            // 批量禁用手势时仍锚定原按键，避免同一次上滑误触上一行的字母。
            k.symbolSlot = keyboard.symbols.supports(id, KeyboardSymbols.UP);
            LanguageProfile p = keyboard.profile;
            if (p != null && p.isLetter(id)) {
                if (!p.flick(id).isEmpty()) {
                    k.flick = p.flick(id);
                    if (p.kana() && isShift()) k.flick = ScriptInput.kana(k.flick,true);
                    k.symbolSlot = true;
                } else if (!p.accents(id).isEmpty() && !keyboard.symbols.overridden(id,KeyboardSymbols.HOLD)) {
                    String accents = p.accents(id);
                    if (p.kana()) accents = isShift() ? ScriptInput.kana(accents,true) : accents;
                    else if (isShift()) accents = accents.replace("ß","ẞ").toUpperCase(java.util.Locale.ROOT);
                    k.accents = k.hold == null ? accents : accents + k.hold;
                    k.hold = accents.substring(0,1);
                    k.alt = k.up==null ? k.hold : k.hold+"↑"+k.up;
                }
            }
            keys.put(id, k);
        }
        layout(getWidth());
    }

    private Key makeKey(String id, boolean upper) {
        LanguageProfile p = keyboard.profile;
        if (p != null && p.isLetter(id)) {
            boolean shifted = isShift();
            String label = p.label(id, shifted);
            String key = p.key(id,shifted);
            if (p.kana() && shifted) label = key = ScriptInput.kana(key,true);
            return new Key(label,key,1,false);
        }
        if (KeyboardSymbols.letter(id)) {
            String capital = id.toUpperCase(java.util.Locale.ROOT);
            Key k = new Key(isShift() || upper ? capital : id, isShift() ? capital : id, 1, false);
            if (keyboard.mode.equals("wubi")) k.sub = WUBI_ROOT[id.charAt(0) - 'a'];
            else if (keyboard.mode.equals("double")) k.sub = doubleHint(id);
            return k;
        }
        if (id.equals(";")) {
            Key k = new Key(";", id, 1, false);
            k.sub = doubleHint(id);
            return k;
        }
        if (KeyboardSymbols.stroke(id)) return new Key(keyboard.label(id), id, 1, false);
        if ("zhuyin".equals(keyboard.mode) && Bopomofo.KEYS.accepts(id)) {
            return new Key(id, id, 1, Bopomofo.TONES.contains(id));
        }
        if (KeyboardSymbols.t9(id)) {
            int n = id.charAt(1) - '0';
            if (n==1 && (keyboard.digitOne || keyboard.cells.containsKey("SEP"))) return new Key("1",KeyboardSymbols.literal("1"),1,false);
            String label = KeyboardLayout.T9_LETTERS[n];
            String caption=n==1 ? I18n.t("分词") : upper ? label : label.toLowerCase(java.util.Locale.ROOT);
            Key k = new Key(caption, id, 1, false);
            k.sub = id.substring(1);
            return k;
        }
        if (KeyboardSymbols.digit(id)) return new Key(id.substring(1), id.substring(1), 1, false);
        if (keyboard.symbols.supports(id, KeyboardSymbols.TAP)) {
            String label = keyboard.symbols.get(id, KeyboardSymbols.TAP);
            return new Key(label, KeyboardSymbols.literal(label), 1, false);
        }
        String label;
        switch (id) {
            case "SHIFT": label = isCapsLock() ? "⇪" : "⇧"; break;
            case "SPACE": label = p != null ? p.space : chinese ? I18n.t("空格") : "space"; break;
            case "ENTER": label = "⏎"; break;
            case "DEL": label = "⌫"; break;
            case "LANG": label = p != null ? p.tag() : chinese ? "中" : "En"; break;
            case "EMOJI": label = "☺\uFE0E"; break;
            case "LEFT": label = "←"; break;
            case "RIGHT": label = "→"; break;
            case "SEP": label = I18n.current().equals("zh") ? "分词" : "ʼ"; break;
            case "SYM": label = I18n.current().equals("zh") ? I18n.t("符号")
                    : keyboard.symbols.symbolIcon(I18n.t("符号键")); break;
            case "NUM": label = "123"; break;
            case "BACK": label = I18n.t("返回"); break;
            default: label = I18n.t(keyboard.label(id));
        }
        return new Key(label, id, 1, !id.equals("SPACE"));
    }

    private String codeOpen = "";
    private String doubleHint(String id) {
        android.content.SharedPreferences prefs = getContext().getSharedPreferences("settings",Context.MODE_PRIVATE);
        return DoublePinyin.get(DoublePinyin.selected(prefs)).hint(id.charAt(0),
                prefs.getInt(DoublePinyin.HINT,DoublePinyin.HINT_ALWAYS), codeOpen);
    }

    /** The syllable that the next key continues. Only the key labels that follow the input use it. */
    void setCodeOpen(String open) {
        if (open.equals(codeOpen)) return;
        codeOpen = open;
        if (!chinese || !mode.equals("double") || panel != PANEL_KEYS) return;
        for (Key k : keys.values()) if (KeyboardSymbols.letter(k.code) || k.code.equals(";")) k.sub = doubleHint(k.code);
        invalidate();
    }

    public void setMode(String m) {
        if (m == null) m = "qwerty";
        if (m.equals(mode)) return;
        mode = m;
        resetCandidateSurface();
        capitals.reset();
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
    public void setHighlightFirst(boolean h) { if (h != highlightFirst) { highlightFirst = h; widthsDirty = true; invalidate(); } }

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

    void setInk(List<float[]> strokes) {
        ink.clear();
        ink.addAll(strokes);
        curStroke.clear();
        lastStrokeEnd=ink.isEmpty() ? 0 : System.currentTimeMillis();
        inkChanged();
        listener.onStrokes(relStrokes(),strokeSide());
        invalidate();
    }

    void setTrialInk(List<float[]> relative) {
        if (!trial) return;
        ink.clear();
        for (float[] src:relative) {
            float[] points=src.clone();
            for (int i=0;i+1<points.length;i+=2) {
                points[i]+=padRect.left; points[i+1]+=padRect.top;
            }
            ink.add(points);
        }
        lastStrokeEnd=ink.isEmpty() ? 0 : System.currentTimeMillis();
        invalidate();
    }

    /** 全屏手写时字的大小不固定，side 传 -1 让识别前按笔迹外框归一化 */
    private float strokeSide() { return isFullHand() ? -1 : padRect.height(); }

    // —— 全屏手写：叠加层的笔画用本视图坐标（键盘上方为负 y）——
    private Runnable inkListener;
    public void setInkListener(Runnable r) { inkListener = r; }
    private void inkChanged() { if (inkListener != null) inkListener.run(); }
    public List<float[]> inkStrokes() { return ink; }
    public int inkColor() { return theme.accent; }
    public int hintColor() { return theme.dim; }
    int handHintSurface() { return theme.tonal; }
    int handHintText() { return theme.onTonal; }
    public void overlayDown() { listener.onKey("HW_DOWN"); }
    public void overlayStroke(float[] pts) {
        if (pts.length < 2) return;
        ink.add(pts);
        lastStrokeEnd = System.currentTimeMillis();
        listener.onStrokes(relStrokes(), strokeSide());
        invalidate();
        inkChanged();
    }

    public void showModes() {
        heldSwitchPointer=-1;
        modeSwipe.cancel();
        languageGrid.setEmpty();
        panel=PANEL_MODE;
        languagePage=-1; // locate the active keyboard after measuring the menu
        invalidate();
        if (isFullHand() || useSplit()) shapeChanged();
    }
    // —— 语音键盘 ——
    private final VoicePanel voice;
    private final Runnable voiceHold = new Runnable() {
        public void run() {
            if (secure || pressed==null || !pressed.code.equals("SPACE") || alternate!=null || activePointer<0
                    || touchArea!=2 || cursorSwipe.active() || Float.isNaN(switchRawY) || !listener.voiceReady()) return;
            int pointer=activePointer;
            float y=switchRawY;
            cancelTouch(); // letting go must not also type a space
            feedback(null);
            listener.onTool("voice_hold");
            if (isVoice() && voice.state()==VoiceInput.LISTENING) voice.hold(pointer,y);
            invalidate();
        }
    };
    public void showVoice(String language) {
        voice.open(language);
        panel = PANEL_VOICE;
        invalidate();
        if (isFullHand() || useSplit()) shapeChanged();
    }
    public boolean isVoice() { return panel == PANEL_VOICE; }
    void setVoice(int state,String text) { voice.show(state,text); if (isVoice()) invalidate(); }
    void setVoiceLevel(float level) { voice.level(level); if (isVoice()) invalidate(); }
    void panelHeader(Canvas c,RectF back,String title,float height) { drawPanelHeader(c,back,title,height); }
    float motionScale() { return animScale; }

    private final ExpressionPanel expressions;
    public void setRecentEmoji(List<String> recent) { expressions.pages.setRecent(ExpressionPages.EMOJI, recent); }
    void setRecentKaomoji(List<String> recent) { expressions.pages.setRecent(ExpressionPages.KAOMOJI, recent); }
    void expressionKey(String value) { listener.onKey(value); }
    void hideKeyboard() { listener.onTool("hide"); }

    public void showEmoji() {
        if (secure) return;
        panel = PANEL_EMOJI;
        expressions.open();
        if (isFullHand() || useSplit()) shapeChanged();
    }
    boolean onKeyboard() { return panel == PANEL_KEYS; }
    public boolean isEmoji() { return panel == PANEL_EMOJI; }
    private boolean gridPanel() { return panel == PANEL_SYM; }
    public boolean isModes() { return panel == PANEL_MODE; }

    void rememberSwitchKey() {
        if (switchFrom == null) switchFrom = keyboard;
        if (floatingOn && !useSplit() && getParent() instanceof View && keys.containsKey("LANG")) {
            RectF key = keys.get("LANG").rect;
            View window = (View)getParent();
            floatKey.capture(window.getLeft()+getLeft()+key.centerX(), window.getTop()+getTop()+key.centerY());
        }
    }

    KeyboardLayout alignedLayout(KeyboardLayout target) {
        if (floatingOn && !useSplit()) return LanguageKey.floating(switchFrom, target);
        KeyboardDock dock = getParent() instanceof KeyboardDock ? (KeyboardDock)getParent() : null;
        return LanguageKey.align(switchFrom, target, dock == null ? getWidth() : dock.getWidth(), dp,
                dock == null ? Integer.MAX_VALUE : dock.heightLimit(),dock == null ? 1 : dock.commonRows());
    }

    void clearSwitchKey() {
        floatKey.clear();
        if (switchFrom != null) { switchFrom = null; keyboard = null; }
    }

    /** Rebuild only the final layout. Two sequential rebuilds could briefly
     * measure an unrelated keyboard when moving between scripts. */
    void switchTo(String target) {
        boolean english="english".equals(target);
        if (!english) mode=target;
        chinese=!english;
        capitals.reset();
        clearInk();
        t9Syl=new ArrayList<>();
        cancelTouch();
        // A pending result can keep the previous candidate row alive while
        // typing, but a layout change ends that composition immediately.
        resetCandidateSurface();
        reloadKeys();
        if (shapeListener!=null) shapeListener.run();
    }

    public void setChinese(boolean c) {
        if (chinese!=c) resetCandidateSurface();
        chinese = c;
        capitals.reset();
        reloadKeys();
        if (shapeListener != null) shapeListener.run();
    }

    public void toggleShift() {
        capitals.tap();
        buildRows();
        invalidate();
        announceForAccessibility(isCapsLock() ? I18n.t("大写锁定") : isShift() ? I18n.t("单次大写") : I18n.t("小写"));
    }

    public void setShift(boolean on) {
        boolean before = isShift();
        capitals.automatic(on);
        if (before != isShift()) { buildRows(); invalidate(); }
    }

    public void consumeShift() {
        boolean before = isShift();
        capitals.consume();
        if (before != isShift()) { buildRows(); invalidate(); }
    }

    public boolean isCapsLock() { return capitals.locked(); }
    public boolean isShift() { return capitals.upper(); }
    public void setPrivacy(boolean on) {
        if (access != null && privacyOn != on) access.reset();
        if (on && !privacyOn) {
            if (deletion.armed()) cancelTouch();
            setRecentEmoji(null);
            setRecentKaomoji(null);
        }
        if (privacyOn != on) {
            privacyOn = on;
            refreshDock();
        }
        invalidate();
    }
    private boolean secure = false;
    /** 密码框：不显示按键气泡、输入行和候选 */
    public void setSecure(boolean on) {
        if (access != null) access.reset();
        cancelTouch();
        if (secure != on) {
            secure = on;
            refreshDock();
        }
        toolStart=0;
        layoutTools(getWidth());
        setUtility("");
        clearSwitchKey();
        resetCandidateSurface();
    }

    private void resetCandidateSurface() {
        showToolsNow();
        composing = ""; composeCursor = -1;
        candidates = new ArrayList<>(); hints = new ArrayList<>();
        resetMotion(); candScroll = 0;
        invalidate();
    }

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
    private boolean holdingCands, waitingForResult, handwritingRow;
    private final Runnable releaseHold = new Runnable() { public void run() {
        if (!holdingCands) return;
        holdingCands = waitingForResult = handwritingRow = false;
        candidates = new ArrayList<>(); hints = new ArrayList<>(); motion.reset(); widthsDirty = true; candScroll = 0;
        invalidate();
    } };
    /** 立即切到工具栏（用户主动点"更多"、换输入框等，不需要延后） */
    public void showToolsNow() { removeCallbacks(releaseHold); if (holdingCands) releaseHold.run(); }
    boolean holding() { return holdingCands; }
    public void setState(String composing, List<String> cands, List<String> hints) {
        setState(composing, cands, hints, false);
    }

    /** 所有面板共用同一顶栏。新联想明确在路上时保留旧画面，结果或取消事件负责结束等待。 */
    void setState(String composing, List<String> cands, List<String> hints, boolean awaiting) {
        setState(composing, cands, hints, awaiting, false);
    }

    void setHandCandidates(List<String> cands, List<String> readings) {
        setState("", cands, readings, false, true);
    }

    private void setState(String composing, List<String> cands, List<String> hints, boolean awaiting, boolean handwriting) {
        if (secure) { composing = null; cands = null; hints = null; }
        List<String> next = cands == null ? new ArrayList<String>() : cands;
        boolean toTools = (composing == null || composing.isEmpty()) && next.isEmpty();
        boolean typing = !toTools && awaiting && next.isEmpty() && !candidates.isEmpty();
        if ((toTools || typing) && !secure && showingCandidates() && isAttachedToWindow()) {
            // 空刷新不能无限重置短暂保留计时。引擎接手或取消时才改变等待方式。
            if (!holdingCands || awaiting != waitingForResult) {
                removeCallbacks(releaseHold);
                if (!awaiting) postDelayed(releaseHold, TOOLS_HOLD_MS);
            }
            holdingCands = true;
            handwritingRow = false;
            waitingForResult = awaiting;
            this.composing = typing ? composing : "";
            candidatePress = null;
            composeCursor = -1;
            invalidate();
            return;
        }
        if (holdingCands) { holdingCands = waitingForResult = false; removeCallbacks(releaseHold); }
        boolean changed = !next.equals(candidates);
        if (changed) {
            motion.changed(android.os.SystemClock.uptimeMillis(), !candidates.isEmpty() && !next.isEmpty()
                    && candScroll == 0 && panel == PANEL_KEYS && !secure && animScale > 0);
        }
        widthsDirty |= handwritingRow != handwriting;
        handwritingRow = handwriting && !secure && !next.isEmpty();
        widthsDirty |= changed || (hints == null ? !this.hints.isEmpty() : !hints.equals(this.hints));
        boolean resetScroll = changed || !this.composing.equals(composing);
        this.composing = composing == null ? "" : composing;
        this.candidates = next;
        this.hints = hints == null ? new ArrayList<String>() : hints;
        if (resetScroll) candScroll = 0;
        invalidate();
    }

    public void showClipboard(List<String> items) { clips = items; panel = PANEL_CLIP; panelScroll = 0; invalidate(); if (isFullHand() || useSplit()) shapeChanged(); }
    public void showSymbols() {
        // 有独立 123 键时，“符”不能再次停在数字页。
        if (symTab == 1 && keyboard != null && keyboard.cells.containsKey("NUM")) symTab = 0;
        openSymbolPanel();
    }
    void showCommonSymbols() {
        symTab = 0;
        openSymbolPanel();
    }
    void setUtility(String mode) {
        if (mode.equals(utility)) return;
        utility = mode;
        numberPad.clear();
        if (panel == PANEL_NUMBERS) layoutNumbers(getWidth());
        invalidate();
    }
    public void showNumbers() {
        panel = PANEL_NUMBERS;
        layoutNumbers(getWidth());
        invalidate();
        if (isFullHand() || useSplit()) shapeChanged();
    }
    private void openSymbolPanel() {
        panel = PANEL_SYM;
        layoutSymbols(getWidth());
        panelScroll = 0;
        invalidate();
        if (isFullHand() || useSplit()) shapeChanged();
    }
    public void hidePanel() {
        heldSwitchPointer=-1;
        modeSwipe.cancel();
        boolean was = panel != PANEL_KEYS;
        if (isEmoji()) expressions.cancel();
        if (isVoice()) voice.letGo();
        if (isMore()) {
            moreItems = new ArrayList<>();
            moreLabels = new ArrayList<>();
            moreReadings = null;
            laidOutMore = null;
            moreCellRects.clear();
            moreTabRects.clear();
            pressedMore = -1;
            moreLoading = moreBrowsing = false;
        }
        panel = PANEL_KEYS;
        invalidate();
        if (was && (isFullHand() || useSplit())) shapeChanged();
    }
    public boolean isClipboard() { return panel == PANEL_CLIP; }
    private boolean clipOff = false;   // 剪贴板记录未开启：面板给出"开启"入口
    public void setClipOff(boolean off) { clipOff = off; if (panel == PANEL_CLIP) invalidate(); }
    // —— 快速输入面板（与剪贴板面板同样式）——
    private List<String> quick = new ArrayList<>();
    public void showQuick(List<String> items) { quick = items; panel = PANEL_QUICK; panelScroll = 0; invalidate(); if (isFullHand() || useSplit()) shapeChanged(); }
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

    private boolean moreBrowsing, moreLoading;
    private List<String> laidOutMore, moreReadings;
    private int moreWidth;

    public void showMore(List<String> labels, List<List<String>> items, int sel) {
        showMore(labels, items, sel, true, false);
    }

    void showHandMore(List<String> words, List<String> readings) {
        showMore(java.util.Collections.singletonList("手写"), java.util.Collections.singletonList(words), 0);
        moreReadings = readings;
    }

    // A shape keyboard uses the decorated candidate strip verbatim. Keep
    // inserted symbols, emoji and the hints at exactly the same indices.
    void showShapeMore() {
        showMore(java.util.Collections.singletonList("全部"), java.util.Collections.singletonList(candidates), 0);
        if (!hints.isEmpty()) moreReadings=hints;
    }

    boolean browsingMore() { return moreBrowsing; }
    void waitForMore() { moreLoading = true; pressedMore = -1; }

    void showMore(List<String> labels, List<List<String>> items, int sel, boolean reset, boolean loading) {
        int selected = Math.max(0, Math.min(sel, labels.size() - 1));
        if (reset || !isMore()) {
            panelScroll = moreLeftScroll = moreLeftH = panelContentH = 0;
            moreBrowsing = false;
            moreTabRects.clear();
            laidOutMore = null;
        }
        if (selected != moreSel || selected >= items.size() || items.get(selected) != laidOutMore) {
            pressedMore = -1;
            moreCellRects.clear();
        }
        moreLabels = labels;
        moreReadings = null;
        moreItems = items;
        moreSel = selected;
        moreLoading = loading;
        panel = PANEL_MORE;
        invalidate();
        if (isFullHand() || useSplit()) shapeChanged();
    }
    public boolean isMore() { return panel == PANEL_MORE; }
    private float moreLeftW() { return panes==null ? 78*dp : Math.min(78*dp,panes.pane*.38f); }
    private float moreViewport() { return panes==null ? getHeight()-barH : panes.keyHeight; }

    private void drawMoreControls(Canvas c,float top,float h,float lw) {
        float btnH=panes==null ? 44*dp : Math.min(44*dp,(moreViewport()-14*dp)/3);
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
        String back=I18n.t("返回");
        if (panes!=null) fitLabel(back,moreBack.width()-6*dp);
        drawCenter(c, back, moreBack);
        // 分组标签（可滚动）
        float listBottom = moreDel.top - 4 * dp;
        c.save();
        c.clipRect(0, top, lw, listBottom);
        moreTabRects.clear();
        float tabStep = Math.max(36 * dp, Math.min(44 * dp, (listBottom - top - 6 * dp) / 3));
        moreLeftH = 6 * dp + moreLabels.size() * tabStep;
        moreLeftScroll = Math.min(moreLeftScroll, Math.max(0, moreLeftH - (listBottom - top)));
        float y = top + 4 * dp - moreLeftScroll;
        for (int i = 0; i < moreLabels.size(); i++) {
            RectF r = new RectF(4 * dp, y, lw - 4 * dp, y + tabStep - 2 * dp);
            moreTabRects.add(r);
            if (i == moreSel) {
                paint.setColor(theme.tonal);
                c.drawRoundRect(r, 12 * dp, 12 * dp, paint);
            }
            textPaint.setColor(i == moreSel ? theme.accent : barFg());
            textPaint.setTypeface(i == moreSel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            String label = I18n.t(moreLabels.get(i));
            textPaint.setTextSize(14*dp);
            if (panes!=null) {
                fitLabel(label,r.width()-10*dp);
                textPaint.setTextSize(Math.max(11.5f*dp,textPaint.getTextSize()));
            }
            float room=r.width()-8*dp;
            CharSequence el = textPaint.measureText(label)<=room ? label :
                    TextUtils.ellipsize(label, textPaint, room, TextUtils.TruncateAt.END);
            drawCenter(c, el.toString(), r);
            y += tabStep;
        }
        c.restore();
    }

    private void drawMore(Canvas c,boolean right) {
        float top=barH, w=barWidth(), h=barH+moreViewport(), lw=moreLeftW();
        if (!right) drawMoreControls(c,top,h,lw);
        // 右侧网格按内容坐标排版。滚动时只平移、绘制可见的几行。
        c.save();
        c.clipRect(lw, top, w, h);
        List<String> items = moreItems.get(moreSel);
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setTextSize(18 * dp);
        if (laidOutMore != items || moreWidth != barWidth()) layoutMore(items);
        float viewport = h - top;
        panelScroll = Math.min(panelScroll, Math.max(0, panelContentH - viewport));
        c.translate(0, top - panelScroll);
        for (int i = firstMoreAt(panelScroll); i < moreCellRects.size(); i++) {
            RectF r = moreCellRects.get(i);
            if (r.top >= panelScroll + viewport) break;
            if (panes!=null && right!=(r.left>=panes.pane)) continue;
            drawPanelKey(c, r, 12, false, i == pressedMore && !dragging, skinAlpha());
            String text = items.get(i);
            textPaint.setColor(theme.text);
            if (textPaint.measureText(text) > r.width() - 16 * dp)
                text = TextUtils.ellipsize(text, textPaint, r.width() - 16 * dp, TextUtils.TruncateAt.END).toString();
            if (moreReadings == null) drawCenter(c, text, r);
            else {
                // Align the baselines even when a common character has no label.
                c.drawText(text, r.centerX() - textPaint.measureText(text) / 2, centerY(r) + 7 * dp, textPaint);
                drawReading(c, hintAt(moreReadings, i), r.left, r.top, r.width(), theme.dim);
            }
        }
        if (items.isEmpty()) {
            textPaint.setColor(barDim());
            textPaint.setTextSize(14 * dp);
            String tip = moreLoading ? I18n.t("正在匹配…") : I18n.t("没有候选");
            float start=panes==null ? lw : panes.pane;
            c.drawText(tip, start + (w - start - textPaint.measureText(tip)) / 2, 60 * dp, textPaint);
        }
        c.restore();
        if (panes==null || right) drawPanelScrollBar(c, w, top, viewport);
    }

    private void drawPanelScrollBar(Canvas c, float w, float top, float viewport) {
        if (panelContentH > viewport + .5f && viewport > 0) {
            float thumb = Math.min(viewport, Math.max(18 * dp, viewport * viewport / panelContentH));
            float y0 = top + panelScroll * (viewport - thumb) / (panelContentH - viewport);
            paint.setColor(barDim());
            paint.setAlpha(110);
            c.drawRoundRect(w - 4 * dp, y0, w - 2 * dp, y0 + thumb, dp, dp, paint);
            paint.setAlpha(255);
        }
    }

    private void layoutMore(List<String> items) {
        laidOutMore = items;
        moreWidth = barWidth();
        moreCellRects.clear();
        float x0 = moreLeftW() + 6 * dp, x = x0, y = 6 * dp, cellH = 46 * dp, gap = 5 * dp;
        float seam=bankWidth(), start=x0, end=seam-6*dp;
        int first=0;
        for (String text : items) {
            float cw = Math.max(52 * dp, textPaint.measureText(text) + 26 * dp);
            if (moreReadings != null)
                cw = Math.max(cw, readingWidth(hintAt(moreReadings, moreCellRects.size())));
            // Read across both halves before starting a new row. Never split
            // a tappable cell, even for phrases wider than one bank.
            if (x+cw>end && x>start) {
                if (panes!=null) {
                    // Distribute spare space inside this bank only. Leave the
                    // final partial row at its natural width.
                    int count=moreCellRects.size()-first;
                    float extra=Math.min(30*dp,(end-x+gap)/count);
                    for (int i=0;i<count;i++) {
                        RectF cell=moreCellRects.get(first+i);
                        cell.left+=extra*i;
                        cell.right+=extra*(i+1);
                    }
                    first=moreCellRects.size();
                }
                if (panes!=null && start==x0) {
                    start=seam+6*dp;
                    end=moreWidth-6*dp;
                } else {
                    start=x0;
                    end=seam-6*dp;
                    y+=cellH+gap;
                }
                x=start;
            }
            cw=Math.min(cw,end-start);
            moreCellRects.add(new RectF(x, y, x + cw, y + cellH));
            x += cw + gap;
        }
        panelContentH = items.isEmpty() ? 0 : y + cellH + 8 * dp;
    }

    private int firstMoreAt(float y) {
        int lo = 0, hi = moreCellRects.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (moreCellRects.get(mid).bottom <= y) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    private int moreAt(float x, float y) {
        float contentY = y - barH + panelScroll;
        for (int i = firstMoreAt(contentY); i < moreCellRects.size(); i++) {
            RectF cell = moreCellRects.get(i);
            if (cell.top > contentY) break;
            if (cell.contains(x, contentY)) return i;
        }
        return -1;
    }

    private int skinAlpha() { return skin != null && skin.on && skin.img[0] != null ? 200 : 255; }

    private void drawCenter(Canvas c, String s, RectF r) {
        c.drawText(s, r.centerX() - textPaint.measureText(s) / 2, centerY(r), textPaint);
    }
    public boolean isSymbols() { return panel == PANEL_SYM || panel == PANEL_NUMBERS; }

    private FreshPaste pasteOffer, paintedPaste, pressedPaste;
    private static final int PASTE_NOW = TOOLS.length, PASTE_CLOSE = TOOLS.length+1;
    private final RectF pasteRect = new RectF(), pasteClose = new RectF();

    void setPaste(FreshPaste item) {
        if (pasteOffer==item) return;
        pasteOffer = item;
        paintedPaste = null;
        invalidate();
    }

    private boolean showingPaste() {
        return pasteOffer!=null && !secure && (!privacyOn || pasteOffer.verification) && !trial && composing.isEmpty() && utility.isEmpty()
                && (panel==PANEL_KEYS || panel==PANEL_NUMBERS);
    }

    private boolean showingCandidates() {
        return toolPreview==null && !showingPaste() && (!composing.isEmpty() || !candidates.isEmpty() || holdingCands);
    }
    /** 候选栏正显示候选（重新联想时据此决定是否先保留旧显示） */
    public boolean showingCandidatesNow() { return showingCandidates(); }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        setMeasuredDimension(MeasureSpec.getSize(wSpec), panes==null ? desiredHeight() : panes.height);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        if (panel==PANEL_MODE) {
            // Full-screen handwriting and split keyboards change height on opening the menu.
            // Only the initial layout may change the page size of a held switch.
            if (heldSwitchPointer>=0 && w==ow && languageGrid.isEmpty()
                    && modeSwipe.valid(languageModes,activeLanguage(),languageCols,languageCapacity,languagePage)) {
                languageCapacity=menuCapacity();
                languagePage=languageModes.indexOf(activeLanguage())/languageCapacity;
                modeSwipe.start(languageModes,activeLanguage(),languageCols,languageCapacity,languagePage);
            } else {
                cancelTouch();
                languagePage=-1;
            }
            languageGrid.setEmpty();
        }
        layout(w);
    }

    private void cellRect(KeyboardLayout.Box b, RectF r, int width) {
        float ux = (width - 2 * pad) / KeyboardLayout.WIDTH, uy = rowH / KeyboardLayout.ROW;
        r.set(pad + b.x * ux, barH + pad + b.y * uy, pad + b.right() * ux, barH + pad + b.bottom() * uy);
    }

    void cellRect(KeyboardLayout.Box b, RectF r) {
        cellRect(splitTrial && split!=null ? split.editorBounds(b) : b,r,getWidth());
    }
    int canvasX(float x) {
        return (int) Math.floor((x - pad) * KeyboardLayout.WIDTH / Math.max(1, getWidth() - 2 * pad));
    }
    int canvasY(float y) { return (int) Math.floor((y - barH - pad) * KeyboardLayout.ROW / rowH); }

    private void layout(int w) {
        if (w == 0 || keyboard==null) return;
        t9Col.setEmpty();
        padRect.setEmpty();
        for (java.util.Map.Entry<String, KeyboardLayout.Box> entry : visibleLayout(w).cells.entrySet()) {
            String id = entry.getKey();
            RectF rect = id.equals(KeyboardLayout.RAIL) ? t9Col :
                    id.equals(KeyboardLayout.PAD) ? padRect : keys.get(id).rect;
            cellRect(entry.getValue(), rect, w);
            if (split!=null && panes!=null) {
                boolean right=entry.getValue().x>=KeyboardLayout.WIDTH/2;
                rect.offset(panes.dx(right),panes.dy(right));
            }
            rect.inset(pad, pad);
        }
        layoutTools(w);
        if (panel == PANEL_NUMBERS) layoutNumbers(w);
        if (panel == PANEL_SYM) layoutSymbols(w);
    }

    private void layoutTools(int w) {
        if (panes!=null) w=barWidth();
        if (w<=0 || keyboard==null) return;
        for (RectF r:toolRects) r.setEmpty();
        toolMore.setEmpty();
        // The password strip and ephemeral paste offer have their own hit
        // maps. They must never reuse a hidden or reordered button's rectangle.
        KeyboardTools tools=keyboard.tools.visible(toolPreview!=null || canSplit());
        if (keyboard.tools!=lastTools) { toolStart=0; lastTools=keyboard.tools; }
        pasteLayout=showingPaste();
        float first=Math.min(90*dp,w*(isFullHand()?.34f:.255f));
        if (secure) {
            toolRects[KeyboardTools.HIDE].set(w-46*dp,0,w,barH);
        } else if (trial && toolPreview==null && keyboard.defaultToolbar()) {
            toolRects[0].set(6*dp,0,6*dp+first,barH);
            toolRects[3].set(w-92*dp,0,w-46*dp,barH);
            toolRects[KeyboardTools.HIDE].set(w-46*dp,0,w,barH);
        } else if (pasteLayout) {
            pasteLeft=6*dp;
            pasteRight=w-6*dp;
            if (tools.has(KeyboardTools.HIDE)) {
                pasteRight=w-46*dp;
                toolRects[KeyboardTools.HIDE].set(pasteRight,0,w,barH);
            }
            if (tools.has(KeyboardTools.MODE) && pasteRight-first>132*dp) {
                toolRects[0].set(pasteLeft,0,pasteLeft+first,barH);
                pasteLeft+=first;
            }
            if (panes!=null) {
                pasteRight=panes.pane-6*dp;
                if (tools.has(KeyboardTools.MODE))
                    toolRects[0].set(panes.pane+6*dp,0,panes.pane+6*dp+first,barH);
                pasteLeft=6*dp;
            }
        } else {
            KeyboardTools.Strip strip=panes==null ? tools.strip(w/dp,toolStart) : tools.splitStrip(panes.pane/dp,toolStart);
            toolStart=strip.start;
            toolNext=strip.next;
            if (strip.paged) toolMore.set(strip.more*dp,0,w,barH);
            for (int i=0;i<TOOLS.length;i++) if (strip.right[i]>strip.left[i])
                toolRects[i].set(strip.left[i]*dp,0,strip.right[i]*dp,barH);
        }
    }

    // 全屏手写的主键盘只有一行。切换面板后即使视图大小没变，底栏也要按面板行数重算。
    private void layoutSymbols(int w) {
        if (w <= 0) return;
        float unit = (w - pad * 2) / 10f;
        symBottom.clear();
        float by = barH + pad + rowH * (keyRows() - 1);
        String[][] b = {{I18n.t("返回"), "BACK", "1.6"}, {"123", "NUM", "1.6"}, {I18n.t("空格"), "SPACE", "3.2"},
                {"⌫", "DEL", "1.8"}, {"⏎", "ENTER", "1.8"}};
        float x = pad;
        for (String[] k : b) {
            Key key = new Key(k[0], k[1], Float.parseFloat(k[2]), !k[1].equals("SPACE"));
            key.rect.set(x + pad, by + pad, x + key.weight * unit - pad, by + rowH - pad);
            x += key.weight * unit;
            symBottom.add(key);
        }
    }

    /** 独立的 123 面板使用九宫数字。符号页内的横排数字分类保持原样。 */
    private void layoutNumbers(int w) {
        if (numberPad.isEmpty()) {
            for (String code : NUMBER_KEYS) {
                boolean calc = utility.equals("v");
                if (calc && code.equals("SPACE")) code = "=";
                String label = !calc ? code : code.equals("*") ? "×" : code.equals("/") ? "÷" :
                        code.equals("-") ? "−" : code;
                Key key = code.length() == 1 ? new Key(label, code, 1, !Character.isDigit(code.charAt(0))) :
                        makeKey(code, false);
                if (calc && code.equals("ENTER")) key = new Key(I18n.t("确定"),"ACCEPT_TOOL",1,true);
                if (calc && code.equals("SYM")) key = new Key(":",":",1,true);
                if (calc && code.equals("+")) key.symbols("(", "(");
                if (calc && code.equals("-")) key.symbols(")", ")");
                if (calc && code.equals("*")) key.symbols("%", "%");
                if (!calc && code.equals(".")) key.symbols(":",":");
                numberPad.add(key);
            }
        }
        float unit = (w - 2 * pad) / 5f, height = rowH * keyRows() / 4;
        for (int i = 0; i < numberPad.size(); i++) {
            float left = pad + (i % 5) * unit, top = barH + pad + (i / 5) * height;
            numberPad.get(i).rect.set(left + pad, top + pad, left + unit - pad, top + height - pad);
        }
    }

    private float centerY(RectF r) { return r.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f; }

    @Override
    protected void onDraw(Canvas c) {
        extensions.afterFrame();
        boolean roundBottom=panes==null && floatingOn && (!useSplit() || splitMovable());
        if (panes!=null) {
            c.save();
            splitClip.rewind();
            for (int i=0;i<2;i++) {
                boolean right=i==1;
                int x=panes.x(right),y=panes.barY(right);
                float radius=12*dp;
                splitClip.addRoundRect(x,y,x+panes.pane,panes.bottom(right),radius,radius,Path.Direction.CW);
                if (panes.handle>0 || right==panes.headerRight && panes.preview>0)
                    splitClip.addRect(x,y,x+panes.pane,y+radius,Path.Direction.CW);
                if (panes.handle==0)
                    splitClip.addRect(x,panes.bottom(right)-radius,x+panes.pane,panes.bottom(right),Path.Direction.CW);
            }
            c.clipPath(splitClip);
        } else if (roundBottom) {
            c.save();
            splitClip.rewind();
            splitClip.addRoundRect(0,-14*dp,getWidth(),getHeight(),14*dp,14*dp,Path.Direction.CW);
            c.clipPath(splitClip);
        }
        if (skin != null && skin.on && skin.img[0] != null) drawCover(c, skin.img[0]);
        else if (material != null) material.background(c, getWidth(), getHeight(), liveBlur);
        else c.drawColor(theme.keyboard);
        if (editor != null) {
            drawKeys(c);
            editor.draw(c);
        } else drawSurface(c);
        if (splitTrial && split!=null && onKeyboard()) {
            // Use a visible centre gutter in the editor, including during a drag.
            float edge=pad+(getWidth()-2*pad)*split.arm/KeyboardLayout.WIDTH;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.bg);
            c.drawRect(edge,barH,getWidth()-edge,getHeight(),paint);
        }
        if (panes!=null || roundBottom) c.restore();
        if (access != null) access.draw(c, dp);
    }

    private final KeyboardMotion motion = new KeyboardMotion();
    private float animScale = 1;
    private long barStart = -1, panelStart = -1, releasedAt = -1;
    private boolean hadCandidates, wasChinese;
    private int lastPanel = -1, lastTab;
    private String lastMode;
    private Key releasedKey;
    private List<String> paintedLabels, paintedHints;
    private String paintedCode;
    private final RectF pressedBounds = new RectF();
    private KeyboardMotion.Press candidatePress;
    private float[] measuredWidths = new float[48];
    private boolean widthsDirty = true;

    private void refreshMotionScale() {
        try {
            animScale = android.animation.ValueAnimator.areAnimatorsEnabled()
                    ? Math.min(1.5f, android.provider.Settings.Global.getFloat(getContext().getContentResolver(),
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)) : 0;
        } catch (RuntimeException ignored) { animScale = 1; }
    }

    private void resetMotion() {
        motion.reset();
        barStart = panelStart = releasedAt = -1;
        lastPanel = -1;
        candidatePress = null;
        releasedKey = null;
        paintedLabels = paintedHints = null;
        paintedCode = null;
        widthsDirty = true;
        candRects.clear();
    }

    private void rememberCandidate(float x, float y) {
        candidatePress = null;
        if (holdingCands || paintedLabels == null || x >= candListRight) return;
        for (int i = 0; i < candRects.size() && i < paintedLabels.size(); i++) {
            if (!candRects.get(i).contains(x, y)) continue;
            pressedBounds.set(candRects.get(i));
            candidatePress = new KeyboardMotion.Press(paintedLabels, paintedHints, paintedCode, i);
            break;
        }
    }

    private void drawSurface(Canvas c) {
        if (isEmoji()) {
            lastPanel = panel;
            paintedLabels = paintedHints = null;
            expressions.draw(c, theme, hideW() > 0, animScale);
            drawDeleteHint(c);
            return;
        }
        boolean bar = showingCandidates();
        int tab = gridPanel() ? symTab : panel == PANEL_MORE ? moreSel : 0;
        long now = android.os.SystemClock.uptimeMillis();
        boolean animate = animScale > 0 && !secure && activePointer < 0 && lastPanel >= 0;
        if (animate && bar != hadCandidates) barStart = now;
        if (animate && (panel != lastPanel || tab != lastTab || !mode.equals(lastMode) || chinese != wasChinese))
            panelStart = now;
        lastPanel = panel; lastTab = tab; lastMode = mode;
        wasChinese = chinese; hadCandidates = bar;
        float barLeft = KeyboardMotion.remaining(now, barStart, KeyboardMotion.ROW_MS, animScale);
        float panelLeft = KeyboardMotion.remaining(now, panelStart, KeyboardMotion.PANEL_MS, animScale);
        // One virtual strip and one scroll offset. Each bank clips its own
        // viewport at its physical position, even at two different heights.
        boolean hintInBar=deleteUsesBar();
        for (int i=0;i<(panes==null ? 1 : 2);i++) {
            if (hintInBar && (panes==null || (i==1)==(deleteX>=getWidth()*.5f))) continue;
            c.save();
            if (panes!=null) {
                clipPane(c,i,0,barH);
            } else if (barLeft>0) c.clipRect(0,0,getWidth(),barH);
            if (edition()!=null && skin.img[0]==null) edition().bar(c,barWidth(),barH);
            if (barLeft>0) c.translate(0,barLeft*3*dp);
            if (bar) drawCandidates(c,now,i==1);
            else {
                paintedLabels = paintedHints = null;
                paintedCode = null;
                drawToolbar(c);
            }
            c.restore();
        }
        // 不淡出整个画布。背景与按键范围保持稳定，同一时刻只画当前面板。
        if (panelLeft > 0) {
            c.save();
            c.clipRect(0, barH, getWidth(), getHeight());
            c.translate(0, panelLeft * 5 * dp);
        }
        if (listPanel()) drawClipboard(c);
        else if (gridPanel()) drawSymbols(c);
        else if (panel == PANEL_VOICE) voice.draw(c,theme,barH,40*dp,pad,barFg(),barDim());
        else if (panel == PANEL_MODE) drawLanguages(c);
        else if (panel == PANEL_MORE && panes!=null) {
            for (int i=0;i<2;i++) {
                c.save();
                clipPane(c,i,barH,barH+panes.keyHeight);
                drawMore(c,i==1);
                c.restore();
            }
        }
        else if (panel == PANEL_MORE) drawMore(c,false);
        else drawKeys(c);
        if (panelLeft > 0) c.restore();
        drawDeleteHint(c);
        if (barLeft > 0 || panelLeft > 0) postInvalidateOnAnimation();
    }

    // Keep the hint in the touched pane, including when the panes have different heights.
    private final RectF deleteHint=new RectF();
    private boolean deleteUsesBar() {
        if (deleteFrame!=null && deleteFrame.line!=null) return true;
        if (!deletion.preview() || deletion.cancelled() || isEmoji()) return false;
        // Number pads and custom layouts can put backspace in the first
        // row. Reserve the strip instead of painting over its text or icons.
        float top=panes==null ? 0 : panes.barY(deleteX>=getWidth()*.5f);
        return deleteY-87*dp<top+barH;
    }

    private void drawDeleteHint(Canvas c) {
        if (!deletion.preview() || deletion.cancelled()) return;
        String action=deleteAction();
        boolean unavailable=DeleteSwipe.RESTORE.equals(action) && !listener.canUndoDelete();
        String label=action==null ? I18n.t("取消") : DeleteSwipe.ALL.equals(action)
                ? listener.hasDraft() ? I18n.t("清空输入")
                : secure || privacyOn ? I18n.t("清空文本框，无法撤销") : I18n.t("清空文本框")
                : unavailable ? I18n.t("暂无可恢复内容")
                : DeleteSwipe.RESTORE.equals(action) ? I18n.t("撤销删除")
                : (deleteFrame!=null ? deleteFrame.selected : listener.deletingSelection()) ? I18n.t("删除选区")
                : I18n.t("删除")+" ×"+(deleteFrame==null ? DeleteSwipe.steps(action) : deleteFrame.count);
        boolean right=deleteX>=getWidth()*.5f;
        float min=panes==null ? 0 : panes.x(right);
        float top=panes==null ? 0 : panes.barY(right);
        float width=bankWidth();
        if (deleteFrame!=null && deleteFrame.line!=null && !unavailable) {
            drawDeleteLine(c,min,top,width,label,action==null);
            return;
        }
        textPaint.setTextSize(14*dp);
        float length=textPaint.measureText(label);
        if (length>width-36*dp) textPaint.setTextSize(14*dp*Math.max(.5f,(width-36*dp)/length));
        float w=Math.min(width-12*dp,textPaint.measureText(label)+26*dp);
        float left=min+(width-w)/2;
        if (Math.abs(deleteX-min-width/2)<w/2+22*dp)
            left=deleteX<min+width/2 ? min+width-w-6*dp : min+6*dp;
        float y=deleteUsesBar() ? top+(barH-32*dp)/2 : Math.max(top+6*dp,deleteY-87*dp);
        deleteHint.set(left,y,left+w,y+32*dp);
        paint.setColor(action==null || unavailable ? theme.tonal : theme.accent);
        c.drawRoundRect(deleteHint,16*dp,16*dp,paint);
        textPaint.setColor(action==null || unavailable ? theme.onTonal : theme.onAccent);
        c.drawText(label,deleteHint.centerX()-textPaint.measureText(label)/2,centerY(deleteHint),textPaint);
    }

    private void drawDeleteLine(Canvas c,float left,float top,float width,String label,boolean cancel) {
        c.save();
        c.translate(left,top);
        c.clipRect(0,0,width,barH);
        if (isEmoji()) c.drawColor(theme.keyboard);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(theme.key);
        c.drawRoundRect(5*dp,5*dp,width-5*dp,barH-5*dp,12*dp,12*dp,paint);
        textPaint.setTextSize(13*dp);
        float max=Math.max(36*dp,width*.4f);
        if (textPaint.measureText(label)>max) textPaint.setTextSize(11*dp);
        String badge=TextUtils.ellipsize(label,textPaint,max,TextUtils.TruncateAt.END).toString();
        float x=width-26*dp-textPaint.measureText(badge);
        deleteHint.set(x,9*dp,width-9*dp,barH-9*dp);
        paint.setColor(cancel ? theme.tonal : theme.accent);
        c.drawRoundRect(deleteHint,9*dp,9*dp,paint);
        textPaint.setColor(cancel ? theme.onTonal : theme.onAccent);
        c.drawText(badge,deleteHint.centerX()-textPaint.measureText(badge)/2,centerY(deleteHint),textPaint);
        if (deleteLine==null) {
            deleteFont.setColor(theme.text);
            deleteFont.setTextSize((width<240*dp ? 15 : 17)*dp);
            deleteLine=FloatingPreview.layout(deleteFrame.line.text,deleteFont);
        }
        FloatingPreview.drawLine(c,deleteLine,deleteFrame.line,theme,paint,deleteSelection,dp,x+6*dp,barH);
        c.restore();
    }

    private void clipPane(Canvas c,int side,float top,float bottom) {
        boolean right=side==1;
        c.translate(panes.barOrigin(right),panes.barY(right));
        c.clipRect(side*panes.pane,top,(side+1)*panes.pane,bottom);
    }

    private String modeLabel() {
        if (!chinese) return I18n.current().equals("zh") ? "英文" : "EN";
        if (keyboard.profile!=null) return keyboard.profile.tag();
        if (!I18n.current().equals("zh") && (mode.equals("hand") || mode.equals("fullhand"))) return "✎";
        switch (mode) {
            case "t9": return I18n.t("九键");
            case "hand": return I18n.t("手写");
            case "fullhand": return I18n.t("全屏手写");
            case "wubi": return I18n.t("五笔");
            case "double": return I18n.t("双拼");
            case "stroke": return I18n.t("笔画");
            case "zhuyin": return I18n.t("注音");
            default: return I18n.t("全拼");
        }
    }

    private void drawPaste(Canvas c) {
        float left = pasteLeft + 3*dp, right = pasteRight - 3*dp;
        float cy = barH/2+dp, r = 17*dp;
        if (right <= left) return;
        float close = Math.min(37*dp, (right-left)*.30f);
        pasteRect.set(left,cy-r,right,cy+r);
        pasteClose.set(right-close,0,right,barH);
        boolean down = pressedPaste==pasteOffer;
        paint.setColor(down && pressedTool==PASTE_NOW ? theme.keyPressed : theme.tonal);
        c.drawRoundRect(pasteRect,r,r,paint);
        float start = left + 12*dp, end = pasteClose.left - 4*dp;
        int tint = theme.onTonal;
        if (end-start >= 72*dp) {
            drawBrandIcon(c,"clipboard",start+7*dp,cy,18,tint);
            start += 22*dp;
        }
        textPaint.setColor(tint);
        textPaint.setTextSize(14*dp);
        textPaint.setTypeface(PreludeUi.MEDIUM);
        if (end-start >= 110*dp) {
            String label=pasteOffer.verification ? I18n.t("填入") : I18n.t("粘贴");
            if (textPaint.measureText(label)+80*dp <= end-start) {
                c.drawText(label,start,centerY(pasteRect),textPaint);
                start += textPaint.measureText(label)+8*dp;
            }
            textPaint.setTypeface(Typeface.DEFAULT);
        }
        CharSequence label=TextUtils.ellipsize(pasteOffer.preview,new TextPaint(textPaint),
                Math.max(0,end-start),TextUtils.TruncateAt.END);
        c.save();
        c.clipRect(start,0,end,barH);
        c.drawText(label.toString(),start,centerY(pasteRect),textPaint);
        c.restore();
        float x=pasteClose.centerX(), hit=4.5f*dp;
        stroke.setColor(down && pressedTool==PASTE_CLOSE ? theme.accent : tint);
        stroke.setStrokeWidth(1.8f*dp);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        c.drawLine(x-hit,cy-hit,x+hit,cy+hit,stroke);
        c.drawLine(x-hit,cy+hit,x+hit,cy-hit,stroke);
        paintedPaste=pasteOffer;
    }

    private void drawToolbar(Canvas c) {
        if (pasteLayout!=showingPaste()) layoutTools(getWidth());
        if (secure) {
            // 密码框：顶栏明确提示已自动进入隐私保护，只保留收起按钮
            RectF last = toolRects[KeyboardTools.HIDE];
            RectF pill = new RectF(10 * dp, barH / 2 - 16 * dp, Math.min(last.left,bankWidth()) - 6 * dp, barH / 2 + 16 * dp);
            paint.setColor(theme.tonal);
            c.drawRoundRect(pill, 16 * dp, 16 * dp, paint);
            drawBrandIcon(c, "privacy_on", pill.left + 20 * dp, pill.centerY(), 20, theme.accent);
            textPaint.setTypeface(PreludeUi.MEDIUM);
            textPaint.setTextSize(13.5f * dp);
            textPaint.setColor(theme.onTonal);
            String secureLabel=I18n.t("密码输入 · 不显示候选，不记录");
            fitLabel(secureLabel,pill.width()-46*dp);
            c.drawText(secureLabel, pill.left + 36 * dp, centerY(pill), textPaint);
            boolean p = pressedTool == KeyboardTools.HIDE;
            drawBrandIcon(c, "collapse", last.centerX(), last.centerY() + dp, 23, p ? barFg() : barDim());
            return;
        }
        if (trial && toolPreview==null && keyboard.defaultToolbar()) {
            textPaint.setTypeface(Typeface.DEFAULT);
            textPaint.setTextSize(13 * dp);
            textPaint.setColor(barDim());
            String hint = stillPreview ? I18n.t("预览")
                    : getParent() instanceof KeyboardDock && ((KeyboardDock) getParent()).constrained()
                    ? I18n.t("已适配屏幕高度") : I18n.t("试打不留记录");
            float left = toolRects[0].right;
            float room = getWidth() - 92 * dp - left;
            if (textPaint.measureText(hint) <= room)
                c.drawText(hint, left + (room - textPaint.measureText(hint)) / 2, centerY(toolRects[0]), textPaint);
        }
        boolean paste = showingPaste();
        if (paste) drawPaste(c);
        if (!toolMore.isEmpty()) {
            int tint=pressedTool==TOOL_NEXT ? barFg():barDim();
            paint.setColor(tint);
            for (int i=-1;i<=1;i++) c.drawCircle(toolMore.centerX()+i*6*dp,toolMore.centerY(),1.7f*dp,paint);
        }
        for (int i = 0; i < TOOLS.length; i++) {
            RectF r = toolRects[i];
            if (r.isEmpty()) continue;
            float x = r.centerX(), y = r.centerY() + dp;
            boolean active = (TOOLS[i].equals("privacy") && privacyOn) || (TOOLS[i].equals("clipboard") && panel == PANEL_CLIP) || (TOOLS[i].equals("quick") && panel == PANEL_QUICK)
                    || (TOOLS[i].equals("float") && (useSplit() ? movable : floatingOn)) || (i==KeyboardTools.SPLIT && useSplit())
                    || (TOOLS[i].equals("symbols") && panel == PANEL_SYM) || (TOOLS[i].equals("emoji") && panel == PANEL_EMOJI) || (TOOLS[i].equals("mode") && panel == PANEL_MODE)
                    || (i==KeyboardTools.VOICE && panel == PANEL_VOICE);
            if (toolPreview!=null) active=i==selectedTool;
            if (i == 0 || i == pressedTool || active) {
                float half = i == 0 ? r.width() * .5f - 3 * dp : Math.min(19 * dp, r.width() * .5f - 1.5f*dp);
                paint.setColor(i == pressedTool ? theme.keyPressed : active ? theme.accent : theme.tonal);
                c.drawRoundRect(x - half, y - 17 * dp, x + half, y + 17 * dp, 20 * dp, 20 * dp, paint);
            }
            int tint = i == pressedTool ? barFg() : active ? theme.onAccent : i == 0 ? theme.onTonal : barDim();
            if (i == 0) {
                textPaint.setTypeface(PreludeUi.MEDIUM);
                textPaint.setTextSize(14 * dp);
                textPaint.setColor(tint);
                String label = modeLabel();
                if (fixedTrial && toolPreview==null) {
                    fitLabel(label, r.width()-14*dp);
                    c.drawText(label,x-textPaint.measureText(label)/2,centerY(r)+dp,textPaint);
                    continue;
                }
                fitLabel(label, r.width()-29*dp);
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
            if (TOOLS[i].equals("float")) drawFloatIcon(c, x, y, tint);
            else if (i==KeyboardTools.SPLIT) drawSplitIcon(c,x,y,tint);
            else if (i==KeyboardTools.VOICE) voice.icon(c,x,y,1,tint);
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

    // 隐藏时宽度和命中区域同时归零，空闲工具栏仍提供收起入口。
    private final RectF hideRect = new RectF();
    private boolean showHideKey;
    void setShowHideKey(boolean show) {
        if (show == showHideKey) return;
        showHideKey = show;
        hideRect.setEmpty();
        candScroll = 0;
        invalidate();
    }
    private float hideW() { return showHideKey || composing.isEmpty() ? 46 * dp : 0; }
    /** 正在输入且有候选时，收起按钮左边放"展开选词表"按钮 */
    private boolean handBar() {
        return handwritingRow && composing.isEmpty() && !holdingCands && !secure;
    }
    private float moreW() {
        return utility.isEmpty() && (!composing.isEmpty() || handBar())
                && (!candidates.isEmpty() || panel == PANEL_MORE) && !secure ? 42 * dp : 0;
    }
    private float composeBottomFor() { return composing.isEmpty() ? 0 : 18 * dp; }

    /** 不在组合时（联想、手写改选），收起按钮左边放"更多"按钮（与打字时的展开按钮同一位置），点了回到工具栏。
     *  候选从同一个起点、同一条中线排列，有无输入切换时候选位置不跳动 */
    private final RectF toolsRect = new RectF();
    private boolean toolsOn() { return composing.isEmpty() || !utility.isEmpty(); }
    private float candListRight = Float.MAX_VALUE;   // 候选可见区域右边界（右侧按钮的独立区域不属于候选）
    private float toolsW() { return 0; }
    private static final float CAND_TOP_DP = 18;   // 候选行上沿：始终给输入行留位置
    private float candMidY() { return (CAND_TOP_DP * dp + barH) / 2 + dp; }

    private void drawCandidates(Canvas c,long now,boolean right) {
        hideRect.set(barWidth() - hideW(), 0, barWidth(), barH);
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
            moreRect.set(listRight - moreW(), composeBottomFor(), listRight, barH);
            listRight = moreRect.left;
        } else moreRect.setEmpty();
        c.save();
        candListRight = listRight;
        c.clipRect(0, 0, listRight, barH);
        // Calculate one hit map per frame. Painting the second viewport must
        // not advance animation state or recompute text measurements.
        if (right) drawCandidateCells(c,true);
        else drawCandidateList(c,now);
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
        if (hideRect.isEmpty()) return;
        // 收起按钮：左侧细分隔线 + 图标
        paint.setColor(PreludeUi.blend(theme.keyboard, theme.dim, .25f));
        c.drawRect(hideRect.left, candMidY() - 9 * dp, hideRect.left + dp, candMidY() + 9 * dp, paint);
        boolean touching = activePointer >= 0 && touchArea == 1 && hideRect.contains(downX, downY);
        drawBrandIcon(c, "collapse", hideRect.centerX() + dp, candMidY(), 22, touching ? theme.text : theme.dim);
    }

    private void drawCandidateList(Canvas c,long now) {
        composeBottom = 0;
        if (!composing.isEmpty()) {
            composeFont();
            boolean editing = composeCursor >= 0;
            float caret = editing ? textPaint.measureText(composing, 0, Math.min(composeCursor, composing.length())) : 0;
            // 展开按钮出现后，可见区域比收起按钮左侧再窄 42dp。滚动和裁剪使用同一右边界。
            float lineRight=panes==null ? candListRight : panes.pane;
            float width = Math.max(dp, lineRight - 20 * dp);
            if (!utility.isEmpty() && composing.startsWith(utility+" ")) fitLabel(composing,width);
            float overflow = Math.max(0, textPaint.measureText(composing) - width);
            float scroll = editing ? Math.min(overflow, Math.max(0, caret - width * .55f)) : overflow;
            composeOrigin = 15 * dp - scroll;
            composeBottom = 18 * dp;
            c.save();
            c.clipRect(10 * dp, 0, lineRight, composeBottom);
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
        float left = panes==null ? motion.row(now, animScale) : 0;
        candContentWidth = drawCandidateRow(c, top, left) + candScroll;
        if (left > 0) postInvalidateOnAnimation();
    }

    private static String hintAt(List<String> h, int i) { return i < h.size() ? h.get(i) : ""; }

    // The handwriting strip has no composing line. Put pronunciations in
    // that space so a short label doesn't push the next character offscreen.
    private float readingWidth(String label) {
        if (label.isEmpty()) return 0;
        textPaint.setTextSize(12 * dp);
        textPaint.setTypeface(Typeface.DEFAULT);
        float width = textPaint.measureText(label) + 12 * dp;
        textPaint.setTextSize(18 * dp);
        return width;
    }

    private void drawReading(Canvas c, String label, float left, float top, float width, int color) {
        if (label.isEmpty()) return;
        textPaint.setTextSize(12 * dp);
        textPaint.setTypeface(Typeface.DEFAULT);
        fitLabel(label, Math.max(dp, width - 4 * dp));
        textPaint.setColor(color);
        c.drawText(label, left + (width - textPaint.measureText(label)) / 2, top + 13.5f * dp, textPaint);
        textPaint.setTextSize(18 * dp);
    }

    private float itemWidth(String s, String hint, boolean bold) {
        textPaint.setTextSize(18 * dp);
        textPaint.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        float w = textPaint.measureText(s);
        if (handBar()) return Math.max(Math.max(43 * dp, w + 24 * dp), readingWidth(hint));
        if (!hint.isEmpty()) { textPaint.setTextSize(11 * dp); w += textPaint.measureText(hint) + 4 * dp; textPaint.setTextSize(18 * dp); }
        return Math.max(43 * dp, w + 24 * dp);
    }

    /** 从第一帧就显示可点击的新词。仅对留白做短过渡，不把两个不同汉字叠在一起。 */
    private float drawCandidateRow(Canvas c, float top, float left) {
        paintedLabels = candidates;
        paintedHints = hints;
        paintedCode = composing;
        int n = candidates.size();
        if (n > measuredWidths.length) measuredWidths = new float[n + 16];
        float start=7*dp+toolsW();
        if (widthsDirty) {
            for (int i=0;i<n;i++) measuredWidths[i]=itemWidth(candidates.get(i),hintAt(hints,i),i==0 && highlightFirst);
            if (panes!=null) KeyboardSplit.fitCandidates(measuredWidths,n,start,panes.pane,dp);
        }
        float x = start - candScroll;
        int used=0;
        for (int i = 0; i < n; i++) {
            float w = motion.width(i, measuredWidths[i], dp, left);
            if (x >= candListRight) { x += w; continue; }
            // The appearance samples cannot be scrolled. Show whole suggestions
            // there, while keeping the live strip's hint of the next word.
            if (previewProfile!=null && panes==null && x+w>candListRight) {
                if (i>0) break;
                w=candListRight-x;
            }
            float visible = Math.min(x + w, candListRight) - Math.max(0, x);
            boolean drawable = visible >= Math.min(w - 6 * dp, 54 * dp) && visible > .5f;
            if (i==candRects.size()) candRects.add(new RectF());
            RectF rect=candRects.get(i);
            used=i+1;
            if (drawable) {
                float lo=x,hi=x+w;
                if (panes!=null && lo<panes.pane && hi>panes.pane) {
                    // A cell crossing the seam stays in the bank containing
                    // its centre. The next cell keeps moving with the finger.
                    if (x+w*.5f<panes.pane) hi=panes.pane;
                    else lo=panes.pane;
                }
                rect.set(lo,panes!=null && lo>=panes.pane ? 0 : top,hi,barH);
            } else rect.setEmpty();
            x += w;
        }
        while (candRects.size()>used) candRects.remove(candRects.size()-1);
        motion.finishRow(n);
        widthsDirty = false;
        drawCandidateCells(c,false);
        return x;
    }

    private final RectF candidateKey = new RectF();

    private void drawCandidateCells(Canvas c,boolean right) {
        float cy=candMidY(), halfH=15*dp;
        for (int i=0;i<candRects.size();i++) {
            RectF cell=candRects.get(i);
            if (cell.isEmpty() || panes!=null && right!=(cell.left>=panes.pane)) continue;
            String text=candidates.get(i), hint=hintAt(hints,i);
            boolean first=i==0 && highlightFirst;
            boolean touching=activePointer>=0 && touchArea==1 && !dragging && candidatePress!=null
                    && candidatePress.label.equals(text) && candidatePress.hint.equals(hint);
            if (first || touching) {
                paint.setColor(first ? touching ? theme.accentPressed : theme.accent : theme.keyPressed);
                if (material != null) {
                    candidateKey.set(cell.left, cy-halfH, cell.right, cy+halfH);
                    if (edition()!=null && skin.img[0]==null)
                        edition().candidate(c,candidateKey,paint.getColor(),first,touching);
                    else if (edition()!=null) c.drawRoundRect(candidateKey,halfH,halfH,paint);
                    else material.key(c, candidateKey, paint.getColor(), false, first, touching, false);
                } else c.drawRoundRect(cell.left,cy-halfH,cell.right,cy+halfH,halfH,halfH,paint);
            }
            c.save();
            c.clipRect(cell);
            if (handBar() && !hint.isEmpty()) {
                drawReading(c, hint, cell.left, 0, cell.width(), barFg());
                hint = "";
            }
            drawCandText(c,text,hint,first,cell.left,cell.width(),(barH+CAND_TOP_DP*dp)*.5f);
            c.restore();
        }
    }

    private void drawCandText(Canvas c, String s, String hint, boolean first, float x, float w, float cy) {
        textPaint.setTextSize(18 * dp);
        textPaint.setTypeface(first ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        float labelW = textPaint.measureText(s), hintW = 0;
        if (!hint.isEmpty()) {
            textPaint.setTextSize(11 * dp);
            hintW = textPaint.measureText(hint) + 4 * dp;
            textPaint.setTextSize(18 * dp);
        }
        if ((panes!=null || previewProfile!=null) && labelW+hintW>w-3*dp) {
            float room=Math.max(dp,w-3*dp);
            if (hintW>0 && labelW+hintW>room) { hint=""; hintW=0; }
            if (labelW>room) {
                textPaint.setTextSize(Math.max(13.5f*dp,18*dp*room/labelW));
                s=TextUtils.ellipsize(s,textPaint,room,TextUtils.TruncateAt.END).toString();
                labelW=textPaint.measureText(s);
            }
        }
        float start = x + (w - labelW - hintW) / 2;
        float base = cy - (textPaint.descent() + textPaint.ascent()) * .5f + dp;
        int selectedInk = edition()!=null && skin.img[0]==null ? edition().chosen() : theme.onAccent;
        textPaint.setColor(first ? selectedInk : barFg());
        c.drawText(s, start, base, textPaint);
        if (!hint.isEmpty()) {
            textPaint.setTextSize(11 * dp);
            textPaint.setTypeface(Typeface.DEFAULT);
            textPaint.setColor(first ? selectedInk : barDim());
            c.drawText(hint, start + labelW + 4 * dp, base, textPaint);
            textPaint.setTextSize(18 * dp);
        }
        textPaint.setAlpha(255);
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

    /** 外观选择器中只画三枚示例键。与实际键盘共用键面、文字和图标，不参与命中测试。 */
    Bitmap styleSample(Skin.Profile profile) {
        setPreview(profile);
        Bitmap b = Bitmap.createBitmap(theme.px(122), theme.px(62), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        if (material == null) c.drawColor(theme.keyboard);
        else material.background(c, b.getWidth(), b.getHeight(), false);
        Key[] sample = {new Key("A", "a", 1, false), new Key("S", "s", 1, false),
                new Key("↵", "ENTER", 1, true)};
        for (int i = 0; i < sample.length; i++) {
            float x = (6 + i * 38) * dp;
            sample[i].rect.set(x, 8 * dp, x + 34 * dp, 54 * dp);
            drawKey(c, sample[i], false);
        }
        return b;
    }

    private void drawPanelKey(Canvas c, RectF r, float radius, boolean function, boolean down, int alpha) {
        paint.setColor(down ? theme.keyPressed : function ? theme.keyFunc : theme.key);
        paint.setAlpha(alpha);
        if (material != null) material.key(c, r, paint.getColor(), function, false, down, alpha != 255);
        else if (styleExtension != null) drawExtensionKey(c, r);
        else c.drawRoundRect(r, radius * dp, radius * dp, paint);
        paint.setAlpha(255);
    }

    private void drawExtensionKey(Canvas c, RectF rect) {
        float radius = styleExtension.radius * dp;
        c.drawRoundRect(rect, radius, radius, paint);
        if (styleExtension.border > 0) {
            stroke.setColor(PreludeUi.blend(paint.getColor(), theme.text, .27f));
            stroke.setAlpha(paint.getAlpha());
            stroke.setStrokeWidth(styleExtension.border * dp);
            c.drawRoundRect(rect, radius, radius, stroke);
            stroke.setAlpha(255);
        }
    }

    private void drawKey(Canvas c, Key k, boolean isPressed) {
        boolean enter = k.code.equals("ENTER") || k.code.equals("ACCEPT_TOOL");
        boolean space = k.code.equals("SPACE");
        boolean shiftKey = k.code.equals("SHIFT");
        boolean highlighted = enter || shiftKey && isCapsLock();
        float rad = (enter || space ? 22 : k.func ? 16 : 11) * dp;
        int surface = highlighted ? theme.accent : k.func ? theme.keyFunc : theme.key;
        if (isPressed) surface = highlighted ? theme.accentPressed : theme.keyPressed;
        int keyStyle = skin != null ? skin.style : 0;
        if (styleExtension != null) rad = styleExtension.radius * dp;
        else if (material != null) rad = material.radius(k.rect);
        else if (keyStyle == 2) rad = Math.min(k.rect.height() / 2f, rad * 1.9f);   // 圆润：大圆角
        else if (keyStyle == 3) rad = Math.min(k.rect.height() / 3f, (k.func || space ? 9 : 5) * dp);
        else if (keyStyle == Skin.CLASSIC) {
            rad = Math.min(k.rect.height() / 4f, 6 * dp);
            if (k.func && !highlighted && !isPressed) surface = PreludeUi.blend(theme.keyFunc, theme.accent, theme.dark ? .07f : .16f);
        } else if (keyStyle == 1 && !highlighted && !isPressed) {
            // 扁平：字母键无底色，功能键只留浅色底
            surface = k.func || space ? (theme.keyFunc & 0x00FFFFFF) | 0x66000000 : 0;
        }
        int fg = theme.text, fgDim = theme.dim;
        int iconColor = highlighted ? theme.onAccent : theme.onTonal;
        EditionMaterial look = edition();
        if (look != null) {
            float localY = k.rect.centerY();
            if (panes!=null) localY -= panes.dy(k.rect.centerX() >= getWidth()*.5f);
            int row = Math.max(0,(int)((localY-barH-pad)/Math.max(1,rowH)));
            look.place(k.rect.centerX() / Math.max(1, getWidth()), row, k.code);
            surface = look.surface(row, k.func, highlighted, k.code, isPressed);
            fg = look.foreground(false, highlighted);
            fgDim = look.hint();
            iconColor = look.foreground(true, highlighted);
        } else if (keyStyle == Skin.CONTRAST) {
            fg = fgDim = material.ink();
            if (!highlighted) iconColor = fg;
        } else if (Skin.glass(keyStyle)) {
            fgDim = PreludeUi.blend(theme.dim, theme.text, .5f);
        }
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
                int sc = surface;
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
        // 单次大写为描边实心箭头，锁定为高对比实色底和下划线箭头，图片皮肤也能分辨。
        if (shiftKey && isShift()) {
            kimg = null;
            surface = isCapsLock() ? isPressed ? theme.accentPressed : theme.accent :
                    isPressed ? theme.keyPressed : theme.tonal;
            iconColor = isCapsLock() ? theme.onAccent : theme.onTonal;
        }
        // 只缩短打字机的字母键帽。命中区域、弹出提示、编辑器与分体键盘仍共用原始键位。
        boolean roundFace = look != null && keyStyle == Skin.TYPEWRITER && !k.func && !space
                && k.sub == null && kimg == null && skin.img[0] == null && (surface >>> 24) == 255
                && k.rect.width() >= 22 * dp && k.rect.height() > k.rect.width();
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
            if (material != null) {
                if (look!=null) look.key(c,k.rect,surface,k.func,highlighted,isPressed,
                        skin.img[0]!=null || shiftKey && isShift(),space,pad,roundFace);
                else material.key(c, k.rect, surface, k.func, highlighted, isPressed,
                        skin.img[0] != null || shiftKey && isShift());
            } else {
                if (keyStyle == Skin.CLASSIC && !isPressed && (surface >>> 24) == 255) {
                    paint.setColor(theme.dark ? 0x77000000 : 0x57415070);
                    c.drawRoundRect(k.rect.left, k.rect.top + dp, k.rect.right, k.rect.bottom + 1.2f * dp, rad, rad, paint);
                }
                paint.setColor(surface);
                if (styleExtension != null) drawExtensionKey(c, k.rect);
                else c.drawRoundRect(k.rect, rad, rad, paint);
            }
        }
        if (shiftKey && isShift() && !isCapsLock()) {
            stroke.setColor(theme.accent);
            stroke.setStrokeWidth(1.5f * dp);
            c.drawRoundRect(k.rect.left + dp, k.rect.top + dp, k.rect.right - dp, k.rect.bottom - dp, rad, rad, stroke);
        }
        if (space && cursorSwipe.active() && cursorSwipe.anchorIndex()<0) {
            float x=k.rect.centerX(),y=k.rect.centerY(),a=Math.min(7*dp,Math.min(k.rect.width()*.15f,k.rect.height()*.23f));
            stroke.setColor(fg);
            stroke.setStrokeWidth(1.8f*dp);
            c.drawLine(x,y-a,x,y+a,stroke);
            for (float d:new float[]{-a,a}) {
                c.drawLine(x+d,y-a*.65f,x+d*1.65f,y,stroke);
                c.drawLine(x+d,y+a*.65f,x+d*1.65f,y,stroke);
            }
            return;
        }
        if (keyStyle == Skin.CLASSIC && space) {
            float x = k.rect.centerX(), y = k.rect.centerY() + k.rect.height() * .12f;
            float r = Math.min(19 * dp, k.rect.width() * .28f);
            stroke.setColor(fg);
            stroke.setStrokeWidth(2 * dp);
            c.drawLine(x - r, y, x + r, y, stroke);
            c.drawLine(x - r, y - 3 * dp, x - r, y, stroke);
            c.drawLine(x + r, y - 3 * dp, x + r, y, stroke);
            return;
        }
        String ic = keyIcon(k);
        float iconDp = Math.min(enter ? 26 : 23, Math.min(k.rect.width(), k.rect.height()) * .85f / dp);
        if (ic != null && drawBrandIcon(c, ic, k.rect.centerX(), k.rect.centerY(), iconDp, iconColor)) return;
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
            if (k.alt != null) {
                fitLabel(k.alt, w - 4 * dp);
                drawSymbol(c, k.alt, cx, cy - Math.min(h * .26f, 12 * dp));
            }
            textPaint.setTextSize(Math.min(17 * dp, h * .40f));
            fitLabel(k.label, w - 6 * dp);
            textPaint.setColor(fg);
            c.drawText(k.label, cx - textPaint.measureText(k.label) / 2, centerY(k.rect) + (k.alt == null ? 0 : Math.min(h * .15f, 7 * dp)), textPaint);
            return;
        }
        if (k.sub != null) {
            // 五笔、双拼的三层标记分别定位，横屏极矮时优先保留字母和编码。
            boolean hint = k.alt != null && h >= 34 * dp;
            textPaint.setTypeface(PreludeUi.MEDIUM);
            textPaint.setTextSize(Math.min(18 * dp, h * (hint ? .37f : .49f)));
            fitLabel(k.label, w - 4 * dp);
            c.drawText(k.label, cx - textPaint.measureText(k.label) / 2, cy + (hint ? .065f : -.035f) * h, textPaint);
            textPaint.setTypeface(Typeface.DEFAULT);
            textPaint.setTextSize(Math.min(11 * dp, h * (hint ? .26f : .33f)));
            textPaint.setColor(fgDim);
            float width = Math.max(w * .75f, w - 3 * dp);
            int split = k.sub.indexOf(' ');
            // 同一个双拼键可能标有两个长韵母（如 iang、uang）。窄键分行，
            // 保持主字母基线一致，宽键和较短的提示仍用一行。
            if (split > 0 && h >= 40 * dp && textPaint.measureText(k.sub) > width * 1.2f) {
                String first = k.sub.substring(0, split), second = k.sub.substring(split + 1);
                textPaint.setTextSize(Math.min(9 * dp, h * .165f));
                fitLabel(first, width);
                fitLabel(second, width);
                drawSymbol(c, first, cx, cy + .20f * h);
                drawSymbol(c, second, cx, cy + .37f * h);
            } else {
                fitLabel(k.sub, width);
                drawSymbol(c, k.sub, cx, cy + .30f * h);
            }
            if (hint) {
                textPaint.setTextSize(Math.min(9 * dp, h * .21f));
                fitLabel(k.alt, w - 3 * dp);
                drawSymbol(c, k.alt, cx + (k.alt.length() > 1 ? 0 : Math.min(5 * dp, w * .18f)), cy - .34f * h);
            }
            return;
        }
        boolean mathSign = panel == PANEL_NUMBERS && k.func && k.label.length() == 1 && "+−×÷=:".contains(k.label);
        boolean small = !mathSign && (k.func || space);
        if (roundFace) h = w;
        textPaint.setTextSize(small ? Math.min(14 * dp, h * .48f)
                : Math.min(22 * dp, Math.min(h * (roundFace && k.alt != null ? .45f : .51f), w * .86f)));
        textPaint.setTypeface(look != null ? look.type(small) :
                small || keyStyle == Skin.CONTRAST ? PreludeUi.MEDIUM : Typeface.DEFAULT);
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
            textPaint.setTextSize(roundFace ? Math.min(9 * dp, h * .24f)
                    : Math.min(10.5f * dp, h * .26f));
            textPaint.setColor(fgDim);
            fitLabel(k.alt, w - 3 * dp);
            float hintX = cx;
            if (keyStyle == 3 && !small && k.alt.length() == 1 && w >= 24 * dp)
                hintX = k.rect.right - Math.max(7 * dp, textPaint.measureText(k.alt) * .5f + 3 * dp);
            drawSymbol(c, k.alt, hintX, roundFace ? cy - h * .233f
                    : k.rect.top + Math.min(9 * dp, h * .20f));
        }
    }

    private void drawKeys(Canvas c) {
        boolean numeric = panel == PANEL_NUMBERS;
        if (!numeric && !t9Col.isEmpty()) drawT9Column(c);
        if (!numeric && !padRect.isEmpty()) drawPad(c);
        float release = KeyboardMotion.remaining(android.os.SystemClock.uptimeMillis(), releasedAt,
                KeyboardMotion.KEY_MS, animScale);
        if (release <= 0) releasedKey = null;
        for (Key k : numeric ? numberPad : keys.values()) {
            float depth = k == pressed ? 1 : k == releasedKey ? release : 0;
            if (depth > 0 && !secure && animScale > 0 && editor == null) {
                c.save();
                if (edition()!=null) edition().press(c,k.rect,depth);
                else {
                    float scale = 1 - .035f * depth;
                    c.scale(scale, scale, k.rect.centerX(), k.rect.centerY());
                }
                drawKey(c, k, k == pressed);
                c.restore();
            } else drawKey(c, k, k == pressed);
        }
        if (release > 0) postInvalidateOnAnimation();
        if (pressed!=null && !secure && pressed.flick!=null && !"゛".equals(pressed.code)
                && (flickPopup || alternate!=null)) {
            drawFlick(c,pressed);
            return;
        }
        if (pressed != null && !secure && accentPopup && pressed.accents != null) {
            drawAccents(c,pressed);
            return;
        }
        if (pressed != null && !secure && (alternate != null ||
                !pressed.func && pressed.label.codePointCount(0, pressed.label.length()) == 1)) {
            boolean altShown = alternate != null;
            String show = altShown ? alternate : keyboard.profile == null && pressed.code.length() == 1 && Character.isLetter(pressed.code.charAt(0)) ? pressed.code : pressed.label;
            float width = Math.max(39 * dp, Math.min(66 * dp, pressed.rect.width() + 8 * dp));
            int min=bankLeft(pressed);
            float left = Math.max(min, Math.min(min+bankWidth() - width, pressed.rect.centerX() - width / 2));
            RectF b = new RectF(left, Math.max(0, pressed.rect.top - 54 * dp), left + width, pressed.rect.top - 4 * dp);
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

    private static final int[] FLICK_X={0,-1,0,1,0}, FLICK_Y={0,0,-1,0,1};
    private void drawFlick(Canvas canvas, Key key) {
        float step=Math.min(36*dp,Math.min(getWidth(),getHeight())*.29f);
        float radius=step*.5f;
        float x=Math.max(1.55f*step,Math.min(getWidth()-1.55f*step,key.rect.centerX()));
        float y=Math.max(1.55f*step,Math.min(getHeight()-1.55f*step,key.rect.top-1.48f*step));
        textPaint.setTypeface(PreludeUi.MEDIUM);
        textPaint.setTextSize(step*.62f);
        for (int i=0;i<5;i++) {
            float cx=x+step*FLICK_X[i], cy=y+step*FLICK_Y[i];
            String kana=key.flick.substring(i,i+1);
            boolean active=alternate==null ? i==0 : alternate.equals(kana);
            paint.setColor(active ? theme.accent : theme.tonal);
            canvas.drawRoundRect(cx-radius,cy-radius,cx+radius,cy+radius,10*dp,10*dp,paint);
            textPaint.setColor(active ? theme.onAccent : theme.onTonal);
            drawSymbol(canvas,kana,cx,cy);
        }
    }

    private void drawAccents(Canvas c,Key k) {
        float bottom = Math.max(38*dp,k.rect.top-3*dp);
        float top = Math.max(1*dp,bottom-44*dp);
        int n = k.accents.length();
        paint.setColor(theme.tonal);
        c.drawRoundRect(accentStart,top,accentStart+n*accentStep,bottom,12*dp,12*dp,paint);
        textPaint.setTypeface(PreludeUi.MEDIUM);
        textPaint.setTextSize(Math.min(22*dp,accentStep*.74f));
        for (int i=0; i<n; i++) {
            float left = accentStart+(accentDirection==1 ? i : n-1-i)*accentStep;
            if (i==accentIndex) {
                paint.setColor(theme.accent);
                c.drawRoundRect(left+dp,top+dp,left+accentStep-dp,bottom-dp,11*dp,11*dp,paint);
            }
            textPaint.setColor(i==accentIndex ? theme.onAccent : theme.onTonal);
            drawSymbol(c,k.accents.substring(i,i+1),left+accentStep*.5f,(top+bottom)*.5f);
        }
    }

    private void moveLetter(float x, float y) {
        if (pressed == null) return;
        if (accentPopup && pressed.accents!=null) {
            int n = pressed.accents.length();
            // A long press without a horizontal slide must still choose the primary accent at the edge.
            int slot = Math.abs(x-downX)<8*dp ? (accentDirection==1 ? 0 : n-1)
                    : KeyboardEdit.clamp((int)((x-accentStart)/accentStep),0,n-1);
            accentIndex = accentDirection==1 ? slot : n-1-slot;
            alternate = pressed.accents.substring(accentIndex,accentIndex+1);
        } else if (pressed.flick!=null) {
            float dx=x-downX, dy=y-downY;
            int dir = Math.max(Math.abs(dx),Math.abs(dy)) < 14*dp ? 0 :
                    Math.abs(dx)>Math.abs(dy) ? dx<0 ? 1 : 3 : dy<0 ? 2 : 4;
            alternate = dir==0 ? null : pressed.flick.substring(dir,dir+1);
        }
    }

    // 以整格填满当前高度，避免静止时把末尾标点截断。编辑时始终显示标点。
    private float railHeight() {
        int slots = Math.max(1, Math.round(t9Col.height() / (40 * dp)));
        return t9Col.height() / slots;
    }

    private float editRailScroll() {
        int visible = Math.max(1, Math.round(t9Col.height() / (40 * dp)));
        return Math.max(0, editor.railSlot() + 1 - visible) * railHeight();
    }

    int editRailSlot(float y) {
        return KeyboardEdit.clamp((int) ((y - t9Col.top + editRailScroll()) / railHeight()), 0, 9);
    }

    private static final List<String> STROKE_PARTS = StrokeTable.parts();
    // The stroke board has no comma or full stop of its own, so the idle bar starts with them.
    private static final List<String> STROKE_MARKS = java.util.Arrays.asList("，","。","？","！");
    private static final List<String> STROKE_IDLE = new ArrayList<>(STROKE_MARKS);
    static { STROKE_IDLE.addAll(STROKE_PARTS); }
    private boolean strokesIdle = true;
    private List<String> railItems() {
        if (!keyboard.mode.equals("stroke")) return t9Syl;
        boolean idle = composing.isEmpty();
        if (idle != strokesIdle) { strokesIdle = idle; t9Scroll = 0; }
        return idle ? STROKE_IDLE : STROKE_PARTS;
    }

    /** 九键左侧：有数字串时列出可选拼音，否则是常用标点 */
    private void drawT9Column(Canvas c) {
        float rad = 17 * dp;
        drawPanelKey(c, t9Col, 17, true, false, 255);
        boolean punctuation = editor != null || t9Syl.isEmpty();
        if (keyboard.mode.equals("stroke")) punctuation = false;
        List<String> items = punctuation ? java.util.Arrays.asList(t9Punct) : railItems();
        float ih = railHeight();
        t9ContentH = items.size() * ih;
        t9Scroll = Math.max(0, Math.min(t9Scroll, t9ContentH - t9Col.height()));
        float scroll = editor == null ? t9Scroll : editRailScroll();
        c.save();
        c.clipRect(t9Col);
        t9Rects.clear();
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setTextSize((punctuation ? 18 : 16) * dp);
        for (int i = 0; i < items.size(); i++) {
            float y = t9Col.top + i * ih - scroll;
            RectF r = new RectF(t9Col.left, y, t9Col.right, y + ih);
            t9Rects.add(r);
            if (r.bottom < t9Col.top || r.top > t9Col.bottom) continue;
            boolean selected = editor != null && editor.railSlot() == i;
            if (i == pressedT9 || selected) {
                paint.setColor(selected ? theme.accent : theme.keyPressed);
                c.drawRoundRect(new RectF(r.left + 3 * dp, r.top + 2 * dp, r.right - 3 * dp, r.bottom - 2 * dp), rad, rad, paint);
            }
            textPaint.setColor(selected ? theme.onAccent : theme.text);
            String s = items.get(i);
            if (punctuation) drawSymbol(c, s, r.centerX(), r.centerY());
            else {
                textPaint.setTextSize(16 * dp);
                fitLabel(s, r.width() - 6 * dp);
                c.drawText(s, r.centerX() - textPaint.measureText(s) / 2, centerY(r), textPaint);
            }
        }
        c.restore();
    }

    private void drawPad(Canvas c) {
        drawPanelKey(c, padRect, 20, false, false, 255);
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
        fitLabel(title,getWidth()*.62f-42*dp);
        back.set(4 * dp, barH, 46 * dp + textPaint.measureText(title), barH + headH);
        stroke.setColor(barFg());
        stroke.setStrokeWidth(1.8f * dp);
        float cy = back.centerY();
        c.drawLine(15 * dp, cy, 29 * dp, cy, stroke);
        c.drawLine(15 * dp, cy, 21 * dp, cy - 6 * dp, stroke);
        c.drawLine(15 * dp, cy, 21 * dp, cy + 6 * dp, stroke);
        c.drawText(title, 40 * dp, centerY(back), textPaint);
    }

    private String activeLanguage() { return chinese ? mode : "english"; }

    private android.content.SharedPreferences menuPrefs() {
        return getContext().getSharedPreferences("settings",Context.MODE_PRIVATE);
    }

    private int menuCapacity() { return getHeight()-barH-51*dp<150*dp ? 6 : 9; }

    private void prepareLanguageGrid() {
        android.content.SharedPreferences prefs=menuPrefs();
        languageModes=java.util.Arrays.asList(InputChoices.modes(prefs));
        swipeEnabled=prefs.getBoolean(ModeSwipe.ENABLED,false);
        boolean quick=prefs.getBoolean(ModeSwipe.QUICK,false);
        languageCols=ModeSwipe.columns(languageModes.size(),swipeEnabled || quick);
        languageCapacity=menuCapacity();
        languagePages=(languageModes.size()+languageCapacity-1)/languageCapacity;
        if (languagePage<0) languagePage=Math.max(0,languageModes.indexOf(activeLanguage()))/languageCapacity;
        languagePage=Math.min(languagePage,languagePages-1);
        if (!(heldSwitchPointer>=0 ? quick : swipeEnabled)
                || !modeSwipe.valid(languageModes,activeLanguage(),languageCols,languageCapacity,languagePage))
            modeSwipe.cancel();
    }

    private void drawLanguages(Canvas c) {
        drawPanelHeader(c,modeBack,I18n.t("键盘语言"),40*dp);
        String manage=I18n.t("管理");
        textPaint.setTextSize(14*dp);
        textPaint.setColor(theme.accent);
        fitLabel(manage,getWidth()*.28f);
        float button=Math.max(60*dp,textPaint.measureText(manage)+28*dp);
        languageAction.set(getWidth()-button,barH,getWidth(),barH+40*dp);
        c.drawText(manage,languageAction.centerX()-textPaint.measureText(manage)/2,centerY(languageAction),textPaint);
        modeRects.clear(); languageItems.clear();
        prepareLanguageGrid();
        languageGrid.setEmpty();
        if (languageModes.isEmpty()) return;
        float left=9*dp,gap=6*dp,top=barH+43*dp;
        float available=Math.max(0,getHeight()-top-8*dp);
        int cols=languageCols, capacity=languageCapacity;
        int visiblePage=modeSwipe.page(languagePage);
        int start=visiblePage*capacity;
        languageItems.addAll(languageModes.subList(start,Math.min(start+capacity,languageModes.size())));
        int rows=languagePages==1 ? (languageItems.size()+cols-1)/cols : capacity/cols;
        if (languagePages>1) {
            float bottom=getHeight()-4*dp, rail=Math.min(38*dp,available*.28f);
            previousLanguages.set(left,bottom-rail,getWidth()*.38f,bottom);
            nextLanguages.set(getWidth()*.62f,bottom-rail,getWidth()-left,bottom);
            textPaint.setTextSize(21*dp);
            c.drawText("‹",previousLanguages.centerX()-textPaint.measureText("‹")/2,centerY(previousLanguages),textPaint);
            c.drawText("›",nextLanguages.centerX()-textPaint.measureText("›")/2,centerY(nextLanguages),textPaint);
            textPaint.setTextSize(12*dp);
            textPaint.setColor(theme.dim);
            String count=(visiblePage+1)+" / "+languagePages;
            c.drawText(count,(getWidth()-textPaint.measureText(count))/2,centerY(nextLanguages),textPaint);
            available-=rail;
        } else { previousLanguages.setEmpty(); nextLanguages.setEmpty(); }
        languageGrid.set(0,top,getWidth(),top+available);
        float w=(getWidth()-2*left-(cols-1)*gap)/cols;
        float h=Math.max(1,(available-(rows-1)*gap)/rows);
        for (int i=0;i<languageItems.size();i++) {
            String id=languageItems.get(i);
            String code=InputChoices.owner(id);
            boolean preview=id.equals(modeSwipe.preview());
            boolean selected=preview || id.equals(activeLanguage());
            float x=left+(w+gap)*(i%cols),y=top+(h+gap)*(i/cols);
            RectF rect=new RectF(x,y,x+w,y+h);
            modeRects.add(rect);
            paint.setColor(selected ? theme.tonal : theme.key);
            c.drawRoundRect(rect,14*dp,14*dp,paint);
            if (preview) {
                stroke.setColor(theme.accent);
                stroke.setStrokeWidth(2*dp);
                c.drawRoundRect(rect,14*dp,14*dp,stroke);
            }
            boolean detail=h>=42*dp;
            String name=detail ? I18n.name(code) :
                    code.toUpperCase(java.util.Locale.ROOT)+" · "+KeyboardLabels.methodName(id);
            textPaint.setTypeface(PreludeUi.MEDIUM);
            textPaint.setTextSize(Math.min(15*dp,h*.56f));
            fitLabel(name,w-9*dp);
            textPaint.setColor(selected ? theme.onTonal : theme.text);
            c.drawText(name,rect.centerX()-textPaint.measureText(name)/2,centerY(rect)-(detail ? 8*dp : 0),textPaint);
            if (detail) {
                String subtitle=KeyboardLabels.methodName(id);
                textPaint.setTextSize(11*dp);
                fitLabel(subtitle,w-10*dp);
                textPaint.setColor(!selected ? theme.dim : theme.accent);
                c.drawText(subtitle,rect.centerX()-textPaint.measureText(subtitle)/2,centerY(rect)+10*dp,textPaint);
            }
        }
        textPaint.setTypeface(Typeface.DEFAULT);
    }

    private void finishModeSwipe(float dx,float dy,boolean held) {
        modeSwipe.move(dx,dy,held);
        String target=modeSwipe.preview();
        if (target!=null) {
            android.content.SharedPreferences prefs=menuPrefs();
            if (!prefs.getBoolean(held ? ModeSwipe.QUICK : ModeSwipe.ENABLED,false)
                    || !modeSwipe.valid(java.util.Arrays.asList(InputChoices.modes(prefs)),
                            activeLanguage(),languageCols,languageCapacity,languagePage)) target=null;
        }
        modeSwipe.cancel();
        if (target!=null) {
            feedback(null);
            listener.onTool("mode:"+target);
        }
    }

    private void chooseLanguage(int index) {
        if (index<0 || index>=languageItems.size()) return;
        listener.onTool("mode:"+languageItems.get(index));
    }

    private String[] panelSymbols() {
        return SymbolPalette.page(symTab, keyboard!=null && keyboard.symbols.latinCommon());
    }

    private void drawSymbols(Canvas c) {
        float w = getWidth(), top = barH, tabH = 40 * dp;
        // 分类标签（胶囊）
        symTabRects.clear();
        textPaint.setTextSize(13.5f * dp);
        String[] tabs = I18n.current().equals("zh") ? SYM_TABS : SYM_ICONS;
        int curTab = symTab;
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
            textPaint.setTextSize(13.5f * dp);
            String title=i==0 && tabs==SYM_ICONS && keyboard!=null ? keyboard.symbols.symbolIcon(tabs[i]) : tabs[i];
            fitLabel(title,r.width()-4*dp);
            float tw = textPaint.measureText(title);
            c.drawText(title, r.centerX() - tw / 2, centerY(r), textPaint);
        }
        // 符号网格
        float gridTop = top + tabH, gridBottom = barH + pad + rowH * (keyRows() - 1);
        c.save();
        c.clipRect(0, gridTop, w, gridBottom);
        symRects.clear();
        String[] syms = panelSymbols();
        int cols = symTab == 1 ? 10 : 8;
        float viewport = Math.max(0, gridBottom - gridTop);
        int rows = (syms.length + cols - 1) / cols;
        float cw = (w - 12 * dp) / cols;
        // Show more rows where they fit. In a short/landscape keyboard the
        // scrollbar and part of the following row signal more symbols below.
        float ch = Math.max(32 * dp, viewport / Math.min(rows, viewport >= 160 * dp ? 5
                : viewport >= 128 * dp ? 4 : 3.25f));
        panelContentH = rows * ch;
        panelScroll = Math.min(panelScroll, Math.max(0, panelContentH - viewport));
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setTextSize(19 * dp);
        for (int i = 0; i < syms.length; i++) {
            float x = 6 * dp + (i % cols) * cw, y = gridTop + (i / cols) * ch - panelScroll;
            // Include key padding in the hit box, but never the header or the action row.
            symRects.add(new RectF(x, Math.max(gridTop, y), x + cw, Math.min(gridBottom, y + ch)));
            RectF r = new RectF(x + 3 * dp, y + 3 * dp, x + cw - 3 * dp, y + ch - 3 * dp);
            drawPanelKey(c, r, 12, false, i == pressedSym, 255);
            textPaint.setColor(theme.text);
            drawSymbol(c, syms[i], r.centerX(), r.centerY());
        }
        c.restore();
        drawPanelScrollBar(c, w, gridTop, viewport);
        for (Key k : symBottom) drawKey(c, k, k == pressed);
    }

    private void drawClipboard(Canvas c) {
        float top = barH, w = getWidth(), bottom = getHeight();
        float headH = 40 * dp;
        boolean q = panel == PANEL_QUICK;
        List<String> items = q ? quick : clips;
        drawPanelHeader(c, clipBack, q ? I18n.t("快速输入") : I18n.t("剪贴板"), headH);
        textPaint.setTypeface(Typeface.DEFAULT);
        textPaint.setTextSize(14 * dp);
        boolean offTip = !q && clipOff && !secure && !privacyOn;
        String act = q ? I18n.t("管理") : offTip ? I18n.t("开启") : I18n.t("清空");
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
            String s = q ? I18n.t("点右上角\u201c管理\u201d添加邮箱、手机号等常用文本")
                    : secure ? I18n.t("密码框中不显示剪贴板") : privacyOn ? I18n.t("隐私模式下不记录剪贴板")
                    : clipOff ? I18n.t("剪贴板记录未开启，点右上角\u201c开启\u201d") : I18n.t("暂无记录，复制的文字会出现在这里");
            if (q) drawQuickIcon(c, w / 2, top + headH + 55 * dp, theme.accent, 1.3f);
            else drawBrandIcon(c, "clipboard", w / 2, top + headH + 55 * dp, 30, theme.accent);
            TextPaint note=new TextPaint(textPaint);
            android.text.StaticLayout lines=android.text.StaticLayout.Builder.obtain(s,0,s.length(),note,
                    Math.max(1,(int)(w-30*dp))).setAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
                    .setMaxLines(3).setEllipsize(TextUtils.TruncateAt.END).build();
            c.save();
            c.translate(15*dp,top+headH+81*dp);
            lines.draw(c);
            c.restore();
        }
        textPaint.setTextSize(15 * dp);
        for (String s : items) {
            RectF r = new RectF(10 * dp, y + 4 * dp, w - 10 * dp, y + 52 * dp);
            clipRects.add(r);
            paint.setColor(theme.key);
            c.drawRoundRect(r, 16 * dp, 16 * dp, paint);
            textPaint.setColor(theme.text);
            CharSequence el = TextUtils.ellipsize((q ? s : KeyboardLabels.clipPreview(s)).replace('\n', ' '), new TextPaint(textPaint), r.width() - 32 * dp, TextUtils.TruncateAt.END);
            c.drawText(el.toString(), r.left + 16 * dp, centerY(r), textPaint);
            y += 56 * dp;
        }
        panelContentH = y + panelScroll - (top + headH) + 8 * dp;
        c.restore();
    }

    // ================= 触摸 =================

    /** 长按和上划始终取按下的实体按键，只有点按结算时使用概率。 */
    private Key keyAt(float x, float y) {
        if (panel == PANEL_NUMBERS) {
            int column = KeyboardEdit.clamp((int)((x - pad) * 5 / Math.max(1, getWidth() - 2 * pad)), 0, 4);
            int row = KeyboardEdit.clamp((int)((y - barH - pad) * 4 / (rowH * keyRows())), 0, 3);
            return numberPad.get(row * 5 + column);
        }
        if (split!=null && panes!=null && !panes.inKeys(x,y)) return null;
        int px = hitX(x), py=hitY(x,y);
        if (split!=null) return keys.get(split.touchAt(px,py,standard));
        return keys.get(keyboard.touchAt(px, py, standard));
    }

    private int hitX(float x) {
        boolean right=panes!=null && x>=panes.width/2f;
        if (split!=null && panes!=null) x-=panes.dx(right);
        int value=KeyboardEdit.clamp(canvasX(x),0,KeyboardLayout.WIDTH-1);
        if (split==null || panes==null) return value;
        return right ? Math.max(KeyboardLayout.WIDTH-split.arm,value) : Math.min(split.arm-1,value);
    }

    private int hitY(float x,float y) {
        if (split!=null && panes!=null) y-=panes.dy(x>=panes.width/2f);
        return KeyboardEdit.clamp(canvasY(y),0,keyboard.height()-1);
    }

    private Key tapKey(Key original) {
        if (secure || panel != PANEL_KEYS || original.func) return original;
        int x=hitX(downX),y=hitY(downX,downY);
        KeyboardLayout board=split==null ? keyboard : split.page;
        String hit = board.at(x, y);
        if (hit == null || original != keys.get(hit)) return original;
        float[] prior = listener.keyPrior();
        if (prior == null) return original;
        TouchModel offset=split==null && !trial && standard && TouchCalibration.supported(keyboard.mode)
                && KeyboardSymbols.letter(hit) && listener.learnOffset() ? calibration.current(keyboard.mode) : null;
        String id=board.correctEdge(hit,x,y,prior,offset==null ? 0 : offset.offsetX,offset==null ? 0 : offset.offsetY);
        if (offset!=null && hit.equals(id)) {
            KeyboardLayout.Box b=keyboard.cells.get(id);
            calibration.observe(keyboard.mode,(x-b.x)/(double)b.w-.5,(y-b.y)/(double)b.h-.5);
        }
        return keys.get(id);
    }

    private void drawSplitIcon(Canvas c,float x,float y,int color) {
        stroke.setColor(color);
        stroke.setStrokeWidth(1.65f*dp);
        for (int side=-1;side<=1;side+=2) {
            float cx=x+side*6.6f*dp;
            c.drawRoundRect(cx-4.3f*dp,y-7.5f*dp,cx+4.3f*dp,y+7.5f*dp,2*dp,2*dp,stroke);
            c.drawLine(cx-1.4f*dp,y+3.5f*dp,cx+1.4f*dp,y+3.5f*dp,stroke);
            for (int row=-1;row<=0;row++) {
                c.drawPoint(cx-1.4f*dp,y+row*3.5f*dp,stroke);
                c.drawPoint(cx+1.4f*dp,y+row*3.5f*dp,stroke);
            }
        }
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
        if (pasteLayout!=showingPaste()) return -1;
        if (toolMore.contains(x,y)) return TOOL_NEXT;
        if (pasteLayout && x>=pasteLeft && x<pasteRight) {
            if (paintedPaste!=pasteOffer || y<0 || y>=barH) return -1;
            return x>=pasteClose.left ? PASTE_CLOSE : PASTE_NOW;
        }
        for (int i = 0; i < toolRects.length; i++) if (toolRects[i].contains(x, y)) return secure && i != KeyboardTools.HIDE ? -1 : i;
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
    void feedback(String code) {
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
    private final CursorSwipe cursorSwipe = new CursorSwipe();

    void startDelete(int pointer,float x,float y) {
        cancelDelete();
        deleteX=x; deleteY=y;
        deleteDraft=listener.hasDraft();
        deletion.start(pointer,x,y,dp,getContext().getSharedPreferences("settings",Context.MODE_PRIVATE));
        handler.removeCallbacks(repeat);
        handler.postDelayed(repeat,400);
    }

    private String deleteAction() {
        String action=deletion.action();
        if (action!=null && !DeleteSwipe.RESTORE.equals(action) && deletion.preview()
                && deleteDraft!=listener.hasDraft()) return null;
        return deleteFrame!=null && deleteFrame.count==0 ? null : action;
    }

    private void cancelDelete() {
        deletion.cancel();
        previewStarted=false;
        previewSteps=-1;
        deleteSource=null;
        deleteFrame=null;
        deleteLine=null;
        deleteSelection.rewind();
    }

    private void updateDeletePreview() {
        if (!deletion.horizontal() || secure || privacyOn || deleteDraft!=listener.hasDraft()) return;
        String code=deletion.action();
        if (!previewStarted && code!=null) {
            previewStarted=true;
            deleteSource=listener.beginDeletePreview(deletion.restoring());
        }
        if (deleteSource==null) return;
        int steps=code==null ? 0 : deletion.restoring() ? 1 : DeleteSwipe.steps(code);
        if (previewSteps==steps) return;
        previewSteps=steps;
        deleteLine=null;
        deleteFrame=deleteSource.at(steps);
        if (deleteFrame!=null && !deleteFrame.selected && deleteFrame.count<steps)
            deletion.limit(deleteFrame.count);
    }

    void expireDeletePreview() {
        if (deletion.horizontal() && deletion.restoring()) { cancelTouch(); invalidate(); }
    }

    private boolean deleteTouch(MotionEvent e) {
        int kind=e.getActionMasked(), index=e.findPointerIndex(deletion.pointer());
        if (kind==MotionEvent.ACTION_CANCEL || kind==MotionEvent.ACTION_DOWN || index<0) {
            cancelTouch(); invalidate();
            return kind!=MotionEvent.ACTION_DOWN;
        }
        boolean overlap=kind==MotionEvent.ACTION_POINTER_DOWN;
        if (kind==MotionEvent.ACTION_POINTER_UP && index!=e.getActionIndex()) return true;
        deletion.move(e.getX(index),e.getY(index));
        // Motion events continue during a stationary long press. Only
        // leaving the repeat zone or entering a gesture cancels the timer.
        if (deletion.preview()) handler.removeCallbacks(repeat);
        if (!overlap) updateDeletePreview();
        if (overlap || kind==MotionEvent.ACTION_UP || kind==MotionEvent.ACTION_POINTER_UP) {
            // A rolling second finger can settle a tap but must never confirm a swipe.
            boolean nextKey=overlap && deletion.tap() && touchArea==2;
            String action=overlap && !nextKey ? null : deleteAction();
            if (action!=null && deleteSource!=null && !deleteSource.current()) action=null;
            if (deletion.tap() && pressed!=null && !secure && animScale>0) {
                releasedKey=pressed;
                releasedAt=android.os.SystemClock.uptimeMillis();
            }
            cancelTouch();
            if (action!=null) listener.onKey(action);
            invalidate();
            return !nextKey;
        }
        invalidate();
        return true;
    }

    private void startCursor(float x,float y) {
        cursorSwipe.cancel();
        boolean space=(touchArea==2 || touchArea==3 && gridPanel()) && pressed!=null && "SPACE".equals(pressed.code);
        boolean line=touchArea==1 && showingCandidates() && !composing.isEmpty()
                && y<composeBottom && x<candListRight && (panes==null || x<panes.pane) && !hideRect.contains(x,y)
                && !moreRect.contains(x,y) && !toolsRect.contains(x,y);
        if ((space || line) && getContext().getSharedPreferences("settings",Context.MODE_PRIVATE)
                .getBoolean(TextEditing.SWIPE,true))
            cursorSwipe.start(x,y,dp,line ? composeIndexAt(x) : -1);
    }

    private boolean moveCursor(float x,float y,boolean up) {
        boolean was=cursorSwipe.active();
        int steps=cursorSwipe.travel(x,y);
        if (!cursorSwipe.active()) {
            if (up) cursorSwipe.cancel();
            return false;
        }
        if (!was) {
            candidatePress=null;
            handler.removeCallbacks(longPress);
            handler.removeCallbacks(repeat);
            handler.removeCallbacks(showFlick);
            alternate=null;
            if (cursorSwipe.anchorIndex()>=0) listener.onComposeTap(cursorSwipe.anchorIndex());
        }
        if (steps!=0) listener.onCursorMove(steps);
        if (up) cancelTouch();
        invalidate();
        return true;
    }

    private void pressKey(float x, float y) {
        downX = lastX = x; downY = lastY = y; dragging = false; alternate = null;
        accentPopup = false;
        flickPopup = false;
        handler.removeCallbacks(showFlick);
        pressed = keyAt(x, y);
        if (pressed != null) {
            feedback(pressed.code);
            if (pressed.code.equals("DEL")) startDelete(activePointer,x,y);
            else if (pressed.flick!=null && !secure) handler.postDelayed(showFlick,145);
            else if (pressed.hold != null) handler.postDelayed(longPress, 350);
            else if (!secure && pressed.code.equals("SPACE")) handler.postDelayed(voiceHold, 350);
            else if (!secure && pressed.code.equals("LANG")) handler.postDelayed(longPress,420);
        }
    }

    private void releaseKey() {
        handler.removeCallbacks(showFlick);
        handler.removeCallbacks(repeat);
        handler.removeCallbacks(longPress);
        handler.removeCallbacks(voiceHold);
        Key k = pressed;
        accentPopup = false;
        if (k != null && alternate == null) k = tapKey(k);
        if (k != null && !secure && (panel == PANEL_KEYS || panel == PANEL_NUMBERS) && animScale > 0) {
            releasedKey = k;
            releasedAt = android.os.SystemClock.uptimeMillis();
        }
        pressed = null;
        if (k != null) {
            if (alternate != null) listener.onKey(k.code.equals("SHIFT") ? alternate : KeyboardSymbols.literal(alternate));
            else if (k.code.equals("BACK")) hidePanel();
            else if (!k.code.equals("DEL")) listener.onKey(k.code);
        }
        alternate = null;
    }

    void cancelTouch() {
        heldSwitchPointer=-1;
        modeSwipe.cancel();
        cancelDelete();
        cursorSwipe.cancel();
        handler.removeCallbacks(showFlick);
        flickPopup=false;
        expressions.cancel();
        accentPopup = false;
        activePointer = -1;
        candidatePress = null;
        pressedPaste = null;
        pressedMore = pressedT9 = pressedTool = pressedSym = -1;
        touchArea = 0;
        curStroke.clear();
        handler.removeCallbacks(repeat);
        handler.removeCallbacks(longPress);
        handler.removeCallbacks(voiceHold);
        pressed = null;
        alternate = null;
    }

    // Build the accessibility surface only for a real keyboard. Key hit
    // targets come from the painted layout, with no likelihood adjustment.
    private KeyboardAccess access;
    @Override public android.view.accessibility.AccessibilityNodeProvider getAccessibilityNodeProvider() {
        if (listener == null || editor != null || trial || previewProfile != null) return null;
        if (access == null) access = new KeyboardAccess(this, new KeyboardAccess.Surface() {
            public void describe(KeyboardAccess tree) { describeKeyboard(tree); }
        });
        return access;
    }

    @Override public boolean dispatchHoverEvent(MotionEvent event) {
        KeyboardAccess provider = (KeyboardAccess)getAccessibilityNodeProvider();
        return provider != null && provider.hover(event) || super.dispatchHoverEvent(event);
    }

    private Runnable keyAction(String code) {
        return new Runnable() {
            public void run() {
                feedback(code);
                if ("BACK".equals(code)) hidePanel();
                else listener.onKey(code);
            }
        };
    }

    private Runnable toolAction(String code) {
        return new Runnable() {
            public void run() { feedback(null); listener.onTool(code); }
        };
    }

    // Keys are already in screen-local coordinates. The candidate strip
    // and expanded list use a single logical surface spanning both banks.
    private RectF physical(RectF source) {
        if (panes == null) return source;
        RectF rect = new RectF(source);
        boolean right = rect.centerX() >= panes.pane;
        if (!rect.intersect(right ? panes.pane : 0, 0, right ? 2*panes.pane : panes.pane, barH+panes.keyHeight))
            rect.setEmpty();
        else rect.offset(panes.barOrigin(right), panes.barY(right));
        return rect;
    }

    private void describeKeyboard(KeyboardAccess tree) {
        if (keyboard == null || editor != null || previewProfile != null || trial || getWidth() == 0) return;
        if (isEmoji()) {
            expressions.describe(tree, secure || privacyOn);
            return;
        }
        if (showingCandidates()) describeCandidates(tree);
        else {
            for (int i = 0; i < toolRects.length; i++) {
                if (toolRects[i].isEmpty()) continue;
                String title = I18n.t(KeyboardTools.TITLES[i]);
                if (i == KeyboardTools.MODE) title += " · " + modeLabel();
                tree.add("tool:"+TOOLS[i], title, physical(toolRects[i]), toolAction(TOOLS[i]));
            }
            if (!toolMore.isEmpty()) tree.add("nextTools", I18n.t("更多"), physical(toolMore), new Runnable() {
                public void run() { toolStart = toolNext; layoutTools(getWidth()); invalidate(); }
            });
        }
        switch (panel) {
            case PANEL_KEYS:
                for (java.util.Map.Entry<String, Key> e : keys.entrySet()) describeKey(tree, e.getKey(), e.getValue());
                if (!t9Col.isEmpty() && !secure && !privacyOn) {
                    List<String> items = railItems();
                    boolean punctuation = items.isEmpty();
                    if (punctuation) items = java.util.Arrays.asList(t9Punct);
                    for (int i = 0; i < Math.min(items.size(), t9Rects.size()); i++) {
                        RectF r = new RectF(t9Rects.get(i));
                        if (!r.intersect(t9Col)) continue;
                        String value = items.get(i);
                        String code = punctuation ? KeyboardSymbols.literal(value) :
                                STROKE_MARKS.contains(value) ? value : "PY:"+value;
                        tree.add("rail:"+code, value, r, keyAction(code));
                    }
                }
                break;
            case PANEL_NUMBERS:
                for (int i=0; i<numberPad.size(); i++) describeKey(tree, "number"+i, numberPad.get(i));
                break;
            case PANEL_MORE: describeExpanded(tree); break;
            case PANEL_MODE:
                tree.add("languagesBack", I18n.t("返回"), modeBack, keyAction("BACK"));
                tree.add("languages", I18n.t("管理"), languageAction, toolAction("languages"));
                for (int i=0; i<Math.min(modeRects.size(),languageItems.size()); i++) {
                    String id = languageItems.get(i);
                    tree.add("mode:"+id, KeyboardLabels.methodName(id), modeRects.get(i), toolAction("mode:"+id));
                }
                if (languagePages > 1) {
                    tree.add("prevLang", I18n.t("上一页"), previousLanguages, languagePageAction(-1));
                    tree.add("nextLang", I18n.t("下一页"), nextLanguages, languagePageAction(1));
                }
                break;
            case PANEL_SYM: describeSymbols(tree); break;
            case PANEL_VOICE: voice.describe(tree, listener); break;
            case PANEL_CLIP:
            case PANEL_QUICK:
                // A clipboard row and a saved phrase can contain personal
                // information. Never put their text into the virtual tree.
                tree.add("return", I18n.t("返回"), clipBack, panel == PANEL_CLIP ? toolAction("clipboard") : keyAction("BACK"));
                break;
        }
    }

    private void describeKey(KeyboardAccess tree, String slot, Key key) {
        Runnable hold = null;
        if (!secure && key.hold != null)
            hold = keyAction(key.code.equals("SHIFT") ? key.hold : KeyboardSymbols.literal(key.hold));
        else if (!secure && key.code.equals("LANG")) hold = toolAction("mode");
        tree.add("key:"+panel+":"+slot+":"+key.code, KeyboardLabels.keyName(key.code, key.label, isCapsLock(), isShift()),
                key.rect, keyAction(key.code), hold);
    }

    private Runnable languagePageAction(int step) {
        return new Runnable() {
            public void run() { languagePage = (languagePage + step + languagePages) % languagePages; invalidate(); }
        };
    }

    private void describeCandidates(KeyboardAccess tree) {
        tree.add("hide", I18n.t("收起键盘"), physical(hideRect), toolAction("hide"));
        if (toolsOn()) tree.add("tools", I18n.t("工具栏"), physical(toolsRect), toolAction("tools"));
        if (secure || privacyOn) return;
        if (moreW() > 0) tree.add("expand", I18n.t(isMore() ? "收起候选" : "展开候选"), physical(moreRect), toolAction("expand"));
        if (holdingCands || paintedLabels == null || paintedCode == null) return;
        for (int i=0; i<Math.min(paintedLabels.size(),candRects.size()); i++) {
            RectF r = new RectF(candRects.get(i));
            if (!r.intersect(0, 0, candListRight, barH)) continue;
            KeyboardMotion.Press press = new KeyboardMotion.Press(paintedLabels, paintedHints, paintedCode, i);
            if (press.resolve(candidates, hints, composing) < 0) continue;
            String label = press.hint.isEmpty() ? press.label : press.label+" · "+press.hint;
            tree.add("word:"+press.code+"\0"+press.label+"\0"+press.hint, label, physical(r), new Runnable() {
                public void run() {
                    int at = press.resolve(candidates, hints, composing);
                    if (at >= 0 && !secure && !privacyOn && !holdingCands) listener.onCandidate(at);
                }
            });
        }
    }

    private void describeExpanded(KeyboardAccess tree) {
        tree.add("moreBack", I18n.t("返回"), physical(moreBack), toolAction("expand"));
        tree.add("moreDelete", I18n.t("删除"), physical(moreDel), keyAction("DEL"));
        if (secure || privacyOn || moreLoading || moreSel >= moreItems.size()) return;
        for (int i=0; i<Math.min(moreTabRects.size(),moreLabels.size()); i++) {
            final int index = i;
            RectF tab = new RectF(moreTabRects.get(i));
            if (!tab.intersect(0, barH, moreLeftW(), moreDel.top)) continue;
            tree.add("category:"+moreLabels.get(i), I18n.t(moreLabels.get(i)), physical(tab), new Runnable() {
                public void run() { selectMoreTab(index); }
            });
        }
        List<String> choices = moreItems.get(moreSel);
        if (laidOutMore != choices) return;
        for (int i=firstMoreAt(panelScroll); i<Math.min(choices.size(),moreCellRects.size()); i++) {
            RectF r = new RectF(moreCellRects.get(i));
            if (r.top >= panelScroll + moreViewport()) break;
            r.offset(0, barH - panelScroll);
            if (!r.intersect(moreLeftW(),barH,barWidth(),barH+moreViewport())) continue;
            tree.add("more:"+moreSel+":"+composing+"\0"+choices.get(i), choices.get(i), physical(r), toolAction("more:"+moreSel+":"+i));
        }
    }

    private void selectMoreTab(int index) {
        moreSel = index;
        panelScroll = 0;
        laidOutMore = null;
        moreCellRects.clear();
        feedback(null);
        listener.onTool("moretab:"+index);
        invalidate();
    }

    private void describeSymbols(KeyboardAccess tree) {
        for (int i=0;i<symBottom.size();i++) describeKey(tree,"symbol"+i,symBottom.get(i));
        for (int i=0;i<Math.min(SYM_TABS.length,symTabRects.size());i++) {
            final int tab = i;
            tree.add("symTab:"+tab, I18n.t(SYM_TABS[tab]), symTabRects.get(i), new Runnable() {
                public void run() { selectSymbolTab(tab); }
            });
        }
        String[] symbols = panelSymbols();
        for (int i=0; i<Math.min(symbols.length, symRects.size()); i++) {
            RectF r = new RectF(symRects.get(i));
            if (!r.intersect(0, barH+40*dp, getWidth(), symBottom.isEmpty() ? getHeight() : symBottom.get(0).rect.top)) continue;
            String value = symbols[i];
            tree.add("symbol:"+value, value, r, keyAction("zh".equals(symbolLanguage) ? KeyboardSymbols.literal(value) : value));
        }
    }

    private void selectSymbolTab(int index) {
        if (index == SYM_TABS.length-1) { listener.onTool("emoji"); return; }
        symTab = index;
        pressedSym = -1;
        symRects.clear();
        panelScroll = 0;
        invalidate();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (getContext() instanceof InputMethodService && !trial && previewProfile == null)
            extensions.attach();
    }

    @Override protected void onDetachedFromWindow() {
        extensions.detach();
        if (access != null) access.reset();
        cancelTouch();
        showToolsNow();
        resetMotion();
        super.onDetachedFromWindow();
    }

    private boolean inKeyArea(float x, float y) {
        if (panel == PANEL_NUMBERS) return y >= barH;
        if (panes!=null) return panel==PANEL_KEYS && panes.inKeys(x,y);
        if (y < barH || panel != PANEL_KEYS) return false;
        String ln = layoutName();
        if ((ln.equals("t9") || ln.equals("stroke")) && t9Col.contains(x, y)) return false;
        if (ln.equals("hand") && padRect.contains(x, y)) return false;
        return true;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        extensions.touch(e.getActionMasked());
        return handleTouch(e);
    }

    private boolean handleTouch(MotionEvent e) {
        if (editor != null) return editor.touch(e);
        int am = e.getActionMasked();
        if (heldSwitchPointer>=0) {
            if (isModes() && !secure && e.getPointerCount()==1 && e.getPointerId(0)==heldSwitchPointer
                    && (am==MotionEvent.ACTION_MOVE || am==MotionEvent.ACTION_UP)) {
                // Use screen coordinates even if the menu has moved relative to the finger.
                float dx=(e.getRawX()-switchRawX)/dp,dy=(e.getRawY()-switchRawY)/dp;
                if (am==MotionEvent.ACTION_MOVE) modeSwipe.move(dx,dy,true);
                else {
                    heldSwitchPointer=-1;
                    finishModeSwipe(dx,dy,true);
                }
            } else cancelTouch();
            invalidate();
            // Never tap the menu tile, back or manage button under the original finger.
            if (am!=MotionEvent.ACTION_DOWN) return true;
        }
        if (voice.held()) {
            String done=voice.hold(e);
            if (done!=null) listener.onTool(done);
            invalidate();
            if (am!=MotionEvent.ACTION_DOWN) return true;
        }
        if (deletion.armed() && deleteTouch(e)) return true;
        if (isEmoji()) return expressions.touch(e);
        if (am==MotionEvent.ACTION_DOWN || am==MotionEvent.ACTION_MOVE || am==MotionEvent.ACTION_POINTER_DOWN) {
            switchRawX=e.getPointerCount()==1 ? e.getRawX() : Float.NaN;
            switchRawY=e.getRawY();
        }
        if (am == MotionEvent.ACTION_POINTER_DOWN) {
            if (panel==PANEL_MODE || cursorSwipe.active()) { cancelTouch(); invalidate(); return true; }
            int pi = e.getActionIndex();
            float nx = e.getX(pi), ny = e.getY(pi);
            if (inKeyArea(nx, ny)) {
                if (touchArea == 2) releaseKey();
                touchArea = 2;
                activePointer = e.getPointerId(pi);
                pressKey(nx, ny);
                startCursor(nx,ny);
                invalidate();
            }
            return true;
        }
        if (am == MotionEvent.ACTION_POINTER_UP) {
            if (e.getPointerId(e.getActionIndex()) == activePointer && cursorSwipe.active()) {
                cancelTouch(); invalidate();
            } else if (e.getPointerId(e.getActionIndex()) == activePointer && touchArea == 2) {
                cursorSwipe.cancel();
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
            pressed = null; alternate = null; touchArea = 0; activePointer = -1;
            invalidate();
            return true;
        }
        if (idx < 0) idx = 0;
        float x = e.getX(idx), y = e.getY(idx);
        boolean bar=y<barH;
        if (panes!=null) {
            bar=am==MotionEvent.ACTION_DOWN ? panes.inBar(x,y) : touchArea==1;
            if (am==MotionEvent.ACTION_DOWN) {
                if (!bar && !panes.inKeys(x,y)) { cancelTouch(); return false; }
                touchingRightBar=x>=panes.width/2f;
            }
            if (bar || panel==PANEL_MORE) {
                x-=panes.barOrigin(touchingRightBar);
                y-=panes.barY(touchingRightBar);
            }
        }
        if ((am==MotionEvent.ACTION_MOVE || am==MotionEvent.ACTION_UP) && cursorSwipe.armed()
                && moveCursor(x,y,am==MotionEvent.ACTION_UP)) return true;
        switch (am) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = x; downY = lastY = y; dragging = false; alternate = null;
                barStart = panelStart = -1;
                touchArea = bar ? 1 : (panel == PANEL_KEYS || panel == PANEL_NUMBERS ? 2 : 3);
                if (touchArea == 1) rememberCandidate(x, y);
                else candidatePress = null;
                if (touchArea == 2 && panel == PANEL_KEYS && (layoutName().equals("t9") || layoutName().equals("stroke")) && t9Col.contains(x, y)) touchArea = 4;
                if (touchArea == 2 && panel == PANEL_KEYS && layoutName().equals("hand") && padRect.contains(x, y)) touchArea = 5;
                if (touchArea == 4) {
                    pressedT9 = -1;
                    for (int i = 0; i < t9Rects.size(); i++) if (t9Rects.get(i).contains(x, y)) pressedT9 = i;
                } else if (touchArea == 5) {
                    listener.onKey("HW_DOWN"); // 落笔：取消自动上屏计时
                    curStroke.clear();
                    curStroke.add(x); curStroke.add(y);
                } else if (touchArea == 1 && !showingCandidates()) {
                    pressedTool = toolAt(x, y);
                    pressedPaste = pressedTool==PASTE_NOW || pressedTool==PASTE_CLOSE ? pasteOffer : null;
                } else if (touchArea == 2) {
                    pressKey(x, y);
                } else if (touchArea == 3 && panel == PANEL_MODE) {
                    modeSwipe.cancel();
                    if (swipeEnabled && languageGrid.contains(x,y))
                        modeSwipe.start(languageModes,activeLanguage(),languageCols,languageCapacity,languagePage);
                } else if (touchArea == 3 && panel == PANEL_MORE) {
                    if (moreDel.contains(x,y)) {
                        feedback("DEL");
                        startDelete(activePointer,e.getX(idx),e.getY(idx));
                    }
                    pressedMore = moreLoading || x < moreLeftW() ? -1 : moreAt(x, y);
                    if (pressedMore >= 0 && moreSel == 0) moreBrowsing = true;
                } else if (touchArea == 3 && gridPanel()) {
                    pressed = symBottomAt(x, y);
                    if (pressed != null) feedback(pressed.code);
                    if (pressed != null && pressed.code.equals("DEL")) startDelete(activePointer,x,y);
                    if (pressed == null && y >= barH + 40 * dp && y < barH + pad + rowH * (keyRows()-1)) {
                        pressedSym = -1;
                        for (int i = 0; i < symRects.size(); i++) if (symRects.get(i).contains(x, y)) pressedSym = i;
                    }
                }
                if (touchArea == 3 && panel == PANEL_VOICE) voice.touch(am,x,y);
                startCursor(x,y);
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (touchArea == 3 && panel == PANEL_VOICE) { voice.touch(am,x,y); invalidate(); return true; }
                if (Math.abs(x - downX) > 8 * dp || Math.abs(y - downY) > 8 * dp) dragging = true;
                if (touchArea == 5) {
                    HandOverlay.samples(curStroke, e, idx, isFullHand() ? null : padRect, dp);
                } else if (touchArea == 4 && dragging) {
                    pressedT9 = -1;
                    t9Scroll = Math.max(0, Math.min(t9Scroll - (y - lastY), Math.max(0, t9ContentH - t9Col.height())));
                } else if (touchArea == 1 && showingCandidates() && dragging && downX < candListRight) {   // 从右侧按钮按下的不滚动候选
                    candScroll = Math.max(0,Math.min(candScroll-(x-lastX),Math.max(0,candContentWidth-candListRight+16*dp)));
                } else if (touchArea == 3 && dragging && panel == PANEL_MORE) {
                    pressedMore = -1;
                    if (downX < moreLeftW()) {
                        float view = moreDel.top - 4 * dp - barH;
                        moreLeftScroll = Math.max(0, Math.min(moreLeftScroll - (y - lastY), Math.max(0, moreLeftH - view)));
                    } else {
                        panelScroll = Math.max(0, Math.min(panelScroll - (y - lastY), Math.max(0, panelContentH - moreViewport())));
                    }
                } else if (touchArea == 3 && panel == PANEL_MODE) {
                    modeSwipe.move((x-downX)/dp,(y-downY)/dp);
                } else if (touchArea == 3 && dragging && pressed == null) {
                    pressedSym = -1;
                    float view = gridPanel() ? pad + rowH * (keyRows() - 1) - 40 * dp : getHeight() - barH - 40 * dp;
                    panelScroll = Math.max(0, Math.min(panelScroll - (y - lastY), Math.max(0, panelContentH - view)));
                } else if (touchArea == 2 && pressed != null && (accentPopup || pressed.flick != null)) {
                    moveLetter(x,y);
                } else if (touchArea == 2 && pressed != null && pressed.up != null && downY - y > 24 * dp) {
                    // 上划：显示并输入符号
                    alternate = pressed.up;
                    handler.removeCallbacks(longPress);
                } else if (!cursorSwipe.armed() && touchArea == 2 && pressed != null && !pressed.code.equals("DEL") && alternate == null && pressed.alt == null && !pressed.symbolSlot) {
                    Key k = keyAt(x, y);
                    if (k != pressed) pressed = k;
                }
                lastX = x; lastY = y;
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
                if (touchArea == 2) moveLetter(x,y);
                handler.removeCallbacks(repeat);
                handler.removeCallbacks(longPress);
                if (touchArea == 5) {
                    if (!curStroke.isEmpty()) {
                        HandOverlay.samples(curStroke, e, idx, isFullHand() ? null : padRect, dp);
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
                        if (railItems().isEmpty()) listener.onKey(KeyboardSymbols.literal(t9Punct[pressedT9]));
                        else if (pressedT9 < railItems().size()) {
                            String item = railItems().get(pressedT9);
                            listener.onKey(STROKE_MARKS.contains(item) ? item : "PY:" + item);
                        }
                    }
                    pressedT9 = -1;
                } else if (touchArea == 3 && panel == PANEL_MORE) {
                    if (!dragging) {
                        if (moreBack.contains(x, y) && moreBack.contains(downX, downY)) { feedback(null); listener.onTool("expand"); }
                        else if (!moreLoading && x < moreLeftW()) {
                            for (int i = 0; i < moreTabRects.size(); i++) if (moreTabRects.get(i).contains(x, y) && y < moreDel.top) {
                                selectMoreTab(i); break;
                            }
                        } else if (pressedMore >= 0 && pressedMore == moreAt(x, y)) {
                            feedback(null);
                            listener.onTool("more:" + moreSel + ":" + pressedMore);
                        }
                    }
                    pressedMore = -1;
                } else if (touchArea == 3 && panel == PANEL_MODE) {
                    if (dragging || Math.abs(x-downX)>8*dp || Math.abs(y-downY)>8*dp)
                        finishModeSwipe((x-downX)/dp,(y-downY)/dp,false);
                    else if (languageAction.contains(x,y)) listener.onTool("languages");
                    else if (languagePages>1
                            && (previousLanguages.contains(x,y) || nextLanguages.contains(x,y))) {
                        feedback(null);
                        int delta=previousLanguages.contains(x,y) ? -1 : 1;
                        languagePage=(languagePage+delta+languagePages)%languagePages;
                        invalidate();
                    }
                    else if (modeBack.contains(x, y)) {
                        hidePanel();
                    }
                    else for (int i = 0; i < modeRects.size(); i++) if (modeRects.get(i).contains(x, y)) {
                        feedback(null);
                        chooseLanguage(i);
                        break;
                    }
                } else if (touchArea == 1) {
                    if (pressedPaste!=null) {
                        if (!dragging && showingPaste() && pressedPaste==pasteOffer && pressedTool==toolAt(x,y)) {
                            feedback(null);
                            listener.onTool(pressedTool==PASTE_CLOSE ? "paste_dismiss" : "paste_now");
                        }
                    } else if (showingCandidates() && hideRect.contains(downX, downY)) {
                        if (hideRect.contains(x, y)) { feedback(null); listener.onTool("hide"); }
                    } else if (showingCandidates() && moreW() > 0 && moreRect.contains(downX, downY)) {
                        if (moreRect.contains(x, y)) { feedback(null); listener.onTool("expand"); }
                    } else if (showingCandidates() && toolsOn() && toolsRect.contains(downX, downY)) {
                        if (toolsRect.contains(x, y)) { feedback(null); listener.onTool("tools"); }
                    } else if (showingCandidates() && !dragging && !composing.isEmpty() && y < composeBottom && x < candListRight
                            && (panes==null || x<panes.pane)) {
                        listener.onComposeTap(composeIndexAt(x));
                    } else if (showingCandidates()) {
                        if (!dragging && !holdingCands && candidatePress != null && pressedBounds.contains(x, y)) {
                            int hit = candidatePress.resolve(candidates, hints, composing);
                            if (hit >= 0) listener.onCandidate(hit);
                        }
                    } else {
                        int t = toolAt(x, y);
                        if (t==TOOL_NEXT && t==pressedTool && !dragging) {
                            feedback(null);
                            toolStart=toolNext;
                            layoutTools(getWidth());
                            invalidate();
                        } else if (t >= 0 && t < TOOLS.length && t == pressedTool && !dragging) {
                            feedback(null);
                            if (toolPreview!=null) toolPreview.pick(t);
                            else listener.onTool(TOOLS[t]);
                        }
                    }
                } else if (touchArea == 3 && panel == PANEL_VOICE) {
                    String done=voice.hit(x,y);
                    voice.touch(am,x,y);
                    if (done!=null) {
                        feedback(done.startsWith("key:") ? done.substring(4) : null);
                        if (done.startsWith("key:")) listener.onKey(done.substring(4));
                        else listener.onTool(done);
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
                            selectSymbolTab(i);
                            break;
                        }
                        String[] items = panelSymbols();
                        if (pressedSym >= 0 && pressedSym < items.length && pressedSym < symRects.size() && symRects.get(pressedSym).contains(x, y) && y > barH + 40 * dp) {
                            feedback(null);
                            // Only Chinese treats a bare apostrophe as a pinyin
                            // separator. Keep it inside English contractions.
                            String value=items[pressedSym];
                            listener.onKey("zh".equals(symbolLanguage) ? KeyboardSymbols.literal(value) : value);
                        }
                    }
                } else if (touchArea == 2 && pressed != null) {
                    releaseKey();
                }
                modeSwipe.cancel();
                activePointer = -1;
                candidatePress = null;
                pressed = null;
                pressedTool = -1;
                pressedPaste = null;
                pressedSym = -1;
                alternate = null;
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                cancelTouch();
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }
}
