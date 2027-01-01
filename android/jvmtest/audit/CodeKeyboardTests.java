package com.shurufa.ime;

import android.view.inputmethod.InputConnection;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;

import static android.text.InputType.*;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

/** Keyboards whose keys are codes: double pinyin, bopomofo, strokes, Korean keypads and the kana table. */
public final class CodeKeyboardTests {
    private static String keys(CodeKeys codes,String typed) {
        String text="";
        for (char c:typed.toCharArray()) text=codes.type(text,-1,String.valueOf(c)).text;
        return text;
    }

    private static void same(String want,String have,String label) { check(want.equals(have),label+": "+want+" != "+have); }

    private static void doublePinyin() {
        // 今天天气真不错 in every scheme that differs.
        String[][] examples={
                {"flypy","nihc","ni'hao'"},{"flypy","vsgo","zhong'guo'"},{"flypy","aaah","a'ang'"},{"flypy","eren","er'en'"},
                {"flypy","nvlt","nv'lve'"},{"flypy","juxt","ju'xue'"},{"flypy","xkul","xing'shuang'"},
                {"ziranma","nihk","ni'hao'"},{"ziranma","xyuo","xing'shuo'"},{"ziranma","jwvw","jia'zhua'"},
                {"mspy","nihk","ni'hao'"},{"mspy","x;oj","xing'an'"},{"mspy","nyor","nv'er'"},{"mspy","vdud","zhuang'shuang'"},
                {"sogou","x;ol","xing'ai'"},{"sogou","lylt","lv'lve'"},{"abc","asgo","zhong'guo'"},{"abc","eivi","chi'shi'"},
                {"ziguang","uhgo","zhong'guo'"},{"ziguang","x;ii","xing'shi'"},{"pyjj","vygo","zhong'guo'"},{"pyjj","uiii","chi'shi'"},
        };
        for (String[] e:examples) same(e[2],keys(scheme(e[0]),e[1]),e[0]+" "+e[1]);
        for (int i=0;i<DoublePinyin.count();i++) {
            DoublePinyin s=DoublePinyin.get(i);
            java.util.Set<String> reached=new java.util.HashSet<>();
            for (char a='a';a<='z';a++) for (char b:"abcdefghijklmnopqrstuvwxyz;".toCharArray()) {
                String syllable=s.syllable(""+a+b);
                if (syllable==null) continue;
                reached.add(syllable);
                same(syllable+"'",keys(s,""+a+b),s.id+" "+a+b);
                CodeKeys.Edit half=s.erase(syllable+"'",-1);
                same(syllable+"'",s.type(half.text,half.caret,""+b).text,s.id+" correct the second key of "+syllable);
                same("",s.erase(half.text,half.caret).text,s.id+" two keys, two backspaces");
                if (syllable.length()==1) {
                    String line=syllable+"'guo'";
                    for (int at:new int[]{s.input(line,1),CodeKeys.step(line,0,1),CodeKeys.step(line,-1,-1)}) {
                        same("",s.openAt(line,at),"closed vowel "+s.id+" "+syllable);
                        CodeKeys.Edit cut=s.erase(line,at);
                        same(half.text,s.openAt(cut.text,cut.caret),"reopen vowel "+s.id+" "+syllable);
                        same(line,s.type(cut.text,cut.caret,""+b).text,"restore vowel "+s.id+" "+syllable);
                        same("guo'",s.erase(cut.text,cut.caret).text,"remove vowel "+s.id+" "+syllable);
                    }
                }
            }
            for (String syllable:Syllables.ALL) check(reached.contains(syllable) || syllable.equals("lo"),s.id+" cannot type "+syllable);
        }
        DoublePinyin flypy=scheme("flypy");
        same("b'x",keys(flypy,"bx"),"no such syllable: two initials");
        same("b",flypy.erase("b'x",-1).text,"undo an abbreviation");
        same("b'",keys(flypy,"b;").isEmpty() ? "" : keys(flypy,"b;")+"'","unused key");
        CodeKeys.Edit edit=flypy.type("ni'hao'",0,"w");
        same("w'ni'hao'",edit.text,"insert in front");
        edit=flypy.type(edit.text,edit.caret,"o");
        same("wo'ni'hao'",edit.text,"finish in front");
        check(edit.caret==3,"caret after the new syllable "+edit.caret);
        edit=flypy.erase("wo'ni'hao'",CodeKeys.step("wo'ni'hao'",-1,-1));
        same("wo'n'hao'",edit.text,"erase in the middle");
        same("wo'na'hao'",flypy.type(edit.text,edit.caret,"a").text,"replace in the middle");
        check(CodeKeys.step("wo'ni'hao'",-1,-1)==6 && CodeKeys.step("wo'ni'hao'",0,3)==10 && CodeKeys.step("wo'ni'hao'",0,2)==5,"steps");
        same("zh",flypy.hint('v',DoublePinyin.HINT_FOLLOW,""),"initials first");
        same("ong",flypy.hint('s',DoublePinyin.HINT_FOLLOW,"zh"),"finals next");
        check(flypy.hint('q',DoublePinyin.HINT_FOLLOW,"zh")==null,"no zhiu");
        String china=keys(flypy,"vsgo");
        edit=flypy.erase(china,CodeKeys.step(china,-1,-1));
        same("zh",flypy.openAt(edit.text,edit.caret),"open initial inside a phrase");
        same("",flypy.openAt(china,CodeKeys.step(china,-1,-1)),"no final after a complete pair");
        same(china,flypy.type(edit.text,edit.caret,"s").text,"complete the pair in place");
    }

