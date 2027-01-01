package com.shurufa.ime;

import android.os.Build;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;
import java.util.concurrent.CountDownLatch;

import static android.text.InputType.TYPE_CLASS_TEXT;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

/** No real editor, accounts or device history. Real candidate worker with
 * deliberate stalls, editor refusals and full selection callbacks. */
final class DragAndTapTests {
    static void run() throws Exception {
        int start=checks;
        directions();
        preview();
        taps();
        mirrored();
        refusals();
        delayed();
        leftWhileMoving();
        leftSpan();
        practice();
        ime.prefs.edit().remove(CompositionExit.MOVE).apply();
        System.out.println("PASS "+(checks-start)+" live range, permission and relocation checks");
    }

    static void directions() throws Exception {
        DeleteSwipe d=new DeleteSwipe();
        for (float dp:new float[]{1,1.5f,2,3,4}) {
            for (int speed:new int[]{50,100,200}) {
                ime.prefs.putInt(DeleteSwipe.SENSITIVITY,speed);
                d.start(7,0,0,dp,ime.prefs);
                d.move(-5*dp,3*dp);
                check(d.tap() && "DEL".equals(d.action()),"touch slop at "+speed);
                d.move(-66*dp,0);
                int max=DeleteSwipe.steps(d.action());
                check(max==(speed==50 ? 2 : speed==100 ? 4 : 7),"pitch "+speed+" "+max);
                d.move(-26*dp,0);
                check(DeleteSwipe.steps(d.action())<max,"return removes fewer");
                d.move(16*dp,0);
                check(d.action()==null && d.repeat()==null,"crossing origin does not undo a previous edit");
                d.move(-66*dp,0);
                check(DeleteSwipe.steps(d.action())==max,"sweep back again");
                d.start(7,0,0,dp,ime.prefs);
                d.move(dp,-23*dp);
                check(d.action()==null,"no accidental clear");
                d.move(dp,-64*dp);
                check(DeleteSwipe.ALL.equals(d.action()),"upwards gate");
            }
        }
        ime.prefs.putInt(DeleteSwipe.SENSITIVITY,0);
        check(DeleteSwipe.speed(ime.prefs)==50,"bound stored sensitivity");
        ime.prefs.putInt(DeleteSwipe.SENSITIVITY,123456);
        check(DeleteSwipe.speed(ime.prefs)==200,"maximum");
        ime.prefs.putInt(DeleteSwipe.SENSITIVITY,100);
        d.start(0,0,0,1,ime.prefs);
        d.move(-205,0); d.limit(2);
        d.move(-187,0);
        check("DEL_LEFT:1".equals(d.action()),"overdrag does not delay reversal");
        d.move(-169,0);
        check(d.action()==null,"short text fully restored under the finger");
        d.move(-187,0);
        check("DEL_LEFT:1".equals(d.action()),"can scrub again after restoring the last character");
        d.move(0,0);
        check(d.action()==null,"the physical origin always cancels");
        for (int mask=0;mask<8;mask++) {
            ime.prefs.putBoolean(DeleteSwipe.SWIPE_LEFT,(mask&1)>0)
                    .putBoolean(DeleteSwipe.SWIPE_RIGHT,(mask&2)>0).putBoolean(DeleteSwipe.SWIPE_UP,(mask&4)>0);
            for (int j=0;j<3;j++) {
                d.start(2,50,50,1,ime.prefs);
                d.move(j==0?0:j==1?75:50,j==2?0:50);
                check((d.action()!=null)==((mask&(1<<j))!=0) && d.repeat()==null,"mask "+mask+" axis "+j);
                d.move(50,50);
                check(d.action()==null,"return to origin");
            }
        }
        ime.prefs.putBoolean(DeleteSwipe.SWIPE_RIGHT,false);
        normal(); ime.editor.fixed="abc";
        ime.onKey("DEL_LEFT:1");
        check(ime.editor.fixed.equals("ab") && !ime.canUndoDelete(),"disabled undo does not retain removed text");
        ime.prefs.putBoolean(DeleteSwipe.SWIPE_RIGHT,true);
        ime.onKey(DeleteSwipe.RESTORE);
        check(ime.editor.fixed.equals("ab"),"disabled recovery cannot be revived");
        ime.prefs.putBoolean(DeleteSwipe.SWIPE_LEFT,false).putBoolean(DeleteSwipe.SWIPE_UP,false);
        ime.onKey("DEL_LEFT:1"); ime.onKey(DeleteSwipe.ALL);
        check(ime.editor.fixed.equals("ab"),"service also enforces directions");
        ime.onKey("DEL"); ime.onKey(DeleteSwipe.RESTORE);
        check(ime.editor.fixed.equals("ab"),"undo remains available for the ordinary key");
        ime.prefs.putBoolean(DeleteSwipe.SWIPE_LEFT,true).putBoolean(DeleteSwipe.SWIPE_UP,true);
        finish();
    }

