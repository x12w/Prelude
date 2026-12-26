package com.shurufa.ime;

import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Map;
import java.util.Random;

import static android.text.InputType.*;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.KeyboardLayout.*;
import static com.shurufa.ime.PredictionProbe.*;

/** Exercise the actual projection, shared strip, editor privacy and lifecycle. */
final class WindowTests {
    private static void preview() throws Exception {
        FloatingText f=FloatingText.surrounding("早上\n好🐖吗",6,4);
        check(f.text.equals("早上↵好🐖吗") && f.start==6 && f.end==4,"selection and emoji offsets");
        FloatingText mapped=f.anchored(206,204);
        check(mapped.editorOffset(0)==200 && mapped.editorOffset(3)==203
                && mapped.editorOffset(4)==204 && mapped.editorOffset(6)==206
                && mapped.editorOffset(7)==207,"nonzero window offset, reversed selection and newline");
        check(mapped.editorOffset(-1)==-1 && mapped.editorOffset(8)==-1
                && f.editorOffset(0)==-1 && f.anchored(1,3).editorOffset(0)==-1
                && f.anchored(4,5).editorOffset(0)==-1,"unknown, stale and invalid ranges cannot move the cursor");
        check(!mapped.same(f.anchored(306,304)),"identical slices at different locations are not interchangeable");
        check(FloatingText.surrounding("abc",1,4)==null && FloatingText.parts(null,null,null,false)==null,"invalid editor");
        char[] longText=new char[3000];
        Arrays.fill(longText,'语');
        String text=new String(longText);
        f=FloatingText.surrounding(text,980,1737);
        mapped=f.anchored(980,1737);
        check(mapped.editorOffset(0)==820 && mapped.editorOffset(f.start)==980
                && mapped.editorOffset(f.end)==1737 && mapped.editorOffset(f.end+5)==1742,
                "ellipsis spans the entire selection, even after clipping");
        check(f.anchored(1737,980).editorOffset(f.end+5)==1742,"reversed long range");
        check(f.start==FloatingText.BEFORE && f.end==f.start+1 && f.text.length()==f.end+FloatingText.AFTER,
                "bounded context, oversized selection");
        f=FloatingText.parts("🐖"+text.substring(0,159),null,text.substring(0,79)+"🌸",false);
        check(f.text.length()==238 && f.start==159 && f.end==159 && f.text.equals(text.substring(0,238)),
                "don't cut supplementary characters at either edge");
        check(f.same(FloatingText.surrounding(f.text,f.start,f.end)),"consistent legacy reader");

        Field field=ShurufaIME.class.getDeclaredField("fullHand");
        field.setAccessible(true);
        FullHand host=(FullHand)field.get(ime);
        ime.prefs.putBoolean("privacy",false).putBoolean("float_on",false);
        normal();
        check(host.preview==null,"no binding when docked");
        ime.onTool("float");
        check(host.preview==ime.editor,"mirror current editor only");
        ime.prefs.putBoolean("float_preview",false);
        check(host.preview==null,"preview disabled");
        ime.prefs.putBoolean("float_preview",true);
        check(host.preview==ime.editor,"preview restored");
        ime.prefs.putBoolean("privacy",true);
        check(host.preview==null,"privacy clears preview");
        ime.prefs.putBoolean("privacy",false);
        check(host.preview==ime.editor,"privacy exit reads anew");
        ime.onWindowHidden();
        check(host.preview==null,"hide releases editor");
        ime.onWindowShown();
        check(host.preview==ime.editor,"reshow binds current editor");
        EditorInfo other=new EditorInfo();
        other.inputType=TYPE_CLASS_TEXT;
        ime.onStartInput(other,true);
        check(host.preview==null,"restart clears previous field before new view");
        ime.editor=new InputConnection();
        ime.onStartInputView(other,true);
        check(host.preview==ime.editor,"new field after restart");
        ime.onFinishInputView(false);
        check(host.preview==null,"finish view clears mirror");
        finish();
        for (int type:new int[]{TYPE_NULL,PASSWORD,TYPE_CLASS_TEXT|TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                TYPE_CLASS_TEXT|TYPE_TEXT_VARIATION_WEB_PASSWORD,TYPE_CLASS_NUMBER|TYPE_NUMBER_VARIATION_PASSWORD,TYPE_CLASS_TEXT}) {
            start(type,type==TYPE_CLASS_TEXT ? PRIVATE : 0);
            check(host.preview==null,"exclude sensitive type "+type);
            finish();
        }
        for (String hint:new String[]{"密码","登录验证码","SMS verification code","PIN","安全码"}) {
            EditorInfo e=new EditorInfo();
            e.inputType=TYPE_CLASS_TEXT;
            e.hintText=hint;
            ime.editor=new InputConnection();
            ime.onStartInputView(e,false);
            check(host.preview==null,"no mirror for "+hint);
            finish();
        }
        normal();
        check(host.preview==ime.editor,"back to regular field");
        ime.onTool("float");
        check(host.preview==null,"exit floating");
        ime.getResources().getConfiguration().orientation=2;
        ime.prefs.putBoolean("float_preview",false).putBoolean("float_preview",true);
        check(host.preview==ime.editor && !host.isFloating(),"landscape docked preview");
        ime.prefs.putBoolean("privacy",true);
        check(host.preview==null,"private landscape dock");
        ime.prefs.putBoolean("privacy",false);
        check(host.preview==ime.editor,"landscape dock resume");
        ime.prefs.putBoolean("float_preview",false);
        check(host.preview==null,"disable landscape preview");
        ime.getResources().getConfiguration().orientation=1;
        ime.prefs.putBoolean("float_preview",true);
        check(host.preview==null,"portrait dock remains unchanged");
        finish();
    }