    private static DoublePinyin scheme(String id) {
        for (int i=0;i<DoublePinyin.count();i++) if (DoublePinyin.get(i).id.equals(id)) return DoublePinyin.get(i);
        throw new AssertionError(id);
    }

    private static void bopomofo() {
        Bopomofo b=Bopomofo.KEYS;
        for (String syllable:Syllables.ALL) {
            String symbols=b.show(syllable+"'");
            check(symbols.charAt(0)>255,"no bopomofo for "+syllable);
            same(syllable+"'",keys(b,symbols+"ˇ"),"bopomofo "+symbols);
            String text=keys(b,symbols);
            for (int i=0;i<symbols.length();i++) text=b.erase(text,-1).text;
            same("",text,"one backspace per symbol "+symbols);
        }
        same("ni'hao",keys(b,"ㄋㄧㄏㄠ"),"a new initial starts a syllable");
        same("ㄋㄧ'ㄏㄠ",b.show("ni'hao"),"shown");
        same("ni",b.erase("ni'h",-1).text,"open again");
        for (String line:new String[]{"zhi'ai'guo'","ni'ao'guo'"}) {
            String prefix=line.substring(0,line.indexOf('\'')+1);
            String middle=b.show(line.substring(prefix.length(),line.lastIndexOf("guo")));
            for (int at:new int[]{b.input(line,b.show(prefix).length()+2),CodeKeys.step(line,-1,-1)}) {
                CodeKeys.Edit cut=b.erase(line,at);
                same(prefix+"guo'",cut.text,"preserve preceding syllable");
                same(line,b.type(cut.text,cut.caret,middle).text,"restore an independent final");
            }
        }
        same("zhong'guo'",keys(b,"ㄓㄨㄥㄍㄨㄛˊ"),"中国");
        same("",keys(b,"ˊ"),"a tone alone");
        for (String symbol:new String[]{"ㄟ","ㄝ"}) {
            String text=keys(b,symbol+"ˊㄋㄧ");
            same(symbol+"'ㄋㄧ",b.show(text),"distinct face");
            same(symbol+"ㄋㄧ",CodeKeys.literal("zhuyin",text),"literal");
            same("ei'ni",CodeKeys.query("zhuyin",text),"shared dictionary reading");
            same("ei",b.pinyin(symbol),"reading of "+symbol);
            check(text.length()==5,"candidate offsets");
            same(symbol,b.show(b.erase(keys(b,symbol+"ˊ"),-1).text),"undo final tone first");
            same("",b.erase(keys(b,symbol),-1).text,"erase single symbol");
        }
        for (String typed:new String[]{"ㄋㄧㄏㄠ","ㄋㄧˇㄏㄠˇ"}) {
            String text=keys(b,typed);
            for (int at:new int[]{CodeKeys.step(text,-1,-1),b.input(text,2)}) {
                CodeKeys.Edit edit=b.erase(text,at);
                same("ㄋ'ㄏㄠ",b.show(edit.text),"one backspace at separator");
                same(text,b.type(edit.text,edit.caret,"ㄧ").text,"restore middle symbol");
            }
        }
    }

    private static void strokes() throws Exception {
        StrokeTable t;
        try (InputStream in=new FileInputStream(new File(System.getProperty("prediction"),"strokes.tsv"))) { t=StrokeTable.load(in); }
        same("我",t.lookup("phshzpn",5).get(0).text,"我");
        same("你",t.lookup("pspzspn",5).get(0).text,"你");
        boolean found=false;
        for (StrokeTable.Item item:t.lookup("pspz*pn",9)) found|=item.text.equals("你");
        check(found,"wildcard");
        check(t.lookup("hspnzhspnzhspnz",9).isEmpty(),"nothing");
        same("丶丶一",StrokeTable.faces("nnh"),"faces");
        // Each radical button must lead to characters that really contain it.
        String[] examples="你 河 打 吃 说 林 花 她 时 朋 情 给 钱 地 灯 理 家 笑 店 屋 种 粉 码 眼 男 跟 间 阳 行 狗 病 裤 神 饭 鲜 蛇".split(" ");
        List<String> parts=StrokeTable.parts();
        check(parts.size()==examples.length,"examples");
        for (int i=0;i<examples.length;i++) {
            boolean ok=false;
            for (StrokeTable.Item item:t.lookup(StrokeTable.part(parts.get(i)),4000)) ok|=item.text.equals(examples[i]);
            check(ok,parts.get(i)+" "+StrokeTable.part(parts.get(i))+" "+examples[i]);
        }
    }

