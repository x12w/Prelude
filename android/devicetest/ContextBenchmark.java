package com.shurufa.ime;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.RectF;
import android.inputmethodservice.InputMethodService;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Optional end-to-end check for an isolated preview emulator. The fixture
 * activity belongs to the benchmark package, outside the IME's process.
 * Never inspect or edit any other app or log text from the editor.
 */
public final class ContextBenchmark extends Instrumentation {
    private static final String HOST="com.shurufa.preview.bench";
    private static final String EARLY=ContextFixture.EARLY;
    private static final String FLIGHT=ContextFixture.FLIGHT;
    private static final String DOCUMENT=ContextFixture.DOCUMENT;
    private static final String CALL=ContextFixture.CALL;
    private static final int PHONE=CALL.length()*2+1;
    private static final int WARNING=PHONE+1+EARLY.length();
    private static final int AIR=WARNING+1+FLIGHT.length();
    private String step="launch";
    private boolean matched;
    private Throwable error;
    private boolean enabled, measure, composition, keyTiming;
    private int interval=60;
    private long tappedAt, movedAfter;
    private String timing;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        enabled=args!=null && "true".equals(args.getString("fixture"));
        measure=enabled && "true".equals(args.getString("timing"));
        keyTiming=enabled && "true".equals(args.getString("keyTiming"));
        composition=enabled && "true".equals(args.getString("composition"));
        start();
    }

    private void fixture(String action) {
        getTargetContext().startActivity(new Intent(action)
                .setClassName(HOST,ContextFixture.class.getName())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private static Object read(Class<?> type,Object o,String name) throws Exception {
        Field field=type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(o);
    }

    private interface Action {
        boolean run(InputMethodService ime, InputConnection editor, View view) throws Exception;
    }

    private void await(String label,Action test) throws Throwable {
        step=label;
        long deadline=SystemClock.elapsedRealtime()+(keyTiming ? 45000 : 12000);
        do {
            matched=false;
            runOnMainSync(()->{
                try {
                    InputMethodService ime=(InputMethodService)read(Class.forName("com.shurufa.ime.ShurufaIME"),null,"live");
                    if (ime==null || !ime.isInputViewShown()) return;
                    EditorInfo info=ime.getCurrentInputEditorInfo();
                    if (info==null || !HOST.equals(info.packageName)) return;
                    InputConnection ic=ime.getCurrentInputConnection();
                    View view=(View)read(Class.forName("com.shurufa.ime.ShurufaIME"),ime,"view");
                    if (ic!=null && view!=null && view.isShown()) matched=test.run(ime,ic,view);
                } catch (Throwable t) { error=t; }
            });
            if (error!=null) throw error;
            if (matched) return;
            SystemClock.sleep(interval);
        } while (SystemClock.elapsedRealtime()<deadline);
        throw new AssertionError(label);
    }

    private static boolean ends(InputConnection ic,String text) {
        CharSequence read=ic.getTextBeforeCursor(text.length(),0);
        return read!=null && text.contentEquals(read);
    }

    private static List<?> labels(View view) throws Exception {
        return (List<?>)read(Class.forName("com.shurufa.ime.KeyboardView"),view,"candidates");
    }

    private static boolean visible(View view,int where,String text) throws Exception {
        List<?> current=labels(view);
        List<?> painted=(List<?>)read(Class.forName("com.shurufa.ime.KeyboardView"),view,"paintedLabels");
        List<?> rects=(List<?>)read(Class.forName("com.shurufa.ime.KeyboardView"),view,"candRects");
        if (where<0 || current.size()<=where || !text.equals(current.get(where)) || painted==null
                || painted.size()<=where || !text.equals(painted.get(where)) || rects.size()<=where) return false;
        RectF cell=(RectF)rects.get(where);
        float edge=(Float)read(Class.forName("com.shurufa.ime.KeyboardView"),view,"candListRight");
        return !cell.isEmpty() && cell.left>=0 && cell.right<=Math.min(edge,view.getWidth());
    }

    // Narrow displays can clip even a top-five result. Drag inside the
    // candidate strip and wait for a fresh hit map before tapping the word.
    private static void scrollCandidates(View view) throws Exception {
        Class<?> board=Class.forName("com.shurufa.ime.KeyboardView");
        float edge=(Float)read(board,view,"candListRight");
        for (Object entry:(List<?>)read(board,view,"candRects")) {
            RectF cell=(RectF)entry;
            if (cell.isEmpty() || cell.centerX()<0 || cell.centerX()>=edge) continue;
            long down=SystemClock.uptimeMillis();
            for (int action:new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP}) {
                float x=action==MotionEvent.ACTION_DOWN ? edge*.75f : edge*.35f;
                MotionEvent e=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,cell.centerY(),0);
                try { view.dispatchTouchEvent(e); } finally { e.recycle(); }
            }
            return;
        }
    }

    private static void tap(View view,int index) throws Exception {
        RectF rect=(RectF)((List<?>)read(Class.forName("com.shurufa.ime.KeyboardView"),view,"candRects")).get(index);
        tap(view,rect);
    }

    private static void tap(View view,RectF rect) {
        float x=rect.centerX(), y=rect.centerY();
        long down=SystemClock.uptimeMillis();
        for (int action:new int[]{MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP}) {
            MotionEvent e=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0);
            try { view.dispatchTouchEvent(e); } finally { e.recycle(); }
        }
    }

    // Includes cross-process selection, IME refresh, drawing and the polling
    // interval. No network, app text or real user events are involved.
    private void timePaints() throws Throwable {
        long[] samples=new long[40], start=new long[1];
        interval=4;
        for (int i=-6;i<samples.length;i++) {
            boolean train=(i&1)==0;
            int position=train ? DOCUMENT.length() : AIR;
            String first=train ? "火车站" : "机场";
            await("time selection",(ime,ic,v)->{
                start[0]=System.nanoTime();
                return ic.setSelection(position,position);
            });
            await("time candidate",(ime,ic,v)->visible(v,0,first));
            if (i>=0) samples[i]=System.nanoTime()-start[0];
        }
        interval=60;
        Arrays.sort(samples);
        timing=String.format(Locale.ROOT,"%.3f %.3f",samples[19]/1e6,samples[37]/1e6);
        // A burst of cursor moves ends on the other line. Wait past the
        // longer debounce and verify that no superseded result replaces it.
        for (int i=0;i<9;i++) {
            int position=(i&1)==0 ? DOCUMENT.length() : AIR;
            await("rapid move",(ime,ic,v)->ic.setSelection(position,position));
            SystemClock.sleep(8);
        }
        await("settled train",(ime,ic,v)->ends(ic,ContextFixture.TRAIN) && visible(v,0,"火车站"));
        SystemClock.sleep(240);
        await("no stale flight",(ime,ic,v)->{
            if (!visible(v,0,"火车站")) throw new AssertionError(step);
            return ic.setSelection(AIR,AIR);
        });
        await("return to flight",(ime,ic,v)->ends(ic,FLIGHT) && visible(v,0,"机场"));
    }

    private boolean inFirstThree(View view,String text) throws Exception {
        int index=labels(view).indexOf(text);
        return index>=0 && index<3 && visible(view,index,text);
    }

    private void key(String code) throws Throwable {
        await("send "+code,(ime,ic,v)->{
            ime.getClass().getMethod("onKey",String.class).invoke(ime,code);
            return true;
        });
    }

    private static float[] prior(InputMethodService ime) throws Exception {
        return (float[])ime.getClass().getMethod("keyPrior").invoke(ime);
    }

    // Wait for the separately computed key model *and* its matching visible
    // suggestions. The dictionary fallback alone cannot satisfy this check.
    private static boolean projected(InputMethodService ime,String prefix) throws Exception {
        Object state=read(ime.getClass(),ime,"keyState");
        Method get=state.getClass().getDeclaredMethod("current",int.class,String.class);
        get.setAccessible(true);
        float[] keys=(float[])get.invoke(state,1,prefix);
        if (keys==null) return false;
        float[] mixed=prior(ime);
        if (mixed==null || mixed.length!=26 || Arrays.equals(keys,mixed)) return false;
        float target=mixed["dianhua".charAt(prefix.length())-'a'];
        int rank=1;
        double mass=0;
        for (float value:mixed) {
            if (value>target) rank++;
            if (!(value>=0)) throw new AssertionError("key probability");
            mass+=value;
        }
        if (Math.abs(mass-1)>.0001) throw new AssertionError("key normalization");
        return prefix.isEmpty() ? rank<=3 : prefix.length()<6 || rank==1;
    }

    private void dialogueKeys(String code) throws Throwable {
        dialogueKeys("dialogue","",code);
    }

    private void dialogueField(String mode,String initial) throws Throwable {
        fixture(mode);
        await("dialogue field "+mode,(ime,ic,v)->{
            if (!mode.equals(ime.getCurrentInputEditorInfo().privateImeOptions)) return false;
            CharSequence before=ic.getTextBeforeCursor(32,0);
            return before!=null && initial.contentEquals(before);
        });
    }

    private static String action(char c) {
        return c=='\'' ? "SEP" : Character.isDigit(c) ? "T"+c : String.valueOf(c);
    }

    private void dialogueKeys(String mode,String initial,String code) throws Throwable {
        dialogueField(mode,initial);
        for (int i=0;i<code.length();i++) key(action(code.charAt(i)));
        await("visible spelling "+code,(ime,ic,v)->code.equals(read(ime.getClass(),ime,"candsFor")));
    }

    private static void scrollMore(View view,float x,float top,float bottom) {
        long down=SystemClock.uptimeMillis();
        for (int action:new int[]{MotionEvent.ACTION_DOWN,MotionEvent.ACTION_MOVE,MotionEvent.ACTION_UP}) {
            float y=top+(bottom-top)*(action==MotionEvent.ACTION_DOWN ? .75f : .30f);
            MotionEvent e=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0);
            try { view.dispatchTouchEvent(e); } finally { e.recycle(); }
        }
    }

    private void chooseWord(String word) throws Throwable {
        await("choose "+word,(ime,ic,v)->{
            int i=labels(v).indexOf(word);
            if (i<0) return false;
            if (!visible(v,i,word)) {
                scrollCandidates(v);
                return false;
            }
            tap(v,i);
            return true;
        });
    }

    private void pending(String text,String code) throws Throwable {
        await("pending "+text+" "+code,(ime,ic,v)->text.equals(read(ime.getClass(),ime,"pendingLocal"))
                && code.equals(read(ime.getClass(),ime,"input")) && code.equals(read(ime.getClass(),ime,"candsFor")));
    }

    private void committed(String text) throws Throwable {
        await("complete "+text,(ime,ic,v)->{
            CharSequence before=ic.getTextBeforeCursor(text.length()+1,0);
            return before!=null && text.contentEquals(before) && "".equals(read(ime.getClass(),ime,"input"));
        });
    }

    private static void saveLayouts(SharedPreferences p,Set<String> layouts) throws Exception {
        Class<?> choices=Class.forName("com.shurufa.ime.InputChoices");
        Method save=choices.getDeclaredMethod(
                "save",SharedPreferences.class,String.class,Set.class,
                boolean.class,boolean.class,boolean.class);
        save.setAccessible(true);
        if (!Boolean.TRUE.equals(save.invoke(null,p,"zh",layouts,true,true,true)))
            throw new AssertionError("save layouts");
    }

    private void switchComposition(boolean nine) throws Throwable {
        String target=nine ? "t9" : "qwerty";
        Set<String> layouts=new LinkedHashSet<>();
        layouts.add("qwerty");
        if (nine) layouts.add("t9");
        SharedPreferences settings=getTargetContext().getSharedPreferences("settings",0);
        saveLayouts(settings,layouts);
        await("switch "+target,(ime,ic,v)->{
            ime.getClass().getMethod("onTool",String.class).invoke(ime,"mode:"+target);
            return target.equals(read(ime.getClass(),ime,"mode"));
        });
        // finish() can terminate the test process before queued apply()
        // calls have reached disk. Flush the original single-layout setup.
        if (!nine && (!target.equals(settings.getString("input_modes_v1","")) || !settings.edit().commit()))
            throw new AssertionError("restore keyboard");
    }

    // Only tap the painted hit maps. A successful query alone does not
    // verify the matching cut, undo or the remaining text in the editor.
    private void checkComposition(boolean nine) throws Throwable {
        String code=nine ? "589494226942666" : "juyixibaoxianmo";
        String tail=nine ? "226942666" : "baoxianmo";
        dialogueKeys(code);
        chooseWord("聚乙烯");
        pending("聚乙烯",tail);
        key("DEL");
        pending("",code);
        chooseWord("聚乙烯");
        pending("聚乙烯",tail);
        chooseWord("保鲜膜");
        committed("聚乙烯保鲜膜");

        String suffix=nine ? "2664648426326" : "anmingtiandao";
        dialogueKeys((nine ? "94'" : "xi'")+suffix);
        Class<?> board=Class.forName("com.shurufa.ime.KeyboardView");
        await("open readings",(ime,ic,v)->{
            RectF box=(RectF)read(board,v,"moreRect");
            if (box.isEmpty()) return false;
            tap(v,box);
            return true;
        });
        await("select xi",(ime,ic,v)->{
            List<?> tabs=(List<?>)read(board,v,"moreTabRects");
            int i=((List<?>)read(board,v,"moreLabels")).indexOf("xi");
            if (i<0 || i>=tabs.size()) return false;
            RectF tab=(RectF)tabs.get(i);
            float bottom=((RectF)read(board,v,"moreDel")).top;
            if (tab.bottom>bottom) {
                scrollMore(v,tab.centerX(),(float)read(board,v,"barH"),bottom);
                return false;
            }
            tap(v,tab);
            return true;
        });
        await("tap the opening character",(ime,ic,v)->{
            int group=(int)read(board,v,"moreSel");
            step="waiting for xi tab";
            if (!"xi".equals(((List<?>)read(board,v,"moreLabels")).get(group))) return false;
            List<?> items=(List<?>)((List<?>)read(board,v,"moreItems")).get(group);
            int i=items.indexOf("汐");
            List<?> hits=(List<?>)read(board,v,"moreCellRects");
            step="waiting for xi hit map";
            if (i<0 || i>=hits.size() || items!=read(board,v,"laidOutMore")) return false;
            RectF cell=new RectF((RectF)hits.get(i));
            float top=(float)read(board,v,"barH");
            cell.offset(0,top-(float)read(board,v,"panelScroll"));
            step="scroll xi and tap opening";
            if (cell.bottom>v.getHeight()) {
                scrollMore(v,v.getWidth()*.7f,top,v.getHeight());
                return false;
            }
            if (cell.centerY()<=top) return false;
            tap(v,cell);
            return true;
        });
        pending("汐",suffix);
        chooseWord("安");
        pending("汐安",suffix.substring(2));
        chooseWord("明天到");
        committed("汐安明天到");
    }

    private int commonPosition, recentPosition;

    private void checkDialogue() throws Throwable {
        dialogueKeys("wzaidtshang");
        await("mixed phrase",(ime,ic,v)->visible(v,0,"我在地铁上"));
        key("SPACE");
        await("mixed phrase committed",(ime,ic,v)->ends(ic,"我在地铁上"));

        dialogueKeys("hbl");
        await("rank a recent expression",(ime,ic,v)->{
            int i=labels(v).indexOf("夯爆了"), j=labels(v).indexOf("回不来");
            if (i<0 || i>=5 || j<0 || j>=5) return false;
            // Replaying the tap in the same fixture can teach the IME this
            // choice. A fresh keyboard must still lead with the usual reply.
            if (j!=0) {
                if (i!=0 || !visible(v,i,"夯爆了")) return false;
                java.lang.reflect.Method current=ime.getClass().getDeclaredMethod("engine");
                current.setAccessible(true);
                Object engine=current.invoke(null);
                Object user=read(engine.getClass(),engine,"user");
                if (!Boolean.TRUE.equals(user.getClass().getMethod("knows",String.class)
                        .invoke(user,"夯爆了"))) return false;
            } else if (!visible(v,0,"回不来")) return false;
            commonPosition=j+1;
            recentPosition=i+1;
            return true;
        });
        await("tap a recent expression",(ime,ic,v)->{
            int i=recentPosition-1;
            if (labels(v).indexOf("夯爆了")!=i) return false;
            if (!visible(v,i,"夯爆了")) {
                scrollCandidates(v);
                return false;
            }
            tap(v,i);
            return true;
        });
        await("expression committed",(ime,ic,v)->ends(ic,"夯爆了"));

        dialogueKeys("wait",ContextFixture.WAIT,"dwyh");
        await("reply with prefix",(ime,ic,v)->visible(v,0,"等我一会"));
        key("SPACE");
        await("reply committed",(ime,ic,v)->ends(ic,ContextFixture.WAIT+"等我一会"));

        dialogueKeys("pickup",ContextFixture.PICKUP,"jn");
        await("two-key tail",(ime,ic,v)->visible(v,0,"接你"));
        key("SPACE");
        await("prefix committed once",(ime,ic,v)->{
            CharSequence before=ic.getTextBeforeCursor(32,0);
            return before!=null && (ContextFixture.PICKUP+"接你").contentEquals(before);
        });

        dialogueKeys("weather",ContextFixture.WEATHER,"xyl");
        await("three-key continuation",(ime,ic,v)->visible(v,0,"下雨了"));
        key("SPACE");
        await("weather committed",(ime,ic,v)->ends(ic,ContextFixture.WEATHER+"下雨了"));

        dialogueKeys("wozaiditie");
        await("direct phrase with separate extension",(ime,ic,v)->
                visible(v,0,"我在地铁") && labels(v).contains("我在地铁上"));
        key("SPACE");
        await("space omits the predicted suffix",(ime,ic,v)->ends(ic,"我在地铁"));
    }

    private void checkProtectedEditors() throws Throwable {
        // Do not inspect the text here. Even the benchmark's own ends()
        // would count as an unexpected read in the fixture process.
        for (String mode:new String[]{"protected","noLearning"}) {
            fixture(mode);
            await("enter "+mode,(ime,ic,v)->mode.equals(ime.getCurrentInputEditorInfo().privateImeOptions)
                    && labels(v).isEmpty() && ic.setSelection(CALL.length()-1,CALL.length()-1));
            SystemClock.sleep(250);
            await("move in "+mode,(ime,ic,v)->mode.equals(ime.getCurrentInputEditorInfo().privateImeOptions)
                    && labels(v).isEmpty() && ic.setSelection(CALL.length(),CALL.length()));
            SystemClock.sleep(250);
            await("stay empty "+mode,(ime,ic,v)->mode.equals(ime.getCurrentInputEditorInfo().privateImeOptions)
                    && labels(v).isEmpty() && prior(ime)==null);
        }
        fixture("return");
        await("return to normal editor",(ime,ic,v)->{
            String mode=ime.getCurrentInputEditorInfo().privateImeOptions;
            if ("unexpectedRead".equals(mode)) throw new AssertionError(step);
            return "return".equals(mode) && visible(v,0,"机场");
        });
    }

    private void configure() throws Exception {
        step="configure test IME";
        SharedPreferences settings=getTargetContext().getSharedPreferences("settings",0);
        // A missing list denotes a legacy installation with every layout.
        // Initialize the dedicated fixture through the normal fresh-start
        // path before selecting QWERTY so the second run sees one layout.
        Class<?> choices=Class.forName("com.shurufa.ime.InputChoices");
        if (!settings.contains("input_modes_v1")) {
            Method init=choices.getDeclaredMethod("bootstrap",SharedPreferences.class);
            init.setAccessible(true);
            init.invoke(null,settings);
        }
        String layouts=settings.getString("input_modes_v1","");
        if (layouts.isEmpty()) saveLayouts(settings,Collections.singleton("qwerty"));
        else if (!"qwerty".equals(layouts)) throw new AssertionError("use a clean emulator");
    }

    private void check() throws Throwable {
        configure();
        fixture("open");
        await("open document",(ime,ic,v)->ends(ic,ContextFixture.TRAIN));
        await("train first",(ime,ic,v)->visible(v,0,"火车站"));
        await("select text",(ime,ic,v)->ic.setSelection(AIR-3,AIR));
        await("hide while selected",(ime,ic,v)->{
            CharSequence text=ic.getSelectedText(0);
            return text!=null && text.length()==3 && labels(v).isEmpty();
        });
        await("move to same suffix",(ime,ic,v)->ic.setSelection(AIR,AIR));
        await("flight first",(ime,ic,v)->ends(ic,FLIGHT) && visible(v,0,"机场"));
        fixture("reopen");
        SystemClock.sleep(350);
        await("restored flight",(ime,ic,v)->ends(ic,FLIGHT) && visible(v,0,"机场"));
        if (measure) timePaints();
        await("touch first",(ime,ic,v)->{
            if (!visible(v,0,"机场")) return false;
            tappedAt=SystemClock.elapsedRealtime();
            tap(v,0);
            return true;
        });
        await("commit exactly once",(ime,ic,v)->ends(ic,FLIGHT+"机场"));
        await("move to early prefix",(ime,ic,v)->{
            movedAfter=SystemClock.elapsedRealtime()-tappedAt;
            return ic.setSelection(WARNING,WARNING);
        });
        await("early word",(ime,ic,v)->ends(ic,EARLY) && labels(v).contains("安全"));
        await("type first letter",(ime,ic,v)->{ ime.getClass().getMethod("onKey",String.class).invoke(ime,"a"); return true; });
        await("touch third",(ime,ic,v)->{
            if (!visible(v,2,"安全")) return false;
            tap(v,2);
            return true;
        });
        await("tap-only completion",(ime,ic,v)->ends(ic,EARLY+"安全"));
        // The same prediction must survive a partial spelling. Check that
        // the IME has accepted the new prefix before reading the painted row.
        await("move to call",(ime,ic,v)->ic.setSelection(PHONE,PHONE));
        await("call prediction",(ime,ic,v)->ends(ic,CALL) && inFirstThree(v,"电话"));
        await("call first key",(ime,ic,v)->projected(ime,""));
        for (int i=1;i<"dianhua".length();i++) {
            String prefix="dianhua".substring(0,i);
            key(prefix.substring(i-1));
            await("call prefix "+i,(ime,ic,v)->prefix.equals(read(Class.forName("com.shurufa.ime.ShurufaIME"),ime,"candsFor"))
                    && inFirstThree(v,"电话"));
            await("call next key "+i,(ime,ic,v)->projected(ime,prefix));
        }
        await("touch matching word",(ime,ic,v)->{
            if (!inFirstThree(v,"电话")) return false;
            tap(v,labels(v).indexOf("电话"));
            return true;
        });
        await("call committed once",(ime,ic,v)->ends(ic,CALL+"电话"));

        await("move for automatic choice",(ime,ic,v)->ic.setSelection(CALL.length(),CALL.length()));
        await("call before space",(ime,ic,v)->ends(ic,CALL) && inFirstThree(v,"电话"));
        key("d");
        await("manual choice beside automatic",(ime,ic,v)->"d".equals(read(Class.forName("com.shurufa.ime.ShurufaIME"),ime,"candsFor"))
                && visible(v,0,"的") && visible(v,2,"电话"));
        key("SPACE");
        await("space keeps the direct choice",(ime,ic,v)->ends(ic,CALL+"的"));
    }

    // Time the real IME queue and first painted candidate strip. Dispatch
    // synthetic keys only to this APK's editor. No text is committed or logged.
    private void timeKeys(Bundle result) throws Throwable {
        configure();
        fixture("open");
        await("ready for typing",(ime,ic,v)->ends(ic,ContextFixture.TRAIN) && visible(v,0,"火车站"));
        Method engine=Class.forName("com.shurufa.ime.ShurufaIME").getDeclaredMethod("engine");
        engine.setAccessible(true);
        result.putString("decoder",DeviceBenchmark.decoderName((Engine)engine.invoke(null)));
        timeBoard(result,false);
        try {
            switchComposition(true);
            timeBoard(result,true);
        } finally {
            String previous=step;
            switchComposition(false);
            step=previous;
        }
    }

    private void timeBoard(Bundle result,boolean nine) throws Throwable {
        String[] spellings={"nihao","shurufa","ybdy","beijing","zhongguo","yibudiaoyong"};
        String board=nine ? "t9" : "qwerty";
        Class<?> keyboard=Class.forName("com.shurufa.ime.KeyboardView");
        Method onKey=Class.forName("com.shurufa.ime.ShurufaIME").getMethod("onKey",String.class);
        int count=0;
        for (String s:spellings) count+=s.length();
        long[] samples=new long[count*3], stamp=new long[2];
        count=0;
        for (int round=-1;round<3;round++) {
            for (int i=0;i<spellings.length;i++) {
                // Changing the field discards composition. Keep the previous
                // query's labels out of the measurement, even for equal text.
                if ((i&1)==0) dialogueField("dialogue","");
                else dialogueField("wait",ContextFixture.WAIT);
                await("empty composition",(ime,ic,v)->board.equals(read(ime.getClass(),ime,"mode"))
                        && "".equals(read(ime.getClass(),ime,"input"))
                        && "".equals(read(ime.getClass(),ime,"candsFor")));
                String code=nine ? Engine.toT9(spellings[i]) : spellings[i];
                interval=4;
                for (int j=0;j<code.length();j++) {
                    String prefix=code.substring(0,j+1);
                    String key=action(code.charAt(j));
                    await("dispatch key",(ime,ic,v)->{
                        stamp[0]=System.nanoTime();
                        onKey.invoke(ime,key);
                        return true;
                    });
                    await("paint "+board+" #"+i+" key "+j,(ime,ic,v)->{
                        if (!prefix.equals(read(ime.getClass(),ime,"candsFor"))) return false;
                        List<?> row=labels(v);
                        if (row.isEmpty() || row!=read(keyboard,v,"paintedLabels")
                                || (Boolean)read(keyboard,v,"holdingCands")
                                || !visible(v,0,(String)row.get(0))) return false;
                        stamp[1]=System.nanoTime();
                        return true;
                    });
                    if (round>=0) samples[count++]=stamp[1]-stamp[0];
                }
                interval=60;
            }
        }
        // Switch layouts only after dropping the last draft. A real layout
        // switch may commit a pending choice to the previous editor.
        dialogueField("weather",ContextFixture.WEATHER);
        await("leave no draft",(ime,ic,v)->"".equals(read(ime.getClass(),ime,"input")));
        Arrays.sort(samples);
        result.putInt("paint-keys-"+board,count);
        result.putString("p50-p95-key-paint-"+board+"-ms",String.format(Locale.ROOT,"%.3f %.3f",
                samples[(count-1)/2]/1e6,samples[(count*95-1)/100]/1e6));
    }

    private void runChecks(Bundle result) throws Throwable {
        check();
        checkProtectedEditors();
        if (Arrays.asList(getTargetContext().getAssets().list("")).contains("dialogue-zh.bin")) {
            checkDialogue();
            result.putString("dialogue-editor","ok");
            result.putString("dialogue-common-recent",commonPosition+" "+recentPosition);
        }
        if (composition) {
            checkComposition(false);
            result.putString("composition-editor","ok");
            try {
                switchComposition(true);
                checkComposition(true);
                result.putString("composition-nine","ok");
            } finally {
                String previous=step;
                switchComposition(false);
                step=previous;
            }
        }
        result.putString("editor","ok");
        result.putString("protected-editor","ok");
        result.putString("key-prediction","ok");
        result.putString("prefix-tap-space","ok");
        result.putLong("move-after-tap-ms",movedAfter);
        if (timing!=null) result.putString("p50-p95-selection-to-paint-ms",timing);
    }

    @Override public void onStart() {
        Bundle result=new Bundle();
        if (!enabled || !HOST.equals(getContext().getPackageName())) {
            finish(Activity.RESULT_CANCELED,result);
            return;
        }
        try {
            if (keyTiming) timeKeys(result);
            else runChecks(result);
        } catch (Throwable t) {
            result.putString("failed",step);
            result.putString("type",t.getClass().getSimpleName());
        } finally {
            fixture("close");
        }
        finish(result.containsKey("failed") ? Activity.RESULT_CANCELED : Activity.RESULT_OK,result);
    }
}