    private static void frame(DeletePreview.Source source,int n,String left,String right,int count) {
        DeletePreview.Frame f=source.at(n);
        check(f.count==count && f.line.text.equals(left+right) && f.line.end==left.length(),
                "preview "+left+"|"+right+" x"+count+" got "+f.line.text+"@"+f.line.end+" x"+f.count);
    }

    private static void preview() throws Exception {
        ime.prefs.putString("mode","qwerty").putBoolean("start_english",false);
        normal();
        String all="你🇫🇷a\u0301👩🏽‍💻";
        ime.editor.fixed=all; ime.editor.after="右";
        DeletePreview.Source drag=ime.beginDeletePreview(false);
        int reads=ime.editor.reads;
        for (int i=0;i<4;i++) {
            frame(drag,1,"你🇫🇷a\u0301","右",1);
            frame(drag,3,"你","右",3);
            frame(drag,2,"你🇫🇷","右",2);
            frame(drag,64,"","右",4);
            frame(drag,0,all,"右",0);
        }
        check(ime.editor.reads==reads && ime.editor.fixed.equals(all) && !ime.canUndoDelete(),
                "dragging does not read on MOVE, edit the host or start recovery");
        check(drag.current(),"matching field");
        ime.onKey("DEL_LEFT:2");
        check(ime.editor.fixed.equals("你🇫🇷") && !drag.current(),"snapshot expires on commit");
        DeletePreview.Source undo=ime.beginDeletePreview(true);
        frame(undo,1,all,"右",1);
        frame(undo,0,"你🇫🇷","右",0);
        frame(undo,1,all,"右",1);
        check(ime.editor.fixed.equals("你🇫🇷") && undo.current(),"previewing undo does not write");
        ime.onKey(DeleteSwipe.RESTORE);
        check(ime.editor.fixed.equals(all),"one commit on lift");
        drag=ime.beginDeletePreview(false);
        ime.editor.after="改";
        check(!drag.current(),"same caret with changed suffix invalidates preview");
        ime.editor.selected="选中";
        drag=ime.beginDeletePreview(false);
        frame(drag,40,all,"改",1);
        check(drag.at(40).selected && drag.at(0).line.start!=drag.at(0).line.end,"selection previews");
        finish();
        normal(); type("nihao"); settled(); ime.onCursorMove(-1);
        drag=ime.beginDeletePreview(false);
        frame(drag,3,"n","o",3); frame(drag,1,"nih","o",1); frame(drag,0,"niha","o",0);
        check(view.composing.equals("nihao") && ime.editor.fixed.isEmpty(),"pending word unchanged");
        ime.onKey("DEL_LEFT:3");
        check(view.composing.equals("no"),"commit at draft caret");
        frame(ime.beginDeletePreview(true),1,"niha","o",1);
        ime.onKey(DeleteSwipe.RESTORE); settled();
        check(view.composing.equals("nihao"),"undo at draft caret");
        ime.onKey("CLEAR"); ime.onKey("LANG"); type("Apple");
        drag=ime.beginDeletePreview(false); frame(drag,3,"Ap","",3);
        check(ime.editor.fixed.equals("Apple") && ime.editor.composing.isEmpty(),"no temporary English writes");
        finish();
        start(TYPE_CLASS_TEXT,PRIVATE); settled();
        ime.editor.fixed="123456";
        check(ime.beginDeletePreview(false)==null && ime.beginDeletePreview(true)==null && ime.editor.reads==0,
                "no drag reads in private editor");
        finish();
    }

