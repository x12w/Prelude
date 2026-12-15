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

    // The shared preset reserves one optional key immediately to the left of SPACE.
    // Preserve insertion order as well as geometry so toggling it is lossless in the editor.
    private static boolean replaceSlot(KeyboardLayout page,String from,String to) {
        if (!"qwerty".equals(page.mode) || page.cells.containsKey(to)) return false;
        int y=page.height()-KeyboardLayout.ROW;
        if (!new Box(378,y,108,100).equals(page.cells.get(from))
                || !new Box(486,y,216,100).equals(page.cells.get("SPACE"))) return false;
        java.util.LinkedHashMap<String,Box> before=new java.util.LinkedHashMap<>(page.cells);
        page.cells.clear();
        for (java.util.Map.Entry<String,Box> entry:before.entrySet())
            page.cells.put(from.equals(entry.getKey()) ? to : entry.getKey(),entry.getValue());
        return true;
    }

    // Only rejoin complete matching edges. Never move unrelated custom keys.
    static void remove(KeyboardLayout page) {
        if (replaceSlot(page,"SEP","EMOJI")) return;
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
        if (position==1 && replaceSlot(next,"EMOJI","SEP")) {
            page.cells.clear();
            page.cells.putAll(next.cells);
            return true;
        }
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
