package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableWrapper;
import android.inputmethodservice.InputMethodService;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/**
 * 键盘窗口布局（全屏手写 + 悬浮键盘）。
 *  - 普通：根布局 = 可调尺寸的停靠键盘。
 *  - 全屏手写：根布局 = 透明书写层（HandOverlay）+ 键盘。书写层高度 = 窗口可见区域 − 键盘高；应用只让出键盘高度。
 *  - 悬浮键盘：根布局里放一层与可见区域等高的透明层，键盘装在可拖动的小窗（拖动条 + 可选预览 + 键盘）里；
 *    应用不让出任何高度（contentTopInsets = 窗口底），只有小窗区域接收触摸，其余触摸穿透给应用。
 */
final class FullHand {
    interface Host { void dockFloating(); }

    private final InputMethodService ims;
    private final KeyboardView kb;
    private final LinearLayout root;
    private final FrameLayout window;
    private final FrameLayout inline;
    private final KeyboardDock dock;
    private final HandOverlay overlay;
    private final FrameLayout floatLayer;
    private final FrameLayout floatBox;
    private final Handle handle, secondHandle;
    private final FloatingPreview preview;
    private KeyboardSplit.Windows halves;
    private FloatingSize.Drag resizing;
    private Handle gesture;
    private boolean paired;
    private Host host;

