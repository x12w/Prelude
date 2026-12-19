package com.shurufa.ime;

import android.os.Build;
import android.view.inputmethod.InputConnection;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;

import static android.text.InputType.TYPE_CLASS_TEXT;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

/** Disposable editors only. Check the text, caret and exactly which accepted
 * receipts survive each edit, including delayed or rejected host changes. */
public final class DeleteTests {
    private static final String UP=DeleteSwipe.ALL, UNDO=DeleteSwipe.RESTORE;
    private static void left(int steps) { ime.onKey(DeleteSwipe.LEFT+steps); }
    private static void field(String before,String selected,String after) {
        check(before.equals(ime.editor.fixed) && selected.equals(ime.editor.selected)
                && after.equals(ime.editor.after),"field "+before+" ["+selected+"] "+after
                +" got "+ime.editor.fixed+" ["+ime.editor.selected+"] "+ime.editor.after);
        check(ime.editor.batch==0,"balanced editor batch");
    }
    private static void field(String before,String after) { field(before,"",after); }
    private static void blank() { field("",""); }

    private static void gestures() {
        DeleteSwipe swipe=new DeleteSwipe();
        for (float scale:new float[]{1,1.5f,2,3,4}) {
            swipe.start(2,200,200,scale,true);
            swipe.move(200-5*scale,200-6*scale);
            check(swipe.tap() && swipe.pointer()==2 && "DEL".equals(swipe.action()),"touch slop");
            check(swipe.repeat().equals("DEL") && swipe.repeat().equals("DEL_REPEAT"),"hold delivers once then repeats");
            swipe.move(200,200-80*scale);
            check(swipe.action()==null && swipe.repeat()==null,"drifting ends repeat without clearing");
            swipe.cancel();
            check(swipe.repeat()==null && !swipe.armed(),"cancel stops timers");
            swipe.start(0,200,200,scale,true);
            swipe.move(200-15*scale,200);
            check(swipe.preview() && swipe.action().equals("DEL_LEFT:1") && swipe.repeat()==null,"first horizontal step");
            swipe.move(200-49*scale,200);
            check(swipe.action().equals("DEL_LEFT:3"),"distance determines count");
            swipe.move(200-29*scale,200);
            check(swipe.action().equals("DEL_LEFT:1"),"reverse subtracts steps");
            swipe.move(200,200);
            check(swipe.action()==null,"return to origin cancels tap");
            swipe.move(200,200-60*scale);
            check(swipe.action()==null,"horizontal gesture cannot clear");
            swipe.start(0,200,200,scale,true);
            swipe.move(200+11*scale,200);
            check(UNDO.equals(swipe.action()),"restore fits near right screen edge");
            swipe.start(0,200,200,scale,true);
            swipe.move(200,200-24*scale);
            check(swipe.action()==null && swipe.repeat()==null,"short vertical movement is safe");
            swipe.move(200,200-42*scale);
            check(UP.equals(swipe.action()),"clear preview");
            swipe.move(200,200);
            check(swipe.action()==null,"release back on key cancels clear");
            swipe.start(0,200,200,scale,true);
            swipe.move(200-44*scale,200-41*scale);
            check(swipe.action()==null,"diagonal does not clear");
            swipe.start(0,200,200,scale,false);
            swipe.move(200,200-62*scale);
            check(swipe.action()==null,"disabled gestures");
        }
        check(DeleteSwipe.steps("DEL_LEFT:-1")==0 && DeleteSwipe.steps("DEL_LEFT:xyz")==0
                && DeleteSwipe.steps("DEL_LEFT:100000")==DeleteSwipe.MAX,"bounded step count");
    }

