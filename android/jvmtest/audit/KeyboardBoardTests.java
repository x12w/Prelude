package com.shurufa.ime;

import android.content.SharedPreferences;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static com.shurufa.ime.KeyboardLayout.*;
import static com.shurufa.ime.PredictionProbe.check;

/** Size budgets and gestures do not depend on the UI preview's compressed height. */
final class KeyboardBoardTests {
    private static final int[][] WINDOWS={{272,460},{320,568},{360,640},{411,820},{720,310},{840,1050}};

    private static void inspect(KeyboardLayout page) {
        check(page.problem()==null,"valid board "+page.mode);
        for (int[] window:WINDOWS) {
            KeyboardFit fit=new KeyboardFit(page,window[0],window[1],5);
            List<String> small=fit.small(page);
            check(small.isEmpty(),"too small "+page.mode+" "+page.presetName()+" "+window[0]+" "+small);
        }
    }

    private static void presets() {
        for (String mode:modes()) for (int p=0;p<PRESETS.length;p++) {
            KeyboardLayout page=new KeyboardLayout(mode);
            page.presetCells(p);
            inspect(page);
            page.size=new KeyboardSize(44,75,64,KeyboardSize.RIGHT);
            inspect(page);
            if (SeparatorKey.supported(mode)) {
                for (int place=0;place<SeparatorKey.choices(page).length;place++) {
                    check(SeparatorKey.place(page,place),"place "+mode+" "+place);
                    check(page.preset()==p && SeparatorKey.position(page)==place,"recognise split board "+mode+" "+place);
                    inspect(page);
                    if (place==3) {
                        Box shift=page.cells.get("SHIFT"),sep=page.cells.get("SEP");
                        check(shift.w>=120 && sep.w>=108 && shift.right()==sep.x,"no split half keys");
                        check(page.cells.get("z").w==page.cells.get("m").w && page.cells.get("m").w>=98,
                                "other letters evenly distributed");
                        check(page.cells.get("DEL").w>=138 && page.cells.get("DEL").right()==WIDTH,"usable delete");
                    }
                }
            }
            page.presetCells(p,true);
            inspect(page);
        }
    }

    private static void legacy() {
        SharedPreferences prefs=new SharedPreferences();
        KeyboardLayout old=new KeyboardLayout("qwerty");
        old.cells.put("SHIFT",new Box(0,200,81,100));
        old.cells.put("SEP",new Box(81,200,81,100));
        old.symbols.apply(KeyboardSymbols.BAIDU);
        old.size=new KeyboardSize(58,88,6,0);
        old=KeyboardEdit.swap(old,Collections.singletonList("z"),Collections.singletonList("m"));
        String packed=old.encode();
        prefs.edit().putString(key("qwerty"),packed).apply();
        KeyboardLayout fixed=read(prefs,"qwerty");
        check(fixed.cells.get("m").x==240 && fixed.cells.get("z").x>800,"retain swapped letters");
        check(fixed.symbols.encode().equals(old.symbols.encode()) && fixed.size.width==88,"retain options");
        check(packed.equals(prefs.getString(key("qwerty"),null)),"read never writes preferences");
        inspect(fixed);
        old.cells.put("SHIFT",new Box(0,200,80,100));
        prefs.edit().putString(key("qwerty"),old.encode()).apply();
        check(old.encode().equals(read(prefs,"qwerty").encode()),"keep custom placement");
        KeyboardFit fit=KeyboardFit.reference(old);
        check(fit.small(old).containsAll(Arrays.asList("SHIFT","SEP")),"flag both targets");
        KeyboardLayout repair=fit.repair(old);
        check(repair!=null && fit.small(repair).isEmpty(),"repair both targets");
        check(old.cells.get("SHIFT").w==80 && repair.cells.get("m").x<repair.cells.get("z").x,"atomic repair");
    }

    private static void library() {
        for (String mode:modes()) {
            KeyboardLayout page=new KeyboardLayout(mode);
            Set<String> seen=new LinkedHashSet<>();
            for (List<KeyboardLibrary.Item> entries:new KeyboardLibrary(page).sections.values()) {
                for (KeyboardLibrary.Item item:entries) {
                    for (String id:item.keys) {
                        check(page.allowed(id),"available "+mode+" "+id);
                        if (!item.module) check(seen.add(id),"no duplicate library identity "+id);
                    }
                    if (item.missing(page).isEmpty()) continue;
                    KeyboardLayout placed=item.add(new KeyboardDrafts.Draft(page));
                    check(placed!=null && placed.problem()==null && placed.cells.keySet().containsAll(item.keys),
                            "can add "+mode+" "+item.title);
                    check(decode(mode,placed.encode(),false)!=null,"reload new key "+mode+" "+item.title);
                    check(KeyboardFit.reference(placed).small(placed).isEmpty(),"usable added "+mode+" "+item.title);
                }
            }
            check(seen.containsAll(page.cells.keySet()),"all required keys in library "+mode);
            check(seen.containsAll(Arrays.asList("LEFT","RIGHT","EMOJI","K8","D0","MODE","HIDE","CLIP")),"all tools "+mode);
            check(seen.contains("SEP")==SeparatorKey.supported(mode),"only pinyin split "+mode);
        }
    }

