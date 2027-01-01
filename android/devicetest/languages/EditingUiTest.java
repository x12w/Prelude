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

    private void captureInk(String name) {
        if (!"yes".equals(args.getString("checkpoints"))) return;
        Bundle b=new Bundle();
        b.putString("stage",name);
        sendStatus(1,b);
        SystemClock.sleep(1250);
    }

    private void stableIme(View keyboard, android.widget.EditText text) {
        // After rebinding, isInputViewShown can precede the end of the
        // system window's opening animation and touch-region update.
        int stable=0, height=-1;
        for (int i=0;i<16 && stable<3;i++) {
            settle();
            android.view.WindowInsets insets=text.getRootWindowInsets();
            int next=insets==null ? 0 : insets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
            stable=next>0 && height==next && keyboard.isShown() && keyboard.isAttachedToWindow() ? stable+1 : 0;
            height=next;
        }
        check(stable>=3,"stable IME insets");
    }

    private void tapInkCell(View keys, RectF rect) {
        int[] xy=new int[2];
        keys.getLocationOnScreen(xy);
        check(rect!=null && !rect.isEmpty(),"handwriting hit target");
        float x=xy[0]+rect.centerX(), y=xy[1]+rect.centerY();
        long down=SystemClock.uptimeMillis();
        event(down,MotionEvent.ACTION_DOWN,x,y);
        event(down,MotionEvent.ACTION_UP,x,y);
        settle();
    }

    @SuppressWarnings("unchecked")
    private void handwriting(InputMethodService service, android.widget.EditText text, boolean full) {
        View keys=(View)get(service,"view");
        stableIme(keys,text);
        int[] xy=new int[2];
        keys.getLocationOnScreen(xy);
        RectF pad=new RectF((RectF)get(keys,"padRect"));
        pad.offset(xy[0],xy[1]);
        if (full) pad.set(xy[0]+20,xy[1]*.22f,xy[0]+keys.getWidth()-20,xy[1]-40);
        check(pad.width()>120 && pad.height()>120,"writing area");
        float scale=Math.min(pad.width(),pad.height())/250;
        float left=pad.centerX()-110*scale,top=pad.centerY()-110*scale;
        // A fast straight stroke can consist of just DOWN and UP. Three
        // 土 shapes also test the negative y path in full-screen mode.
        int[][] earth={{20,34,79,33},{50,8,52,87},{8,89,93,86}};
        for (int[] offset:new int[][]{{62,0},{0,122},{123,122}}) for (int[] line:earth) {
            long down=SystemClock.uptimeMillis();
            event(down,MotionEvent.ACTION_DOWN,left+(line[0]+offset[0])*scale,top+(line[1]+offset[1])*scale);
            event(down,MotionEvent.ACTION_UP,left+(line[2]+offset[0])*scale,top+(line[3]+offset[1])*scale);
        }
        settle();
        check(((java.util.List<?>)get(keys,"ink")).size()==9,"all nine strokes reached the writing surface");
        // Exercise input during cold loading. Keep the recognition budget unchanged.
        ChineseAssets.awaitHandwriting();
        for (int retry=0;retry<30 && !((java.util.List<?>)get(keys,"candidates")).contains("垚");retry++) settle();
        java.util.List<?> row=(java.util.List<?>)get(keys,"candidates");
        int at=row.indexOf("垚");
        java.util.List<?> hints=(java.util.List<?>)get(keys,"hints");
        check(at>=0 && at<hints.size() && "yáo".equals(hints.get(at)) && text.length()==0,
                "handwriting row "+row+" / "+hints);
        captureInk(full ? "full-strip":"pad-strip");
        tapInkCell(keys,(RectF)get(keys,"moreRect"));
        java.util.List<java.util.List<String>> grid=(java.util.List<java.util.List<String>>)get(keys,"moreItems");
        check(grid.size()==1 && grid.get(0).size()==15,"recognition list");
        int pos=grid.get(0).indexOf("垚");
        check(pos>=0 && "yáo".equals(((java.util.List<?>)get(keys,"moreReadings")).get(pos)),"grid label");
        captureInk(full ? "full-grid":"pad-grid");
        RectF cell=new RectF(((java.util.List<RectF>)get(keys,"moreCellRects")).get(pos));
        cell.offset(0,(Float)get(keys,"barH")-(Float)get(keys,"panelScroll"));
        tapInkCell(keys,cell);
        check("垚".equals(text.getText().toString()),"tap inserts only the recognized character");
        check(((java.util.List<?>)get(keys,"ink")).isEmpty(),"clear strokes after selection");
        check(!(Boolean)get(keys,"handwritingRow"),"next words are not shape choices");
        captureInk(full ? "full-selected":"pad-selected");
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

    private void toggleGesture(final String key) {
        ui(new Runnable() { public void run() {
            android.widget.Switch control=(android.widget.Switch)tag("preference."+key);
            boolean before=control.isChecked();
            control.performClick();
            check(before!=control.isChecked(),"toggle "+key);
        }});
        settle();
    }

    private void gestureSettings(SharedPreferences prefs) {
        click(DeleteSwipe.ENABLED);
        if (!prefs.getBoolean(DeleteSwipe.ENABLED,true)) toggleGesture(DeleteSwipe.ENABLED);
        for (String key:new String[]{DeleteSwipe.SWIPE_LEFT,DeleteSwipe.SWIPE_RIGHT,DeleteSwipe.SWIPE_UP}) {
            boolean before=prefs.getBoolean(key,true);
            toggleGesture(key);
            check(before!=prefs.getBoolean(key,true),"independent switch "+key);
        }
        ui(new Runnable() { public void run() {
            android.widget.SeekBar bar=(android.widget.SeekBar)tag(DeleteSwipe.SENSITIVITY);
            bar.setProgress(bar.getMax());
        }});
        check(DeleteSwipe.speed(prefs)==200,"sensitivity control");
        dialog("恢复默认");
        toggleGesture(DeleteSwipe.SWIPE_UP);
        toggleGesture(DeleteSwipe.ENABLED);
        check(!DeleteSwipe.allowed(prefs,DeleteSwipe.LEFT) && !prefs.getBoolean(DeleteSwipe.SWIPE_UP,true),
                "master switch preserves inactive directions");
        toggleGesture(DeleteSwipe.ENABLED);
        check(DeleteSwipe.allowed(prefs,DeleteSwipe.LEFT) && !DeleteSwipe.allowed(prefs,DeleteSwipe.ALL),
                "resume only the chosen directions");
        dialog("完成");
        ui(new Runnable() { public void run() {
            String summary=((TextView)tag("delete.summary")).getText().toString();
            check(summary.contains(I18n.t("左划删除")) && summary.contains(I18n.t("右划撤销"))
                    && !summary.contains(I18n.t("上划清空")),"gesture summary follows settings");
        }});
        click(DeleteSwipe.ENABLED);
        dialog("恢复默认");
        dialog("完成");
        check(DeleteSwipe.speed(prefs)==100 && DeleteSwipe.allowed(prefs,DeleteSwipe.LEFT)
                && DeleteSwipe.allowed(prefs,DeleteSwipe.RESTORE) && DeleteSwipe.allowed(prefs,DeleteSwipe.ALL),
                "restore defaults");
        for (int i=0;i<CompositionExit.MOVE_LABELS.length;i++) {
            click(CompositionExit.MOVE);
            dialog(CompositionExit.MOVE_LABELS[i]);
            check(prefs.getInt(CompositionExit.MOVE,-1)==i,"cursor choice "+i);
        }
    }

    private void range(final android.widget.EditText text,SharedPreferences prefs) {
        final String sample="abcdef👩🏽‍💻";
        ui(new Runnable() { public void run() {
            text.setText(sample); text.setSelection(sample.length());
        }});
        settle();
        stage("initial-range");
        stableIme(board,text);
        float[] p=key("DEL",.35f);
        float dp=board.getResources().getDisplayMetrics().density;
        long down=SystemClock.uptimeMillis();
        event(down,MotionEvent.ACTION_DOWN,p[0],p[1]);
        SystemClock.sleep(45);
        DeleteSwipe finger=(DeleteSwipe)get(board,"deletion");
        check(finger.tap(),"backspace captured "+finger.action()+" "+p[0]+","+p[1]+" area="+get(board,"touchArea")
                +" shown="+board.isShown()+" attached="+board.isAttachedToWindow()+" insets="
                +text.getRootWindowInsets().isVisible(android.view.WindowInsets.Type.ime())+" downX="+get(board,"downX"));
        int[] dx={-53,-16,-73,-2,-34};
        String[] expected={"abcd","abcdef","abc",sample,"abcde"};
        for (int i=0;i<dx.length;i++) {
            event(down,MotionEvent.ACTION_MOVE,p[0]+dx[i]*dp,p[1]);
            SystemClock.sleep(70);
            waitForIdleSync();
            DeletePreview.Frame frame=(DeletePreview.Frame)get(board,"deleteFrame");
            check(frame!=null && frame.line!=null && expected[i].equals(frame.line.text),"live preview "+i
                    +" got "+(frame==null ? "none" : frame.line==null ? "no text" : frame.line.text+" x"+frame.count)
                    +" state="+get(finger,"state")+" action="+finger.action()+" editor="+text.getText()
                    +" enabled="+prefs.getBoolean(DeleteSwipe.ENABLED,true)+"/"+prefs.getBoolean(DeleteSwipe.SWIPE_LEFT,true)
                    +" privacy="+get(board,"privacyOn")+" secure="+get(board,"secure"));
            check(sample.contentEquals(text.getText()) && text.getSelectionEnd()==sample.length(),
                    "no host change before release");
        }
        event(down,MotionEvent.ACTION_UP,p[0]-34*dp,p[1]);
        settle();
        check("abcde".contentEquals(text.getText()) && get(board,"deleteFrame")==null,"release confirms last range");
        down=SystemClock.uptimeMillis();
        event(down,MotionEvent.ACTION_DOWN,p[0],p[1]);
        SystemClock.sleep(35);
        event(down,MotionEvent.ACTION_MOVE,p[0]+13*dp,p[1]);
        SystemClock.sleep(60);
        DeletePreview.Frame undo=(DeletePreview.Frame)get(board,"deleteFrame");
        check(undo!=null && sample.equals(undo.line.text) && "abcde".contentEquals(text.getText()),"live undo");
        event(down,MotionEvent.ACTION_MOVE,p[0]+dp,p[1]);
        SystemClock.sleep(70);
        undo=(DeletePreview.Frame)get(board,"deleteFrame");
        check(undo!=null && "abcde".equals(undo.line.text) && "abcde".contentEquals(text.getText()),"retract undo");
        event(down,MotionEvent.ACTION_MOVE,p[0]+13*dp,p[1]);
        SystemClock.sleep(70);
        undo=(DeletePreview.Frame)get(board,"deleteFrame");
        check(undo!=null && sample.equals(undo.line.text) && "abcde".contentEquals(text.getText()),"resume undo");
        event(down,MotionEvent.ACTION_CANCEL,p[0]+13*dp,p[1]);
        settle();
        check("abcde".contentEquals(text.getText()),"cancelled recovery");
        backspace(13,0,false);
        check(sample.contentEquals(text.getText()),"undo on release");
        check(prefs.edit().putBoolean(DeleteSwipe.SWIPE_RIGHT,false).commit(),"disable only undo");
        down=SystemClock.uptimeMillis();
        event(down,MotionEvent.ACTION_DOWN,p[0],p[1]);
        SystemClock.sleep(35);
        event(down,MotionEvent.ACTION_MOVE,p[0]-56*dp,p[1]);
        SystemClock.sleep(55);
        event(down,MotionEvent.ACTION_UP,p[0]-16*dp,p[1]);
        settle();
        backspace(13,0,false);
        check("abcdef".contentEquals(text.getText()),"reverse within drag even when undo is disabled");
        check(prefs.edit().putBoolean(DeleteSwipe.SWIPE_RIGHT,true).putBoolean(DeleteSwipe.SWIPE_UP,false)
                .putInt(DeleteSwipe.SENSITIVITY,200).commit(),"adjust speed");
        settle();
        backspace(0,-64,false); check("abcdef".contentEquals(text.getText()),"up disabled");
        backspace(-31,0,false); check("abc".contentEquals(text.getText()),"high sensitivity");
        backspace(13,0,false);
        check(prefs.edit().putBoolean(DeleteSwipe.SWIPE_UP,true).putInt(DeleteSwipe.SENSITIVITY,50).commit(),"lower speed");
        settle();
        backspace(-31,0,false); check("abcde".contentEquals(text.getText()),"low sensitivity");
        prefs.edit().putInt(DeleteSwipe.SENSITIVITY,100).commit();
        settle();
        down=SystemClock.uptimeMillis();
        event(down,MotionEvent.ACTION_DOWN,p[0],p[1]);
        SystemClock.sleep(35);
        event(down,MotionEvent.ACTION_MOVE,p[0]-33*dp,p[1]);
        SystemClock.sleep(55);
        ui(new Runnable() { public void run() { text.setSelection(3); }});
        event(down,MotionEvent.ACTION_UP,p[0]-33*dp,p[1]);
        settle();
        check("abcde".contentEquals(text.getText()) && text.getSelectionEnd()==3,"external move cancels pending cut");
    }

    private void moveCursor(final android.widget.EditText text,final int tap,boolean pointer) {
        if (!pointer) {
            ui(new Runnable() { public void run() { text.setSelection(tap); }});
        } else {
            int[] at=new int[2];
            text.getLocationOnScreen(at);
            float x=at[0]+text.getTotalPaddingLeft()+text.getLayout().getPrimaryHorizontal(tap)-text.getScrollX();
            float y=at[1]+text.getHeight()*.5f;
            long now=SystemClock.uptimeMillis();
            event(now,MotionEvent.ACTION_DOWN,x,y);
            SystemClock.sleep(36);
            event(now,MotionEvent.ACTION_UP,x,y);
        }
        settle();
    }

    private void sendKeys(final InputMethodService ime,final String... keys) {
        ui(new Runnable() { public void run() {
            for (String key:keys) dispatch(ime,"onKey",key);
        }});
        settle();
    }

    private void pickEnglish(final InputMethodService ime,String choice) {
        final int index=((java.util.List<?>)get(ime,"simple")).indexOf(choice);
        check(index>=0,"English choice "+choice+" in "+get(ime,"simple"));
        ui(new Runnable() { public void run() {
            try { ime.getClass().getMethod("onCandidate",int.class).invoke(ime,index); }
            catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        }});
        settle();
    }

    private void expandedPrefixes(final InputMethodService ime,android.widget.EditText text) {
        final String raw="shijianshang";
        final KeyboardView keys=(KeyboardView)get(ime,"view");
        sendKeys(ime,raw.split(""));
        for (final String word:new String[]{"是","事件"}) {
            for (int i=0;i<60 && !raw.equals(get(ime,"candsFor"));i++) settle();
            ui(new Runnable() { public void run() {
                if (!keys.isMore()) dispatch(ime,"onTool","expand");
            }});
            settle();
            ui(new Runnable() { public void run() {
                java.util.List<?> all=(java.util.List<?>)((java.util.List<?>)get(keys,"moreItems")).get(0);
                int at=all.indexOf(word);
                check(at>=0 && at<12,"common opening in expanded candidates "+all);
                dispatch(ime,"onTool","more:0:"+at);
            }});
            String tail=word.equals("是") ? "jianshang" : "shang";
            for (int i=0;i<60 && !tail.equals(get(ime,"candsFor"));i++) settle();
            check(tail.equals(get(ime,"input")) && tail.equals(get(ime,"candsFor"))
                    && word.equals(get(ime,"pendingLocal")) && text.length()==0,"selected prefix "+word);
            sendKeys(ime,"DEL");
            check(raw.equals(get(ime,"input")) && "".equals(get(ime,"pendingLocal")),
                    "restore keys after selecting "+word);
        }
        ui(new Runnable() { public void run() {
            if (keys.isMore()) dispatch(ime,"onTool","expand");
        }});
        sendKeys(ime,"CLEAR");
    }

    private void mixedFirst(final InputMethodService ime, final android.widget.EditText text) {
        for (final boolean early : new boolean[]{true, false}) {
            for (final boolean change : new boolean[]{false, true}) {
                if (!early) {
                    sendKeys(ime, "h", "e", "l", "l", "o");
                    for (int i = 0; i < 35 && !"hello".equals(get(ime, "candsFor")); i++) settle();
                    java.util.List<?> row = (java.util.List<?>)get(get(ime, "view"), "candidates");
                    check(!row.isEmpty() && "hello".equals(row.get(0)), "mixed first choice " + row);
                }
                ui(new Runnable() { public void run() {
                    // One UI callback prevents a query result being painted before confirmation.
                    if (early) for (char key : "hello".toCharArray()) dispatch(ime, "onKey", String.valueOf(key));
                    if (change) dispatch(ime, "onTool", "mode:english");
                    else dispatch(ime, "onKey", "。");
                }});
                String expected = change ? "hello" : "hello。";
                for (int i = 0; i < 35 && !expected.contentEquals(text.getText()); i++) settle();
                check(expected.contentEquals(text.getText()) && change != (Boolean)get(ime, "chinese"),
                        "mixed commit early=" + early + " switch=" + change + " text=" + text.getText());
                ui(new Runnable() { public void run() {
                    if (change) dispatch(ime, "onTool", "mode:qwerty");
                    text.setText("");
                }});
                settle();
            }
        }
    }

    private void literal(final InputMethodService ime,final android.widget.EditText text,SharedPreferences prefs) {
        for (int i=0;i<2;i++) {
            check(prefs.edit().putBoolean(CompositionExit.UNDO_PICK,i==0).commit(),"set backspace");
            sendKeys(ime,"n","i","h","a","o");
            // Type first. A cold start must preserve the raw input and query it once ready.
            ChineseAssets.awaitDecoder();
            for (int retry=0;retry<35 && !"nihao".equals(get(ime,"candsFor"));retry++) settle();
            check("nihao".equals(get(ime,"candsFor")),"pending input was not queried after startup");
            selectPrefix(ime,false);
            sendKeys(ime,"DEL");
            check(text.length()==0 && (i==0 ? "nihao":"ha").equals(get(ime,"input"))
                    && (i==0 ? "":"你").equals(get(ime,"pendingLocal")),"partial pick rollback "+i);
            sendKeys(ime,"CLEAR");
        }
        check(prefs.edit().putBoolean(CompositionExit.UNDO_PICK,true).commit(),"reset backspace");
        expandedPrefixes(ime,text);
        check(prefs.edit().putBoolean("zh_en_cand", true).putBoolean("habit_adapt", false).commit(), "mixed input");
        mixedFirst(ime, text);
        ui(new Runnable() { public void run() {
            dispatch(ime,"onTool","mode:english"); text.setText("old !"); text.setSelection(4);
        }});
        settle();
        String typed="";
        for (String code:new String[]{"t","e","h"}) {
            sendKeys(ime,code);
            typed+=code;
            check(("old "+typed+"!").contentEquals(text.getText())
                    && android.view.inputmethod.BaseInputConnection.getComposingSpanStart(text.getText())==-1,
                    "English literal step "+typed+" "+text.getText());
        }
        pickEnglish(ime,"the");
        check("old the !".contentEquals(text.getText()) && text.getSelectionStart()==8,
                "correction only inside word "+text.getText());
        sendKeys(ime,".","t","e","h","SPACE",",");
        check("old the.teh ,!".contentEquals(text.getText()),"keep manual space "+text.getText());
        sendKeys(ime,"H","e","l","l","o");
        sendKeys(ime,"DEL_LEFT:2");
        check("old the.teh ,Hel!".contentEquals(text.getText()),"literal cut "+text.getText());
        sendKeys(ime,DeleteSwipe.RESTORE);
        check("old the.teh ,Hello!".contentEquals(text.getText()),"literal restore "+text.getText());
        ui(new Runnable() { public void run() {
            text.setText("🐖 old!"); text.setSelection(3,6);
        }});
        settle();
        sendKeys(ime,"p","i","g");
        check("🐖 pig!".contentEquals(text.getText()),"literal overwrites selection once");
        pickEnglish(ime,"🐖");
        check("🐖 🐖!".contentEquals(text.getText()) && text.getSelectionStart()==5,
                "emoji preserves both neighbours and has no space");
        sendKeys(ime,"p","l","u","s");
        pickEnglish(ime,"+");
        check("🐖 🐖+!".contentEquals(text.getText()),"symbol no space");
        sendKeys(ime,"h","e","l");
        pickEnglish(ime,"hello");
        check("🐖 🐖+hello !".contentEquals(text.getText()),"suffix only once");
        sendKeys(ime,"t","e","h");
        ui(new Runnable() { public void run() { dispatch(ime,"onTool","mode:qwerty"); }});
        settle();
        check("🐖 🐖+hello teh!".contentEquals(text.getText()),"switch keeps typo");
    }

    private void relocation(final InputMethodService ime,final android.widget.EditText text,SharedPreferences prefs,
                            java.util.List<String> methods,java.util.List<String> sequences,int count) {
        board=(View)get(ime,"view");
        range(text,prefs);
        for (int i=0;i<count;i++) {
            final String mode=methods.get(i),keys=sequences.get(i);
            ui(new Runnable() { public void run() { dispatch(ime,"onTool","mode:"+mode); }});
            settle();
            final boolean nine=i==2;
            boolean english=i==1,external=i>=6,expression=i==5;
            String draft=english ? "enWord" : expression ? "toolCode" : "input";
            for (int action=0;action<4;action++) for (int side=0;side<2;side++) {
                check(prefs.edit().putInt(CompositionExit.MOVE,action).commit(),"set reposition option");
                ui(new Runnable() { public void run() {
                    dispatch(ime,"onKey","CLEAR");
                    text.setText("ABCD"); text.setSelection(2);
                }});
                settle();
                ui(new Runnable() { public void run() {
                    for (char k:keys.toCharArray()) dispatch(ime,"onKey",nine ? "T"+k : String.valueOf(k));
                }});
                settle();
                String label=mode+" "+action+"/"+side;
                LanguageSession other=external ? (LanguageSession)get(ime,"extension") : null;
                String display="",first="你好",raw=keys,prefix="",pending=keys;
                if (external) {
                    check(other!=null,"language active "+label);
                    for (int j=0;j<40 && other.loading;j++) settle();
                    check(!other.loading,"language ready "+label);
                    display=other.display();
                    first=other.result.words.isEmpty()?display:other.result.words.get(0);
                } else if (english || i==4 || expression) {
                    if (english) display=keys;
                    String list=expression ? "toolValues":"simple";
                    for (int j=0;j<35 && ((java.util.List<?>)get(ime,list)).isEmpty();j++) settle();
                    java.util.List<?> words=(java.util.List<?>)get(ime,list);
                    first=words.isEmpty()?keys:words.get(0).toString();
                } else {
                    for (int j=0;j<35 && !keys.equals(get(ime,"candsFor"));j++) settle();
                    if (i==3 || nine) {
                        selectPrefix(ime,nine);
                        pending=(String)get(ime,draft);
                        for (int j=0;j<35 && !pending.equals(get(ime,"candsFor"));j++) settle();
                        if (!nine) { prefix="你"; first="好"; raw="hao"; }
                    }
                }
                check(pending.equals(external ? other.raw : get(ime,draft))
                                && ("AB"+display+"CD").contentEquals(text.getText()),
                        "draft before tap "+label+" "+text.getText());
                String insert=english ? keys : action==CompositionExit.KEEP ? "" : CompositionExit.resolve(action,prefix,raw,first);
                int tap=side==0 ? 1 : 3+display.length();
                moveCursor(text,tap,side==0);
                boolean keep=!english && action==CompositionExit.KEEP;
                int target=side==0 ? 1 : 3+insert.length();
                String result="AB"+insert+"CD";
                if (keep && !display.isEmpty()) {
                    result=result.substring(0,target)+display+result.substring(target);
                    target+=display.length();
                }
                for (int j=0;j<15 && !result.contentEquals(text.getText());j++) settle();
                String got=external ? other.raw : (String)get(ime,draft);
                check(result.contentEquals(text.getText()) && text.getSelectionStart()==target
                        && text.getSelectionEnd()==target && (keep ? pending : "").equals(got),
                        "tap "+label+" expected "+result+"@"+target+" got "+text.getText()
                        +"@"+text.getSelectionEnd()+" draft="+got);
                if (keep && i<2) {
                    ui(new Runnable() { public void run() { dispatch(ime,"onKey","a"); }});
                    settle();
                    check((keys+"a").equals(get(ime,draft)),"continue composing "+label);
                }
            }
            if (english) {
                // The last outside tap retired the live word. Start another
                // at the original test site to exercise real inner carets.
                ui(new Runnable() { public void run() {
                    text.setText("ABCD"); text.setSelection(3);
                }});
                settle();
                ui(new Runnable() { public void run() {
                    for (char k:keys.toCharArray()) dispatch(ime,"onKey",String.valueOf(k));
                }});
                settle();
                check(keys.equals(get(ime,"enWord")),"English anchor before inside taps");
            }
            if (english || external) {
                LanguageSession active=external ? (LanguageSession)get(ime,"extension") : null;
                String display=external ? active.display() : (String)get(ime,"enWord");
                int from=text.getSelectionEnd()-display.length();
                if (display.length()>1) {
                    moveCursor(text,from+1,true);
                    check(text.getSelectionStart()==from+1 && text.getSelectionEnd()==from+1
                                    && (Integer)(external?get(active,"caret"):get(ime,"enCur"))==1,
                            "move inside the word "+mode+" @"+text.getSelectionStart()+".."+text.getSelectionEnd());
                    // Two independent single taps. A double tap selects the
                    // whole word and intentionally ends mirrored composition.
                    SystemClock.sleep(android.view.ViewConfiguration.getDoubleTapTimeout());
                    moveCursor(text,from+display.length(),true);
                    check(text.getSelectionStart()==from+display.length() && text.getSelectionStart()==text.getSelectionEnd()
                                    && display.equals(external?active.display():get(ime,"enWord"))
                                    && (Integer)(external?get(active,"caret"):get(ime,"enCur"))==-1,
                            "return to end of the same word "+mode+" @"+text.getSelectionStart()+".."+text.getSelectionEnd()
                                    +" draft="+(external?active.display():get(ime,"enWord")));
                    if (english) {
                        moveCursor(text,from+1,false);
                        check((Integer)get(ime,"enCur")==1,"tap again inside "+get(ime,"enWord"));
                        ui(new Runnable() { public void run() { dispatch(ime,"onKey","x"); }});
                        settle();
                        String updated=display.charAt(0)+"x"+display.substring(1);
                        check(("ABC"+updated+"D").contentEquals(text.getText()) && updated.equals(get(ime,"enWord"))
                                && text.getSelectionEnd()==from+2,"insert within active word "+text.getText()+" @"+text.getSelectionEnd());
                        moveCursor(text,from+display.length()+1,true);
                        check(updated.equals(get(ime,"enWord")) && text.getSelectionEnd()==from+updated.length()
                                && (Integer)get(ime,"enCur")==-1,"tap end after insertion "+text.getText()+" @"+text.getSelectionEnd()
                                        +" draft="+get(ime,"enWord")+" cur="+get(ime,"enCur"));
                        ui(new Runnable() { public void run() { dispatch(ime,"onKey","z"); }});
                        settle();
                        check(("ABC"+updated+"zD").contentEquals(text.getText()),
                                "resume typing at end of word "+text.getText()+" draft="+get(ime,"enWord"));
                        ui(new Runnable() { public void run() { text.setSelection(2,5); }});
                        settle();
                        check(text.getSelectionStart()==2 && text.getSelectionEnd()==5
                                && "".equals(get(ime,"enWord")) && ("ABC"+updated+"zD").contentEquals(text.getText()),
                                "text selection preserves the span as plain text without a duplicate");
                        ui(new Runnable() { public void run() { dispatch(ime,"onKey","r"); }});
                        settle();
                        check(("ABr"+updated.substring(2)+"zD").contentEquals(text.getText()),
                                "replace only the active selection "+text.getText());
                    }
                }
            }
        }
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

    // The fast frame can contain the same text as a lower-ranked completion.
    // Wait for a visible slot on the first page, then check it and tap in
    // the same main-loop turn. A timeout still fails the original rank check.
    private void awaitNinePage(final InputMethodService ime, final String sentence) {
        final boolean[] ready = {false};
        for (int i=0; i<60 && !ready[0]; i++) {
            settle();
            ui(new Runnable() { public void run() {
                java.util.List<?> bar=(java.util.List<?>)get(get(ime,"view"),"candidates");
                int at=bar.indexOf(sentence);
                ready[0]=at>=0 && at<5 && get(ime,"input").equals(get(ime,"candsFor"));
            }});
        }
        check(ready[0], "nine-key sentence did not reach the first five visible slots");
    }

    // Send all digits in one main-loop turn. Check the displayed slots, so
    // English, symbol and emoji insertions cannot hide a wrong commit index.
    private void nineSentence(final InputMethodService ime,final android.widget.EditText text) {
        final String code="6767445", expected="你什么时候回来";
        for (int i=0;i<100;i++) {
            Object engine=DecoderResources.chinese();
            if (engine!=null && get(engine,"nineInitials")!=null) break;
            settle();
        }
        check(DecoderResources.chinese()!=null && get(DecoderResources.chinese(),"nineInitials")!=null,"nine-key model ready");
        ui(new Runnable() { public void run() {
            check(text.length()==0,"blank test field");
            for (char digit:code.toCharArray()) dispatch(ime,"onKey","T"+digit);
        }});
        awaitNinePage(ime,expected);
        ui(new Runnable() { public void run() {
            java.util.List<?> bar=(java.util.List<?>)get(get(ime,"view"),"candidates");
            int index=bar.indexOf(expected);
            check(code.equals(get(ime,"input")) && index>=0 && index<5,"displayed nine-key sentence "+bar);
            ((ShurufaIME)ime).onCandidate(index);
        }});
        settle();
        check(expected.contentEquals(text.getText()) && text.getSelectionStart()==expected.length()
                && android.view.inputmethod.BaseInputConnection.getComposingSpanStart(text.getText())<0
                && "".equals(get(ime,"input")),"committed once with no remaining input");

        final Object view=get(ime,"view");
        final String reply="我已经在回家的路上了", digits="9959453575";
        ui(new Runnable() { public void run() {
            for (char digit:digits.toCharArray()) dispatch(ime,"onKey","T"+digit);
        }});
        for (final String word:new String[]{"我",reply}) {
            awaitNinePage(ime,reply);
            ui(new Runnable() { public void run() {
                java.util.List<?> bar=(java.util.List<?>)get(view,"candidates");
                int index=bar.indexOf(word);
                check(index>=0 && index<(word.equals(reply) ? 5 : 9),"contextual nine-key choices "+bar);
                ((ShurufaIME)ime).onCandidate(index);
            }});
            settle();
            if (!word.equals(reply)) {
                check(expected.contentEquals(text.getText()) && word.equals(get(ime,"pendingLocal"))
                        && digits.substring(1).equals(get(ime,"input")),"nine-key prefix split after a reply");
                sendKeys(ime,"DEL");
                check(digits.equals(get(ime,"input")) && "".equals(get(ime,"pendingLocal")),
                        "undo on a contextual nine-key reply");
            }
        }
        check((expected+reply).contentEquals(text.getText()) && "".equals(get(ime,"input")),
                "contextual nine-key sentence committed once");

        // The ordinary first screen can change with context. An exact
        // reading must still allow a less frequent character to be chosen.
        ui(new Runnable() { public void run() {
            for (char digit:"736".toCharArray()) dispatch(ime,"onKey","T"+digit);
        }});
        settle();
        ui(new Runnable() { public void run() { dispatch(ime,"onTool","expand"); }});
        for (int i=0;i<60;i++) {
            settle();
            if (((java.util.List<?>)get(view,"moreLabels")).contains("ren")) break;
        }
        ui(new Runnable() { public void run() {
            java.util.List<?> labels=(java.util.List<?>)get(view,"moreLabels");
            int index=labels.indexOf("ren");
            check(index>0 && labels.contains("pen"),"nine-key complete readings "+labels);
            dispatch(ime,"onTool","moretab:"+index);
            java.util.List<?> row=(java.util.List<?>)((java.util.List<?>)get(view,"moreItems")).get(index);
            int rare=row.indexOf("紝");
            check(row.contains("仁") && !row.contains("盆") && rare>=0,"exact reading choices");
            dispatch(ime,"onTool","more:"+index+":"+rare);
        }});
        settle();
        check((expected+reply+"紝").contentEquals(text.getText()) && "".equals(get(ime,"input")),
                "nine-key rare selection commits once after a sentence");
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
        final String writing=args.getString("handwriting","");
        final boolean ink="hand".equals(writing) || "fullhand".equals(writing);
        final boolean edges=ink || "yes".equals(args.getString("edges"));
        final boolean coldNine="yes".equals(args.getString("nine"));
        String[] delays={KeyboardLayout.delayKey("hand"),KeyboardLayout.delayKey("fullhand")};
        String dictionary=InputChoices.key("en",InputChoices.DICTIONARY);
        Intent home=new Intent().setClassName(c,"com.shurufa.ime.SettingsActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK);
        try {
            check(InputChoices.enabled(prefs,"english") && InputChoices.activate(prefs,"qwerty"),"two keyboards");
            check(prefs.edit().putBoolean(dictionary,true).commit(),"enable English suggestions");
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
                check(InputChoices.activate(prefs,ink ? writing : coldNine ? "t9" : methods.get(mode)),"choose keyboard "+mode);
                editor=startActivitySync(home);
                settle();
                click("section.typing");
                if ("yes".equals(args.getString("realtime"))) gestureSettings(prefs);
                if ("yes".equals(args.getString("literal"))) {
                    check(prefs.getBoolean(CompositionExit.UNDO_PICK,true),"undo enabled by default");
                    toggleGesture(CompositionExit.UNDO_PICK);
                    check(!prefs.getBoolean(CompositionExit.UNDO_PICK,true),"disable undo from UI");
                    toggleGesture(CompositionExit.UNDO_PICK);
                    check(prefs.getBoolean(CompositionExit.UNDO_PICK,false),"enable undo from UI");
                }
                String setting=which==0?CompositionExit.SWITCH:CompositionExit.HIDE;
                if (which<2 && mode==0 && !coldNine && !ink) {
                    click(setting);
                    dialog(CompositionExit.LABELS[i]);
                } else prefs.edit().putInt(setting,i).commit();
                check(prefs.getInt(setting,-1)==i,"exit choice saved");
                ui(new Runnable() { public void run() { editor.onBackPressed(); } });
                settle();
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
                if ("yes".equals(args.getString("literal"))) { literal(ime,text,prefs); return; }
                if (ink) { handwriting(ime,text,writing.equals("fullhand")); return; }
                if (coldNine) { nineSentence(ime,text); return; }
                if ("yes".equals(args.getString("deletion"))) {
                    deletion(ime,text,prefs);
                    return;
                }
                if ("yes".equals(args.getString("realtime"))) {
                    relocation(ime,text,prefs,methods,sequences,extra);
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
                    check(typed.equals(get(ime,"enWord")) && text.getText().toString().equals(prefix+typed)
                            && android.view.inputmethod.BaseInputConnection.getComposingSpanStart(text.getText())==-1,
                            "English already present without a composing span");
                    expected=prefix+typed;
                } else {
                    for (int retry=0;retry<35 && !typed.equals(get(ime,"candsFor"));retry++) settle();
                    check(typed.equals(get(ime,"input")) && text.length()==0,"pending only");
                }
                if (which==2) sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
                else if (!shortcut) {
                    ui(new Runnable() { public void run() { dispatch(ime,"onTool",tool); }});
                }
                // A first switch may queue the conversion before the Chinese
                // decoder is loaded. Do not delay the switch itself or relax
                // the normal exit deadline once the decoder is available.
                if (mode==0 && which==0 && i==0) ChineseAssets.awaitDecoder();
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
            for (String k:new String[]{CompositionExit.SWITCH,CompositionExit.HIDE,CompositionExit.MOVE,DeleteSwipe.SENSITIVITY}) {
                if (old.containsKey(k)) rollback.putInt(k,(Integer)old.get(k));
                else rollback.remove(k);
            }
            for (String k:new String[]{CompositionExit.UNDO_PICK,DeleteSwipe.ENABLED,DeleteSwipe.SWIPE_LEFT,DeleteSwipe.SWIPE_RIGHT,DeleteSwipe.SWIPE_UP,
                    "zh_en_cand","habit_adapt"}) {
                if (old.containsKey(k)) rollback.putBoolean(k,(Boolean)old.get(k));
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
            check(get(editor,"tab")==SettingsTab.INPUT && "en".equals(get(editor,"language")),"English resources");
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
            click("section.about");
            toggleNews();
            check(!prefs.getBoolean(enabled,true),"muted");
            prefs.edit().putInt(seen,version-1).commit();
            editor=startActivitySync(home);
            settle();
            check(editor.getWindow().getDecorView().findViewWithTag("news.card")==null &&
                    prefs.getInt(seen,0)==version,"mute update");
            click("section.about");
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
            else if ("yes".equals(args.getString("literal")) || "yes".equals(args.getString("exits")) || "yes".equals(args.getString("deletion"))
                    || "yes".equals(args.getString("realtime")) || "yes".equals(args.getString("nine"))
                    || args.containsKey("handwriting")) exits(c,prefs);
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
