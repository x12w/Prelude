package com.shurufa.ime;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

import static com.shurufa.ime.EditionLooks.*;
import static com.shurufa.ime.PreludeUi.blend;

/** 第二辑的键面、按压和候选绘制。所有图形只使用命中框的副本。 */
class EditionMaterial {
    final int accent;
    private final int style, index;
    private final float dp;
    private final boolean quiet, dark;
    final int[] colors;
    private final RectF box = new RectF(), inner = new RectF();
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path(), matrixDots = new Path();
    private int dotWidth, dotHeight;
    private final LinearGradient glow;
    private final android.graphics.Matrix matrix = new android.graphics.Matrix();
    static final Typeface TYPE = Typeface.create("monospace", Typeface.NORMAL);
    private static final Typeface PIXELS = Typeface.create("monospace", Typeface.BOLD);
    static final Typeface ROUND = Typeface.create("sans-serif-rounded", Typeface.BOLD);
    static final Typeface SERIF = Typeface.create("serif", Typeface.NORMAL);
    static final Typeface BOOK = Typeface.create("serif", Typeface.BOLD);

    EditionMaterial(PreludeUi ui, Skin skin) {
        this(ui, skin, COLORS[(skin.style - Skin.PORCELAIN) * 2 + (ui.dark ? 1 : 0)], ui.accent);
    }
    EditionMaterial(PreludeUi ui, Skin skin, int[] palette, int color) {
        dp = ui.dp;
        style = skin.style;
        quiet = skin.quiet;
        dark = ui.dark;
        index = style - Skin.PORCELAIN;
        colors = palette;
        accent = color;
        glow = style == Skin.NEON && !quiet ? new LinearGradient(0,0,1,0,
                new int[]{colors[BAND], colors[BAND+1], colors[BAND+2]}, null, Shader.TileMode.CLAMP) : null;
    }
    int deck() { return colors[DECK]; }
    /** 键在整行中的位置，仅风格预设用来取分区色和键形。 */
    void place(float across, int row, String code) { }
    int hint() { return colors[MUTED]; }
    int barInk() { return colors[INK]; }
    int barMuted() { return colors[MUTED]; }
    float radius(RectF r) { return Math.min(RADII[index]*dp, Math.min(r.width(),r.height())*.5f); }
    Typeface type(boolean small) {
        switch (style) {
            case Skin.PORCELAIN: return small ? BOOK : SERIF;
            case Skin.LETTER: return SERIF;
            case Skin.BONBON: return ROUND;
            case Skin.GRID: return Typeface.DEFAULT_BOLD;
            case Skin.TYPEWRITER: return TYPE;
            case Skin.PIXEL: return PIXELS;
            default: return small ? PreludeUi.MEDIUM : Typeface.DEFAULT;
        }
    }
    int surface(int row, boolean function, boolean highlight, String code, boolean pressed) {
        if (highlight) return pressed ? blend(accent, colors[ON], .12f) : accent;
        int face = function ? colors[MOD] : colors[KEY];
        if (style == Skin.GRID && ("SYM".equals(code) || "DEL".equals(code))) face = colors[SIDE];
        if (style == Skin.BONBON && !function) face = colors[ROW + (row & 3)];
        if (style == Skin.LETTER && function) face = blend(colors[BASE], colors[MOD], .62f);
        if (pressed) face = blend(face, accent, style == Skin.BARE ? .17f : .12f);
        return face;
    }
    int foreground(boolean function, boolean highlighted) {
        if (highlighted) return colors[ON];
        if (function && style == Skin.TYPEWRITER) return colors[COMMAND];
        if (function && style == Skin.BARE) return blend(accent, colors[INK], .25f);
        return colors[INK];
    }
    int chosen() {
        if (style == Skin.BARE) return blend(accent, colors[INK], .2f);
        return colors[ON];
    }