    private static void packing() {
        KeyboardLayout page=new KeyboardLayout("qwerty");
        String initial=page.encode();
        KeyboardFit fit=KeyboardFit.reference(page);
        KeyboardLayout next=KeyboardPacking.place(page,"SEP",158,244,fit);
        check(next!=null && next.problem()==null && fit.small(next).isEmpty(),"insert near shift");
        check(SeparatorKey.position(next)==3 && next.cells.get("q").equals(page.cells.get("q")),"insertion is local");
        KeyboardLayout partial=KeyboardEdit.remove(page,Collections.singletonList("r"));
        next=KeyboardPacking.place(partial,"r",327,15,fit);
        check(next!=null && next.cells.equals(page.cells),"near edge snaps to vacancy");
        check(KeyboardPacking.place(page,"q",500,90,fit)==null && KeyboardPacking.place(page,"K1",-1,10,fit)==null,
                "outside or duplicate drop");
        KeyboardLayout blank=KeyboardPacking.strip(page,Collections.<String>emptyList(),110,fit);
        check(blank!=null && blank.rows==5 && blank.cells.get("a").y==200,"insert an empty row");
        check(KeyboardEdit.withoutEmptyRows(page)==null,"base rows are protected");
        KeyboardLayout reopened=decode("qwerty",blank.encode(),false);
        check(KeyboardEdit.withoutEmptyRows(reopened).encode().equals(initial),"close a saved empty row");
        check(KeyboardEdit.remove(blank,Collections.singletonList("q")).rows==5,"keep unrelated empty row");
        KeyboardLayout twice=KeyboardPacking.strip(blank,Collections.<String>emptyList(),0,fit);
        check(KeyboardEdit.withoutEmptyRows(twice).encode().equals(initial),"close two rows in one operation");
        KeyboardLayout irregular=new KeyboardLayout(page);
        for (String id:irregular.cells.keySet()) {
            Box b=irregular.cells.get(id);
            if (b.y==0) irregular.cells.put(id,new Box(b.x,0,b.w,112));
            else if (b.y==100) irregular.cells.put(id,new Box(b.x,112,b.w,88));
        }
        KeyboardLayout offset=KeyboardPacking.strip(irregular,Collections.<String>emptyList(),112,fit);
        check(offset!=null && offset.cells.get("a").y==212
                && KeyboardEdit.withoutEmptyRows(offset).encode().equals(irregular.encode()),"non-grid row cleanup");
        KeyboardLayout custom=KeyboardPacking.place(blank,"LEFT",300,155,fit);
        check(KeyboardEdit.withoutEmptyRows(custom)==null,"occupied rows are protected");
        check(custom!=null && custom.cells.get("LEFT").y==100 && custom.cells.get("LEFT").contains(300,155),
                "free placement");
        KeyboardLayout numbers=KeyboardPacking.strip(page,Arrays.asList("D1","D2","D3","D4","D5","D6","D7","D8","D9","D0"),198,fit);
        check(numbers!=null && numbers.rows==5 && numbers.cells.get("D1").y==200 &&
                numbers.cells.get("DEL").y==300 && numbers.cells.get("q").y==0,"drag strip inside");
        KeyboardLayout both=KeyboardEdit.addStrip(numbers,false);
        check(KeyboardPacking.strip(both,Arrays.asList("LEFT","RIGHT"),0,fit)==null,"row limit");
        check(initial.equals(page.encode()),"draft intact");
        KeyboardLayout shrunk=KeyboardEdit.sizeEach(page,Collections.singletonList("q"),68,true);
        check(shrunk!=null && fit.small(shrunk).contains("q"),"short key detection");
        check(fit.repair(shrunk)!=null && fit.small(fit.repair(shrunk)).isEmpty(),"height repair");
        KeyboardLayout crowded=new KeyboardLayout(page);
        for (int i=0;i<12;i++) {
            String id=i<10 ? LINES[0].substring(i,i+1) : i==10 ? "LEFT" : "RIGHT";
            crowded.cells.put(id,new Box(i*90,0,90,100));
        }
        KeyboardConsistency independent=new KeyboardConsistency(Collections.singletonList(crowded));
        check(independent.differences.isEmpty() && independent.crowded(360,640).size()==1,
                "a single keyboard is also inspected");
        check(crowded.problem()==null && !fit.small(crowded).isEmpty() && fit.repair(crowded)==null,"impossible row stays unchanged");
        check(KeyboardPacking.insert(crowded,"EMOJI","q",true,fit)==null,"no more squeezing");
        SharedPreferences prefs=new SharedPreferences();
        KeyboardDrafts drafts=new KeyboardDrafts(prefs,null,"qwerty");
        KeyboardDrafts.Draft draft=drafts.get("qwerty");
        draft.edit(crowded);
        check(drafts.tooSmall(360,640,4)==draft && !drafts.save(prefs,null) && prefs.getString(key("qwerty"),null)==null,
                "reject unusable geometry at save");
        draft.step(false);
        check(drafts.tooSmall(360,640,4)==null && drafts.save(prefs,null),"restore and save");
        // Leave an 82-unit gap: a valid legacy cell, but not a safe tool key.
        KeyboardLayout gap=new KeyboardLayout("qwerty");
        gap.cells.remove("q");
        gap.cells.put("w",new Box(82,0,134,100));
        KeyboardLayout added=KeyboardEdit.add(gap,Collections.singletonList("CLIP"),fit);
        check(added!=null && fit.small(added).isEmpty() && added.cells.get("CLIP").w>=fit.width("CLIP"),
                "tap add never fills a narrow gap");
        KeyboardLayout hand=new KeyboardLayout("hand");
        check(KeyboardPacking.place(hand,"LEFT",550,220,KeyboardFit.reference(hand))==null,"do not split pad blindly");
    }