    private static String jamo(String style,String typed,String pauses) {
        String raw="", last="";
        for (int i=0;i<typed.length();i++) {
            String key=typed.substring(i,i+1);
            if (key.equals("|")) { last=""; continue; }
            raw=JamoKeys.add(style,raw,key,key.equals(last));
            last=key;
        }
        return ScriptInput.compose("ko",raw);
    }

    private static void korean() {
        same("안녕하세요",jamo("cheonjiin","dlㆍs|sㆍㆍld"+"ttlㆍtㆍllㅇ".replace("ㅇ","")+"dㆍㆍm",""),"천지인");
        same("한글",jamo("cheonjiin","ttlㆍsrmss",""),"한글");
        same("꽃",jamo("cheonjiin","rrrㆍmww",""),"꽃");
        same("뭐",jamo("cheonjiin","ddmㆍㆍl",""),"뭐");
        same("왜",jamo("cheonjiin","dㆍmlㆍl",""),"왜");
        same("의사",jamo("cheonjiin","dmltlㆍ",""),"의사");
        same("각가",jamo("cheonjiin","rlㆍr→rlㆍ",""),"→ separates");
        same("나무위키",jamo("naratgeul","skahhdhhlr획l",""),"나랏글");
        same("파뿌",jamo("naratgeul","a획획ka획쌍hh",""),"파뿌");
        same("야유",jamo("naratgeul","dk획dhh획",""),"야유");
        same("까요",jamo("danmoeum","rrkdhh",""),"단모음");
    }

    private static void touchModels() {
        String alphabet="abcdefghijklmnopqrstuvwxyz";
        for (LanguageProfile p:LanguageProfile.all()) {
            if (p.style.isEmpty()) continue;
            KeyboardLayout page=new KeyboardLayout(p.mode);
            for (int k=0;k<alphabet.length();k++) {
                float[] signal=new float[alphabet.length()];
                signal[k]=1f;
                float[] prior=p.priors(alphabet,signal);
                String label=p.mode+" "+alphabet.charAt(k);
                check(prior!=null && prior.length==p.letters.length(),"mapped prior "+label);
                float sum=0; String best="";
                for (int i=0;i<prior.length;i++) {
                    check(Float.isFinite(prior[i]) && prior[i]>=0,"finite prior "+label);
                    sum+=prior[i];
                    String id=p.letters.substring(i,i+1);
                    if (prior[i]>1f/prior.length+.0001f) best+=id;
                    if (p.predicted(i)) continue;
                    KeyboardLayout.Box b=page.cells.get(id);
                    for (int x:new int[]{b.x,b.right()-1}) for (int y:new int[]{b.y,b.bottom()-1})
                        same(id,page.correctEdge(id,x,y,prior),"reserved control "+label);
                }
                check(Math.abs(sum-1)<.0001f,"normalized "+label);
                if (p.korean()) check(best.length()==1,"one key for "+label+" "+best);
                if (p.table() && alphabet.charAt(k)=='k') same("かきくけこ",best,"kana row");
                if (p.style.equals("cheonjiin") && alphabet.charAt(k)=='z') same("r",best,"ㄱㅋ");
                if (p.style.equals("naratgeul") && alphabet.charAt(k)=='x') same("s",best,"ㄴ→ㅌ");
                if (p.style.equals("danmoeum") && alphabet.charAt(k)=='i') same("k",best,"ㅏ→ㅑ");
            }
        }
    }

    private static void checkScheme(KeyboardLayout page,DoublePinyin s) {
        check(page!=null && page.problem()==null && KeyboardFit.reference(page).small(page).isEmpty(),
                "valid "+s.id+" layout");
        check(new KeyboardFit(page,320,640,1).small(page).isEmpty(),"narrow "+s.id+" layout");
        KeyboardLayout.Box key=page.cells.get(";");
        check((key!=null)==s.semicolon,s.id+" semicolon");
        if (key!=null) same(";",page.touchAt(key.x+key.w/2,key.y+key.h/2,true),s.id+" touch");
    }

