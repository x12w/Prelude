package com.shurufa.ime;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.graphics.RectF;
import android.inputmethodservice.InputMethodService;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.util.Map;

/** Local preview only. Drive the actual drawer, canvas and save dialog, then
 * restore the disposable board. No access to data from installed keyboards. */
public final class EditingUiTest extends Instrumentation {
    private Activity editor;
    private View board;
    private Bundle args;
    private Throwable error;
    private int checks;

    @Override public void onCreate(Bundle data) {
        super.onCreate(data);
        args=data==null?new Bundle():data;
        start();
    }

    private void check(boolean ok,String msg) {
        if (!ok) throw new AssertionError(msg);
        checks++;
    }

    private static Object get(Object owner,String name) {
        try {
            Field f=owner.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(owner);
        } catch (Exception bad) { throw new AssertionError(bad); }
    }

    private void ui(final Runnable op) {
        runOnMainSync(new Runnable() { public void run() {
            try { op.run(); } catch (Throwable t) { error=t; }
        }});
        if (error!=null) throw new AssertionError(error);
    }

    private void settle() {
        waitForIdleSync();
        SystemClock.sleep(120);
        waitForIdleSync();
    }

    private View tag(String name) {
        View v=editor.getWindow().getDecorView().findViewWithTag(name);
        // Compact phones put the inspector in a separate bottom sheet.
        if (v==null || !v.isShown()) for (View root:WindowInspector.getGlobalWindowViews()) {
            View other=root.findViewWithTag(name);
            if (other!=null && other.isShown()) { v=other; break; }
        }
        check(v!=null && v.isShown() && v.getHeight()>0,"control "+name);
        return v;
    }

    private void click(final String name) {
        ui(new Runnable() { public void run() {
            View v=tag(name);
            check(v.isEnabled() && v.performClick(),"click "+name);
        }});
        settle();
    }

    private static View label(View view,String text) {
        if (view instanceof TextView && text.contentEquals(((TextView)view).getText())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup g=(ViewGroup)view;
            for (int i=0;i<g.getChildCount();i++) {
                View hit=label(g.getChildAt(i),text);
                if (hit!=null) return hit;
            }
        }
        return null;
    }

    private boolean pressLabel(View root,String text) {
        View button=label(root,I18n.t(text));
        while (button!=null && !button.isClickable() && button.getParent() instanceof View)
            button=(View)button.getParent();
        return button!=null && button.isEnabled() && button.performClick();
    }

    private void dialog(final String action) {
        ui(new Runnable() { public void run() {
            for (View root:WindowInspector.getGlobalWindowViews()) {
                if (root==editor.getWindow().getDecorView() || !root.isShown()) continue;
                if (pressLabel(root,action)) return;
            }
            throw new AssertionError("missing dialog "+action);
        }});
        settle();
    }

    private KeyboardLayout current() {
        return ((KeyboardDrafts.Draft)get(editor,"current")).page;
    }

    private static float[] centre(View v) {
        int[] p=new int[2];
        v.getLocationOnScreen(p);
        return new float[]{p[0]+v.getWidth()*.5f,p[1]+v.getHeight()*.5f};
    }

    private float[] key(String id,float bias) {
        Object k=((Map<?,?>)get(board,"keys")).get(id);
        check(k!=null,"board key "+id);
        RectF r=(RectF)get(k,"rect");
        int[] p=new int[2];
        board.getLocationOnScreen(p);
        return new float[]{p[0]+r.left+r.width()*bias,p[1]+r.centerY()};
    }

