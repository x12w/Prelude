package com.shurufa.ime;

/** User overrides are stored in dp. A smaller display only limits this layout. */
final class FloatingSize {
    static final String WIDTH="float_width_", ROW="float_row_", SPLIT="split";

    static int width(float dp, int fallback, int screen, float density) {
        if (!(dp>0)) return Math.min(screen,fallback);
        int minimum=Math.min(Math.round(272*density),fallback);
        return Math.min(screen,Math.max(minimum,Math.round(dp*density)));
    }

    static float row(float dp, float fallback, int rows, float density, int available) {
        float limit=(available-(KeyboardSize.BAR+2*KeyboardSize.PAD)*density)/Math.max(1,rows);
        float requested=dp>0 ? Math.max(30,Math.min(KeyboardSize.MAX_ROW,dp))*density : fallback;
        return Math.min(requested,Math.max(1,limit));
    }

    static float fraction(int offset, int travel, float fallback) {
        return travel>0 ? Math.max(0,Math.min(1,offset/(float)travel)) : fallback;
    }

    /** Snapshot the opposite corners once. A resize can hit a screen edge and
     * then reverse direction without accumulating delta or rounding errors. */
    static final class Drag {
        final String key;
        final int screen,height,rows,width,edge,bottom;
        final float pitch,density;
        final KeyboardSplit.Windows split;
        final boolean fromRight;
        float widthDp,rowDp;

        Drag(String key,int screen,int height,int rows,float density,float pitch,
                int width,int edge,int bottom,KeyboardSplit.Windows split,boolean fromRight) {
            this.key=key;
            this.screen=screen;
            this.height=height;
            this.rows=rows;
            this.density=density;
            this.pitch=pitch;
            this.width=width;
            this.edge=edge;
            this.bottom=bottom;
            this.split=split;
            this.fromRight=fromRight;
        }

        void move(float dx,float dy) {
            widthDp=Math.max(1,(width+(fromRight ? dx : -dx))/density);
            rowDp=Math.max(1,(pitch-dy/Math.max(1,rows))/density);
        }

        float x(int newWidth,float previous) {
            return fraction(fromRight ? edge : edge-newWidth,screen-newWidth,previous);
        }
        float y(int newHeight,float previous) {
            return fraction(bottom-newHeight,height-newHeight,previous);
        }
        float x(KeyboardSplit.Windows next,boolean right,float previous) {
            int inset=right ? screen-split.rightX-split.pane : split.leftX;
            return fraction(inset,next.horizontal,previous);
        }
        float y(KeyboardSplit.Windows next,boolean right,float previous) {
            int travel=next.vertical(right);
            return fraction(split.bottom(right)-height+travel,travel,previous);
        }
    }
}