    private static void projection(KeyboardLayout layout,int width,int percent) {
        String saved=layout.encode();
        KeyboardSplit k=new KeyboardSplit(layout,width,percent);
        check(saved.equals(layout.encode()),"projection does not alter editor");
        for (Map.Entry<String,Box> item:k.page.cells.entrySet()) {
            Box b=item.getValue();
            check(b.w>0 && b.x>=0 && b.right()<=WIDTH && (b.right()<=k.arm || b.x>=WIDTH-k.arm),
                    "inside bank "+item);
            check(item.getKey().equals(k.touchAt(b.x+b.w/2,b.y+b.h/2,layout.standard())),"centre "+item);
            String key=KeyboardSplit.RIGHT_SPACE.equals(item.getKey()) ? "SPACE" : item.getKey();
            check(key.equals(layout.at(k.sourceX(b.x+b.w/2,b.y+b.h/2),b.y+b.h/2)),"editor inversion "+item);
            Box selected=k.editorBounds(layout.cells.get(key));
            check(selected.contains(b.x+b.w/2,b.y+b.h/2),"editor bounds "+item);
            for (Box other:k.page.cells.values())
                if (other!=b && other.overlaps(b)) throw new AssertionError("overlap "+item);
        }
        for (int y=0;y<layout.height();y+=19)
            check(k.touchAt(k.arm,y,true)==null && k.touchAt(WIDTH-k.arm-1,y,true)==null,
                    "no hit along gap");
        check(!k.page.cells.containsKey(KeyboardSplit.RIGHT_SPACE) ||
                k.page.cells.get(KeyboardSplit.RIGHT_SPACE).x>=WIDTH-k.arm,"space placed on right");
        float[] next=new float[26];
        Arrays.fill(next,1e-6f); next['y'-'a']=1f;
        Box t=k.page.cells.get("t");
        if (t!=null && k.page.cells.get("y")!=null && t.right()==k.arm)
            check(!"y".equals(k.page.correctEdge("t",t.right()-1,t.y+t.h/2,next)),"no correction across gap");
        for (boolean side:new boolean[]{true,false}) {
            KeyboardSplit.Windows fixed=new KeyboardSplit.Windows(k,2*width,672,2,440,84,0,side,1,0,1,0);
            check(fixed.leftX==0 && fixed.rightX==fixed.width-fixed.pane &&
                    fixed.bottom(false)==672 && fixed.bottom(true)==672,"bottom corners");
            for (int i=0;i<6;i++) {
                KeyboardSplit.Windows moved=new KeyboardSplit.Windows(k,2*width,672,2,328,84,52,side,
                        i*.25f,i*.1f,.77f,.27f);
                check(moved.leftX>=0 && moved.leftX+moved.pane<width && moved.rightX>width &&
                        moved.rightX+moved.pane<=2*width && !moved.inKeys(width,500) && !moved.inBar(width,200),
                        "middle clear");
                check(moved.rightX==2*width-moved.pane-Math.round(.77f*moved.horizontal) &&
                        moved.rightY==Math.round(.27f*moved.vertical(true)),"independent drag");
                for (boolean right:new boolean[]{true,false}) {
                    int x=moved.x(right),y=moved.barY(right);
                    check(moved.inBar(x+24,y+10) && !moved.inKeys(x+24,y+10)
                            && moved.inKeys(x+62,moved.keysY(right)+8),"bar and keys disjoint");
                    check(x-moved.barOrigin(right)==(right ? moved.pane : 0)
                            && y>=0 && moved.bottom(right)<=672,"logical bar mapping");
                    check(x-moved.dx(right)==(right ? moved.width-moved.pane : 0)
                            && moved.keysY(right)-moved.dy(right)==moved.bar,"key inverse");
                }
            }
        }
    }

