package com.shurufa.ime;

import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;

import static android.text.InputType.*;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

/** Verify the application's actual text independently of the keyboard's preview. */
public final class LiteralInputTests {
    private static final class Editor extends InputConnection {
        boolean ignoreSelection, reject, dropLetters;
        int mirrors;
        @Override public boolean setComposingText(CharSequence value,int position) {
            mirrors++;
            return false;
        }
        @Override public boolean setSelection(int start,int end) {
            return ignoreSelection || super.setSelection(start,end);
        }
        @Override public boolean commitText(CharSequence value,int position) {
            if (reject) return false;
            return dropLetters || super.commitText(value,position);
        }
    }

    private static Editor english(String before,String after) throws Exception {
        Editor e=new Editor();
        e.fixed=before; e.after=after;
        ime.editor=e;
        EditorInfo info=new EditorInfo();
        info.inputType=TYPE_CLASS_TEXT;
        info.initialSelStart=info.initialSelEnd=before.length();
        ime.onStartInputView(info,false); settled();
        ime.onKey("LANG"); settled();
        return e;
    }

    private static void field(String left,String right) {
        check(ime.editor.fixed.equals(left) && ime.editor.after.equals(right)
                && ime.editor.composing.isEmpty() && ime.editor.selected.isEmpty()
                && ime.editor.batch==0,"expected "+left+"|"+right+" got "+ime.editor.fixed+"["
                +ime.editor.selected+"]"+ime.editor.composing+"|"+ime.editor.after);
        if (ime.editor instanceof Editor) check(((Editor)ime.editor).mirrors==0,"no English composing writes");
    }

    private static int choice(String word) {
        int i=view.candidates.indexOf(word);
        check(i>=0,"missing "+word+" in "+view.candidates);
        return i;
    }

    private static void literal() throws Exception {
        for (int action=0;action<3;action++) {
            ime.prefs.putInt(CompositionExit.SWITCH,action).putInt(CompositionExit.HIDE,action);
            for (String event:new String[]{"switch","hide","space","punctuation","paste","enter","disabled"}) {
                ShurufaIME.english().clearUser();
                english("old ","TAIL");
                String typed="Teh";
                for (int i=0;i<typed.length();i++) {
                    ime.onKey(typed.substring(i,i+1));
                    field("old "+typed.substring(0,i+1),"TAIL");
                }
                settled();
                check(!view.highlight && view.candidates.contains("The"),"correction offered "+view.candidates);
                String extra="";
                switch (event) {
                    case "switch": ime.onKey("LANG"); break;
                    case "hide": ime.onTool("hide"); ime.onFinishInputView(false); ime.onWindowHidden(); break;
                    case "space": ime.onKey("SPACE"); ime.onKey("."); extra=" ."; break;
                    case "punctuation": ime.onKey("."); extra="."; break;
                    case "paste": ime.onKey("EMO:🐖"); extra="🐖"; break;
                    case "enter": ime.onKey("ENTER"); break;
                    case "disabled": ime.onKey("CLEAR"); break;
                }
                settled();
                field("old "+typed+extra,"TAIL");
                check(!ime.hasDraft(),"finished "+event);
                finish();
            }
        }
        ime.prefs.edit().remove(CompositionExit.SWITCH).remove(CompositionExit.HIDE).apply();
        ShurufaIME.english().clearUser();
        english("Teh ","TAIL"); type("Teh"); settled();
        ime.onCandidate(choice("The")); settled(); field("Teh The ","TAIL");
        ime.onKey("!"); field("Teh The!","TAIL");
        finish();
        english("he",""); type("hel"); settled();
        ime.onCandidate(choice("hello")); settled(); field("hehello ","");
        ime.onKey("SPACE"); ime.onKey("?"); settled(); field("hehello  ?","");
        finish();
        english("abc","def"); type("pig"); settled();
        ime.onCursorMove(-1); field("abcpi","gdef");
        ime.onCandidate(choice("🐖")); settled(); field("abc🐖","def");
        finish();
        english("abc","def"); type("plus"); settled();
        ime.onCandidate(choice("+")); settled(); field("abc+","def");
        finish();
        english("a",""); type("lessthan"); settled();
        ime.onCandidate(choice("<")); settled(); field("a<",">");
        ime.onKey(">"); settled(); field("a<>","");
        finish();
        english("a","z"); type("lessthan"); settled();
        ime.onCandidate(choice("<")); settled(); field("a<","z");
        finish();
        english("a","z"); type("can't"); settled();
        ime.onCursorMove(-2); field("acan","'tz");
        ime.onKey("DEL"); field("aca","'tz");
        ime.onKey(DeleteSwipe.RESTORE); settled(); field("acan","'tz");
        ime.onKey(DeleteSwipe.ALL); field("a","z");
        ime.onKey(DeleteSwipe.RESTORE); settled(); field("acan","'tz");
        finish();
    }

