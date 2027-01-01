package com.shurufa.ime;

import android.os.Build;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;
import java.util.concurrent.CountDownLatch;

import static android.text.InputType.TYPE_CLASS_TEXT;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

/** Punctuation insertion, draft edits and native cursor fallbacks on isolated fields. */
final class EditingTests {
    /** A controlled editor can apply each commit to the same field value until
     * the host renders its next frame. Only the last replacement survives. */
    private static final class Remark extends InputConnection {
        final String prefix;
        String payload;
        int commits;
        Remark(String prefix) { this.prefix=fixed=prefix; }
        @Override public boolean commitText(CharSequence s,int position) {
            fixed=prefix;
            after="";
            commits++;
            payload=s.toString();
            return super.commitText(s,position);
        }
    }

    /** The application leaves this field inside one call, counted once armed,
     * or inside the next commit if when is 0. Only endBatchEdit may follow. */
    private static final class Leaving extends InputConnection {
        static final int ACCEPT=0, REFUSE=1, THROW=2;
        final Runnable host;
        final int when, result;
        boolean armed, left, readsThrow;
        int calls, late;

        Leaving(Runnable host,int when,int result) { this.host=host; this.when=when; this.result=result; }

        private boolean leaves(boolean commit) {
            if (left) { late++; return false; }
            if (!armed || (when==0 ? !commit : ++calls!=when)) return false;
            armed=false;
            host.run();
            return left=true;
        }
        private boolean wrote(boolean ok,boolean commit) {
            if (!leaves(commit)) return ok;
            if (result==THROW) throw new IllegalStateException("closed while writing");
            return ok && result==ACCEPT;
        }
        private <T> T looked(T value) {
            if (leaves(false) && readsThrow && result==THROW) throw new IllegalStateException("closed while reading");
            return value;
        }

        @Override public boolean beginBatchEdit() { return super.beginBatchEdit() | leaves(false); }
        @Override public boolean commitText(CharSequence s,int at) { return wrote(super.commitText(s,at),true); }
        @Override public boolean setSelection(int a,int b) { return wrote(super.setSelection(a,b),false); }
        @Override public boolean sendKeyEvent(KeyEvent event) { return wrote(super.sendKeyEvent(event),false); }
        @Override public SurroundingText getSurroundingText(int a,int b,int flags) {
            return looked(super.getSurroundingText(a,b,flags));
        }
        @Override public ExtractedText getExtractedText(ExtractedTextRequest request,int flags) {
            return looked(super.getExtractedText(request,flags));
        }
        @Override public CharSequence getSelectedText(int flags) { return looked(super.getSelectedText(flags)); }
        @Override public CharSequence getTextBeforeCursor(int n,int flags) {
            return looked(super.getTextBeforeCursor(n,flags));
        }
        @Override public CharSequence getTextAfterCursor(int n,int flags) {
            return looked(super.getTextAfterCursor(n,flags));
        }
    }

    /** An editor that stays open for the whole call. */
    private static boolean put(EditorActions actions,InputConnection ic,String key,String replacing) {
        return actions.type(ic,key,replacing,() -> true);
    }

    private static void field(String left,String right) {
        check(left.equals(ime.editor.fixed) && right.equals(ime.editor.after),
                "expected "+left+"|"+right+" got "+ime.editor.fixed+"|"+ime.editor.after);
        check(ime.editor.batch==0,"balanced editor edit");
    }