    private static int area(KeyboardLayout layout) {
        int total=0;
        for (Box b:layout.cells.values()) total+=b.w*b.h;
        return total;
    }

    private static void fill() {
        for (String mode:KeyboardLayout.modes()) {
            KeyboardLayout layout=new KeyboardLayout(mode);
            for (int preset=0;preset<PRESETS.length;preset++) {
                layout.presetCells(preset);
                KeyboardLayout filled=KeyboardFill.fill(layout,new java.util.ArrayList<>(layout.cells.keySet()),true,true);
                check(filled!=null && filled.problem()==null && area(filled)==WIDTH*filled.height(),"cover "+mode+preset);
                for (String id:layout.cells.keySet()) {
                    List<String> selected=Collections.singletonList(id);
                    KeyboardLayout kept=KeyboardFill.remove(layout,selected,false);
                    check(kept.at(layout.cells.get(id).x,layout.cells.get(id).y)==null,"keep gap "+mode+id);
                    KeyboardLayout out=KeyboardFill.remove(layout,selected,true);
                    check(out.geometryProblem()==null && !out.cells.containsKey(id),"removed "+mode+id);
                    check(area(out)>=area(kept),"grow only "+mode+id);
                    check((out.problem()==null)==optional(id),"minimal requirements "+mode+id);
                    KeyboardDrafts.Draft draft=new KeyboardDrafts.Draft(layout);
                    draft.edit(out);
                    KeyboardLayout restored=draft.restoreOrAdd(selected);
                    check(restored!=null && restored.encode().equals(layout.encode()),"restore "+mode+id);
                }
            }
        }
        KeyboardLayout q=new KeyboardLayout("qwerty");
        List<String> punctuation=Arrays.asList("DOT","COMMA","LANG");
        KeyboardLayout filled=KeyboardFill.remove(q,punctuation,true);
        check(filled.cells.get("a").equals(q.cells.get("a")),"keep untouched margins");
        for (int x=0;x<WIDTH;++x) check(filled.at(x,350)!=null,"no gaps on bottom");
        KeyboardLayout gap=KeyboardFill.remove(q,Collections.singletonList("DOT"),false);
        KeyboardLayout isolated=KeyboardFill.fill(gap,Collections.singletonList("SPACE"),true,false);
        check(isolated.cells.get("SPACE").w==q.cells.get("SPACE").w+q.cells.get("DOT").w,"space claims vacancy");
        KeyboardLayout t9=KeyboardFill.remove(new KeyboardLayout("t9"),Collections.singletonList(RAIL),true);
        check(t9.problem()==null && area(t9)==WIDTH*t9.height(),"three independent rows reclaim the rail");
        for (int i=0;i<3;i++) check(t9.cells.get("T"+(1+3*i)).x==0,"no empty edge");
        check(KeyboardLayout.decode("t9",t9.encode(),false).cells.equals(t9.cells),"no rail on reload");
        KeyboardLayout req=KeyboardFill.remove(q,Arrays.asList("LANG","SYM","NUM"),true);
        check(req.missing().equals(Collections.singletonList("SYM")),"symbol fallback absent");
        req.tools=req.tools.add(KeyboardTools.SYMBOLS).remove(0);
        check(req.missing().equals(Collections.singletonList("LANG")),"mode fallback absent");
        req.tools=req.tools.add(0);
        check(req.problem()==null,"toolbar provides alternative entry points");
    }

