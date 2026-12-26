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
    private static int switchX(KeyboardLayout layout,int width) {
        int w=layout.size.pixelsWide(width,2);
        KeyboardLayout.Box b=layout.cells.get("LANG");
        return layout.size.leftInset(width-w)+6+Math.round((w-12)*(b.x+b.w/2f)/KeyboardLayout.WIDTH);
    }

    private static float switchY(KeyboardLayout layout,int limit,int sharedRows) {
        int n=Math.max(layout.rows,sharedRows);
        float row=layout.size.rowPixels(n,2,limit);
        KeyboardLayout.Box b=layout.cells.get("LANG");
        return layout.size.dockBottom(n,row,2,limit)+row*(layout.height()-b.y-b.h/2f)/KeyboardLayout.ROW;
    }

    private static KeyboardLayout example(java.util.Random r,String[] modes) {
        KeyboardLayout page=new KeyboardLayout(modes[r.nextInt(modes.length)]);
        page.presetCells(r.nextInt(KeyboardLayout.PRESETS.length),r.nextBoolean());
        if (SeparatorKey.supported(page.mode)) SeparatorKey.place(page,r.nextInt(SeparatorKey.choices(page).length));
        if (r.nextInt(6)==0) page=KeyboardEdit.addStrip(page,r.nextBoolean());
        if (r.nextInt(12)==0 && page.rows==page.baseRows()) page=KeyboardEdit.addStrip(KeyboardEdit.addStrip(page,false),true);
        page.size=new KeyboardSize(44+r.nextInt(29),75+r.nextInt(26),r.nextInt(65),r.nextInt(3));
        return page;
    }

    /** Every pair of different modes across all preset combinations, with
     * the separate split key alongside Shift even on language switches. */
    private static void presetSizes(String[] modes) {
        int[][] windows={{320,568},{360,720},{740,320}};
        int checked=0;
        for (boolean custom:new boolean[]{false,true}) {
            java.util.List<KeyboardLayout> pages=new java.util.ArrayList<>();
            for (String mode:modes) for (int preset=0;preset<KeyboardLayout.PRESETS.length;preset++) {
                KeyboardLayout page=new KeyboardLayout(mode);
                page.presetCells(preset);
                if (mode.equals("qwerty")) check(SeparatorKey.place(page,3),"split preset "+preset);
                pages.add(page);
            }
            KeyboardSize source=custom ? new KeyboardSize(44,80,4,KeyboardSize.LEFT) : KeyboardSize.DEFAULT;
            KeyboardSize target=custom ? new KeyboardSize(62,98,30,KeyboardSize.CENTER) : KeyboardSize.DEFAULT;
            for (KeyboardLayout a:pages) for (KeyboardLayout b:pages) {
                if (a.mode.equals(b.mode)) continue;
                a.size=source;
                b.size=target;
                for (int[] window:windows) {
                    int width=window[0], height=window[1], limit=2*KeyboardSize.heightLimit(height);
                    KeyboardLayout actual=LanguageKey.align(a,b,2*width,2,limit,5);
                    KeyboardFit fit=new KeyboardFit(actual,width,height,5);
                    java.util.List<String> small=fit.small(actual);
                    check(small.isEmpty() && actual.geometryProblem()==null,a.mode+" -> "+b.mode+
                            " at "+width+" dp: "+small);
                    check(Math.abs(switchX(a,width*2)-switchX(actual,width*2))<=2 &&
                            Math.abs(switchY(a,limit,5)-switchY(actual,limit,5))<=2,
                            "preset switch moved "+a.mode+" -> "+b.mode+" at "+width+" dp");
                    checked++;
                }
            }
        }
        System.out.println(checked+" preset transitions checked");
    }

    private static void switches() {
        java.util.Random r=new java.util.Random(8262);
        String[] modes=KeyboardLayout.modes();
        for (int i=0;i<10000;i++) {
            int width=544+2*r.nextInt(670),limit=360+2*r.nextInt(610);
            KeyboardLayout a=example(r,modes), b=example(r,modes);
            if (a.mode.equals(b.mode)) { i--; continue; }
            String saved=b.encode();
            int common=Math.max(a.baseRows(),b.baseRows());
            KeyboardLayout actual=LanguageKey.align(a,b,width,2,limit,common);
            String label="temporary targets "+a.mode+" -> "+b.mode+" "+width+"/"+limit;
            KeyboardFit fit=new KeyboardFit(actual,width/2,limit/2+60,common);
            check(actual.problem()==null && fit.small(actual).isEmpty() && saved.equals(b.encode()),label);
            check(Math.abs(switchX(a,width)-switchX(actual,width))<=2 &&
                    Math.abs(switchY(a,limit,common)-switchY(actual,limit,common))<=2,label+" switch position");
        }
        System.out.println("10000 temporary boards checked");
    }

    private static void caret(LanguageProfile p) {
        String raw=p.korean() ? "dkssudgktpdy" : p.japanese() ? p.kana() ? "こんにちは" : "konnichiha" :
                p.code.equals("ru") ? "привет" : "test";
        String visible=ScriptInput.compose(p.code,raw);
        for (int i=0;i<=visible.length();i++) {
            String inserted=p.korean()?"dk":p.japanese()?"あ":p.code.equals("ru")?"а":"x";
            ScriptInput.Edit edit=ScriptInput.edit(p,raw,i,inserted);
            String want=visible.substring(0,i)+ScriptInput.compose(p.code,inserted)+visible.substring(i);
            check(ScriptInput.compose(p.code,edit.raw).equals(want),p.mode+" edit "+i);
            check(edit.caret==i+1,p.mode+" caret "+i);
        }
        if (p.japanese() && !p.kana()) {
            for (String syllable:new String[]{"kyo","gakkou","shashin","shinnyou"}) {
                String shown=ScriptInput.japanese(syllable);
                for (int i=1;i<shown.length();i++) {
                    ScriptInput.Edit edit=ScriptInput.edit(p,syllable,i,"あ");
                    check(edit.caret==i+1,syllable+" mapped caret "+i);
                    check(ScriptInput.japanese(edit.raw).equals(shown.substring(0,i)+"あ"+shown.substring(i)),
                            syllable+" insert "+i);
                }
            }
        }
    }

    private static void sharedControl(KeyboardLayout source,KeyboardLayout target,String key) {
        if (!new KeyboardConsistency.Entry(target).compares(key)) return;
        KeyboardLayout.Box actual=target.cells.get(target.controlId(key));
        check(source.cells.get(key).offset(0,target.height()-source.height()).equals(actual),
                target.mode+" shared preset "+target.preset()+" "+key);
    }

    static void verify(Context c) {
        SharedPreferences prefs=c.getSharedPreferences("editor-test",0);
        KeyboardDrafts batch=new KeyboardDrafts(prefs);
        int count=KeyboardLayout.MODES.length + LanguageProfile.all().size();
        check(batch.modes.length==count,"base + downloaded + supplemental layouts");
        presetSizes(batch.modes);
        switches();
        KeyboardConsistency initial=new KeyboardConsistency(prefs);
        check(initial.total()==count && initial.differences.isEmpty(),"consistent across all installed layouts");
        java.util.List<KeyboardLayout> shuffled=new java.util.ArrayList<>();
        for (String mode:batch.modes) shuffled.add(batch.get(mode).page);
        java.util.Collections.reverse(shuffled);
        check(initial.signature.equals(new KeyboardConsistency(shuffled).signature),"installation order is not a layout change");
        KeyboardLayout english=batch.get("english").page;
        for (String mode:batch.modes) {
            KeyboardLayout k=batch.get(mode).page;
            check(k.preset()==KeyboardLayout.UNIFIED && k.problem()==null,"uniform default "+mode);
            for (String key:new String[]{"LANG","NUM","SPACE","SYM","ENTER","DEL","SHIFT","COMMA","DOT"}) {
                sharedControl(english,k,key);
            }
            check(!k.cells.containsKey("EMOJI") && k.cells.get("SPACE").w==324,mode+" wide space");
        }
        KeyboardConsistency.Batch group=new KeyboardConsistency.Batch(prefs);
        check(group.pages.size()==count && group.active.size()==count,"all installed modes available to batch editor");
        for (int preset=0;preset<KeyboardLayout.PRESETS.length;preset++) {
            KeyboardConsistency.Change plan=group.prepare(prefs,group.pages.keySet(),preset,true);
            if (preset==KeyboardLayout.UNIFIED) {
                check(plan.after.isEmpty(),"matching layouts unchanged");
                continue;
            }
            check(plan.after.size()==count && plan.write(prefs,false),"apply all "+preset);
            KeyboardConsistency same=new KeyboardConsistency(prefs);
            check(same.reference==preset && same.differences.isEmpty(),"all layouts use same controls "+preset);
            KeyboardLayout example=KeyboardLayout.read(prefs,"english");
            for (String mode:batch.modes) {
                KeyboardLayout k=KeyboardLayout.read(prefs,mode);
                check(k.preset()==preset && k.problem()==null && !k.cells.containsKey("EMOJI"),"matched preset "+mode);
                for (String key:new String[]{"LANG","NUM","SPACE","SYM","ENTER","DEL","SHIFT","COMMA","DOT"}) {
                    sharedControl(example,k,key);
                }
            }
            check(plan.write(prefs,true) && new KeyboardConsistency(prefs).differences.isEmpty(),"undo layout group");
        }
        for (LanguageProfile p: LanguageProfile.all()) {
            caret(p);
            KeyboardLayout page=batch.get(p.mode).page;
            check(page.name().equals(p.name()) && page.profile==p,p.mode);
            SharedPreferences active=c.getSharedPreferences("layout-check-"+p.mode,0);
            KeyboardLayout moved=new KeyboardLayout(page);
            moved.presetCells(KeyboardLayout.GBOARD_KEYS);
            active.edit().putString(KeyboardLayout.key(p.mode),moved.encode()).apply();
            KeyboardConsistency differences=new KeyboardConsistency(active);
            check(differences.total()==count && differences.differences.size()==1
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
                for (int width:new int[]{272,320,360,720}) {
                    KeyboardFit fit=new KeyboardFit(copy,width,width==720?300:600,5);
                    check(fit.small(copy).isEmpty(),"undersized "+p.mode+" "+width+" "+fit.small(copy));
                }
                java.util.Set<String> available=new java.util.HashSet<>();
                for (java.util.List<KeyboardLibrary.Item> items:new KeyboardLibrary(copy).sections.values())
                    for (KeyboardLibrary.Item item:items) {
                        if (!item.module) available.addAll(item.keys);
                        if (item.missing(copy).isEmpty() && !item.blank()) continue;
                        KeyboardFit narrow=new KeyboardFit(copy,272,500,5);
                        KeyboardLayout added=item.add(new KeyboardDrafts.Draft(copy),narrow);
                        check(added!=null && added.problem()==null && narrow.small(added).isEmpty(),
                                "unusable "+p.mode+"/"+preset+" "+item.title+" "+(added==null?"no space":narrow.small(added)));
                    }
                check(available.containsAll(copy.cells.keySet()) && !available.contains("SEP"),p.mode+" key library");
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
            if (p.kana() || p.keypad()) {
                check(!page.symbols.set(p.letters.substring(0,1),KeyboardSymbols.HOLD,"@"),p.mode+" reserved gesture");
            } else {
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