    private static void editor() throws Exception {
        normal();
        for (String cluster:new String[]{"文","𠮷","e\u0301","🐖","👨‍👩‍👧‍👦","🧑🏽‍💻","🇩🇪","㊗️","1️⃣","\r\n"}) {
            ime.editor.fixed="左"+cluster; ime.editor.after="右";
            left(1); field("左","右");
            ime.onKey(UNDO); field("左"+cluster,"右");
            ime.onKey(UNDO); field("左"+cluster,"右");
        }
        ime.editor.fixed="头👨‍👩‍👧‍👦🇫🇷a";
        left(3); field("头","右");
        ime.onKey(UNDO); field("头👨‍👩‍👧‍👦🇫🇷a","右");
        ime.editor.fixed="左"; ime.editor.selected="选中"; ime.editor.after="右";
        ime.onUpdateSelection(1,1,1,3,-1,-1);
        left(9); field("左","右");
        ime.onKey(UNDO); field("左","选中","右");
        ime.onKey(UP); blank();
        ime.onKey(UNDO); field("左","选中","右");
        ime.editor.setSelection(2,2);
        ime.onUpdateSelection(1,3,2,2,-1,-1);
        ime.onKey(UP); blank();
        ime.onKey(UNDO); field("左选","中右");
        ime.editor.setSelection(0,0); ime.editor.quote=true;
        left(5); field("","左选中右");
        check(ime.editor.quote && ime.editor.deletes==0,"a swipe never dismisses a quotation");
        ime.onKey(UP); blank();
        check(ime.editor.quote,"clear field never presses native backspace");
        ime.onKey(UNDO); field("","左选中右");
        finish(); normal();
        ime.editor.fixed="ab😀cde";
        ime.onKey("DEL"); ime.onKey("DEL_REPEAT"); ime.onKey("DEL_REPEAT");
        field("ab😀","");
        ime.onKey(UNDO); field("ab😀cde","");
        ime.onKey("DEL"); ime.onKey("DEL");
        ime.onKey(UNDO); field("ab😀cd","");
        String longText=new String(new char[3000]).replace('\0','长');
        ime.editor.fixed=longText+"尾"; ime.editor.after="换行\n最后";
        ime.onKey(UP); blank(); ime.onKey(UNDO); field(longText+"尾","换行\n最后");
        int api=Build.VERSION.SDK_INT;
        try {
            Build.VERSION.SDK_INT=26;
            left(1); field(longText,"换行\n最后"); ime.onKey(UNDO); field(longText+"尾","换行\n最后");
            ime.editor.extract=false;
            ime.onKey(UP); blank(); ime.onKey(UNDO); field(longText+"尾","换行\n最后");
        } finally { Build.VERSION.SDK_INT=api; }
        finish();
        normal(); ime.editor.extract=false;
        ime.editor.fixed="首段"; ime.editor.after="尾段";
        ime.onKey(UP); blank(); ime.onKey(UNDO); field("首段","尾段");
        ime.editor.snapshot=false;
        ime.onKey(UP); blank(); ime.onKey(UNDO); field("首段","尾段");
        ime.editor.selected="中"; ime.editor.permitsSelection=false;
        ime.onKey(UP); field("首段","中","尾段");
        ime.onKey(UNDO); field("首段","中","尾段");
        finish();
        normal();
        ime.editor=new InputConnection() {
            @Override public android.view.inputmethod.ExtractedText getExtractedText(
                    android.view.inputmethod.ExtractedTextRequest request,int flags) {
                android.view.inputmethod.ExtractedText result=super.getExtractedText(request,flags);
                result.startOffset=1; result.partialStartOffset=1; result.partialEndOffset=4;
                result.text="截断的片段";
                return result;
            }
        };
        ime.onStartInputView(ime.info,false);
        ime.editor.fixed="全量"; ime.editor.after="对话";
        ime.onKey(UP); blank(); ime.onKey(UNDO); field("全量","对话");
        finish();
        normal();
        ime.editor.fixed=new String(new char[EditorDeletion.LIMIT+1]).replace('\0','长');
        ime.onKey(UP); blank(); ime.onKey(UNDO); blank();
        finish();
    }

    /** Independently derive cut boundaries from a sequence of known clusters.
     * Replay with/without extraction on the legacy and surrounding-text paths. */
    private static void rangeReplay() {
        String[] glyphs={"吃","了","🙂","🐖","𠮷","🐈‍⬛","a"," ","e\u0301","👩🏿‍🎨","🇩🇪","🇨🇳","1️⃣","㊗️","\r\n","가","私","-","у","💯"};
        java.util.Random random=new java.util.Random(20261217L);
        int api=Build.VERSION.SDK_INT, verified=0;
        try {
            for (int variant=0;variant<4;variant++) {
                Build.VERSION.SDK_INT=variant<2 ? 26 : 35;
                for (int i=0;i<4000;i++) {
                    InputConnection c=new InputConnection();
                    c.extract=variant%2==0;
                    int size=1+random.nextInt(150);
                    int[] pos=new int[size+1];
                    StringBuilder value=new StringBuilder();
                    for (int k=0;k<size;k++) {
                        value.append(glyphs[random.nextInt(glyphs.length)]);
                        pos[k+1]=value.length();
                    }
                    String data=value.toString();
                    int a=random.nextInt(size+1);
                    int b=a<size && random.nextBoolean() ? a+random.nextInt(size-a+1) : a;
                    c.fixed=data.substring(0,pos[a]);
                    c.selected=data.substring(pos[a],pos[b]);
                    c.after=data.substring(pos[b]);
                    int steps=1+random.nextInt(64);
                    boolean clear=random.nextBoolean() || a==b && a==0;
                    int from=clear ? 0 : pos[a==b ? Math.max(0,a-steps) : a], to=clear ? data.length() : pos[b];
                    EditorDeletion.Plan plan=EditorDeletion.plan(c,steps,clear,false);
                    if (plan==null || !plan.apply(c) || !c.fixed.equals(data.substring(0,from)) || !c.selected.isEmpty()
                            || !c.after.equals(data.substring(to)) || c.batch!=0)
                        throw new AssertionError("cut "+variant+"/"+i);
                    EditorDeletion.Undo undo=plan.confirmed(EditorDeletion.local(c));
                    if (undo==null || !undo.removed.equals(data.substring(from,to))
                            || undo.restore(c)==EditorDeletion.Undo.FAILED || !c.fixed.equals(data.substring(0,pos[a]))
                            || !c.selected.equals(data.substring(pos[a],pos[b])) || !c.after.equals(data.substring(pos[b])))
                        throw new AssertionError("undo "+variant+"/"+i);
                    verified++;
                }
            }
        } finally { Build.VERSION.SDK_INT=api; }
        System.out.println("PASS "+verified+" mixed-script cuts, recoveries and caret/selection checks");
    }