    private static void schemeLayouts() {
        android.content.SharedPreferences prefs=new android.content.SharedPreferences();
        prefs.putString("mode","double").putString(DoublePinyin.SCHEME,"flypy");
        KeyboardLayout custom=KeyboardLayout.read(prefs,"double");
        KeyboardLayout.Box space=custom.cells.get("SPACE");
        custom.cells.put("LEFT",new KeyboardLayout.Box(space.x,space.y,108,space.h));
        custom.cells.put("SPACE",new KeyboardLayout.Box(space.x+108,space.y,space.w-108,space.h));
        for (String swap:new String[]{"s","q","l"}) {
            KeyboardLayout.Box a=custom.cells.get("a");
            custom.cells.put("a",custom.cells.get(swap));
            custom.cells.put(swap,a);
            if (swap.equals("l")) {
                // The L key is in the top row. Uneven heights interrupt the
                // straight runs on the home row and on both sides of SPACE.
                for (String id:new String[]{"s","LEFT","DOT"}) {
                    KeyboardLayout.Box b=custom.cells.get(id);
                    custom.cells.put(id,new KeyboardLayout.Box(b.x,b.y,b.w,b.h-2));
                }
            }
            KeyboardDrafts drafts=new KeyboardDrafts(prefs,null,"double");
            drafts.get("double").edit(custom);
            check(drafts.save(prefs,null) && KeyboardSplit.save(prefs,custom),"save narrow space "+swap);
            String saved=custom.encode();
            for (int index=0;index<DoublePinyin.count();index++) {
                DoublePinyin s=DoublePinyin.get(index);
                prefs.putString(DoublePinyin.SCHEME,s.id);
                KeyboardLayout page=KeyboardLayout.read(prefs,"double");
                checkScheme(page,s);
                checkScheme(KeyboardSplit.custom(prefs,page),s);
                check(page.cells.keySet().containsAll(custom.cells.keySet()),"keep custom keys "+s.id);
                check(page.rows==custom.rows,"fit the current rows "+s.id);
                checkScheme(new KeyboardDrafts(prefs,new String[]{saved},"double").get("double").page,s);
                if (!s.semicolon) same(saved,page.encode(),"original geometry "+s.id);
                same(saved,prefs.getString(KeyboardLayout.key("double"),""),"no rewrite "+s.id);
                same(saved,prefs.getString(KeyboardSplit.key("double"),""),"no split rewrite "+s.id);
                if (swap.equals("s")) {
                    KeyboardGuideState guide=new KeyboardGuideState(prefs);
                    for (int i=0;i<KeyboardLayout.PRESETS.length;i++) for (boolean all:new boolean[]{false,true}) {
                        check(guide.preset(i,all),"guide preset "+i+" "+s.id);
                        checkScheme(guide.page(),s);
                        check(guide.page().preset()>=0,"preset still recognized "+i+" "+s.id);
                    }
                }
            }
            prefs.putString(DoublePinyin.SCHEME,"flypy");
        }
        prefs.putString(DoublePinyin.SCHEME,"mspy");
        KeyboardDrafts drafts=new KeyboardDrafts(prefs,null,"double");
        KeyboardDrafts.Draft draft=drafts.get("double");
        check(KeyboardSplit.save(prefs,draft.page),"save split with semicolon");
        KeyboardLayout removed=new KeyboardLayout(draft.page);
        removed.cells.remove(";");
        draft.edit(removed);
        draft.step(false);
        checkScheme(draft.page,scheme("mspy"));
        draft.step(true);
        check(draft.page.missing().contains(";") && !drafts.save(prefs,null),"redo cannot lose required key");
        prefs.putString(DoublePinyin.SCHEME,"flypy");
        checkScheme(KeyboardSplit.custom(prefs,KeyboardLayout.read(prefs,"double")),scheme("flypy"));
    }