    private static void click(int old,int tap) {
        check(ime.editor.setSelection(tap,tap),"host moves the caret");
        ime.onUpdateSelection(old,old,tap,tap,-1,-1);
    }

    private static void field(String left,String right) {
        check(ime.editor.fixed.equals(left) && right.equals(ime.editor.after) && ime.editor.selected.isEmpty()
                && ime.editor.batch==0,"wanted "+left+"|"+right+" got "+ime.editor.fixed+"["+ime.editor.composing+"]|"+ime.editor.after);
    }

    private static void taps() throws Exception {
        check(CompositionExit.read(ime.prefs,CompositionExit.MOVE)==CompositionExit.KEEP,"default keeps a draft");
        check(CompositionExit.read(ime.prefs,CompositionExit.SWITCH)==CompositionExit.FIRST
                && CompositionExit.read(ime.prefs,CompositionExit.HIDE)==CompositionExit.FIRST,"other defaults unaffected");
        for (int action=0;action<=3;action++) for (int tap:new int[]{1,3}) {
            ime.prefs.putInt(CompositionExit.MOVE,action);
            normal(); ime.editor.fixed="ab"; ime.editor.after="cd";
            type("nihao"); settled();
            String word=action==0 ? first() : action==1 ? "nihao" : "";
            check(!first().isEmpty() && ime.hasDraft(),"pending Chinese candidate");
            click(2,tap); settled();
            if (tap<2) field("a","b"+word+"cd"); else field("ab"+word+"c","d");
            check(ime.hasDraft()==(action==CompositionExit.KEEP),"draft policy "+action);
            if (action==CompositionExit.KEEP) {
                check(view.composing.replace("'","").equals("nihao"),"preserve raw while moving");
                ime.onKey("ENTER"); settled();
                if (tap==1) field("anihao","bcd"); else field("abcnihao","d");
            }
            finish();
        }
        for (int action=0;action<=3;action++) {
            ime.prefs.putInt(CompositionExit.MOVE,action);
            normal(); ime.editor.fixed="zz"; type("nihaom"); settled();
            int pick=view.candidates.indexOf("你好");
            check(pick>=0,"prefix"); ime.onCandidate(pick); type("a"); settled();
            click(2,0); settled();
            String result=new String[]{"你好吗","你好ma","你好",""}[action];
            field("","zz"+result);
            if (action==3) { ime.onKey("SPACE"); settled(); field("你好吗","zz"); }
            finish();
        }
        ime.prefs.putInt(CompositionExit.MOVE,CompositionExit.FIRST);
        normal(); ime.editor.fixed="abc"; type("nihao"); settled();
        ime.onUpdateSelection(2,2,3,3,-1,-1);
        field("abc",""); check(ime.hasDraft(),"own insertion callback never submits a draft");
        ime.onCursorMove(-2); ime.onComposeTap(1);
        check(ime.hasDraft(),"composition-line controls do not trigger host tap policy");
        ime.editor.fixed=""; ime.onUpdateSelection(3,3,0,0,-1,-1); settled();
        field("",""); check(ime.hasDraft(),"a cleared host cannot receive a pending auto-commit");
        finish();
        ime.prefs.putInt(CompositionExit.MOVE,CompositionExit.RAW);
        normal(); ime.editor.fixed="hello"; type("nihao"); settled();
        ime.editor.setSelection(1,4); ime.onUpdateSelection(5,5,1,4,-1,-1); settled();
        check(ime.editor.selected.equals("ell") && ime.hasDraft(),"a selection is not a tap");
        finish();
        int sdk=Build.VERSION.SDK_INT;
        try {
            for (int api:new int[]{26,35}) {
                Build.VERSION.SDK_INT=api;
                normal(); ime.editor.fixed="abcd"; ime.editor.after=new String(new char[3000]).replace('\0','甲');
                type("nihao"); settled(); click(4,2904); settled();
                check(ime.editor.fixed.startsWith("abcdnihao") && ime.editor.fixed.length()==2909
                        && ime.editor.after.length()==100,"distant caret API "+api);
                finish();
            }
        } finally { Build.VERSION.SDK_INT=sdk; }
    }

