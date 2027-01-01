package com.shurufa.ime;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.MotionEvent;

/** 表情和颜文字共用分页视图。分类固定在上侧，网格按可用高度整行显示。 */
final class ExpressionPanel {
    private static final int NONE = -1, SYMBOL = -2, HIDE = -3, EMOJI = -4, KAOMOJI = -5,
            BACK = -6, PREV = -7, NEXT = -8, SPACE = -9, DELETE = -10, ENTER = -11, TAB = 100;
    private static final int[] ACTIONS = {BACK, PREV, NONE, NEXT, SPACE, DELETE, ENTER};
    private static final float[] EDGES = {0, .145f, .26f, .41f, .525f, .695f, .845f, 1};
    final ExpressionPages pages = new ExpressionPages();
    private final KeyboardView view;
    private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float dp;
    private PreludeUi ui;
    private float width, height, header, gridTop, gridBottom, cellW, cellH, segment;
    private float[] tabEdges;
    private String[] tabLabels;
    private String tabLocale;
    private float tabOffset, tabDown, tabViewport;
    private boolean tabTouch;
    private int cols, rows, pressed = NONE, pointer = -1;
    private float visibleOffset;
    private float startX, startY, drag, animationFrom;
    private long animationStart = -1;
    private boolean gridTouch, moved, canHide;
    private final Runnable variants = new Runnable() {
        public void run() {
            if (pressed<0 || pressed>=TAB || moved || !gridTouch || !view.isEmoji() || !pages.showVariants(pressed)) return;
            pressed=NONE;
            pointer=-1;
            view.feedback(null);
            view.announceForAccessibility(I18n.t("选择肤色"));
            view.invalidate();
        }
    };

    ExpressionPanel(KeyboardView view, float dp) { this.view = view; this.dp = dp; }

    void open() {
        cancel();
        pages.open();
        tabLabels=null;
        tabOffset=0;
        view.invalidate();
    }

    void cancel() {
        view.removeCallbacks(variants);
        pressed = NONE;
        pointer = -1;
        drag = animationFrom = visibleOffset = 0;
        animationStart = -1;
        moved = gridTouch = tabTouch = false;
    }

    private void geometry() {
        width = view.getWidth();
        height = view.getHeight();
        header = Math.min(KeyboardSize.BAR * dp, height * .3f);
        segment = Math.min(88 * dp, width * .27f);
        measureTabs();
        float available = Math.max(dp, height - header);
        gridTop = header + Math.min(38 * dp, available * .27f);
        gridBottom = height - Math.min(48 * dp, available * .31f);
        boolean face = pages.kind() == ExpressionPages.KAOMOJI;
        cols = face ? Math.max(2, Math.min(6, (int)(width / (108 * dp))))
                : Math.max(5, Math.min(14, Math.round(width / (44 * dp))));
        rows = Math.max(1, Math.min(4, (int)((gridBottom-gridTop)/((face ? 40 : 34)*dp))));
        cellW = (width - 8 * dp) / cols;
        cellH = (gridBottom-gridTop) / rows;
        pages.capacity(rows * cols);
    }

    // Keep labels readable in narrow, floating and translated layouts. Screen
    // coordinates for painting and hit testing use the exact same scroll offset.
    private void measureTabs() {
        String[] labels=pages.tabs();
        if (labels==tabLabels && tabViewport==width && I18n.current().equals(tabLocale)) return;
        tabLocale=I18n.current();
        if (labels!=tabLabels) tabOffset=0;
        tabViewport=width;
        tabLabels=labels;
        tabEdges=new float[labels.length+1];
        brush.setTypeface(PreludeUi.MEDIUM);
        brush.setTextSize(14*dp);
        for (int i=0;i<labels.length;i++)
            tabEdges[i+1]=tabEdges[i]+Math.max(50*dp,brush.measureText(I18n.t(labels[i]))+22*dp);
        float extra=Math.max(0,width-8*dp-tabEdges[labels.length])/labels.length;
        for (int i=1;i<=labels.length;i++) tabEdges[i]+=i*extra;
        revealTab();
    }

    private float tabRange() { return Math.max(0,tabEdges[tabLabels.length]+8*dp-width); }

    private void revealTab() {
        int i=pages.category();
        float left=tabEdges[i]-12*dp, right=tabEdges[i+1]+20*dp-width;
        tabOffset=Math.max(0,Math.min(tabRange(),Math.max(right,Math.min(left,tabOffset))));
    }