    private static void refused() throws Exception {
        for (int i=0;i<7;i++) {
            ShurufaIME.english().clearUser();
            Editor e=english("teh ","!");
            e.dropLetters=i==6;
            type("teh"); settled(); int pick=choice("the");
            if (i==0) e.ignoreSelection=true;
            if (i==1) e.permitsSelection=false;
            if (i==2) e.reject=true;
            if (i==3) e.setSelection(3,3); // Same letters, different range. No selection callback.
            if (i==4) e.fixed="abc teh";
            if (i==5) e.after="changed";
            e.dropLetters=false;
            ime.onCandidate(pick); settled();
            field(i==6 ? "teh " : i==4 ? "abc teh" : i==3 ? "teh" : "teh teh",i==3 ? " teh!" : i==5 ? "changed" : "!");
            check(!ShurufaIME.english().hasUserWord("the"),"no false correction receipt "+i);
            finish();
        }
        normal(); type("nihao"); settled();
        CountDownLatch gate=pause();
        try {
            ime.onKey("LANG"); type("hel"); ime.onCandidate(choice("hello"));
            type("a"); ime.onKey("LANG");
        } finally { gate.countDown(); }
        settled(); field("你好hello a","");
        finish();
        start(TYPE_CLASS_TEXT,PRIVATE); settled(); ime.onKey("LANG");
        type("secret"); ime.onKey("SPACE"); settled();
        field("secret ",""); check(ime.editor.reads==0,"no private field reads");
        finish();
    }
    private static String input() throws Exception {
        Field field=ShurufaIME.class.getDeclaredField("input"); field.setAccessible(true);
        return (String)field.get(ime);
    }

    private static void pending(String prefix,String raw) throws Exception {
        settled(); field("old","");
        Engine e=ShurufaIME.engine();
        check(input().equals(raw) && e.pendingText().equals(prefix) && view.composing.startsWith(prefix),
                "expected "+prefix+"+"+raw+" got "+e.pendingText()+"+"+input()+", "+view.composing);
        check(e.user.records().isEmpty(),"no provisional learning");
    }

    private static void partial(String value,String spelling) throws Exception {
        if (view.candidates.contains(value)) ime.onCandidate(choice(value));
        else {
            if (!view.isMore()) ime.onTool("expand");
            settled();
            int tab=view.groupLabels.indexOf(spelling);
            if (tab<0) tab=0;
            int i=view.groups.get(tab).indexOf(value);
            check(i>=0,"partial "+value+" missing "+view.groupLabels+" "+view.groups.get(tab));
            ime.onTool("moretab:"+tab); ime.onTool("more:"+tab+":"+i);
        }
        settled();
    }