    private static void mirrored() throws Exception {
        for (int action=0;action<=3;action++) for (int tap:new int[]{1,6}) {
            ime.prefs.putInt(CompositionExit.MOVE,action);
            normal(); ime.editor.fixed="ab"; ime.editor.after="cd";
            ime.onKey("LANG"); type("teh"); settled();
            ime.onUpdateSelection(2,2,5,5,-1,-1);
            check(ime.editor.fixed.equals("abteh") && ime.editor.composing.isEmpty() && ime.hasDraft(),"English callback");
            String w="teh";
            click(5,tap); settled();
            if (tap==1) field("a","b"+w+"cd"); else field("ab"+w+"c","d");
            check(ime.editor.composing.isEmpty() && !ime.hasDraft(),"English ignores exit policy "+action);
            type("a"); settled();
            if (tap==1) field("aa","btehcd"); else field("abtehca","d");
            finish();
        }
        ime.prefs.putInt(CompositionExit.MOVE,3);
        normal(); ime.editor.fixed="ab"; ime.onKey("LANG"); type("hello"); settled();
        click(7,4); type("x"); settled();
        field("abhex","llo"); check(view.composing.equals("hexllo"),"retarget inside a literal word");
        finish();
        normal(); ime.editor.fixed="ab"; ime.onKey("LANG"); type("hello"); settled();
        click(7,4); click(4,7); type("x"); settled();
        field("abhellox",""); check(view.composing.equals("hellox"),"tap back at end of word");
        finish();
        normal(); ime.editor.fixed="ab"; ime.onKey("LANG"); type("word"); settled();
        ime.editor.setSelection(0,0); ime.editor.after="abxxxx"; ime.onUpdateSelection(6,6,0,0,-1,-1);
        field("","abxxxx"); check(!ime.hasDraft(),"app replaced the mirrored span");
        finish();
        normal(); ime.editor.fixed="ab"; ime.onKey("LANG"); type("word"); settled();
        ime.editor.setSelection(1,3); ime.onUpdateSelection(6,6,1,3,-1,-1);
        check("bw".equals(ime.editor.selected) && !ime.hasDraft(),"preserve host selection, release old mirror");
        type("x"); settled();
        check("ax".equals(ime.editor.fixed) && ime.editor.composing.isEmpty() && "ord".equals(ime.editor.after),"selection replaced only once");
        finish();
    }

    private static class Editor extends InputConnection {
        boolean ignoreRange, failMark, failResume;
        int limit=Integer.MAX_VALUE;
        @Override public boolean setSelection(int a,int b) {
            return ignoreRange || super.setSelection(a,b);
        }
        @Override public boolean commitText(CharSequence text,int at) {
            return super.commitText(text.subSequence(0,Math.min(limit,text.length())),at);
        }
        @Override public boolean setComposingRegion(int a,int b) {
            if (failMark) throw new AbstractMethodError();
            return super.setComposingRegion(a,b);
        }
        @Override public boolean setComposingText(CharSequence word,int at) {
            if (failResume) throw new IllegalStateException("editor refused");
            return super.setComposingText(word,at);
        }
    }

    private static Editor editor() throws Exception {
        Editor editor=new Editor();
        open(editor);
        return editor;
    }

    private static void open(Editor editor) throws Exception {
        editor.fixed="AB"; editor.after="CD";
        EditorInfo info=new EditorInfo(); info.inputType=TYPE_CLASS_TEXT;
        ime.editor=editor;
        ime.onStartInputView(info,false); settled();
    }