    private static void isolation() throws Exception {
        normal(); ime.editor.fixed="前文"; left(1);
        ime.editor.fixed="后"; ime.onKey(UNDO); field("后","");
        ime.editor.fixed="位置"; left(1); ime.editor.after="别的"; ime.onKey(UNDO); field("位","别的");
        ime.onKey(UP); ime.editor.selected="意外选中"; ime.onKey(UNDO); field("","意外选中","");
        ime.editor.selected="";
        ime.editor.fixed="已删"; ime.onKey(UP); ime.onKey("A"); ime.onKey(UNDO); field("A","");
        ime.onKey(UP); ime.onWindowHidden(); ime.onKey(UNDO); blank();
        finish(); normal(); ime.editor.fixed="原来"; ime.onKey(UP);
        InputConnection old=ime.editor;
        ime.editor=new InputConnection(); ime.onKey(UNDO); blank();
        check(old.fixed.isEmpty(),"no writes to a stale connection");
        start(TYPE_CLASS_TEXT,0); ime.onKey(UNDO); blank();
        ime.editor.fixed="新内容"; ime.onKey(UP);
        Field at=ShurufaIME.class.getDeclaredField("deletedAt"); at.setAccessible(true);
        at.setLong(ime,android.os.SystemClock.uptimeMillis()-31000);
        ime.onKey(UNDO); blank();
        ime.editor.fixed="没有恢复"; ime.onKey(UP); ime.prefs.putBoolean("privacy",true).putBoolean("privacy",false);
        ime.onKey(UNDO); blank();
        ime.prefs.putBoolean(DeleteSwipe.ENABLED,false);
        ime.editor.fixed="禁用"; ime.onKey(UP); left(1); field("禁用","");
        ime.onKey("DEL"); ime.prefs.putBoolean(DeleteSwipe.ENABLED,true); ime.onKey(UNDO); field("禁","");
        finish();
        for (int kind:new int[]{TYPE_CLASS_TEXT,PASSWORD}) {
            start(kind,kind==PASSWORD ? 0 : PRIVATE); settled();
            ime.editor.fixed="123456"; left(2); field("1234","");
            ime.onKey(UNDO); field("1234","");
            ime.editor.setSelection(1,3);
            ime.onUpdateSelection(4,4,1,3,-1,-1);
            left(8); field("1","4");
            ime.onUpdateSelection(1,3,1,1,-1,-1);
            ime.onKey(UNDO); field("1","4");
            ime.onKey(UP); blank(); ime.onKey(UNDO); blank();
            check(ime.editor.reads==0,"protected editor never read");
            finish();
        }
        for (String hint:new String[]{"短信验证码","one-time code","OTP"}) {
            android.view.inputmethod.EditorInfo field=new android.view.inputmethod.EditorInfo();
            field.hintText=hint; field.inputType=TYPE_CLASS_TEXT;
            ime.editor=new InputConnection();
            ime.onStartInputView(field,false); settled();
            ime.editor.fixed="123456"; ime.onKey(UP); settled(); blank();
            ime.onKey(UNDO); settled(); blank();
            check(!ime.canUndoDelete() && ime.editor.reads==0,"no OTP access or recovery for "+hint);
            finish();
        }
    }

