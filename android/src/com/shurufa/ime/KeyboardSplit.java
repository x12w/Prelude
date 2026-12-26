package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Map;

import static com.shurufa.ime.KeyboardLayout.Box;
import static com.shurufa.ime.KeyboardLayout.WIDTH;

/**
 * Project a normal or independent split canvas onto the two landscape panes.
 * Rendering, hit testing, editor gestures and probabilistic edges share the geometry.
 */
final class KeyboardSplit {
    static final String ENABLED="split_landscape", GAP="split_gap";
    static final String POSITION="split_position", HEADER="split_header";
    static final int ATTACHED=0, MOVABLE=1;
    static final String RIGHT_SPACE="SPACE_RIGHT";
    static final int MIN_WIDTH=480, DEFAULT_GAP=28;
    static final int[] GAPS={12,20,DEFAULT_GAP,36,44};
    private static final int CENTER=WIDTH/2;
    private static final String PREFIX="keyboard_size_split_canvas_";
    final KeyboardLayout source, page;
    final int widthDp, percent, arm, paneDp;
    private final ArrayList<Band> bands=new ArrayList<>();

    static String key(String mode) { return PREFIX+mode; }

    /** Only cell placement belongs to this override. Colors, symbols, toolbar
     * and sizes continue to come from the current regular layout. */
    static KeyboardLayout custom(android.content.SharedPreferences prefs,KeyboardLayout normal) {
        if (!normal.splitCapable()) return null;
        String encoded=prefs.getString(key(normal.mode),null);
        if (encoded==null) return null;
        KeyboardLayout saved=KeyboardLayout.decode(normal.mode,encoded,false);
        if (saved==null) return null;
        KeyboardLayout out=new KeyboardLayout(normal);
        out.cells.clear();
        out.cells.putAll(saved.cells);
        out.rows=saved.rows;
        // Split overrides contain geometry from the scheme that was active
        // when they were saved. The current scheme still owns the ing key.
        return out.applyScheme(prefs) && out.problem()==null ? out : null;
    }

    static boolean save(android.content.SharedPreferences prefs,KeyboardLayout draft) {
        if (!draft.splitCapable() || draft.problem()!=null || !new KeyboardFit(draft,840,1000,1).small(draft).isEmpty())
            return false;
        prefs.edit().putString(key(draft.mode),draft.encode()).apply();
        return true;
    }

    KeyboardSplit(KeyboardLayout layout, int widthDp, int percent) {
        this(layout,widthDp,percent,0);
    }

    KeyboardSplit(KeyboardLayout layout, int widthDp, int percent,int paneDp) {
        this.source=layout;
        this.widthDp=widthDp;
        this.percent=percent;
        this.paneDp=paneDp;
        page=new KeyboardLayout(source);
        ArrayList<Map.Entry<String,Box>> cells=new ArrayList<>(source.cells.entrySet());
        Collections.sort(cells,BY_ROW);
        // A tall key can connect two otherwise separate rows. Transform such
        // rows together so a shared edge can never turn into an overlap.
        Band band=null;
        float pitch=0;
        for (Map.Entry<String,Box> cell:cells) {
            if (band==null || cell.getValue().y>=band.bottom) {
                band=new Band();
                bands.add(band);
            }
            band.add(cell);
        }
        for (Band row:bands) pitch=Math.max(pitch,row.measure());
        // On small windows reduce the gap before making key targets too narrow.
        int usable=Math.max(1,widthDp-2*KeyboardSize.PAD);
        int target=Math.round(CENTER*(100-Math.max(12,Math.min(44,percent)))/100f);
        if (paneDp>0) {
            int requested=Math.round((paneDp-2*KeyboardSize.PAD)*(float)WIDTH/usable);
            target=Math.max(WIDTH*28/100,Math.min(WIDTH*44/100,requested));
        }
        int minimum=(int)Math.ceil(pitch*WIDTH/usable);
        arm=Math.min(WIDTH*45/100,Math.max(target,minimum));
        for (Band row:bands) row.place(page,arm);
    }

    boolean gap(int x) { return x>=arm && x<WIDTH-arm; }

