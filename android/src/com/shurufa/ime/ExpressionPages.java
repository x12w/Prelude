package com.shurufa.ime;

import java.util.HashSet;
import java.util.List;
import java.util.ArrayList;

/** 只维护分页和选择状态，绘制与命中均按同一页的下标取值。 */
final class ExpressionPages {
    static final int EMOJI = 0, KAOMOJI = 1;
    private static final String[] EMPTY = {};
    private final String[][] visible = new String[Emoji.CATS.length][];
    private final String[][] recent = {EMPTY, EMPTY};
    private final int[] category = {1, 1}, page = {0, 0};
    private int kind;
    private int returnPage=-1;
    private String[][] catalog;
    private final int[] capacity = {1, 1};
    private String[] items = EMPTY;

    int kind() { return kind; }
    int category() { return category[kind]; }
    int page() { return page[kind]; }
    int count() { return Math.max(1, (items.length + capacity[kind] - 1) / capacity[kind]); }
    String[] tabs() { return kind == EMOJI ? Emoji.TABS : Kaomoji.TABS; }
    boolean empty() { return items.length == 0; }

    void setRecent(int type, List<String> entries) {
        recent[type] = entries == null ? EMPTY : entries.toArray(new String[0]);
        // 不在用户手指下重排“最近”。清空和隐私切换必须立即生效。
        if (kind == type && category() == 0 && recent[type].length == 0) load();
    }

    void open() {
        returnPage=-1;
        if (catalog!=Emoji.CATS) {
            catalog=Emoji.CATS;
            java.util.Arrays.fill(visible,null);
        }
        for (int type = 0; type < 2; type++) {
            category[type] = recent[type].length > 0 ? 0 : 1;
            page[type] = 0;
        }
        kind = EMOJI;
        load();
    }

    void select(int type) {
        if (type != EMOJI && type != KAOMOJI || type == kind) return;
        leaveVariants();
        kind = type;
        load();
    }

    void category(int tab) {
        if (tab < 0 || tab >= tabs().length) return;
        returnPage=-1;
        category[kind] = tab;
        page[kind] = 0;
        load();
    }

    boolean variantsOpen() { return returnPage>=0; }

    boolean showVariants(int slot) {
        if (kind!=EMOJI || variantsOpen()) return false;
        String base=item(page(),slot);
        if (base==null) return false;
        List<String> options=new ArrayList<>();
        for (String e : Emoji.tones(base)) if (Emoji.canShow(e)) options.add(e);
        if (options.size()<2) return false;
        returnPage=page();
        page[kind]=0;
        items=options.toArray(new String[0]);
        return true;
    }

    boolean leaveVariants() {
        if (!variantsOpen()) return false;
        page[kind]=returnPage;
        returnPage=-1;
        load();
        return true;
    }

    private void load() {
        returnPage=-1;
        int tab = category();
        if (tab == 0) items = recent[kind];
        else if (kind == KAOMOJI) items = Kaomoji.CATS[tab];
        else {
            if (visible[tab] == null) {
                ArrayList<String> list = new ArrayList<>();
                HashSet<String> seen = new HashSet<>();
                for (String e : Emoji.CATS[tab]) {
                    if (Emoji.canShow(e) && seen.add(Emoji.key(e))) list.add(e);
                }
                visible[tab] = list.toArray(new String[0]);
            }
            items = visible[tab];
        }
        page[kind] = Math.min(page[kind], count()-1);
    }

    void capacity(int slots) {
        if (capacity[kind] == slots || slots <= 0) return;
        int first = page() * capacity[kind];
        capacity[kind] = slots;
        page[kind] = Math.min(first / slots, count()-1);
    }

    boolean turn(int direction) {
        int next = page() + direction;
        if (next < 0 || next >= count() || Math.abs(direction) != 1) return false;
        page[kind] = next;
        return true;
    }

    String item(int pageNumber, int index) {
        if (pageNumber < 0 || pageNumber >= count() || index < 0 || index >= capacity[kind]) return null;
        int offset = pageNumber * capacity[kind] + index;
        return offset < items.length ? items[offset] : null;
    }
}
