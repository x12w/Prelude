package com.shurufa.ime;

import static com.shurufa.ime.KeyboardLayout.Box;

/** Both pinyin layouts support a separate movable key. Nine keys can also use 1. */
final class SeparatorKey {
    private static final String[] FULL = {"关闭", "空格左侧", "空格右侧", "大写右侧"};
    private static final String[] NINE = {"关闭，轻点输入 1", "启用，轻点分词", "独立分词键"};
    private static final String[] NEIGHBOURS = {"SPACE","SHIFT","DEL"};
    static boolean supported(String mode) { return mode.equals("qwerty") || mode.equals("t9"); }
    static String[] choices(KeyboardLayout page) { return page.mode.equals("t9") ? NINE : FULL; }

    static int position(KeyboardLayout page) {
        if (page.mode.equals("t9")) return page.cells.containsKey("SEP") ? 2 : page.digitOne ? 0 : 1;
        Box sep=page.cells.get("SEP");
        if (sep==null) return 0;
        Box space=page.cells.get("SPACE"), shift=page.cells.get("SHIFT");
        if (aligned(sep,space)) return sep.x<space.x ? 1 : 2;
        if (aligned(sep,shift) && sep.x>shift.x) return 3;
        return -1;
    }

    static String summary(KeyboardLayout page) {
        int selected=position(page);
        if (page.mode.equals("t9")) return selected==2 ? "独立分词键" : page.digitOne ? "关闭" : "1 键";
        return selected<0 ? "自定位置" : FULL[selected];
    }

    private static boolean aligned(Box a, Box b) {
        return b!=null && a.y==b.y && a.h==b.h && (a.right()==b.x || b.right()==a.x);
    }

    // Compare the shared space-bar footprint, not the optional split itself.
    static Box spaceFootprint(KeyboardLayout page) {
        Box space=page.cells.get("SPACE"), sep=page.cells.get("SEP");
        return sep!=null && aligned(sep,space) ? space.union(sep) : space;
    }

    // The standard row shares the extra key across all ten targets. Recognise
    // geometry, not letter order, so swapping two letters survives both migration
    // and removal. A hand-resized row must never be replaced with a stock layout.
    private static boolean standardRow(KeyboardLayout page, int shiftWidth, int splitWidth,
                                       int letterWidth, int deleteWidth) {
        Box shift=page.cells.get("SHIFT");
        if (shift==null || shift.x!=0 || shift.w!=shiftWidth) return false;
        int y=shift.y, h=shift.h;
        if (splitWidth>0 && !new Box(shiftWidth,y,splitWidth,h).equals(page.cells.get("SEP"))) return false;
        if (!new Box(KeyboardLayout.WIDTH-deleteWidth,y,deleteWidth,h).equals(page.cells.get("DEL"))) return false;
        for (int i=0;i<7;i++) {
            int x=shiftWidth+splitWidth+i*letterWidth;
            String key=page.at(x,y);
            if (key==null || !new Box(x,y,letterWidth,h).equals(page.cells.get(key))) return false;
        }
        return true;
    }

    private static void arrange(KeyboardLayout page, boolean split) {
        Box old=page.cells.get("SHIFT");
        int y=old.y,h=old.h, start=old.w, step=108;
        if (page.cells.containsKey("SEP")) {
            start+=page.cells.get("SEP").w;
            step=(page.cells.get("DEL").x-start)/7;
        }
        String[] ids=new String[7];
        for (int i=0;i<ids.length;i++) ids[i]=page.at(start+i*step,y);
        page.cells.put("SHIFT",new Box(0,y,split?128:162,h));
        if (split) page.cells.put("SEP",new Box(128,y,112,h));
        else page.cells.remove("SEP");
        int x=split?240:162, w=split?100:108;
        for (String id:ids) {
            page.cells.put(id,new Box(x,y,w,h));
            x+=w;
        }
        page.cells.put("DEL",new Box(x,y,KeyboardLayout.WIDTH-x,h));
    }

    static void upgrade(KeyboardLayout page) {
        if (page.mode.equals("qwerty") && standardRow(page,81,81,108,162)) arrange(page,true);
    }

    // Only rejoin complete matching edges. Never move unrelated custom keys.
    static void remove(KeyboardLayout page) {
        if (standardRow(page,128,112,100,140)) {
            arrange(page,false);
            return;
        }
        Box sep=page.cells.remove("SEP");
        if (sep==null) return;
        for (String id : NEIGHBOURS) {
            Box b=page.cells.get(id);
            if (aligned(sep,b)) {
                page.cells.put(id,b.union(sep));
                return;
            }
        }
    }

    static boolean place(KeyboardLayout page, int position) {
        return place(page,position,KeyboardFit.reference(page));
    }

    static boolean place(KeyboardLayout page,int position,KeyboardFit fit) {
        if (!supported(page.mode) || position<0 || position>=choices(page).length) return false;
        if (page.mode.equals("t9") && position<2) {
            remove(page);
            page.digitOne=position==0;
            return true;
        }
        if (position==0) { remove(page); return true; }
        KeyboardLayout next=new KeyboardLayout(page);
        remove(next);
        String anchor=position==3 ? "SHIFT" : "SPACE";
        Box box=next.cells.get(anchor);
        if (box==null) return false;
        if (position==3 && standardRow(next,162,0,108,162)) {
            arrange(next,true);
        } else if (position!=3 && box.w>=108+184) {
            boolean left=position==1;
            next.cells.put("SEP",new Box(left?box.x:box.right()-108,box.y,108,box.h));
            next.cells.put(anchor,new Box(left?box.x+108:box.x,box.y,box.w-108,box.h));
        } else {
            // A custom row may need space from more than one neighbour.
            next=KeyboardPacking.insert(next,"SEP",anchor,position==1,fit);
            if (next==null) return false;
        }
        if (next.geometryProblem()!=null) return false;
        page.cells.clear();
        page.cells.putAll(next.cells);
        return true;
    }

    private SeparatorKey() { }
}
