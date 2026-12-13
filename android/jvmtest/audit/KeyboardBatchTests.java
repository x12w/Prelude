package com.shurufa.ime;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static com.shurufa.ime.PredictionProbe.check;
import static com.shurufa.ime.KeyboardEdit.*;
import static com.shurufa.ime.KeyboardLayout.*;

/** 满排、错列、跨行和带空白的键盘都使用实际画布约束。 */
final class KeyboardBatchTests {
    private static List<String> keys(String... ids) { return Arrays.asList(ids); }

    private static void packed() {
        for (String mode : new String[]{"qwerty", "english", "wubi"}) {
            KeyboardLayout q = new KeyboardLayout(mode);
            String initial = q.encode();
            for (String key : keys("q", "e", "p")) {
                KeyboardLayout wide = resize(q, keys(key), 180, 100);
                KeyboardLayout narrow = resize(q, keys(key), 90, 100);
                check(wide != null && narrow != null, "adjust both edges and center "+mode);
                int x = 0;
                for (String id : line(q, "q", false)) {
                    Box b = wide.cells.get(id);
                    check(b.x == x && b.w == (id.equals(key) ? 180 : 100), "all 9 peers share growth "+id);
                    x += b.w;
                    check(narrow.cells.get(id).w == (id.equals(key) ? 90 : 110), "all peers fill freed space "+id);
                }
                check(x == WIDTH && resize(wide, keys(key), 108, 100).standard(), "reversible full row "+key);
                check(resize(q, keys(key), 361, 100) == null && sizeLimit(q, keys(key), false) == 360,
                        "tight limit when every other key reaches its minimum");
                KeyboardLayout max = resizeToFit(q, keys(key), 1000, 100);
                check(max.cells.get(key).w == 360 && max.problem() == null, "clamp beyond available space");
            }
            KeyboardLayout row = resize(q, select(q, "e", true), WIDTH, 124);
            for (String id : q.cells.keySet()) {
                Box b = row.cells.get(id), prev = q.cells.get(id);
                check(b.x == prev.x && b.w == prev.w && b.h == (prev.y == 0 ? 124 : 92),
                        "all lower rows share the change "+id);
            }
            KeyboardLayout column = resize(q, keys("q"), 108, 124);
            for (String id : keys("a", "SHIFT", "LANG"))
                check(column.cells.get(id).h == 92, "staggered keys share height "+id);
            check(q.encode().equals(initial) && q.standard(), "source untouched through previews");
            List<String> triple = keys("q","w","e");
            KeyboardLayout changed = sizeEach(q, triple, 150, false);
            for (String id : line(q,"q",false))
                check(changed.cells.get(id).w == (triple.contains(id) ? 150 : 90), "size each "+id);
            check(sizeLimit(q, triple, false) == 173 && sizeEach(q, triple, 174, false) == null,
                    "all three respect the smallest remaining widths");
            check(line(q,"q",false).size() == 10 && line(q,"q",true).equals(keys("q","a","SHIFT","LANG")),
                    "row and column follow touch geometry");
            check(line(q, "missing", true).isEmpty() && sizeLimit(q, keys(), false) == 0,
                    "no stale selection after removal");
            check(sizeLimit(q, new ArrayList<>(q.cells.keySet()), false) == 0,
                    "cannot force space bar and all letter keys to an impossible width");
            KeyboardLayout swapped = swapBatch(q, triple, "w", "y");
            check(swapped != null && swapped.at(54, 50).equals("t") && swapped.at(594,50).equals("w")
                    && swapped.at(702,50).equals("e") && swapped.problem() == null, "translate and exchange by hit key");
            KeyboardLayout shifted = swapBatch(q, triple, "w", "e");
            check(shifted != null && "r".equals(shifted.at(54,50)) && "q".equals(shifted.at(162,50))
                    && "e".equals(shifted.at(378,50)), "shift a selection one position");
            check(swapBatch(shifted, triple, "w", "q").standard(), "shift back to original");
            KeyboardLayout two = swapBatch(q, keys("w","e","q"), "q", "e");
            check("r".equals(two.at(54,50)) && "t".equals(two.at(162,50)), "keep displaced keys in order");
            check(swapBatch(q,triple,"w","p") == null && swapBatch(q,keys("a","absent"),"a","d") == null,
                    "off-canvas or stale batch swap rejected");
        }
        KeyboardLayout nine = new KeyboardLayout("t9");
        List<String> pad = select(nine,"T5",true);
        KeyboardLayout expanded = resize(nine,pad,660,300);
        for (String id : pad) check(expanded.cells.get(id).w == 220,"square grid proportion "+id);
        for (String id : keys(RAIL, "DEL", "CLEAR", "ENTER"))
            check(expanded.cells.get(id).w == 210, "both sides share pad growth "+id);
        check(expanded.cells.get("ENTER").equals(new Box(870,200,210,200))
                && expanded.cells.get("SPACE").right() == 870 && expanded.problem() == null,
                "bottom line and tall return key stay connected");
        check(line(nine, "T8", false).equals(keys(RAIL,"T7","T8","T9","ENTER"))
                && line(nine, "T5", true).equals(keys("T2","T5","T8","SPACE")), "span keys in quick selection");
        KeyboardLayout hand = new KeyboardLayout("hand");
        KeyboardLayout writing = resize(hand,keys(PAD),800,400);
        check(writing.cells.get("CLEAR").w == 280 && writing.cells.get("DEL").w == 280,
                "shared edge across the writing pad");
        KeyboardLayout full = new KeyboardLayout("fullhand");
        check(sizeLimit(full,keys("DEL","LANG"),true) == 100, "single row height limit");
    }

