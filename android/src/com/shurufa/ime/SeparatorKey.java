package com.shurufa.ime;

import static com.shurufa.ime.KeyboardLayout.Box;

/** A normal, editable cell on the full keyboard. Nine keys reuses the movable 1 cell. */
final class SeparatorKey {
    private static final String[] FULL = {"关闭", "空格左侧", "空格右侧", "大写右侧"};
    private static final String[] NINE = {"关闭，轻点输入 1", "启用，轻点分词"};
    private static final String[] NEIGHBOURS = {"SPACE","SHIFT","DEL"};
    static boolean supported(String mode) { return mode.equals("qwerty") || mode.equals("t9"); }
    static String[] choices(KeyboardLayout page) { return page.mode.equals("t9") ? NINE : FULL; }

    static int position(KeyboardLayout page) {
        if (page.mode.equals("t9")) return page.digitOne ? 0 : 1;
        Box sep=page.cells.get("SEP");
        if (sep==null) return 0;
        Box space=page.cells.get("SPACE"), shift=page.cells.get("SHIFT");
        if (aligned(sep,space)) return sep.x<space.x ? 1 : 2;
        if (aligned(sep,shift) && sep.x>shift.x) return 3;
        return -1;
    }

    static String summary(KeyboardLayout page) {
        int selected=position(page);
        if (page.mode.equals("t9")) return page.digitOne ? "关闭" : "1 键";
        return selected<0 ? "自定位置" : FULL[selected];
    }

    private static boolean aligned(Box a, Box b) {
        return b!=null && a.y==b.y && a.h==b.h && (a.right()==b.x || b.right()==a.x);
    }

    // A separator deliberately splits a key rather than moving its neighbours.
    // Compare the shared space-bar footprint, not the optional split itself.
    static Box spaceFootprint(KeyboardLayout page) {
        Box space=page.cells.get("SPACE"), sep=page.cells.get("SEP");
        return sep!=null && aligned(sep,space) ? space.union(sep) : space;
    }

    // Only rejoin complete matching edges. Never move unrelated custom keys.
    static void remove(KeyboardLayout page) {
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
        if (!supported(page.mode) || position<0 || position>=choices(page).length) return false;
        if (page.mode.equals("t9")) {
            page.digitOne=position==0;
            return true;
        }
        if (position==0) { remove(page); return true; }
        KeyboardLayout next=new KeyboardLayout(page);
        remove(next);
        String anchor=position==3 ? "SHIFT" : "SPACE";
        Box box=next.cells.get(anchor);
        if (box==null) return false;
        int width=Math.min(108,Math.min(box.w/2,box.w-KeyboardLayout.minW(anchor)));
        if (width<KeyboardLayout.minW("SEP")) return false;
        boolean left=position==1;
        next.cells.put("SEP",new Box(left?box.x:box.right()-width,box.y,width,box.h));
        next.cells.put(anchor,new Box(left?box.x+width:box.x,box.y,box.w-width,box.h));
        if (next.geometryProblem()!=null) return false;
        page.cells.clear();
        page.cells.putAll(next.cells);
        return true;
    }

    private SeparatorKey() { }
}