    /** Inverse for dragging on the editor. The seam is deliberately not a key.
     * A gesture uses the projection from its first frame even if the preview
     * moves a key across the seam and changes the two scales. */
    int sourceX(int x,int y) {
        if (gap(x)) return -1;
        if (x<0 || x>=WIDTH) return x;
        int left=CENTER,right=CENTER;
        for (Band b:bands) if (y>=b.cells.get(0).getValue().y && y<b.bottom) {
            left=b.leftEnd;
            right=b.rightStart;
            break;
        }
        if (x<arm) return Math.min(left-1,(int)((x+.5f)*left/arm));
        return Math.max(right,WIDTH-1-(int)((WIDTH-x-.5f)*(WIDTH-right)/arm));
    }

    Box editorBounds(Box box) {
        Box result=null;
        for (Map.Entry<String,Box> e:source.cells.entrySet()) {
            Box b=e.getValue();
            if (b.x<box.x || b.right()>box.right() || b.y<box.y || b.bottom()>box.bottom()) continue;
            Box draw=page.cells.get(e.getKey());
            if ("SPACE".equals(e.getKey()) && page.cells.containsKey(RIGHT_SPACE))
                draw=draw.union(page.cells.get(RIGHT_SPACE));
            result=result==null ? draw : result.union(draw);
        }
        if (result!=null) return result;
        int x=box.x<=CENTER ? Math.round(box.x*(float)arm/CENTER) :
                WIDTH-Math.round((WIDTH-box.x)*(float)arm/CENTER);
        int right=box.right()<=CENTER ? Math.round(box.right()*(float)arm/CENTER) :
                WIDTH-Math.round((WIDTH-box.right())*(float)arm/CENTER);
        return new Box(x,box.y,right-x,box.h);
    }

    // Align the initial seam to a word boundary by sharing the spare padding
    // across the first few cells. These advances never depend on scroll position.
    static void fitCandidates(float[] widths,int count,float start,int pane,float dp) {
        float x=start;
        boolean done=false;
        for (int i=0;i<count;i++) {
            widths[i]=Math.min(widths[i],pane-start);
            if (done) continue;
            if (x+widths[i]>pane && i>0) {
                float excess=x+widths[i]-pane;
                boolean fits=excess<=(i+1)*7*dp;
                int cells=fits ? i+1 : i;
                float extra=(fits ? -excess : pane-x)/cells;
                for (int j=0;j<cells;j++) widths[j]+=extra;
                done=true;
            }
            x+=widths[i];
        }
    }

    /** Physical bounds of the two surfaces. The space between them belongs
     * to the application, including the strip next to the candidate row. */
    static final class Windows {
        final KeyboardSplit layout;
        final int width,height,pane,keyHeight,bar,preview,handle;
        final boolean headerRight;
        final int horizontal;
        final int leftX,rightX,leftY,rightY;

        Windows(KeyboardSplit layout,int width,int height,float density,int keyHeight,
                int preview,int handle,boolean headerRight,float lx,float ly,float rx,float ry) {
            this.layout=layout;
            this.width=width;
            this.height=height;
            this.keyHeight=keyHeight;
            this.preview=preview;
            this.handle=handle;
            this.headerRight=headerRight;
            bar=Math.round(KeyboardSize.BAR*density);
            float pad=KeyboardSize.PAD*density;
            pane=Math.round(2*pad+(width-2*pad)*layout.arm/WIDTH);
            int max=Math.max(0,width/2-pane);
            horizontal=max-Math.min(max/2,Math.round(20*density));
            leftX=handle==0 ? 0 : position(lx,horizontal);
            rightX=width-pane-(handle==0 ? 0 : position(rx,horizontal));
            leftY=handle==0 ? vertical(false) : position(ly,vertical(false));
            rightY=handle==0 ? vertical(true) : position(ry,vertical(true));
        }

        private static int position(float fraction,int limit) {
            return Math.round(Math.min(1,Math.max(0,fraction))*limit);
        }