    private static void rollback() throws Exception {
        Engine e=ShurufaIME.engine();
        ime.prefs.putBoolean("record_chinese",true).putString("mode","qwerty");
        e.user.clear();
        normal(); ime.editor.fixed="old";
        type("nihaom"); settled(); int index=choice("你好");
        CountDownLatch gate=pause();
        try {
            ime.onCandidate(index); type("a"); ime.onKey("DEL");
        } finally { gate.countDown(); }
        pending("","nihaoma");
        ime.onKey("DEL"); pending("","nihaom");
        partial("你好","nihao"); pending("你好","m");
        ime.onKey(DeleteSwipe.ALL); settled(); field("old","");
        ime.onKey(DeleteSwipe.RESTORE); pending("你好","m");
        ime.onKey("DEL"); pending("","nihaom");
        type("a"); settled();
        partial("你","ni"); pending("你","haoma");
        partial("好","hao"); pending("你好","ma");
        ime.onKey("DEL"); pending("你","haoma");
        ime.onKey("DEL"); pending("","nihaoma");
        partial("你","ni"); partial("好","hao");
        ime.onCandidate(choice("吗")); settled();
        field("old你好吗","");
        check(!ime.hasDraft() && e.pendingText().isEmpty() && e.user.records().size()==1,
                "re-picked word learned exactly once "+e.user.records().size());
        ime.onKey("DEL"); settled(); field("old你好","");
        finish(); e.user.clear();

        normal(); ime.editor.fixed="old";
        type("ni'hao'ma"); settled();
        partial("你","ni"); pending("你","hao'ma");
        ime.onCursorMove(-3);
        type("x"); pending("你","haox'ma");
        ime.onKey("DEL"); pending("","ni'haox'ma");
        ime.onKey("DEL"); pending("","ni'hao'ma");
        finish();
        ime.prefs.putBoolean(CompositionExit.UNDO_PICK,false);
        normal(); ime.editor.fixed="old";
        type("nihaoma"); settled(); partial("你","ni");
        ime.onKey("DEL"); pending("你","haom");
        ime.prefs.putBoolean(CompositionExit.UNDO_PICK,true);
        ime.onKey("DEL"); pending("","nihaom");
        finish(); ime.prefs.edit().remove(CompositionExit.UNDO_PICK).apply();

        ime.prefs.putString("mode","t9"); normal(); ime.editor.fixed="old";
        for (char digit:"6442662".toCharArray()) ime.onKey("T"+digit);
        settled(); ime.onKey("PY:ni"); settled();
        String raw=input();
        check(raw.startsWith("ni'"),"locked T9 syllable "+raw);
        partial("你","ni"); pending("你","42662");
        ime.onKey("DEL"); pending("",raw);
        finish();
        ime.prefs.putString("mode","qwerty");
    }

    private static void trial() throws Exception {
        TrialTyping trial=new TrialTyping(ime,true);
        TrialTyping.Result next=trial.input("MODE:english",null,null);
        for (String key:new String[]{"t","e","h"}) next=trial.input(key,next,null);
        check(next.text.equals("teh") && next.labels.contains("the"),"literal trial with correction");
        next=trial.input("PICK:"+next.labels.indexOf("the"),next,null);
        check(next.text.equals("the "),"explicit trial correction");
        for (String k:new String[]{".","t","e","h","SPACE",".","h","i","TEXT_AT:0","HIDE"})
            next=trial.input(k,next,null);
        check(next.text.equals("the.teh .hi") && next.textCaret==0,"manual spaces, movement and hide");
        for (String k:new String[]{"RESET","MODE:qwerty","n","i","SEP","h","a","o","m"})
            next=trial.input(k,next,null);
        int at=next.labels.indexOf("你");
        check(at>=0,"trial partial choice "+next.labels);
        next=trial.input("PICK:"+at,next,null);
        check(next.prefix.equals("你") && next.text.isEmpty(),"trial prefix remains local");
        for (String k:new String[]{"a",DeleteSwipe.ALL,DeleteSwipe.RESTORE,"MOVE:-2","DEL"})
            next=trial.input(k,next,null);
        check(next.prefix.isEmpty() && next.keys.equals("ni'haoma") && next.draftAt==6 &&
                next.text.isEmpty(),"trial restores raw and preserves the inner caret");
    }

    public static void main(String[] args) throws Exception {
        Field f=ShurufaIME.class.getDeclaredField("worker"); f.setAccessible(true);
        worker=(ExecutorService)f.get(null);
        try {
            ime.onCreate(); view=(KeyboardView)ime.onCreateInputView(); flush();
            literal(); refused(); rollback(); trial();
            System.out.println("PASS "+checks+" literal English and partial choice checks");
        } finally { ime.onDestroy(); worker.shutdownNow(); }
    }
}