    private static void alignment() {
        List<String> column = keys("q","a","z");
        KeyboardLayout q = new KeyboardLayout("qwerty");
        for (Align how : new Align[]{Align.LEFT, Align.CENTER_X, Align.RIGHT}) {
            KeyboardLayout out = align(q, column, how);
            check(out != null && out.problem() == null, "feasible cross-row alignment "+how);
            int x = out.cells.get("q").x;
            check(x == out.cells.get("z").x && x == out.cells.get("a").x && x >= minW("SHIFT"),
                    "common feasible edge accounts for shift "+how);
            check(align(out,column,how).cells.equals(out.cells), "repeat alignment is stable "+how);
        }
        check(align(q,keys("q","w"),Align.LEFT) == null && align(q,column,Align.TOP) == null,
                "cannot overlap same row or column");
        check(align(q,keys("q"),Align.RIGHT) == null && align(q,keys("q","p"),Align.EVEN_X) == null,
                "minimum selection for align and distribute");
        check(align(q,keys("q","absent"),Align.BOTH) == null && q.standard(), "ignore stale ids");

        // 一个带空白的草稿，能明确区分边缘、中心和平均间隙的位置。
        KeyboardLayout free = new KeyboardLayout("qwerty");
        free.cells.clear();
        free.cells.put("q",new Box(20,10,100,70));
        free.cells.put("w",new Box(190,25,120,85));
        free.cells.put("e",new Box(500,40,140,100));
        List<String> row = keys("e","q","w");
        for (Align how : new Align[]{Align.TOP, Align.CENTER_Y, Align.BOTTOM}) {
            KeyboardLayout out = align(free,row,how);
            check(out != null && out.geometryProblem() == null, "row alignment "+how);
            for (String id : row) {
                Box b = out.cells.get(id);
                check(how == Align.TOP ? b.y == 10 : how == Align.BOTTOM ? b.bottom() == 140 :
                        Math.abs(b.y*2+b.h-150) <= 1, "align unequal key heights "+how);
                check(b.x == free.cells.get(id).x && b.w == free.cells.get(id).w, "preserve other axis");
            }
        }
        KeyboardLayout even = align(free,row,Align.EVEN_X);
        check(even.cells.get("w").x == 250 && even.cells.get("q").x == 20 && even.cells.get("e").x == 500,
                "horizontal gaps equal, outer edges held");
        check(align(even,row,Align.EVEN_X).cells.equals(even.cells), "horizontal distribution idempotent");
        for (Align how : new Align[]{Align.WIDTHS, Align.HEIGHTS, Align.BOTH}) {
            KeyboardLayout out = align(free,row,how);
            for (String id : row) {
                Box b = out.cells.get(id);
                check(b.w == (how == Align.HEIGHTS ? free.cells.get(id).w : 120)
                        && b.h == (how == Align.WIDTHS ? free.cells.get(id).h : 85), "unify selected dimensions "+how);
            }
        }
        free.cells.put("q",new Box(50,0,100,70));
        free.cells.put("w",new Box(85,80,120,90));
        free.cells.put("e",new Box(60,300,140,100));
        even = align(free,row,Align.EVEN_Y);
        check(even.cells.get("w").y == 140 && even.cells.get("e").y == 300, "equal vertical gaps");
        for (Align how : new Align[]{Align.LEFT, Align.CENTER_X, Align.RIGHT}) {
            KeyboardLayout out = align(free,row,how);
            for (String id : row) {
                Box b = out.cells.get(id);
                check(how == Align.LEFT ? b.x == 50 : how == Align.RIGHT ? b.right() == 205 :
                        Math.abs(b.x*2+b.w-255) <= 1, "align unequal key widths "+how);
            }
        }
    }

