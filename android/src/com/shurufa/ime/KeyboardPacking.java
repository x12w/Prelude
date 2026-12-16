package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.shurufa.ime.KeyboardLayout.*;

/** All drop operations work from the untouched draft; a rejected drop is a no-op. */
final class KeyboardPacking {
    private KeyboardPacking() { }

    /** Insert beside a key without cutting through a spanning cell. Shrink the
     * whole row proportionally and pin each target at its own usable minimum. */
    static KeyboardLayout insert(KeyboardLayout page, String id, String neighbour, boolean before, KeyboardFit fit) {
        Box anchor=page.cells.get(neighbour);
        if (anchor==null || id.equals(neighbour) || !page.allowed(id) || anchor.h<fit.height(id)
                || anchor.h>ROW*3/2 || PAD.equals(neighbour) || RAIL.equals(neighbour)) return null;
        int left=0,right=WIDTH;
        List<String> row=new ArrayList<>();
        for (Map.Entry<String,Box> e:page.cells.entrySet()) {
            Box box=e.getValue();
            if (box.bottom()<=anchor.y || box.y>=anchor.bottom() || e.getKey().equals(id)) continue;
            if (box.y==anchor.y && box.h==anchor.h) row.add(e.getKey());
            else if (box.right()<=anchor.x) left=Math.max(left,box.right());
            else right=Math.min(right,box.x);
        }
        for (int n=row.size()-1;n>=0;n--) {
            Box cell=page.cells.get(row.get(n));
            if (cell.x<left || cell.right()>right) row.remove(n);
        }
        Collections.sort(row,new java.util.Comparator<String>() {
            public int compare(String a,String b) { return Integer.compare(page.cells.get(a).x,page.cells.get(b).x); }
        });
        if (!row.contains(neighbour)) return null;
        // Keep intentional gaps between separated groups. Their empty margins
        // may absorb the new key, but keys across a gap stay in place.
        int i=row.indexOf(neighbour), j=i;
        while (i>0 && page.cells.get(row.get(i-1)).right()==page.cells.get(row.get(i)).x) i--;
        while (j+1<row.size() && page.cells.get(row.get(j)).right()==page.cells.get(row.get(j+1)).x) j++;
        if (i>0) left=page.cells.get(row.get(i-1)).right();
        if (j+1<row.size()) right=page.cells.get(row.get(j+1)).x;
        Box existing=page.cells.get(id);
        int begin=page.cells.get(row.get(i)).x, end=page.cells.get(row.get(j)).right();
        int desired=existing==null ? Math.max(108,fit.width(id)) : Math.max(existing.w,fit.width(id));
        row=new ArrayList<>(row.subList(i,j+1));
        row.add(row.indexOf(neighbour)+(before?0:1),id);
        int min=0;
        for (String key:row) min+=fit.width(key);
        if (min>right-left) return null;
        int span=Math.min(right-left,Math.max(min,end-begin+desired));
        int x=KeyboardEdit.clamp(begin-(span-(end-begin))/2,left,right-span);
        int[] weights=new int[row.size()];
        int[] sizes=new int[row.size()];
        for (i=0;i<row.size();i++) {
            String key=row.get(i);
            weights[i]=key.equals(id)?desired:page.cells.get(key).w;
            sizes[i]=fit.width(key);
        }
        double a=0,b=1;
        for (int trial=0;trial<24;trial++) {
            double mid=(a+b)/2,used=0;
            for (i=0;i<row.size();i++) used+=Math.max(sizes[i],weights[i]*mid);
            if (used<=span) a=mid; else b=mid;
        }
        KeyboardLayout next=new KeyboardLayout(page);
        double used=0;
        for (i=0;i<row.size();i++) {
            int start=x+(int)Math.round(used);
            used+=Math.max(sizes[i],weights[i]*a);
            int stop=x+(int)Math.round(used);
            next.cells.put(row.get(i),new Box(start,anchor.y,stop-start,anchor.h));
        }
        return next.geometryProblem()==null ? next : null;
    }