        int vertical(boolean right) {
            return Math.max(0,height-keyHeight-handle-bar-(right==headerRight ? preview : 0));
        }
        int x(boolean right) { return right ? rightX : leftX; }
        int y(boolean right) { return right ? rightY : leftY; }
        int barX() { return x(headerRight); }
        int barY() { return barY(headerRight); }
        int barY(boolean right) { return y(right)+handle+(right==headerRight ? preview : 0); }
        int keysY(boolean right) { return barY(right)+bar; }
        int bottom(boolean right) { return keysY(right)+keyHeight; }
        int dx(boolean right) { return x(right)-(right ? width-pane : 0); }
        int dy(boolean right) { return keysY(right)-bar; }
        boolean inBar(float x,float y) {
            boolean right=x>=width/2f;
            return x>=x(right) && x<x(right)+pane && y>=barY(right) && y<keysY(right);
        }
        int barOrigin(boolean right) { return x(right)-(right ? pane : 0); }
        boolean inKeys(float x,float y) {
            boolean right=x>=width/2f;
            return x>=x(right) && x<x(right)+pane && y>=keysY(right) && y<bottom(right);
        }

        boolean same(Windows other) {
            return other!=null && layout==other.layout && width==other.width && height==other.height
                    && keyHeight==other.keyHeight && bar==other.bar && preview==other.preview && handle==other.handle
                    && headerRight==other.headerRight && leftX==other.leftX && rightX==other.rightX
                    && leftY==other.leftY && rightY==other.rightY;
        }
    }

    String touchAt(int x,int y,boolean standard) {
        if (gap(x)) return null;
        String id=page.at(x,y);
        if (id!=null || !standard || page.profile!=null) return id;
        // Preserve the half-key outer margins of stock A/L, never the middle.
        String edge=x<CENTER ? "a" : "l";
        Box b=page.cells.get(edge);
        return b!=null && y>=b.y && y<b.bottom() && (x<b.x && x<CENTER || x>=b.right() && x>=CENTER)
                ? edge : null;
    }

    private static final Comparator<Map.Entry<String,Box>> BY_ROW=new Comparator<Map.Entry<String,Box>>() {
        public int compare(Map.Entry<String,Box> a,Map.Entry<String,Box> b) {
            return Integer.compare(a.getValue().y,b.getValue().y);
        }
    };

    private static final class Band {
        final ArrayList<Map.Entry<String,Box>> cells=new ArrayList<>();
        int bottom, leftEnd, rightStart=WIDTH, center=CENTER;
        Box space;

        private boolean left(Box b) { return b.x+b.right()<=WIDTH; }

        void add(Map.Entry<String,Box> cell) {
            Box b=cell.getValue();
            bottom=Math.max(bottom,b.bottom());
            cells.add(cell);
            if ("SPACE".equals(cell.getKey()) && b.x<CENTER && b.right()>CENTER && b.w>=172) {
                // Even an off-centre stock space bar needs two usable halves.
                space=b;
                center=b.x+b.w/2;
            } else if (left(b)) leftEnd=Math.max(leftEnd,b.right());
            else rightStart=Math.min(rightStart,b.x);
        }

        float measure() {
            if (space==null && leftEnd<=rightStart) center=Math.max(leftEnd,Math.min(rightStart,center));
            leftEnd=Math.max(center,leftEnd);
            rightStart=Math.min(center,rightStart);
            float need=0;
            for (Map.Entry<String,Box> cell:cells) {
                Box b=cell.getValue();
                if (b==space) {
                    need=Math.max(need,42f*leftEnd/(center-b.x));
                    need=Math.max(need,42f*(WIDTH-rightStart)/(b.right()-center));
                } else {
                    int extent=left(b) ? leftEnd : WIDTH-rightStart;
                    need=Math.max(need,32f*extent/b.w);
                }
            }
            return need;
        }

        private int project(int x,boolean left,int arm) {
            return left ? Math.round(x*(float)arm/leftEnd)
                    : WIDTH-Math.round((WIDTH-x)*(float)arm/(WIDTH-rightStart));
        }

        void place(KeyboardLayout out,int arm) {
            for (Map.Entry<String,Box> cell:cells) {
                Box b=cell.getValue();
                boolean left=b==space || left(b);
                int x=project(b.x,left,arm);
                int right=project(b==space ? center : b.right(),left,arm);
                out.cells.put(cell.getKey(),new Box(x,b.y,right-x,b.h));
                if (b==space) {
                    int start=project(center,false,arm);
                    out.cells.put(RIGHT_SPACE,new Box(start,b.y,project(b.right(),false,arm)-start,b.h));
                }
            }
        }
    }
}