    private static void heightBudget() {
        for (float dp:new float[]{1,1.5f,2,2.625f,3,3.5f}) {
            for (int rows=3;rows<=6;rows++) {
                for (int h=206;h<=460;h+=3) {
                    for (int flags=0;flags<4;flags++) {
                        boolean move=(flags&1)!=0,preview=(flags&2)!=0;
                        int height=Math.round(h*dp);
                        KeyboardSize.WindowFit fit=new KeyboardSize.WindowFit(height,dp,rows,move,preview);
                        check((fit.grip>0)==move && (fit.preview==0 || preview && fit.preview>=Math.round(34*dp)
                                && fit.preview<=Math.round(42*dp)),"window headers");
                        int travel=height-fit.grip-fit.preview-fit.keyboard;
                        check(travel>=0 && travel<=(move ? Math.round(36*dp) : 0),"bounded drag reserve");
                        if (h>=54+rows*30+(move ? 26 : 0))
                            check(KeyboardSize.DEFAULT.rowPixels(rows,dp,fit.keyboard)>=30*dp-.5f,"comfortable row");
                    }
                }
            }
        }
        KeyboardSize.WindowFit small=new KeyboardSize.WindowFit(480,2,4,true,true);
        check(small.preview>0 && small.keyboard>=348 && 480-small.grip-small.preview-small.keyboard>=16,
                "compact landscape retains preview, keys and drag range");
    }

    private static void toolbar() {
        KeyboardTools tools=KeyboardTools.FULL;
        check(tools.has(KeyboardTools.SPLIT) && tools.visible(false).matches(KeyboardTools.DEFAULT),"portrait tools");
        KeyboardLayout q=new KeyboardLayout("qwerty");
        q.tools=q.tools.remove(KeyboardTools.SPLIT);
        check(!KeyboardLayout.decode("qwerty",q.encode(),false).tools.has(KeyboardTools.SPLIT),"remove split");
        q.tools=tools.move(KeyboardTools.SPLIT,0).resize(KeyboardTools.SPLIT,135);
        check(KeyboardLayout.decode("qwerty",q.encode(),false).tools.matches(q.tools),"saved custom slot");
        for (float pane:new float[]{145,168,184,202,241,360,511}) {
            for (KeyboardTools bar:new KeyboardTools[]{tools,tools.add(8),q.tools,tools.remove(1).remove(2).resize(0,220)}) {
                int from=0,seen=0;
                do {
                    KeyboardTools.Strip strip=bar.splitStrip(pane,from);
                    for (int j=0;j<bar.size();j++) {
                        int id=bar.id(j);
                        if (strip.right[id]==0) continue;
                        check(seen++==j && strip.right[id]>strip.left[id] && strip.right[id]<=2*pane &&
                                (strip.right[id]<=pane || strip.left[id]>=pane),"whole toolbar targets");
                    }
                    check(strip.next==0 || strip.next>from,"toolbar forward");
                    from=strip.next;
                } while (from!=0);
                check(seen==bar.size(),"toolbar coverage");
            }
        }
    }