    void draw(Canvas c, PreludeUi theme, boolean showHide, float scale) {
        ui = theme;
        canHide = showHide;
        geometry();
        c.drawColor(ui.keyboard);
        rect.set(width/2-segment, 5*dp, width/2+segment, header-5*dp);
        fill(c, ui.keyFunc, 22);
        for (int i=0; i<2; i++) {
            boolean selected = pages.kind()==i;
            float x = width/2 + (i-1)*segment;
            rect.set(x+3*dp, 8*dp, x+segment-3*dp, header-8*dp);
            if (selected) fill(c, ui.key, 18);
            label(c, i==0 ? "Emoji" : I18n.t("颜文字"), 15, selected ? ui.accent : ui.dim, selected);
        }
        rect.set(5*dp,0,Math.min(58*dp,width/2-segment),header);
        label(c, I18n.current().equals("zh") ? I18n.t("符号") : I18n.t("符号键"), 14, pressed==SYMBOL ? ui.accent : ui.dim, true);
        if (canHide) view.drawBrandIcon(c, "collapse", width-24*dp, header/2, 22, pressed==HIDE ? ui.accent : ui.dim);
        String[] tabs = pages.tabs();
        if (pages.variantsOpen()) {
            rect.set(4*dp,header,width-4*dp,gridTop);
            label(c,I18n.t("选择肤色  ·  点此返回"),14,ui.accent,true);
        }
        for (int i=0; !pages.variantsOpen() && i<tabs.length; i++) {
            boolean active = i==pages.category();
            float l=4*dp+tabEdges[i]-tabOffset, r=4*dp+tabEdges[i+1]-tabOffset;
            if (r<=0 || l>=width) continue;
            rect.set(l+2*dp,header+2*dp,r-2*dp,gridTop-5*dp);
            if (active || pressed==TAB+i) fill(c,ui.tonal,16);
            label(c,I18n.t(tabs[i]),14,active ? ui.onTonal : ui.dim,active);
        }
        if (!pages.variantsOpen() && tabRange()>dp) {
            float track=width-24*dp;
            float thumb=Math.max(24*dp,track*width/(width+tabRange()));
            float start=12*dp+(track-thumb)*tabOffset/tabRange();
            rect.set(start,gridTop-2*dp,start+thumb,gridTop);
            fill(c,PreludeUi.blend(ui.keyboard,ui.dim,.28f),1);
        }
        c.save();
        c.clipRect(0,gridTop,width,gridBottom);
        float remaining=KeyboardMotion.remaining(SystemClock.uptimeMillis(),animationStart,154,scale);
        float offset=drag + remaining*animationFrom;
        visibleOffset=offset;
        paintPage(c,pages.page(),offset);
        if (offset!=0) {
            int neighbor=offset<0 ? 1 : -1;
            paintPage(c,pages.page()+neighbor,offset+neighbor*width);
        }
        c.restore();
        if (remaining>0) view.postInvalidateOnAnimation();
        drawFooter(c);
    }

    private void fill(Canvas c,int color,float radius) {
        brush.setStyle(Paint.Style.FILL);
        brush.setColor(color);
        c.drawRoundRect(rect,radius*dp,radius*dp,brush);
    }

    private void label(Canvas c,String text,float size,int color,boolean bold) {
        brush.setStyle(Paint.Style.FILL);
        brush.setColor(color);
        brush.setTypeface(bold ? PreludeUi.MEDIUM : Typeface.DEFAULT);
        brush.setTextSize(Math.min(size*dp,rect.height()*.74f));
        float w=brush.measureText(text), limit=rect.width()-4*dp;
        if (w>limit && limit>0) brush.setTextSize(brush.getTextSize()*limit/w);
        brush.setTextAlign(Paint.Align.CENTER);
        c.drawText(text,rect.centerX(),rect.centerY()-(brush.ascent()+brush.descent())/2,brush);
    }

    private void paintPage(Canvas c,int page,float offset) {
        if (page<0 || page>=pages.count()) return;
        if (pages.empty()) {
            rect.set(12*dp,gridTop,width-12*dp,gridBottom);
            label(c,pages.category()==0 ? I18n.t("还没有最近使用的内容") : I18n.t("系统字体暂不支持这组表情"),14,ui.dim,false);
            return;
        }
        boolean face=pages.kind()==ExpressionPages.KAOMOJI;
        for (int i=0; i<cols*rows; i++) {
            String text=pages.item(page,i);
            if (text==null) break;
            float x=offset+4*dp+i%cols*cellW, y=gridTop+i/cols*cellH;
            rect.set(x+3*dp,y+3*dp,x+cellW-3*dp,y+cellH-3*dp);
            boolean down=page==pages.page() && pressed==i;
            if (face || down) fill(c,down ? ui.keyPressed : ui.key,12);
            if (face) rect.inset(4*dp,0);
            label(c,text,face ? 16 : 25,ui.text,false);
            if (!face && !pages.variantsOpen() && !Emoji.tones(text).isEmpty()) {
                brush.setColor(ui.dim);
                c.drawCircle(rect.right-2*dp,rect.bottom-2*dp,1.6f*dp,brush);
            }
        }
    }