    private static void rules() {
        for (String pair : new String[]{"()","[]","{}","<>","（）","【】","「」","『』","《》","〈〉","〔〕",
                "［］","｛｝","＜＞","〖〗","〘〙","〚〛","｢｣","｟｠","〝〞",
                "“”","‘’","«»","‹›","„“","‚‘","＂＂","＇＇","''","\"\"","``"}) {
            String l=pair.substring(0,1),r=pair.substring(1);
            check(TextEditing.closing(l,"","").equals(r),"empty "+pair);
            check(TextEditing.closing(l,"","右").equals(r),"start "+pair);
            check(TextEditing.closing(l,"。","").equals(r),"end "+pair);
            check(TextEditing.closing(l,"左","右").isEmpty(),"interior "+pair);
            check(TextEditing.closing(l,null,"").isEmpty(),"unknown left "+pair);
            check(TextEditing.closing(l,"",null).isEmpty(),"unknown right "+pair);
            Remark note=new Remark("备注 ");
            EditorActions editing=new EditorActions();
            check(put(editing,note,l,"") && note.commits==1 && pair.equals(note.payload)
                    && note.fixed.equals(note.prefix+l) && note.after.equals(r),"single replacement "+pair);
            check(put(editing,note,r,"") && note.commits==1 && note.fixed.equals(note.prefix+pair)
                    && note.after.isEmpty(),"skip only the inserted closer "+pair);
        }
        check(TextEditing.closing("。","","").isEmpty() && TextEditing.closing("'","l","").isEmpty(),
                "ordinary punctuation and apostrophe");
        check(TextEditing.closing("\"","文字","").equals("\"") &&
                TextEditing.closing("'","文","").equals("'"),"quote after ordinary text");
        String[] clusters={"a","测","e\u0301","👍🏿","👩‍👩‍👧‍👦","🇨🇳","🇫🇷","1️⃣","🧑🏽‍💻","㊗️","\r\n","b"};
        String all=String.join("",clusters);
        int at=0;
        for (String c:clusters) {
            int end=at+c.length();
            check(TextEditing.move(all,at,1)==end,"forward "+c);
            check(TextEditing.move(all,end,-1)==at,"backward "+c);
            at=end;
        }
        check(TextEditing.move(all,0,-40)==0 && TextEditing.move(all,0,40)==at,"clamp");
        CursorSwipe swipe=new CursorSwipe();
        swipe.start(240,40,2,-1);
        check(swipe.travel(255,42)==0 && !swipe.active(),"small motion is a tap");
        check(swipe.travel(263,41)==1 && swipe.active(),"cross space threshold");
        check(swipe.travel(309,39)==2 && swipe.travel(261,46)==-2,"direction change");
        swipe.cancel();
        check(!swipe.active() && swipe.travel(21,42)==0,"cancel");
        swipe.start(300,30,2,2);
        check(swipe.travel(296,93)==0 && !swipe.armed(),"vertical leaves gesture");
        swipe.start(300,3,2,2);
        check(swipe.travel(249,8)==-3 && swipe.anchorIndex()==2,"text drag");
        check(TextEditing.rawIndex("ni'hao","64426",4,true)==3,"T9 display to digits");
    }

