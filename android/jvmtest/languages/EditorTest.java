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
        for (LanguageProfile p: LanguageProfile.all()) {
            KeyboardLayout page=batch.get(p.mode).page;
            check(page.name().equals(p.name()) && page.profile==p,p.mode);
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
