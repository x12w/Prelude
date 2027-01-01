package com.shurufa.ime;

import android.app.Dialog;
import android.widget.Switch;
import android.graphics.Rect;
import android.graphics.drawable.StateListDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.Canvas;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** 设置、弹窗与键盘共享色阶。只在配色变化时重新计算。 */
public final class PreludeUi {
    static final String[] COLORS = EditionLooks.NAMES;
    private static final int[] DAY = EditionLooks.DAY;
    private static final int[] NIGHT = EditionLooks.NIGHT;
    static final String[] THEME_MODES = {"系统", "浅色", "深色"};
    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    final Context ctx;
    InputSetup inputDraft;
    final String language;
    final float dp;
    final boolean dark;
    final int palette;
    final int bg, card, text, dim, accent, onAccent, tonal, onTonal, field, surface, danger;
    final int keyboard, key, keyFunc, keyPressed, accentPressed;

    static int paletteOf(Context c) {
        int id = c.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("palette", 0);
        return id >= 0 && id < COLORS.length ? id : 0;
    }

    /** 设置"显示模式"：0 跟随系统 1 浅色 2 深色 */
    static int themeMode(Context c) {
        int m = c.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("theme_mode", 0);
        return m >= 0 && m <= 2 ? m : 0;
    }

    static boolean isDark(Context c) {
        int m = themeMode(c);
        if (m != 0) return m == 2;
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    public PreludeUi(Context c) { this(c, paletteOf(c)); }

    /** 指定配色（外观方案预览用） */
    public PreludeUi(Context c, int pal) { this(c, pal, null); }

    // An imported palette belongs to the keyboard, never to settings or dialogs.
    PreludeUi(Context c, int pal, KeyboardExtension style) { this(c, pal, style, 0); }

    /** 键盘用：风格预设自带颜色，面板、气泡和图标跟随它。设置页仍用用户选的配色。 */
    PreludeUi(Context c, int pal, KeyboardExtension style, int look) {
        I18n.load(c);
        language=I18n.current();
        ctx = c;
        dp = c.getResources().getDisplayMetrics().density;
        dark = isDark(c);
        palette = pal >= 0 && pal < COLORS.length ? pal : 0;
        if (style != null) {
            KeyboardExtension.Colors colors = dark ? style.dark : style.light;
            keyboard = bg = colors.background;
            key = card = surface = colors.key;
            keyFunc = field = tonal = colors.modifier;
            text = onTonal = colors.ink;
            dim = blend(text, keyboard, .19f);
            accent = colors.accent;
            onAccent = colors.onAccent;
            danger = dark ? 0xFFFFB4AC : 0xFFB52C27;
            keyPressed = blend(key, accent, .18f);
            accentPressed = blend(accent, onAccent, .12f);
            return;
        }
        if (Skin.fixed(look)) {
            int[] colors = PresetMaterial.palette(look, dark);
            keyboard = bg = colors[EditionLooks.DECK];
            // 面板的文字同时落在键盘底和卡片上，深底浅键的样式以键盘底为准。
            text = onTonal = colors[EditionLooks.DECK_INK];
            dim = PresetMaterial.barMuted(look, dark);
            boolean split = colors[EditionLooks.DECK_INK] != colors[EditionLooks.INK];
            key = card = surface = split ? blend(keyboard, text, .10f) : colors[EditionLooks.KEY];
            keyFunc = field = tonal = split ? blend(keyboard, text, .17f) : colors[EditionLooks.MOD];
            accent = PresetMaterial.accent(look, dark);
            onAccent = colors[EditionLooks.ON];
            danger = dark ? 0xFFFFB4AC : 0xFFB52C27;
            keyPressed = blend(key, accent, .18f);
            accentPressed = blend(accent, onAccent, .12f);
            return;
        }
        accent = swatch(palette);
        onAccent = dark ? blend(Color.BLACK, DAY[palette], .46f) : Color.WHITE;
        tonal = dark ? blend(0xFF0E141B, DAY[palette], .61f) : blend(Color.WHITE, NIGHT[palette], .46f);
        onTonal = dark ? blend(Color.WHITE, accent, .40f) : blend(0xFF101820, accent, .53f);
        text = dark ? 0xFFE7EBF2 : 0xFF18202B;
        dim = dark ? 0xFFB8C2D0 : 0xFF515E6E;
        danger = dark ? 0xFFFFB4AC : 0xFFB52C27;
        bg = dark ? blend(0xFF0F1114, accent, .022f) : blend(Color.WHITE, accent, .028f);
        card = dark ? blend(0xFF191C20, accent, .05f) : blend(0xFFF4F5F8, accent, .037f);
        surface = dark ? blend(0xFF17191D, accent, .07f) : Color.WHITE;
        field = dark ? blend(0xFF191C20, accent, .12f) : blend(0xFFF1F3F6, accent, .065f);
        keyboard = dark ? bg : blend(0xFFEFF1F5, accent, .048f);
        key = dark ? blend(0xFF282C32, accent, .043f) : Color.WHITE;
        keyFunc = dark ? blend(key, accent, .12f) : blend(keyboard, accent, .103f);
        keyPressed = blend(key, accent, dark ? .40f : .30f);
        accentPressed = blend(accent, onAccent, .19f);
    }

    int swatch(int index) { return (dark ? NIGHT : DAY)[index]; }

    static int blend(int a, int b, float t) {
        return Color.rgb(Math.round(Color.red(a) * (1 - t) + Color.red(b) * t),
                Math.round(Color.green(a) * (1 - t) + Color.green(b) * t),
                Math.round(Color.blue(a) * (1 - t) + Color.blue(b) * t));
    }

    int px(float v) { return Math.round(v * dp); }

    /** 新页面量好高度后、第一帧绘制前恢复，不把旧页面的位置套用到新标签上。 */
    static void restoreScroll(final ScrollView scroll, final int y) {
        if (y <= 0) { scroll.scrollTo(0, 0); return; }
        final View page = scroll.getChildAt(0);
        scroll.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            public boolean onPreDraw() {
                scroll.getViewTreeObserver().removeOnPreDrawListener(this);
                if (scroll.getChildAt(0) == page) scroll.scrollTo(0, y);
                return true;
            }
        });
    }

    GradientDrawable corners(int color, float topDp, float bottomDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        float t = topDp * dp, b = bottomDp * dp;
        g.setCornerRadii(new float[]{t,t, t,t, b,b, b,b});
        return g;
    }

    GradientDrawable round(int color, float radiusDp) { return corners(color, radiusDp, radiusDp); }

    RippleDrawable ripple(Drawable content) {
        return new RippleDrawable(ColorStateList.valueOf((accent & 0xffffff) | 0x24000000),
                content, content == null ? round(Color.WHITE, 16) : null);
    }

    Drawable glyph(int res, int color, int size) {
        Drawable d = ctx.getDrawable(res).mutate();
        d.setTint(color);
        d.setBounds(0, 0, px(size), px(size));
        return d;
    }

    ImageView icon(int res, int color, int size) {
        ImageView view = new ImageView(ctx);
        view.setImageDrawable(glyph(res, color, size));
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setLayoutParams(new LinearLayout.LayoutParams(px(size), px(size)));
        return view;
    }

    TextView label(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        if (bold) t.setTypeface(MEDIUM);
        return t;
    }

    /** Keep short controls on one line without shrinking paragraphs or user text. */
    String gesture(int index) {
        String label=I18n.t(KeyboardSymbols.BATCH[index]);
        if (index==KeyboardSymbols.UP && label.length()>4) return I18n.t("滑↑");
        if (index==KeyboardSymbols.HOLD && label.length()>6) return I18n.t("按住");
        if (index==KeyboardSymbols.BOTH && label.length()>6) return I18n.t("同时");
        return label;
    }

    void fit(TextView label, int min, int max) {
        fitLines(label,min,max,1);
    }

    void fitLines(TextView label, int min, int max, int lines) {
        label.setMaxLines(lines);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        label.setAutoSizeTextTypeUniformWithConfiguration(min,max,1,android.util.TypedValue.COMPLEX_UNIT_SP);
    }

    TextView pillButton(String s, int style, View.OnClickListener l) {
        TextView b = label(s, 15, style == 1 ? onAccent : style == 2 ? accent : dim, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(px(16), px(10), px(16), px(10));
        b.setMinHeight(px(48));
        b.setMinWidth(px(60));
        b.setBackground(ripple(round(style == 1 ? accent : style == 2 ? tonal : Color.TRANSPARENT, 100)));
        b.setOnClickListener(l);
        return b;
    }

    EditText field(String hint, String value) {
        EditText e = new EditText(ctx);
        e.setHint(hint);
        e.setText(value);
        e.setTextColor(text);
        e.setHintTextColor(dim);
        e.setHighlightColor((accent & 0xffffff) | 0x4D000000);
        e.setTextSize(16);
        e.setBackground(round(field, 16));
        e.setMinHeight(px(50));
        e.setPadding(px(16), px(10), px(16), px(10));
        return e;
    }

    EditText passwordField(String hint) {
        EditText e = field(hint, "");
        // setSingleLine 会替换 TransformationMethod，须先设置单行再启用密码遮挡。
        e.setSingleLine(true);
        e.setSaveEnabled(false);
        e.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return e;
    }

    // 固定滑块占位宽度，避免系统根据圆点的大小改变开关轨道。
    private ShapeDrawable switchThumb(int color, final int radius) {
        ShapeDrawable thumb = new ShapeDrawable() {
            @Override public void draw(Canvas c) {
                Rect bounds = getBounds();
                float offset = (radius == 10 ? -2 : 2) * dp;
                c.drawCircle(bounds.exactCenterX() + offset, bounds.exactCenterY(), px(radius), getPaint());
            }
        };
        thumb.setIntrinsicWidth(px(25));
        thumb.setIntrinsicHeight(px(30));
        thumb.getPaint().setColor(color);
        return thumb;
    }

    Switch makeSwitch() {
        Switch control = new Switch(ctx);
        int[] checked = {android.R.attr.state_checked};
        GradientDrawable off = round(field, 20);
        off.setStroke(px(1.6f), dim);
        off.setSize(px(50), px(30));
        GradientDrawable on = round(accent, 20);
        on.setSize(px(50), px(30));
        StateListDrawable track = new StateListDrawable();
        track.addState(checked, on);
        track.addState(new int[0], off);
        StateListDrawable thumb = new StateListDrawable();
        thumb.addState(checked, switchThumb(onAccent, 10));
        thumb.addState(new int[0], switchThumb(dim, 8));
        control.setShowText(false);
        control.setSwitchMinWidth(px(50));
        control.setThumbDrawable(thumb);
        control.setTrackDrawable(track);
        control.setSplitTrack(false);
        control.setBackground(null);
        control.setMinHeight(px(32));
        return control;
    }

    static final class Btn {
        final String text;
        final int style;
        final Runnable action;
        final boolean dismiss;
        Btn(String t, int s, Runnable a) { this(t,s,a,true); }
        Btn(String t, int s, Runnable a, boolean dismiss) {
            text=t; style=s; action=a; this.dismiss=dismiss;
        }
    }

    private final java.util.ArrayList<Dialog> sensitive = new java.util.ArrayList<>();
    void dismissSensitive() {
        for (Dialog d : new java.util.ArrayList<>(sensitive)) d.dismiss();
        sensitive.clear();
    }

    /** 手势仅从顶部开始。使用屏幕坐标，避免随面板移动的局部坐标造成跳动。 */
    private View dragHandle(final Dialog dialog, final View sheet) {
        FrameLayout target = new FrameLayout(ctx);
        View grip = new View(ctx);
        grip.setBackground(round(blend(surface, dim, .58f), 4));
        target.addView(grip, new FrameLayout.LayoutParams(px(36), px(4), Gravity.CENTER));
        target.setContentDescription(I18n.t("向下拖动或点按关闭"));
        target.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { dialog.cancel(); }
        });
        final int slop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        target.setOnTouchListener(new View.OnTouchListener() {
            private float startY, offset;
            private boolean moved;
            private VelocityTracker velocity;

            private void track(MotionEvent event) {
                MotionEvent raw = MotionEvent.obtain(event);
                raw.offsetLocation(0, event.getRawY() - event.getY());
                velocity.addMovement(raw);
                raw.recycle();
            }

            public boolean onTouch(View v, MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    sheet.animate().cancel();
                    if (velocity != null) velocity.recycle();
                    velocity = VelocityTracker.obtain();
                    track(event);
                    startY = event.getRawY();
                    offset = sheet.getTranslationY();
                    moved = false;
                    return true;
                }
                if (velocity == null) return true;
                float dy = event.getRawY() - startY;
                if (Math.abs(dy) > slop) moved = true;
                track(event);
                if (action == MotionEvent.ACTION_MOVE) {
                    if (moved) sheet.setTranslationY(Math.max(0, offset + dy));
                    return true;
                }
                if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL
                        && action != MotionEvent.ACTION_POINTER_DOWN) return true;
                velocity.computeCurrentVelocity(1000);
                float speed = velocity.getYVelocity();
                velocity.recycle();
                velocity = null;
                if (!moved && action == MotionEvent.ACTION_UP) { v.performClick(); return true; }
                float distance = Math.max(0, offset + dy);
                float threshold = Math.min(px(112), Math.max(px(48), sheet.getHeight() * .25f));
                if (action == MotionEvent.ACTION_UP && (distance >= threshold || (dy > px(14) && speed > px(850)))) {
                    sheet.animate().translationY(sheet.getHeight()).setDuration(150).withEndAction(new Runnable() {
                        public void run() { if (dialog.isShowing()) dialog.cancel(); }
                    }).start();
                } else sheet.animate().translationY(0).setDuration(160).start();
                return true;
            }
        });
        return target;
    }

    /** 内容可滚动，底部操作在横屏或键盘弹出时仍可触达。 */
    Dialog dialog(String title, String message, View body, Btn... buttons) {
        final Dialog d = new Dialog(ctx);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(corners(surface, 30, 0));
        box.setPadding(px(22), 0, px(22), px(18));
        box.addView(dragHandle(d, box), new LinearLayout.LayoutParams(-1, px(48)));
        LinearLayout inner = new LinearLayout(ctx);
        inner.setOrientation(LinearLayout.VERTICAL);
        TextView t = label(title, 22, text, true);
        t.setPadding(px(2), 0, 0, px(16));
        inner.addView(t);
        if (message != null) {
            TextView m = label(message, 15, dim, false);
            m.setLineSpacing(0, 1.22f);
            m.setPadding(px(2), 0, 0, px(8));
            inner.addView(m);
        }
        if (body != null) inner.addView(body);
        ScrollView scroll = new ScrollView(ctx);
        scroll.addView(inner);
        box.addView(scroll, new LinearLayout.LayoutParams(-1, -2, 1));
        if (buttons.length > 0) {
            LinearLayout row = new LinearLayout(ctx);
            row.setPadding(0, px(14), 0, 0);
            row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            int available = Math.min(ctx.getResources().getDisplayMetrics().widthPixels, px(560)) - px(44);
            TextView sample = label("", 15, text, true);
            int needed = 0;
            for (Btn b : buttons)
                needed += px(6) + Math.max(px(60), px(32) + Math.round(sample.getPaint().measureText(b.text)));
            boolean stack = needed > available && buttons.length > 1 &&
                    ctx.getResources().getConfiguration().screenHeightDp >= 490;
            if (stack) row.setOrientation(LinearLayout.VERTICAL);
            boolean split = !stack && (buttons.length>2 || needed>available);
            for (final Btn b : buttons) {
                TextView v = pillButton(b.text, b.style, new View.OnClickListener() {
                    public void onClick(View x) { if (b.dismiss) d.dismiss(); if (b.action != null) b.action.run(); }
                });
                if (split) {
                    v.setPadding(px(5), px(8), px(5), px(8));
                    v.setTextSize(13);
                }
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(stack ? -1 : split ? 0 : -2, -2, split ? 1 : 0);
                if (stack) lp.topMargin=px(4);
                else lp.leftMargin=px(6);
                row.addView(v, lp);
            }
            box.addView(row);
        }
        d.setContentView(box);
        d.setCanceledOnTouchOutside(true);
        Window w = d.getWindow();
        if (w != null) {
            if (ctx instanceof android.app.Activity && (((android.app.Activity) ctx).getWindow().getAttributes().flags
                    & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
                w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                sensitive.add(d);
                d.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
                    public void onDismiss(android.content.DialogInterface dialog) { sensitive.remove(d); }
                });
            }
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(Math.min(ctx.getResources().getDisplayMetrics().widthPixels, px(560)), ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            w.setDimAmount(dark ? .56f : .32f);
        }
        return d;
    }

    interface OnPick { void pick(int index); }

    Dialog choice(String title, String[] items, int selected, final OnPick l) {
        return choice(title,items,null,selected,l);
    }

    Dialog choice(String title,String[] items,String[] hints,int selected,final OnPick l) {
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        final Dialog[] holder = new Dialog[1];
        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            boolean active = i == selected;
            LinearLayout r = new LinearLayout(ctx);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setMinimumHeight(px(56));
            r.setPadding(px(18), px(12), px(18), px(12));
            r.setSelected(active);
            r.setBackground(ripple(corners(active ? tonal : card, i == 0 ? 22 : 5, i == items.length - 1 ? 22 : 5)));
            if (items == COLORS) {
                View dot = new View(ctx);
                dot.setBackground(round(swatch(i), 16));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px(24), px(24));
                lp.rightMargin = px(14);
                r.addView(dot, lp);
            }
            TextView name=label(I18n.t(items[i]),16,active ? onTonal : text,active);
            if (hints==null) r.addView(name,new LinearLayout.LayoutParams(0,-2,1));
            else {
                LinearLayout copy=new LinearLayout(ctx);
                copy.setOrientation(LinearLayout.VERTICAL);
                copy.setPadding(0,0,px(8),0);
                copy.addView(name);
                TextView hint=label(I18n.t(hints[i]),13,active ? onTonal : dim,false);
                hint.setPadding(0,px(4),0,0);
                copy.addView(hint);
                r.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
            }
            if (active) r.addView(icon(R.drawable.ic_ok, accent, 22));
            r.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { holder[0].dismiss(); l.pick(idx); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = px(3);
            list.addView(r, lp);
        }
        holder[0] = dialog(title, null, list, new Btn(I18n.t("取消"), 0, null));
        return holder[0];
    }

    Dialog textDialog(String title, String body) {
        TextView t = label(body, 14, dim, false);
        t.setLineSpacing(0, 1.25f);
        return dialog(title, null, t, new Btn(I18n.t("好"), 1, null));
    }

    static String ellipsize(String s, int max) {
        s = s.replace('\n', ' ');
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