    private static void drafts() throws Exception {
        normal(); ime.editor.fixed="已有";
        type("nihao"); ime.onKey("DEL"); ime.onKey("DEL_REPEAT"); settled();
        check(view.composing.replace("'","").equals("nih"),"backspace repeat within a draft");
        ime.onKey(UNDO); settled();
        check(view.composing.replace("'","").equals("nihao"),"undo held backspace within a draft");
        ime.onKey("CLEAR");
        type("nihao"); settled();
        ime.onCursorMove(-2); left(1); settled();
        check(view.composing.equals("niao") && view.composeCursor==2,"draft cursor edit");
        ime.onKey(UNDO); settled();
        check(view.composing.equals("nihao") && view.composeCursor==3,"draft cursor undo");
        ime.onKey(UP); settled(); field("已有","");
        check(view.composing.isEmpty(),"clear only pinyin");
        ime.onKey(UNDO); settled();
        check(view.composing.equals("nihao") && view.composeCursor==3,"recover pinyin");
        left(60); settled(); field("已有","");
        check(view.composing.equals("ao"),"long left swipe never crosses draft boundary");
        ime.onKey(UP); ime.onKey(UP); settled(); blank(); ime.onKey(UNDO); field("已有","");
        finish(); normal();
        ime.editor.fixed="左"; ime.editor.selected="选中"; ime.editor.after="右";
        ime.onUpdateSelection(0,0,1,3,-1,-1);
        type("nihao"); settled();
        ime.onKey(UP); settled(); field("左","选中","右");
        check(view.composing.isEmpty() && ime.canUndoDelete(),"cleared draft can be restored over an unchanged selection");
        ime.onKey(UNDO); settled(); field("左","选中","右");
        check(view.composing.replace("'","").equals("nihao"),"restore draft without replacing the selection");
        left(2); settled(); ime.onKey(UNDO); settled(); field("左","选中","右");
        check(view.composing.replace("'","").equals("nihao"),"restore a partial draft over the selection");
        ime.onKey(UP); settled();
        ime.editor.selected="改过";
        ime.onKey(UNDO); settled(); field("左","改过","右");
        check(view.composing.isEmpty(),"changed selected text invalidates draft even at the same offsets");
        type("nihao"); settled(); ime.onKey(UP); settled();
        ime.editor.setSelection(1,1);
        ime.onUpdateSelection(1,3,1,1,-1,-1);
        check(!ime.canUndoDelete(),"collapsing a selection to its start also invalidates recovery");
        ime.editor.setSelection(1,3);
        ime.onUpdateSelection(1,1,1,3,-1,-1);
        ime.onKey(UNDO); settled(); field("左","改过","右");
        check(view.composing.isEmpty(),"reselecting cannot reactivate a stale draft");
        // The first dictionary load may finish between clear and undo. A raw
        // draft has no pending choice from the previous engine to invalidate.
        Field decoder=ShurufaIME.class.getDeclaredField("shared"); decoder.setAccessible(true);
        Engine loaded=ShurufaIME.engine();
        check(loaded!=null,"cold-start fixture has a decoder");
        try {
            decoder.set(null,null);
            type("nihao"); ime.onKey(UP);
            check(ime.canUndoDelete(),"draft captured during initial dictionary load");
        } finally { decoder.set(null,loaded); }
        ime.onKey(UNDO); settled(); field("左","改过","右");
        check(view.composing.replace("'","").equals("nihao"),"dictionary became ready between clear and undo");
        finish(); normal(); ime.editor.fixed="保留";
        type("nihaom"); settled();
        int prefix=view.candidates.indexOf("你好");
        check(prefix>0,"real selectable prefix");
        ime.onCandidate(prefix); settled(); type("a"); settled();
        check(view.composing.startsWith("你好"),"partially chosen prefix");
        ime.onKey(UP); settled(); field("保留","");
        ime.onKey(UNDO); settled();
        check(view.composing.startsWith("你好") && view.candidates.contains("吗"),"restore pending segmentation");
        ime.onCandidate(view.candidates.indexOf("吗")); settled();
        field("保留你好吗","");
        finish(); normal(); ime.editor.fixed="原文";
        ime.onKey("LANG"); type("Apple"); settled();
        left(2); check(ime.editor.fixed.equals("原文App") && ime.editor.composing.isEmpty(),"English partial delete");
        ime.onKey(UNDO); check(ime.editor.fixed.equals("原文Apple") && ime.editor.composing.isEmpty(),"case preserved");
        ime.onKey(UP); field("原文",""); check(ime.editor.composing.isEmpty(),"clear active English only");
        ime.onKey(UNDO); check(ime.editor.fixed.equals("原文Apple") && ime.editor.composing.isEmpty(),"restore as literal English");
        finish(); normal(); ime.editor.fixed="待办";
        type("v12"); ime.onKey(UP); field("待办","");
        check(view.utility.isEmpty(),"V mode closed");
        ime.onKey(UNDO); check(view.composing.equals("v12") && view.utility.equals("v"),"V mode restored");
        finish();
        for (String mode:new String[]{"t9","wubi"}) {
            ime.prefs.putString("mode",mode);
            normal(); ime.editor.fixed="已有";
            if (mode.equals("t9")) { ime.onKey("T6"); ime.onKey("T4"); } else type("wq");
            settled(); String prior=view.composing;
            check(!prior.isEmpty(),mode+" draft");
            ime.onKey(UP); field("已有",""); check(view.composing.isEmpty(),mode+" clear");
            ime.onKey(UNDO); settled(); check(view.composing.equals(prior),mode+" restore");
            finish();
        }
        ime.prefs.putString("mode","hand"); normal(); ime.editor.fixed="已写";
        view.strokes.add(new float[]{0,0,10,10}); view.strokes.add(new float[]{1,2,3,4});
        left(1); field("已写",""); check(view.strokes.size()==1,"remove one stroke");
        ime.onKey(UNDO); check(view.strokes.size()==2,"restore last stroke");
        ime.onKey(UP); field("已写",""); check(view.strokes.isEmpty(),"clear ink before text");
        finish(); ime.prefs.putString("mode","qwerty");
    }

