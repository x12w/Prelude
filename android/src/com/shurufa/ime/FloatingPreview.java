package com.shurufa.ime;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.View;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** A read-only mirror inside the IME. Never takes focus, injects text or joins prediction history. */
final class FloatingPreview extends View {
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor reader=new ThreadPoolExecutor(0,1,5,TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>());
    private final float dp;
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint font=new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Path selection=new Path();
    private PreludeUi ui;
    private InputConnection editor;
    private volatile int generation;
    private int selected;
    private boolean reading, dirty, waiting, rounded;
    private FloatingText content;
    private StaticLayout line;

    FloatingPreview(Context context) {
        super(context);
        setTag("floating.preview");
        dp=getResources().getDisplayMetrics().density;
        setVisibility(GONE);
        setSaveEnabled(false);
        setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (Build.VERSION.SDK_INT>=29) setImportantForContentCapture(IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        reloadTheme();
    }

    void reloadTheme() {
        ui=new PreludeUi(getContext());
        float scale=getResources().getConfiguration().fontScale;
        font.setTextSize(16*dp*Math.min(1.25f,Math.max(1f,scale)));
        line=null;
        invalidate();
    }

    boolean enabled() { return editor!=null; }
    void roundTop(boolean on) {
        if (rounded!=on) { rounded=on; invalidate(); }
    }

    void bind(InputConnection next, int selectionLength) {
        if (editor==next) return;
        reset();
        editor=next;
        selected=selectionLength;
        if (editor!=null) {
            reloadTheme();
            changed();
        }
    }

    void selected(int length) {
        selected=length;
        changed();
    }

    private void reset() {
        ++generation;
        main.removeCallbacks(fetch);
        dirty=false;
        waiting=true;
        content=null;
        line=null;
        selection.rewind();
        invalidate();
    }

    private boolean visible() {
        return editor!=null && isAttachedToWindow() && isShown() && getWindowVisibility()==VISIBLE;
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility==VISIBLE) changed();
        else reset();
    }

    @Override protected void onVisibilityChanged(View view,int visibility) {
        super.onVisibilityChanged(view,visibility);
        if (main==null) return;
        if (visibility==VISIBLE) changed();
        else reset();
    }

    @Override protected void onDetachedFromWindow() {
        reset();
        super.onDetachedFromWindow();
    }

    // Only one binder read can be in flight. Coalesce selection notifications and
    // key events without restarting the timer on every keystroke.
    void changed() {
        if (!visible() || dirty) return;
        dirty=true;
        main.removeCallbacks(fetch);
        if (!reading) main.postDelayed(fetch,16);
    }

    private final Runnable fetch=new Runnable() {
        @Override public void run() {
            dirty=false;
            if (!visible() || reading) return;
            reading=true;
            final int token=generation, length=selected;
            final InputConnection ic=editor;
            reader.execute(new Runnable() {
                @Override public void run() {
                    final FloatingText value=read(ic,token,length);
                    main.post(new Runnable() {
                        @Override public void run() {
                            reading=false;
                            if (!visible()) return;
                            if (generation==token && editor==ic) {
                                if (waiting || (value==null ? content!=null : !value.same(content))) {
                                    content=value;
                                    waiting=false;
                                    line=null;
                                    invalidate();
                                }
                            }
                            // Equal-length replacements by the host may not move
                            // the selection and have no IME callback.
                            main.postDelayed(fetch,dirty ? 0 : value==null ? 3000 : 1200);
                        }
                    });
                }
            });
        }
    };

    private FloatingText read(InputConnection ic, int token, int length) {
        if (generation!=token) return null;
        if (Build.VERSION.SDK_INT>=31 && Math.abs((long)length)<=FloatingText.SELECTION) {
            try {
                FloatingText value=Api31.snapshot(ic);
                if (value!=null) return value;
            } catch (RuntimeException | AbstractMethodError ignored) { /* Legacy editor. */ }
        }
        try {
            if (generation!=token) return null;
            CharSequence before=ic.getTextBeforeCursor(FloatingText.BEFORE,0);
            if (generation!=token) return null;
            CharSequence after=ic.getTextAfterCursor(FloatingText.AFTER,0);
            if (generation!=token || before==null && after==null) return null;
            CharSequence range=null;
            if (length!=0) {
                if (Math.abs((long)length)<=FloatingText.SELECTION) range=ic.getSelectedText(0);
                if (range==null) range="…";
            }
            return FloatingText.parts(before,range,after,length<0);
        } catch (RuntimeException | AbstractMethodError unavailable) { return null; }
    }

    private static final class Api31 {
        static FloatingText snapshot(InputConnection ic) {
            SurroundingText value=ic.getSurroundingText(FloatingText.BEFORE,FloatingText.AFTER,0);
            return value==null ? null : FloatingText.surrounding(value.getText(),
                    value.getSelectionStart(),value.getSelectionEnd());
        }
    }

    @Override protected void onDraw(Canvas c) {
        if (!enabled()) return;
        float w=getWidth(), h=getHeight();
        if (rounded) {
            paint.setColor(ui.keyboard);
            c.drawRoundRect(0,0,w,h+14*dp,14*dp,14*dp,paint);
        } else c.drawColor(ui.keyboard);
        paint.setColor(ui.key);
        c.drawRoundRect(7*dp,dp,w-7*dp,h-3*dp,12*dp,12*dp,paint);
        boolean hint=content==null || content.text.isEmpty();
        if (line==null) {
            String text=hint ? I18n.t(content==null && !waiting ? "应用未提供文本" : "输入预览") : content.text;
            font.setColor(hint ? ui.dim : ui.text);
            line=layout(text,font);
        }
        drawLine(c,line,content,ui,paint,selection,dp,w,h);
    }

    static StaticLayout layout(String text,TextPaint font) {
        int width=(int)Math.ceil(Layout.getDesiredWidth(text,font))+2;
        return StaticLayout.Builder.obtain(text,0,text.length(),font,width)
                .setIncludePad(false).setMaxLines(1).build();
    }

    /** Both the editor mirror and the reversible delete strip keep the
     * caret in view, including in mixed-direction text and reversed ranges. */
    static void drawLine(Canvas c,StaticLayout line,FloatingText content,PreludeUi ui,
            Paint paint,Path selection,float dp,float w,float h) {
        boolean hint=content==null || content.text.isEmpty();
        float visible=Math.max(1,w-38*dp);
        float x=hint ? 0 : line.getPrimaryHorizontal(content.end);
        float edge=Math.min(32*dp,visible*.2f);
        float scroll=Math.max(0,Math.min(x-visible+edge,line.getWidth()-visible));
        if (line.getParagraphDirection(0)<0 && line.getWidth()<visible) scroll=line.getWidth()-visible;
        float top=(h-line.getHeight())*.5f-dp;
        c.save();
        c.clipRect(16*dp,dp,w-16*dp,h-3*dp);
        c.translate(19*dp-scroll,top);
        if (!hint && content.start!=content.end) {
            selection.rewind();
            line.getSelectionPath(Math.min(content.start,content.end),Math.max(content.start,content.end),selection);
            paint.setColor(PreludeUi.blend(ui.key,ui.accent,.25f));
            c.drawPath(selection,paint);
        }
        line.draw(c);
        if (content!=null && content.start==content.end) {
            paint.setColor(ui.accent);
            float cursor=hint ? -2*dp : x;
            c.drawRoundRect(cursor-dp,0,cursor+dp,line.getHeight(),dp,dp,paint);
        }
        c.restore();
    }
}