    private static void splitDrafts() {
        android.content.SharedPreferences p=new android.content.SharedPreferences();
        KeyboardLayout normal=new KeyboardLayout("qwerty");
        normal.presetCells(UNIFIED);
        String encoded=normal.encode();
        check(KeyboardSplit.custom(p,normal)==null,"split follows regular by default");
        KeyboardLayout custom=KeyboardEdit.swap(normal,Arrays.asList("q"),Arrays.asList("p"));
        check(custom!=null && KeyboardSplit.save(p,custom),"save separate layout");
        KeyboardLayout saved=KeyboardSplit.custom(p,normal);
        check(normal.encode().equals(encoded) && saved.cells.get("q").equals(normal.cells.get("p")),
                "separate split override, unchanged source");
        check(KeyboardSplit.custom(p,new KeyboardLayout("english"))==null,"separate by mode");
        normal.size=new KeyboardSize(69,90,7,KeyboardSize.RIGHT);
        check(KeyboardSplit.custom(p,normal).size==normal.size,"independent layout follows size settings");
        for (int gap:KeyboardSplit.GAPS) projection(saved,732,gap);
        KeyboardLayout extended=KeyboardEdit.addStrip(saved,true);
        check(extended!=null && SeparatorKey.place(extended,3) && KeyboardSplit.save(p,extended),
                "split-only number row and separator");
        KeyboardLayout reloaded=KeyboardSplit.custom(p,normal);
        check(reloaded.rows==5 && reloaded.cells.containsKey("D0") && reloaded.cells.containsKey("SEP")
                        && !normal.cells.containsKey("D0") && !normal.cells.containsKey("SEP"),
                "independent modules persist without leaking");
        for (int gap:KeyboardSplit.GAPS) projection(reloaded,480,gap);
        KeyboardLayout removed=KeyboardFill.remove(reloaded,Arrays.asList("DOT","COMMA"),true);
        check(removed!=null && KeyboardSplit.save(p,removed) &&
                !KeyboardSplit.custom(p,normal).cells.containsKey("DOT") && normal.cells.containsKey("DOT"),
                "remove punctuation only on split keyboard");
        saved.cells.remove("q");
        check(!KeyboardSplit.save(p,saved) && !KeyboardSplit.save(p,new KeyboardLayout("t9")),
                "reject incomplete or ineligible drafts");
        p.edit().putString(KeyboardSplit.key("qwerty"),"damaged").apply();
        check(KeyboardSplit.custom(p,normal)==null,"safe fallback to automatic layout");
    }