    private static List<String> rows() { return ShurufaIME.engine().user.historyNewestFirst(); }

    private static Properties keys() throws Exception {
        Field f=ShurufaIME.class.getDeclaredField("habits"); f.setAccessible(true);
        return counts(((InputHabits)f.get(null)).keys);
    }

    private static Properties counts(KeyCounts keys) {
        Properties out=new Properties(); keys.write(out); return out;
    }

    private static void counters() {
        InputHabits stats=new InputHabits(), reference=new InputHabits();
        InputHabits.Receipt first=stats.commit(InputHabits.KIND_MIXED,1,true,2,false,true,true);
        InputHabits.Receipt emoji=stats.pickedEmoji();
        InputHabits.Receipt next=stats.commit(InputHabits.KIND_FULL,0,false,4,true,true,true);
        InputHabits.Receipt english=stats.pickedEnglish();
        reference.pickedEmoji();
        reference.commit(InputHabits.KIND_FULL,0,false,4,true,true,true);
        reference.pickedEnglish();
        double total=stats.total, picked=stats.emojiPicked, shown=stats.enShown;
        check(first.change(false) && !first.change(false) && stats.total==reference.total && stats.mixed==0
                && stats.emojiPicked==reference.emojiPicked && stats.enShown==reference.enShown
                && stats.events==3 && stats.corrected==0,"remove a non-tail event and preserve decayed samples");
        check(emoji.change(false) && next.change(false) && stats.total==0 && stats.enPicked==1
                && stats.emojiShown==0 && stats.events==1,"non-contiguous counter removal");
        check(first.change(true) && next.change(true) && emoji.change(true) && stats.total==total
                && stats.emojiPicked==picked && stats.enShown==shown && stats.events==4,"replay in original order");
        stats.clearLanguage(false);
        check(!english.change(false) && stats.events==0,"explicit counter clear wins");
        int mode=KeyPredictor.PINYIN;
        for (int i=0;i<254;i++) {
            stats.keys.observe(mode,"ni");
            reference.keys.observe(mode,"ni");
        }
        KeyCounts.Receipt middle=stats.keys.observe(mode,"nihao");
        KeyCounts.Receipt later=stats.keys.observe(mode,"niuniu");
        reference.keys.observe(mode,"niuniu");
        Properties all=counts(stats.keys);
        check(middle.change(false) && counts(stats.keys).equals(counts(reference.keys)),"non-tail delete across a rescale");
        check(later.change(false) && middle.change(true) && later.change(true) && all.equals(counts(stats.keys)),
                "exact counter recovery across a rescale");
        stats.finishEdits();
        check(!middle.change(false) && all.equals(counts(stats.keys)),"finished session cannot reapply old deltas");
    }