    private static void refusals() throws Exception {
        UserModel history=ShurufaIME.engine().user;
        ime.prefs.putBoolean("record_chinese",true).putInt(CompositionExit.MOVE,CompositionExit.FIRST);
        for (int i=0;i<5;i++) {
            history.clear();
            Editor e=editor();
            type("nihao"); settled();
            e.setSelection(3,3);
            e.permitsSelection=i!=0;
            e.ignoreRange=i==1;
            e.accepts=i!=2;
            if (i>=3) e.limit=i-3;
            ime.onUpdateSelection(2,2,3,3,-1,-1); settled();
            field(i==4?"AB你C":"ABC","D");
            check(ime.hasDraft()==(i!=4),"restore intact input after rejected commit "+i);
            check(history.records().isEmpty(),"never learn a filtered commit "+i);
            if (i!=4) {
                e.permitsSelection=e.accepts=true; e.ignoreRange=false; e.limit=128;
                ime.onKey("ENTER"); settled(); field("ABCnihao","D");
            }
            finish();
        }
        history.clear();
        normal(); enter("nihao"); settled();
        click(2,0); type("women"); settled(); click(0,2); settled();
        field("我们你好","");
        check(history.records().size()==2,"relocation accepted once");
        ime.onKey("DEL_LEFT:2"); settled();
        field("我们","");
        check(history.records().size()==1 && history.knows("我们") && !history.knows("你好"),
                "receipt moved with insertion at prior caret");
        finish(); history.clear();
        ime.prefs.putInt(CompositionExit.MOVE,CompositionExit.KEEP);
        for (int i=0;i<2;i++) {
            Editor e=editor(); ime.onKey("LANG"); type("teh"); settled();
            e.failMark=e.failResume=true;
            click(5,i==0?1:3); settled();
            if (i==0) field("A","BtehCD");
            else field("ABt","ehCD");
            check(ime.hasDraft()==(i==1),"English needs no composing region");
            finish();
        }
    }

    private static void delayed() throws Exception {
        ime.prefs.putInt(CompositionExit.MOVE,CompositionExit.FIRST);
        for (int test=0;test<4;test++) {
            normal(); ime.editor.fixed="abc"; ime.editor.after="de";
            CountDownLatch gate=pause();
            try {
                type("nihao"); click(3,1);
                field("a","bcde");
                if (test==1) click(1,4);
                if (test==2) { ime.editor.fixed=""; ime.editor.after=""; }
                if (test==3) start(TYPE_CLASS_TEXT,0);
            } finally { gate.countDown(); }
            settled();
            if (test==0) field("a","bc你好de");
            else if (test==1) field("abc你好d","e");
            else field("","");
            finish();
        }
    }

    /** The application leaves this field inside the given call, counted from
     * the moment it is armed. Any later call except endBatchEdit is late. */
    private static final class Leaving extends Editor {
        static final int ACCEPT=0, REFUSE=1, THROW=2;
        final Runnable host;
        final int when, result;
        boolean armed, left, taken, quietAfterCommit;
        int calls, late;

        Leaving(Runnable host,int when,int result) { this.host=host; this.when=when; this.result=result; }

        private void step() {
            if (left) { late++; return; }
            if (!armed || ++calls!=when) return;
            armed=false;
            host.run();
            left=true;
        }
        /** The answer to the write during which the field was left. */
        private boolean wrote(boolean ok) {
            boolean before=left;
            step();
            if (before || !left) return ok;
            if (result==THROW) throw new IllegalStateException("closed while writing");
            return ok && result==ACCEPT;
        }
        private void looked() { if (left || !taken || !quietAfterCommit) step(); }