    private void drawFooter(Canvas c) {
        for (int i=0;i<ACTIONS.length;i++) {
            int key=ACTIONS[i];
            rect.set(EDGES[i]*width+4*dp,gridBottom+4*dp,EDGES[i+1]*width-4*dp,height-5*dp);
            boolean down=pressed==key && key!=NONE;
            if (key==NONE) {
                label(c,(pages.page()+1)+" / "+pages.count(),12,ui.dim,true);
            } else if (key==PREV || key==NEXT) {
                boolean enabled=key==PREV ? pages.page()>0 : pages.page()+1<pages.count();
                if (down && enabled) fill(c,ui.tonal,14);
                float d=(key==PREV ? -4 : 4)*dp, x=rect.centerX(), y=rect.centerY();
                brush.setColor(enabled ? ui.accent : PreludeUi.blend(ui.keyboard,ui.dim,.35f));
                brush.setStrokeWidth(dp*2);
                brush.setStrokeCap(Paint.Cap.ROUND);
                c.drawLine(x-d/2,y-5*dp,x+d/2,y,brush);
                c.drawLine(x-d/2,y+5*dp,x+d/2,y,brush);
            } else {
                fill(c,down ? ui.keyPressed : key==ENTER ? ui.accent : key==SPACE ? ui.key : ui.keyFunc,14);
                if (key==DELETE || key==ENTER) {
                    view.drawBrandIcon(c,key==DELETE ? "backspace" : "enter",rect.centerX(),rect.centerY(),
                            Math.min(22,rect.height()/dp*.76f),key==ENTER && !down ? ui.onAccent : ui.text);
                } else label(c,key==BACK ? I18n.t("返回") : I18n.t("空格"),14,ui.text,true);
            }
        }
    }

    private int hit(float x,float y) {
        if (x<0 || y<0 || x>=width || y>=height) return NONE;
        if (y<header) {
            if (x<width/2-segment) return x<58*dp ? SYMBOL : NONE;
            if (x>width/2+segment) return canHide && x>=width-48*dp ? HIDE : NONE;
            return x<width/2 ? EMOJI : KAOMOJI;
        }
        if (y<gridTop) {
            float point=x+tabOffset-4*dp;
            int tab=0;
            while (tab+1<tabLabels.length && point>=tabEdges[tab+1]) tab++;
            return TAB+tab;
        }
        if (y>=gridBottom) {
            for (int i=0; i<ACTIONS.length;i++) if (x<width*EDGES[i+1]) return ACTIONS[i];
            return NONE;
        }
        int col=(int)Math.floor((x-4*dp)/cellW), row=(int)((y-gridTop)/cellH);
        if (col<0 || col>=cols || row<0 || row>=rows) return NONE;
        int index=row*cols+col;
        return pages.item(pages.page(),index)==null ? NONE : index;
    }

    private void turn(int direction) {
        boolean ok=pages.turn(direction);
        animationFrom=drag+(ok ? direction*width : 0);
        animationStart=SystemClock.uptimeMillis();
        if (ok) view.announceForAccessibility(I18n.t(pages.tabs()[pages.category()]) + " · " + I18n.format("第 %d 页",pages.page()+1));
    }

    private void tap(int key) {
        if (key>=TAB) {
            if (!pages.leaveVariants()) {
                pages.category(key-TAB);
                revealTab();
                view.announceForAccessibility(I18n.t(pages.tabs()[key-TAB]));
            }
        }
        else if (key>=0) {
            String item=pages.item(pages.page(),key);
            if (item!=null) {
                pages.leaveVariants();
                view.expressionKey((pages.kind()==ExpressionPages.EMOJI ? "EMO:" : "KAO:")+item);
            }
        } else switch (key) {
            case SYMBOL: view.showSymbols(); break;
            case HIDE: view.hideKeyboard(); break;
            case EMOJI: pages.select(ExpressionPages.EMOJI); break;
            case KAOMOJI: pages.select(ExpressionPages.KAOMOJI); break;
            case BACK: if (!pages.leaveVariants()) view.hidePanel(); break;
            case PREV: case NEXT: turn(key==PREV ? -1 : 1); break;
            case SPACE: view.expressionKey("SPACE"); break;
            case ENTER: view.expressionKey("ENTER"); break;
        }
    }