    private static void filtered() {
        EditorActions actions=new EditorActions();
        InputConnection shortField=new InputConnection() {
            @Override public boolean commitText(CharSequence s,int pos) {
                return super.commitText(s.subSequence(0,1),pos);
            }
        };
        shortField.fixed="原文";
        check(put(actions,shortField,"（","") && shortField.fixed.equals("原文（")
                && shortField.after.isEmpty() && shortField.arrows==0,"one character left, keep the opener");
        shortField.after="）";
        check(put(actions,shortField,"）","") && shortField.fixed.equals("原文（）")
                && shortField.after.equals("）"),"a filtered closer is never tracked");
        InputConnection blocked=new InputConnection() {
            @Override public boolean commitText(CharSequence s,int pos) { return true; }
        };
        blocked.fixed="保留";
        check(put(actions,blocked,"【","") && blocked.fixed.equals("保留") && blocked.arrows==0,
                "field at capacity must not move");
        blocked.fixed="备注【】【】";
        check(put(actions,blocked,"【","") && blocked.fixed.equals("备注【】【】") && blocked.after.isEmpty(),
                "a full field that already ends in the same pair must not move");
        blocked.fixed="备注【】"; blocked.snapshot=false;
        check(put(actions,blocked,"【","") && blocked.fixed.equals("备注【】") && blocked.arrows==0,
                "a legacy editor at capacity must not enter an old pair");
        blocked.fixed="【】【】";
        check(put(actions,blocked,"【","") && blocked.fixed.equals("【】【】") && blocked.arrows==0,
                "an unchanged legacy window is not proof of a write");
        InputConnection repeated=new InputConnection();
        repeated.fixed="备注【】【】";
        check(put(actions,repeated,"【","") && repeated.fixed.equals("备注【】【】【") && repeated.after.equals("】"),
                "consecutive pairs are still editable when accepted");
        InputConnection noOffset=new InputConnection();
        noOffset.unknownOffset=true;
        noOffset.fixed="行\n🧑🏽‍💻";
        check(put(actions,noOffset,"{","") && noOffset.fixed.equals("行\n🧑🏽‍💻{")
                && noOffset.after.equals("}") && noOffset.arrows==1,"relative move with unknown window offset");
        InputConnection noMove=new InputConnection() {
            @Override public boolean setSelection(int a,int b) { throw new UnsupportedOperationException(); }
            @Override public boolean sendKeyEvent(android.view.KeyEvent event) { return false; }
        };
        check(put(actions,noMove,"《","") && noMove.fixed.equals("《》") && noMove.after.isEmpty(),
                "a refused caret move never repeats or deletes either half");
        InputConnection moved=new InputConnection() {
            @Override public boolean setSelection(int a,int b) {
                super.setSelection(a,b);
                return false;
            }
        };
        moved.after="原文";
        check(put(actions,moved,"「","") && moved.fixed.equals("「") && moved.after.equals("」原文")
                && moved.arrows==0,"a rejected but applied selection never moves twice");
        check(put(actions,moved,"」","") && moved.fixed.equals("「」") && moved.after.equals("原文")
                && moved.arrows==0,"skipping a closer never jumps over the following text");
        InputConnection stale=new InputConnection() {
            @Override public boolean commitText(CharSequence s,int pos) {
                super.commitText(s,pos);
                throw new IllegalStateException("host disconnected after accepting an edit");
            }
        };
        check(!put(actions,stale,"【","") && stale.fixed.equals("【】") && stale.arrows==0,
                "a throwing commit is not replayed");
        InputConnection placed=new InputConnection() {
            @Override public boolean commitText(CharSequence s,int pos) {
                super.commitText(s,pos);
                return setSelection(fixed.length()-1,fixed.length()-1);
            }
        };
        check(put(actions,placed,"“","") && placed.fixed.equals("“") && placed.after.equals("”")
                && placed.arrows==0,"host already placed the caret");
        InputConnection composing=new InputConnection();
        composing.fixed="很长的备注🧑🏽‍💻";
        composing.composing="left";
        check(put(actions,composing,"[","left") && composing.fixed.equals("很长的备注🧑🏽‍💻[")
                && composing.after.equals("]") && composing.composing.isEmpty(),
                "replaces a composing span and uses the absolute UTF-16 offset");
    }

    /** What the service does on a switch: the pairs of the old field are
     * forgotten. The next field has a pair of its own or plain text. */
    private static Runnable arrive(EditorActions actions,InputConnection next,boolean paired) {
        return () -> {
            actions.reset();
            if (paired) put(actions,next,"（","");
            else next.fixed="新";
        };
    }

    private static void arrived(EditorActions actions,InputConnection next,boolean paired,String closer,String label) {
        if (paired) {
            check(next.fixed.equals("（") && next.after.equals("）"),"new pair untouched "+label);
            put(actions,next,"）","");
            check(next.fixed.equals("（）") && next.after.isEmpty(),"new pair still tracked "+label);
        } else {
            check(next.fixed.equals("新") && next.after.isEmpty(),"new text untouched "+label);
            next.after=closer;
            put(actions,next,closer,"");
            check(next.fixed.equals("新"+closer) && next.after.equals(closer),"old pair inherited "+label);
        }
    }