        @Override public boolean beginBatchEdit() { boolean ok=super.beginBatchEdit(); step(); return ok; }
        @Override public boolean setSelection(int a,int b) { return wrote(super.setSelection(a,b)); }
        @Override public boolean finishComposingText() { return wrote(super.finishComposingText()); }
        @Override public boolean setComposingText(CharSequence word,int at) { return wrote(super.setComposingText(word,at)); }
        @Override public boolean commitText(CharSequence text,int at) {
            boolean ok=wrote(super.commitText(text,at));
            if (!left) taken=true;
            return ok;
        }
        @Override public SurroundingText getSurroundingText(int a,int b,int flags) {
            SurroundingText s=super.getSurroundingText(a,b,flags); looked(); return s;
        }
        @Override public ExtractedText getExtractedText(ExtractedTextRequest r,int flags) {
            ExtractedText s=super.getExtractedText(r,flags); looked(); return s;
        }
        @Override public CharSequence getTextBeforeCursor(int n,int flags) {
            if (left) late++;
            return super.getTextBeforeCursor(n,flags);
        }
        @Override public CharSequence getTextAfterCursor(int n,int flags) {
            if (left) late++;
            return super.getTextAfterCursor(n,flags);
        }
        @Override public CharSequence getSelectedText(int flags) {
            if (left) late++;
            return super.getSelectedText(flags);
        }
    }

    /** With a new session, or with only the connection replaced so far. */
    private static Runnable leave(InputConnection next,boolean session,boolean typed) {
        return () -> {
            if (session) ime.onFinishInput();
            ime.editor=next;
            if (!session) return;
            EditorInfo info=new EditorInfo(); info.inputType=TYPE_CLASS_TEXT;
            ime.onStartInputView(info,false);
            if (typed) type("ni");
        };
    }

    private static void leftWhileMoving() throws Exception {
        ime.prefs.putBoolean("record_chinese",true).putInt(CompositionExit.MOVE,CompositionExit.FIRST);
        for (int result=Leaving.ACCEPT;result<=Leaving.THROW;result++) for (boolean session:new boolean[]{true,false}) {
            leaving("nihao",true,false,session,false,result);
            leaving("nihao",true,true,session,false,result);
        }
        leaving("nihao",true,false,true,true,Leaving.ACCEPT);
        leaving("nihao",true,true,true,true,Leaving.ACCEPT);
        ime.prefs.putString("mode","wubi");
        for (int result=Leaving.ACCEPT;result<=Leaving.THROW;result++) for (boolean session:new boolean[]{true,false}) {
            leaving("w",true,false,session,false,result);
            // An exception from a plain commit is still reported to the caller.
            if (result!=Leaving.THROW) leaving("w",false,false,session,false,result);
        }
        ime.prefs.putString("mode","qwerty");
        ShurufaIME.engine().user.clear();
    }

    /** Leave at every editor call in turn, then once not at all. */
    private static void leaving(String keys,boolean tap,boolean deferred,boolean session,boolean typed,int result) throws Exception {
        UserModel history=ShurufaIME.engine().user;
        boolean pinyin=keys.equals("nihao");
        for (int when=1;;when++) {
            String label=keys+" tap="+tap+" deferred="+deferred+" session="+session+" typed="+typed+" result="+result+" call="+when;
            history.clear();
            InputConnection next=new InputConnection();
            next.fixed="new"; next.after="!";
            Leaving old=new Leaving(leave(next,session,typed),when,result);
            old.quietAfterCommit=true;
            open(old);
            CountDownLatch gate=deferred ? pause() : null;
            String word="你好";
            try {
                type(keys);
                if (!deferred) { settled(); word=first(); }
                check(!word.isEmpty() && ime.hasDraft(),"draft before leaving "+label);
                if (tap) old.setSelection(3,3);
                if (!deferred) old.armed=true;
                if (tap) ime.onUpdateSelection(2,2,3,3,-1,-1); else ime.onKey("SPACE");
                if (deferred) old.armed=true;
            } finally { if (gate!=null) gate.countDown(); }
            settled();
            old.armed=false;
            String text=old.fixed+old.composing+old.selected+old.after;
            check(old.late==0,"calls to the editor after it was left: "+old.late+" "+label);
            check(old.batch==0,"every batch is ended "+label);
            check(text.equals("ABCD") || text.equals("AB"+word+"CD"),"at most one commit "+text+" "+label);
            if (!old.left) {
                check(when>1,"commit observed "+label);
                if (tap) field("AB"+word+"C","D"); else field("AB"+word,"CD");
                check(!ime.hasDraft() && (!pinyin || !history.records().isEmpty()),"normal receipt kept "+label);
                finish();
                break;
            }
            check(next.fixed.equals("new") && next.after.equals("!") && next.composing.isEmpty() && next.batches==0,
                    "new field untouched "+next.fixed+"["+next.composing+"]"+next.after+" "+label);
            // Leaving at the last caret move comes after a valid receipt.
            if (!old.taken) check(history.records().isEmpty(),"old word learned "+label);
            if (typed) {
                check(ime.hasDraft() && view.composing.replace("'","").equals("ni") && !view.candidates.isEmpty(),
                        "draft of the new session kept "+view.composing+" "+label);
                ime.onKey("ENTER"); settled();
                check(next.fixed.equals("newni") && next.after.equals("!"),"new session still types "+next.fixed+" "+label);
            } else if (session) check(!ime.hasDraft(),"old draft in the new session "+label);
            finish();
        }
        history.clear();
    }

