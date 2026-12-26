package com.shurufa.ime;

import android.content.SharedPreferences;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.shurufa.ime.KeyboardLayout.*;

/** Compare physical function-key targets in compact, typical and landscape
 * windows. Letter order, flick gestures and the SEP/emoji slot stay local. */
final class KeyboardConsistency {
    static final String KEEP="kept_function_keys";
    private static final String[] KEYS={"LANG","SYM","NUM","SPACE","ENTER","DEL","SHIFT","COMMA","DOT"};
    // dp of the available keyboard area after leaving room for the editor.
    private static final int[][] WINDOWS={{360,740},{320,580},{720,260}};
    private final List<Entry> pages=new ArrayList<>();
    final List<Entry> differences=new ArrayList<>();
    final String signature;
    final int reference;

    static final class Entry {
        final KeyboardLayout page;
        final List<String> keys=new ArrayList<>();
        boolean layout,size;
        private KeyboardLayout template;
        private int reference=UNIFIED;
        Entry(KeyboardLayout page) { this.page=page; }

        boolean compares(String id) {
            if ("SHIFT".equals(id)) return alphabetic(page.mode) && (page.profile==null || !page.profile.keypad());
            // The full-screen handwriting palette is a single row. Its delete
            // and clear keys occupy the two punctuation slots by design.
            return !page.mode.equals("fullhand") || !(id.equals("DEL") || id.equals("COMMA") || id.equals("DOT"));
        }

        private KeyboardLayout target() {
            if (template!=null) return template;
            KeyboardLayout target=new KeyboardLayout(page);
            target.presetCells(reference,true);
            template=target;
            return target;
        }

        private void setControl(KeyboardLayout copy,KeyboardLayout target,String key,int top) {
            key=target.controlId(key);
            Box desired=target.cells.get(key);
            if (desired!=null) copy.cells.put(key,desired.offset(0,top));
            else copy.cells.remove(key);
        }

        KeyboardLayout aligned(boolean resetSize) {
            KeyboardLayout copy=new KeyboardLayout(page);
            if (resetSize) copy.size=KeyboardSize.DEFAULT;
            if (!layout) return copy;
            KeyboardLayout target=new KeyboardLayout(target());
            target.size=copy.size;
            // An unedited preset should still be identifiable as a preset after
            // applying the preview. Keep the separator setting independent.
            if (page.preset()>=0) return target;
            int top=page.height()-target.height();
            // Try changing only the functional keys. Retain edited letters, extra
            // rows and any unrelated custom cells if the resulting canvas is legal.
            for (String key:keys) setControl(copy,target,key,top);
            if (copy.problem()==null) return copy;
            // Older presets divide the bottom row into different widths. Expand
            // the repair only when the conflicting controls cannot fit on their own.
            for (String key:KEYS) setControl(copy,target,key,top);
            for (String key:new String[]{"CLEAR","SEP","EMOJI"}) setControl(copy,target,key,top);
            if (copy.problem()==null) return copy;
            // Some layouts share a column with the pad or the handwriting area.
            // Retain independent top strips when rebuilding the base canvas.
            if (top>0) {
                KeyboardLayout extended=new KeyboardLayout(target);
                extended.rows=page.rows;
                for (Map.Entry<String,Box> e:extended.cells.entrySet()) e.setValue(e.getValue().offset(0,top));
                for (Map.Entry<String,Box> e:page.cells.entrySet())
                    if (e.getValue().bottom()<=top && !extended.cells.containsKey(e.getKey()))
                        extended.cells.put(e.getKey(),e.getValue());
                if (extended.problem()==null) return extended;
            }
            return target;
        }
    }

    private static final class Slot {
        final boolean absent;
        final double x,y,w,h;
        Slot(KeyboardLayout page,String id,KeyboardSize size,int[] window,int commonRows) {
            Box b="SPACE".equals(id) ? SeparatorKey.spaceFootprint(page) : page.cells.get(page.controlId(id));
            absent=b==null;
            if (absent) { x=y=w=h=0; return; }
            int width=size.pixelsWide(window[0],1);
            int count=Math.max(page.rows,commonRows);
            double scale=(width-2.0*KeyboardSize.PAD)/WIDTH;
            float row=size.rowPixels(count,1,window[1]);
            x=size.leftInset(window[0]-width)+KeyboardSize.PAD+(b.x+b.w*.5)*scale;
            y=size.dockBottom(count,row,1,window[1])+(page.height()-b.y-b.h*.5)*row/ROW;
            w=b.w*scale;
            h=b.h*(double)row/ROW;
        }
        boolean near(Slot b) {
            return absent==b.absent && Math.abs(x-b.x)<=2 && Math.abs(y-b.y)<=2
                    && Math.abs(w-b.w)<=2 && Math.abs(h-b.h)<=2;
        }
        boolean matches(Slot b) {
            if (absent || b.absent) return absent==b.absent;
            // A substantially smaller target is easy to miss even when its
            // centre stays put. Ignore small resizing and density rounding.
            return Math.abs(x-b.x)<=Math.min(12,Math.min(w,b.w)*.28)
                    && Math.abs(y-b.y)<=Math.min(10,Math.min(h,b.h)*.25)
                    && Math.min(w,b.w)>=Math.max(w,b.w)*.72 && Math.min(h,b.h)>=Math.max(h,b.h)*.72;
        }
        void append(StringBuilder s) {
            s.append(':').append(Math.round(2*x)).append(',').append(Math.round(2*y))
                    .append(',').append(Math.round(w)).append(',').append(Math.round(h));
        }
    }