    /** Leave at every editor call in turn, then once not at all. */
    private static void leftWhilePairing() {
        int api=Build.VERSION.SDK_INT;
        try {
            for (int sdk:new int[]{26,api}) for (boolean skip:new boolean[]{false,true})
            for (boolean arrows:new boolean[]{false,true}) for (boolean paired:new boolean[]{false,true})
            for (int result=Leaving.ACCEPT;result<=Leaving.THROW;result++) for (int when=1;;when++) {
                Build.VERSION.SDK_INT=sdk;
                String label="sdk="+sdk+" skip="+skip+" arrows="+arrows+" paired="+paired+" result="+result+" call="+when;
                EditorActions actions=new EditorActions();
                InputConnection next=new InputConnection();
                Leaving old=new Leaving(arrive(actions,next,paired),when,result);
                old.fixed="备注"; old.permitsSelection=!arrows; old.readsThrow=true;
                if (skip) put(actions,old,"【","");
                old.armed=true;
                boolean ok=actions.type(old,skip ? "】" : "【","",() -> !old.left);
                old.armed=false;
                String text=old.fixed+old.after;
                check(old.late==0,"calls after the field was left: "+old.late+" "+label);
                check(text.equals("备注【】") || !skip && text.equals("备注"),"at most one pair "+text+" "+label);
                if (old.left) { arrived(actions,next,paired,"】",label); continue; }
                check(ok && when>1 && old.fixed.equals(skip ? "备注【】" : "备注【")
                        && old.after.equals(skip ? "" : "】"),"normal pair "+label);
                break;
            }
        } finally { Build.VERSION.SDK_INT=api; }
    }

    /** The same for the English word replaced by a symbol. */
    private static void leftWhileReplacing() {
        for (boolean paired:new boolean[]{false,true})
        for (int result=Leaving.ACCEPT;result<=Leaving.THROW;result++) for (int when=1;;when++) {
            String label="literal paired="+paired+" result="+result+" call="+when;
            EditorActions actions=new EditorActions();
            InputConnection next=new InputConnection();
            Leaving old=new Leaving(arrive(actions,next,paired),when,result);
            old.fixed="a ";
            EnglishEdit edit=new EnglishEdit();
            check(edit.begin(old) && old.commitText("lessthan",1),"typed word "+label);
            old.armed=true;
            boolean ok=edit.literal(old,"lessthan",8,"<",new CommitTrail(),actions,() -> !old.left);
            old.armed=false;
            String text=old.fixed+old.selected+old.after;
            check(old.late==0 && old.batch==0,"calls after the word was left: "+old.late+" "+label);
            check(text.equals("a lessthan") || text.equals("a <>"),"at most one replacement "+text+" "+label);
            if (old.left) { check(!ok,"no receipt "+label); arrived(actions,next,paired,">",label); continue; }
            check(ok && when>1 && old.fixed.equals("a <") && old.after.equals(">"),"normal replacement "+label);
            put(actions,old,">","");
            check(old.fixed.equals("a <>") && old.after.isEmpty(),"its closer is tracked "+label);
            break;
        }
    }

    /** The service: a pair is committed while the application changes the
     * session, or only the connection so far. */
    private static void switchedWhilePairing() throws Exception {
        for (int result=Leaving.ACCEPT;result<=Leaving.THROW;result++) for (boolean session:new boolean[]{true,false}) {
            String label="result="+result+" session="+session;
            InputConnection next=new InputConnection();
            next.fixed="新"; next.after="】";
            EditorInfo first=new EditorInfo(), second=new EditorInfo();
            first.inputType=second.inputType=TYPE_CLASS_TEXT;
            second.initialSelStart=second.initialSelEnd=1;
            Leaving old=new Leaving(() -> {
                if (session) ime.onFinishInput();
                ime.editor=next;
                if (session) ime.onStartInputView(second,false);
            },0,result);
            old.fixed="备注";
            ime.editor=old;
            ime.onStartInputView(first,false); settled();
            old.armed=true;
            ime.onKey("【");
            check(old.left,"left while committing "+label);
            if (!session) { ime.onFinishInput(); ime.onStartInputView(second,false); }
            settled();
            check(old.late==0 && old.fixed.equals("备注【】") && old.after.isEmpty(),
                    "one pair and no late call: "+old.late+" "+label);
            field("新","】");
            ime.onKey("】"); settled(); field("新】","】");
            next.after="";
            ime.onKey("【"); settled(); field("新】【","】");
            ime.onKey("】"); settled(); field("新】【】","");
            finish();
        }
    }