    private static void layouts() throws Exception {
        // Any installed pack brings the built-in keyboards of its language.
        String[] packs={"ko\tstandard\thangul\t두벌식\tqwertyuiop/asdfghjkl/zxcvbnm\t스페이스\t-","ja\tkana\tkana\tかな\taks/tnh/myr/zwp\t空白\t-",
                "fr\tazerty\tlatin\tAZERTY\tazertyuiop/qsdfghjklm/wxcvbn\tespace\t-","de\tqwertz\tlatin\tQWERTZ\tqwertzuiop/asdfghjkl/yxcvbnm\tLeer\t-",
                "ru\tregular\tcyrillic\tЙЦУКЕН\tйцукенгшщзхъ/фывапролджэ/ячсмитьбю\tпробел\t-"};
        int[] counts={4,2,2,2,2};
        for (int i=0;i<packs.length;i++) {
            String code=packs[i].substring(0,2);
            LanguageProfile.register(code,LanguageProfile.parse(code,packs[i]));
            check(LanguageProfile.forCode(code).size()==counts[i],code+" "+LanguageProfile.forCode(code).size());
        }
        java.util.List<String> modes=new java.util.ArrayList<>(java.util.Arrays.asList("double","stroke","zhuyin"));
        for (LanguageProfile p:LanguageProfile.all()) if (!p.style.isEmpty() || p.mode.matches(".*(bepo|neo|phonetic)")) modes.add(p.mode);
        check(modes.size()==10,"modes "+modes);
        for (String mode:modes) for (int preset=0;preset<KeyboardLayout.PRESETS.length;preset++) for (boolean align:new boolean[]{false,true}) {
            KeyboardLayout page=new KeyboardLayout(mode);
            page.presetCells(preset,align);
            check(page.problem()==null,mode+" "+preset+" "+page.problem());
            check(page.preset()>=0,mode+" preset "+preset);
            KeyboardLayout saved=KeyboardLayout.decode(mode,page.encode(),false);
            check(saved!=null && saved.cells.equals(page.cells),mode+" save");
            List<String> small=KeyboardFit.reference(page).small(page);
            check(small.isEmpty(),mode+" "+preset+" too small "+small);
            int area=0;
            for (KeyboardLayout.Box b:page.cells.values()) area+=b.w*b.h;
            check(area>=page.height()*KeyboardLayout.WIDTH*9/10,mode+" gaps");
        }
        KeyboardLayout page=new KeyboardLayout("double");
        page.semicolon(true);
        check(page.problem()==null && page.cells.containsKey(";") && page.preset()==KeyboardLayout.STOCK,"; key");
        check(page.touchAt(1079,150,true).equals(";") && page.touchAt(1,150,true).equals("a"),"; edge");
        page.semicolon(false);
        check(page.cells.equals(new KeyboardLayout("double").cells),"; key goes away");
        schemeLayouts();
        trialKorean();
        touchModels();
        LanguageProfile table=LanguageProfile.get("ext.ja.gojuon");
        check(table.accents("は").equals("ばぱ") && table.flick("は").isEmpty() && table.key("か",false).equals("か"),"五十音");
        for (String code:new String[]{"ko","ja","fr","de","ru"}) LanguageProfile.register(code,Collections.<LanguageProfile>emptyList());
        check(LanguageProfile.all().isEmpty(),"removing a pack removes its keyboards");
    }

    private static void mode(String mode) throws Exception {
        finish();
        ime.prefs.edit().putString("mode",mode).putBoolean("start_english",false).apply();
        normal();
    }

    private static void press(String keys) throws Exception { type(keys); settled(); }

    private static void draw(String keys) {
        for (char c:keys.toCharArray()) ime.onKey("S"+c);
    }

    /** Exercise the time between the first key and delivery of the stroke table. */
    private static void coldStrokes() throws Exception {
        Field table=ShapeResources.class.getDeclaredField("strokes");
        table.setAccessible(true);
        final String wo="3121534";
        mode("wubi"); // The next keyboard can be warm when strokes are cold.
        String[][] cases={
                {"SPACE","我"},{"，","我，"},{"CLEAR",""},{"ENTER","丿一丨一乛丿丶"},{"wait","我"},
                {"twice","我，你！"},{"mixed","我你"},{"wubi","我人"},{"edit","我"},{"miss",""},
                {"switch","我"},{"raw","丿一丨一乛丿丶"},{"discard",""},{"password",""},{"reject",""}
        };
        for (String[] test:cases) {
            String action=test[0], expected=test[1];
            mode("stroke");
            Object loaded=table.get(null);
            java.util.concurrent.CountDownLatch gate=pause();
            try {
                table.set(null,null);
                draw(action.equals("miss") ? "555555555" : wo);
                check(view.candidates.isEmpty() && ime.hasDraft(),"cold strokes "+action);
                switch (action) {
                    case "wait": break;
                    case "switch": case "raw": case "discard":
                        if (!action.equals("switch")) ime.prefs.putInt(CompositionExit.SWITCH,
                                action.equals("raw") ? CompositionExit.RAW : CompositionExit.DISCARD);
                        ime.onTool("mode:double");
                        ime.prefs.edit().remove(CompositionExit.SWITCH).apply();
                        break;
                    case "edit": ime.onKey("DEL"); ime.onKey("S4"); ime.onKey("SPACE"); break;
                    case "twice":
                        ime.onKey("SPACE"); ime.onKey("，");
                        ime.onKey("PY:亻"); draw("35634"); ime.onKey("SPACE"); ime.onKey("！");
                        break;
                    case "mixed":
                        // The table is visible, but the first output is still pending.
                        ime.onKey("SPACE"); table.set(null,loaded);
                        draw("3235234"); ime.onKey("SPACE");
                        break;
                    case "wubi":
                        ime.onKey("SPACE"); ime.onTool("mode:wubi"); ime.onKey("w"); ime.onKey("SPACE");
                        break;
                    case "reject": ime.editor.accepts=false; ime.onKey("SPACE"); break;
                    case "password": ime.onKey("SPACE"); start(PASSWORD,0); break;
                    case "miss": ime.onKey("SPACE"); break;
                    default: ime.onKey(action);
                }
                if (action.equals("twice") || action.equals("mixed") || action.equals("wubi"))
                    same("",ime.editor.fixed,"no later commit can overtake a cold lookup");
            } finally { gate.countDown(); }
            settled();
            if (action.equals("wait")) {
                same("我",first(),"pending strokes are re-queried");
                ime.onKey("SPACE"); settled();
            }
            same(expected,ime.editor.fixed,"cold "+action);
            check(!ime.hasDraft(),"no stale stroke buffer "+action);
        }
        finish();
    }