    KeyboardConsistency(SharedPreferences prefs) {
        this(readAll(prefs));
    }

    private static List<KeyboardLayout> readAll(SharedPreferences prefs) {
        List<KeyboardLayout> result=new ArrayList<>();
        for (String mode:InputChoices.modes(prefs)) result.add(KeyboardLayout.read(prefs,mode));
        return result;
    }

    KeyboardConsistency(List<KeyboardLayout> layouts) {
        // The registration order changes when the IME restarts or a pack is
        // upgraded. An unmodified arrangement must retain the user's decision.
        Map<String,StringBuilder> fingerprints=new java.util.TreeMap<>();
        for (KeyboardLayout page:layouts) {
            pages.add(new Entry(page));
            fingerprints.put(page.mode,new StringBuilder());
        }
        // A newly enabled keyboard should not make a whole Baidu, Gboard,
        // etc. group look wrong. Only a strict majority replaces the neutral
        // reference. This comparison never edits the newly added layout.
        int[] counts=new int[PRESETS.length];
        int family=UNIFIED;
        for (KeyboardLayout page:layouts) {
            int preset=page.preset();
            if (preset>=0 && ++counts[preset]>layouts.size()/2) { family=preset; break; }
        }
        reference=family;
        for (Entry entry:pages) entry.reference=reference;
        int commonRows=1;
        for (KeyboardLayout page:layouts) commonRows=Math.max(commonRows,page.baseRows());
        for (String id:KEYS) for (int[] window:WINDOWS) {
            List<Slot> slots=new ArrayList<>();
            boolean mismatch=false;
            for (Entry e:pages) {
                if (!e.compares(id)) continue;
                Slot s=new Slot(e.page,id,e.page.size,window,commonRows);
                // Retain existing "keep" choices for unchanged canvases.
                if (window==WINDOWS[0]) s.append(fingerprints.get(e.page.mode));
                for (Slot other:slots) if (!s.matches(other)) mismatch=true;
                slots.add(s);
            }
            if (!mismatch) continue;
            // Do not report matching custom keyboards simply for differing from
            // the preset. Once peers disagree, list only pages needing adjustment.
            for (Entry e:pages) if (e.compares(id)) {
                KeyboardLayout template=e.target();
                Slot actual=new Slot(e.page,id,e.page.size,window,commonRows);
                Slot uniform=new Slot(template,id,KeyboardSize.DEFAULT,window,commonRows);
                Slot arranged=new Slot(template,id,e.page.size,window,commonRows);
                Slot sized=new Slot(e.page,id,KeyboardSize.DEFAULT,window,commonRows);
                boolean moved=!uniform.near(sized), scaled=!uniform.near(arranged);
                if (!moved && !scaled && actual.matches(uniform)) continue;
                if (!e.keys.contains(id)) e.keys.add(id);
                e.layout|=moved;
                e.size|=scaled || !moved;
            }
        }
        for (Entry e:pages) if (!e.keys.isEmpty()) differences.add(e);
        StringBuilder hash=new StringBuilder("layout1");
        for (Map.Entry<String,StringBuilder> e:fingerprints.entrySet())
            hash.append('|').append(e.getKey()).append(e.getValue());
        signature=WordPack.sha256(hash.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** A board can have undersized keys even when it is the only layout or
     * all peers use exactly the same control positions. */
    List<KeyboardLayout> crowded(int widthDp,int heightDp) {
        int shared=1;
        for (Entry e:pages) shared=Math.max(shared,e.page.baseRows());
        List<KeyboardLayout> affected=new ArrayList<>();
        for (Entry e:pages) {
            KeyboardFit fit=new KeyboardFit(e.page,widthDp,heightDp,shared);
            if (!fit.small(e.page).isEmpty()) affected.add(e.page);
        }
        return affected;
    }

    int total() { return pages.size(); }
    boolean kept(SharedPreferences prefs) { return signature.equals(prefs.getString(KEEP,"")); }
    void keep(SharedPreferences prefs) { prefs.edit().putString(KEEP,signature).apply(); }

    static final class Change {
        final Map<String,String> before=new LinkedHashMap<>(),after=new LinkedHashMap<>();
        String expectedSignature,previousKeep;
        int selection=-1,packs=-1;

        private void capture(SharedPreferences prefs,String signature) {
            expectedSignature=signature;
            previousKeep=prefs.getString(KEEP,null);
            selection=prefs.getInt(InputChoices.REVISION,0);
            packs=prefs.getInt(LanguagePacks.REVISION,0);
        }

        boolean write(SharedPreferences prefs,boolean undo) {
            if (after.isEmpty() || selection!=prefs.getInt(InputChoices.REVISION,0)
                    || packs!=prefs.getInt(LanguagePacks.REVISION,0)
                    || !undo && !new KeyboardConsistency(prefs).signature.equals(expectedSignature)) return false;
            SharedPreferences.Editor editor=prefs.edit();
            for (String mode:after.keySet()) {
                if (!known(mode)) return false;
                String key=KeyboardLayout.key(mode);
                String expected=(undo ? after : before).get(mode), replacement=(undo ? before : after).get(mode);
                try {
                    if (!java.util.Objects.equals(expected,prefs.getString(key,null))) return false;
                } catch (ClassCastException bad) { return false; }
                if (replacement==null) editor.remove(key);
                else editor.putString(key,replacement);
            }
            if (undo && previousKeep!=null) editor.putString(KEEP,previousKeep);
            else editor.remove(KEEP);
            editor.apply();
            return true;
        }
    }

    /** Snapshot installed layouts, including paused ones. Applying a preset
     * only writes geometry for selected keys. Enabling inputs stays separate. */
    static final class Batch {
        final Map<String,KeyboardLayout> pages=new LinkedHashMap<>();
        final Set<String> active=new java.util.LinkedHashSet<>();
        private final int selection,packs;

        Batch(SharedPreferences prefs) {
            selection=prefs.getInt(InputChoices.REVISION,0);
            packs=prefs.getInt(LanguagePacks.REVISION,0);
            active.addAll(InputChoices.quick(prefs));
            java.util.Collections.addAll(active,InputChoices.modes(prefs));
            Set<String> installed=new java.util.LinkedHashSet<>(active);
            java.util.Collections.addAll(installed,KeyboardLayout.modes());
            for (String mode:installed) pages.put(mode,KeyboardLayout.read(prefs,mode));
        }

        // Null means a stale selection or an unavailable layout. An empty
        // change means every selected layout already has the desired keys.
        Change prepare(SharedPreferences prefs,Set<String> selected,int preset,boolean align) {
            if (selected.isEmpty() || !pages.keySet().containsAll(selected) || preset<0 || preset>=PRESETS.length
                    || selection!=prefs.getInt(InputChoices.REVISION,0)
                    || packs!=prefs.getInt(LanguagePacks.REVISION,0)) return null;
            Change result=new Change();
            result.capture(prefs,new KeyboardConsistency(prefs).signature);
            for (String mode:selected) {
                KeyboardLayout page=pages.get(mode);
                if (!known(mode) || !page.encode().equals(KeyboardLayout.read(prefs,mode).encode())) return null;
                KeyboardLayout next=new KeyboardLayout(page);
                next.presetCells(preset,align);
                if (next.problem()!=null || !KeyboardFit.reference(next).small(next).isEmpty()) return null;
                if (next.cells.equals(page.cells) && next.rows==page.rows) continue;
                try { result.before.put(mode,prefs.getString(KeyboardLayout.key(mode),null)); }
                catch (ClassCastException bad) { return null; }
                result.after.put(mode,next.encode());
            }
            return result;
        }
    }

    Change prepare(SharedPreferences prefs,Set<String> selected,boolean resetSize) {
        Change result=new Change();
        if (!signature.equals(new KeyboardConsistency(prefs).signature)) return result;
        result.capture(prefs,signature);
        for (Entry e:differences) {
            String mode=e.page.mode;
            if (!selected.contains(mode) || !resetSize && !e.layout) continue;
            KeyboardLayout next=e.aligned(resetSize && e.size);
            if (next.problem()!=null || !e.page.encode().equals(KeyboardLayout.read(prefs,mode).encode())) return new Change();
            if (!KeyboardFit.reference(next).small(next).isEmpty()) return new Change();
            if (next.encode().equals(e.page.encode())) continue;
            try { result.before.put(mode,prefs.getString(KeyboardLayout.key(mode),null)); }
            catch (ClassCastException bad) { return new Change(); }
            result.after.put(mode,next.encode());
        }
        return result;
    }
}