    private void fill(Canvas c, RectF r, float radius, int color) {
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(color);
        c.drawRoundRect(r,radius,radius,ink);
    }
    private void edge(Canvas c, RectF r, float radius, int color, float width) {
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeWidth(Math.max(1, width*dp));
        ink.setColor(color);
        c.drawRoundRect(r,radius,radius,ink);
        ink.setStyle(Paint.Style.FILL);
    }
    private void band(Canvas c, RectF r, float radius) {
        matrix.setScale(r.width(),1);
        matrix.postTranslate(r.left,0);
        glow.setLocalMatrix(matrix);
        ink.setShader(glow);
        ink.setAlpha(255);
        c.drawRoundRect(r,radius,radius,ink);
        ink.setShader(null);
    }
    private void dots(Canvas c, RectF r, int color) {
        ink.setColor(color);
        final float size = 1.5f*dp;
        for (int a=-1;a<=1;a+=2) {
            float x = r.centerX()+a*r.width()*.31f;
            for(int i=-1; i<=1; i+=2) for(int j=-1; j<=1; j+=2) {
                float l=x+i*1.8f*dp, t=r.centerY()+j*1.8f*dp;
                c.drawRect(l,t,l+size,t+size,ink);
            }
        }
    }
    private void flower(Canvas c, float x, float y, float size, int color) {
        ink.setColor(color);
        c.save(); c.translate(x,y);
        for (int i=0;i<5;i++) {
            c.drawCircle(0,-size*.30f,size*.19f,ink);
            c.rotate(72);
        }
        c.drawCircle(0,0,size*.09f,ink);
        c.restore();
    }
    private void vines(Canvas c, RectF r) {
        float unit = Math.min(16*dp, Math.min(.16f*r.width(), .5f*r.height()));
        for (int sign=-1; sign<=1; sign+=2) {
            c.save();
            c.translate(r.centerX() + sign*r.width()*.31f,r.centerY());
            c.scale(sign*unit,unit);
            flower(c,-.16f,0,.48f,accent);
            path.rewind();
            path.moveTo(-.12f,.10f);
            path.cubicTo(.02f,-.52f,.45f,-.32f,.61f,.05f);
            path.cubicTo(.76f,.27f,.87f,.06f,.96f,-.01f);
            path.moveTo(-.33f,.09f);
            path.quadTo(.16f,.31f,.32f,.20f);
            ink.setStyle(Paint.Style.STROKE); ink.setStrokeWidth(.055f);
            c.drawPath(path,ink);
            ink.setStyle(Paint.Style.FILL);
            c.restore();
        }
    }
    private void pixel(Canvas c, RectF r, int color, boolean stroke) {
        float d = Math.min(2*dp, Math.min(r.width(),r.height())*.08f);
        float l=r.left,t=r.top,b=r.bottom,u=r.right;
        path.rewind();
        path.moveTo(l+2*d,t); path.lineTo(u-2*d,t); path.lineTo(u-2*d,t+d); path.lineTo(u-d,t+d);
        path.lineTo(u-d,t+2*d); path.lineTo(u,t+2*d); path.lineTo(u,b-2*d); path.lineTo(u-d,b-2*d);
        path.lineTo(u-d,b-d); path.lineTo(u-2*d,b-d); path.lineTo(u-2*d,b); path.lineTo(l+2*d,b);
        path.lineTo(l+2*d,b-d); path.lineTo(l+d,b-d); path.lineTo(l+d,b-2*d); path.lineTo(l,b-2*d);
        path.lineTo(l,t+2*d); path.lineTo(l+d,t+2*d); path.lineTo(l+d,t+d); path.lineTo(l+2*d,t+d);
        path.close();
        ink.setStyle(stroke?Paint.Style.STROKE:Paint.Style.FILL);
        ink.setStrokeWidth(Math.max(1,dp*.85f)); ink.setColor(color);
        c.drawPath(path,ink);
        ink.setStyle(Paint.Style.FILL);
    }
    void background(Canvas c, int width, int height) {
        c.drawColor(colors[DECK]);
        if (quiet) return;
        if (glow != null) {
            box.set(0,0,width,height);
            band(c, box, 0);
        } else if (style == Skin.PORCELAIN) {
            int color = blend(colors[BASE],accent,.13f);
            flower(c,width*.92f,height*.24f,Math.min(height*.64f,76*dp),color);
            flower(c,width*.09f,height*.82f,Math.min(height*.4f,52*dp),color);
        } else if (style == Skin.PIXEL) {
            ink.setColor(blend(colors[BASE],colors[INK],.13f));
            ink.setStrokeWidth(Math.max(1,dp*.75f));
            // A sparse dot matrix, batched into one path even on a tablet.
            if (width != dotWidth || height != dotHeight) {
                matrixDots.rewind();
                for(float y=3*dp;y<height;y+=6*dp)
                    for(float x=3*dp;x<width;x+=6*dp) matrixDots.addRect(x,y,x+dp,y+dp,Path.Direction.CW);
                dotWidth = width; dotHeight = height;
            }
            c.drawPath(matrixDots,ink);
        }
    }
    void bar(Canvas c, float width, float height) {
        box.set(0,0,width,height);
        if (style == Skin.TYPEWRITER || style == Skin.NEON) fill(c, box, 0, colors[BASE]);
        if (glow != null) {
            box.top=height-2*dp;
            band(c, box, 0);
        } else if (style==Skin.GRID || style==Skin.LETTER) {
            ink.setColor(style==Skin.GRID?colors[EDGE]:blend(colors[EDGE],colors[BASE],.4f));
            ink.setStrokeWidth(Math.max(1,.8f*dp));
            c.drawLine(0,height-.5f*dp,width,height-.5f*dp,ink);
        }
    }
    void candidate(Canvas c, RectF rect, int color, boolean first, boolean pressed) {
        float radius = radius(rect);
        if (style == Skin.BARE && first) {
            if (pressed) fill(c,rect,6*dp,blend(colors[BASE],accent,.12f));
            ink.setColor(accent);
            ink.setStrokeWidth(2*dp);
            c.drawLine(rect.left+6*dp,rect.bottom-2*dp,rect.right-6*dp,rect.bottom-2*dp,ink);
            return;
        }
        if (style == Skin.PIXEL && !quiet) pixel(c,rect,color,false);
        else {
            if (glow != null) { box.set(rect); box.inset(-1.5f*dp,-1.5f*dp); band(c,box,radius+dp); }
            fill(c,rect,radius,color);
        }
        if (first && !quiet && (style == Skin.LETTER || style == Skin.PORCELAIN || style == Skin.TYPEWRITER)) {
            inner.set(rect); inner.inset(2*dp,2*dp);
            edge(c,inner,Math.max(0,radius-2*dp),blend(color,colors[ON],.72f),.7f);
        }
    }