    private static void shapeGrid() throws Exception {
        for (String board:new String[]{"stroke","wubi"}) {
            mode(board);
            if (board.equals("stroke")) draw("32"); else type("w");
            settled();
            check(view.candidates.size()>10,"shape strip "+board);
            ime.onTool("expand");
            check(view.more && view.groups.get(0).equals(view.candidates),"expand "+board);
            check(view.hints.isEmpty() || view.hints.equals(view.moreHints),"aligned hints "+board);
            ime.onTool("expand");
            check(!view.more && ime.hasDraft(),"collapse "+board);
            ime.onTool("expand");
            int i=view.candidates.size()-1;
            String last=view.candidates.get(i);
            ime.onTool("more:0:"+i); settled();
            same(last,ime.editor.fixed,"pick beyond first row "+board);
            check(!view.more && !ime.hasDraft(),"grid closes after pick "+board);
            ime.onTool("more:0:0"); settled();
            same(last,ime.editor.fixed,"ignore stale grid pick "+board);
        }
        mode("stroke");
        ime.onKey("PY:亻");draw("35634");settled();
        ime.onTool("expand");
        check(view.more && view.candidates.contains("你"),"radical and wildcard");
        int emoji=view.candidates.indexOf("🫵");
        check(emoji>=0 && view.moreHints.size()==view.candidates.size() && view.moreHints.get(emoji).isEmpty(),
                "emoji has a blank hint");
        ime.onTool("more:0:"+emoji); settled();
        same("🫵",ime.editor.fixed,"expanded emoji keeps its index");
        draw("53251"); settled();
        ime.onTool("expand");
        check(view.more && view.candidates.get(1).equals("+") && view.moreHints.get(1).isEmpty(),"symbol beside 加");
        ime.onTool("more:0:1"); settled();
        same("🫵+",ime.editor.fixed,"expanded literal symbol");
        ime.onKey("CLEAR"); draw("32"); ime.onTool("expand"); ime.onKey("DEL");
        check(view.more && view.groups.get(0).equals(view.candidates),"grid follows backspace");
        ime.onKey("DEL"); settled();
        check(!view.more,"clear grid at end");
        finish();
    }

