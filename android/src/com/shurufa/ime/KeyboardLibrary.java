package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.shurufa.ime.KeyboardLayout.*;

/** The library contains identities, never copies of the same key. Restoring a
 * slot also restores its gesture and symbol mappings. Only offer actions that
 * the current script and keyboard can actually handle. */
final class KeyboardLibrary {
    private static final String[] ACTIONS={"SEP","LEFT","RIGHT","EMOJI","NUM","SYM","COMMA","DOT",
            "CLEAR","SHIFT","DEL","SPACE","LANG","ENTER"};
    private static final String[] TOOLS={"MODE","CLIP","QUICK","HIDE","FLOAT","PRIVACY","SETTINGS"};

    static String tool(String id) {
        if (id==null) return null;
        switch (id) {
            case "MODE": return "mode";
            case "CLIP": return "clipboard";
            case "QUICK": return "quick";
            case "HIDE": return "hide";
            case "FLOAT": return "float";
            case "PRIVACY": return "privacy";
            case "SETTINGS": return "settings";
            default: return null;
        }
    }

    static final class Item {
        final String title;
        final List<String> keys;
        final boolean module;

        Item(String title,List<String> keys,boolean module) {
            this.title=title;
            this.keys=Collections.unmodifiableList(new ArrayList<>(keys));
            this.module=module;
        }

        boolean blank() { return keys.isEmpty(); }

        List<String> missing(KeyboardLayout page) {
            List<String> missing=new ArrayList<>(keys);
            missing.removeAll(page.cells.keySet());
            return missing;
        }

        KeyboardLayout add(KeyboardDrafts.Draft draft) {
            return add(draft,KeyboardFit.reference(draft.page));
        }

        KeyboardLayout add(KeyboardDrafts.Draft draft,KeyboardFit fit) {
            KeyboardLayout page=draft.page;
            if (blank()) return KeyboardPacking.strip(page,keys,0,fit);
            List<String> absent=missing(page);
            if (absent.isEmpty()) return page;
            if (module && absent.size()==keys.size()) {
                if ("数字行".equals(title)) return KeyboardEdit.addStrip(page,true);
                if ("快捷符号行".equals(title)) return KeyboardEdit.addStrip(page,false);
            }
            if ("光标键".equals(title) && absent.size()==2) {
                KeyboardLayout out=new KeyboardLayout(page);
                // Place a pair together when the bottom bar is wide enough.
                out=KeyboardPacking.insert(out,"LEFT","SPACE",true,fit);
                if (out!=null) out=KeyboardPacking.insert(out,"RIGHT","SPACE",false,fit);
                if (out!=null) return out;
            }
            KeyboardLayout restored=draft.restoreOrAdd(keys,fit);
            if (!module && (restored==null || restored.rows>page.rows)) {
                String id=keys.get(0);
                if (optional(id) && !KeyboardSymbols.shortcut(id) && !KeyboardSymbols.digit(id)) {
                    KeyboardLayout nearby=KeyboardPacking.insert(page,id,"SPACE",id.equals("LEFT"),fit);
                    if (nearby!=null) return nearby;
                }
            }
            return restored;
        }

        KeyboardLayout drop(KeyboardLayout page,int x,int y,KeyboardFit fit) {
            if (x<0 || x>=WIDTH || y<0 || y>=page.height()) return null;
            if (blank()) return KeyboardPacking.strip(page,keys,y,fit);
            List<String> absent=missing(page);
            String id=keys.get(0);
            if (absent.isEmpty()) {
                Box bounds=KeyboardEdit.bounds(page,keys);
                return move(page,keys,id,x,y,x-bounds.x-bounds.w/2,y-bounds.y-bounds.h/2,module,fit);
            }
            if (absent.size()==1) return KeyboardPacking.place(page,absent.get(0),x,y,fit);
            if (module && (title.equals("数字行") || title.equals("快捷符号行")))
                return KeyboardPacking.strip(page,absent,y,fit);
            if (module && title.equals("光标键")) {
                String anchor=page.at(x,y);
                if (anchor!=null) {
                    Box box=page.cells.get(anchor);
                    KeyboardLayout out=KeyboardPacking.insert(page,"LEFT",anchor,x<box.x+box.w/2,fit);
                    if (out!=null) return KeyboardPacking.insert(out,"RIGHT","LEFT",false,fit);
                }
            }
            // Irregular groups (including T9 and handwriting) must keep the
            // shape of their original cells. Rebuild on a copy before moving.
            KeyboardLayout copy=KeyboardEdit.add(page,absent,fit);
            if (copy==null || copy.rows!=page.rows) return null;
            Box bounds=KeyboardEdit.bounds(copy,keys);
            return KeyboardEdit.move(copy,keys,x-bounds.x-bounds.w/2,y-bounds.y-bounds.h/2);
        }
    }

