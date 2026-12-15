package com.shurufa.ime;

import android.content.SharedPreferences;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.shurufa.ime.KeyboardLayout.*;

/** Compare reachable key centres in a common docked viewport. Script keys, flick
 * gestures, separator and toolbar contents are intentionally language specific. */
final class KeyboardConsistency {
    static final String KEEP="kept_function_keys";
    private static final String[] KEYS={"LANG","SYM","NUM","SPACE","ENTER","DEL","SHIFT","COMMA","DOT"};
    private static final int VIEWPORT=360;
    private final List<Entry> pages=new ArrayList<>();
    final List<Entry> differences=new ArrayList<>();
    final String signature;

    static final class Entry {
        final KeyboardLayout page;
        final List<String> keys=new ArrayList<>();
        boolean layout,size;
        private KeyboardLayout template;
        Entry(KeyboardLayout page) { this.page=page; }

        boolean compares(String id) {
            if ("SHIFT".equals(id)) return alphabetic(page.mode) && (page.profile==null || !page.profile.kana());
            // The full-screen handwriting palette is a single row. Its delete
            // and clear keys occupy the two punctuation slots by design.
            return !page.mode.equals("fullhand") || !(id.equals("DEL") || id.equals("COMMA") || id.equals("DOT"));
        }

        private KeyboardLayout target() {
            if (template!=null) return template;
            KeyboardLayout target=new KeyboardLayout(page);
            target.presetCells(UNIFIED);
            if ("qwerty".equals(page.mode) && page.cells.containsKey("SEP"))
                SeparatorKey.place(target,1);
            template=target;
            return target;
        }

        private void setControl(KeyboardLayout copy,KeyboardLayout target,String key,int top) {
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
            // applying the preview, including its optional expression key.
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
        Slot(Box b,int height,KeyboardSize size) {
            absent=b==null;
            if (absent) { x=y=w=h=0; return; }
            int width=size.pixelsWide(VIEWPORT,1);
            double scale=(width-2.0*KeyboardSize.PAD)/WIDTH;
            x=size.leftInset(VIEWPORT-width)+KeyboardSize.PAD+(b.x+b.w*.5)*scale;
            y=size.bottom+(height-b.y-b.h*.5)*size.row/ROW;
            w=b.w*scale;
            h=b.h*(double)size.row/ROW;
        }
        boolean near(Slot b) {
            return absent==b.absent && Math.abs(x-b.x)<=2 && Math.abs(y-b.y)<=2;
        }
        boolean matches(Slot b) {
            if (absent || b.absent) return absent==b.absent;
            // Ignore rounding and modest sizing differences. A touch at a familiar
            // centre should land comfortably inside the key in both directions.
            return Math.abs(x-b.x)<=Math.min(12,Math.min(w,b.w)*.28)
                    && Math.abs(y-b.y)<=Math.min(10,Math.min(h,b.h)*.25);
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
        for (String id:KEYS) {
            List<Slot> slots=new ArrayList<>();
            boolean mismatch=false;
            for (Entry e:pages) {
                if (!e.compares(id)) continue;
                Slot s=new Slot(e.page.cells.get(id),e.page.height(),e.page.size);
                s.append(fingerprints.get(e.page.mode));
                for (Slot other:slots) if (!s.matches(other)) mismatch=true;
                slots.add(s);
            }
            if (!mismatch) continue;
            // Do not report matching custom keyboards simply for differing from
            // the preset. Once peers disagree, list only pages needing adjustment.
            for (Entry e:pages) if (e.compares(id)) {
                KeyboardLayout template=e.target();
                Slot actual=new Slot(e.page.cells.get(id),e.page.height(),e.page.size);
                Slot uniform=new Slot(template.cells.get(id),template.height(),KeyboardSize.DEFAULT);
                Slot arranged=new Slot(template.cells.get(id),template.height(),e.page.size);
                Slot sized=new Slot(e.page.cells.get(id),e.page.height(),KeyboardSize.DEFAULT);
                boolean moved=!uniform.near(sized), scaled=!uniform.near(arranged);
                if (!moved && !scaled && actual.matches(uniform)) continue;
                e.keys.add(id);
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

    int total() { return pages.size(); }
    boolean kept(SharedPreferences prefs) { return signature.equals(prefs.getString(KEEP,"")); }
    void keep(SharedPreferences prefs) { prefs.edit().putString(KEEP,signature).apply(); }

    static final class Change {
        final Map<String,String> before=new LinkedHashMap<>(),after=new LinkedHashMap<>();
        boolean write(SharedPreferences prefs,boolean undo) {
            if (after.isEmpty()) return false;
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
            editor.remove(KEEP).apply();
            return true;
        }
    }

    Change prepare(SharedPreferences prefs,Set<String> selected,boolean resetSize) {
        Change result=new Change();
        if (!signature.equals(new KeyboardConsistency(prefs).signature)) return result;
        for (Entry e:differences) {
            String mode=e.page.mode;
            if (!selected.contains(mode) || !resetSize && !e.layout) continue;
            KeyboardLayout next=e.aligned(resetSize && e.size);
            if (next.problem()!=null || !e.page.encode().equals(KeyboardLayout.read(prefs,mode).encode())) return new Change();
            if (next.encode().equals(e.page.encode())) continue;
            try { result.before.put(mode,prefs.getString(KeyboardLayout.key(mode),null)); }
            catch (ClassCastException bad) { return new Change(); }
            result.after.put(mode,next.encode());
        }
        return result;
    }
}