    private static void editor() throws Exception {
        mode("double");
        press("nihc");
        same("ni'hao",view.composing,"input line");
        same("你好",first(),"double pinyin");
        ime.onKey("DEL"); settled();
        same("ni'h",view.composing,"one key back");
        press("c");
        ime.onKey("SPACE"); settled();
        same("你好",ime.editor.fixed,"commit");
        check(!ime.hasDraft(),"nothing left");
        finish(); ime.editor=new InputConnection(); normal();
        press("wovsgorf");
        String whole=first();
        same("我中国人",whole,"sentence");
        ime.onCursorMove(-1);
        same("wo'zhong'guo'ren",view.composing,"caret keeps the text");
        check(view.composeCursor==12,"caret in front of the last syllable "+view.composeCursor);
        ime.onKey("DEL"); settled();
        same("wo'zhong'g'ren",view.composing,"edit in the middle");
        same("g",view.codeOpen,"follow the incomplete pair");
        ime.onKey("CLEAR"); settled();
        press("vsgo"); ime.onCursorMove(-1); ime.onKey("DEL"); settled();
        same("zh",view.codeOpen,"follow zh inside zhongguo");
        press("s");
        same("zhong'guo",view.composing,"complete in the middle");
        same("",view.codeOpen,"hide finals after completion");
        ime.onKey("CLEAR"); settled();
        press("vs"); ime.onKey(","); settled();
        same("中,",ime.editor.fixed,"punctuation commits first");
        press("vsg"); ime.onKey("ENTER"); settled();
        same("中,zhongg",ime.editor.fixed,"raw text");
        ime.prefs.edit().putString(DoublePinyin.SCHEME,"mspy").apply();
        press("x;"); same("xing",view.composing,"scheme with ;");
        ime.onKey("CLEAR"); settled();
        ime.onKey(";"); settled();
        same("中,zhongg;",ime.editor.fixed,"; is punctuation when nothing is typed");
        ime.prefs.edit().remove(DoublePinyin.SCHEME).apply();

        ime.editor=new InputConnection(); mode("zhuyin");
        press("ㄋㄧˇㄏㄠˇ");
        same("ㄋㄧ'ㄏㄠ",view.composing,"bopomofo line");
        same("你好",first(),"bopomofo");
        ime.onKey(DeleteSwipe.ALL); settled();
        check(!ime.hasDraft(),"swipe");
        press("ㄓㄨㄥㄍㄨㄛˊ"); ime.onCandidate(0); settled();
        same("中国",ime.editor.fixed,"中国");
        for (String key:new String[]{"ㄟ","ㄝ"}) {
            press(key);
            same(key,view.composing,"echo "+key);
            check(view.candidates.contains("诶"),"ei candidates");
            ime.onKey("ENTER"); settled();
        }
        same("中国ㄟㄝ",ime.editor.fixed,"literal bopomofo");
        press("ㄋㄧㄏㄠ"); ime.onCursorMove(-1); ime.onKey("DEL"); settled();
        same("ㄋ'ㄏㄠ",view.composing,"delete visible symbol");
        DeletePreview.Frame restored=ime.beginDeletePreview(true).at(1);
        same("ㄋㄧ'ㄏㄠ",restored.line.text,"undo preview uses bopomofo");
        check(restored.line.end==2,"undo caret before the next syllable");
        press("ㄧ");
        same("ㄋㄧ'ㄏㄠ",view.composing,"retype visible symbol");
        same("你好",first(),"candidate after correction");
        ime.onKey("CLEAR"); settled();
        press("ㄋㄧˇㄝ");
        int ni=view.candidates.indexOf("你");
        check(ni>=0,"prefix before ㄝ");
        ime.onCandidate(ni); settled();
        same("你ㄝ",view.composing,"preserve original suffix after partial pick");
        ime.onKey("ENTER"); settled();
        same("中国ㄟㄝ你ㄝ",ime.editor.fixed,"commit original suffix after partial pick");

        ime.editor=new InputConnection(); mode("stroke");
        for (int k:new int[]{3,1,2,1,5,3,4}) ime.onKey("S"+k);
        settled();
        same("丿一丨一乛丿丶",view.composing,"stroke line");
        same("我",first(),"stroke");
        same("丿一丨一乛丿",ime.beginDeletePreview(false).at(1).line.text,"stroke drag");
        ime.onKey("DEL_LEFT:1");
        same("丿一丨一乛丿丶",ime.beginDeletePreview(true).at(1).line.text,"stroke undo preview");
        ime.onKey(DeleteSwipe.RESTORE); settled();
        same("我",first(),"stroke after undo");
        ime.onKey("SPACE"); settled();
        same("我",ime.editor.fixed,"stroke commit");
        ime.onKey("PY:氵"); settled();
        same("丶丶一",view.composing,"radical");
        check(!view.candidates.isEmpty(),"radical candidates");
        ime.onKey("DEL"); settled(); same("丶丶",view.composing,"one stroke back");
        ime.onKey("CLEAR"); settled(); check(!ime.hasDraft(),"cleared");
        for (int k:new int[]{5,5,5,5,5,5,5,5,5}) ime.onKey("S"+k);
        settled(); ime.onKey("SPACE"); settled();
        same("我",ime.editor.fixed,"no candidate, nothing inserted");
        finish();
        ime.prefs.edit().putString("mode","qwerty").apply();
    }

    private static void trialKorean() throws Exception {
        android.content.Context c=new android.content.Context();
        c.prefs.putString(InputChoices.MODES,"ext.ko.danmoeum,ext.ko.cheonjiin,ext.ko.naratgeul");
        TrialTyping t=new TrialTyping(c,true);
        TrialTyping.Result r=null;
        for (String[] e:new String[][]{{"danmoeum","rrkdhh","까요"},{"cheonjiin","ttlㆍsrmss","한글"},
                {"naratgeul","skahhdhhlr획l","나무위키"}}) {
            r=t.input("RESET",r,null);
            r=t.input("MODE:ext.ko."+e[0],r,null);
            for (int k=0;k<e[1].length();k++) r=t.input(e[1].substring(k,k+1),r,null,1000+100*k);
            same(e[2],r.composing,"trial "+e[0]);
            if (e[0].equals("naratgeul")) continue;
            r=t.input("CLEAR",r,null);
            r=t.input("r",r,null,2000);
            r=t.input("r",r,null,2000+JamoKeys.repeat(e[0]));
            same("rr",r.keys,"pause separates letters "+e[0]);
            r=t.input("DEL",r,null,3000);
            r=t.input("r",r,null,3010);
            same("rr",r.keys,"delete ends a repeat "+e[0]);
        }
    }