    /** Drop one missing key in a free space, or between two existing keys. */
    static KeyboardLayout place(KeyboardLayout page,String id,int x,int y,KeyboardFit fit) {
        if (!page.allowed(id) || page.cells.containsKey(id) || x<0 || x>=WIDTH || y<0 || y>=page.height()) return null;
        String target=page.at(x,y);
        if (target!=null) {
            Box b=page.cells.get(target);
            boolean before=x<b.x+b.w/2;
            if ("SEP".equals(id)) {
                int preset=target.equals("SHIFT") && !before ? 3 :
                        target.equals("SPACE") ? before ? 1 : 2 : 0;
                if (preset!=0 && !(before && page.mode.equals("t9"))) {
                    KeyboardLayout next=new KeyboardLayout(page);
                    if (SeparatorKey.place(next,preset,fit) && fit.small(next).isEmpty()) return next;
                }
            }
            return insert(page,id,target,before,fit);
        }
        Box model=new KeyboardLayout(page.mode).cells.get(id);
        int w=Math.max(fit.width(id),model==null ? 108 : model.w);
        int h=Math.max(fit.height(id),model==null ? ROW : model.h);
        KeyboardLayout copy=new KeyboardLayout(page);
        for (int pass=0;pass<2;pass++) {
            if (pass==1) { w=fit.width(id); h=fit.height(id); }
            int left=0,right=WIDTH,top=0,bottom=page.height();
            for (Box b:page.cells.values()) {
                if (b.y<=y && y<b.bottom()) {
                    if (b.right()<=x) left=Math.max(left,b.right());
                    if (b.x>x) right=Math.min(right,b.x);
                }
                if (b.x<=x && x<b.right()) {
                    if (b.bottom()<=y) top=Math.max(top,b.bottom());
                    if (b.y>y) bottom=Math.min(bottom,b.y);
                }
            }
            if (right-left<w || bottom-top<h) continue;
            copy.cells.put(id,new Box(KeyboardEdit.clamp(x-w/2,left,right-w),
                    KeyboardEdit.clamp(y-h/2,top,bottom-h),w,h));
            KeyboardLayout result=KeyboardEdit.move(copy,Collections.singletonList(id),0,0);
            if (result!=null) return result;
        }
        return null;
    }

    /** Insert a strip at the nearest unbroken horizontal boundary. */
    static KeyboardLayout strip(KeyboardLayout page,List<String> ids,int y,KeyboardFit fit) {
        if (page.rows>=page.baseRows()+2 || y<0 || y>page.height()) return null;
        int cut=cut(page,y);
        KeyboardLayout next=new KeyboardLayout(page);
        for (Map.Entry<String,Box> e:next.cells.entrySet())
            if (e.getValue().y>=cut) e.setValue(e.getValue().offset(0,ROW));
        next.rows++;
        for (int i=0;i<ids.size();i++) {
            String key=ids.get(i);
            if (next.cells.containsKey(key) || !next.allowed(key)) return null;
            int x=i*WIDTH/ids.size();
            Box box=new Box(x,cut,(i+1)*WIDTH/ids.size()-x,ROW);
            if (!fit.fits(key,box)) return null;
            next.cells.put(key,box);
        }
        return next.geometryProblem()==null ? next : null;
    }

    static int cut(KeyboardLayout page,int y) {
        int cut=y<page.height()/2?0:page.height();
        for (Box cell:page.cells.values()) for (int edge:new int[]{cell.y,cell.bottom()}) {
            if (Math.abs(edge-y)>=Math.abs(cut-y)) continue;
            boolean clear=true;
            for (Box b:page.cells.values()) if (b.y<edge && edge<b.bottom()) { clear=false; break; }
            if (clear) cut=edge;
        }
        return cut;
    }
}
