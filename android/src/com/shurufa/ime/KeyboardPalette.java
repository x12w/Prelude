package com.shurufa.ime;

import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** An in-window parts drawer. No system drag data or clipboard traffic. */
final class KeyboardPalette extends LinearLayout {
    interface Host {
        void closePalette();
        void usePart(KeyboardLibrary.Item item,KeyboardLayout drop);
        void commitEdit(KeyboardLayout next);
        void hint(String text);
    }

    private final PreludeUi ui;
    private final Host host;
    private final KeyboardCanvas canvas;
    private final TextView help;
    private final HorizontalScrollView groups;
    private final LinearLayout categories,grid;
    private final ScrollView list;
    private KeyboardLayout page;
    private KeyboardLibrary library;
    private List<String> selection;
    private Drag active;
    private String section="功能键";
    private int widthDp;
    private boolean tiny;

    KeyboardPalette(PreludeUi ui,Host host,KeyboardCanvas canvas) {
        super(ui.ctx);
        this.ui=ui;
        this.host=host;
        this.canvas=canvas;
        setTag("layout.library");
        setOrientation(VERTICAL);
        setBackground(ui.round(ui.card,21));
        setPadding(ui.px(8),0,ui.px(8),ui.px(3));
        LinearLayout top=new LinearLayout(ui.ctx);
        top.setGravity(Gravity.CENTER_VERTICAL);
        help=ui.label("",13,ui.dim,false);
        ui.fitLines(help,10,13,2);
        help.setPadding(ui.px(6),0,0,0);
        top.addView(help,new LayoutParams(0,-2,1));
        ImageView close=ui.icon(R.drawable.ic_close,ui.dim,19);
        int pad=ui.px(11);
        close.setPadding(pad,pad,pad,pad);
        close.setTag("library.close");
        close.setContentDescription(I18n.t("关闭按键库"));
        close.setBackground(ui.ripple(null));
        close.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { host.closePalette(); } });
        top.addView(close,new LayoutParams(ui.px(42),ui.px(42)));
        addView(top);
        groups=new HorizontalScrollView(ui.ctx);
        groups.setHorizontalScrollBarEnabled(false);
        groups.setHorizontalFadingEdgeEnabled(true);
        groups.setFadingEdgeLength(ui.px(7));
        categories=new LinearLayout(ui.ctx);
        groups.addView(categories);
        addView(groups,new LayoutParams(-1,ui.px(42)));
        list=new ScrollView(ui.ctx);
        list.setVerticalScrollBarEnabled(true);
        list.setClipToPadding(false);
        grid=new LinearLayout(ui.ctx);
        grid.setOrientation(VERTICAL);
        list.addView(grid);
        addView(list,new LayoutParams(-1,0,1));
    }

    String section() { return section; }
    void restore(String name) { if (name!=null) section=name; }

    void bind(KeyboardLayout next,List<String> selected,int width,boolean shortWindow) {
        if (active!=null) cancel();
        boolean reset=page==null || !page.mode.equals(next.mode);
        boolean resized=widthDp!=width || tiny!=shortWindow;
        page=next;
        widthDp=width;
        tiny=shortWindow;
        selection=selected;
        library=new KeyboardLibrary(page);
        if (!library.sections.containsKey(section)) section="功能键";
        if (reset || resized) {
            getChildAt(0).setVisibility(tiny ? GONE : VISIBLE);
            tabs();
        }
        populate(reset);
    }

    private void tabs() {
        categories.removeAllViews();
        List<String> names=new ArrayList<>(library.sections.keySet());
        names.remove("模块");
        names.add(1,"模块");
        for (String name:names) {
            boolean current=section.equals(name);
            boolean brief=I18n.current().equals("zh") && (widthDp<326 || getResources().getConfiguration().fontScale>1.12f);
            TextView button=ui.label(brief ? name.substring(0,Math.min(2,name.length())) : I18n.t(name),
                    brief ? 12 : 13,current?ui.onTonal:ui.dim,true);
            button.setContentDescription(I18n.t(name));
            button.setTag("library.section."+name);
            button.setSelected(current);
            button.setBackground(ui.ripple(current?ui.round(ui.tonal,18):null));
            button.setGravity(Gravity.CENTER);
            int padding=ui.px(brief ? 5 : I18n.current().equals("zh") && widthDp>=310 && widthDp<384 ? 7 : 10);
            button.setPadding(padding,0,padding,0);
            button.setSingleLine(true);
            button.setMinWidth(ui.px(44));
            button.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { section=name; tabs(); populate(true); } });
            LayoutParams lp=new LayoutParams(-2,ui.px(38));
            lp.setMargins(0,ui.px(2),ui.px(2),ui.px(2));
            categories.addView(button,lp);
            if (current) button.post(new Runnable() { public void run() {
                if (button.getParent()!=categories) return;
                if (button.getLeft()<groups.getScrollX()) groups.scrollTo(button.getLeft(),0);
                else if (button.getRight()>groups.getScrollX()+groups.getWidth())
                    groups.scrollTo(button.getRight()-groups.getWidth(),0);
            } });
        }
    }

    private void populate(boolean reset) {
        int old=reset ? 0 : list.getScrollY();
        grid.removeAllViews();
        List<KeyboardLibrary.Item> items=library.sections.get(section);
        boolean compactLabels=section.equals("字母键") || section.equals("数字") || section.equals("符号");
        int preferred=compactLabels ? 49 : section.equals("模块") ? 105 : 78;
        if (!I18n.current().equals("zh") && !compactLabels) preferred+=18;
        int cols=Math.max(2,Math.min(compactLabels?10:6,(widthDp-12)/preferred));
        LinearLayout line=null;
        for (int i=0;i<items.size();i++) {
            if (i%cols==0) {
                line=new LinearLayout(ui.ctx);
                grid.addView(line,new LayoutParams(-1,-2));
            }
            KeyboardLibrary.Item item=items.get(i);
            boolean present=!item.blank() && item.missing(page).isEmpty();
            boolean selected=present && selection.size()==item.keys.size() && selection.containsAll(item.keys);
            int color=selected ? ui.onAccent : present ? ui.text : ui.onTonal;
            String id=item.blank() ? "" : item.keys.get(0);
            String title=I18n.status(item.title);
            String label=!item.module && KeyboardSymbols.shortcut(id) ? page.symbols.get(id,KeyboardSymbols.TAP) : title;
            if (compactLabels && !item.module && id.length()==1) label=page.label(id);
            FrameLayout tile=new FrameLayout(ui.ctx);
            tile.setBackground(ui.ripple(ui.round(selected ? ui.accent : present ? ui.field : ui.tonal,13)));
            tile.setTag(item.module ? "library.module."+item.title : "library.key."+id);
            tile.setContentDescription(title+" · "+I18n.t(present ? "已放置" : "添加按键或模块"));
            tile.setSelected(selected);
            TextView name=ui.label(label,compactLabels ? 16 : 14,color,true);
            name.setGravity(Gravity.CENTER);
            ui.fitLines(name,10,compactLabels ? 16 : 14,compactLabels?1:2);
            name.setPadding(ui.px(4),ui.px(5),ui.px(4),ui.px(2));
            tile.addView(name,new FrameLayout.LayoutParams(-1,-1));
            ImageView state=ui.icon(present ? R.drawable.ic_ok : R.drawable.ic_layout_add,
                    selected?ui.onAccent:present?ui.dim:ui.accent,11);
            FrameLayout.LayoutParams mark=new FrameLayout.LayoutParams(ui.px(11),ui.px(11),Gravity.TOP|Gravity.END);
            mark.setMargins(0,ui.px(2),ui.px(3),0);
            tile.addView(state,mark);
            tile.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { host.usePart(item,null); } });
            tile.setOnTouchListener(new Drag(item,label,tile));
            LayoutParams cell=new LayoutParams(0,ui.px(tiny ? 43 : 49),1);
            int gap=ui.px(3);
            cell.setMargins(gap,gap,gap,gap);
            line.addView(tile,cell);
        }
        if (line!=null) while (line.getChildCount()<cols) {
            LayoutParams lp=new LayoutParams(0,1,1);
            lp.leftMargin=lp.rightMargin=ui.px(3);
            line.addView(new View(ui.ctx),lp);
        }
        if ("模块".equals(section)) {
            KeyboardLayout compact=KeyboardEdit.withoutEmptyRows(page);
            if (compact!=null) {
                TextView close=ui.pillButton(I18n.t("收起空白行"),2,new View.OnClickListener() {
                    public void onClick(View v) { host.commitEdit(compact); }
                });
                close.setTag("library.collapse");
                ui.fitLines(close,11,14,2);
                LayoutParams lp=new LayoutParams(-1,-2);
                lp.setMargins(ui.px(3),ui.px(5),ui.px(3),ui.px(4));
                grid.addView(close,lp);
            }
        }
        message(null);
        PreludeUi.restoreScroll(list,old);
    }

    private void message(String status) {
        boolean compact=widthDp<330 || getResources().getConfiguration().fontScale>1.13f;
        help.setText(status==null ? I18n.t(compact ? "长按拖动，轻点选择" : "轻点添加或选中，长按拖到键盘") : status);
        help.setTextColor(status==null ? ui.dim : ui.accent);
    }

    void cancel() { if (active!=null) active.finish(); }

    @Override protected void onDetachedFromWindow() {
        cancel();
        super.onDetachedFromWindow();
    }

    private final class Drag implements OnTouchListener,Runnable {
        final KeyboardLibrary.Item item;
        final String label;
        final View tile;
        final int[] origin=new int[2];
        final int slop=ViewConfiguration.get(getContext()).getScaledTouchSlop();
        int pointer;
        float x,y;
        TextView ghost;
        ViewGroup root;
        Drag(KeyboardLibrary.Item item,String label,View tile) {
            this.item=item;
            this.label=label;
            this.tile=tile;
        }

        @Override public void run() {
            if (active!=this || !tile.isAttachedToWindow()) return;
            tile.getParent().requestDisallowInterceptTouchEvent(true);
            tile.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            tile.setAlpha(.5f);
            root=(ViewGroup)getRootView();
            root.getLocationOnScreen(origin);
            ghost=ui.label(label,15,ui.onAccent,true);
            ghost.setGravity(Gravity.CENTER);
            ghost.setBackground(ui.round(ui.accent,14));
            ghost.setPadding(ui.px(9),0,ui.px(9),0);
            ui.fitLines(ghost,10,15,2);
            int width=Math.max(ui.px(55),Math.min(ui.px(132),tile.getWidth()));
            int height=ui.px(44);
            ghost.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height,MeasureSpec.EXACTLY));
            ghost.layout(0,0,width,height);
            root.getOverlay().add(ghost);
            move(x,y);
        }

        private KeyboardLayout move(float x,float y) {
            ghost.setX(Math.max(0,Math.min(root.getWidth()-ghost.getWidth(),x-origin[0]-ghost.getWidth()/2f)));
            ghost.setY(Math.max(0,y-origin[1]-ghost.getHeight()-ui.px(12)));
            KeyboardLayout result=canvas.drag(item,x,y);
            boolean bad=canvas.overBoard() && result==null;
            message(I18n.t(bad ? "此处空间不足" : result!=null ? "松开放置" : "拖到键盘上，移出取消"));
            if (bad) help.setTextColor(ui.danger);
            return result;
        }

        void finish() {
            tile.removeCallbacks(this);
            tile.setPressed(false);
            tile.setAlpha(1);
            if (ghost!=null) {
                root.getOverlay().remove(ghost);
                ghost=null;
                if (tile.getParent()!=null) tile.getParent().requestDisallowInterceptTouchEvent(false);
                canvas.cancel();
                message(null);
            }
            active=null;
        }

        @Override public boolean onTouch(View v,MotionEvent e) {
            int what=e.getActionMasked();
            if (what==MotionEvent.ACTION_DOWN) {
                cancel();
                active=this;
                pointer=e.getPointerId(0);
                x=e.getRawX(); y=e.getRawY();
                tile.setPressed(true);
                tile.postDelayed(this,230);
                return true;
            }
            if (active!=this) return true;
            if (what==MotionEvent.ACTION_CANCEL || what==MotionEvent.ACTION_POINTER_DOWN ||
                    e.getPointerId(0)!=pointer) { finish(); return true; }
            if (ghost==null && Math.hypot(e.getRawX()-x,e.getRawY()-y)>slop) { finish(); return true; }
            if (what==MotionEvent.ACTION_MOVE && ghost!=null) move(e.getRawX(),e.getRawY());
            if (what==MotionEvent.ACTION_UP) {
                boolean tap=ghost==null;
                KeyboardLayout next=tap ? null : move(e.getRawX(),e.getRawY());
                boolean failed=!tap && next==null && canvas.overBoard();
                finish();
                if (tap) tile.performClick();
                else if (next!=null) host.usePart(item,next);
                else if (failed) host.hint(I18n.t("此处空间不足"));
            }
            return true;
        }
    }
}
