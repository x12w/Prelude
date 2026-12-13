package com.shurufa.ime;

import android.content.SharedPreferences;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static com.shurufa.ime.PredictionProbe.check;
import static com.shurufa.ime.KeyboardLayout.*;
import static com.shurufa.ime.KeyboardEdit.*;
import static com.shurufa.ime.KeyboardSymbols.*;

final class KeyboardLayoutTests {
    private static void shift() {
        ShiftState s = new ShiftState();
        check(!s.upper() && !s.locked(), "lower at session start");
        s.tap();
        check(s.upper() && !s.locked(), "single tap");
        s.consume();
        check(!s.upper(), "single tap lasts one letter");
        s.tap(); s.tap();
        check(s.upper() && s.locked(), "second tap locks without a deadline");
        s.consume(); s.consume(); s.automatic(false);
        check(s.upper() && s.locked(), "letters and sentence handling preserve lock");
        s.tap();
        check(!s.upper() && !s.locked(), "third tap releases lock");
        s.automatic(true); s.consume();
        check(!s.upper(), "automatic capitalization lasts one letter");
        s.automatic(true); s.tap();
        check(!s.upper(), "cancel sentence capitalization");
        s.tap();
        check(s.locked(), "double tap even at sentence start");
        s.reset(); s.tap(); s.automatic(false);
        check(s.upper() && !s.locked(), "automatic setting cannot clear explicit shift");
        s.reset();
        check(!s.upper(), "session boundaries reset case");
    }

    private static void input() throws Exception {
        TrialTyping t = new TrialTyping(new android.content.Context(), false);
        TrialTyping.Result result = null;
        for (String code : new String[]{"MODE:english", "A", "b", "C", "D", "!", "1", literal("'"), "💡"})
            result = t.input(code, result, null);
        check("AbCD!1'💡".equals(result.text) && result.composing.isEmpty(), "trial literal keys and English case");
        result = t.input("DEL", result, null);
        check("AbCD!1'".equals(result.text), "Unicode deletes as one symbol");
    }

    private static void symbols(KeyboardLayout page) {
        KeyboardSymbols s = page.symbols;
        for (int preset = 0; preset < KeyboardSymbols.NAMES.length; preset++) {
            s.apply(preset);
            for (String id : page.cells.keySet()) for (int gesture = TAP; gesture <= UP; gesture++) {
                String label = s.get(id, gesture);
                if (!label.isEmpty()) check(valid(label), "valid preset symbol "+id+" "+label);
            }
            check(!s.set("DEL", UP, "!") && !s.set("SHIFT", HOLD, "$") && !s.set("a", TAP, "7"),
                    "dedicated functions and primary letters protected");
            if (alphabetic(page.mode))
                check(s.get("q", UP).equals("1") && s.get("q", HOLD).equals(preset == SPLIT ? "!" : "1"),
                        "preset digits/shift for Q");
            if (page.mode.equals("t9"))
                check(s.get("T1", UP).equals("1") && s.set("R9", TAP, "￥"), "T9 numbers and rail");
            String target = alphabetic(page.mode) ? "b" : page.mode.equals("t9") ? "T3" : "COMMA";
            check(s.set(target,HOLD,"💡") && s.set(target,UP,"") && s.set("K1",TAP,"|"), "independent mappings");
            KeyboardLayout copy = decode(page.mode, page.encode(), false);
            check(copy!=null && copy.symbols.get(target,HOLD).equals("💡") && copy.symbols.get(target,UP).isEmpty()
                    && copy.symbols.get("K1",TAP).equals("|") && copy.symbols.preset()==preset, "symbol round trip");
            s.reset(target);
            check(!s.get(target,HOLD).equals("💡"), "reset one key");
        }
        s.apply(DEFAULT);
        for (String invalid : new String[]{"", " ", "\n", "a", "DEL", "EMO:", "AB", "\udc00", "\u202e", "\u200d", "!!"})
            check(!s.set("COMMA", TAP, invalid), "cannot inject "+invalid);
        check(!s.customized(), "presets replace overrides");
    }

    private static void sanity(KeyboardLayout page) {
        check(page.problem()==null && decode(page.mode, page.encode(), false)!=null, "valid layout "+page.mode);
        for (Map.Entry<String, Box> e : page.cells.entrySet()) {
            Box b = e.getValue();
            check(e.getKey().equals(page.at(b.x+b.w/2,b.y+b.h/2)), "center maps to "+e.getKey());
        }
    }

