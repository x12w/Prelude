package com.shurufa.ime;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.StaticLayout;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.SurroundingText;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Synthetic touches on the real view, including overlapped thumbs and
 * candidates on vertically offset windows. Run on an isolated API 31+ AVD. */
public final class WindowUiTest extends Instrumentation implements KeyboardView.Listener {
    private Bundle options;
    private KeyboardView board;
    private KeyboardSplit.Windows area;
    private final List<String> emitted=new ArrayList<>();
    private int picked=-1, checks, moved;
    private Throwable error;
    private Activity activity;
    private FloatingPreview preview;
    private boolean composing;

    public void onKey(String code) { emitted.add(code); }
    public void onCandidate(int i) { picked=i; }
    public void onTool(String tool) { emitted.add("tool:"+tool); }
    public void onClip(int index) {}
    public void onStrokes(List<float[]> strokes,float size) {}
    public float[] keyPrior() { return null; }
    public void onComposeTap(int i) {}
    public void onCursorMove(int n) { moved+=n; }
    public boolean hasDraft() { return composing; }
    public boolean canUndoDelete() { return true; }
    @Override public DeletePreview.Source beginDeletePreview(boolean restore) {
        DeletePreview.Source base=DeletePreview.text("","你🧑🏽‍💻好",-1,0);
        return restore ? DeletePreview.recovery(base,DeletePreview.line("你🧑🏽‍💻好呀",-1,1)) : base;
    }

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        options=args==null ? new Bundle() : args;
        start();
    }

    private void check(boolean ok,String reason) {
        if (!ok) throw new AssertionError(reason);
        checks++;
    }

    private void ui(final Runnable op) {
        runOnMainSync(new Runnable() {
            @Override public void run() {
                try { op.run(); } catch (Throwable failure) { error=failure; }
            }
        });
        if (error!=null) throw new AssertionError(error);
    }

    private static Object get(Object owner,String name) {
        try {
            Field f=owner.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(owner);
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    private byte[] asset(String file) throws Exception {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try (InputStream in=getContext().getAssets().open(file)) {
            byte[] buf=new byte[8192];
            int n;
            while ((n=in.read(buf))>0) out.write(buf,0,n);
        }
        return out.toByteArray();
    }

    private void languages() throws Exception {
        // Read only the test APK's staged fixtures. Do not install updates or
        // replace the user's list of keyboard modes in preferences.
        org.json.JSONObject envelope=new org.json.JSONObject(LanguageArchive.utf8(asset("manifest.json")));
        org.json.JSONObject payload=new org.json.JSONObject(LanguageArchive.utf8(
                android.util.Base64.decode(envelope.getString("payload"),android.util.Base64.DEFAULT)));
        org.json.JSONArray packs=payload.getJSONArray("packs");
        for (int i=0;i<packs.length();i++) {
            org.json.JSONObject pack=packs.getJSONObject(i);
            String code=pack.getString("code"), sha=pack.getString("sha256");
            LanguageArchive data=new LanguageArchive(code,pack.getInt("version"),sha,asset(sha+".plp"));
            LanguageProfile.register(code,data.profiles);
        }
        for (String code:LanguageProfile.FIRST) check(!LanguageProfile.forCode(code).isEmpty(),"fixture "+code);
    }

    private void place(String mode,boolean free,boolean right) {
        board.switchTo(mode);
        board.hidePanel();
        int w=1464,h=672;
        float row=free ? 72 : 94;
        int body=board.heightFor(row)-96;
        area=new KeyboardSplit.Windows(board.splitLayout(w,0),w,h,2,body,84,free ? 52 : 0,
                right,.62f,.20f,.35f,.86f);
        board.setFloating(true,row,area);
        board.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));
        board.layout(0,0,w,h);
    }

    private void event(int action,float x,float y) {
        long now=SystemClock.uptimeMillis();
        MotionEvent e=MotionEvent.obtain(now,now,action,x,y,0);
        try { board.onTouchEvent(e); } finally { e.recycle(); }
    }

    private void tap(float x,float y) {
        event(MotionEvent.ACTION_DOWN,x,y);
        event(MotionEvent.ACTION_UP,x,y);
    }

    private void swipe(float x,float y,float delta) {
        event(MotionEvent.ACTION_DOWN,x,y);
        for (int i=1;i<=4;i++) event(MotionEvent.ACTION_MOVE,x+delta*i/4,y);
        event(MotionEvent.ACTION_UP,x+delta,y);
    }

    private void simultaneous(RectF a,RectF b) {
        MotionEvent.PointerProperties[] prop=new MotionEvent.PointerProperties[2];
        MotionEvent.PointerCoords[] coord=new MotionEvent.PointerCoords[2];
        for (int i=0;i<2;i++) {
            prop[i]=new MotionEvent.PointerProperties();
            prop[i].id=i;
            prop[i].toolType=MotionEvent.TOOL_TYPE_FINGER;
            coord[i]=new MotionEvent.PointerCoords();
            coord[i].x=(i==0 ? a : b).centerX();
            coord[i].y=(i==0 ? a : b).centerY();
            coord[i].pressure=1;
        }
        long t=SystemClock.uptimeMillis();
        for (int action:new int[]{MotionEvent.ACTION_DOWN,MotionEvent.ACTION_POINTER_DOWN|256,
                MotionEvent.ACTION_POINTER_UP|256,MotionEvent.ACTION_UP}) {
            boolean one=action==MotionEvent.ACTION_DOWN || action==MotionEvent.ACTION_UP;
            MotionEvent e=MotionEvent.obtain(t,t,action,one?1:2,prop,coord,0,0,1,1,0,0,0,0);
            try { board.onTouchEvent(e); } finally { e.recycle(); }
        }
    }

    private RectF key(String id) {
        return (RectF)get(((Map<?,?>)get(board,"keys")).get(id),"rect");
    }

    private void symbolKey(String id,int gesture,String expected) {
        RectF r=key(id);
        float x=r.centerX(), y=r.centerY();
        emitted.clear();
        event(MotionEvent.ACTION_DOWN,x,y);
        if (gesture==KeyboardSymbols.UP) {
            y-=r.height()*.85f;
            event(MotionEvent.ACTION_MOVE,x,y);
        } else if (gesture==KeyboardSymbols.HOLD) {
            Runnable press=(Runnable)get(board,"longPress");
            ((android.os.Handler)get(board,"handler")).removeCallbacks(press);
            press.run();
        }
        event(MotionEvent.ACTION_UP,x,y);
        check(emitted.equals(Collections.singletonList(expected)),id+" gesture "+gesture+" expected "+expected+" got "+emitted);
    }

    private void panelKey(int index,String expected) {
        RectF cell=(RectF)((List<?>)get(board,"symRects")).get(index);
        emitted.clear();
        tap(cell.centerX(),cell.centerY());
        check(emitted.equals(Collections.singletonList(expected)),"symbol panel "+index+" expected "+expected+" got "+emitted);
    }

    private void symbols() {
        board=new KeyboardView(getTargetContext(),this);
        board.setTrial();
        board.setFeedback(0,0,false);
        KeyboardLayout zh=new KeyboardLayout("qwerty");
        zh.symbols.apply(KeyboardSymbols.WECHAT);
        board.showDraft(zh);
        int w=780,h=board.heightFor(52*board.getResources().getDisplayMetrics().density);
        Bitmap image=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        try {
            Canvas c=new Canvas(image);
            board.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));
            board.layout(0,0,w,h);
            board.draw(c);
            symbolKey("d",KeyboardSymbols.UP,"：");
            symbolKey("g",KeyboardSymbols.HOLD,"（");
            symbolKey("z",KeyboardSymbols.UP,"@");
            zh.symbols.apply(KeyboardSymbols.GBOARD);
            board.showDraft(zh);
            symbolKey("COMMA",KeyboardSymbols.TAP,"，");
            symbolKey("DOT",KeyboardSymbols.TAP,"。");
            symbolKey("n",KeyboardSymbols.HOLD,"！");
            symbolKey("m",KeyboardSymbols.UP,"？");
            zh.symbols.set("DOT",KeyboardSymbols.TAP,".");
            board.showDraft(zh);
            symbolKey("DOT",KeyboardSymbols.TAP,".");
            board.switchTo("english");
            symbolKey("COMMA",KeyboardSymbols.TAP,",");
            symbolKey("DOT",KeyboardSymbols.TAP,".");
            board.showSymbols();
            board.draw(c);
            panelKey(0,",");
            panelKey(6,"'");
            panelKey(12,"^");
            RectF latin=(RectF)((List<?>)get(board,"symTabRects")).get(3);
            tap(latin.centerX(),latin.centerY());
            check((Integer)get(board,"symTab")==3,"explicit English symbols available");
            board.hidePanel();
            board.switchTo("qwerty");
            board.showSymbols();
            board.draw(c);
            check((Integer)get(board,"symTab")==0,"Chinese keyboard does not inherit English tab");
            panelKey(0,"，");
            panelKey(4,"、");
            panelKey(12,"^");
            for (int tab:new int[]{4,1,3}) {
                RectF button=(RectF)((List<?>)get(board,"symTabRects")).get(tab);
                tap(button.centerX(),button.centerY());
                board.draw(c);
                panelKey(tab==1 ? 18 : tab==4 ? 5 : 12,"^");
            }
            RectF start=(RectF)((List<?>)get(board,"symRects")).get(9);
            event(MotionEvent.ACTION_DOWN,start.centerX(),start.centerY());
            event(MotionEvent.ACTION_MOVE,start.centerX(),start.centerY()-h);
            event(MotionEvent.ACTION_UP,start.centerX(),start.centerY()-h);
            board.draw(c);
            panelKey(30,"`");
            panelKey(31,"~");
            tap(latin.centerX(),latin.centerY());
            board.draw(c);
            panelKey(0,",");
            panelKey(6,"LIT:'");
            board.hidePanel();
            zh.symbols.apply(KeyboardSymbols.LATIN);
            board.showDraft(zh);
            board.showCommonSymbols();
            board.draw(c);
            panelKey(0,",");
            panelKey(12,"^");
            RectF cn=(RectF)((List<?>)get(board,"symTabRects")).get(2);
            tap(cn.centerX(),cn.centerY());
            board.draw(c);
            panelKey(0,"，");
            board.hidePanel();
            board.switchTo("english");
            board.showSymbols();
            board.draw(c);
            check((Integer)get(board,"symTab")==0,"English keyboard does not inherit Chinese tab");
            panelKey(0,",");
        } finally {
            board.cancelTouch();
            emitted.clear();
            image.recycle();
        }
    }

    private void deleteGestures(float x,float y,String label) {
        float dp=board.getResources().getDisplayMetrics().density;
        emitted.clear();
        event(MotionEvent.ACTION_DOWN,x,y);
        check(emitted.isEmpty(),label+" down does not delete");
        event(MotionEvent.ACTION_UP,x,y);
        check(emitted.equals(Collections.singletonList("DEL")),label+" tap "+emitted);
        emitted.clear();
        event(MotionEvent.ACTION_DOWN,x,y);
        event(MotionEvent.ACTION_MOVE,x,y-60*dp);
        check(emitted.isEmpty(),label+" preview is non-destructive");
        event(MotionEvent.ACTION_CANCEL,x,y-60*dp);
        check(emitted.isEmpty(),label+" cancelled clear");
        event(MotionEvent.ACTION_DOWN,x,y);
        event(MotionEvent.ACTION_MOVE,x,y-60*dp);
        event(MotionEvent.ACTION_UP,x,y);
        check(emitted.isEmpty(),label+" return to cancel");
        event(MotionEvent.ACTION_DOWN,x,y);
        event(MotionEvent.ACTION_UP,x,y-60*dp);
        check(emitted.equals(Collections.singletonList("DEL_ALL")),label+" up "+emitted);
        emitted.clear();
        swipe(x,y,-54*dp);
        check(emitted.equals(Collections.singletonList("DEL_LEFT:3")),label+" distance "+emitted);
        emitted.clear();
        swipe(x,y,12*dp);
        check(emitted.equals(Collections.singletonList("DEL_RESTORE")),label+" edge restore "+emitted);
        emitted.clear();
        event(MotionEvent.ACTION_DOWN,x,y);
        event(MotionEvent.ACTION_MOVE,x-85*dp,y);
        DeletePreview.Frame frame=(DeletePreview.Frame)get(board,"deleteFrame");
        check(frame!=null && frame.count==3 && frame.line.text.isEmpty(),label+" bounded live range");
        event(MotionEvent.ACTION_MOVE,x-67*dp,y);
        frame=(DeletePreview.Frame)get(board,"deleteFrame");
        check(frame!=null && frame.count==2 && frame.line.text.equals("你"),label+" retract one");
        event(MotionEvent.ACTION_MOVE,x-49*dp,y);
        frame=(DeletePreview.Frame)get(board,"deleteFrame");
        check(frame!=null && frame.count==1 && frame.line.text.equals("你🧑🏽‍💻"),label+" retract emoji");
        event(MotionEvent.ACTION_CANCEL,x-49*dp,y);
        check(emitted.isEmpty() && get(board,"deleteFrame")==null && get(board,"deleteSource")==null,
                label+" no preview retained");
        composing=true;
        event(MotionEvent.ACTION_DOWN,x,y);
        composing=false; // recognition or language conversion finished under the thumb
        event(MotionEvent.ACTION_UP,x,y-60*dp);
        check(emitted.isEmpty(),label+" never retarget a draft swipe to the field");
    }

    private void panelDelete(Canvas canvas,String keys) {
        board.draw(canvas);
        for (Object cell:(List<?>)get(board,keys)) if ("DEL".equals(get(cell,"code"))) {
            RectF r=(RectF)get(cell,"rect");
            deleteGestures(r.centerX(),r.centerY(),keys);
            if ("numberPad".equals(keys)) {
                float dy=50*board.getResources().getDisplayMetrics().density;
                event(MotionEvent.ACTION_DOWN,r.centerX(),r.centerY());
                event(MotionEvent.ACTION_MOVE,r.centerX(),r.centerY()-dy);
                board.draw(canvas);
                RectF hint=(RectF)get(board,"deleteHint");
                check(Math.abs(hint.centerY()-(Float)get(board,"barH")/2)<1 && hint.top>0,
                        "first-row clear preview stays centred in its own strip");
                event(MotionEvent.ACTION_CANCEL,r.centerX(),r.centerY()-dy);
                check(emitted.isEmpty(),"rendered clear preview remains cancellable");
            }
            return;
        }
        throw new AssertionError("no backspace in "+keys);
    }

    private void portraitDeletion() {
        board=new KeyboardView(getTargetContext(),this);
        board.setFeedback(0,0,false);
        int w=720,h=board.heightFor(52*board.getResources().getDisplayMetrics().density);
        Bitmap image=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        Canvas c=new Canvas(image);
        try {
            for (String mode:KeyboardLayout.modes()) {
                board.switchTo(mode);
                board.hidePanel();
                board.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));
                board.layout(0,0,w,h);
                board.draw(c);
                RectF rect=key("DEL");
                deleteGestures(rect.centerX(),rect.centerY(),mode);
            }
            board.switchTo("qwerty");
            board.draw(c);
            simultaneous(key("q"),key("DEL"));
            simultaneous(key("DEL"),key("p"));
            check(emitted.equals(java.util.Arrays.asList("q","DEL","DEL","p")),"rolling thumbs "+emitted);
            emitted.clear();
            RectF r=key("DEL");
            event(MotionEvent.ACTION_DOWN,r.centerX(),r.centerY());
            Runnable repeat=(Runnable)get(board,"repeat");
            android.os.Handler timer=(android.os.Handler)get(board,"handler");
            timer.removeCallbacks(repeat);
            repeat.run();
            event(MotionEvent.ACTION_MOVE,r.centerX()+2,r.centerY()-1);
            if (android.os.Build.VERSION.SDK_INT>=29)
                check(timer.hasCallbacks(repeat),"minor finger movement keeps the hold timer alive");
            timer.removeCallbacks(repeat);
            repeat.run();
            event(MotionEvent.ACTION_MOVE,r.centerX(),r.centerY()-95);
            if (android.os.Build.VERSION.SDK_INT>=29)
                check(!timer.hasCallbacks(repeat),"dragging away stops the hold timer");
            event(MotionEvent.ACTION_UP,r.centerX(),r.centerY()-95);
            check(emitted.equals(java.util.Arrays.asList("DEL","DEL_REPEAT")),"repeat has no extra release action");
            board.showNumbers(); panelDelete(c,"numberPad");
            board.showSymbols(); panelDelete(c,"symBottom");
            board.showEmoji(); board.draw(c);
            float bottom=(Float)get(get(board,"expressions"),"gridBottom");
            deleteGestures(w*.76f,(h+bottom)*.5f,"emoji");
        } finally {
            board.cancelTouch();
            image.recycle();
        }
    }

    private void keys(String mode) {
        KeyboardLayout layout=(KeyboardLayout)get(board,"keyboard");
        check(layout.splitCapable(),"eligible "+mode);
        for (String id:area.layout.page.cells.keySet()) {
            RectF r=key(id);
            check(r.width()>0 && r.height()>0 && area.inKeys(r.centerX(),r.centerY()),"visible "+mode+" "+id);
            String code=(String)get(((Map<?,?>)get(board,"keys")).get(id),"code");
            emitted.clear();
            tap(r.centerX(),r.centerY());
            check(emitted.equals(Collections.singletonList(code)),"key "+id+" "+mode+" "+emitted);
        }
        emitted.clear();
        tap(area.width*.5f,area.height*.75f);
        check(emitted.isEmpty(),"empty centre");
        RectF del=key("DEL");
        deleteGestures(del.centerX(),del.centerY(),"split "+mode);
        if (mode.equals("qwerty")) {
            simultaneous(key("q"),key("p"));
            simultaneous(key("y"),key("t"));
            check(emitted.equals(java.util.Arrays.asList("q","p","y","t")),"overlap "+emitted);
            for (String id:new String[]{"SPACE",KeyboardSplit.RIGHT_SPACE}) {
                moved=0; emitted.clear();
                RectF space=key(id);
                swipe(space.centerX(),space.centerY(),-92);
                check(emitted.isEmpty() && moved<0,"swipe "+id);
            }
        }
    }

    private void candidates(Bitmap bitmap) {
        List<String> words=new ArrayList<>();
        Collections.addAll(words,"候选","切换","今天","在","明天见","继续","候选窗口","都","可以","🙂","我们",
                "海边","下午","咖啡","怎么","喜欢","什么","超出一侧可见宽度的长句子也应可选择","末尾");
        board.setState("hou'xuan",words,Collections.<String>emptyList());
        Canvas c=new Canvas(bitmap);
        board.draw(c);
        check(bitmap.getPixel(area.width/2,area.barY(false)+52)==0 &&
                bitmap.getPixel(area.width/2,area.keysY(true)+82)==0,"transparent middle");
        float scroll=0;
        for (int n=0;n<10;n++) {
            int first=-1,last=-1;
            boolean hitLeft=false,hitRight=false;
            List<?> rows=(List<?>)get(board,"candRects");
            float edge=(Float)get(board,"candListRight");
            for (int i=0;i<rows.size();i++) {
                RectF rect=(RectF)rows.get(i);
                if (rect.isEmpty() || rect.centerX()<0 || rect.centerX()>=edge) continue;
                check(rect.right<=area.pane+.1f || rect.left>=area.pane-.1f,"no clipped junction "+i);
                if (first<0) first=i;
                check(last<0 || i==last+1,"sequential indices");
                last=i;
                boolean right=rect.centerX()>=area.pane;
                if (right) hitRight=true; else hitLeft=true;
                picked=-1;
                tap(area.barOrigin(right)+rect.centerX(),area.barY(right)+rect.centerY());
                check(picked==i,"candidate "+i+" side="+right+" got="+picked);
            }
            check(first>=0 && hitLeft && hitRight,"both banks");
            boolean right=n%2==0;
            swipe(area.x(right)+area.pane*.44f,area.barY(right)+68,n<5 ? -115 : 115);
            board.draw(c);
            float next=(Float)get(board,"candScroll");
            check(Math.abs(next-(scroll+(n<5 ? 115 : -115)))<=.1f,"one shared offset "+scroll+" "+next);
            scroll=next;
        }
        check(scroll==0,"reverse gesture");
        expanded(bitmap,words);
        board.setState("",Collections.<String>emptyList());
        board.showToolsNow();
        board.draw(c);
        RectF[] tools=(RectF[])get(board,"toolRects");
        for (int i=0;i<tools.length;i++) if (!tools[i].isEmpty()) {
            RectF r=tools[i];
            boolean right=r.centerX()>=area.pane;
            emitted.clear();
            tap(area.barOrigin(right)+r.centerX(),area.barY(right)+r.centerY());
            check(emitted.equals(Collections.singletonList("tool:"+KeyboardTools.IDS[i])),"toolbar "+i);
        }
    }

    private void expanded(Bitmap image,List<String> words) {
        List<String> items=new ArrayList<>();
        for (int i=0;i<6;i++) items.addAll(words);
        RectF arrow=new RectF((RectF)get(board,"moreRect"));
        board.showMore(Collections.singletonList("全部"),Collections.singletonList(items),0);
        Canvas canvas=new Canvas(image);
        for (int n=0;n<=4;n++) {
            image.eraseColor(0);
            board.draw(canvas);
            check(!arrow.isEmpty() && arrow.equals(get(board,"moreRect")),"stable expand control");
            check(image.getPixel(area.width/2,area.keysY(false)+64)==0,"grid keeps middle transparent");
            float offset=(Float)get(board,"panelScroll");
            check(offset==Math.min(n,4-n)*106,"linked grid offset "+n+" "+offset);
            if (n==0) {
                RectF del=(RectF)get(board,"moreDel");
                deleteGestures(area.barOrigin(false)+del.centerX(),area.barY(false)+del.centerY(),"expanded");
            }
            List<?> cells=(List<?>)get(board,"moreCellRects");
            int mask=0;
            for (int i=0;i<cells.size();i++) {
                RectF cell=(RectF)cells.get(i);
                boolean right=cell.centerX()>=area.pane;
                check(cell.width()>0 && cell.left>=(right?area.pane:0)
                        && cell.right<=(right?2:1)*area.pane,"whole expanded cell "+i);
                float y=cell.centerY()-offset;
                if (y<2 || y>=area.keyHeight-2) continue;
                mask|=right ? 2 : 1;
                emitted.clear();
                tap(area.barOrigin(right)+cell.centerX(),area.keysY(right)+y);
                check(emitted.equals(Collections.singletonList("tool:more:0:"+i)),"expanded index "+i+" "+emitted);
            }
            check(mask==3,"expanded on both halves");
            if (n==4) break;
            boolean right=n%2==0;
            float x=area.x(right)+area.pane*.65f,y=area.keysY(right)+area.keyHeight*.5f;
            event(MotionEvent.ACTION_DOWN,x,y);
            for (int i=1;i<=4;i++) event(MotionEvent.ACTION_MOVE,x,y+(n<2?-26.5f:26.5f)*i);
            event(MotionEvent.ACTION_UP,x,y+(n<2?-106:106));
        }
        board.hidePanel();
    }

    private void splitOverride(String mode) {
        android.content.SharedPreferences prefs=getTargetContext().getSharedPreferences("settings",0);
        String key=KeyboardSplit.key(mode);
        String before=prefs.getString(key,null);
        boolean wasOn=prefs.getBoolean(KeyboardSplit.ENABLED,false);
        try {
            KeyboardLayout regular=KeyboardLayout.read(prefs,mode);
            String row=regular.profile!=null ? regular.profile.rows[0]
                    : "zhuyin".equals(mode) ? Bopomofo.ROWS[0] : KeyboardLayout.LINES[0];
            String first=row.substring(0,1),last=row.substring(row.length()-1);
            KeyboardLayout changed=KeyboardEdit.swap(regular,Collections.singletonList(first),Collections.singletonList(last));
            check(changed!=null,"swap split keys "+mode+" "+first+" "+last);
            if ("qwerty".equals(mode)) {
                changed=KeyboardEdit.addStrip(changed,true);
                check(changed!=null && SeparatorKey.place(changed,3),"add split-only keys");
            }
            check(changed!=null && KeyboardSplit.save(prefs,changed),"store split "+mode);
            prefs.edit().putBoolean(KeyboardSplit.ENABLED,true).apply();
            board.reloadSplit();
            for (int i=0;i<2;i++) {
                place(mode,i==1,i==1);
                check(key(first).centerX()>area.width/2 && key(last).centerX()<area.width/2,"split key sides "+mode);
                if ("qwerty".equals(mode))
                    check(key("SEP").width()>0 && key("D0").width()>0,"split-only separator and digits");
                keys(mode);
            }
            prefs.edit().putBoolean(KeyboardSplit.ENABLED,false).apply();
            board.reloadSplit();
            check(((KeyboardLayout)get(board,"keyboard")).cells.equals(regular.cells),"restore regular "+mode);
        } finally {
            prefs.edit().putString(key,before).putBoolean(KeyboardSplit.ENABLED,wasOn).apply();
            board.reloadSplit();
        }
    }

    private void boards() {
        Context ctx=getTargetContext();
        Configuration cfg=new Configuration(ctx.getResources().getConfiguration());
        cfg.orientation=Configuration.ORIENTATION_LANDSCAPE;
        cfg.screenWidthDp=732;
        cfg.screenHeightDp=336;
        cfg.densityDpi=320;
        board=new KeyboardView(ctx.createConfigurationContext(cfg),this);
        board.setFeedback(0,0,false);
        Bitmap image=Bitmap.createBitmap(1464,672,Bitmap.Config.ARGB_8888);
        try {
            for (String mode:KeyboardLayout.modes()) {
                KeyboardLayout layout=new KeyboardLayout(mode);
                if (!layout.splitCapable()) {
                    board.switchTo(mode);
                    check(!board.canSplit(),"exclude "+mode);
                    continue;
                }
                for (int i=0;i<3;i++) {
                    place(mode,i>0,i==2);
                    check(board.canSplit(),"landscape "+mode);
                    image.eraseColor(0);
                    board.draw(new Canvas(image));
                    keys(mode);
                    if (mode.equals("qwerty")) candidates(image);
                }
                splitOverride(mode);
            }
        } finally {
            board.cancelTouch();
            image.recycle();
        }
    }

    private final class Editor extends BaseInputConnection {
        final CountDownLatch started=new CountDownLatch(1), done;
        volatile String value;
        int base, cursor=-1;
        boolean reject;
        final boolean legacy;
        Editor(String text,boolean delay,boolean legacy) {
            super(preview,true);
            this.value=text;
            this.legacy=legacy;
            done=new CountDownLatch(delay ? 1 : 0);
        }
        @Override public SurroundingText getSurroundingText(int before,int after,int flags) {
            if (legacy) throw new UnsupportedOperationException();
            started.countDown();
            try { done.await(3,TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            String text=value;
            return text==null ? null : new SurroundingText(text,text.length(),text.length(),base);
        }
        @Override public boolean setSelection(int start,int end) {
            check(start==end,"preview requests only a caret");
            if (reject) throw new UnsupportedOperationException();
            cursor=start;
            return true;
        }
        @Override public CharSequence getTextBeforeCursor(int n,int flags) { return legacy ? "左" : null; }
        @Override public CharSequence getTextAfterCursor(int n,int flags) { return legacy ? "右" : null; }
        @Override public CharSequence getSelectedText(int flags) { return legacy ? "🤗" : null; }
    }

    private void bind(final Editor editor,final int length) {
        ui(new Runnable() {
            @Override public void run() {
                preview.bind(editor,1,1+length);
                check(get(preview,"content")==null,"clear old contents before new read");
            }
        });
    }

    private FloatingText waitFor(String text) {
        final FloatingText[] read=new FloatingText[1];
        long end=SystemClock.uptimeMillis()+4200;
        while (SystemClock.uptimeMillis()<end) {
            ui(new Runnable() {
                @Override public void run() { read[0]=(FloatingText)get(preview,"content"); }
            });
            if (read[0]!=null && read[0].text.equals(text)) return read[0];
            SystemClock.sleep(25);
        }
        throw new AssertionError("preview did not match synthetic editor");
    }

    private void previewEvent(int action,float x) {
        long now=SystemClock.uptimeMillis();
        MotionEvent e=MotionEvent.obtain(now,now,action,x,preview.getHeight()*.5f,0);
        try { check(preview.dispatchTouchEvent(e),"preview consumes its own gestures"); }
        finally { e.recycle(); }
    }

    private void previewTap(float x) {
        previewEvent(MotionEvent.ACTION_DOWN,x);
        previewEvent(MotionEvent.ACTION_UP,x);
    }

    private StaticLayout renderPreview() {
        Bitmap bitmap=Bitmap.createBitmap(preview.getWidth(),preview.getHeight(),Bitmap.Config.ARGB_8888);
        try { preview.draw(new Canvas(bitmap)); }
        finally { bitmap.recycle(); }
        return (StaticLayout)get(preview,"line");
    }

    private void previewTaps() {
        final Editor local=new Editor("甲乙🐖丙",false,false);
        local.base=1300;
        bind(local,0);
        waitFor(local.value);
        ui(new Runnable() { public void run() {
            StaticLayout l=renderPreview();
            float x=19*preview.getResources().getDisplayMetrics().density+l.getPrimaryHorizontal(2);
            previewEvent(MotionEvent.ACTION_DOWN,x);
            previewEvent(MotionEvent.ACTION_MOVE,x+180);
            previewEvent(MotionEvent.ACTION_UP,x);
            previewEvent(MotionEvent.ACTION_DOWN,x);
            previewEvent(MotionEvent.ACTION_CANCEL,x);
            check(local.cursor<0,"drag and cancel leave the host selection alone");
            previewTap(x);
            check(local.cursor==1302 && !preview.hasFocus(),"hit test includes the editor's document offset");
        }});
        char[] chars=new char[240];
        java.util.Arrays.fill(chars,'语');
        final Editor longLine=new Editor(new String(chars),false,false);
        longLine.base=4000;
        bind(longLine,0);
        waitFor(longLine.value.substring(chars.length-FloatingText.BEFORE));
        ui(new Runnable() { public void run() {
            StaticLayout l=renderPreview();
            float right=preview.getWidth()-19*preview.getResources().getDisplayMetrics().density;
            previewTap(right-l.getWidth()+l.getPrimaryHorizontal(FloatingText.BEFORE-2));
            check(longLine.cursor==4238,"scroll and clipped prefix use the painted origin");
        }});
        final Editor legacy=new Editor("",false,true);
        bind(legacy,2);
        waitFor("左🤗右");
        ui(new Runnable() { public void run() {
            StaticLayout l=renderPreview();
            previewTap(19*preview.getResources().getDisplayMetrics().density+l.getPrimaryHorizontal(3));
            check(legacy.cursor==3,"legacy editor uses reported selection bounds");
        }});
        final Editor other=new Editor("已切换",false,false);
        bind(other,0);
        waitFor(other.value);
        ui(new Runnable() { public void run() {
            renderPreview();
            other.reject=true;
            previewTap(40);
            check(other.cursor<0,"host rejects selection without any fallback edit");
            other.reject=false;
            previewEvent(MotionEvent.ACTION_DOWN,40);
            preview.bind(local,1305,1305);
            previewEvent(MotionEvent.ACTION_UP,40);
            check(other.cursor<0 && local.cursor==1302,"finger up cannot follow an editor change");
        }});
    }

    private void preview() throws Exception {
        activity=startActivitySync(new Intent().setClassName(getTargetContext(),"com.shurufa.ime.InterestActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
        ui(new Runnable() {
            @Override public void run() {
                preview=new FloatingPreview(activity);
                activity.addContentView(preview,new ViewGroup.LayoutParams(450,100));
                preview.setVisibility(View.VISIBLE);
                check(!preview.isFocusable() && !preview.isSaveEnabled(),"non-editable, non-persistent preview");
            }
        });
        waitForIdleSync();
        Editor old=new Editor("旧对话",true,false);
        bind(old,0);
        check(old.started.await(3,TimeUnit.SECONDS),"async read started");
        Editor next=new Editor("新对话",false,false);
        bind(next,0);
        old.done.countDown();
        check(waitFor("新对话").end==3,"discard stale reply");
        next.value="已修改";
        check(waitFor("已修改").text.length()==3,"same-length host rewrite without callback");
        Editor legacy=new Editor("unused",false,true);
        bind(legacy,2);
        FloatingText selected=waitFor("左🤗右");
        check(selected.start==1 && selected.end==3,"legacy selection offsets");
        previewTaps();
        final Editor refused=new Editor(null,false,false);
        bind(refused,0);
        check(refused.started.await(3,TimeUnit.SECONDS),"no text supplied");
        SystemClock.sleep(150);
        ui(new Runnable() {
            @Override public void run() {
                check(get(preview,"content")==null && !(Boolean)get(preview,"waiting"),"unavailable editor stays empty");
            }
        });
        Editor pending=new Editor("旧消息",true,false);
        bind(pending,0);
        check(pending.started.await(3,TimeUnit.SECONDS),"queued editor");
        bind(null,0);
        pending.done.countDown();
        SystemClock.sleep(120);
        ui(new Runnable() {
            @Override public void run() {
                check(!preview.enabled() && get(preview,"content")==null && get(preview,"line")==null,
                        "hide discards pending reply");
            }
        });
    }

    @Override public void onStart() {
        Bundle result=new Bundle();
        int status=Activity.RESULT_CANCELED;
        try {
            check("yes".equals(options.getString("disposable"))
                    && "com.shurufa.ime.prediction".equals(getTargetContext().getPackageName()),
                    "disposable test preview only");
            I18n.load(getTargetContext());
            languages();
            result.putInt("layouts",KeyboardLayout.modes().length);
            ui(new Runnable() { @Override public void run() { boards(); portraitDeletion(); symbols(); } });
            preview();
            result.putString("result","ok");
            status=Activity.RESULT_OK;
        } catch (Throwable failure) {
            result.putString("failure",android.util.Log.getStackTraceString(failure));
        } finally {
            if (activity!=null) runOnMainSync(new Runnable() {
                public void run() {
                    if (preview!=null) preview.bind(null,-1,-1);
                    activity.finish();
                }
            });
            result.putInt("checks",checks);
            finish(status,result);
        }
    }
}
