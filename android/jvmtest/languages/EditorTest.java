package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Collections;

/** Run with all installed profiles, using the real layout encoder and editor. */
final class EditorTest {
    static int n;
    static void check(boolean ok,String why) {
        n++;
        if (!ok) throw new AssertionError(why);
    }
    static void verify(Context c) {
        SharedPreferences prefs=c.getSharedPreferences("editor-test",0);
        KeyboardDrafts batch=new KeyboardDrafts(prefs);
        check(batch.modes.length==21,"base + downloaded layouts");
        KeyboardConsistency initial=new KeyboardConsistency(prefs);
        check(initial.total()==21 && initial.differences.isEmpty(),"consistent across all installed layouts");
        java.util.List<KeyboardLayout> shuffled=new java.util.ArrayList<>();
        for (String mode:batch.modes) shuffled.add(batch.get(mode).page);
        java.util.Collections.reverse(shuffled);
        check(initial.signature.equals(new KeyboardConsistency(shuffled).signature),"installation order is not a layout change");
        KeyboardLayout english=batch.get("english").page;
        for (String mode:batch.modes) {
            KeyboardLayout k=batch.get(mode).page;
            check(k.preset()==KeyboardLayout.UNIFIED && k.problem()==null,"uniform default "+mode);
            for (String key:new String[]{"LANG","NUM","SPACE","SYM","ENTER","DEL","SHIFT","COMMA","DOT"}) {
                KeyboardLayout.Box old=english.cells.get(key);
                if (!new KeyboardConsistency.Entry(k).compares(key)) continue;
                check(old.offset(0,k.height()-english.height()).equals(k.cells.get(key)),mode+" common key "+key);
            }
            check(!k.cells.containsKey("EMOJI") && k.cells.get("SPACE").w==324,mode+" wide space");
        }
        KeyboardConsistency.Batch group=new KeyboardConsistency.Batch(prefs);
        check(group.pages.size()==21 && group.active.size()==21,"all installed modes available to batch editor");
        for (int preset=0;preset<KeyboardLayout.PRESETS.length;preset++) {
            KeyboardConsistency.Change plan=group.prepare(prefs,group.pages.keySet(),preset,true);
            if (preset==KeyboardLayout.UNIFIED) {
                check(plan.after.isEmpty(),"matching layouts unchanged");
                continue;
            }
            check(plan.after.size()==21 && plan.write(prefs,false),"apply all "+preset);
            KeyboardConsistency same=new KeyboardConsistency(prefs);
            check(same.reference==preset && same.differences.isEmpty(),"all 21 use same controls "+preset);
            KeyboardLayout example=KeyboardLayout.read(prefs,"english");
            for (String mode:batch.modes) {
                KeyboardLayout k=KeyboardLayout.read(prefs,mode);
                check(k.preset()==preset && k.problem()==null && !k.cells.containsKey("EMOJI"),"matched preset "+mode);
                for (String key:new String[]{"LANG","NUM","SPACE","SYM","ENTER","DEL","SHIFT","COMMA","DOT"}) {
                    if (!new KeyboardConsistency.Entry(k).compares(key)) continue;
                    check(example.cells.get(key).offset(0,k.height()-example.height()).equals(k.cells.get(key)),
                            mode+" shared preset "+preset+" "+key);
                }
            }
            check(plan.write(prefs,true) && new KeyboardConsistency(prefs).differences.isEmpty(),"undo layout group");
        }
        for (LanguageProfile p: LanguageProfile.all()) {
            KeyboardLayout page=batch.get(p.mode).page;
            check(page.name().equals(p.name()) && page.profile==p,p.mode);
            SharedPreferences active=c.getSharedPreferences("layout-check-"+p.mode,0);
            KeyboardLayout moved=new KeyboardLayout(page);
            moved.presetCells(KeyboardLayout.GBOARD_KEYS);
            active.edit().putString(KeyboardLayout.key(p.mode),moved.encode()).apply();
            KeyboardConsistency differences=new KeyboardConsistency(active);
            check(differences.total()==21 && differences.differences.size()==1
                    && differences.differences.get(0).page.mode.equals(p.mode),"detect downloaded keyboard "+p.mode);
            KeyboardConsistency.Change fix=differences.prepare(active,Collections.singleton(p.mode),false);
            check(fix.after.size()==1 && fix.write(active,false)
                    && new KeyboardConsistency(active).differences.isEmpty(),"apply shared preset "+p.mode);
            check(fix.write(active,true) && moved.encode().equals(KeyboardLayout.read(active,p.mode).encode()),
                    "restore external layout "+p.mode);
            for (int preset=0; preset<KeyboardLayout.PRESETS.length; preset++) {
                KeyboardLayout copy=new KeyboardLayout(page);
                copy.presetCells(preset);
                check(copy.preset()==preset && copy.problem()==null,p.mode+": "+copy.problem());
                KeyboardLayout decoded=KeyboardLayout.decode(p.mode,copy.encode(),false);
                check(decoded!=null && decoded.encode().equals(copy.encode()),p.mode+" reload");
                for (String id:copy.cells.keySet()) {
                    KeyboardLayout.Box b=copy.cells.get(id);
                    int x=b.x+b.w/2,y=b.y+b.h/2;
                    check(id.equals(copy.touchAt(x,y,true)),p.mode+" center "+id);
                    float[] a=new float[p.letters.length()];
                    java.util.Arrays.fill(a,.01f);
                    a[0]=.8f;
                    check(id.equals(copy.correctEdge(id,x,y,a)),p.mode+" center moved");
                    check(!KeyboardEdit.select(copy,id,true).isEmpty(),"module "+id);
                    for (int g=0;g<=2;g++) copy.symbols.get(id,g);
                }
                String id=p.letters.substring(0,1);
                copy.cells.remove(id);
                check(copy.problem()!=null && copy.missing().contains(id),"must retain "+id);
                check(KeyboardLayout.decode(p.mode,copy.encode(),false)==null,"strict restore");
                check(KeyboardLayout.decode(p.mode,copy.encode(),true)!=null,"allow draft");
            }
            for(int i=0; i<KeyboardSymbols.NAMES.length; i++) {
                page.symbols.apply(i);
                page.symbols.description(i);
                for(String id:page.cells.keySet()) {
                    for(int gesture: new int[]{KeyboardSymbols.HOLD, KeyboardSymbols.UP}) {
                        if(!page.symbols.supports(id,gesture)) continue;
                        String v=page.symbols.get(id,gesture);
                        check(v.isEmpty()||KeyboardSymbols.valid(v),p.mode+" symbol "+id+"="+v);
                    }
                }
            }
            if(!p.kana()){
                String id=p.letters.substring(0,1);
                check(page.symbols.set(id,KeyboardSymbols.HOLD,"@"),"set map");
                check(KeyboardLayout.decode(page.mode,page.encode(),false)
                        .symbols.get(id,KeyboardSymbols.HOLD).equals("@"),"preserve override");
            }
            page.size=new KeyboardSize(55,95,6,1);
            KeyboardLayout aligned=LanguageKey.align(page,new KeyboardLayout("english"),720,2);
            check(aligned.problem()==null,"switch "+p.mode);
            KeyboardLayout target=LanguageKey.align(aligned,page,720,2);
            check(target.problem()==null && target.profile==p,"back "+p.mode);
            KeyboardGuideState guide=new KeyboardGuideState(prefs);
            guide.select(p.mode);
            check(guide.trialMode().equals(p.mode),"guide selection");
            check(guide.check(guide.target(0),false)==KeyboardGuideState.MATCH,"guide target");
            check(guide.save(prefs),"save from guide");
        }
        check(batch.save(prefs,null),"save independent sizes");
        check(!prefs.contains(KeyboardLayout.key("qwerty")),"no base override");
        KeyboardDrafts fresh=new KeyboardDrafts(prefs);
        for(LanguageProfile p:LanguageProfile.all()) {
            check(fresh.get(p.mode).page.size.row==55,"reload "+p.mode);
        }
        System.out.println(n+" editor assertions");
    }
}