    private static void host() throws Exception {
        ime.prefs.putString("mode","qwerty").putBoolean("start_english",false).putBoolean(TextEditing.PAIRS,true);
        Remark note=new Remark("");
        ime.editor=note;
        android.view.inputmethod.EditorInfo info=new android.view.inputmethod.EditorInfo();
        info.inputType=TYPE_CLASS_TEXT;
        ime.onStartInputView(info,false); settled();
        ime.onKey("（");field("（","）");
        check(note.commits==1 && "（）".equals(note.payload),"the IME sends one pair to the remark editor");
        finish();normal();ime.onKey("（");field("（","）");
        type("nihao"); ime.onKey("SPACE"); settled();field("（你好","）");
        ime.onKey("）");field("（你好）","");
        finish();normal();
        int api=Build.VERSION.SDK_INT;
        try {
            Build.VERSION.SDK_INT=26;
            ime.onKey("[");field("[","]");
            ime.onKey("]");field("[]","");
            check(ime.editor.arrows==2,"legacy insertion and overtype each use a single arrow");
        } finally { Build.VERSION.SDK_INT=api; }
        finish();normal();ime.editor.permitsSelection=false;
        ime.onKey("“");field("“","”");
        ime.onKey("”");field("“”","");
        check(ime.editor.arrows==2,"editor rejecting setSelection can enter and skip a generated closer");
        finish();normal();ime.editor.after="）";ime.onKey("（");field("（","）");
        finish();normal();ime.editor.fixed="左";ime.editor.after="右";ime.onKey("【");field("左【","右");
        finish();normal();ime.editor.after="原文";ime.onKey("「");field("「","」原文");
        finish();normal();ime.editor.fixed="原文";ime.onKey("《");field("原文《","》");
        finish();normal();ime.editor.selected="选择";ime.onKey("(");field("(","");
        finish();normal();ime.editor.after=null;ime.onKey("【");
        check(ime.editor.fixed.equals("【") && ime.editor.after==null,"editor refused context");
        finish();normal();ime.editor.accepts=false;ime.onKey("{");field("","");
        ime.editor.accepts=true;ime.editor.acceptsClose=false;ime.onKey("{");field("{","}");
        finish();normal();ime.prefs.putBoolean(TextEditing.PAIRS,false);ime.onKey("[");field("[","");
        ime.prefs.putBoolean(TextEditing.PAIRS,true);
        finish();start(PASSWORD,0);type("a(");ime.onCursorMove(-1);field("a","(");
        check(ime.editor.reads==0 && ime.editor.arrows==1,"secure field never read");
        finish();start(TYPE_CLASS_TEXT,PRIVATE);ime.onKey("【");ime.onCursorMove(-1);field("","【");
        check(ime.editor.reads==0,"private field never read");
        finish();normal();
        CountDownLatch gate=pause();
        try {
            type("nihao");ime.onKey("【");ime.onKey("A");
            field("","");
        } finally {gate.countDown();}
        settled();field("你好【A","】");
        finish();normal();ime.editor.after="右";
        gate=pause();
        try {type("nihao");ime.onKey("（");} finally {gate.countDown();}
        settled();field("你好（","右");
        finish();normal();type("zuokuohao");settled();
        int i=view.candidates.indexOf("（");
        check(i>=0,"left bracket candidate");
        ime.onCandidate(i);settled();field("（","）");
        finish();normal();type("nihao");settled();ime.onCursorMove(-2);
        check(view.composeCursor==3 && view.composing.equals("nihao"),"cursor ignores automatic split");
        ime.onKey("DEL");ime.onKey("h");settled();
        check(view.composing.equals("nihao") && view.composeCursor==3,"edit spelling in place");
        ime.onKey("SPACE");settled();field("你好","");
        finish();normal();gate=pause();
        try {type("nihao");ime.onKey("SPACE");ime.onCursorMove(-1);ime.onKey("X");} finally {gate.countDown();}
        settled();field("你X","好");
        finish();normal();ime.editor.fixed="文🧑🏽‍💻";ime.editor.after="🇩🇪𠮷";ime.onCursorMove(-1);field("文","🧑🏽‍💻🇩🇪𠮷");
        ime.onCursorMove(2);field("文🧑🏽‍💻🇩🇪","𠮷");ime.onCursorMove(4);field("文🧑🏽‍💻🇩🇪𠮷","");
        finish();normal();ime.editor.fixed="前";ime.editor.selected="段";ime.editor.after="后";
        ime.onCursorMove(-1);field("前","段后");
        finish();normal();String longText=new String(new char[240]).replace('\0','字');ime.editor.fixed=longText+"abc";
        ime.onCursorMove(-2);field(longText+"a","bc");
        int sdk=Build.VERSION.SDK_INT;
        try {Build.VERSION.SDK_INT=26;ime.onCursorMove(1);field(longText+"ab","c");}
        finally {Build.VERSION.SDK_INT=sdk;}
        ime.editor.permitsSelection=false;ime.onCursorMove(-1);field(longText+"a","bc");
        ime.editor.unknownOffset=true;ime.onCursorMove(1);field(longText+"ab","c");
        check(ime.editor.arrows==3,"legacy, unsupported and offset fallback");
        finish();ime.prefs.putString("mode","t9");normal();
        for (char c:"64426".toCharArray()) ime.onKey("T"+c);
        settled();ime.onCursorMove(-2);check(view.composeCursor==3,"T9 cursor");
        ime.onKey("DEL");ime.onKey("T4");settled();
        check(view.composing.equals("64426") && view.composeCursor==3,"T9 insert");
        finish();ime.prefs.putString("mode","qwerty").putBoolean("start_english",true);normal();
        type("hllo");ime.onCursorMove(-3);ime.onKey("e");settled();
        check(ime.editor.fixed.equals("he") && ime.editor.after.equals("llo") && ime.editor.composing.isEmpty() && view.composeCursor==2,"English draft correction");
        ime.onKey("(");settled();field("he(","llo");
        finish();ime.prefs.putBoolean("start_english",false);
        ShurufaIME.engine().user.clear();
    }