    /** The preview in settings types with the same tables, without the service. */
    private static void trial() throws Exception {
        ime.prefs.putString(DoublePinyin.SCHEME,"flypy");
        TrialTyping t=new TrialTyping(ime,true);
        TrialTyping.Result r=t.input("MODE:double",null,null);
        for (String key:"n i h c".split(" ")) r=t.input(key,r,null);
        check(r.composing.equals("ni'hao") && r.labels.get(0).equals("\u4f60\u597d"),"trial double "+r.composing+r.labels);
        r=t.input("DEL",r,null);
        check(r.composing.equals("ni'h"),"trial erase "+r.composing);
        r=t.input("c",r,null);
        r=t.input("SPACE",r,null);
        check(r.text.equals("\u4f60\u597d") && r.composing.isEmpty(),"trial commit "+r.text);
        for (String key:"v s g o MOVE:-1 DEL".split(" ")) r=t.input(key,r,null);
        same("zh",r.codes.openAt(r.keys,r.draftAt),"trial follow at the caret");
        r=t.input("CLEAR",r,null);
        r=t.input("MODE:stroke",r,null);
        for (String key:"S3 S2".split(" ")) r=t.input(key,r,null);
        check(r.composing.equals("\u4e3f\u4e28") && !r.labels.isEmpty(),"trial strokes "+r.composing);
        check(r.shape() && r.labels.size()==StrokeTable.LIMIT,"all stroke candidates available");
        same("丿",r.preview(false).at(1).line.text,"preview uses visible strokes");
        r=t.input("DEL",r,null);
        check(r.composing.equals("\u4e3f"),"trial stroke erase");
        same("丿丨",r.preview(true).at(1).line.text,"trial stroke restore preview");
        r=t.input("DEL",r,null);
        for (int i=0;i<9;i++) r=t.input("S5",r,null);
        r=t.input("SPACE",r,null);
        same("你好",r.text,"unmatched stroke is cleared");
        for (int i=0;i<9;i++) r=t.input("S5",r,null);
        r=t.input("，",r,null);
        same("你好，",r.text,"unmatched stroke before punctuation");
        for (String key:"PY:亻 S3 S5 S6 S3 S4".split(" ")) r=t.input(key,r,null);
        int emoji=r.labels.indexOf("🫵");
        check(emoji>=0 && r.hints.size()==r.labels.size() && r.hints.get(emoji).isEmpty(),"trial shape emoji");
        r=t.input("PICK:"+emoji,r,null);
        same("你好，🫵",r.text,"trial shape emoji picked");
        for (String setting:new String[]{"emoji_cand","privacy"}) {
            ime.prefs.putBoolean(setting,setting.equals("privacy"));
            for (String key:"PY:亻 S3 S5 S6 S3 S4".split(" ")) r=t.input(key,r,null);
            check(!r.labels.contains("🫵") && r.labels.contains("你"),"trial respects "+setting);
            r=t.input("CLEAR",r,null);
            ime.prefs.edit().remove(setting).apply();
        }
        for (String key:"S5 S3 S2 S5 S1".split(" ")) r=t.input(key,r,null);
        check(r.labels.get(1).equals("+") && r.hints.get(1).isEmpty(),"trial literal symbol beside 加");
        r=t.input("PICK:1",r,null);
        same("你好，🫵+",r.text,"trial symbol picked");
        ime.prefs.putBoolean("wubi_hint",false);
        r=t.input("MODE:wubi",r,null);
        r=t.input("w",r,null);
        check(r.shape() && r.labels.size()>=40 && r.hints.isEmpty(),"trial respects disabled Wubi hints");
        ime.prefs.edit().remove("wubi_hint").apply();
        r=t.input("CLEAR",r,null);
        r=t.input("MODE:zhuyin",r,null);
        for (String key:"\u310b \u3127 \u02c7 \u310f \u3120 \u02c7".split(" ")) r=t.input(key,r,null);
        check(r.labels.contains("\u4f60\u597d"),"trial bopomofo "+r.composing+r.labels);
    }

    public static void main(String[] args) throws Exception {
        doublePinyin(); bopomofo(); strokes(); korean(); layouts();
        Field f=ShurufaIME.class.getDeclaredField("worker"); f.setAccessible(true);
        worker=(ExecutorService)f.get(null);
        try {
            ime.onCreate(); view=(KeyboardView)ime.onCreateInputView(); flush();
            editor();
            coldStrokes();
            shapeGrid();
            trial();
            System.out.println("PASS "+checks+" code keyboard checks");
        } finally { ime.onDestroy(); worker.shutdownNow(); }
    }
}