    // The same page, category, footer actions and cells used by touch.
    void describe(KeyboardAccess tree, boolean privateField) {
        if (width<=0 || tabEdges==null) return;
        tree.add("symbols", I18n.t("符号"), new RectF(5*dp,0,Math.min(58*dp,width/2-segment),header), activate(SYMBOL));
        if (canHide) tree.add("hide", I18n.t("收起键盘"), new RectF(width-48*dp,0,width,header), activate(HIDE));
        for (int i=0; i<2; i++) {
            float x=width/2+(i-1)*segment;
            tree.add("kind:"+i, i==0 ? "Emoji" : I18n.t("颜文字"), new RectF(x,0,x+segment,header), activate(i==0 ? EMOJI : KAOMOJI));
        }
        if (pages.variantsOpen()) {
            tree.add("variantsBack", I18n.t("返回"), new RectF(0,header,width,gridTop), activate(BACK));
        } else {
            String[] labels=pages.tabs();
            for (int i=0; i<labels.length && i+1<tabEdges.length; i++) {
                float x=4*dp-tabOffset;
                tree.add("tab:"+labels[i], I18n.t(labels[i]), new RectF(x+tabEdges[i],header,x+tabEdges[i+1],gridTop), activate(TAB+i));
            }
        }
        if (visibleOffset==0 && !(privateField && pages.category()==0)) {
            for (int i=0; i<cols*rows; i++) {
                String item=pages.item(pages.page(),i);
                if (item==null) break;
                float x=4*dp+i%cols*cellW, y=gridTop+i/cols*cellH;
                tree.add("expression:"+item, item, new RectF(x,y,x+cellW,y+cellH), activate(i));
            }
        }
        String[] labels={"返回","上一页","","下一页","空格","删除","回车"};
        for (int i=0; i<ACTIONS.length; i++) {
            int key=ACTIONS[i];
            if (key==NONE || key==PREV && pages.page()==0 || key==NEXT && pages.page()+1>=pages.count()) continue;
            tree.add("footer:"+key, I18n.t(labels[i]), new RectF(EDGES[i]*width,gridBottom,EDGES[i+1]*width,height),activate(key));
        }
    }

    private Runnable activate(int key) {
        return new Runnable() {
            public void run() {
                if (key==DELETE) view.expressionKey("DEL");
                else tap(key);
                view.invalidate();
            }
        };
    }

    boolean touch(MotionEvent event) {
        int action=event.getActionMasked();
        if (action==MotionEvent.ACTION_CANCEL || event.getPointerCount()>1) {
            cancel();
            view.invalidate();
            return true;
        }
        float x=event.getX(),y=event.getY();
        if (action==MotionEvent.ACTION_DOWN) {
            // 翻页没停稳时可继续滑动，但不能点中即将滑入手指下方的另一个表情。
            float before=visibleOffset;
            cancel();
            geometry();
            pointer=event.getPointerId(0);
            startX=x; startY=y;
            gridTouch=y>=gridTop && y<gridBottom;
            tabTouch=y>=header && y<gridTop && !pages.variantsOpen();
            tabDown=tabOffset;
            pressed=hit(x,y);
            if (gridTouch && before!=0 && pressed!=hit(x-before,y)) pressed=NONE;
            if (gridTouch && pressed>=0 && pages.kind()==ExpressionPages.EMOJI && !pages.variantsOpen())
                view.postDelayed(variants,400);
            if (pressed==DELETE) {
                view.feedback("DEL");
                view.startDelete(pointer,x,y);
            }
        } else if (pointer==event.getPointerId(0)) {
            float dx=x-startX,dy=y-startY;
            if (Math.max(Math.abs(dx),Math.abs(dy))>8*dp) {
                moved=true;
                view.removeCallbacks(variants);
                pressed=NONE;
                if (tabTouch && Math.abs(dx)>Math.abs(dy)) tabOffset=Math.max(0,Math.min(tabRange(),tabDown-dx));
                if (gridTouch && Math.abs(dx)>Math.abs(dy)) {
                    boolean edge=dx>0 ? pages.page()==0 : pages.page()+1==pages.count();
                    drag=edge ? dx*.16f : dx;
                }
            }
            if (action==MotionEvent.ACTION_UP) {
                view.removeCallbacks(variants);
                if (Math.abs(drag)>Math.min(48*dp,width*.18f)) turn(drag<0 ? 1 : -1);
                else if (drag!=0) turn(0);
                else if (!moved && pressed!=NONE && pressed!=DELETE && hit(x,y)==pressed) {
                    view.feedback(null);
                    tap(pressed);
                }
                pressed=NONE;
                pointer=-1;
                drag=0;
            }
        }
        view.invalidate();
        return true;
    }
}
