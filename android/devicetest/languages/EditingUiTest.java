package com.shurufa.ime;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.graphics.RectF;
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
        Intent intent=new Intent().setClassName(target,"com.shurufa.ime.KeyboardSizeActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra("edit_layout","qwerty").putExtra("keyboard_layout",true);
        editor=startActivitySync(intent);
        settle();
        board=(View)get(get(editor,"trial"),"keys");
        check(board.getWidth()>0 && board.getHeight()>0 && board.isShown(),"visible canvas");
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
            open(c);
            exercise(prefs);
            settings(c,prefs);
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
