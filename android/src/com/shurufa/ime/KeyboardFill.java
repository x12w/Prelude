package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.shurufa.ime.KeyboardLayout.*;

/** Reclaim space without shrinking a target or cutting through a spanning key.
 * Every run is laid out from its original edges, rounding cumulative positions
 * so the closing edge is exact even for thirds and multilingual letter rows. */
final class KeyboardFill {
    private KeyboardFill() { }

    static KeyboardLayout remove(KeyboardLayout page,List<String> keys,boolean close) {
        KeyboardLayout out=KeyboardEdit.remove(page,keys);
        if (!close || out.rows!=page.rows) return out;
        List<Box> holes=new ArrayList<>();
        for (String key:keys) {
            Box b=page.cells.get(key);
            if (b!=null && !out.cells.containsKey(key)) holes.add(b);
        }
        // Prefer the neighbouring keys of the same row. A former side rail
        // may touch several independent rows, a tall control a vertical stack.
        List<String> all=new ArrayList<>(out.cells.keySet());
        expand(out,all,false,holes);
        expand(out,all,true,holes);
        return out.geometryProblem()==null ? out : KeyboardEdit.remove(page,keys);
    }

    static KeyboardLayout fill(KeyboardLayout page,List<String> keys,boolean horizontal,boolean vertical) {
        KeyboardLayout out=new KeyboardLayout(page);
        if (horizontal) expand(out,keys,false,null);
        if (vertical) expand(out,keys,true,null);
        return out.geometryProblem()==null ? out : null;
    }

    private static int start(Box b,boolean y) { return y?b.y:b.x; }
    private static int length(Box b,boolean y) { return y?b.h:b.w; }
    private static int end(Box b,boolean y) { return y?b.bottom():b.right(); }
    private static boolean same(Box a,Box b,boolean y) {
        return start(a,!y)==start(b,!y) && length(a,!y)==length(b,!y);
    }

    private static void expand(final KeyboardLayout page,List<String> keys,final boolean y,List<Box> holes) {
        List<String> sorted=new ArrayList<>();
        final Set<String> pending=new HashSet<>();
        for (String id:keys) if (page.cells.containsKey(id) && pending.add(id)) sorted.add(id);
        // Small rows get first claim on the vacated area. Ties use the actual
        // coordinates, not the order the user selected or created the buttons.
        Collections.sort(sorted,new Comparator<String>() {
            public int compare(String a,String b) {
                Box first=page.cells.get(a), second=page.cells.get(b);
                int c=Integer.compare(length(first,!y),length(second,!y));
                if (c==0) c=Integer.compare(start(first,!y),start(second,!y));
                return c!=0?c:Integer.compare(start(first,y),start(second,y));
            }
        });
        for (String id:sorted) {
            if (!pending.contains(id)) continue;
            Box anchor=page.cells.get(id);
            int low=0, high=y?page.height():WIDTH;
            for (Map.Entry<String,Box> e:page.cells.entrySet()) {
                Box b=e.getValue();
                if (end(b,!y)<=start(anchor,!y) || start(b,!y)>=end(anchor,!y)
                        || pending.contains(e.getKey()) && same(anchor,b,y)) continue;
                if (end(b,y)<=start(anchor,y)) low=Math.max(low,end(b,y));
                else high=Math.min(high,start(b,y));
            }
            List<String> run=new ArrayList<>();
            int used=0;
            for (String key:sorted) {
                Box b=page.cells.get(key);
                if (!pending.contains(key) || !same(anchor,b,y) || start(b,y)<low || end(b,y)>high) continue;
                // Keep intentional margins and gaps when deleting. Only the
                // explicit fill command may absorb unrelated blank space.
                if (holes!=null && !run.isEmpty() && !covered(holes,anchor,y,
                        end(page.cells.get(run.get(run.size()-1)),y),start(b,y))) break;
                run.add(key);
                used+=length(b,y);
            }
            pending.removeAll(run);
            if (run.isEmpty()) continue;
            if (holes!=null) {
                int from=start(anchor,y), to=end(page.cells.get(run.get(run.size()-1)),y);
                boolean changed;
                do {
                    changed=false;
                    for (Box b:holes) {
                        if (start(b,!y)>start(anchor,!y) || end(b,!y)<end(anchor,!y)) continue;
                        if (end(b,y)==from && start(b,y)>=low) { from=start(b,y); changed=true; }
                        if (start(b,y)==to && end(b,y)<=high) { to=end(b,y); changed=true; }
                    }
                } while (changed);
                low=from;
                high=to;
            }
            int span=high-low;
            if (span<=used) continue;
            int pos=low, acc=0;
            for (String key:run) {
                Box b=page.cells.get(key);
                acc+=length(b,y);
                int last=low+(span*acc+used/2)/used;
                page.cells.put(key,y ? new Box(b.x,pos,b.w,last-pos) : new Box(pos,b.y,last-pos,b.h));
                pos=last;
            }
        }
    }

    private static boolean covered(List<Box> holes,Box row,boolean y,int from,int to) {
        while (from<to) {
            int reach=from;
            for (Box b:holes) if (start(b,!y)<=start(row,!y) && end(b,!y)>=end(row,!y)
                    && start(b,y)<=from && end(b,y)>reach) reach=end(b,y);
            if (reach==from) return false;
            from=reach;
        }
        return true;
    }
}