    private static void trial() throws Exception {
        TrialTyping t=new TrialTyping(new android.content.Context(),true);
        TrialTyping.Result r=t.input("MODE:english",null,null);
        r=t.input("【",r,null);
        check(r.text.equals("【】") && r.textCaret==1,"trial pair");
        r=t.input("A",r,null);r=t.input("】",r,null);
        check(r.text.equals("【A】") && r.textCaret==3,"trial overtype");
        r=t.input("MOVE:-1",r,null);r=t.input("(",r,null);
        check(r.text.equals("【A(】") && r.textCaret==3,"trial middle");
        r=t.input("TEXT_AT:0",r,null);r=t.input("EMO:👩‍💻",r,null);
        r=t.input("MOVE:-1",r,null);
        check(r.textCaret==0,"trial emoji caret");
        r=t.input("MOVE:1",r,null);r=t.input("DEL",r,null);
        check(r.text.equals("【A(】") && r.textCaret==0,"trial deletes emoji as a unit");
        r=t.input("RESET",r,null);r=t.input("MODE:qwerty",r,null);
        for (char c:"niao".toCharArray()) r=t.input(String.valueOf(c),r,null);
        r=t.input("MOVE:-2",r,null);r=t.input("h",r,null);
        check(r.composing.equals("nihao") && r.caret==3,"trial draft");
        r=t.input("SPACE",r,null);r=t.input("（",r,null);
        check(r.text.equals("你好（）") && r.textCaret==3,"trial draft then symbol");
    }

    static void run() throws Exception {
        int before=checks;
        rules();
        filtered();
        leftWhilePairing();
        leftWhileReplacing();
        host();
        switchedWhilePairing();
        trial();
        System.out.println("Symbol pairing / cursor "+(checks-before)+" assertions");
    }
}