    private static void resizing() {
        for (float d:new float[]{1,1.5f,2,2.625f,3.5f}) {
            int screen=Math.round(400*d), base=Math.round(350*d), rows=4;
            check(FloatingSize.width(0,base,screen,d)==base,"initial floating width");
            check(FloatingSize.width(8,base,screen,d)==Math.round(272*d),"readable narrow window");
            check(FloatingSize.width(600,base,screen,d)==screen,"maximum width");
            int keyboard=Math.round(300*d);
            check(KeyboardSize.dockPreview(Math.round(300*d),d,rows)==Math.round(42*d),"landscape preview");
            check(KeyboardSize.dockPreview(Math.round(190*d),d,rows)==0,"tiny split screen prioritizes keys");
            for (float requested:new float[]{0,18,44,62,180}) {
                float row=FloatingSize.row(requested,44*d,rows,d,keyboard);
                check(row>=30*d && row<=72*d && (int)(row*rows+54*d)<=keyboard,"bounded pitch");
                check(FloatingSize.row(requested,44*d,rows,d,Math.round(162*d))<=27.2f*d,"short screen");
            }
        }
        FloatingSize.Drag drag=new FloatingSize.Drag("port",800,1400,4,2,80,600,700,1250,null,false);
        drag.move(-40,-80);
        check(drag.widthDp==320 && drag.rowDp==50 && Math.round(drag.x(640,.5f)*160)==60
                && Math.round(drag.y(600,1)*800)==650,"fixed lower right");
        drag.move(-1400,-1000);
        check(drag.x(800,.5f)==.5f && drag.y(1400,1)==1,"maxed out");
        drag.move(0,0);
        check(drag.widthDp==300 && drag.rowDp==40,"resize reversible");
        drag=new FloatingSize.Drag("land",1464,672,4,2,80,732,8,672,null,true);
        drag.move(240,-64);
        check(drag.widthDp==486 && drag.rowDp==48 && Math.round(drag.x(972,0)*492)==8,
                "left anchor reachable at screen edge");
        KeyboardSize.WindowFit expanded=new KeyboardSize.WindowFit(672,2,4,true,true);
        check(expanded.expanded>expanded.keyboard && expanded.expanded+expanded.preview+expanded.grip==656,
                "manual enlargement keeps a little travel");
        KeyboardLayout q=new KeyboardLayout("qwerty");
        KeyboardSplit.Windows old=new KeyboardSplit.Windows(new KeyboardSplit(q,840,28),1680,800,2,330,68,52,false,.2f,.7f,.3f,.5f);
        for (int target:new int[]{10,210,258,315,390,1600}) {
            KeyboardSplit layout=new KeyboardSplit(q,840,28,target);
            KeyboardSplit.Windows a=new KeyboardSplit.Windows(layout,1680,800,2,365,68,52,false,0,0,0,0);
            drag=new FloatingSize.Drag("split",1680,800,4,2,80,old.pane,0,0,old,true);
            drag.move(40,80);
            check(drag.widthDp==(old.pane+40)*.5f && drag.rowDp==30,"mirrored split grip");
            KeyboardSplit.Windows b=new KeyboardSplit.Windows(layout,1680,800,2,365,68,52,false,
                    drag.x(a,false,0),drag.y(a,false,0),drag.x(a,true,0),drag.y(a,true,0));
            check(b.leftX>=0 && b.rightX+b.pane<=1680 && b.rightX-b.leftX-b.pane>=80,"clear centre");
            for (int i=0;i<2;i++)
                check(b.bottom(i==1)==old.bottom(i==1),"split independent bottom");
        }
    }

    static void run() throws Exception {
        int start=checks;
        preview();
        resizing();
        splitDrafts();
        heightBudget();
        toolbar();
        for (String m:MODES) {
            KeyboardLayout q=new KeyboardLayout(m);
            check(q.splitCapable()==Arrays.asList("qwerty","double","zhuyin","english","wubi").contains(m),"layout eligibility");
            if (!q.splitCapable()) continue;
            for (int i=0;i<PRESETS.length;i++) {
                q.presetCells(i);
                for (int w:new int[]{480,521,732,1120}) for (int gap:KeyboardSplit.GAPS) {
                    projection(q,w,gap);
                    check(new KeyboardSplit(q,w,gap).page.cells.containsKey(KeyboardSplit.RIGHT_SPACE),"dual space "+i);
                }
            }
        }
        KeyboardLayout custom=new KeyboardLayout("qwerty");
        custom.cells.clear();
        custom.cells.put("a",new Box(0,0,420,200));
        custom.cells.put("b",new Box(420,0,216,100));
        custom.cells.put("c",new Box(636,0,444,100));
        custom.cells.put("d",new Box(420,100,660,100));
        custom.cells.put("SPACE",new Box(0,300,350,100));
        projection(custom,650,44);
        check(!new KeyboardSplit(custom,650,44).page.cells.containsKey(KeyboardSplit.RIGHT_SPACE),
                "off-centre custom space remains intact");
        Random random=new Random(127);
        for (int i=0;i<300;i++) {
            float[] widths=new float[20];
            for (int j=0;j<widths.length;j++) widths[j]=43+random.nextInt(240);
            int pane=150+random.nextInt(360);
            KeyboardSplit.fitCandidates(widths,widths.length,7,pane,1);
            float x=7;
            for (float item:widths) {
                check(item>=36 && (x>=pane-.01f || x+item<=pane+.01f),"whole first-page candidates");
                x+=item;
            }
        }
        System.out.println("Floating preview, split keyboard and toolbar "+(checks-start)+" assertions");
    }
}