    private static void records() throws Exception {
        Engine engine=ShurufaIME.engine();
        UserModel user=engine.user;
        user.clear();
        long now=System.currentTimeMillis()/1000;
        user.learnWord(null,"甲词","",now); user.learnWord(null,"乙词","",now);
        UserModel.Choice a=user.chose("甲词",2,now), b=user.chose("乙词",2,now);
        check(user.undoChoice(a) && !user.undoChoice(a)
                && user.choiceBoost(2,now).keySet().equals(Collections.singleton("乙词")),"withdraw only the earlier choice");
        user.chose("乙词",2,now);
        check(!user.undoChoice(b),"a superseded score must not be credited twice on restore");
        user.clear();
        user.learnSentence("上文");
        ReviewHistory.Row first=user.learnSentence("甲词","",null);
        UserModel.RowEdit rowA=new UserModel.RowEdit(first), rowB=new UserModel.RowEdit(user.learnSentence("乙词","",first));
        check(user.records().get(0).follows,"adjacent before deletion");
        user.revise(rowA,""); user.revise(rowB,""); user.revise(rowB,"乙词");
        check(!user.records().get(0).follows,"do not restore a link to an unrelated message");
        user.clear();
        ime.prefs.putBoolean("instant_learning",true).putBoolean("record_chinese",true)
                .putBoolean("touch_prior",true).putLong("habit_clear_epoch",104);
        normal();
        enter("nihao"); enter("women"); settled();
        check(rows().equals(Arrays.asList("我们","你好")),"both accepted rows");
        Properties counts=keys();
        check(!counts.isEmpty(),"key samples present");
        ime.onKey(UP); settled(); blank();
        check(rows().isEmpty() && !user.knows("你好") && !user.knows("我们"),"all commits removed");
        check(keys().isEmpty(),"all key receipts withdrawn");
        ime.onKey(UNDO); ime.onKey(UNDO); settled(); field("你好我们","");
        check(rows().equals(Arrays.asList("我们","你好")) && user.knows("我们") && counts.equals(keys()),
                "restore in original order and exactly once");
        ime.onKey("DEL"); ime.onKey("DEL_REPEAT"); ime.onKey("DEL_REPEAT"); settled();
        check(rows().isEmpty() && !user.knows("你好"),"held deletion spans several receipts");
        ime.onKey(UNDO); settled(); field("你好我们","");
        check(rows().equals(Arrays.asList("我们","你好")) && counts.equals(keys()),"hold recovers one edit");
        finish();
        UserModel disk=new UserModel(); disk.load(ShurufaIME.userFile(ime));
        check(disk.historyNewestFirst().equals(rows()),"restored rows survive restart");
        user.clear(); normal(); enter("nihao"); enter("women"); settled();
        check(user.followers("你好",now).contains("我们"),"a real Chinese pair was learned");
        ime.editor.setSelection(0,2); ime.onUpdateSelection(4,4,0,2,-1,-1);
        left(1); settled();
        check(!user.followers("你好",now).contains("我们") && user.knows("我们"),
                "editing the first Chinese word withdraws its outgoing link only");
        ime.onKey(UNDO); settled();
        check(user.followers("你好",now).contains("我们"),"Chinese link restored once");
        finish();
        normal(); ime.editor.fixed="你好"; ime.onKey(UP); settled();
        check(rows().equals(Arrays.asList("我们","你好")),"previous field with identical text stays intact");
        finish();
        user.clear(); normal(); enter("nihao"); settled();
        ime.editor.fixed="";
        ime.onUpdateSelection(2,2,0,0,-1,-1); // host sent the message and reused the field
        ime.editor.fixed="你好";
        ime.onKey(UP); settled(); blank();
        check(rows().equals(Collections.singletonList("你好")),"sent message survives identical external text");
        finish();
        user.clear(); normal(); enter("nihao"); enter("women"); settled();
        ime.editor.setSelection(0,2);
        ime.onUpdateSelection(4,4,0,2,-1,-1);
        ime.onKey("。"); settled(); field("。","我们");
        check(rows().equals(Collections.singletonList("我们")),"verified selection replacement removes only overwritten text");
        ime.onKey(UP); settled();
        check(rows().isEmpty(),"shifted receipt still found after a replacement");
        finish();
        user.clear(); normal(); enter("nihao"); enter("nihao"); settled();
        List<ReviewHistory.Row> originals=user.records();
        check(originals.size()==2,"duplicate receipts");
        ime.editor.setSelection(0,2);
        ime.onUpdateSelection(4,4,0,2,-1,-1);
        left(1); settled(); field("","你好");
        check(user.records().size()==1 && user.records().get(0).origin==originals.get(0).origin,
                "selection only withdraws its own instance");
        ime.onKey(UNDO); settled(); field("","你好","你好");
        check(user.records().equals(originals),"duplicate rows recover identities");
        ime.onKey(UP); settled(); check(rows().isEmpty(),"duplicate rows clear");
        finish();
        user.clear(); normal(); enter("nihaoma"); settled();
        check(ime.editor.fixed.equals("你好吗") && rows().equals(Collections.singletonList("你好吗")),"test full sentence");
        ime.onKey("DEL"); settled();
        check(rows().equals(Collections.singletonList("你好")) && user.records().get(0).reading.isEmpty()
                && !user.records().get(0).approved(),"partial record retains only actual text");
        ime.onKey(UNDO); settled();
        check(rows().equals(Collections.singletonList("你好吗")) && !user.records().get(0).reading.isEmpty(),
                "unmodified reading restored");
        ime.onKey("。"); ime.onKey("DEL"); settled();
        check(rows().equals(Collections.singletonList("你好吗")),"punctuation is not a learned character");
        left(2); settled();
        check(rows().isEmpty(),"single character remainder is not recorded");
        ime.onKey(UNDO); settled();
        check(rows().equals(Collections.singletonList("你好吗")),"restore entire record");
        ime.onKey(UP); settled(); user.clear();
        ime.onKey(UNDO); settled();
        check(rows().isEmpty() && user.wordCount()==0,"recovering text must not reverse a history wipe");
        finish();
        normal(); enter("nihao"); settled();
        user.editRecord(user.records().get(0),"已编辑");
        ime.onKey(UP); settled();
        check(rows().equals(Collections.singletonList("已编辑")),"manual record edits survive removal");
        ime.onKey(UNDO); settled();
        check(rows().equals(Collections.singletonList("已编辑")),"undo cannot reverse an explicit edit");
        finish();
        user.clear(); normal(); enter("nihao"); settled();
        ime.editor.acceptsDelete=false;
        ime.onKey("DEL"); settled(); ime.onKey(UNDO); field("你好","");
        check(user.knows("你好") && rows().size()==1,"native deletion rejected");
        ime.onKey(UP); settled(); ime.onKey(UNDO); field("你好","");
        check(user.knows("你好") && rows().size()==1,"swipe deletion rejected");
        ime.editor.acceptsDelete=true; ime.editor.ignoreDelete=true;
        left(2); settled(); ime.onKey(UNDO); field("你好","");
        check(user.knows("你好") && rows().size()==1,"editor acknowledged but did not delete");
        ime.onKey("DEL"); ime.editor.fixed="你";
        ime.onUpdateSelection(2,2,1,1,-1,-1); settled();
        check(rows().isEmpty() && !user.knows("你好"),"delayed update confirms actual change");
        ime.editor.accepts=false; ime.onKey(UNDO); settled();
        check(rows().isEmpty() && !user.knows("你好"),"rejected restoration does not recreate records");
        finish();
        user.clear(); normal(); enter("nihao"); settled();
        ime.editor.setSelection(0,2); ime.onUpdateSelection(2,2,0,2,-1,-1);
        left(1); settled(); blank();
        ime.editor.permitsSelection=false;
        ime.onKey(UNDO); settled(); field("你好","");
        check(rows().equals(Collections.singletonList("你好")),"text restored even when the editor refuses to select it");
        finish();
        user.clear(); normal();
        ime.editor=new InputConnection() {
            @Override public boolean commitText(CharSequence text,int position) {
                if (text.toString().equals("我们") || text.toString().equals("你好") && fixed.endsWith("你好")) {
                    composing="";
                    return true; // e.g. editor length filter
                }
                return super.commitText(text,position);
            }
        };
        ime.onStartInputView(ime.info,false);
        Properties beforeFilter=keys();
        enter("women"); settled(); blank();
        check(rows().isEmpty() && !user.knows("我们") && beforeFilter.equals(keys()),"rejected insertion creates no row or key samples");
        enter("nihao"); enter("nihao"); settled(); field("你好","");
        check(rows().equals(Collections.singletonList("你好")),"a filtered duplicate cannot borrow the earlier receipt");
        ime.onKey(UP); settled();
        check(rows().isEmpty() && !user.knows("你好"),"accepted instance can still be withdrawn");
        finish();
        user.clear(); normal();
        CountDownLatch gate=pause();
        try {
            type("nihao"); ime.onKey("SPACE"); ime.onKey(UP);
            blank();
        } finally { gate.countDown(); }
        settled(); blank();
        check(rows().isEmpty() && !user.knows("你好"),"queued deletion follows deferred candidate");
        ime.onKey(UNDO); settled(); field("你好","");
        check(rows().equals(Collections.singletonList("你好")),"queued receipt recoverable");
        finish();
        user.clear(); normal(); gate=pause();
        try { type("nihao"); ime.onKey("SPACE"); ime.onKey(UP); ime.onKey(UNDO); }
        finally { gate.countDown(); }
        settled(); field("你好","");
        check(rows().equals(Collections.singletonList("你好")),"rapid queued clear and restore");
        finish();
        user.clear(); normal(); gate=pause();
        try {
            type("nihao"); ime.onKey("SPACE"); ime.onKey(UP);
            ime.onWindowHidden();
        } finally { gate.countDown(); }
        settled(); ime.onKey(UNDO); field("你好","");
        check(rows().equals(Collections.singletonList("你好")),"no deferred destructive swipe after the keyboard disappears");
        finish();
        user.clear(); normal(); gate=pause();
        try {
            type("nihao"); ime.onKey("SPACE"); ime.onKey(UP);
            start(TYPE_CLASS_TEXT,0); ime.editor.fixed="下一框";
        } finally { gate.countDown(); }
        settled(); ime.onKey(UNDO); field("下一框","");
        check(rows().isEmpty(),"stale queue cannot learn or delete in a new field");
        finish();
        EnglishEngine g=ShurufaIME.english(); g.clearUser();
        normal(); ime.onKey("LANG"); enter("hello"); enter("world"); settled();
        g.save(ShurufaIME.enUserFile(ime));
        check(savedEnglish().contains("B\thello world\t1.0"),"a real English pair was learned");
        ime.editor.setSelection(0,5); ime.onUpdateSelection(12,12,0,5,-1,-1);
        left(1); settled();
        g.save(ShurufaIME.enUserFile(ime));
        check(savedEnglish().stream().noneMatch(line->line.contains("hello")) && g.hasUserWord("world"),
                "no trace of a deleted English prefix remains in saved bigrams");
        ime.onKey(UNDO); settled();
        g.save(ShurufaIME.enUserFile(ime));
        check(savedEnglish().contains("B\thello world\t1.0"),"English link restored once");
        ime.onKey(UP); settled();
        g.save(ShurufaIME.enUserFile(ime));
        check(savedEnglish().isEmpty(),"English word and link counts removed exactly once");
        finish(); g.clearUser();
        normal(); ime.onKey("LANG"); type("zebra"); ime.onKey("SPACE"); settled();
        check(g.hasUserWord("zebra"),"English word accepted");
        ime.onKey("DEL"); settled();
        check(g.hasUserWord("zebra"),"a trailing space is not the word");
        ime.onKey("DEL"); settled();
        check(!g.hasUserWord("zebra"),"editing the word withdraws the count");
        ime.onKey(UNDO); settled();
        check(g.hasUserWord("zebra"),"restoring the word restores the count");
        ime.onKey(UP); settled(); g.clearUser(); ime.onKey(UNDO); settled();
        check(!g.hasUserWord("zebra"),"English user clear wins");
        finish();
    }