    FullHand(InputMethodService ims, KeyboardView kb) {
        this.ims = ims;
        this.kb = kb;
        root = new LinearLayout(ims);
        root.setOrientation(LinearLayout.VERTICAL);
        // Attach the platform view above the existing header. The keyboard keeps
        // its direct parent, so touch, resizing and language-key anchoring stay intact.
        inline = new FrameLayout(ims);
        inline.setVisibility(View.GONE);
        inline.setClickable(true);
        window = new FrameLayout(ims) {
            private final android.graphics.Rect bounds = new android.graphics.Rect();
            private DockBackground background;
            @Override protected void onAttachedToWindow() {
                super.onAttachedToWindow();
                View decor = getRootView();
                background = new DockBackground(decor.getBackground());
                decor.setBackground(background);
            }
            @Override protected void onDetachedFromWindow() {
                View decor = getRootView();
                if (background != null && decor.getBackground() == background)
                    decor.setBackground(background.getDrawable());
                background = null;
                super.onDetachedFromWindow();
            }
            @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
                super.onLayout(changed,l,t,r,b);
                if (background != null) background.invalidateSelf();
                if (inline.getVisibility()==GONE || kb.getWidth()==0) return;
                kb.headerBounds(bounds);
                offsetDescendantRectToMyCoords(kb,bounds);
                inline.measure(MeasureSpec.makeMeasureSpec(bounds.width(),MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(bounds.height(),MeasureSpec.EXACTLY));
                inline.layout(bounds.left,bounds.top,bounds.right,bounds.bottom);
            }
        };
        window.addView(root,new FrameLayout.LayoutParams(-1,-2));
        window.addView(inline,new FrameLayout.LayoutParams(-1,Math.round(KeyboardSize.BAR*density())));
        overlay = new HandOverlay(ims, kb);
        overlay.setVisibility(View.GONE);
        root.addView(overlay, new LinearLayout.LayoutParams(-1, 0));
        floatLayer = new FrameLayout(ims);
        floatLayer.setVisibility(View.GONE);
        root.addView(floatLayer, new LinearLayout.LayoutParams(-1, 0));
        dock = new KeyboardDock(ims, kb, kb.sizePreference());
        root.addView(dock, new LinearLayout.LayoutParams(-1, -2));
        floatBox = new FrameLayout(ims);
        handle = new Handle(ims);
        secondHandle = new Handle(ims);
        secondHandle.setVisibility(View.GONE);
        floatBox.addView(handle, new FrameLayout.LayoutParams(-1, Math.round(26*density())));
        floatBox.addView(secondHandle, new FrameLayout.LayoutParams(-1, 0));
        preview = new FloatingPreview(ims);
        dock.attachPreview(preview);
        floatLayer.addView(floatBox, new FrameLayout.LayoutParams(-2, -2));
        kb.setInkListener(new Runnable() { public void run() { overlay.invalidate(); } });
        // 窗口延伸到导航栏下面时（部分系统/手势设置），底部让出导航栏高度
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets in) {
                navInset = in.getSystemWindowInsetBottom();
                update(lastSecure);
                return in;
            }
        });
        // 尺寸以窗口实际可见区域为准（不含状态栏和导航栏），布局变化后重新计算
        root.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            public void onGlobalLayout() { update(lastSecure); }
        });
    }

    void setHost(Host h) { host = h; }

    // 部分系统在输入区和导航栏之间留有透明像素。只在窗口背景层补色，
    // 不加高度或触摸区域，也不遮挡导航按钮、悬浮键盘外部和手写区。
    private final class DockBackground extends DrawableWrapper {
        private final int[] location = new int[2];
        private final Paint paint = new Paint();

        DockBackground(Drawable original) { super(original); }

        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }

        @Override public void draw(Canvas canvas) {
            super.draw(canvas);
            if (floating || !dock.isShown() || dock.getHeight() == 0) return;
            dock.getLocationInWindow(location);
            // 与不透明的停靠区重叠一个物理像素，避免分数坐标取整后露底。
            int top = location[1] + dock.getHeight() - 1;
            android.graphics.Rect bounds = getBounds();
            paint.setColor(kb.keyboardColor());
            canvas.drawRect(bounds.left, top, bounds.right, bounds.bottom, paint);
        }
    }

    private LinearLayout setup;

    void configured(boolean ready) {
        root.setVisibility(ready ? View.VISIBLE : View.GONE);
        if (!ready) {
            showPreview(null,-1,-1);
            clearInline();
            if (setup==null) {
                PreludeUi ui=new PreludeUi(ims);
                setup=new LinearLayout(ims);
                setup.setOrientation(LinearLayout.VERTICAL);
                setup.setBackgroundColor(ui.keyboard);
                setup.setPadding(ui.px(16),ui.px(12),ui.px(16),ui.px(12)+navInset);
                setup.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                    public android.view.WindowInsets onApplyWindowInsets(View v,android.view.WindowInsets in) {
                        v.setPadding(ui.px(16),ui.px(12),ui.px(16),ui.px(12)+in.getSystemWindowInsetBottom());
                        return in;
                    }
                });
                setup.addView(ui.pillButton(I18n.t("完成输入设置"),1,new View.OnClickListener() {
                    public void onClick(View v) {
                        android.content.Intent launch=new android.content.Intent(ims,SettingsActivity.class);
                        launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK|android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP);
                        ims.startActivity(launch);
                    }
                }));
                setup.addView(ui.pillButton(I18n.t("选择其他输入法"),0,new View.OnClickListener() {
                    public void onClick(View v) {
                        android.view.inputmethod.InputMethodManager service=
                                ims.getSystemService(android.view.inputmethod.InputMethodManager.class);
                        if (service!=null) service.showInputMethodPicker();
                    }
                }));
                window.addView(setup,new FrameLayout.LayoutParams(-1,-2));
            }
        }
        if (setup!=null) setup.setVisibility(ready ? View.GONE : View.VISIBLE);
    }

    private int navInset = 0;
    private boolean lastSecure = false;
    private boolean floating = false;
    private final android.graphics.Rect visible = new android.graphics.Rect();

    View root() { return window; }
    FrameLayout inlineBar() { return inline; }
    void clearInline() {
        if (inline.getVisibility()!=View.GONE) {
            inline.setVisibility(View.GONE);
            inline.removeAllViews();
        }
    }
    boolean isFloating() { return floating; }

    void showPreview(android.view.inputmethod.InputConnection editor,int start,int end) {
        boolean was=preview.enabled();
        preview.bind(floating || landscape() && !kb.isFullHand() ? editor : null,start,end);
        if (was!=preview.enabled()) update(lastSecure);
    }

    void previewEdit() { preview.changed(); }
    void previewSelection(int start,int end) { preview.selected(start,end); }
    void previewTheme() { handle.invalidate(); secondHandle.invalidate(); preview.reloadTheme(); }

    private float density() { return ims.getResources().getDisplayMetrics().density; }
    private boolean landscape() {
        return ims.getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
    }
    private SharedPreferences prefs() { return ims.getSharedPreferences("settings", Context.MODE_PRIVATE); }

    void refreshSize() {
        kb.reloadLayout();
        update(lastSecure);
    }

    /** 悬浮键盘开关（由输入法按设置和屏幕方向决定） */
    void setFloating(boolean on) {
        if (on == floating) {
            applyAlpha(); update(lastSecure); return;
        }
        floating = on;
        cancelGesture();
        preview.bind(null,-1,-1);
        if (!on) {
            floatBox.removeView(preview);
            dock.attachPreview(preview);
            halves=null;
            paired=false;
        } else {
            dock.attachPreview(null);
            floatBox.addView(preview,new FrameLayout.LayoutParams(-1,0));
        }
        ViewGroup parent = (ViewGroup) kb.getParent();
        if (parent != null) parent.removeView(kb);
        dock.setVisibility(on ? View.GONE : View.VISIBLE);
        if (on) floatBox.addView(kb,0,new FrameLayout.LayoutParams(-1,-2));
        else dock.addView(kb);
        if (!on) kb.setFloating(false, kb.sizePreference().row * density());
        applyAlpha();
        update(lastSecure);
    }

    void applyAlpha() {
        int a = prefs().getInt("float_alpha", 90);
        boolean transparent=floating && (!kb.useSplit() || kb.splitMovable());
        floatBox.setAlpha(transparent ? Math.max(30, Math.min(100, a)) / 100f : 1f);
    }

    private int availHeight() {
        if (root.isAttachedToWindow()) {
            root.getWindowVisibleDisplayFrame(visible);   // 屏幕去掉状态栏、导航栏后的区域
            return visible.height();
        }
        DisplayMetrics dm = ims.getResources().getDisplayMetrics();
        return dm.heightPixels - dimen("status_bar_height") - dimen("navigation_bar_height");
    }

    void update(boolean secure) {
        lastSecure = secure;
        dock.setSize(kb.sizePreference());
        boolean hand = kb.isFullHand() && !secure;
        boolean fl = floating && !hand;
        if (!fl) cancelGesture();
        int available = availHeight();
        if (!fl) dock.setViewport(available,landscape() && !hand && !secure && preview.enabled());
        int h = 0, layerH = 0, padB = 0;
        if (hand) {
            padB = navInset;
            h = Math.max(0, available - dock.desiredHeight());
        } else if (fl) {
            padB = navInset;
            layerH = available;
        }
        if (root.getPaddingBottom() != padB) root.setPadding(0, 0, 0, padB);
        setHeight(overlay, h, hand);
        setHeight(floatLayer, layerH, fl);
        if (fl) placeBox(layerH);
    }

    private void setHeight(View v, int h, boolean on) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp.height != h) { lp.height = h; v.setLayoutParams(lp); }
        int vis = on ? View.VISIBLE : View.GONE;
        if (v.getVisibility() != vis) v.setVisibility(vis);
    }

    private void position(View v,int x,int y,int w,int h) {
        FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)v.getLayoutParams();
        if (lp.width!=w || lp.height!=h || lp.leftMargin!=x || lp.topMargin!=y) {
            lp.width=w; lp.height=h; lp.leftMargin=x; lp.topMargin=y;
            v.setLayoutParams(lp);
        }
        int visibility=h==0 ? View.GONE : View.VISIBLE;
        if (v.getVisibility()!=visibility) v.setVisibility(visibility);
    }

    private String sizeKey(boolean split) {
        return split ? FloatingSize.SPLIT : landscape() ? "land" : "port";
    }

    private void cancelGesture() {
        if (gesture==null && resizing==null) return;
        resizing=null;
        gesture=null;
        handle.invalidate();
        secondHandle.invalidate();
    }

    private void resize(Handle owner,boolean fromRight,float dx,float dy,boolean save) {
        if (gesture!=owner || !floating) return;
        if (resizing==null) {
            FrameLayout.LayoutParams box=(FrameLayout.LayoutParams)floatBox.getLayoutParams();
            kb.beginWindowResize();
            resizing=new FloatingSize.Drag(sizeKey(halves!=null),floatLayer.getWidth(),floatLayer.getHeight(),
                    kb.keyRows(),density(),kb.floatingPitch(),halves==null ? box.width : halves.pane,
                    box.leftMargin+(fromRight ? 0 : box.width),box.topMargin+box.height,halves,fromRight);
        }
        resizing.move(dx,dy);
        placeBox(resizing.height);
        if (resizing==null) return;
        handle.invalidate();
        secondHandle.invalidate();
        if (!save) return;
        FloatingSize.Drag drag=resizing;
        SharedPreferences.Editor edit=prefs().edit();
        int width;
        if (halves==null) {
            FrameLayout.LayoutParams box=(FrameLayout.LayoutParams)floatBox.getLayoutParams();
            width=box.width;
            posX=drag.x(width,posX);
            posY=drag.y(box.height,posY);
            edit.putFloat("float_x_"+drag.key,posX).putFloat("float_y_"+drag.key,posY);
        } else {
            width=halves.pane;
            lx=drag.x(halves,false,lx); ly=drag.y(halves,false,ly);
            rx=drag.x(halves,true,rx); ry=drag.y(halves,true,ry);
            edit.putFloat("split_left_x",lx).putFloat("split_left_y",ly)
                    .putFloat("split_right_x",rx).putFloat("split_right_y",ry);
        }
        // Do not replace a larger saved size with a temporary display limit
        // when the user only changed the other axis.
        if (width!=drag.width) edit.putFloat(FloatingSize.WIDTH+drag.key,width/drag.density);
        if (Math.abs(drag.pitch-kb.floatingPitch())>.01f)
            edit.putFloat(FloatingSize.ROW+drag.key,kb.floatingPitch()/drag.density);
        cancelGesture();
        edit.apply();
    }

    /** 小窗保留独立拖动位置。按当前键盘的宽度和行高缩放，附加行也必须落在可见区内。 */
    private void placeBox(int layerH) {
        DisplayMetrics dm = ims.getResources().getDisplayMetrics();
        int sw = root.getWidth() > 0 ? root.getWidth() : dm.widthPixels;
        float d = density();
        boolean split=kb.useSplit() && sw>=KeyboardSplit.MIN_WIDTH*d;
        String o=sizeKey(split);
        if (resizing!=null && (!resizing.key.equals(o) || resizing.screen!=sw || resizing.height!=layerH
                || resizing.rows!=kb.keyRows() || resizing.density!=d || (split && !kb.splitMovable())))
            cancelGesture();
        if (split) {
            placeSplit(sw,layerH,d);
            return;
        }
        halves=null;
        paired=false;
        int base = landscape() ? (int) Math.min(sw * .5f, 440 * d) : (int) (sw * .88f);
        KeyboardSize size = kb.sizePreference();
        float widthDp=resizing!=null ? resizing.widthDp : prefs().getFloat(FloatingSize.WIDTH+o,0);
        int w=FloatingSize.width(widthDp,size.pixelsWide(base,d),sw,d);
        KeyboardSize.WindowFit fit=new KeyboardSize.WindowFit(layerH,d,Math.max(kb.keyRows(),size.alignmentRows),
                true,preview.enabled() && !lastSecure);
        int topBar=fit.grip+fit.preview;
        position(handle,0,0,-1,fit.grip);
        position(secondHandle,0,0,-1,0);
        preview.roundTop(false);
        position(preview,0,fit.grip,-1,fit.preview);
        float row = size.row * d * (landscape() ? .78f : .88f);
        float rowDp=resizing!=null ? resizing.rowDp : prefs().getFloat(FloatingSize.ROW+o,0);
        row=FloatingSize.row(rowDp,row,Math.max(kb.keyRows(),size.alignmentRows),d,
                rowDp>0 ? fit.expanded : fit.keyboard);
        if (!o.equals(posKey)) {   // 只在方向变化时读设置；拖动中的位置以内存为准，避免布局刷新把小窗拉回原位
            posKey = o;
            kb.floatKey.clear();
            posX = prefs().getFloat("float_x_" + o, .5f);
            posY = prefs().getFloat("float_y_" + o, 1f);
        }
        int left, top;
        LanguageKey.Floating anchor = kb.floatKey;
        if (anchor.available() && kb.languageBox() != null) {
            anchor.fit(kb.languageBox(), kb.keyRows(), sw, layerH, topBar, d, w, row);
            w = anchor.width;
            kb.setFloating(true, anchor.row);
            left = anchor.left;
            top = anchor.top;
        } else {
            kb.setFloating(true, row);
            int h=kb.desiredHeight()+topBar;
            left=Math.round((sw-w)*(resizing==null ? clamp(posX) : resizing.x(w,posX)));
            top=Math.round(Math.max(0,layerH-h)*(resizing==null ? clamp(posY) : resizing.y(h,posY)));
        }
        position(kb,0,topBar,-1,kb.desiredHeight());
        position(floatBox,left,top,w,topBar+kb.desiredHeight());
    }

    private boolean restored;
    // Horizontal offsets are measured inward from the corresponding edge.
    private float lx,ly=1f,rx,ry=1f;

    private void placeSplit(int sw,int height,float d) {
        if (!restored) {
            SharedPreferences p=prefs();
            lx=p.getFloat("split_left_x",0); ly=p.getFloat("split_left_y",1);
            rx=p.getFloat("split_right_x",0); ry=p.getFloat("split_right_y",1);
            restored=true;
        }
        boolean movable=kb.splitMovable(), right=kb.headerRight();
        int bar=Math.round(KeyboardSize.BAR*d);
        KeyboardSize size=kb.sizePreference();
        int rows=Math.max(kb.keyRows(),size.alignmentRows);
        KeyboardSize.WindowFit fit=new KeyboardSize.WindowFit(height,d,rows,movable,preview.enabled() && !lastSecure);
        int grip=fit.grip,ph=fit.preview;
        float rowDp=resizing!=null ? resizing.rowDp : prefs().getFloat(FloatingSize.ROW+FloatingSize.SPLIT,0);
        float row=FloatingSize.row(movable ? rowDp : 0,size.row*d*(movable ? .74f : 1f),rows,d,
                movable && rowDp>0 ? fit.expanded : fit.keyboard);
        float widthDp=resizing!=null ? resizing.widthDp : prefs().getFloat(FloatingSize.WIDTH+FloatingSize.SPLIT,0);
        int keyHeight=kb.heightFor(row)-bar;
        KeyboardSplit layout=kb.splitLayout(sw,movable ? Math.round(widthDp) : 0);
        halves=new KeyboardSplit.Windows(layout,sw,height,d,keyHeight,ph,grip,right,lx,ly,rx,ry);
        if (resizing!=null) {
            halves=new KeyboardSplit.Windows(layout,sw,height,d,keyHeight,ph,grip,right,
                    resizing.x(halves,false,lx),resizing.y(halves,false,ly),
                    resizing.x(halves,true,rx),resizing.y(halves,true,ry));
        }
        // Expanding candidates keeps the two viewports and the collapse button
        // exactly where they were. Other panels use one contiguous window.
        paired=kb.onKeyboard() || kb.isMore();
        kb.setFloating(true,row,paired ? halves : null);
        position(floatBox,0,0,sw,height);
        position(kb,paired ? 0 : halves.barX(),paired ? 0 : halves.barY(),
                paired ? sw : halves.pane,paired ? height : kb.desiredHeight());
        position(handle,halves.barX(),halves.y(right),halves.pane,grip);
        position(secondHandle,halves.x(!right),halves.y(!right),halves.pane,paired ? grip : 0);
        preview.roundTop(grip==0);
        position(preview,halves.barX(),halves.barY()-ph,halves.pane,ph);
    }

    private void moveHalf(boolean right,float dx,float dy,boolean save) {
        KeyboardSplit.Windows area=halves;
        if (area==null || area.handle==0) return;
        float x=right ? rx : lx, y=right ? ry : ly;
        if (area.horizontal>0) x=clamp(x+(right ? -dx : dx)/area.horizontal);
        if (area.vertical(right)>0) y=clamp(y+dy/area.vertical(right));
        if (right) { rx=x; ry=y; } else { lx=x; ly=y; }
        placeSplit(area.width,area.height,density());
        if (save) {
            String prefix=right ? "split_right_" : "split_left_";
            prefs().edit().putFloat(prefix+"x",x).putFloat(prefix+"y",y).apply();
        }
    }

    private String posKey;
    private float posX = .5f, posY = 1f;

    private static float clamp(float f) { return Math.max(0, Math.min(1, f)); }

    /** 拖动小窗：直接改边距，抬起时按比例保存 */
    private void moveBy(float dx, float dy, boolean save) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) floatBox.getLayoutParams();
        int maxX = Math.max(0, floatLayer.getWidth() - floatBox.getWidth());
        int maxY = Math.max(0, floatLayer.getHeight() - floatBox.getHeight());
        if (kb.floatKey.available()) {
            // A language switch can temporarily align the window to the previous language key.
            posX=FloatingSize.fraction(lp.leftMargin,maxX,posX);
            posY=FloatingSize.fraction(lp.topMargin,maxY,posY);
            kb.floatKey.clear();
        }
        if (maxX>0) posX=clamp(posX+dx/maxX);
        if (maxY>0) posY=clamp(posY+dy/maxY);
        lp.leftMargin=Math.round(posX*maxX);
        lp.topMargin=Math.round(posY*maxY);
        floatBox.setLayoutParams(lp);
        if (save) {
            String o = landscape() ? "land" : "port";
            posKey = o;
            prefs().edit().putFloat("float_x_" + o, posX).putFloat("float_y_" + o, posY).apply();
        }
    }

    private int dimen(String name) {
        int id = ims.getResources().getIdentifier(name, "dimen", "android");
        return id > 0 ? ims.getResources().getDimensionPixelSize(id) : 0;
    }

    void insets(InputMethodService.Insets out) {
        if (root.getVisibility()!=View.VISIBLE) return;
        if (floatLayer.getVisibility() == View.VISIBLE && floatLayer.getHeight() > 0) {
            // 应用不让出高度；只有小窗可点，其余触摸交给应用
            int[] rl = new int[2], bl = new int[2];
            root.getLocationInWindow(rl);
            floatBox.getLocationInWindow(bl);
            int bottom = rl[1] + root.getHeight();
            out.contentTopInsets = bottom;
            out.visibleTopInsets = bottom;
            out.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_REGION;
            if (halves==null) {
                out.touchableRegion.set(bl[0], bl[1], bl[0] + floatBox.getWidth(), bl[1] + floatBox.getHeight());
            } else {
                out.touchableRegion.setEmpty();
                for (int i=0;i<2;i++) {
                    boolean right=i==1;
                    if (!paired && right!=halves.headerRight) continue;
                    int x=bl[0]+halves.x(right);
                    out.touchableRegion.op(x,bl[1]+halves.y(right),x+halves.pane,
                            bl[1]+halves.bottom(right),android.graphics.Region.Op.UNION);
                }
            }
            return;
        }
        if (overlay.getVisibility() != View.VISIBLE || overlay.getHeight() == 0) return;
        int[] loc = new int[2];
        kb.getLocationInWindow(loc);
        out.contentTopInsets = loc[1];
        out.visibleTopInsets = loc[1];
        out.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_FRAME;
    }

    /** The resize affordances face the centre seam. The outer buttons dock. */
    private final class Handle extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF dock = new RectF();
        private float lx, ly, sx, sy;
        private boolean moved, onDock, right, sizing, fromRight;
        private String mode, tappedMode;
        private long tapped;

        Handle(Context c) {
            super(c);
            setContentDescription(I18n.t("拖动顶部横条移动，拖动斜箭头调整大小，双击箭头还原"));
        }

        // A window against the left edge needs a right grip so it can grow in one drag.
        // Keep the side fixed until the gesture ends, even as the window crosses the screen.
        private boolean gripRight() {
            if (gesture==this) return fromRight;
            return halves==null ? posX<.25f : (this==handle)!=halves.headerRight;
        }

        @Override
        protected void onDraw(Canvas c) {
            float d = density(), w = getWidth(), h = getHeight();
            PreludeUi t = new PreludeUi(getContext());
            p.setColor(t.keyboard);
            c.drawRoundRect(0, 0, w, h + 12 * d, 14 * d, 14 * d, p);
            p.setColor(t.dim);
            boolean left=gripRight();
            if (resizing!=null) {
                p.setTextSize(12*d);
                p.setTextAlign(Paint.Align.CENTER);
                int height=halves==null ? floatBox.getHeight() : halves.bottom(!left)-halves.y(!left);
                c.drawText(Math.round(w/d)+" × "+Math.round(height/d),w/2,h/2-(p.ascent()+p.descent())/2,p);
            } else {
                c.drawRoundRect(w / 2 - 22 * d, h / 2 - 2.5f * d, w / 2 + 22 * d, h / 2 + 2.5f * d, 3 * d, 3 * d, p);
            }
            // 停靠按钮：向下的横杠箭头
            if (left) dock.set(0,0,44*d,h);
            else dock.set(w-44*d,0,w,h);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.8f * d);
            p.setStrokeCap(Paint.Cap.ROUND);
            float cx = dock.centerX(), cy = dock.centerY();
            c.drawLine(cx - 6 * d, cy - 4 * d, cx, cy + 1 * d, p);
            c.drawLine(cx, cy + 1 * d, cx + 6 * d, cy - 4 * d, p);
            c.drawLine(cx - 7 * d, cy + 5 * d, cx + 7 * d, cy + 5 * d, p);
            p.setColor(resizing!=null ? t.accent : t.dim);
            c.save();
            c.translate(w-cx,cy);
            c.scale(left ? -d : d,d);
            p.setStrokeWidth(1.8f);
            c.drawLine(-6,-6,6,6,p);
            c.drawLine(-6,-6,-6,0,p);
            c.drawLine(-6,-6,0,-6,p);
            c.drawLine(6,6,6,0,p);
            c.drawLine(6,6,0,6,p);
            c.restore();
            p.setStyle(Paint.Style.FILL);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float x = e.getRawX(), y = e.getRawY();
            int action=e.getActionMasked();
            if (action!=MotionEvent.ACTION_DOWN && gesture!=this) return true;
            if (action!=MotionEvent.ACTION_DOWN && (action==MotionEvent.ACTION_CANCEL || e.getPointerCount()!=1
                    || !mode.equals(sizeKey(halves!=null)))) {
                cancelGesture();
                update(lastSecure);
                return true;
            }
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    if (gesture!=null || e.getPointerCount()!=1) return false;
                    fromRight=gripRight();
                    gesture=this;
                    mode=sizeKey(halves!=null);
                    right=halves!=null && ((this==handle)==halves.headerRight);
                    sizing=(fromRight ? getWidth()-e.getX() : e.getX())<44*density();
                    lx = sx = x; ly = sy = y; moved = false; onDock = dock.contains(e.getX(), e.getY());
                    return true;
                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_UP:
                    boolean up=action==MotionEvent.ACTION_UP;
                    if (Math.abs(x - sx) > 6 * density() || Math.abs(y - sy) > 6 * density()) moved = true;
                    if (moved) {
                        tapped=0;
                        if (sizing) resize(this,fromRight,x-sx,y-sy,up);
                        else if (halves==null) moveBy(x-lx,y-ly,up);
                        else moveHalf(right,x-lx,y-ly,up);
                        lx=x; ly=y;
                    } else if (up && sizing) {
                        if (mode.equals(tappedMode) && e.getEventTime()-tapped<=android.view.ViewConfiguration.getDoubleTapTimeout()) {
                            kb.floatKey.clear();
                            prefs().edit().remove(FloatingSize.WIDTH+mode).remove(FloatingSize.ROW+mode).apply();
                            tapped=0;
                            update(lastSecure);
                        } else {
                            tappedMode=mode;
                            tapped=e.getEventTime();
                        }
                    } else if (up && onDock && dock.contains(e.getX(), e.getY()) && host!=null) {
                        host.dockFloating();
                    }
                    if (up) cancelGesture();
                    return true;
            }
            return super.onTouchEvent(e);
        }
    }
}