    // The canvas may translate for feedback. Key.rect remains unchanged.
    void press(Canvas c, RectF r, float progress) {
        float sx = 1-progress*(style == Skin.GRID || style == Skin.PIXEL ? 0 : .028f);
        float sy = style == Skin.BONBON ? 1-.08f*progress : sx;
        c.translate(0,TRAVEL[index]*dp*progress);
        c.scale(sx,sy,r.centerX(),r.centerY());
    }

    void key(Canvas c, RectF r, int color, boolean function, boolean highlight,
             boolean pressed, boolean photo, boolean space, float pad, boolean roundFace) {
        if (r.isEmpty()) return;
        float radius = radius(r);
        box.set(r);
        // Never paint opaque layers underneath a user's translucent key.
        if (photo || Color.alpha(color)<255) {
            fill(c,box,radius,color);
            return;
        }
        switch (style) {
            case Skin.PORCELAIN:
                if (!pressed) {
                    inner.set(box); inner.offset(0,Math.min(dp,pad));
                    fill(c,inner,radius,colors[SIDE]);
                }
                fill(c,box,radius,color);
                edge(c,box,radius,highlight?accent:colors[EDGE],.9f);
                if (space && !quiet && box.width()>=86*dp) vines(c,box);
                break;
            case Skin.LETTER:
                if (highlight || function || pressed) fill(c,box,radius,color);
                if (highlight && !quiet) {
                    inner.set(box); inner.inset(2*dp,2*dp);
                    edge(c,inner,dp,blend(colors[ON],color,.28f),.75f);
                } else if (!quiet) {
                    ink.setColor(blend(colors[BASE],colors[EDGE],.65f));
                    ink.setStrokeWidth(Math.max(1,dp*.65f));
                    c.drawLine(r.left,r.bottom+dp,r.right,r.bottom+dp,ink);
                    c.drawLine(r.right+dp,r.bottom-6*dp,r.right+dp,r.bottom+dp,ink);
                }
                break;
            case Skin.BARE:
                if (highlight || pressed) fill(c,box,Math.min(box.width(),box.height())*.5f,color);
                if (space && !quiet) {
                    ink.setColor(colors[MUTED]); ink.setStrokeWidth(Math.max(dp,1));
                    c.drawLine(box.left+box.width()*.21f,box.bottom-3*dp,box.right-box.width()*.21f,box.bottom-3*dp,ink);
                }
                break;
            case Skin.GRID:
                box.inset(-pad,-pad);
                fill(c,box,0,color);
                edge(c,box,0,colors[EDGE],1);
                break;
            case Skin.BONBON:
                if (!pressed) {
                    inner.set(box); inner.offset(0,Math.min(pad,1.55f*dp));
                    fill(c,inner,radius,blend(colors[SIDE],color,.33f));
                }
                fill(c,box,radius,color);
                if (!quiet) {
                    ink.setStrokeWidth(dp);
                    ink.setColor(dark ? 0x3cffffff : 0xafffffff);
                    c.drawLine(box.centerX()-box.width()*.15f,box.top+2*dp,box.centerX()+box.width()*.15f,box.top+2*dp,ink);
                }
                break;
            case Skin.TYPEWRITER:
                if (roundFace) {
                    box.inset(0, (r.height() - r.width()) * .5f);
                    radius = box.width() * .5f;
                }
                if (!pressed) {
                    inner.set(box); inner.offset(0,Math.min(pad,1.9f*dp));
                    fill(c,inner,radius,colors[SIDE]);
                }
                fill(c,box,radius,color);
                edge(c,box,radius,colors[METAL],1.2f);
                if (!quiet) {
                    inner.set(box); inner.inset(2.2f*dp,2.2f*dp);
                    edge(c,inner,Math.max(1,radius-2.2f*dp),colors[EDGE],.65f);
                }
                break;
            case Skin.PIXEL:
                if (quiet) { fill(c,box,0,color); edge(c,box,0,colors[EDGE],.9f); }
                else {
                    if (!pressed) {
                        inner.set(box); inner.offset(0,Math.min(pad,dp));
                        pixel(c,inner,colors[SIDE],false);
                    }
                    pixel(c,box,color,false);
                    pixel(c,box,colors[EDGE],true);
                    if (space && r.width()>=85*dp) dots(c,r,colors[MUTED]);
                }
                break;
            case Skin.NEON:
                if (glow != null) {
                    inner.set(box); inner.inset(-1.4f*dp,-1.4f*dp);
                    band(c,inner,radius+dp);
                }
                fill(c,box,radius,color);
                edge(c,box,radius,highlight?accent:colors[EDGE],.8f);
                break;
        }
    }
}
