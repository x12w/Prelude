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
                check(s.get("q", UP).equals("1") && s.get("q", HOLD).equals(preset != SPLIT ? "1"
                                : page.mode.equals("english") ? "!" : "！"),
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
        String id = page.mode.equals("t9") ? "T1" : page.mode.equals("stroke") ? "S1" : page.mode.equals("zhuyin") ? "\u3109"
                : alphabetic(page.mode) ? "q" : "COMMA";
        String next = page.mode.equals("t9") ? "T2" : page.mode.equals("stroke") ? "S2" : page.mode.equals("zhuyin") ? "\u02c7"
                : alphabetic(page.mode) ? "w" : "DOT";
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

    private static void separators() {
        for (int preset=0; preset<PRESETS.length; preset++) {
            KeyboardLayout q=new KeyboardLayout("qwerty");
            q.presetCells(preset);
            String old=q.encode();
            for (int i=1; i<=3; i++) {
                check(SeparatorKey.place(q,i) && q.problem()==null && q.preset()==preset
                        && SeparatorKey.position(q)==i,"independent split placement "+preset+" "+i);
                KeyboardLayout saved=decode("qwerty",q.encode(),false);
                check(saved!=null && SeparatorKey.position(saved)==i && saved.cells.equals(q.cells),"save split position");
                check(remove(q,Collections.singletonList("SEP")).encode().equals(old),"remove separator and restore neighbour");
            }
            check(SeparatorKey.place(q,0) && q.encode().equals(old),"turn off without changing template");
            q=add(q,Collections.singletonList("SEP"));
            KeyboardLayout moved=swap(q,Collections.singletonList("SEP"),Collections.singletonList("COMMA"));
            check(moved!=null && moved.problem()==null && moved.cells.get("SEP").equals(q.cells.get("COMMA")),
                    "drag split key");
            KeyboardLayout t=new KeyboardLayout("t9");
            t.presetCells(preset);
            check(SeparatorKey.place(t,0) && decode("t9",t.encode(),false).digitOne && t.problem()==null,"nine-key digit 1");
            check(SeparatorKey.place(t,1) && !decode("t9",t.encode(),false).digitOne,"nine-key split 1");
        }
        check(!new KeyboardLayout("english").allowed("SEP") && !new KeyboardLayout("wubi").allowed("SEP"),"only pinyin");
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

        p.edit().putString("mode","t9").putBoolean("key_upper",true).putInt("hw_delay",1200).apply();
        KeyboardDrafts single = new KeyboardDrafts(p,null,"english");
        KeyboardLayout en = single.get("english").page;
        en.size = new KeyboardSize(60,92,8,1);
        en.symbols.apply(SPLIT);
        check(single.snapshot().length==1 && single.save(p,null)
                && "t9".equals(p.getString("mode","")) && p.getString(key("t9"),null)==null
                && en.encode().equals(KeyboardLayout.read(p,"english").encode()),"single layout save preserves selected keyboard");
        check(!upperLabels(p,"english") && upperLabels(p,"qwerty") && handwritingDelay(p,"hand")==1200,
                "old display preference applies only to Chinese codes");
        check(en.label("a").equals("a") && !canStyleLetters("english") && canStyleLetters("t9") && canStyleLetters("wubi"),
                "English canvas shows the unshifted key");
        p.edit().putBoolean(labelKey("english"),true).putInt(delayKey("hand"),500).apply();
        check(!upperLabels(p,"english") && upperLabels(p,"qwerty") && handwritingDelay(p,"fullhand")==1200
                && handwritingDelay(p,"hand")==500,"layout settings independent of siblings");
        boolean rejected=false;
        try { new KeyboardDrafts(p,null,"ext.unavailable"); } catch (IllegalArgumentException expected) { rejected=true; }
        check(rejected,"unavailable keyboard cannot silently edit the first language");
    }

    private static void schemes() {
        KeyboardDrafts drafts = new KeyboardDrafts(new SharedPreferences());
        KeyboardDrafts.Draft q = drafts.get("qwerty"), t = drafts.get("t9");
        KeyboardLayout initial = swap(q.page, select(q.page,"q",false), select(q.page,"p",false));
        initial.symbols.set("a", HOLD, "≈");
        q.edit(initial);
        KeyboardLayout wx = new KeyboardLayout(q.page);
        wx.symbols.apply(WECHAT);
        q.edit(wx);
        check(q.page.cells.equals(initial.cells) && q.page.symbols.get("a",UP).equals("-")
                && q.page.symbols.get("s",UP).equals("/") && q.page.symbols.get("d",UP).equals("：")
                && q.page.symbols.get("z",HOLD).equals("@"), "WeChat-inspired mapping keeps geometry");
        q.page.size = new KeyboardSize(58, 94, 12, 0);
        q.step(false);
        check(q.page.symbols.get("a",HOLD).equals("≈") && q.page.size.row==58 && q.page.cells.equals(initial.cells),
                "undo symbol preset restores overrides and keeps size");
        q.step(true);
        check(q.page.symbols.preset()==WECHAT, "redo symbol preset");
        KeyboardLayout nine = new KeyboardLayout(t.page);
        nine.symbols.apply(SOGOU);
        t.edit(nine);
        q.step(false);
        check(q.page.symbols.get("a",HOLD).equals("≈") && t.page.symbols.get("R4",TAP).equals("、"),
                "other keyboard symbols are independent");
        q.step(true);
        t.step(false);
        check(q.page.symbols.preset()==WECHAT && t.page.symbols.preset()==DEFAULT, "independent undo stacks");
        KeyboardSymbols sg = new KeyboardSymbols("english");
        sg.apply(SOGOU);
        check(sg.get("a",UP).equals("~") && sg.get("s",UP).equals("!") && sg.get("d",HOLD).equals("@")
                && sg.get("x",UP).equals(")"), "Sogou-inspired mapping");
        sg.apply(GBOARD);
        check(sg.get("f",UP).equals("_") && sg.get("f",HOLD).equals("_")
                && sg.get("z",UP).equals("*") && sg.get("h",HOLD).equals("-"), "Gboard-inspired mapping");
        sg.apply(LATIN);
        check(sg.get("f",UP).equals("%"), "saved Latin mapping unchanged");
        for (int id = 0; id < KeyboardSymbols.NAMES.length; id++) {
            sg.apply(id);
            for (int i = 0; i < LETTERS.length(); i++)
                check(valid(sg.get(LETTERS.substring(i, i+1),UP)), "valid letter in every scheme");
        }
    }

    private static void chineseSymbols() {
        for (String mode:MODES) {
            if (mode.equals("english")) continue;
            KeyboardSymbols s=new KeyboardSymbols(mode);
            for (int preset=0;preset<KeyboardSymbols.NAMES.length;preset++) {
                s.apply(preset);
                if (preset==LATIN) {
                    check(s.get("COMMA",TAP).equals(",") && s.get("DOT",TAP).equals("."),
                            "explicit English preset stays literal");
                    continue;
                }
                check(s.get("COMMA",TAP).equals("，") && s.get("DOT",TAP).equals("。"),mode+" Chinese bottom row");
                for (String id:("COMMA DOT D1 D9 D0 R0 R1 R2 R3 R4 R5 R6 R7 R8 R9 T1 T2 T3 T4 T5 T6 T7 T8 T9 "+
                        "K1 K2 K3 K4 K5 K6 K7 K8 q w e r t y u i o p a s d f g h j k l z x c v b n m").split(" ")) {
                    for (int g=TAP;g<=UP;g++) {
                        String value=s.get(id,g);
                        check(value.isEmpty() || !",.?!:;()[]{}<>\"'\\`~".contains(value),
                                mode+" preset "+preset+" id "+id+" gesture "+g+": "+value);
                    }
                }
            }
            s.apply(GBOARD);
            check(s.set("DOT",TAP,".") && s.set("COMMA",UP,"?"),"choose literal English punctuation");
            KeyboardSymbols saved=new KeyboardSymbols(mode);
            saved.decode(s.encode());
            check(saved.get("DOT",TAP).equals(".") && saved.get("COMMA",UP).equals("?"),
                    "manual mapping wins after reload");
            saved.reset("DOT");
            check(saved.get("DOT",TAP).equals("。"),"reset restores localized punctuation");
            if (mode.equals("t9")) check(s.description(GBOARD).contains("，。？！"),"rail example matches keys");
        }
        KeyboardSymbols en=new KeyboardSymbols("english");
        check(en.get("COMMA",TAP).equals(",") && en.get("DOT",TAP).equals(".")
                && en.get("D1",UP).equals("!"),"English unchanged");
    }

    private static void classic() {
        for (String mode : MODES) {
            KeyboardLayout base = new KeyboardLayout(mode);
            base.size = new KeyboardSize(60, 92, 16, 0);
            KeyboardLayout layout = new KeyboardLayout(base);
            layout.symbols.apply(BAIDU);
            layout.presetCells(BAIDU_KEYS);
            sanity(layout);
            check(layout.preset() == BAIDU_KEYS && layout.size == base.size && layout.symbols.preset() == BAIDU,
                    "template respects size and symbols");
            KeyboardLayout reloaded = decode(mode, layout.encode(), false);
            check(reloaded.preset() == BAIDU_KEYS && reloaded.size.row == 60 && reloaded.size.width == 92
                    && reloaded.size.bottom == 16, "classic round trip");
            check(optional("NUM") && !layout.symbols.supports("NUM", HOLD), "number opener is an optional function");
            KeyboardLayout cut = remove(layout, Collections.singletonList("NUM"));
            check(cut.problem() == null && cut.preset() == -1 && !cut.cells.containsKey("NUM"), "optional num key");
            sanity(add(cut, Collections.singletonList("NUM")));
            KeyboardDrafts.Draft draft = new KeyboardDrafts.Draft(base);
            draft.edit(layout);
            draft.step(false);
            check(draft.page.standard() && draft.page.symbols.preset() == DEFAULT && !draft.dirty(), "undo changes");
            draft.step(true);
            check(draft.page.preset() == BAIDU_KEYS && draft.page.symbols.preset() == BAIDU, "restore classic selection");
            if (mode.equals("t9")) {
                check(layout.at(800, 350).equals("NUM") && layout.at(1030, 340).equals("ENTER")
                        && layout.at(526, 148).equals("T5"), "nine-key digit position");
                for (int i = 1; i <= 9; i++)
                    check(layout.symbols.get("T"+i, UP).equals("" + i)
                            && layout.symbols.get("T"+i, HOLD).equals("" + i), "nine key shortcuts");
            } else if (alphabetic(mode)) {
                check(layout.at(55, 350).equals("NUM") && layout.at(828, 350).equals("SYM"), "full keyboard bottom");
                String expected = mode.equals("english") ? "1234567890~@#$%&*()'/-_:;、" : "1234567890～@#$%&*（）‘/-_：；、";
                for (int i = 0; i < LETTERS.length(); ++i) for (int gesture : new int[]{HOLD, UP}) {
                    check(layout.symbols.get(LETTERS.substring(i,i+1), gesture).equals(expected.substring(i,i+1)),
                            "classic alternate key " + i);
                }
                check(layout.symbols.get("COMMA", UP).equals("！") && layout.symbols.get("DOT", UP).equals("？"),
                        "bottom punctuation");
            }
            layout.resetCells();
            check(layout.standard() && layout.size.row == 60 && layout.symbols.preset() == BAIDU,
                    "reset layout only");
        }
    }

    private static void independentPresets() {
        for (String mode : MODES) {
            KeyboardLayout base = new KeyboardLayout(mode);
            base.size=new KeyboardSize(65,91,22,0);
            for (int preset=0; preset<PRESETS.length; preset++) {
                base.symbols.apply(SOGOU);
                String id=alphabetic(mode)?"q":mode.equals("t9")?"T1":"COMMA";
                base.symbols.set(id, HOLD, "≈"); base.symbols.set(id, UP, "∞");
                String saved=base.symbols.encode();
                base.presetCells(preset);
                sanity(base);
                check(base.preset()==preset && base.size.row==65 && base.symbols.encode().equals(saved),
                        "physical preset preserves symbols, gestures and size");
                Box lang=base.cells.get("LANG");
                check(lang.equals(new Box(140,base.height()-100,130,100)) && base.cells.get("NUM")!=null,
                        "fixed position in "+mode+" preset "+preset);
                KeyboardSymbols map=base.symbols;
                for(int g=0;g<4;g++) {
                    map.gestures(g);
                    KeyboardLayout decoded=decode(mode,base.encode(),false);
                    KeyboardSymbols copy=decoded.symbols;
                    check(decoded.preset()==preset && copy.gestures()==g && copy.get(id,HOLD).equals("≈")
                            && copy.get(id,UP).equals("∞"), "gesture mask preserves contents");
                    check(copy.effective(id,HOLD).equals((g&HOLD)==0?"":"≈")
                            && copy.effective(id,UP).equals((g&UP)==0?"":"∞"), "only enabled gesture has action");
                    check(!copy.effective("COMMA",TAP).isEmpty(), "tap remains enabled");
                    copy.apply(BAIDU);
                    check(copy.gestures()==g && decoded.preset()==preset, "preset never enables a gesture");
                }
            }
            for (int gesture = 0; gesture <= BOTH; gesture++) {
                base.symbols.gestures(gesture);
                for (int scheme=0; scheme<KeyboardSymbols.NAMES.length; scheme++) {
                    String line=base.symbols.description(scheme);
                    check(!line.isEmpty() && ((gesture&HOLD)!=0 || !line.contains("长按"))
                            && ((gesture&UP)!=0 || !line.contains("上滑")), "only advertise active gestures");
                }
            }
            KeyboardLayout removed=remove(base,Collections.singletonList("NUM"));
            SharedPreferences prefs=new SharedPreferences();
            prefs.putString(key(mode),removed.encode());
            check(!read(prefs,mode).cells.containsKey("NUM"),"retain explicit removal after upgrade");
        }
        SharedPreferences p=new SharedPreferences();
        String old="1|t9|62,90,10,2,4|4,T1.1.8776|RAIL,0,0,240,300";
        for(int i=0;i<9;i++) old+="|T"+(i+1)+","+(240+i%3*200)+","+(i/3*100)+",200,100";
        old+="|DEL,840,0,240,100|CLEAR,840,100,240,100|ENTER,840,200,240,200"
                +"|SYM,0,300,240,100|LANG,240,300,200,100|SPACE,440,300,400,100";
        p.putString(key("t9"),old);
        KeyboardLayout upgraded=read(p,"t9");
        check(upgraded.standard() && upgraded.cells.containsKey("NUM") && upgraded.size.row==62
                && upgraded.symbols.get("T1",HOLD).equals("≈") && upgraded.symbols.gestures()==BOTH,
                "0.1.49 template gains number key but keeps size and overrides");
        p.putString(key("t9"),old.replace("SPACE,440,300,400","SPACE,440,300,380"));
        check(!read(p,"t9").cells.containsKey("NUM"), "never replace edited legacy canvas");
    }

    private static int switchX(KeyboardLayout page, int screen) {
        Box b = page.cells.get("LANG");
        int w = page.size.pixelsWide(screen, 2);
        return page.size.leftInset(screen-w)+6+Math.round((w-12)*(b.x+b.w/2f)/WIDTH);
    }

    private static int switchY(KeyboardLayout page) {
        Box b = page.cells.get("LANG");
        return Math.round(2*page.size.bottom + 2*page.size.row*(page.height()-b.y-b.h/2f)/ROW);
    }

    private static float limitedY(KeyboardLayout keyboard, int limit) {
        float row = keyboard.size.rowPixels(keyboard.rows,2,limit);
        int height = (int)(2*(KeyboardSize.BAR+2*KeyboardSize.PAD)+row*keyboard.rows);
        Box key = keyboard.cells.get("LANG");
        return keyboard.size.bottomPixels(height,2,limit) + row*(keyboard.height()-key.y-key.h/2f)/ROW;
    }

    private static void constrained(KeyboardLayout a, KeyboardLayout b, int width, int limit) {
        String original = b.encode();
        KeyboardLayout next = LanguageKey.align(a,b,width,2,limit);
        check(next.problem()==null && Math.abs(switchX(a,width)-switchX(next,width))<=2
                && Math.abs(limitedY(a,limit)-limitedY(next,limit))<=2 && original.equals(b.encode()),
                "switch in limited viewport " + width + "/" + limit);
    }

    private static void floating(KeyboardLayout a, KeyboardLayout b, int width, float x, float y) {
        if (a.mode.equals("fullhand") || b.mode.equals("fullhand")) return;
        int height = width > 1200 ? 658 : 1296;
        int base = width > 1200 ? Math.min(width/2,880) : (int)(width*.88f);
        float scale = width > 1200 ? 1.56f : 1.76f;
        int w = a.size.pixelsWide(base,2);
        float row = Math.min(scale*a.size.row, a.size.rowPixels(a.rows,2,height-52));
        Box k = a.cells.get("LANG");
        float anchorX = (width-w)*x+6+(w-12)*(k.x+k.w/2f)/WIDTH;
        float anchorY = (height-(int)(row*a.rows+160))*y+154+row*(k.y+k.h/2f)/ROW;
        LanguageKey.Floating pos = new LanguageKey.Floating();
        pos.capture(anchorX,anchorY);
        String original = b.encode();
        KeyboardLayout next = LanguageKey.floating(a,b);
        k=next.cells.get("LANG");
        pos.fit(k,next.rows,width,height,52,2,b.size.pixelsWide(base,2),
                Math.min(b.size.row*scale,b.size.rowPixels(b.rows,2,height-52)));
        float dx = pos.left+6+(pos.width-12)*(k.x+k.w/2f)/WIDTH-anchorX;
        float dy = pos.top+154+pos.row*(k.y+k.h/2f)/ROW-anchorY;
        check(pos.available() && next.problem()==null && original.equals(b.encode()) && Math.abs(dx)<=2 && Math.abs(dy)<=2
                && pos.top>=0 && pos.left>=0 && pos.width+pos.left<=width && pos.top+(int)(160+pos.row*next.rows)<=height,
                "keep floating window in bounds and return key fixed");
        pos.clear();
        check(!pos.available(),"drag frees temporary placement");
    }

    private static void languagePositions() {
        for(String mode : MODES) {
            if (mode.equals("english")) continue;
            KeyboardLayout a = new KeyboardLayout(mode), b = new KeyboardLayout("english");
            for(int i=0;i<PRESETS.length;i++) {
                a.presetCells(i); b.presetCells((i+1)%PRESETS.length);
                b.symbols.apply(WECHAT);
                for(int width : new int[]{600,720,1440}) {
                    for(int config : new int[]{0,1,2,3}) {
                        a.size=config==0?KeyboardSize.DEFAULT:new KeyboardSize(48,86,5,config%3);
                        b.size=config==0?KeyboardSize.DEFAULT:new KeyboardSize(60,92,26,(config+1)%3);
                        String initial=b.encode();
                        KeyboardLayout next=LanguageKey.align(a,b,width,2);
                        check(next.problem()==null && next.symbols.preset()==WECHAT && b.encode().equals(initial),
                                "temporary layout never rewrites English settings");
                        check(Math.abs(switchX(a,width)-switchX(next,width))<=2 && Math.abs(switchY(a)-switchY(next))<=2,
                                "switch center "+mode+"/"+i+" at "+width+" config "+config+": "
                                +switchX(a,width)+","+switchY(a)+" vs "+switchX(next,width)+","+switchY(next));
                    }
                }
            }
        }
        Random combos = new Random(1214);
        int[] screens = {600, 642, 720, 784, 1080, 1440, 2220};
        for (int j = 0; j < 768; j++) {
            KeyboardLayout a = new KeyboardLayout(MODES[combos.nextInt(5)]), b = new KeyboardLayout("english");
            a.presetCells(combos.nextInt(5));
            b.presetCells(combos.nextInt(5));
            for (KeyboardLayout layout : new KeyboardLayout[]{a,b})
                layout.size = new KeyboardSize(44+combos.nextInt(29), 75+combos.nextInt(26), combos.nextInt(65), combos.nextInt(3));
            if (combos.nextBoolean()) { KeyboardLayout tmp = a; a = b; b = tmp; }
            int width = screens[combos.nextInt(screens.length)];
            String saved = b.encode();
            KeyboardLayout current = LanguageKey.align(a,b,width,2);
            check(Math.abs(switchX(current,width)-switchX(a,width))<=2 &&
                    Math.abs(switchY(current)-switchY(a))<=2 && current.problem()==null && saved.equals(b.encode()),
                    "switch between unequal sizes " + j + "/" + width);
            constrained(a,b,width,360 + (j*67)%394);
            floating(a,b,width,(j%3)*.5f,(j/3%3)*.5f);
        }
        {
            KeyboardLayout a = new KeyboardLayout("fullhand"), b = new KeyboardLayout("english");
            a.presetCells(WECHAT_KEYS);
            b.presetCells(GBOARD_KEYS);
            a.size = new KeyboardSize(47,100,64,KeyboardSize.CENTER);
            b.size = new KeyboardSize(44,80,53,KeyboardSize.RIGHT);
            constrained(a,b,642,370);
        }
        KeyboardLayout base=new KeyboardLayout("qwerty");
        KeyboardLayout custom=swap(base,Collections.singletonList("LANG"),Collections.singletonList("DOT"));
        KeyboardLayout en=new KeyboardLayout("english");
        KeyboardLayout temporary=LanguageKey.align(custom,en,720,2);
        check(temporary.problem()==null && temporary.cells.get("LANG").equals(custom.cells.get("LANG"))
                && en.standard() && LanguageKey.align(custom,custom,720,2)==custom,"round trip of custom language slot");
    }

    private static void motion() {
        KeyboardMotion m = new KeyboardMotion();
        m.changed(10, false);
        check(m.row(10, 1)==0 && m.width(0,80,1,1)==80, "first paint without movement");
        m.changed(110, true);
        check(m.row(110,1)==1 && m.width(0,40,1,m.row(110,1))==49, "bounded compression");
        m.changed(125, true);
        check(m.row(157,1)==.125f && m.width(0,95,1,m.row(157,1))==94.5f, "second pass keeps clock and readable padding");
        m.changed(170, true);
        check(m.row(170,1)==0 && m.width(0,60,1,0)==60, "typing cancels repeating transitions");
        m.changed(300, true);
        check(m.row(300,0)==0 && m.row(394,1)==0 && m.row(299,1)==0, "zero scale, completion and clock reset");
        check(m.width(0,57,1,1)==60 && m.width(99,12,1,1)==12, "last painted width, bounded array");
        m.finishRow(0);
        m.changed(500,true);
        check(m.width(0,20,1,1)==20, "removed slot forgotten");
        m.reset();
        check(m.row(501,1)==0, "reset across windows");
        KeyboardMotion.Press p = new KeyboardMotion.Press(Arrays.asList("你","你好"), Arrays.asList("","补"), "ni'hao", 1);
        check(p.resolve(Arrays.asList("你好","你"),Arrays.asList("补",""),"nihao")==0, "track word across reranking");
        check(p.resolve(Arrays.asList("你好","你"),null,"nihao")==-1, "reject badge change");
        check(p.resolve(Arrays.asList("你好","你"),Arrays.asList("补",""),"niha")==-1, "reject new input");
        check(p.resolve(Collections.singletonList("你"),null,"nihao")==-1, "reject disappeared word");
    }

    private static void touch() {
        KeyboardLayout q = new KeyboardLayout("qwerty");
        check(swap(q,java.util.Arrays.asList("q","ㄅ"),Collections.singletonList("p"))==null
                && swap(q,Collections.singletonList("q"),Collections.singletonList("ㄅ"))==null,
                "reject a stale key or group after switching layouts");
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
                default: next = new KeyboardLayout(page); next.symbols.apply(random.nextInt(KeyboardSymbols.NAMES.length));
            }
            check(before.equals(page.encode()),"no in-place partial mutation "+mode);
            if (next != null) page=next;
            KeyboardLayout copy=decode(mode,page.encode(),true);
            check(copy!=null && copy.encode().equals(page.encode()),"valid draft "+mode+" step "+i);
            check((decode(mode,page.encode(),false)!=null)==page.missing().isEmpty(),"formal load gate "+mode);
        }
    }

    private static void guide() {
        check(KeyboardGuideState.split(512,296) && KeyboardGuideState.split(732,336), "landscape keeps trial and tabs side by side");
        check(!KeyboardGuideState.split(320,488) && !KeyboardGuideState.split(360,708), "portrait keeps full keyboard width");
        SharedPreferences prefs = new SharedPreferences();
        prefs.putString("mode","wubi");
        prefs.putInt("theme_mode",2);
        KeyboardGuideState s = new KeyboardGuideState(prefs);
        check(s.primary().equals("wubi") && s.page().mode.equals("wubi"),"use current input on repeated guide");
        s.select("t9");
        s.page().presetCells(BAIDU_KEYS);
        s.page().symbols.apply(SOGOU);
        s.page().symbols.gestures(UP);
        s.page().size = new KeyboardSize(48,90,20,KeyboardSize.RIGHT);
        s.setRow(61);
        s.select("english"); s.setRow(99);
        check(s.primary().equals("t9") && s.page().size.row==KeyboardSize.MAX_ROW,"English trial keeps Chinese default");
        String[] draft = s.snapshot();
        KeyboardGuideState rotated = new KeyboardGuideState(prefs);
        rotated.restore(draft);
        check(Arrays.equals(rotated.snapshot(),draft) && rotated.primary().equals("t9") &&
                rotated.page().mode.equals("english"),"rotation retains selection and unsaved edits");
        KeyboardDrafts editor = new KeyboardDrafts(prefs,rotated.drafts.snapshot());
        KeyboardLayout layout=editor.get("t9").page;
        check(layout.preset()==BAIDU_KEYS && layout.size.row==61 && layout.size.width==90 &&
                layout.size.bottom==20 && layout.size.align==KeyboardSize.RIGHT &&
                layout.symbols.preset()==SOGOU && layout.symbols.gestures()==UP,"start from quick adjustments");
        check(!editor.dirty() && prefs.getString(key("t9"),"").equals("") &&
                prefs.getString("mode","").equals("wubi"),"leaving without accepting is non-destructive");
        editor.get("qwerty").page.presetCells(GBOARD_KEYS);
        editor.get("t9").page.cells.remove("DEL");
        check(!editor.save(prefs, "t9") && !rotated.drafts.restore(editor.snapshot())
                && Arrays.equals(rotated.snapshot(),draft) && prefs.getString(key("qwerty"),"").isEmpty(),
                "invalid layouts cannot partially overwrite guide or settings");
        editor.get("t9").page.presetCells(BAIDU_KEYS);
        check(rotated.drafts.restore(editor.snapshot()) && rotated.save(prefs), "valid edits accepted");
        check(prefs.getString("mode","").equals("t9") && prefs.getInt("theme_mode",-1)==2 &&
                prefs.getString(key("hand"),"").isEmpty() && read(prefs,"qwerty").preset()==GBOARD_KEYS,
                "only changed keyboards saved");
        rotated.drafts.get("qwerty").page.resetCells();
        check(rotated.save(prefs) && read(prefs,"qwerty").standard() && !rotated.drafts.dirty(),
                "return from trial and restore original keyboard");
        check(!editor.save(prefs,"english") && !editor.save(prefs,"unknown"), "English never overwrites Chinese default");
        KeyboardGuideState trial = new KeyboardGuideState(prefs);
        check(trial.trialMode().equals("t9") && trial.next()==1 && trial.passed()==0,"start with chosen Chinese");
        check(trial.check("你好",true)==KeyboardGuideState.WAITING && trial.passed()==0,"composition not complete");
        check(trial.check("你",false)==KeyboardGuideState.MORE &&
                trial.check("你们",false)==KeyboardGuideState.DIFFERENT,"partial and mistaken input");
        for (int i=0;i<4;i++) {
            trial.practice(i,trial.passed());
            check(trial.trialMode().equals(i==1?"english":"t9"),"switch only for English");
            check(trial.check(new String[]{"你好","Hello ","2026","?!"}[i],false)==KeyboardGuideState.MATCH &&
                    trial.done(i), "mark a finished exercise");
            check(trial.check(KeyboardGuideState.TARGETS[i],false)==KeyboardGuideState.MATCH &&
                    trial.passed()==(2<<i)-1, "do not double count");
            check(trial.check("",false)==KeyboardGuideState.WAITING && trial.done(i),
                    "clear or rotate preserves the badge without reporting a blank input as correct");
        }
        check(trial.allDone() && trial.next()<0 && prefs.getString("mode","").equals("t9"),
                "all exercises leave settings alone");
        trial.practice(1, 5);
        check(trial.next()==3 && !trial.allDone(), "skip previously finished exercise on next");
        trial.practice(3,0);
        check(trial.next()<0,"tests are optional");
    }

    private static void commonPositions(SharedPreferences p) {
        int rows=KeyboardLayout.commonRows(p);
        check(rows==5,"five-row handwriting reserves no extra visible row");
        KeyboardLayout ref=read(p,"english");
        for (int limit:new int[]{360,416,520,720,1420}) for (String mode:MODES) {
            KeyboardLayout page=read(p,mode);
            KeyboardLayout next=LanguageKey.align(ref,page,720,2,limit,rows);
            check(next.encode().equals(page.encode()),"no transient remapping for aligned "+mode+" "+limit);
        }

        // Width changes can move the touch boundaries without moving a centre.
        KeyboardLayout narrow=read(p,"english");
        Box space=narrow.cells.get("SPACE");
        narrow.cells.put("SPACE",new Box(space.x+54,space.y,space.w-108,space.h));
        check(narrow.problem()==null,"valid narrow space");
        KeyboardConsistency width=new KeyboardConsistency(Arrays.asList(narrow,read(p,"qwerty")));
        check(width.differences.size()==1 && width.differences.get(0).keys.contains("SPACE"),
                "warn about a substantially smaller target with the same centre");
        KeyboardLayout shifted=read(p,"english");
        Box lang=shifted.cells.get("LANG");
        shifted.cells.put("LANG",lang.offset(24,0));
        Box num=shifted.cells.get("NUM");
        shifted.cells.put("NUM",new Box(num.x+24,num.y,num.w-24,num.h));
        check(shifted.problem()==null,"valid shifted language key");
        KeyboardConsistency wide=new KeyboardConsistency(Arrays.asList(shifted,read(p,"qwerty")));
        check(wide.differences.size()==1 && wide.differences.get(0).keys.contains("LANG"),"wide-screen offset");
        KeyboardLayout same=read(p,"qwerty");
        same.cells.put("SPACE",narrow.cells.get("SPACE"));
        check(new KeyboardConsistency(Arrays.asList(narrow,same)).differences.isEmpty(),
                "identical custom layouts are not flagged");

        SharedPreferences managed=new SharedPreferences();
        InputChoices.bootstrap(managed);
        InputChoices.save(managed,"en",Collections.singleton("english"),false,false,false);
        InputChoices.save(managed,"zh",new java.util.LinkedHashSet<>(Arrays.asList("qwerty","hand")),true,false,false);
        managed.putString(key("english"),narrow.encode());
        KeyboardConsistency report=new KeyboardConsistency(managed);
        KeyboardConsistency.Change preview=report.prepare(managed,Collections.singleton("english"),false);
        check(!preview.after.isEmpty(),"adjustable physical size");
        InputChoices.setLayout(managed,"hand",false);
        check(KeyboardLayout.commonRows(managed)==4 && !preview.write(managed,false),
                "disabled keyboard no longer sets height or permits stale alignment");
    }

    private static void consistency() {
        SharedPreferences p=new SharedPreferences();
        KeyboardConsistency initial=new KeyboardConsistency(p);
        check(initial.total()==MODES.length && initial.differences.isEmpty(),"aligned defaults incl handwriting & 9 key");
        commonPositions(p);
        KeyboardLayout q=read(p,"qwerty"),en=read(p,"english");
        check(q.cells.get("SPACE").equals(en.cells.get("SPACE")) && q.cells.get("SPACE").equals(new Box(378,300,324,100))
                && !q.cells.containsKey("SEP"),"wide centred space on a clean install");
        check(SeparatorKey.place(q,1) && q.cells.containsKey("SEP") && !q.cells.containsKey("EMOJI")
                && SeparatorKey.spaceFootprint(q).equals(en.cells.get("SPACE"))
                && new KeyboardConsistency(Arrays.asList(en,q)).differences.isEmpty(),"opt-in separator is not a conflict");
        check(SeparatorKey.place(q,0) && q.encode().equals(read(p,"qwerty").encode()),"separator toggle reversible");
        for (String mode:MODES) {
            KeyboardLayout prior=new KeyboardLayout(mode);
            prior.symbols.apply(BAIDU);
            prior.size=new KeyboardSize(60,81,20,KeyboardSize.RIGHT);
            p.edit().putString(key(mode),prior.encode()).apply();
            KeyboardConsistency diff=new KeyboardConsistency(p);
            check(diff.differences.size()==1 && diff.differences.get(0).page.mode.equals(mode),
                    "differences in physical space "+mode);
            diff.keep(p);
            check(new KeyboardConsistency(p).kept(p) && read(p,mode).encode().equals(prior.encode()),"no changes on Keep");
            KeyboardConsistency.Change change=diff.prepare(p,Collections.singleton(mode),true);
            check(change.write(p,false) && new KeyboardConsistency(p).differences.isEmpty(),"aligned and normalized "+mode);
            check(read(p,mode).preset()==UNIFIED,"preset remains identifiable after unification "+mode);
            check(read(p,mode).symbols.encode().equals(prior.symbols.encode()) && read(p,mode).size.isDefault(),
                    "preserve mapping after sync "+mode);
            check(change.write(p,true) && prior.encode().equals(read(p,mode).encode()),"reversible adjustment "+mode);
            p.edit().remove(key(mode)).apply();
        }
        KeyboardLayout alt=read(p,"english");
        alt=swap(alt,Collections.singletonList("e"),Collections.singletonList("w"));
        alt=swap(alt,Collections.singletonList("NUM"),Collections.singletonList("DOT"));
        alt=addStrip(alt,true);
        alt.cells.put("EMOJI",alt.cells.remove("D1"));
        check(alt.cells.get("EMOJI")!=null && alt.problem()==null,"manual expression key on custom strip");
        p.edit().putString(key("english"),alt.encode()).apply();
        KeyboardConsistency custom=new KeyboardConsistency(p);
        check(custom.differences.size()==1 && custom.differences.get(0).keys.containsAll(Arrays.asList("NUM","DOT")),
                "spot moved functions even on extended rows");
        custom.keep(p);
        alt.symbols.set("q",HOLD,"≈");
        p.edit().putString(key("english"),alt.encode()).apply();
        check(new KeyboardConsistency(p).kept(p) && custom.prepare(p,Collections.singleton("english"),false).after.isEmpty(),
                "symbol changes do not nag or get overwritten by stale previews");
        custom=new KeyboardConsistency(p);
        KeyboardConsistency.Change partial=custom.prepare(p,Collections.singleton("english"),false);
        check(partial.write(p,false),"adjust one selected custom layout");
        KeyboardLayout adjusted=read(p,"english");
        check(adjusted.rows==5 && adjusted.cells.get("e").equals(alt.cells.get("e"))
                && adjusted.cells.get("EMOJI").equals(alt.cells.get("EMOJI"))
                && adjusted.symbols.get("q",HOLD).equals("≈") && new KeyboardConsistency(p).differences.isEmpty(),
                "preserve custom letters and independent top strip");
        adjusted.size=new KeyboardSize(55,90,0,0);
        p.edit().putString(key("english"),adjusted.encode()).apply();
        check(!partial.write(p,true),"undo never overwrites a newer edit");
        KeyboardConsistency sized=new KeyboardConsistency(p);
        check(sized.differences.size()==1 && !sized.differences.get(0).layout
                && sized.prepare(p,Collections.singleton("english"),false).after.isEmpty(),"size requires a separate choice");
        KeyboardLayout off=remove(read(p,"t9"),Collections.singletonList("NUM"));
        p.edit().putString(key("t9"),off.encode()).apply();
        KeyboardConsistency both=new KeyboardConsistency(p);
        check(!both.kept(p) && both.differences.size()==2 && sized.prepare(p,Collections.singleton("english"),true)
                .after.isEmpty(),"new differences invalidate acknowledgement and pending preview");
        KeyboardConsistency.Change one=both.prepare(p,Collections.singleton("t9"),false);
        check(one.write(p,false) && one.after.size()==1 && read(p,"t9").cells.containsKey("NUM")
                && read(p,"english").encode().equals(adjusted.encode()),"selective change excludes unselected layout");
    }

    private static void presetGroups() {
        SharedPreferences p=new SharedPreferences();
        for (String id:MODES) {
            KeyboardLayout clean=read(p,id);
            check(!clean.cells.containsKey("EMOJI") && clean.cells.get("SPACE").w==324,"no duplicate expression button "+id);
            int y=clean.height()-ROW;
            KeyboardLayout old=new KeyboardLayout(clean);
            old.cells.put("EMOJI",new Box(378,y,108,ROW));
            old.cells.put("SPACE",new Box(486,y,216,ROW));
            old.size=new KeyboardSize(63,89,12,1);
            old.symbols.apply(BAIDU);
            p.edit().putString(key(id),old.encode()).apply();
            KeyboardLayout upgraded=read(p,id);
            check(upgraded.cells.equals(clean.cells) && upgraded.size.row==63 && upgraded.symbols.preset()==BAIDU,
                    "upgrade exact old template, preserve appearance and gestures "+id);
            if (id.equals("qwerty")) {
                KeyboardLayout split=new KeyboardLayout(clean);
                SeparatorKey.place(split,1);
                p.edit().putString(key(id),split.encode()).apply();
                check(read(p,id).cells.containsKey("SEP") && read(p,id).preset()==UNIFIED,"saved separator stays enabled");
                old=swap(old,Collections.singletonList("q"),Collections.singletonList("w"));
                p.edit().putString(key(id),old.encode()).apply();
                check(read(p,id).cells.equals(old.cells),"manual expressions and letter edits kept");
            }
        }

        InputChoices.bootstrap(p);
        InputChoices.save(p,"zh",new java.util.LinkedHashSet<>(Arrays.asList("qwerty","t9")),true,false,false);
        InputChoices.save(p,"en",Collections.singleton("english"),false,false,false);
        InputChoices.setQuick(p,Arrays.asList("english","t9"));
        InputChoices.disable(p,"en",false);
        KeyboardGuideState guide=new KeyboardGuideState(p);
        String[] prior=guide.snapshot();
        check(guide.preset(BAIDU_KEYS,true) && guide.drafts.get("t9").page.preset()==BAIDU_KEYS
                && guide.drafts.get("qwerty").page.preset()==BAIDU_KEYS && guide.drafts.modes.length==2
                && !guide.drafts.get("qwerty").page.cells.containsKey("EMOJI"),"guide applies to selected inputs");
        check(guide.preset(SOGOU_KEYS,false) && guide.page().preset()==SOGOU_KEYS
                && guide.drafts.get("t9").page.preset()==BAIDU_KEYS,"guide changes current only");
        guide.restore(prior);
        check(guide.page().encode().equals(read(p,guide.page().mode).encode()) &&
                read(p,"qwerty").cells.containsKey("EMOJI"),"guide never saves without confirmation");
        KeyboardConsistency.Batch batch=new KeyboardConsistency.Batch(p);
        check(batch.pages.size()==MODES.length && batch.active.size()==2 && !batch.active.contains("english"),"paused optional targets");
        for (int i=0;i<PRESETS.length;i++) {
            KeyboardConsistency.Change set=batch.prepare(p,batch.pages.keySet(),i,true);
            check(set!=null && set.write(p,false),"batch preset "+i);
            for (String id:MODES) {
                KeyboardLayout a=read(p,id),before=batch.pages.get(id);
                check(a.preset()==i && a.problem()==null && a.size.row==before.size.row &&
                        a.symbols.encode().equals(before.symbols.encode()),"batch preserves size and symbols "+i+id);
            }
            check(!InputChoices.uses(p,"en") && InputChoices.quick(p).equals(Collections.singletonList("t9")),
                    "batch never activates languages or changes shortcuts");
            check(set.write(p,true),"undo batch "+i);
            for (String id:MODES) check(read(p,id).encode().equals(batch.pages.get(id).encode()),"exact undo "+id);
        }
        SharedPreferences other=new SharedPreferences();
        KeyboardConsistency.Batch group=new KeyboardConsistency.Batch(other);
        KeyboardConsistency.Change all=group.prepare(other,group.active,BAIDU_KEYS,true);
        check(all.write(other,false),"apply common Baidu layout");
        other.edit().remove(key("t9")).apply();
        KeyboardConsistency mismatch=new KeyboardConsistency(other);
        check(mismatch.reference==BAIDU_KEYS && mismatch.differences.size()==1 &&
                mismatch.differences.get(0).page.mode.equals("t9"),"new keyboard differs from existing preset family");
        KeyboardConsistency.Change align=mismatch.prepare(other,Collections.singleton("t9"),false);
        check(align.write(other,false) && read(other,"t9").preset()==BAIDU_KEYS &&
                new KeyboardConsistency(other).differences.isEmpty(),"realign to chosen family");
        KeyboardLayout one=read(other,"t9");
        one.size=new KeyboardSize(64,81,25,0);
        other.edit().putString(key("t9"),one.encode()).apply();
        mismatch=new KeyboardConsistency(other);
        check(mismatch.differences.size()==1 && !mismatch.differences.get(0).layout &&
                mismatch.differences.get(0).size,"matching family size difference only");
        KeyboardConsistency.Change classic=batch.prepare(p,Collections.singleton("t9"),BAIDU_KEYS,false);
        check(classic.after.size()==1 && classic.write(p,false) && read(p,"t9").cells.get("ENTER").h==200,
                "opt out of alignment, keep native 9-key controls");
        check(batch.prepare(p,batch.active,STOCK,true)==null,"stale preview rejected");
        check(classic.write(p,true),"single target reversible");
        KeyboardConsistency.Change another=batch.prepare(p,batch.active,SOGOU_KEYS,true);
        p.edit().remove(key("t9")).apply();
        check(!another.write(p,false) && read(p,"qwerty").encode().equals(batch.pages.get("qwerty").encode()),
                "whole batch rejected if any selected key changed");
    }

    static void run() throws Exception {
        int before = PredictionProbe.checks;
        presetGroups(); consistency(); shift(); input(); invalid(); migration(); separators(); drafts(); schemes(); chineseSymbols(); classic(); independentPresets(); languagePositions(); motion(); touch(); guide();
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