    private void event(long down,int action,float x,float y) {
        MotionEvent e=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0);
        try { sendPointerSync(e); } finally { e.recycle(); }
    }

    private void drag(float[] from,float[] to,boolean library,boolean cancel) {
        long down=SystemClock.uptimeMillis();
        event(down,MotionEvent.ACTION_DOWN,from[0],from[1]);
        SystemClock.sleep(library ? 345 : 55);
        for (int i=1;i<=7;i++) {
            event(down,MotionEvent.ACTION_MOVE,from[0]+(to[0]-from[0])*i/7,from[1]+(to[1]-from[1])*i/7);
            SystemClock.sleep(22);
        }
        event(down,cancel?MotionEvent.ACTION_CANCEL:MotionEvent.ACTION_UP,to[0],to[1]);
        settle();
    }

    private void stage(String stage) {
        if (!"yes".equals(args.getString("observe"))) return;
        Bundle info=new Bundle();
        info.putString("stage",stage);
        sendStatus(1,info);
        SystemClock.sleep(1550);
    }

    private void open(Context target) {
        open(target,false);
    }

    private void open(Context target,boolean split) {
        Intent intent=new Intent().setClassName(target,"com.shurufa.ime.KeyboardSizeActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra("edit_layout","qwerty").putExtra("keyboard_layout",true)
                .putExtra("keyboard_split_layout",split);
        editor=startActivitySync(intent);
        settle();
        board=(View)get(get(editor,"trial"),"keys");
        check(board.getWidth()>0 && board.getHeight()>0 && board.isShown(),"visible canvas");
    }

    private void split(Context context,SharedPreferences prefs) {
        String key=KeyboardSplit.key("qwerty");
        String prior=prefs.getString(key,null);
        try {
            check(prefs.edit().remove(key).commit(),"reset split test");
            KeyboardLayout source=KeyboardLayout.read(prefs,"qwerty");
            open(context,true);
            check(get(board,"split")!=null,"split projection in editor");
            float[] q=key("q",.5f),p=key("p",.5f);
            stage("split-layout");
            drag(q,p,false,true);
            check(current().cells.equals(source.cells),"cancel drag across seam");
            drag(q,new float[]{board.getWidth()/2f,q[1]},false,false);
            check(current().cells.equals(source.cells),"no drop in the transparent gap");
            drag(q,p,false,false);
            check(current().cells.get("q").equals(source.cells.get("p")),"drag across halves");
            check(key("q",.5f)[0]>board.getWidth()/2,"moved drawing");
            check(!prefs.contains(key),"split edits remain private");
            stage("split-swapped");
            click("layout.save");
            check(editor.isFinishing() && prefs.contains(key),"save split layout");
            KeyboardLayout saved=KeyboardSplit.custom(prefs,source);
            check(saved!=null && saved.cells.get("q").equals(source.cells.get("p")),"saved split key");
            check(source.encode().equals(KeyboardLayout.read(prefs,"qwerty").encode()),"regular layout unchanged");
            open(context,true);
            check(current().cells.equals(saved.cells),"restore split draft");
            if (context.getResources().getConfiguration().orientation!=android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
                click("layout.split.follow");
                dialog("取消");
                check(prefs.contains(key),"cancel restores nothing");
                click("layout.split.follow");
                dialog("恢复自动");
                check(!prefs.contains(key),"follow regular layout again");
            }
        } finally {
            prefs.edit().putString(key,prior).commit();
        }
    }

    private void toolTab() {
        final boolean inline=(Boolean)get(editor,"inline");
        ui(new Runnable() { public void run() {
            check(pressLabel(editor.getWindow().getDecorView(),inline?"布局":"工具栏"),"tools tab");
        }});
        settle();
        if (inline) dialog("工具栏");
        tag("tools.slot.clipboard");
    }

    private void closeInspector() {
        android.app.Dialog sheet=(android.app.Dialog)get(editor,"inspector");
        if (sheet!=null && sheet.isShowing()) dialog("完成");
    }

    /** Save in the regular editor and read back both geometry and actions.
     * The tutorial exercises use a separate, deliberately non-persistent path. */
    private void toolbar(Context target,SharedPreferences p) {
        String other=KeyboardLayout.key("english");
        String english=p.getString(other,null);
        open(target);
        toolTab();
        click("tools.slot.clipboard");
        click("tools.right");
        for (int i=0;i<6;i++) {
            ui(new Runnable() { public void run() {
                tag("tools.width").dispatchKeyEvent(new android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN,android.view.KeyEvent.KEYCODE_DPAD_RIGHT));
            }});
            settle();
        }
        check(current().tools.index(1)==2 && current().tools.weight(1)>130,"position and width");
        click("tools.slot.privacy");
        click("tools.remove");
        click("tools.add");
        dialog("符号");
        check(current().tools.has(8) && !current().tools.has(4),"replace privacy with symbols");
        String saved=current().encode();
        click("layout.undo");
        check(!current().tools.has(8),"undo add");
        click("layout.redo");
        check(current().encode().equals(saved),"redo add");
        closeInspector();
        click("layout.save");
        check(KeyboardLayout.read(p,"qwerty").encode().equals(saved),"toolbar saved");
        check(java.util.Objects.equals(english,p.getString(other,null)),"other keyboard unchanged");
        open(target);
        check(current().encode().equals(saved),"reopen with custom toolbar");
        toolTab();
        click("tools.slot.clipboard");
        closeInspector();
        RectF[] buttons=(RectF[])get(board,"toolRects");
        check(buttons[4].isEmpty() && buttons[1].left>=buttons[2].right
                && buttons[1].width()>buttons[2].width(),"rendered order, removal and width");
        int[] screen=new int[2];
        board.getLocationOnScreen(screen);
        float[] quick={screen[0]+buttons[2].centerX(),screen[1]+buttons[2].centerY()};
        drag(quick,quick,false,false);
        check((Integer)get(editor,"selectedTool")==2,"tap targets follow the reordered toolbar");
        closeInspector();
    }

    private void exercise(final SharedPreferences p) {
        stage("layout");
        String original=current().encode();
        android.content.res.Configuration window=editor.getResources().getConfiguration();
        if (window.screenHeightDp>=390 || window.screenWidthDp>=556) {
            click("layout.check");
            stage("healthy");
            dialog("完成");
            check(current().encode().equals(original),"inspecting sizes does not change a layout");
        }
        click("layout.add");
        stage("drawer");
        Rect visible=new Rect();
        View sep=tag("library.key.SEP");
        check(sep.getGlobalVisibleRect(visible) && visible.height()>=sep.getHeight()*.85,"split tile not clipped");
        drag(centre(sep),key("SHIFT",.88f),true,true);
        check(current().encode().equals(original),"cancel must not add");
        drag(centre(tag("library.key.SEP")),key("SHIFT",.88f),true,false);
        check(SeparatorKey.position(current())==3 && current().problem()==null,"drop separator after shift");
        KeyboardLayout.Box capital=current().cells.get("SHIFT"),split=current().cells.get("SEP");
        check(capital.w==128 && split.w==112 && capital.right()==split.x,"usable shift and split");
        stage("inserted");
        click("layout.undo");
        check(current().encode().equals(original),"undo insert");
        click("layout.redo");
        check(SeparatorKey.position(current())==3,"redo insert");
        if (window.screenHeightDp>=390 || window.screenWidthDp>=556) {
            click("library.close");
            stage("balanced");
            click("layout.check");
            stage("measures");
            dialog("完成");
            click(window.screenHeightDp<520 && window.screenWidthDp>=556 ? "layout.add" : "layout.open");
        }
        click("library.section.模块");
        stage("modules");
        click("library.module.空白行");
        check(current().rows==5 && current().cells.get("q").y==100,"add blank row");
        click("library.collapse");
        check(current().rows==4 && current().cells.get("q").y==0,"reclaim blank row");
        click("layout.undo");
        check(current().rows==5 && current().cells.get("q").y==100,"undo row cleanup");
        click("library.section.功能键");
        float[] empty=key("r",.5f);
        empty[1]-=(Float)get(board,"rowH");
        drag(centre(tag("library.key.LEFT")),empty,true,false);
        check(current().cells.containsKey("LEFT") && current().cells.get("LEFT").y==0,"move to empty canvas");
        click("layout.undo");
        click("layout.undo");
        check(!current().cells.containsKey("LEFT") && current().rows==4,"undo blank row");
        click("library.section.模块");
        drag(centre(tag("library.module.数字行")),key("q",.5f),true,false);
        check(current().cells.containsKey("D0") && current().rows==5,"drag digit row");
        click("library.close");
        stage("strip");
        // A newly added strip stays selected as a module. Move the whole
        // strip first, then select one key through the library.
        drag(key("D3",.5f),key("e",.5f),false,false);
        check(current().cells.get("D1").y==100 && current().cells.get("q").y==0,"swap full rows");
        click("layout.add");
        click("library.section.字母键");
        click("library.key.q");
        click("library.close");
        drag(key("q",.5f),key("w",.5f),false,false);
        check(current().cells.get("q").x>current().cells.get("w").x,"swap on the canvas");
        final String good=current().encode();
        ui(new Runnable() { public void run() {
            KeyboardDrafts.Draft d=(KeyboardDrafts.Draft)get(editor,"current");
            KeyboardLayout tiny=KeyboardEdit.sizeEach(d.page,java.util.Collections.singletonList("q"),80,false);
            check(tiny!=null,"narrow test fit");
            try { editor.getClass().getMethod("commitEdit",KeyboardLayout.class).invoke(editor,tiny); }
            catch (Exception e) { throw new AssertionError(e); }
        }});
        settle();
        stage("warning");
        click("layout.save");
        check(!editor.isFinishing(),"block unsafe save");
        stage("report");
        dialog("自动调整");
        check(KeyboardFit.reference(current()).small(current()).isEmpty(),"rebalance on request");
        click("layout.undo");
        check(current().cells.get("q").w==80,"undo repair");
        click("layout.undo");
        check(current().encode().equals(good),"undo back to good draft");
        click("layout.save");
        check(p.getString(KeyboardLayout.key("qwerty"),"").equals(good),"save checked layout");
    }

    /** Exercise the public settings paths as well as the canvas. A manually
     * resized old row must be flagged, not silently replaced by migration. */
    private void settings(Context target,SharedPreferences prefs) {
        String key=KeyboardLayout.key("qwerty");
        KeyboardLayout old=new KeyboardLayout("qwerty");
        old.cells.put("SHIFT",new KeyboardLayout.Box(0,200,80,100));
        old.cells.put("SEP",new KeyboardLayout.Box(80,200,82,100));
        check(old.problem()==null && prefs.edit().putString(key,old.encode()).commit(),"write legacy fixture");
        Intent home=new Intent().setClassName(target,"com.shurufa.ime.SettingsActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK);
        editor=startActivitySync(home);
        settle();
        Activity parent=editor;
        stage("saved");
        ActivityMonitor monitor=addMonitor("com.shurufa.ime.KeyboardSizeActivity",null,false);
        try {
            click("keyboard.small");
            editor=waitForMonitorWithTimeout(monitor,3500);
            check(editor!=null,"saved board opens in layout editor");
            settle();
            check(KeyboardFit.reference(current()).small(current()).size()==2,"both cramped keys identified");
            click("layout.save");
            stage("repair");
            dialog("自动调整");
            check(KeyboardFit.reference(current()).small(current()).isEmpty(),"legacy pair repaired");
            click("layout.save");
        } finally {
            removeMonitor(monitor);
            editor=parent;
        }
        settle();
        check(editor.getWindow().getDecorView().findViewWithTag("keyboard.small")==null,"saved warning clears");
        check(prefs.edit().putString(key,new KeyboardLayout("qwerty").encode()).commit(),"reset fixture");
        editor=startActivitySync(new Intent(home).putExtra("tab",1));
        settle();
        click("language.zh");
        click("method.qwerty");
        ui(new Runnable() { public void run() {
            check(pressLabel(editor.getWindow().getDecorView(),"分词键"),"open position menu");
        }});
        settle();
        dialog("大写右侧");
        KeyboardLayout result=KeyboardLayout.read(prefs,"qwerty");
        check(SeparatorKey.position(result)==3 && result.cells.get("SHIFT").w==128 && result.cells.get("SEP").w==112
                && KeyboardFit.reference(result).small(result).isEmpty(),"settings uses the same row budget");
    }

    private Activity follow(String action,String simpleName) {
        Activity parent=editor;
        ActivityMonitor monitor=addMonitor("com.shurufa.ime."+simpleName,null,false);
        try {
            click(action);
            Activity child=waitForMonitorWithTimeout(monitor,4000);
            check(child!=null,"open "+simpleName);
            editor=child;
            settle();
        } finally { removeMonitor(monitor); }
        return parent;
    }

    private void toggleNews() {
        ui(new Runnable() { public void run() {
            check(pressLabel(editor.getWindow().getDecorView(),"更新公告"),"toggle announcement row");
        }});
        settle();
    }

    // Dispatch to the preview service currently bound by Android.
    private static void dispatch(InputMethodService service,String name,String key) {
        try { service.getClass().getMethod(name,String.class).invoke(service,key); }
        catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }

    private void writeCross(InputMethodService service,boolean full) {
        try {
            java.util.List<float[]> strokes=java.util.Arrays.asList(
                    new float[]{12,41,30,41,48,40,71,40,89,39},
                    new float[]{49,10,49,27,49,48,48,71,48,91});
            service.getClass().getMethod("onStrokes",java.util.List.class,float.class)
                    .invoke(service,strokes,full ? -1f : 100f);
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }

    private void selectPrefix(final InputMethodService service, final boolean nine) {
        ui(new Runnable() { public void run() {
            android.view.inputmethod.InputConnection input=service.getCurrentInputConnection();
            try {
                if (nine) {
                    java.lang.reflect.Method lock=service.getClass().getDeclaredMethod("lockT9Syllable",
                            android.view.inputmethod.InputConnection.class,String.class);
                    lock.setAccessible(true);
                    lock.invoke(service,input,"ni");
                    check(get(service,"input").toString().startsWith("ni'"),"locked nine-key reading");
                    return;
                }
                java.lang.reflect.Method pick=service.getClass().getDeclaredMethod("pickEngine",
                        android.view.inputmethod.InputConnection.class,Engine.Candidate.class,String.class);
                pick.setAccessible(true);
                for (Object item:(java.util.List<?>)get(service,"cands")) {
                    Engine.Candidate choice=(Engine.Candidate)item;
                    if (choice.consumed!=2 || !"你".equals(choice.text)) continue;
                    pick.invoke(service,input,choice,"nihao");
                    check("你".equals(get(service,"pendingLocal")) && "hao".equals(get(service,"input")),
                            "remaining keys after selecting a prefix");
                    return;
                }
                throw new AssertionError("missing partial candidate");
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        }});
    }

    private void backspace(float dx,float dy,boolean hold) {
        float[] start=key("DEL",.35f);
        float dp=board.getResources().getDisplayMetrics().density;
        float x=start[0]+dx*dp,y=start[1]+dy*dp;
        long down=SystemClock.uptimeMillis();
        event(down,MotionEvent.ACTION_DOWN,start[0],start[1]);
        SystemClock.sleep(hold ? 495 : 35);
        event(down,MotionEvent.ACTION_MOVE,x,y);
        SystemClock.sleep(hold ? 300 : 35);
        event(down,MotionEvent.ACTION_UP,x,y);
        settle();
    }

    // Use the system input connection and touch dispatch, including the
    // repeat timer, composing buffer and Android selection callbacks.
    private void deletion(final InputMethodService ime,final android.widget.EditText text,SharedPreferences prefs) {
        board=(View)get(ime,"view");
        final String sample="abcdefghij👩🏽‍💻";
        boolean known=prefs.contains(DeleteSwipe.ENABLED),enabled=prefs.getBoolean(DeleteSwipe.ENABLED,true);
        try {
            check(prefs.edit().putBoolean(DeleteSwipe.ENABLED,true).commit(),"enable deletion swipes");
            ui(new Runnable() { public void run() {
                text.setText(sample); text.setSelection(sample.length());
            }});
            settle();
            backspace(-16,0,false);
            check("abcdefghij".contentEquals(text.getText()),"delete one joined emoji");
            backspace(14,0,false);
            check(sample.contentEquals(text.getText()),"restore joined emoji");
            ui(new Runnable() { public void run() { text.setSelection(2,6); }});
            settle();
            backspace(-51,0,false);
            check("abghij👩🏽‍💻".contentEquals(text.getText()),"delete selection only");
            backspace(14,0,false);
            check(sample.contentEquals(text.getText()) && text.getSelectionStart()==2
                    && text.getSelectionEnd()==6,"restore Android selection");
            backspace(0,-50,false);
            check(text.length()==0,"clear across selection");
            backspace(14,0,false);
            check(sample.contentEquals(text.getText()) && text.getSelectionStart()==2
                    && text.getSelectionEnd()==6,"restore field and selection");
            ui(new Runnable() { public void run() {
                for (char key:"nihao".toCharArray()) dispatch(ime,"onKey",String.valueOf(key));
            }});
            settle();
            backspace(0,-50,false);
            check("".equals(get(ime,"input")) && sample.contentEquals(text.getText())
                    && text.getSelectionStart()==2 && text.getSelectionEnd()==6,"clear draft above selected text");
            backspace(14,0,false);
            check("nihao".equals(get(ime,"input")) && sample.contentEquals(text.getText())
                    && text.getSelectionStart()==2 && text.getSelectionEnd()==6,"restore draft without consuming selection");
            backspace(0,-50,false);
            ui(new Runnable() { public void run() { text.setSelection(2); }});
            settle();
            backspace(14,0,false);
            check("".equals(get(ime,"input")) && sample.contentEquals(text.getText())
                    && text.getSelectionEnd()==2,"changed selection invalidates draft recovery");
            ui(new Runnable() { public void run() { text.setSelection(10); }});
            settle();
            backspace(.5f,0,true);
            check(text.length()<=sample.length()-2 && text.getText().toString().endsWith("👩🏽‍💻"),
                    "hold through a small MOVE without deleting the suffix");
            backspace(14,0,false);
            check(sample.contentEquals(text.getText()) && text.getSelectionEnd()==10,"undo one hold");
            ui(new Runnable() { public void run() {
                for (char key:"nihao".toCharArray()) dispatch(ime,"onKey",String.valueOf(key));
            }});
            settle();
            check("nihao".equals(get(ime,"input")),"pending pinyin");
            backspace(0,-50,false);
            check("".equals(get(ime,"input")) && sample.contentEquals(text.getText()),"only clear pinyin");
            backspace(14,0,false);
            check("nihao".equals(get(ime,"input")) && sample.contentEquals(text.getText()),"restore pinyin");
            backspace(0,-50,false);
            check(prefs.edit().putBoolean(DeleteSwipe.ENABLED,false).commit(),"disable deletion swipes");
            settle();
            backspace(0,-50,false);
            check(sample.contentEquals(text.getText()),"disabled clear leaves field intact");
            backspace(0,0,false);
            check("abcdefghi👩🏽‍💻".contentEquals(text.getText()),"regular key still works");
        } finally {
            if (known) prefs.edit().putBoolean(DeleteSwipe.ENABLED,enabled).commit();
            else prefs.edit().remove(DeleteSwipe.ENABLED).commit();
        }
    }

    /** Use a real Android EditText in the isolated preview. Only run when
     * this disposable package is both the default IME and the editor. */
    private void exits(Context c,SharedPreferences prefs) throws Exception {
        // The instrumented activity has not been created yet. Restore
        // profile IDs before enumerating the installed keyboards.
        LanguagePacks.attach(c);
        Map<String,?> old=prefs.getAll();
        String primary=InputChoices.primary(prefs);
        String[] results={"你好","nihao",""};
        final boolean edges="yes".equals(args.getString("edges"));
        String[] delays={KeyboardLayout.delayKey("hand"),KeyboardLayout.delayKey("fullhand")};
        String dictionary=InputChoices.key("en",InputChoices.DICTIONARY);
        Intent home=new Intent().setClassName(c,"com.shurufa.ime.SettingsActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK);
        try {
            check(InputChoices.enabled(prefs,"english") && InputChoices.activate(prefs,"qwerty"),"two keyboards");
            check(prefs.edit().putBoolean(dictionary,true).commit(),"enable mirrored English text");
            final boolean detailed="yes".equals(args.getString("details"));
            java.util.List<String> methods=new java.util.ArrayList<>(java.util.Arrays.asList("qwerty","english"));
            java.util.List<String> sequences=new java.util.ArrayList<>(java.util.Arrays.asList("nihao","teh"));
            if (detailed) {
                methods.addAll(java.util.Arrays.asList("t9","qwerty","wubi","qwerty"));
                sequences.addAll(java.util.Arrays.asList("64426","nihao","wq","v1+2"));
                for (String code:LanguageProfile.FIRST) {
                    for (LanguageProfile profile:LanguageProfile.forCode(code)) {
                        if (profile.kana() || !InputChoices.enabled(prefs,profile.mode)) continue;
                        methods.add(profile.mode);
                        sequences.add(profile.japanese() ? "konnichiha" : profile.korean() ? "dkssud"
                                : code.equals("ru") ? "прив" : "bon");
                        break;
                    }
                }
                if ("yes".equals(args.getString("allLanguages")))
                    check(methods.size()==6+LanguageProfile.FIRST.length,"all seven installed keyboards");
            }
            final int extra=methods.size();
            if (edges) {
                // Do not race the recognition timeout on a busy emulator.
                check(prefs.edit().putInt(delays[0],10000).putInt(delays[1],10000).commit(),"ink timeout");
                methods.addAll(java.util.Arrays.asList("hand","fullhand","qwerty","qwerty"));
                sequences.addAll(java.util.Arrays.asList("","","nihao",""));
            }
            for (int mode=0;mode<methods.size();mode++) for(int which=0;which<3;which++) for(int i=0;i<3;i++) {
                final boolean english=mode==1;
                final boolean nine=mode==2;
                final boolean pen=mode==extra || mode==extra+1, full=mode==extra+1;
                final boolean immediate=mode==extra+2, idle=mode==extra+3;
                final String tool=which==0 ? (english?"mode:qwerty":"mode:english") : "hide";
                final boolean shortcut=immediate && which!=2;
                final String prefix=mode==0 ? "" : "OK ";
                final String typed=sequences.get(mode);
                check(InputChoices.activate(prefs,methods.get(mode)),"choose keyboard "+mode);
                editor=startActivitySync(home);
                settle();
                String setting=which==0?CompositionExit.SWITCH:CompositionExit.HIDE;
                if (which<2 && mode==0) {
                    click(setting);
                    dialog(CompositionExit.LABELS[i]);
                } else prefs.edit().putInt(setting,i).commit();
                check(prefs.getInt(setting,-1)==i,"exit choice saved");
                final android.widget.EditText text=(android.widget.EditText)get(editor,"homeTrial");
                check(text!=null,"enable and select the preview IME first");
                ui(new Runnable() { public void run() {
                    text.setText(prefix);
                    text.setSelection(prefix.length());
                    text.requestFocus();
                    android.view.inputmethod.InputMethodManager imm=editor.getSystemService(android.view.inputmethod.InputMethodManager.class);
                    imm.showSoftInput(text,0);
                }});
                Field field=ShurufaIME.class.getDeclaredField("live");
                field.setAccessible(true);
                InputMethodService current=null;
                if (which==0 && i==0 && mode==0 && "yes".equals(args.getString("rebind"))) {
                    Bundle info=new Bundle();
                    info.putString("stage","bind");
                    sendStatus(1,info);
                    SystemClock.sleep(800);
                }
                for (int retry=0;retry<90;retry++) {
                    settle();
                    current=(InputMethodService)field.get(null);
                    if (current!=null && current.isInputViewShown() && (Boolean)get(current,"inputViewStarted")
                            && current.getCurrentInputEditorInfo()!=null &&
                            c.getPackageName().equals(current.getCurrentInputEditorInfo().packageName)) break;
                    // Starting instrumentation restarts the preview IME process.
                    // The first show request can arrive while Android is rebinding.
                    if (retry==5 || retry==25) ui(new Runnable() { public void run() {
                        if (!text.isAttachedToWindow()) return;
                        text.requestFocus();
                        android.view.inputmethod.InputMethodManager manager=editor.getSystemService(android.view.inputmethod.InputMethodManager.class);
                        manager.restartInput(text);
                        manager.showSoftInput(text,0);
                    }});
                }
                final InputMethodService ime=current;
                check(ime!=null && ime.isInputViewShown() && text.hasFocus() && c.getPackageName()
                        .equals(ime.getCurrentInputEditorInfo().packageName),"preview input active");
                if ("yes".equals(args.getString("deletion"))) {
                    deletion(ime,text,prefs);
                    return;
                }
                ui(new Runnable() { public void run() {
                    if (pen) { writeCross(ime,full); return; }
                    for (char k:typed.toCharArray()) dispatch(ime,"onKey",nine ? "T"+k : String.valueOf(k));
                    if (shortcut) dispatch(ime,"onTool",tool);
                }});
                String expected=results[i];
                if (pen) {
                    int kind=(Integer)get(ime,"KIND_HAND");
                    for (int retry=0;retry<55 && (Integer)get(ime,"candKind")!=kind;retry++) settle();
                    java.util.List<?> choices=(java.util.List<?>)get(ime,"simple");
                    check((Integer)get(ime,"candKind")==kind && !choices.isEmpty()
                            && text.getText().toString().equals(prefix),"waiting for handwriting confirmation");
                    expected=prefix+(i==CompositionExit.FIRST ? choices.get(0).toString() : "");
                } else if (immediate) {
                    expected=prefix+results[i];
                } else if (idle) {
                    settle();
                    expected=prefix;
                } else if (mode>=6) {
                    LanguageSession active=(LanguageSession)get(ime,"extension");
                    check(active!=null && typed.equals(active.raw),"external keys "+mode);
                    for (int retry=0;retry<40 && (active.loading ||
                            !text.getText().toString().equals(prefix+active.display()));retry++) settle();
                    check(!active.loading && text.getText().toString().equals(prefix+active.display()),
                            "language composition "+mode);
                    String first=active.result.words.isEmpty()?active.display():active.result.words.get(0);
                    expected=CompositionExit.resolve(i,prefix,typed,first);
                } else if (mode==4 || mode==5) {
                    String fieldName=mode==4 ? "simple" : "toolValues";
                    for (int retry=0;retry<35 && ((java.util.List<?>)get(ime,fieldName)).isEmpty();retry++) settle();
                    java.util.List<?> words=(java.util.List<?>)get(ime,fieldName);
                    check(!words.isEmpty() && typed.equals(get(ime,mode==4 ? "input" : "toolCode")),
                            "pending Wubi or expression "+mode);
                    expected=CompositionExit.resolve(i,prefix,typed,words.get(0).toString());
                } else if (mode==2 || mode==3) {
                    for (int retry=0;retry<35 && !typed.equals(get(ime,"candsFor"));retry++) settle();
                    selectPrefix(ime,nine);
                    String left=get(ime,"input").toString();
                    for (int retry=0;retry<35 && !left.equals(get(ime,"candsFor"));retry++) settle();
                    check(left.equals(get(ime,"candsFor")) && text.getText().toString().equals(prefix),
                            "pending selection "+mode);
                    expected=prefix+(nine ? new String[]{"你好","64426",""} : new String[]{"你好","你hao","你"})[i];
                } else if (english) {
                    for (int retry=0;retry<35 && !text.getText().toString().equals(prefix+typed);retry++) settle();
                    check(typed.equals(get(ime,"enWord")) && text.getText().toString().equals(prefix+typed),"mirrored only");
                    java.util.List<?> words=(java.util.List<?>)get(ime,"simple");
                    expected=prefix+(i==CompositionExit.DISCARD ? "" :
                            i==CompositionExit.FIRST && !words.isEmpty() ? words.get(0).toString() : typed);
                } else {
                    for (int retry=0;retry<35 && !typed.equals(get(ime,"candsFor"));retry++) settle();
                    check(typed.equals(get(ime,"input")) && text.length()==0,"pending only");
                }
                if (which==2) sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
                else if (!shortcut) {
                    ui(new Runnable() { public void run() { dispatch(ime,"onTool",tool); }});
                }
                for (int retry=0;retry<18 && (which!=0 && ime.isInputViewShown() ||
                        !text.getText().toString().equals(expected));retry++) settle();
                settle();
                check(which==0 ? english==(Boolean)get(ime,"chinese") : !ime.isInputViewShown(),"completed exit "+which);
                check(text.getText().toString().equals(expected),"editor result "+mode+"/"+which+"/"+i+" "+text.getText());
            }
        } finally {
            InputChoices.activate(prefs,primary);
            SharedPreferences.Editor rollback=prefs.edit();
            if (edges) for (String key:delays) {
                if (old.containsKey(key)) rollback.putInt(key,(Integer)old.get(key)); else rollback.remove(key);
            }
            if (old.containsKey(dictionary)) rollback.putBoolean(dictionary,(Boolean)old.get(dictionary));
            else rollback.remove(dictionary);
            for (String k:new String[]{CompositionExit.SWITCH,CompositionExit.HIDE}) {
                if (old.containsKey(k)) rollback.putInt(k,(Integer)old.get(k));
                else rollback.remove(k);
            }
            rollback.commit();
        }
    }

    private void tour(Context c,SharedPreferences prefs) throws Exception {
        String seen="seen_version_news", enabled="show_version_news";
        Map<String,?> old=prefs.getAll();
        int version=c.getPackageManager().getPackageInfo(c.getPackageName(),0).versionCode;
        Intent home=new Intent().setClassName(c,"com.shurufa.ime.SettingsActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK);
        try {
            check(prefs.edit().remove(seen).remove(enabled).commit(),"new install");
            editor=startActivitySync(new Intent(home).putExtra("tab",1));
            settle();
            check(!prefs.contains(seen),"deep link is not a home visit");
            editor=startActivitySync(home);
            settle();
            check(prefs.getInt(seen,0)==version,"home visit");
            tag("news.card");
            stage("news");
            Activity settings=follow("news.try","FeatureTourActivity");
            stage("lessons");
            click("tour.3");
            for (int i=0;i<8;i++) click("initial."+i);
            View root=editor.getWindow().getDecorView();
            for (int i=0;i<100 && root.findViewWithTag("initial.pick.0")==null;i++) SystemClock.sleep(60);
            settle();
            stage("initials");
            check("我们一起去吃饭吧".contentEquals(((TextView)tag("initial.pick.0")).getText()),"offline model");
            click("initial.pick.0");
            check(((Integer)get(editor,"completed")&8)!=0,"finish the example");
            click("tour.back");
            for (int lesson=1;lesson<=2;lesson++) {
                Activity parent=follow("tour."+lesson,"KeyboardSizeActivity");
                dialog("知道了");
                stage(lesson==1?"remove":"toolbar");
                if (lesson==1) {
                    int count=current().cells.size();
                    click("layout.remove");
                    check(current().cells.size()==count-1 && current().problem()==null,"remove in lesson");
                } else {
                    click("tools.slot.clipboard");
                    click("tools.right");
                    check(current().tools.index(1)==2,"toolbar reorder");
                    click("tools.left");
                    ui(new Runnable() { public void run() {
                        View slider=tag("tools.width");
                        slider.dispatchKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,
                                android.view.KeyEvent.KEYCODE_DPAD_RIGHT));
                    }});
                    settle();
                    check(current().tools.weight(1)>100,"width changed");
                    click("tools.remove");
                    check(!current().tools.has(1),"removed");
                    click("tools.add");
                    dialog("剪贴板");
                    check(current().tools.index(1)==current().tools.size()-1,"re-add");
                    click("layout.undo");
                    check(!current().tools.has(1),"undo");
                    closeInspector();
                }
                click("layout.save");
                editor=parent;
                settle();
                check(((Integer)get(editor,"completed") & 1<<lesson)!=0,"finished lesson "+lesson);
            }
            click("tour.4");
            check(get(editor,"guide")!=null,"existing practice");
            stage("practice");
            click("tour.back");
            click("tour.6");
            click("tour.pair");
            check((Integer)get(editor,"caret")==1,"inside the pair");
            click("tour.emoji");
            check((Integer)get(editor,"caret")==3,"past the whole emoji");
            click("tour.left");
            check((Integer)get(editor,"caret")==1,"swipe does not split a surrogate pair");
            click("tour.right");
            ui(new Runnable() { public void run() {
                View v=tag("tour.space");
                v.requestRectangleOnScreen(new Rect(0,0,v.getWidth(),v.getHeight()),true);
            }});
            settle();
            stage("cursor");
            float[] start=centre(tag("tour.space"));
            drag(start,new float[]{start[0]+tag("tour.space").getWidth()*.38f,start[1]},false,false);
            check((Integer)get(editor,"caret")==4,"gesture moves past closing punctuation");
            click("tour.edit.done");
            click("tour.7");
            String[] results={"我们","我men","我"};
            for (int i=0;i<3;i++) {
                click("tour.exit."+i);
                check(results[i].contentEquals(((TextView)tag("tour.exit.output")).getText()),"exit preview "+i);
                check(java.util.Objects.equals(old.get(CompositionExit.SWITCH),prefs.getAll().get(CompositionExit.SWITCH)) &&
                        java.util.Objects.equals(old.get(CompositionExit.HIDE),prefs.getAll().get(CompositionExit.HIDE)),
                        "exit preview doesn't change settings");
            }
            stage("unfinished");
            click("tour.exit.done");
            Activity parent=follow("tour.5","SettingsActivity");
            check((Integer)get(editor,"tab")==1 && "en".equals(get(editor,"language")),"English resources");
            ui(new Runnable() { public void run() { editor.finish(); }});
            editor=parent;
            settle();
            for (String mode:KeyboardLayout.modes()) {
                String key=KeyboardLayout.key(mode);
                check(java.util.Objects.equals(old.get(key),prefs.getAll().get(key)),"no write for "+mode);
            }
            click("tour.back");
            editor=settings;
            settle();
            editor=startActivitySync(home);
            settle();
            check(editor.getWindow().getDecorView().findViewWithTag("news.card")==null,"no replay");
            tag("news.shortcut");
            toggleNews();
            check(!prefs.getBoolean(enabled,true),"muted");
            prefs.edit().putInt(seen,version-1).commit();
            editor=startActivitySync(home);
            settle();
            check(editor.getWindow().getDecorView().findViewWithTag("news.card")==null &&
                    prefs.getInt(seen,0)==version,"mute update");
            settings=follow("news.open","FeatureTourActivity");
            tag("tour.4");
            click("tour.back");
            editor=settings;
            settle();
            toggleNews();
            prefs.edit().putInt(seen,version-1).commit();
            editor=startActivitySync(home);
            settle();
            click("news.close");
            check(!(Boolean)get(editor,"showNews"),"dismiss");
        } finally {
            SharedPreferences.Editor rollback=prefs.edit().remove(seen).remove(enabled);
            if (old.containsKey(seen)) rollback.putInt(seen,(Integer)old.get(seen));
            if (old.containsKey(enabled)) rollback.putBoolean(enabled,(Boolean)old.get(enabled));
            rollback.commit();
        }
    }

    @Override public void onStart() {
        Bundle out=new Bundle();
        int status=0;
        SharedPreferences prefs=null;
        String before=null,locale=null;
        try {
            Context c=getTargetContext();
            check("yes".equals(args.getString("disposable")) && "com.shurufa.ime.prediction".equals(c.getPackageName()),
                    "disposable preview only");
            prefs=c.getSharedPreferences("settings",Context.MODE_PRIVATE);
            check(prefs.getBoolean("onboarded",false),"run InputSetupTest first");
            String key=KeyboardLayout.key("qwerty");
            before=prefs.getString(key,null);
            locale=prefs.getString(I18n.PREF,"");
            I18n.change(c,args.getString("locale","zh"));
            KeyboardLayout fresh=new KeyboardLayout("qwerty");
            fresh.presetCells(KeyboardLayout.UNIFIED);
            check(prefs.edit().putString(key,fresh.encode()).commit(),"prepare board");
            if ("yes".equals(args.getString("split"))) split(c,prefs);
            else if ("yes".equals(args.getString("exits")) || "yes".equals(args.getString("deletion"))) exits(c,prefs);
            else if ("yes".equals(args.getString("tour"))) tour(c,prefs);
            else {
                open(c);
                exercise(prefs);
                toolbar(c,prefs);
                settings(c,prefs);
            }
            out.putString("result","ok");
            status=-1;
        } catch (Throwable t) {
            java.io.StringWriter trace=new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(trace));
            out.putString("failure",trace.toString());
        } finally {
            if (editor!=null && !editor.isFinishing()) runOnMainSync(new Runnable() { public void run() { editor.finish(); } });
            if (locale!=null) {
                prefs.edit().putString(KeyboardLayout.key("qwerty"),before).putString(I18n.PREF,locale).commit();
                I18n.load(getTargetContext());
            }
        }
        out.putInt("checks",checks);
        finish(status,out);
    }
}