    private static void selection() {
        KeyboardDrafts drafts = new KeyboardDrafts(new SharedPreferences());
        KeyboardDrafts.Draft q = drafts.get("qwerty"), t = drafts.get("t9");
        q.toggle("q"); q.toggle("a"); q.toggle("z"); q.toggle("bogus");
        check(q.batch.size() == 3 && "z".equals(q.selection) && t.batch.isEmpty(), "isolated selection and anchor");
        q.toggle("z");
        check(q.batch.size() == 2 && "a".equals(q.selection), "deselect restores previous anchor");
        q.selectBatch(keys("q","w","e"));
        List<String> ids = new ArrayList<>(q.batch);
        q.edit(sizeEach(q.page,ids,150,false));
        check(q.undo.size() == 1 && t.undo.isEmpty() && q.page.cells.get("e").w == 150, "one batch one edit");
        q.step(false);
        check(q.page.standard() && !drafts.dirty() && q.batch.size() == 3, "undo selection as a unit");
        q.step(true);
        check(q.page.cells.get("q").w == 150 && q.page.cells.get("w").w == 150, "redo entire selection");
        String sized = q.page.encode();
        q.edit(remove(q.page,ids)); q.syncBatch();
        check(q.batch.isEmpty() && q.selection == null && drafts.invalid() == q, "removed keys are not retained");
        q.edit(q.restoreOrAdd(q.page.missing()));
        q.selectBatch(ids);
        check(drafts.invalid() == null && q.page.problem() == null && sized.equals(q.page.encode())
                && q.batch.size() == 3, "required batch restored with custom widths and selection");
        List<String> col = keys("q","a","z");
        KeyboardLayout start = align(new KeyboardLayout("qwerty"), col, Align.LEFT);
        KeyboardDrafts.Draft aligned = new KeyboardDrafts.Draft(start);
        aligned.edit(remove(aligned.page,col));
        aligned.edit(aligned.restoreOrAdd(col));
        check(aligned.page.cells.equals(start.cells) && !aligned.dirty(), "repair keeps custom alignments");
        KeyboardDrafts.Draft moved = new KeyboardDrafts.Draft(new KeyboardLayout("english"));
        moved.edit(remove(moved.page,keys("w")));
        moved.edit(move(moved.page,keys("q"),108,0));
        moved.edit(moved.restoreOrAdd(keys("w")));
        check("q".equals(moved.page.at(162,50)) && "w".equals(moved.page.at(54,50))
                && moved.page.problem() == null, "occupied old slot uses vacancy and preserves surrounding edits");
        t.selectBatch(t.page.cells.keySet());
        check(t.batch.size() == t.page.cells.size() && new ArrayList<>(q.batch).equals(ids),
                "select all current layout only");
    }

    private static void sequences(String mode) {
        Random r = new Random(1647 + index(mode));
        KeyboardLayout page = addStrip(new KeyboardLayout(mode),true);
        List<String> ids = new ArrayList<>(page.cells.keySet());
        for (int i = 0; i < 110; i++) {
            Collections.shuffle(ids,r);
            List<String> group = ids.subList(0,2+r.nextInt(5));
            String saved = page.encode();
            boolean y = r.nextBoolean();
            KeyboardLayout next;
            switch (r.nextInt(6)) {
                case 0:
                    int max = sizeLimit(page, group, y);
                    int min = commonMin(group,y);
                    check(max == 0 ? sizeEach(page,group,min,y) == null
                            : max >= min && sizeEach(page,group,max+1,y) == null, "actual batch size limit "+mode);
                    next = max == 0 ? null : sizeEach(page,group,min+r.nextInt(max-min+1),y);
                    check(max == 0 || next != null, "slider range feasible "+mode);
                    break;
                case 1: next = swapBatch(page,group,group.get(0),ids.get(group.size())); break;
                case 2: next = resizeToFit(page,group,r.nextInt(WIDTH),r.nextInt(page.height())); break;
                case 3: next = resizeToFit(page,select(page,ids.get(0),true),r.nextInt(WIDTH),r.nextInt(page.height())); break;
                default: next = align(page,group,Align.values()[r.nextInt(Align.values().length)]);
            }
            check(saved.equals(page.encode()), "no destructive preview "+mode);
            if (next != null) page = next;
            KeyboardLayout copy = decode(mode,page.encode(),false);
            check(copy != null && copy.encode().equals(page.encode()), "valid batch round trip "+mode+" "+i);
            boolean hit = true;
            for (Map.Entry<String,Box> e : page.cells.entrySet()) {
                Box b = e.getValue();
                hit &= e.getKey().equals(page.at(b.x+b.w/2,b.y+b.h/2));
            }
            check(hit, "all key centers tappable after batch edit "+mode);
        }
    }

    static void run() {
        int before = PredictionProbe.checks;
        packed(); alignment(); selection();
        for (String mode : MODES) sequences(mode);
        System.out.println("layout / shared space / multiple selection / alignment "
                +(PredictionProbe.checks-before)+" assertions");
    }
}
