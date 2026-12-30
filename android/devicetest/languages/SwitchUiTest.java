package com.shurufa.ime;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.inputmethodservice.InputMethodService;
import android.view.View;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.Spanned;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** After InputSetupTest on a disposable emulator. Measure dispatch separately
 * from waiting for a cold, signed resource to become available on the worker. */
public final class SwitchUiTest extends Instrumentation {
    private boolean disposable,editing,builtin,edge,dictionaries,codes;
    private InputMethodService ime;
    private View keyboard;
    private EditText editor;
    private SharedPreferences prefs;
    private float x,y;
    private final Map<String,RectF> controls=new java.util.HashMap<>();
    private int aligned;
    private int checks;
    private long coldWaitMs;
    private Throwable failure;
    private final List<Long> dispatch=new ArrayList<>();
    private final List<Long> resolve=new ArrayList<>();

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        disposable=args!=null && "yes".equals(args.getString("disposable"));
        builtin=args!=null && "builtin".equals(args.getString("editing"));
        editing=builtin || args!=null && "yes".equals(args.getString("editing"));
        edge=args!=null && "yes".equals(args.getString("edge"));
        codes=args!=null && "yes".equals(args.getString("codes"));
        dictionaries=args!=null && "yes".equals(args.getString("dictionaries"));
        start();
    }

    private void check(boolean ok,String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private static Object get(Object target,String name) {
        try {
            Class<?> clazz=target==null ? ShurufaIME.class : target.getClass();
            Field f=clazz.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private void ui(final Runnable body) {
        runOnMainSync(new Runnable() {
            public void run() {
                try { body.run(); }
                catch (Throwable t) { failure=t; }
            }
        });
        if (failure!=null) throw new AssertionError(failure);
    }

    private String mode() {
        return (Boolean)get(ime,"chinese") ? (String)get(ime,"mode") : "english";
    }

    private void editor(Context target) {
        final Activity a=startActivitySync(new Intent().setClassName(target,"com.shurufa.ime.SettingsActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
        ui(new Runnable() { public void run() {
            if (codes) {
                editor=(EditText)get(a,"homeTrial");
                check(editor!=null && editor.isShown(),"home trial");
                editor.performClick();
            } else {
                editor=new EditText(a);
                editor.setSingleLine(true);
                editor.setSaveEnabled(false);
                a.addContentView(editor,new FrameLayout.LayoutParams(-1,-2,Gravity.TOP));
            }
            editor.requestFocus();
        } });
        for (int i=0;i<100;i++) {
            ui(new Runnable() { public void run() {
                ime=(InputMethodService)get(null,"live");
                if (ime!=null && ime.isInputViewShown() && (Boolean)get(ime,"fieldActive")) {
                    View view=(View)get(ime,"view");
                    if (view!=null && view.isShown() && view.getWidth()>0) {
                        keyboard=view;
                        return;
                    }
                }
                ((InputMethodManager)a.getSystemService(Context.INPUT_METHOD_SERVICE))
                        .showSoftInput(editor,InputMethodManager.SHOW_IMPLICIT);
            }});
            if (keyboard!=null) break;
            SystemClock.sleep(100);
        }
        check(keyboard!=null,"activate the disposable preview IME first");
        waitForIdleSync();
        SystemClock.sleep(260);
    }

    private void event(int kind,float localX,float localY) {
        long now=SystemClock.uptimeMillis();
        MotionEvent e=MotionEvent.obtain(now,now,kind,localX,localY,0);
        try { check(keyboard.dispatchTouchEvent(e),"event "+kind); }
        finally { e.recycle(); }
    }

    private void positions(String mode,Map<?,?> keys,int[] origin) {
        KeyboardLayout layout=new KeyboardLayout(mode);
        check(!keys.containsKey("EMOJI") && !keys.containsKey("SEP"),"extra default key "+mode);
        for (String id:new String[]{"LANG","SYM","NUM","SPACE","ENTER","DEL","SHIFT","COMMA","DOT"}) {
            if ("fullhand".equals(mode) && (id.equals("DEL") || id.equals("COMMA") || id.equals("DOT"))) continue;
            if (id.equals("SHIFT") && (!KeyboardLayout.alphabetic(mode)
                    || layout.profile!=null && layout.profile.keypad())) continue;
            Object key=keys.get(layout.controlId(id));
            check(key!=null,mode+" missing "+id);
            RectF frame=new RectF((RectF)get(key,"rect"));
            frame.offset(origin[0],origin[1]);
            RectF expected=controls.get(id);
            if (expected==null) controls.put(id,frame);
            else {
                check(Math.abs(frame.centerX()-expected.centerX())<=2 && Math.abs(frame.centerY()-expected.centerY())<=2
                        && Math.abs(frame.width()-expected.width())<=2 && Math.abs(frame.height()-expected.height())<=2,
                        mode+" "+id+" expected "+expected+" actual "+frame+" row "+get(keyboard,"rowH")
                                +" keyboard "+keyboard.getWidth()+"x"+keyboard.getHeight());
                aligned++;
            }
        }
    }

    private void cycle(final String from,final String to,final boolean touch) {
        ui(new Runnable() { public void run() {
            check(from.equals(mode()),"before "+from);
            Map<?,?> keys=(Map<?,?>)get(keyboard,"keys");
            Object lang=keys.get("LANG");
            check(lang!=null,"missing language key "+from);
            RectF bounds=(RectF)get(lang,"rect");
            int[] origin=new int[2];
            keyboard.getLocationOnScreen(origin);
            if (touch) {
                positions(from,keys,origin);
                float centerX=origin[0]+bounds.centerX(),centerY=origin[1]+bounds.centerY();
                if (x==0) { x=centerX; y=centerY; }
                check(Math.abs(x-centerX)<=2 && Math.abs(y-centerY)<=2,
                        from+" shifted by "+(centerX-x)+","+(centerY-y));
                event(MotionEvent.ACTION_DOWN,x-origin[0],y-origin[1]);
            }
            long start=System.nanoTime();
            if (touch) event(MotionEvent.ACTION_UP,x-origin[0],y-origin[1]);
            else try { ime.getClass().getMethod("onKey",String.class).invoke(ime,"LANG"); }
            catch (ReflectiveOperationException e) { throw new AssertionError(e); }
            dispatch.add(System.nanoTime()-start);
            check(to.equals(mode()),"switch "+from+" to "+to+", actual "+mode());
            check(((List<?>)get(keyboard,"candidates")).isEmpty() && !(Boolean)get(keyboard,"holdingCands")
                    && get(keyboard,"paintedLabels")==null,"residual candidates "+from+" -> "+to);
            check(get(keyboard,"candidatePress")==null && !(Boolean)get(keyboard,"secure"),"key state "+to);
            LanguageSession s=(LanguageSession)get(ime,"extension");
            check(s==null ? !to.startsWith("ext.") : to.equals(s.profile.mode),"session "+to);
        }});
    }

    private void ready(final String to) {
        final boolean[] done={false};
        long start=System.nanoTime();
        for (int i=0;i<200;i++) {
            ui(new Runnable() { public void run() {
                check(to.equals(mode()),"late switch "+to);
                LanguageSession s=(LanguageSession)get(ime,"extension");
                if (s!=null && s.loading) return;
                done[0]=true;
                if (s!=null) check(s.result.words.equals(get(keyboard,"candidates")),"late candidates "+to);
                else check(((List<?>)get(keyboard,"candidates")).isEmpty(),"previous language visible on "+to);
            }});
            if (done[0]) break;
            SystemClock.sleep(8);
        }
        check(done[0],"timeout "+to);
        if (to.startsWith("ext.")) resolve.add(System.nanoTime()-start);
        waitForIdleSync();
        SystemClock.sleep(90);
    }

    private void presetCycles(String[] ids,Bundle out) {
        int original=aligned;
        for (int preset=0;preset<KeyboardLayout.UNIFIED;preset++) {
            KeyboardConsistency.Batch plan=new KeyboardConsistency.Batch(prefs);
            final KeyboardConsistency.Change change=plan.prepare(prefs,plan.active,preset,true);
            check(change!=null && change.after.size()==ids.length,"bulk layout "+preset);
            ui(new Runnable() { public void run() { check(change.write(prefs,false),"apply group"); } });
            try {
                waitForIdleSync();
                SystemClock.sleep(160);
                controls.clear();
                for (int i=0;i<ids.length;i++) {
                    String to=ids[(i+1)%ids.length];
                    cycle(ids[i],to,true);
                    ready(to);
                }
                check(new KeyboardConsistency(prefs).differences.isEmpty(),"no common-key conflict "+preset);
            } finally {
                ui(new Runnable() { public void run() { check(change.write(prefs,true),"undo group"); } });
                waitForIdleSync();
            }
        }
        out.putInt("presets",KeyboardLayout.PRESETS.length);
        out.putInt("groupChecks",aligned-original);
    }

    private void select(final String layout) {
        ui(new Runnable() { public void run() {
            try { ime.getClass().getMethod("onTool",String.class).invoke(ime,"mode:"+layout); }
            catch (ReflectiveOperationException e) { throw new AssertionError(e); }
            check(layout.equals(mode()) && InputChoices.primary(prefs).equals(layout),"menu failed "+layout);
        }});
        ready(layout);
    }

    private RectF languageKey() {
        return (RectF)get(((Map<?,?>)get(keyboard,"keys")).get("LANG"),"rect");
    }

    private void tap(RectF bounds) {
        event(MotionEvent.ACTION_DOWN,bounds.centerX(),bounds.centerY());
        event(MotionEvent.ACTION_UP,bounds.centerX(),bounds.centerY());
    }

    private void menu(final String current,final String first) {
        select(current);
        final RectF held=new RectF();
        ui(new Runnable() { public void run() {
            held.set(languageKey());
            event(MotionEvent.ACTION_DOWN,held.centerX(),held.centerY());
        }});
        SystemClock.sleep(585);
        waitForIdleSync();
        ui(new Runnable() { public void run() {
            event(MotionEvent.ACTION_UP,held.centerX(),held.centerY());
            check(mode().equals(current),"hold must not cycle");
            List<?> items=(List<?>)get(keyboard,"languageItems");
            check(items.contains(current) && ((Integer)get(keyboard,"languagePage"))>0,"locate current layout");
            RectF back=(RectF)get(keyboard,"modeBack"),manage=(RectF)get(keyboard,"languageAction");
            check(back.right<=manage.left,"menu controls overlap");
            tap((RectF)get(keyboard,"nextLanguages"));
        }});
        SystemClock.sleep(100);
        waitForIdleSync();
        ui(new Runnable() { public void run() {
            List<?> items=(List<?>)get(keyboard,"languageItems");
            check(items.get(0).equals(first),"last page wraps to first");
            tap((RectF)((List<?>)get(keyboard,"modeRects")).get(0));
            check(first.equals(mode()) && first.equals(InputChoices.primary(prefs)),"jump from menu");
        }});
        ready(first);
    }

    private void swipeMenu(final String[] ids) {
        final float step=34*keyboard.getResources().getDisplayMetrics().density;
        final List<String> shortcuts=InputChoices.quick(prefs);
        for (int run=0;run<=4;run++) {
            final int attempt=run;
            final int source=run<=1 ? 0 : run==2 ? 3 : run==3 ? 4 : 1;
            final int goal=run==1 ? 3 : run==2 ? 4 : run==3 ? 1 : 0;
            ui(new Runnable() { public void run() {
                check(ids[source].equals(mode()),"swipe source");
                if (attempt==1) prefs.edit().putBoolean(ModeSwipe.ENABLED,true).apply();
                if (attempt!=1) ((KeyboardView)keyboard).showModes();
                else keyboard.invalidate();
            }});
            SystemClock.sleep(120);
            waitForIdleSync();
            ui(new Runnable() { public void run() {
                RectF tile=(RectF)((List<?>)get(keyboard,"modeRects")).get(1);
                float x=tile.centerX(),y=tile.centerY();
                float dx=attempt==2 ? step : attempt==4 ? -step : 0;
                float dy=attempt<=1 ? step : attempt==3 ? -step : 0;
                if (attempt==1) {
                    event(MotionEvent.ACTION_DOWN,x,y);
                    event(MotionEvent.ACTION_MOVE,x,y+step);
                    check(ids[source].equals(mode()) && ids[3].equals(((ModeSwipe)get(keyboard,"modeSwipe")).preview()),
                            "preview without switching");
                    event(MotionEvent.ACTION_MOVE,x,y);
                    event(MotionEvent.ACTION_UP,x,y);
                    event(MotionEvent.ACTION_DOWN,x,y);
                    event(MotionEvent.ACTION_MOVE,x+step,y);
                    event(MotionEvent.ACTION_CANCEL,x+step,y);
                    event(MotionEvent.ACTION_DOWN,x,y);
                    event(MotionEvent.ACTION_MOVE,x+step,y+step);
                    event(MotionEvent.ACTION_UP,x+step,y+step);
                    check(ids[source].equals(mode()) && ((KeyboardView)keyboard).isModes(),"return, cancel, diagonal");
                    event(MotionEvent.ACTION_DOWN,x,y);
                    event(MotionEvent.ACTION_MOVE,x,y+step);
                    prefs.edit().putBoolean(ModeSwipe.ENABLED,false).apply();
                    event(MotionEvent.ACTION_UP,x,y+step);
                    check(ids[source].equals(mode()) && ((KeyboardView)keyboard).isModes(),"opt out before release");
                    prefs.edit().putBoolean(ModeSwipe.ENABLED,true).apply();
                }
                event(MotionEvent.ACTION_DOWN,x,y);
                // A fast swipe can be delivered without an intermediate MOVE.
                if (attempt!=4) event(MotionEvent.ACTION_MOVE,x+dx,y+dy);
                event(MotionEvent.ACTION_UP,x+dx,y+dy);
                check(ids[goal].equals(mode()),"menu direction "+attempt);
                check(((KeyboardView)keyboard).isModes()==(attempt==0),"close on successful swipe only");
            }});
            if (run!=0) ready(ids[goal]);
        }
        check(shortcuts.equals(InputChoices.quick(prefs)),"menu swipes never edit quick list");
        prefs.edit().remove(ModeSwipe.ENABLED).apply();
    }

    private void heldSwitches(final String[] ids) {
        final float step=18*keyboard.getResources().getDisplayMetrics().density;
        final List<String> shortcuts=InputChoices.quick(prefs);
        int full=java.util.Arrays.asList(ids).indexOf("fullhand");
        check(full>=0,"full-screen hand input available");
        // Four directions, resize on opening the menu, cross a page boundary.
        int[][] moves={{0,1},{1,0},{0,3},{3,0},{full,full>=3 ? full-3 : full+3},{8,11}};
        for (int run=0;run<6+moves.length;run++) {
            final int attempt=run;
            final int source=run<6 ? 0 : moves[run-6][0];
            final int goal=run<6 ? 0 : moves[run-6][1];
            if (run>=10) select(ids[source]);
            final RectF held=new RectF();
            ui(new Runnable() { public void run() {
                check(mode().equals(ids[source]) && !((KeyboardView)keyboard).isModes(),"held source");
                prefs.edit().putBoolean(ModeSwipe.ENABLED,attempt==0 || attempt==7)
                        .putBoolean(ModeSwipe.QUICK,attempt!=0).apply();
                held.set(languageKey());
                event(MotionEvent.ACTION_DOWN,held.centerX(),held.centerY());
            }});
            SystemClock.sleep(560);
            waitForIdleSync();
            ui(new Runnable() { public void run() {
                KeyboardView view=(KeyboardView)keyboard;
                check(view.isModes() && ids[source].equals(mode()),"open before lifting");
                ModeSwipe swipe=(ModeSwipe)get(keyboard,"modeSwipe");
                float x=held.centerX(),y=held.centerY();
                int direction=attempt<6 ? 1 : goal-source;
                float dx=(direction%3)*step,dy=(direction/3)*step;
                if (attempt!=1 && attempt!=7) {
                    event(MotionEvent.ACTION_MOVE,x+dx,y+dy);
                    check(ids[source].equals(mode()) && (attempt==0 ? swipe.preview()==null :
                            ids[attempt<6 ? 1 : goal].equals(swipe.preview())),"held preview "+attempt);
                }
                if (attempt==2) event(MotionEvent.ACTION_MOVE,x,y);
                if (attempt==4) prefs.edit().putBoolean(ModeSwipe.QUICK,false).apply();
                if (attempt==5) {
                    MotionEvent.PointerProperties[] pp=new MotionEvent.PointerProperties[2];
                    MotionEvent.PointerCoords[] pc=new MotionEvent.PointerCoords[2];
                    for (int i=0;i<2;i++) {
                        pp[i]=new MotionEvent.PointerProperties(); pp[i].id=i;
                        pc[i]=new MotionEvent.PointerCoords(); pc[i].x=x+dx; pc[i].y=y+i*step;
                    }
                    long now=SystemClock.uptimeMillis();
                    MotionEvent two=MotionEvent.obtain(now,now,MotionEvent.ACTION_POINTER_DOWN |
                            1<<MotionEvent.ACTION_POINTER_INDEX_SHIFT,2,pp,pc,0,0,1,1,0,0,0,0);
                    try { keyboard.dispatchTouchEvent(two); } finally { two.recycle(); }
                }
                event(attempt==3 ? MotionEvent.ACTION_CANCEL : MotionEvent.ACTION_UP,
                        attempt==1 || attempt==2 ? x : x+dx,y+dy);
                check(swipe.preview()==null && ids[goal].equals(mode()),"held release "+attempt);
                check(view.isModes()==(attempt<6),"only a valid held release closes the menu");
                if (view.isModes()) view.hidePanel();
            }});
            ready(ids[goal]);
        }
        select(ids[0]);
        check(shortcuts.equals(InputChoices.quick(prefs)),"held swipes preserve tap order");
        prefs.edit().remove(ModeSwipe.QUICK).remove(ModeSwipe.ENABLED).apply();
    }

    private String metric(List<Long> samples) {
        Collections.sort(samples);
        int n=samples.size();
        return String.format(java.util.Locale.ROOT,"n=%d p50=%.2f p95=%.2f max=%.2f ms",
                n,samples.get(n/2)/1e6,samples.get((int)Math.ceil(n*.95)-1)/1e6,samples.get(n-1)/1e6);
    }

    private void key(final String code) {
        ui(new Runnable() { public void run() {
            try { ime.getClass().getMethod("onKey",String.class).invoke(ime,code); }
            catch (Exception e) { throw new AssertionError(e); }
        }});
        waitForIdleSync();
    }

    private void text(final String value,final int cursor) {
        ui(new Runnable() { public void run() {
            editor.setText(value);
            editor.setSelection(cursor);
        }});
        waitForIdleSync();
        SystemClock.sleep(150);
    }

    private void expect(final String text,final int caret) {
        final String[] actual={""};
        for (int i=0;i<45;i++) {
            waitForIdleSync();
            ui(new Runnable() { public void run() {
                actual[0]=editor.getText()+"@"+editor.getSelectionStart()+","+editor.getSelectionEnd();
            }});
            if (actual[0].equals(text+"@"+caret+","+caret)) { checks++; return; }
            SystemClock.sleep(40);
        }
        throw new AssertionError("expected "+text+"@"+caret+" got "+actual[0]);
    }

    private void swipe(final float dx,final boolean line) {
        ui(new Runnable() { public void run() {
            RectF bounds=(RectF)get(((Map<?,?>)get(keyboard,"keys")).get("SPACE"),"rect");
            float dp=keyboard.getResources().getDisplayMetrics().density;
            float left=line ? 13*dp : bounds.centerX();
            float top=line ? 9*dp : bounds.centerY();
            if (line) check((Float)get(keyboard,"composeBottom")>top,"composition has a visible row");
            event(MotionEvent.ACTION_DOWN,left,top);
            event(MotionEvent.ACTION_MOVE,left+dx*dp*.5f,top);
            event(MotionEvent.ACTION_MOVE,left+dx*dp,top);
            event(MotionEvent.ACTION_UP,left+dx*dp,top);
        }});
        waitForIdleSync();
        SystemClock.sleep(150);
    }

    private void verifyFaces(final KeyboardLayout layout) {
        ui(new Runnable() { public void run() {
            float dp=keyboard.getResources().getDisplayMetrics().density;
            int width=Math.round(keyboard.getWidth()/dp);
            int height=keyboard.getResources().getConfiguration().screenHeightDp;
            KeyboardFit fit=new KeyboardFit(layout,width,height,KeyboardLayout.commonRows(prefs));
            Map<?,?> keys=(Map<?,?>)get(keyboard,"keys");
            check(fit.small(layout).isEmpty(),"all targets fit");
            for (String id:layout.cells.keySet()) {
                check(keys.containsKey(id),"missing rendered key "+id);
                RectF key=(RectF)get(keys.get(id),"rect");
                KeyboardLayout.Box b=layout.cells.get(id);
                check(Math.abs(key.width()/dp-fit.faceWidth(b))<=1,"reported width "+id);
                check(Math.abs(key.height()/dp-fit.faceHeight(b))<=1,"reported height "+id);
            }
            RectF shift=(RectF)get(keys.get("SHIFT"),"rect"), split=(RectF)get(keys.get("SEP"),"rect");
            check(shift.right<split.left && shift.width()>split.width(),"two independent targets");
            tap(split);
        }});
        waitForIdleSync();
        check("shu'".equals(get(ime,"input")),"split tap did not type Shift");
    }

    // Observe the replacements seen by an actual EditText, not just its final
    // value. A host mirroring each replacement may discard an earlier write.
    private void remark() {
        final List<String> writes=new ArrayList<>();
        final InputFilter[][] original=new InputFilter[1][];
        final String prefix="备注🧑🏽‍💻";
        text(prefix,prefix.length());
        ui(new Runnable() { public void run() {
            original[0]=editor.getFilters();
            editor.setFilters(new InputFilter[]{new InputFilter() {
                public CharSequence filter(CharSequence s,int start,int end,Spanned old,int a,int b) {
                    if (end>start) writes.add(s.subSequence(start,end).toString());
                    return null;
                }
            }});
        }});
        try {
            key("（"); expect(prefix+"（）",prefix.length()+1);
            check(writes.equals(Collections.singletonList("（）")),"single remark replacement "+writes);
            key("A"); key("）"); expect(prefix+"（A）",prefix.length()+3);
            check(writes.equals(java.util.Arrays.asList("（）","A")),"no duplicate closer "+writes);
            text("备注",2);
            ui(new Runnable() { public void run() {
                editor.setFilters(new InputFilter[]{new InputFilter.LengthFilter(3)});
            }});
            key("【"); expect("备注【",3);
            key("《"); expect("备注【",3);
            text("注（）",3);
            key("（"); expect("注（）",3);
        } finally { ui(new Runnable() { public void run() { editor.setFilters(original[0]); }}); }
    }

    private void insertion() {
        String original=mode();
        String layoutKey=KeyboardLayout.key("qwerty");
        String originalLayout=prefs.getString(layoutKey,null);
        boolean pairs=prefs.getBoolean(TextEditing.PAIRS,true);
        boolean sliding=prefs.getBoolean(TextEditing.SWIPE,true);
        try {
            KeyboardLayout split=new KeyboardLayout("qwerty");
            check(SeparatorKey.place(split,3),"prepare Shift + split");
            prefs.edit().putString(layoutKey,split.encode()).putBoolean(TextEditing.PAIRS,true)
                    .putBoolean(TextEditing.SWIPE,true).commit();
            select("qwerty");
            text("",0);
            key("s"); key("h"); key("u");
            verifyFaces(split);
            key("CLEAR");
            remark();
            text("",0);
            key("（"); expect("（）",1);
            key("X"); expect("（X）",2);
            key("）"); expect("（X）",3);
            text("左右",1);
            key("【"); expect("左【右",2);
            text("右",0);
            key("「"); expect("「」右",1);
            text("左",1);
            key(KeyboardSymbols.literal("《")); expect("左《》",2);
            prefs.edit().putBoolean(TextEditing.PAIRS,false).commit();
            text("",0); key("("); expect("(",1);
            prefs.edit().putBoolean(TextEditing.PAIRS,true).commit();
            text("ABCDEF",4);
            swipe(-24,false); expect("ABCDEF",2);
            swipe(13,false); expect("ABCDEF",3);
            text("文🧑🏽‍💻🇩🇪末",1);
            swipe(23,false); expect("文🧑🏽‍💻🇩🇪末","文🧑🏽‍💻🇩🇪".length());
            swipe(-23,false); expect("文🧑🏽‍💻🇩🇪末",1);
            text("",0);
            for (char c:"nihao".toCharArray()) key(String.valueOf(c));
            SystemClock.sleep(290);
            swipe(-24,false);
            check((Integer)get(ime,"cur")==3 && "nihao".equals(get(ime,"input")),"move in uncommitted spelling");
            swipe(17,true);
            check((Integer)get(ime,"cur")==2 && "nihao".equals(get(ime,"input")),"drag on composition text");
            key("SPACE");
            awaitChineseAssets();
            expect("你好",2);
            text("",0);
            for (char c:"nihao".toCharArray()) key(String.valueOf(c));
            key("【"); expect("你好【】",3);
            select("t9");
            text("",0); key("T6"); key("T4"); key("T4");
            swipe(-13,false);
            check((Integer)get(ime,"cur")==2 && "644".equals(get(ime,"input")),"nine-key local move");
            key("CLEAR");
            if (!builtin) {
                select(LanguageProfile.forCode("ja").get(0).mode);
                text("",0);
                for (char c:"kyo".toCharArray()) key(String.valueOf(c));
                swipe(-13,false);
                check("きょ".equals(get(keyboard,"composing")) && (Integer)get(keyboard,"composeCursor")==1,
                        "move between contracted kana");
                key("a");
                check("きあょ".equals(get(keyboard,"composing")) && (Integer)get(keyboard,"composeCursor")==2,
                        "insert between contracted kana");
                key("CLEAR");
                select(LanguageProfile.forCode("ko").get(0).mode);
                text("",0);
                for (char c:"gksrmf".toCharArray()) key(String.valueOf(c));
                swipe(-13,false);
                check("한글".equals(get(keyboard,"composing")) && (Integer)get(keyboard,"composeCursor")==1,
                        "move between syllables");
                key("CLEAR");
            }
            select("english");
            text("test",4);
            swipe(-13,false); expect("test",3);
            key("RIGHT"); expect("test",4);
            key("LEFT"); expect("test",3);
            key("RIGHT"); expect("test",4);
            key("["); expect("test[]",5);
            text("",0);
            swipe(2,false); expect(" ",1);
            prefs.edit().putBoolean(TextEditing.SWIPE,false).commit();
            text("xy",2); swipe(-13,false); expect("xy ",3);
        } finally {
            prefs.edit().putString(layoutKey,originalLayout).putBoolean(TextEditing.PAIRS,pairs)
                    .putBoolean(TextEditing.SWIPE,sliding).commit();
            if (!original.equals(mode())) select(original);
        }
    }

    // Issue the keys (including Space) *before* waiting, so a cold start
    // must preserve the pending input. Keep the usual warm deadlines.
    private void awaitChineseAssets() {
        if (ShurufaIME.engine()!=null || !"zh".equals(InputChoices.owner(mode()))) return;
        long start=SystemClock.uptimeMillis();
        while (ShurufaIME.engine()==null && SystemClock.uptimeMillis()-start<30000)
            SystemClock.sleep(40);
        coldWaitMs+=SystemClock.uptimeMillis()-start;
        check(ShurufaIME.engine()!=null,"Chinese engine did not load on "+mode());
    }

    private void chooseWord(final String typed,final String word,boolean space) {
        text("",0);
        for (int i=0;i<typed.length();i++) {
            char c=typed.charAt(i);
            key(Character.isDigit(c) ? "T"+c : String.valueOf(c));
        }
        pickWord(typed,word,space);
    }

    private void pickWord(final String typed,final String word,boolean space) {
        final boolean[] picked={false};
        final String[] visible={""};
        awaitChineseAssets();
        long deadline=SystemClock.uptimeMillis()+4000;
        while (!picked[0] && SystemClock.uptimeMillis()<deadline) {
            SystemClock.sleep(40);
            ui(new Runnable() { public void run() {
                // The previous row stays visible during a refresh but cannot be
                // tapped. A following scheme can produce the very same word.
                if (((KeyboardView)keyboard).holding()) return;
                List<?> words=(List<?>)get(keyboard,"candidates");
                int index=words.indexOf(word);
                visible[0]=words.toString();
                if (index>=0) {
                    ((ShurufaIME)ime).onCandidate(index);
                    picked[0]=true;
                }
            }});
        }
        check(picked[0],"missing "+word+" for "+typed+" on "+mode()+" "+visible[0]
                +" engine="+(ShurufaIME.engine()!=null));
        String expected=space ? word+" " : word;
        expect(expected,expected.length());
        text("",0);
    }

    /** Unlike key(), these presses exercise the displayed cells, including
     * the layout-specific side keys, through KeyboardView hit testing. */
    private void pressCells(final String typed) {
        ui(new Runnable() { public void run() {
            for (int i=0;i<typed.length();i++) {
                String id=typed.substring(i,i+1);
                if (mode().equals("stroke")) id="S"+id;
                Object cell=((Map<?,?>)get(keyboard,"keys")).get(id);
                check(cell!=null,mode()+" missing cell "+id);
                RectF bounds=(RectF)get(cell,"rect");
                check(!bounds.isEmpty(),mode()+" invisible cell "+id);
                tap(new RectF(bounds));
            }
        }});
        waitForIdleSync();
    }

    /** Both the strip and the expanded grid are drawn in virtual pane coordinates. */
    private void tapPanel(RectF bounds,float offset) {
        RectF cell=new RectF(bounds);
        cell.offset(0,offset);
        KeyboardSplit.Windows panes=(KeyboardSplit.Windows)get(keyboard,"panes");
        if (panes!=null) {
            boolean right=cell.centerX()>=panes.pane;
            cell.offset(panes.barOrigin(right),panes.barY(right));
        }
        tap(cell);
    }

    private void expandedShape(final String typed) {
        pressCells(typed);
        final String[] picked={null};
        final boolean[] opened={false};
        long deadline=SystemClock.uptimeMillis()+5000;
        while (picked[0]==null && SystemClock.uptimeMillis()<deadline) {
            SystemClock.sleep(40);
            ui(new Runnable() { public void run() {
                KeyboardView keys=(KeyboardView)keyboard;
                List<?> words=(List<?>)get(keys,"candidates");
                if (words.size()<2 || keys.holding()) return;
                if (!opened[0]) {
                    RectF arrow=(RectF)get(keys,"moreRect");
                    if (arrow.isEmpty()) return;
                    tapPanel(arrow,0);
                    check(keys.isMore(),"expand "+mode());
                    opened[0]=true;
                    return;
                }
                List<?> grid=(List<?>)get(keys,"moreCellRects");
                if (grid.size()<2) return;
                check(((List<?>)get(keys,"moreItems")).get(0).equals(words),"expanded order "+mode());
                picked[0]=words.get(1).toString();
                tapPanel((RectF)grid.get(1),(Float)get(keys,"barH"));
                check(!keys.isMore(),"close after pick "+mode());
            }});
        }
        check(picked[0]!=null,"shape grid timeout "+mode());
        expect(picked[0],picked[0].length());
        text("",0);
    }

    /** Run with -e codes yes after InputSetupTest. */
    private void codeKeyboards() {
        String previous=prefs.getString(DoublePinyin.SCHEME,null);
        String primary=InputChoices.primary(prefs);
        try {
            for (String[] test:new String[][]{{"flypy","nihc","你好"},{"ziranma","nihk","你好"},
                    {"mspy","nihk","你好"},{"sogou","nihk","你好"},{"abc","asgo","中国"},
                    {"ziguang","uhgo","中国"},{"pyjj","vygo","中国"}}) {
                prefs.edit().putString(DoublePinyin.SCHEME,test[0]).commit();
                select("double");
                text("",0);
                boolean semi=DoublePinyin.get(DoublePinyin.selected(prefs)).semicolon;
                check(((Map<?,?>)get(keyboard,"keys")).containsKey(";")==semi,"semicolon on "+test[0]);
                pressCells(test[1]);
                pickWord(test[1],test[2],false);
                if ("flypy".equals(test[0])) {
                    pressCells("aago");
                    ui(new Runnable() { public void run() { ((ShurufaIME)ime).onComposeTap(1); }});
                    check("".equals(get(keyboard,"codeOpen")),"tap keeps completed vowel closed");
                    key("DEL");
                    check("a".equals(get(keyboard,"codeOpen")),"reopen double-pinyin vowel");
                    pressCells("i");
                    check("ai'guo".equals(get(keyboard,"composing")),"edit vowel in place");
                    key("CLEAR");
                }
                if (semi) {
                    pressCells("x;");
                    pickWord("x;","行",false);
                }
                select("english");
            }
            select("zhuyin");
            Map<?,?> keys=(Map<?,?>)get(keyboard,"keys");
            for (int i=0;i<Bopomofo.KEYS_TEXT.length();i++) {
                String id=Bopomofo.KEYS_TEXT.substring(i,i+1);
                check(keys.containsKey(id) && (Boolean)get(keys.get(id),"func")==Bopomofo.TONES.contains(id),
                        "bopomofo key style "+id);
            }
            pressCells("ㄋㄧˇㄏㄠˇ");
            pickWord("ㄋㄧˇㄏㄠˇ","你好",false);
            pressCells("ㄟ");
            key("ENTER");
            expect("ㄟ",1);
            text("",0);
            pressCells("ㄋㄧㄏㄠ");
            ui(new Runnable() { public void run() { ((ShurufaIME)ime).onCursorMove(-1); }});
            key("DEL");
            check("ㄋ'ㄏㄠ".equals(get(keyboard,"composing")),"bopomofo backspace at separator");
            pressCells("ㄧ");
            pickWord("ㄋㄧㄏㄠ","你好",false);
            pressCells("ㄓˇㄞˇㄍㄨㄛ");
            ui(new Runnable() { public void run() { ((ShurufaIME)ime).onCursorMove(-1); }});
            key("DEL");
            pressCells("ㄞ");
            check("ㄓ'ㄞ'ㄍㄨㄛ".equals(get(keyboard,"composing")),"replacement preserves previous syllable");
            key("CLEAR");
            select("stroke");
            pressCells("3121534");
            pickWord("3121534","我",false);
            expandedShape("32");
            select("wubi");
            expandedShape("w");
            for (String[] test:new String[][]{{"ja.gojuon","かな","かな"},{"ko.cheonjiin","dlㆍs","안"},
                    {"ko.naratgeul","skahhdhhlr획l","나무위키"},{"ko.danmoeum","rrkdhh","까요"},
                    {"fr.bepo","bépo","bépo"},{"de.neo","üben","üben"},{"ru.phonetic","привет","привет"}}) {
                select("ext."+test[0]);
                text("",0);
                pressCells(test[1]);
                expect(test[2],test[2].length());
                key("CLEAR");
                text("",0);
            }
        } finally {
            prefs.edit().putString(DoublePinyin.SCHEME,previous).commit();
            key("CLEAR");
            select(primary);
        }
    }

    private void dictionaries(Context target) throws Exception {
        check(target.checkSelfPermission("android.permission.INTERNET")
                ==android.content.pm.PackageManager.PERMISSION_DENIED,"offline fixture required");
        InterestStore.Library original=InterestStore.browse(target);
        check(original.chosen.isEmpty(),"clean selections required");
        java.util.Set<String> selected=new java.util.LinkedHashSet<>(java.util.Arrays.asList(
                "en-party","ja-genshin","fr-groupe","ko-coop","de-zocken",
                "es-lollat","pt-papo","ru-game","naruto-memes"));
        java.util.Set<String> fetch=new java.util.LinkedHashSet<>(selected);
        fetch.removeAll(original.catalog.installed.keySet());
        InterestStore.Library active=InterestStore.change(target,original,selected,fetch,null,null);
        try {
            text("",0);
            for (char c:"ttyl".toCharArray()) key(String.valueOf(c));
            key("SPACE");
            expect("ttyl ",5);
            chooseWord("lfg","LFG",true);
            select(LanguageProfile.forCode("ja").get(0).mode);
            chooseWord("genshin","原神",false);
            select(LanguageProfile.forCode("fr").get(0).mode);
            chooseWord("equipe","équipe",true);
            select(LanguageProfile.forCode("es").get(0).mode);
            chooseWord("campeon","campeón",true);
            select(LanguageProfile.forCode("pt").get(0).mode);
            chooseWord("ola","olá",true);
            select(LanguageProfile.forCode("de").get(0).mode);
            chooseWord("mitspieler","Mitspieler",true);
            select(LanguageProfile.forCode("ko").get(0).mode);
            chooseWord(ScriptInput.fold("ko","겜친"),"겜친",true);
            select(LanguageProfile.forCode("ru").get(0).mode);
            chooseWord("играем","играем",true);
            select("qwerty");
            chooseWord("motoucun","摸头村",false);
            chooseWord("xswl","笑死我了",false);
            select("t9");
            chooseWord("66868286","摸头村",false);
        } finally {
            InterestStore.change(target,active,original.chosen,Collections.<String>emptySet(),null,null);
            select("english");
        }
        check(PredictionUpdates.chosenInterests(target).isEmpty(),"restore original selection");
    }

    // Run with -e edge yes under gesture and three-button navigation. Leave
    // space outside the IME content and check the pixels on the composed display.
    private void navigationEdge() {
        final View input=(View)get(get(ime,"fullHand"),"window");
        final View frame=(View)input.getParent();
        final int padding=frame.getPaddingBottom();
        final int theme=prefs.getInt("theme_mode",0);
        final boolean explicit=prefs.contains("theme_mode");
        final Rect strip=new Rect();
        final View page=editor.getRootView();
        final ColorDrawable marker=new ColorDrawable(Color.MAGENTA);
        final int[] expected=new int[1];
        try {
            // In dark mode the settings page and the keyboard share a color.
            ui(new Runnable() { public void run() {
                marker.setBounds(0,0,page.getWidth(),page.getResources().getDisplayMetrics().heightPixels);
                page.getOverlay().add(marker);
            }});
            for (final int gap:new int[]{1,3}) {
                ui(new Runnable() { public void run() {
                    prefs.edit().putInt("theme_mode",gap==1 ? 1 : 2).apply();
                    frame.setPadding(frame.getPaddingLeft(),frame.getPaddingTop(),frame.getPaddingRight(),padding+gap);
                }});
                waitForIdleSync();
                SystemClock.sleep(180);
                ui(new Runnable() { public void run() {
                    View dock=(View)keyboard.getParent();
                    int[] xy=new int[2];
                    dock.getLocationOnScreen(xy);
                    int bottom=xy[1]+dock.getHeight();
                    strip.set(xy[0],bottom,xy[0]+dock.getWidth(),bottom+gap);
                    frame.getLocationOnScreen(xy);
                    check(xy[1]+frame.getHeight()>=strip.bottom,"no gap below dock");
                    expected[0]=((ColorDrawable)dock.getBackground()).getColor();
                    android.view.Window w=ime.getWindow().getWindow();
                    check(w.getNavigationBarColor()==expected[0],"navigation theme mismatch");
                    if (android.os.Build.VERSION.SDK_INT>=28)
                        check(w.getNavigationBarDividerColor()==0,"navigation divider visible");
                }});
                Bitmap screen=getUiAutomation().takeScreenshot();
                check(screen!=null,"capture IME edge");
                try {
                    check(strip.bottom<=screen.getHeight(),"missing test strip");
                    for (int y=strip.top;y<strip.bottom;y++)
                        for (int x=strip.left;x<strip.right;x++) {
                            int color=screen.getPixel(x,y);
                            if (color!=expected[0]) throw new AssertionError(String.format(
                                    "IME edge at %d,%d: %08x expected %08x",x,y,color,expected[0]));
                        }
                } finally { screen.recycle(); }
            }
        } finally {
            runOnMainSync(new Runnable() { public void run() {
                page.getOverlay().remove(marker);
                frame.setPadding(frame.getPaddingLeft(),frame.getPaddingTop(),frame.getPaddingRight(),padding);
                SharedPreferences.Editor edit=prefs.edit();
                if (explicit) edit.putInt("theme_mode",theme); else edit.remove("theme_mode");
                edit.commit();
            }});
        }
    }

    @Override public void onStart() {
        Bundle out=new Bundle();
        int status=0;
        String original=null,previous=null;
        try {
            Context target=getTargetContext();
            check(disposable && "com.shurufa.ime.prediction".equals(target.getPackageName()),"preview only");
            prefs=target.getSharedPreferences("settings",Context.MODE_PRIVATE);
            original=prefs.getString(InputChoices.TAP,null);
            previous=prefs.getString(InputChoices.LAST_TAP,null);
            check(prefs.getBoolean("onboarded",false),"run InputSetupTest first");
            LanguagePacks.prepare(target);
            String[] ids=InputChoices.modes(prefs);
            int expected=builtin ? KeyboardLayout.MODES.length : KeyboardLayout.modes().length;
            check(ids.length==expected && "english".equals(ids[0]),
                    "expected every keyboard starting with English, got "+ids.length);
            check(ids[0].equals(InputChoices.primary(prefs)),"startup layout changed: "+InputChoices.primary(prefs));
            editor(target);
            if (codes) {
                codeKeyboards();
                out.putString("result","code keyboards ok");
                status=-1;
            } else if (dictionaries) {
                dictionaries(target);
                out.putString("result","dictionaries ok");
                status=-1;
            } else if (edge) {
                navigationEdge();
                out.putString("result","navigation edge ok");
                status=-1;
            } else if (editing) {
                insertion();
                out.putString("result","editing ok");
                status=-1;
            } else {
                check(InputChoices.automatic(prefs) && InputChoices.quick(prefs).size()==9,"one per language");
                List<String> defaults=InputChoices.quick(prefs);
                for (int i=0;i<defaults.size();i++) {
                    String to=defaults.get((i+1)%defaults.size());
                    cycle(defaults.get(i),to,true);
                    ready(to);
                }
                List<String> custom=java.util.Arrays.asList("english","t9",LanguageProfile.forCode("ja").get(0).mode,"qwerty");
                check(InputChoices.setQuick(prefs,custom),"short list");
                for (int i=0;i<custom.size();i++) {
                    String to=custom.get((i+1)%custom.size());
                    cycle(custom.get(i),to,true);
                    ready(to);
                }
                dispatch.clear(); resolve.clear();
                check(InputChoices.setQuick(prefs,java.util.Arrays.asList(ids)),"explicitly include all");
                for (int i=0;i<ids.length;i++) {
                    String to=ids[(i+1)%ids.length];
                    cycle(ids[i],to,true);
                    ready(to);
                }
                out.putInt("aligned",aligned);
                out.putString("physical",metric(dispatch));
                out.putString("resolve",metric(resolve));
                dispatch.clear();
                for (int turn=0;turn<4;turn++)
                    for (int i=0;i<ids.length;i++) cycle(ids[i],ids[(i+1)%ids.length],false);
                SystemClock.sleep(650);
                ready(ids[0]);
                ui(new Runnable() { public void run() {
                    check(editor.getText().length()==0,"unexpected commit");
                    check("english".equals(InputChoices.primary(prefs)),"temporary switching affected the primary");
                }});
                out.putString("overlap",metric(dispatch));
                presetCycles(ids,out);
                String ja=LanguageProfile.forCode("ja").get(0).mode;
                String ko=LanguageProfile.forCode("ko").get(0).mode;
                try {
                    select(ja); select(ko);
                    resolve.clear();
                    for (int i=0;i<12;i++) select(i%2==0 ? ja : ko);
                    out.putString("repeat",metric(resolve));
                } finally { select(ids[0]); }
                check(InputChoices.setQuick(prefs,Collections.singletonList(ids[0])),"single shortcut");
                menu(ids[ids.length-1],ids[0]);
                swipeMenu(ids);
                heldSwitches(ids);
                check(InputChoices.setQuick(prefs,Collections.<String>emptyList()),"menu only");
                ui(new Runnable() { public void run() { tap(languageKey()); } });
                waitForIdleSync();
                SystemClock.sleep(120);
                ui(new Runnable() { public void run() {
                    check(((List<?>)get(keyboard,"languageItems")).contains(ids[0]),"tap for menu");
                    tap((RectF)((List<?>)get(keyboard,"modeRects")).get(0));
                } });
                ready(ids[0]);
                InputChoices.setQuick(prefs,null);
                // finish() kills the instrumentation process without a normal
                // activity stop. Let Android finish writing the last menu tap
                // before the next run checks the persisted startup keyboard.
                check(prefs.edit().commit(),"flush pending menu writes");
                check(ids[0].equals(InputChoices.primary(prefs)),"menu selection reverted");
                Runtime vm=Runtime.getRuntime();
                out.putString("heapMB",((vm.totalMemory()-vm.freeMemory())>>20)+"/"+(vm.maxMemory()>>20));
                out.putString("result","ok");
                status=-1;
            }
        } catch (Throwable problem) {
            java.io.StringWriter trace=new java.io.StringWriter();
            problem.printStackTrace(new java.io.PrintWriter(trace));
            out.putString("failure",trace.toString());
        } finally {
            if (disposable && prefs!=null) {
                prefs.edit().putString(InputChoices.TAP,original).putString(InputChoices.LAST_TAP,previous).commit();
            }
        }
        out.putInt("checks",checks);
        if (coldWaitMs!=0) out.putLong("coldWaitMs",coldWaitMs);
        finish(status,out);
    }
}
