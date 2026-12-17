package com.shurufa.ime;

import android.content.Context;
import android.view.ViewGroup;

/** 实际输入窗口和试打页共用。键盘子视图就是有效触摸区域，空白不映射到边缘按键。 */
final class KeyboardDock extends ViewGroup {
    private final KeyboardView keys;
    private final float dp;
    private KeyboardSize size;
    private int limit;
    private final android.content.SharedPreferences prefs;
    private int selection=-1, packs=-1, shared=1;
    private boolean constrained;
    private FloatingPreview preview;
    private int previewHeight;

    KeyboardDock(Context context, KeyboardView keys, KeyboardSize size) {
        super(context);
        this.keys = keys;
        this.size = size;
        prefs=context.getSharedPreferences("settings",Context.MODE_PRIVATE);
        dp = getResources().getDisplayMetrics().density;
        limit = heightLimit(getResources().getConfiguration().screenHeightDp);
        addView(keys);
        refreshBackground();
    }

    void refreshBackground() { setBackgroundColor(keys.keyboardColor()); }
    boolean constrained() { return constrained; }
    int heightLimit() { return limit; }

    int commonRows() {
        int active=prefs.getInt(InputChoices.REVISION,0), installed=prefs.getInt(LanguagePacks.REVISION,0);
        if (active!=selection || installed!=packs) {
            selection=active;
            packs=installed;
            shared=KeyboardLayout.commonRows(prefs);
        }
        return shared;
    }

    void setSize(KeyboardSize next) {
        if (size.row == next.row && size.width == next.width && size.bottom == next.bottom
                && size.align == next.align && size.alignmentRows==next.alignmentRows) return;
        size = next;
        requestLayout();
    }

    // 横屏和分屏时给编辑器留一行文字。
    private int heightLimit(int screenDp) {
        return Math.round(KeyboardSize.heightLimit(screenDp) * dp);
    }

    void attachPreview(FloatingPreview view) {
        if (preview!=null) removeView(preview);
        preview=view;
        previewHeight=0;
        if (view!=null) {
            view.roundTop(false);
            view.setVisibility(GONE);
            addView(view);
        }
    }

    void setViewport(int available,boolean mirror) {
        if (available <= 0) return;
        int h = heightLimit(Math.round(available / dp));
        int header=preview!=null && mirror ? KeyboardSize.dockPreview(available,dp,rows()) : 0;
        if (header>0) {
            int minimum=Math.round((KeyboardSize.BAR+2*KeyboardSize.PAD+30*rows())*dp);
            h=Math.min(available-header-Math.round(28*dp),Math.max(minimum,h-header));
        }
        if (preview!=null) preview.setVisibility(header>0 ? VISIBLE : GONE);
        if (h!=limit || previewHeight!=header) {
            limit=h;
            previewHeight=header;
            requestLayout();
        }
    }

    void setPreviewLimit(int height) {
        if (height > 0 && height != limit) { limit = height; requestLayout(); }
    }

    // Reserve only the height budget, never extra blank rows. All bottom-row
    // controls then share both the same scale and the same remaining inset.
    private int rows() { return Math.max(keys.keyRows(),commonRows()); }

    int desiredHeight() {
        int count=rows();
        float row=size.rowPixels(count,dp,limit);
        return previewHeight+keys.heightFor(row)+size.dockBottom(count,row,dp,limit);
    }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        int max = MeasureSpec.getMode(hSpec) == MeasureSpec.UNSPECIFIED ? limit : Math.min(limit, MeasureSpec.getSize(hSpec)-previewHeight);
        int count=rows();
        // The IME parent can remeasure at the requested height of just this
        // keyboard (notably the one-row full-screen handwriting palette).
        // Budget shared rows against the window only, never against that pass.
        float row = Math.min(size.rowPixels(count,dp,limit),size.rowPixels(keys.keyRows(),dp,max));
        keys.prepareDockedRow(row);
        int h = keys.heightFor(row);
        int bottom = Math.min(size.dockBottom(count,row,dp,limit),size.bottomPixels(h,dp,max));
        constrained = row + .5f < size.row * dp || bottom < Math.round(size.bottom * dp);
        keys.measure(MeasureSpec.makeMeasureSpec(size.pixelsWide(w, dp), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
        if (previewHeight>0) preview.measure(MeasureSpec.makeMeasureSpec(keys.getMeasuredWidth(),MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(previewHeight,MeasureSpec.EXACTLY));
        setMeasuredDimension(w, resolveSize(previewHeight + h + bottom, hSpec));
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int w = keys.getMeasuredWidth(), x = size.leftInset(r - l - w);
        if (previewHeight>0) preview.layout(x,0,x+w,previewHeight);
        keys.layout(x, previewHeight, x + w, previewHeight+keys.getMeasuredHeight());
    }
}