    private static void geometry(KeyboardLayout page) {
        String id = page.mode.equals("t9") ? "T1" : alphabetic(page.mode) ? "q" : "COMMA";
        String next = page.mode.equals("t9") ? "T2" : alphabetic(page.mode) ? "w" : "DOT";
        List<String> single = select(page, id, false);
        KeyboardLayout exchanged = swap(page, single, select(page,next,false));
        sanity(exchanged);
        check(exchanged.cells.get(id).equals(page.cells.get(next)) && !exchanged.standard(), "swap cells");
        KeyboardLayout hole = remove(page, select(page, next, false));
        Box b = hole.cells.get(id), dest = page.cells.get(next);
        check(hole.at(dest.x,dest.y)==null, "empty area after deletion");
        KeyboardLayout moved = move(hole, single, dest.x-b.x, dest.y-b.y);
        check(moved!=null && moved.cells.get(id).equals(dest), "drag to vacancy");
        check(move(page, single, dest.x-b.x, dest.y-b.y)==null, "cannot overlap keys");
        KeyboardLayout larger = resize(page,single,b.w+15,b.h);
        check(larger!=null && larger.cells.get(id).w==b.w+15, "enlarge in packed grid for "+page.mode);
        sanity(larger);
        check(resize(page,single,10,b.h)==null && page.standard(), "reject too small, no mutation");
        KeyboardLayout cut = remove(page, select(page, "DEL", false));
        check(cut.problem().contains("删除") && decode(page.mode, cut.encode(), false)==null &&
                decode(page.mode,cut.encode(),true)!=null,"missing delete is draft only");
        sanity(add(cut,cut.missing()));
        for (String key : page.cells.keySet()) {
            KeyboardLayout gone = remove(page, select(page,key,false));
            check((gone.problem()==null)==optional(key), "required classification "+page.mode+" "+key);
            check(add(gone, Collections.singletonList(key)).standard(), "restore "+key+" to free position");
        }
        KeyboardLayout extras = addStrip(addStrip(page,true),false);
        sanity(extras);
        check(extras.rows==page.rows+2 && extras.cells.size()==page.cells.size()+18, "extra strips");
        for (String slot : new String[]{"D1","D5","D0","K2","K8"}) {
            KeyboardLayout partial=remove(extras, select(extras,slot,false));
            check(addStrip(partial, KeyboardSymbols.digit(slot)).cells.equals(extras.cells), "fill gap in "+slot);
        }
        KeyboardLayout numbers=addStrip(page,true);
        KeyboardLayout partial=remove(numbers,select(numbers,"D2",false));
        check(addStrip(partial,true).rows==numbers.rows, "no extra row when restoring one digit");
        KeyboardLayout stripped = remove(extras, select(extras,"D1",true));
        check(remove(stripped, select(stripped,"K3",true)).standard(), "remove strips and compact empty rows");
        symbols(extras);
    }

    private static void invalid() {
        KeyboardLayout x = new KeyboardLayout("qwerty");
        for (Box b : new Box[]{new Box(-1,0,108,100),new Box(0,0,109,100),new Box(0,0,31,5),
                new Box(Integer.MAX_VALUE,2,100,100),new Box(0,0,999999999,100)}) {
            x.cells.put("q", b);
            check(x.problem()!=null && decode("qwerty",x.encode(),true)==null, "reject unsafe draft");
        }
        x.resetCells();
        for (String s : Arrays.asList(null,"","abc",x.encode()+"|q,0,0,108,100",x.encode()+"|XXX,0,0,108,100",
                x.encode().replace("|0|","|9|"),x.encode().replace("|0|","|1,DEL.0.33|"),new String(new char[9000])))
            check(decode("qwerty",s,false)==null, "reject damaged layout");
        check(decode("english",x.encode(),false)==null, "wrong mode rejected");
    }

    private static void migration() {
        SharedPreferences prefs = new SharedPreferences();
        check(!customized(prefs),"factory defaults");
        new KeyboardSize(62,86,9,2).save(prefs);
        for (String mode : MODES) check(read(prefs,mode).size.row==62, "inherits previous global size "+mode);
        KeyboardLayout q = read(prefs,"qwerty");
        q.size = KeyboardSize.DEFAULT;
        q.symbols.set("q",HOLD,"≈");
        prefs.edit().putString(key(q.mode),q.encode()).apply();
        check(read(prefs,"qwerty").size.row==54 && read(prefs,"qwerty").symbols.get("q",HOLD).equals("≈")
              && read(prefs,"t9").size.row==62 && read(prefs,"english").symbols.get("q",HOLD).equals("1"),
                "independent persistence and reset");
        prefs.edit().putString(key("t9"),"bad").apply();
        check(read(prefs,"t9").standard() && read(prefs,"t9").size.row==62, "fallback to legacy after corruption");
        prefs.edit().putInt(key("hand"),10).apply();
        check(read(prefs,"hand").problem()==null, "wrong preference type");
    }