    private static void practice() throws Exception {
        TrialTyping trial=new TrialTyping(ime,true);
        TrialTyping.Result r=trial.input("MODE:qwerty",null,null);
        for (String key:new String[]{"EMO:🇨🇳","n","i","h","a","o"}) r=trial.input(key,r,null);
        r=trial.input(UP,r,null);
        check(r.text.equals("🇨🇳") && r.composing.isEmpty(),"trial clears only draft");
        r=trial.input(UNDO,r,null);
        check(r.text.equals("🇨🇳") && r.composing.replace("'","").equals("nihao"),"trial restores draft");
        r=trial.input(UP,r,null); r=trial.input("DEL_LEFT:1",r,null);
        check(r.text.isEmpty(),"practice deletes flag as one unit");
        r=trial.input(UNDO,r,null); r=trial.input("LANG",r,null); r=trial.input("x",r,null);
        r=trial.input(UP,r,null);
        check(r.text.equals("🇨🇳"),"trial English pending suffix only");
        r=trial.input(UP,r,null); r=trial.input("RESET",r,null); r=trial.input(UNDO,r,null);
        check(r.text.isEmpty(),"reset invalidates trial undo");
    }

    public static void main(String[] args) throws Exception {
        Field f=ShurufaIME.class.getDeclaredField("worker"); f.setAccessible(true);
        worker=(ExecutorService)f.get(null);
        try {
            ime.onCreate(); view=(KeyboardView)ime.onCreateInputView(); flush();
            gestures(); editor(); rangeReplay(); isolation(); drafts(); counters(); records(); practice();
            DragAndTapTests.run();
            System.out.println("PASS "+checks+" backspace, swipe, undo and confirmed history checks");
        } finally { ime.onDestroy(); worker.shutdownNow(); }
    }
}