    static KeyboardLayout move(KeyboardLayout page,List<String> keys,String id,int x,int y,
                               int dx,int dy,boolean module,KeyboardFit fit) {
        KeyboardLayout next=KeyboardEdit.move(page,keys,dx,dy);
        if (next!=null) return next;
        String hit=page.at(x,y);
        if (hit==null || keys.contains(hit)) return null;
        Box box=page.cells.get(hit);
        if (!module && keys.size()==1 && Math.min(x-box.x,box.right()-x)<box.w/4) {
            // Drop on an edge to insert. A centred drop is always a swap.
            return KeyboardPacking.insert(page,id,hit,x<box.x+box.w/2,fit);
        }
        return KeyboardEdit.swap(page,keys,KeyboardEdit.select(page,hit,module));
    }

    final Map<String,List<Item>> sections=new LinkedHashMap<>();

    KeyboardLibrary(KeyboardLayout page) {
        KeyboardLayout template=new KeyboardLayout(page.mode);
        for (String id:ACTIONS) key(page,"功能键",id);
        String group=page.mode.equals("t9") ? "九宫格" : page.mode.equals("stroke") ? "笔画键" : template.cells.containsKey(PAD) ? "手写" : "字母键";
        for (String id:template.cells.keySet()) {
            if (id.length()==1 || KeyboardSymbols.t9(id) || KeyboardSymbols.stroke(id) || id.equals(PAD) || id.equals(RAIL)) key(page,group,id);
        }
        List<String> digits=new ArrayList<>(),symbols=new ArrayList<>();
        for (int i=1;i<=10;i++) {
            String key="D"+(i%10);
            key(page,"数字",key);
            digits.add(key);
        }
        for (int i=1;i<=8;i++) {
            String key="K"+i;
            key(page,"符号",key);
            symbols.add(key);
        }
        for (String id:TOOLS) key(page,"工具栏",id);
        // Build modules from the whole template plus custom group members,
        // including groups that have been deleted from the draft.
        Map<String,List<String>> modules=new LinkedHashMap<>();
        modules.put("数字行",digits);
        modules.put("快捷符号行",symbols);
        modules.put("光标键",Arrays.asList("LEFT","RIGHT"));
        for (String id:template.cells.keySet()) {
            String title=KeyboardEdit.module(page,id);
            if (!modules.containsKey(title)) modules.put(title,new ArrayList<String>());
            modules.get(title).add(id);
        }
        for (String id:page.cells.keySet()) {
            String title=KeyboardEdit.module(page,id);
            if (modules.containsKey(title) && !modules.get(title).contains(id)) modules.get(title).add(id);
        }
        List<Item> entries=new ArrayList<>();
        for (Map.Entry<String,List<String>> entry:modules.entrySet())
            entries.add(new Item(entry.getKey(),entry.getValue(),true));
        entries.add(new Item("空白行",Collections.<String>emptyList(),true));
        sections.put("模块",entries);
    }

    private void key(KeyboardLayout page,String group,String id) {
        if (!page.allowed(id)) return;
        if (!sections.containsKey(group)) sections.put(group,new ArrayList<Item>());
        sections.get(group).add(new Item(page.label(id),Collections.singletonList(id),false));
    }
}