    private static void toolbar() {
        KeyboardTools base=KeyboardTools.DEFAULT;
        KeyboardTools.Strip normal=base.strip(320,0), wider=base.resize(1,250).strip(320,0);
        check(wider.right[1]-wider.left[1]>normal.right[1]-normal.left[1]+20,
                "toolbar weights have a visible effect on small phones");
        KeyboardTools tools=base.remove(4).resize(1,215).move(1,6).add(8).add(4);
        check(base.weight(1)==100 && base.index(1)==1 && tools.id(6)==1 && tools.weight(1)==215,"stable identity");
        check(tools.move(1,0).id(0)==1 && tools.move(1,0).id(1)==0,"move both directions");
        for (String malformed:new String[]{"0:50.0:50","0:49","2:251","x:10","10:100","1:050","0:100."}) {
            try { KeyboardTools.decode(malformed); check(false,"malformed "+malformed); }
            catch (IllegalArgumentException expected) { check(true,"malformed rejected"); }
        }
        for (int width:new int[]{120,155,200,225,280,320,360,441,850}) {
            Set<Integer> seen=new LinkedHashSet<>();
            int from=0;
            do {
                KeyboardTools.Strip s=tools.strip(width,from);
                float x=6;
                for (int i=0;i<tools.size();i++) {
                    int id=tools.id(i);
                    if (s.right[id]<=0) continue;
                    check(seen.add(id) && x==s.left[id] && s.right[id]>s.left[id],"toolbar order "+width);
                    x=s.right[id];
                }
                check(Math.abs(x-(s.paged?s.more:width-6))<.01,"toolbar trailing edge");
                from=s.next;
            } while (from>0);
            check(seen.size()==tools.size(),"all tools visible "+width);
        }
        for (String mode:KeyboardLayout.modes()) {
            KeyboardLayout page=new KeyboardLayout(mode);
            page.digitOne=mode.equals("t9");
            String old=page.encode();
            KeyboardDrafts.Draft draft=new KeyboardDrafts.Draft(page);
            KeyboardLayout changed=new KeyboardLayout(page);
            changed.tools=tools;
            draft.edit(changed);
            String saved=draft.page.encode();
            check(saved.startsWith("4|") && decode(mode,saved,false).encode().equals(saved),"tool round trip");
            draft.step(false);
            check(old.equals(draft.page.encode()),"restore toolbar via undo");
            draft.step(true);
            check(saved.equals(draft.page.encode()),"redo toolbar");
            draft.page.presetCells(UNIFIED);
            check(draft.page.tools.encode().equals(tools.encode()),"presets do not overwrite toolbar");
        }
    }


    private static void bulletin() {
        SharedPreferences p=new SharedPreferences();
        check(!UpdateBulletin.pending(p,0) && UpdateBulletin.pending(p,60),"first launch is eligible");
        check(UpdateBulletin.visit(p,60) && !UpdateBulletin.visit(p,60),"one visit per version");
        p.edit().putBoolean(UpdateBulletin.ENABLED,false).apply();
        check(!UpdateBulletin.visit(p,61),"muted while upgrading");
        p.edit().putBoolean(UpdateBulletin.ENABLED,true).apply();
        check(!UpdateBulletin.visit(p,61) && !UpdateBulletin.visit(p,60),"reenable without replay");
        check(UpdateBulletin.visit(p,62) && !UpdateBulletin.pending(p,62),"next update announced");
    }

    static void run() {
        int before=PredictionProbe.checks;
        presets(); legacy(); library(); packing(); fill(); toolbar(); bulletin();
        System.out.println("Keyboard board / library "+(PredictionProbe.checks-before)+" assertions");
    }

    public static void main(String[] args) { run(); }
}