    private static Leaving span(int when,int result) {
        Leaving e=new Leaving(() -> { },when,result);
        e.fixed="AB"; e.after="CD";
        e.setComposingText("teh",1);
        return e;
    }

    /** Mirrored words need a downloaded keyboard in the service. Check both
     * edits directly, including the way back after a refused composition. */
    private static void leftSpan() {
        for (int result=Leaving.ACCEPT;result<=Leaving.THROW;result++) {
            for (boolean refuse:new boolean[]{false,true}) for (int when=1;;when++) {
                String label="keep refuse="+refuse+" result="+result+" call="+when;
                Leaving e=span(when,result);
                EditorRelocation.Origin origin=EditorRelocation.Origin.read(e,"teh");
                check(e.setSelection(6,6),"host moves the caret");
                EditorRelocation move=EditorRelocation.at(e,origin,"teh",6);
                check(move!=null,"relocatable span");
                e.failResume=refuse;
                e.armed=true;
                boolean moved=move.apply(e,"",true,new CommitTrail(),() -> !e.left,null);
                check(e.late==0 && e.batch==0,"stale span edit "+e.late+" "+label);
                if (e.left) { check(!moved,"left editor is no success "+label); continue; }
                check(moved!=refuse && e.fixed.equals(refuse ? "ABtehC" : "ABC")
                        && e.composing.equals(refuse ? "" : "teh") && e.after.equals("D"),"span moved or put back "+label);
                break;
            }
            for (int when=1;;when++) {
                String label="inside result="+result+" call="+when;
                Leaving e=span(when,result);
                EditorRelocation.Origin origin=EditorRelocation.Origin.read(e,"teh");
                e.armed=true;
                boolean edited=origin.editInside(e,"tehx",1,() -> !e.left);
                check(e.late==0 && e.batch==0,"stale edit inside a word "+e.late+" "+label);
                if (e.left) continue;
                check(edited && e.fixed.equals("AB") && e.composing.equals("tehx") && e.after.equals("CD"),"edited in place "+label);
                break;
            }
        }
    }

    private static void practice() throws Exception {
        for (int action=0;action<=3;action++) {
            ime.prefs.putInt(CompositionExit.MOVE,action);
            TrialTyping t=new TrialTyping(ime,true);
            TrialTyping.Result r=t.input("MODE:qwerty",null,null);
            for (String k:new String[]{"EMO:🐖","n","i","h","a","o"}) r=t.input(k,r,null);
            frame(r.preview(false),2,"nih","",2);
            r=t.input("TEXT_AT:0",r,null);
            check(r.text.equals(new String[]{"🐖你好","🐖nihao","🐖","🐖"}[action])
                    && r.textCaret==0 && r.draft==(action==3),"trial tap "+action);
        }
    }
}