    private static void drafts() {
        SharedPreferences p = new SharedPreferences();
        KeyboardDrafts drafts = new KeyboardDrafts(p);
        KeyboardDrafts.Draft q = drafts.get("qwerty"), t = drafts.get("t9");
        check(!drafts.dirty() && drafts.invalid()==null, "pristine pages");
        q.edit(remove(q.page,select(q.page,"a",false)));
        t.edit(addStrip(t.page,true));
        check(drafts.dirty() && drafts.invalid()==q && !customized(p), "unsaved missing key in another tab");
        q.page.size = new KeyboardSize(60,92,8,1);
        q.step(false);
        check(drafts.invalid()==null && q.page.standard() && q.page.size.row==60, "undo without rewriting dimensions");
        check(t.page.cells.containsKey("D1") && !t.undo.isEmpty(), "history isolated by keyboard");
        q.step(true);
        check(drafts.invalid()==q && q.page.size.row==60, "redo invalid draft");
        q.step(false);
        KeyboardLayout custom = new KeyboardLayout(q.page);
        custom.symbols.apply(SPLIT);
        q.edit(custom);
        check(q.redo.isEmpty() && q.page.symbols.preset()==SPLIT, "new symbol change replaces redo branch");
        q.step(false);
        check(q.page.symbols.preset()==DEFAULT && !customized(p), "undo preset without persistence");
    }

    private static void touch() {
        KeyboardLayout q = new KeyboardLayout("qwerty");
        q = swap(q, select(q,"q",false),select(q,"p",false));
        float[] prior = new float[26];
        prior['w'-'a']=1;
        check(q.correctEdge("p",104,50,prior).equals("w"), "edge now borders W after relocation");
        check(q.correctEdge("p",54,50,prior).equals("p"), "center protected even under strong prior");
        check(q.correctEdge("q",975,50,prior).equals("q"), "original QWERTY adjacency no longer applies");
        check(q.correctEdge("p",104,50,null).equals("p"), "no correction in private mode");
        check(q.correctEdge(null,0,123,prior)==null && q.correctEdge("DEL",960,260,prior).equals("DEL"),
              "no correction on gaps or commands");
        List<String> one=select(q,"p",false);
        KeyboardLayout stretched = resizeToFit(q,one,9999,-1);
        check(stretched.problem()==null && stretched.cells.get("p").w>108 && stretched.cells.get("p").h==minH("p"),
                "independent drag limits");
        sanity(stretched);
    }

    /** 可复现的连续编辑。每次都检查原稿、坐标、草稿解码和正式加载的完整性。 */
    private static void editSequences(String mode) {
        Random random = new Random(20261213L + index(mode));
        KeyboardLayout page = new KeyboardLayout(mode);
        for (int i = 0; i < 125; i++) {
            if (page.cells.isEmpty()) page.resetCells();
            String before = page.encode();
            String[] ids = page.cells.keySet().toArray(new String[0]);
            String id = ids[random.nextInt(ids.length)];
            boolean grouped=random.nextBoolean();
            List<String> keys = select(page,id,grouped);
            KeyboardLayout next;
            switch (random.nextInt(7)) {
                case 0: next = remove(page,keys); break;
                case 1: next = add(page,page.missing()); break;
                case 2: next = addStrip(page, random.nextBoolean()); break;
                case 3: next = move(page, keys, random.nextInt(901)-450, random.nextInt(401)-200); break;
                case 4: next = swap(page,keys,select(page,ids[random.nextInt(ids.length)],grouped)); break;
                case 5: next = resizeToFit(page,keys,random.nextInt(1200),random.nextInt(700)); break;
                default: next = new KeyboardLayout(page); next.symbols.apply(random.nextInt(4));
            }
            check(before.equals(page.encode()),"no in-place partial mutation "+mode);
            if (next != null) page=next;
            KeyboardLayout copy=decode(mode,page.encode(),true);
            check(copy!=null && copy.encode().equals(page.encode()),"valid draft "+mode+" step "+i);
            check((decode(mode,page.encode(),false)!=null)==page.missing().isEmpty(),"formal load gate "+mode);
        }
    }

    static void run() throws Exception {
        int before = PredictionProbe.checks;
        shift(); input(); invalid(); migration(); drafts(); touch();
        for (String mode : MODES) {
            KeyboardLayout page = new KeyboardLayout(mode);
            sanity(page);
            geometry(page);
            editSequences(mode);
        }
        KeyboardLayout q = new KeyboardLayout("qwerty");
        KeyboardLayout rows = swap(q, select(q,"q",true), select(q,"a",true));
        check(rows!=null && rows.cells.get("q").y==100 && rows.cells.get("a").y==0,"swap rows");
        check(resize(q,select(q,"q",true),WIDTH,120).problem()==null, "increase row height");
        KeyboardLayout nine = new KeyboardLayout("t9");
        check(resize(nine,select(nine,"T1",true),660,300).problem()==null,"resize number pad as module");
        System.out.println("layout / symbols / Shift "+(PredictionProbe.checks-before)+" assertions");
    }
}
