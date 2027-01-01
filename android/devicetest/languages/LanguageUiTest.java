package com.shurufa.ime;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.Layout;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.Set;

/** Run on a disposable test device only. Does not interact with password fields, records or other apps. */
public final class LanguageUiTest extends Instrumentation {
    private static final String[] SCREENS = {"SettingsActivity","OnboardingActivity","KeyboardSizeActivity"};
    private static final String[] RENDER = {null,"go","changeTab"};
    private static final int[] PAGES = {SettingsTab.values().length,7,5};
    private String filter;
    private final Set<String> warnings=new LinkedHashSet<>();
    private final Set<String> extensionNames=new LinkedHashSet<>();
    private int screens, labels, selectedTabs;
    private Throwable error;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        filter=args==null ? "" : args.getString("locale","");
        start();
    }

    // Report only known UI resource identifiers. No text from an input, clipboard or history.
    private static String identify(String text) {
        try {
            java.lang.reflect.Field dict=I18n.class.getDeclaredField("dictionary");
            dict.setAccessible(true);
            Object d=dict.get(null);
            java.lang.reflect.Field table=d.getClass().getDeclaredField("table");
            table.setAccessible(true);
            java.util.Map<?,?> map=(java.util.Map<?,?>) table.get(d);
            for (java.util.Map.Entry<?,?> e:map.entrySet())
                if (e.getValue().equals(text)) return " ["+e.getKey()+"]";
        } catch (ReflectiveOperationException ignored) { }
        return "";
    }

    private void inspect(View v, String key) {
        if (v.getVisibility()!=View.VISIBLE) return;
        if (v instanceof ViewGroup) {
            ViewGroup g=(ViewGroup)v;
            for (int i=0;i<g.getChildCount();i++) inspect(g.getChildAt(i),key);
        }
        if (!(v instanceof TextView)) return;
        TextView t=(TextView)v;
        if (t.getText().length()==0) return;
        labels++;
        Layout l=t.getLayout();
        if (l==null) { warnings.add(key+" missing layout"); return; }
        String text=t.getText().toString();
        String id=key+" item "+labels;
        String cleaned=text.replace("简体中文","").replace("日本語","").replace("かな 12キー","");
        // The Pinyin exercise displays its literal target inside translated directions, too.
        if (key.endsWith("/1/5")) cleaned=cleaned.replace("你好","");
        // Installed document titles are verbatim user data. Still check the
        // labels, available width and full rendered height of those rows.
        String title=text;
        for (View parent=t;parent!=null;parent=parent.getParent() instanceof View ? (View)parent.getParent() : null) {
            String tag=String.valueOf(parent.getTag());
            if (tag.equals("section.extensions") || tag.startsWith("extension.layout.") || tag.startsWith("extension.style.")) {
                for (String name:extensionNames) {
                    if (title.equals(name) || tag.equals("section.extensions") &&
                            (title.startsWith(name+" · ") || title.endsWith(" · "+name))) {
                        cleaned=cleaned.replace(name,"");
                        title=title.replace(name,"");
                    }
                }
                break;
            }
        }
        boolean foreign=!I18n.current().equals("zh") && !I18n.current().equals("ja");
        if ((title.length()>1 && !I18n.t(title).equals(title)) ||
                foreign && java.util.regex.Pattern.compile("[一-鿿]{2,}").matcher(cleaned).find())
            warnings.add(id+" untranslated"+identify(text));
        if (v.getWidth()<=t.getCompoundPaddingLeft()+t.getCompoundPaddingRight()) warnings.add(id+" no width"+identify(text));
        int required=l.getHeight()+t.getCompoundPaddingTop()+t.getCompoundPaddingBottom();
        if (required>v.getHeight()+3)
            warnings.add(id+" clipped height "+v.getHeight()+"/"+required+"px at "+v.getWidth()
                    +"px, "+l.getLineCount()+" lines"+identify(text));
        for (int line=0;line<l.getLineCount();line++) {
            if (l.getEllipsisCount(line)>0) warnings.add(id+" ellipsis "+t.getWidth()+"px"+identify(text));
        }
    }

    private void settle() {
        if (error!=null) throw new IllegalStateException(error);
        waitForIdleSync();
        android.os.SystemClock.sleep(60);
        waitForIdleSync();
    }

    private void drill(final Activity a,final String path,final String tag) {
        runOnMainSync(new Runnable() { public void run() {
            try {
                View item=a.getWindow().getDecorView().findViewWithTag(tag);
                if (item==null || !item.performClick()) throw new AssertionError(path+" missing "+tag);
            } catch (Throwable t) { error=t; }
        } });
        settle();
        runOnMainSync(new Runnable() { public void run() {
            try {
                inspect(a.getWindow().getDecorView(),path);
                screens++;
            } catch (Throwable t) { error=t; }
        } });
        if (error!=null) throw new IllegalStateException(error);
    }

    private void back(final Activity a) {
        // The app restores the old position on the first pre-draw after the
        // new page is measured. A fixed sleep can observe a partial page.
        final java.util.concurrent.CountDownLatch drawn=new java.util.concurrent.CountDownLatch(1);
        runOnMainSync(new Runnable() { public void run() {
            a.onBackPressed();
            final View root=a.getWindow().getDecorView();
            root.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                public boolean onPreDraw() {
                    root.getViewTreeObserver().removeOnPreDrawListener(this);
                    drawn.countDown();
                    return true;
                }
            });
            root.invalidate();
        } });
        try {
            if (!drawn.await(4,java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("back did not draw");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
        settle();
    }

    private void toggle(final View root,final String name) {
        runOnMainSync(new Runnable() { public void run() {
            try {
                android.widget.Switch v=root.findViewWithTag("preference."+name);
                if (v==null) throw new AssertionError("missing control "+name);
                // CompoundButton toggles even when there is no separate click listener.
                v.performClick();
            } catch (Throwable t) { error=t; }
        } });
        settle();
    }

    private void languages(final Activity a,final String locale,int page) throws Exception {
        SharedPreferences p=getTargetContext().getSharedPreferences("settings",0);
        String mode=p.getString("mode","qwerty");
        boolean english=p.getBoolean("start_english",false);
        java.lang.reflect.Field field=a.getClass().getDeclaredField("content");
        field.setAccessible(true);
        final android.widget.ScrollView content=(android.widget.ScrollView)field.get(a);
        final View root=a.getWindow().getDecorView();
        if (page==1) {
            String path=locale+"/0/1/switch";
            String saved=p.getString(InputChoices.TAP,null),previous=p.getString(InputChoices.LAST_TAP,null);
            try {
                drill(a,path,"switch.list");
                drill(a,path+"/all","switch.all");
                drill(a,path+"/menu","switch.menu");
                if (!InputChoices.quick(p).isEmpty()) throw new AssertionError(path+" empty list");
            } finally {
                p.edit().putString(InputChoices.TAP,saved).putString(InputChoices.LAST_TAP,previous).commit();
                back(a);
            }
            if (root.findViewWithTag("switch.list")==null) throw new AssertionError(path+" back");
        }
        Set<String> codes=new LinkedHashSet<>();
        codes.add("zh"); codes.add("en"); codes.addAll(LanguagePacks.codes());
        final int[] position=new int[1];
        runOnMainSync(new Runnable() { public void run() {
            content.scrollTo(0,800);
            position[0]=content.getScrollY();
        } });
        for (String code:codes) {
            String path=locale+"/0/"+page+"/"+code;
            drill(a,path,"language."+code);
            if (root.findViewWithTag("resources."+code)==null) throw new AssertionError(path+" missing resource status");
            if ("zh".equals(code)) {
                drill(a,path+"/resources","resources.zh.manage");
                if (root.findViewWithTag("resources.zh.manage")!=null) throw new AssertionError(path+" failed resource navigation");
                back(a);
                if (root.findViewWithTag("resources.zh.manage")==null) throw new AssertionError(path+" resource back");
            } else if (!"en".equals(code) && root.findViewWithTag("resources.action."+code)==null)
                throw new AssertionError(path+" missing package control");
            if (page==1) {
                if (root.findViewWithTag("selection."+code)!=null) choices(root,path,code);
                for (String keyboard:KeyboardLayout.modes()) {
                    LanguageProfile profile=LanguageProfile.get(keyboard);
                    String owner=profile!=null ? profile.code : "english".equals(keyboard) ? "en" : "zh";
                    boolean belongs=code.equals(owner);
                    if (belongs!=(root.findViewWithTag("selection.layout."+keyboard)!=null))
                        throw new AssertionError(path+" missing keyboard switch "+keyboard);
                    if (belongs!=(root.findViewWithTag("method."+keyboard)!=null))
                        throw new AssertionError(path+" unexpected keyboard "+keyboard);
                    if (!belongs) continue;
                    drill(a,path+"/"+keyboard,"method."+keyboard);
                    back(a);
                }
            } else {
                boolean installed=!LanguageProfile.validCode(code) || !LanguageProfile.forCode(code).isEmpty();
                for (String other:codes) {
                    String key=PredictionPrefs.key(other,"touch_prior");
                    if ((installed && other.equals(code))!=(root.findViewWithTag("preference."+key)!=null))
                        throw new AssertionError(path+" wrong key preference "+other);
                }
                if ("zh".equals(code)!=(root.findViewWithTag("preference.neural")!=null))
                    throw new AssertionError(path+" Chinese controls");
                if (locale.equals("zh") && installed && (code.equals("en") || code.equals("ko"))) {
                    String name=PredictionPrefs.key(code,"touch_prior");
                    boolean wasSet=p.contains(name),before=PredictionPrefs.enabled(p,code,"touch_prior");
                    boolean chinese=PredictionPrefs.enabled(p,"zh","touch_prior");
                    try {
                        toggle(root,name);
                        if (PredictionPrefs.enabled(p,code,"touch_prior")==before
                                || PredictionPrefs.enabled(p,"zh","touch_prior")!=chinese)
                            throw new AssertionError(path+" toggle outside current language");
                        toggle(root,name);
                        if (PredictionPrefs.enabled(p,code,"touch_prior")!=before)
                            throw new AssertionError(path+" toggle did not persist");
                    } finally {
                        if (wasSet) p.edit().putBoolean(name,before).commit();
                        else p.edit().remove(name).commit();
                        settle();
                    }
                }
            }
            back(a);
            final int[] restored=new int[1];
            runOnMainSync(new Runnable() { public void run() { restored[0]=content.getScrollY(); } });
            if (restored[0]!=position[0])
                throw new AssertionError(path+" scroll expected "+position[0]+" got "+restored[0]);
            if (!mode.equals(p.getString("mode","qwerty")) || english!=p.getBoolean("start_english",false))
                throw new AssertionError(path+" changed selection");
        }
    }

    private TextView button(View root,String text) {
        if (root instanceof TextView && root.isClickable() && text.contentEquals(((TextView)root).getText())) return (TextView)root;
        if (root instanceof ViewGroup) for (int i=0;i<((ViewGroup)root).getChildCount();i++) {
            TextView item=button(((ViewGroup)root).getChildAt(i),text);
            if (item!=null) return item;
        }
        return null;
    }

    private void choices(final View page,final String path,final String code) {
        runOnMainSync(new Runnable() { public void run() { try {
            if (!page.findViewWithTag("selection."+code).performClick()) throw new AssertionError(path+" selection");
        } catch (Throwable e) { error=e; } } });
        settle();
        runOnMainSync(new Runnable() { public void run() { try {
            for (View root:android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                if (!root.hasWindowFocus() || root.findViewWithTag("selection.draft."+code)==null) continue;
                TextView cancel=button(root,I18n.t("取消"));
                TextView save=button(root,I18n.t("保存"));
                if (cancel==null || save==null || !cancel.isShown() || !save.isShown())
                    throw new AssertionError("missing selection action for "+code);
                inspect(root,path+"/choices");
                screens++;
                cancel.performClick();
                return;
            }
            throw new AssertionError("selection dialog not visible for "+code);
        } catch(Throwable t) { error=t; } } });
        settle();
    }

    // Only this preview's own windows. Restore every touched preference below.
    private void alignmentDialog(final String locale,final String button,final boolean preview) {
        settle();
        runOnMainSync(new Runnable() { public void run() { try {
            for (View root:android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                TextView target=button(root,I18n.t(button));
                if (target==null || !root.hasWindowFocus()) continue;
                if (preview) {
                    android.widget.CheckBox selected=root.findViewWithTag("align.english");
                    android.widget.CheckBox custom=root.findViewWithTag("align.t9");
                    if (selected==null || !selected.isChecked() || custom==null || custom.isChecked())
                        throw new AssertionError("selection must exclude custom pages");
                }
                inspect(root,locale+"/alignment/"+button);
                screens++;
                target.performClick();
                return;
            }
            throw new AssertionError("alignment action missing "+button);
        } catch(Throwable e){error=e;} } });
        if (error!=null) throw new IllegalStateException(error);
        settle();
    }

    private void batchDialog(final String locale,final String action) {
        settle();
        runOnMainSync(new Runnable() { public void run() { try {
            for (View root:android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                if (!root.hasWindowFocus() || root.findViewWithTag("preset.sheet")==null) continue;
                inspect(root,locale+"/batch/"+action);
                screens++;
                if (action.equals("preset.choice.3")) {
                    android.widget.CheckBox custom=root.findViewWithTag("preset.target.t9");
                    if (custom==null || custom.isChecked()) throw new AssertionError("custom initially excluded");
                }
                if (action.equals("preset.all")) {
                    android.widget.CheckBox common=root.findViewWithTag("preset.align");
                    if (!common.isShown() || !common.isChecked()) throw new AssertionError("alignment not active");
                }
                View target=action.equals("preview") ? button(root,I18n.t("预览")) : root.findViewWithTag(action);
                if (target==null || !target.isShown() || !target.performClick()) throw new AssertionError("batch "+action);
                return;
            }
            throw new AssertionError("batch dialog missing");
        } catch(Throwable t){ error=t; } } });
        settle();
    }

    private void consistency(final Activity a,String locale) {
        if (android.os.Build.VERSION.SDK_INT<29) return;
        SharedPreferences p=getTargetContext().getSharedPreferences("settings",0);
        String key=KeyboardLayout.key("english"),nine=KeyboardLayout.key("t9");
        String prior=p.getString(key,null),t9=p.getString(nine,null),keep=p.getString(KeyboardConsistency.KEEP,null);
        KeyboardLayout en=new KeyboardLayout("english");
        en.presetCells(KeyboardLayout.BAIDU_KEYS);
        KeyboardLayout manual=new KeyboardLayout("t9");
        manual.presetCells(KeyboardLayout.UNIFIED);
        manual.cells.remove("NUM");
        try {
            p.edit().putString(key,en.encode()).putString(nine,manual.encode()).remove(KeyboardConsistency.KEEP).commit();
            settle();
            final View root=a.getWindow().getDecorView();
            runOnMainSync(new Runnable(){ public void run(){
                View link=root.findViewWithTag("keyboard.presets");
                if (link==null || !link.performClick()) error=new AssertionError("batch link missing");
            }});
            batchDialog(locale,"preset.choice.3");
            batchDialog(locale,"preset.all");
            batchDialog(locale,"preview");
            alignmentDialog(locale,"保存",false);
            if (KeyboardLayout.read(p,"t9").preset()!=KeyboardLayout.BAIDU_KEYS
                    || !new KeyboardConsistency(p).differences.isEmpty()) throw new AssertionError("batch save incomplete");
            alignmentDialog(locale,"撤销",false);
            if (!en.encode().equals(p.getString(key,null)) || !manual.encode().equals(p.getString(nine,null)))
                throw new AssertionError("bulk undo lost custom key");
            for (int i=0;i<2;i++) {
                runOnMainSync(new Runnable() { public void run(){
                    View row=root.findViewWithTag("keyboard.check");
                    if (row==null || !row.performClick()) error=new AssertionError("missing key check");
                }});
                if (error!=null) throw new IllegalStateException(error);
                if (i==0) {
                    alignmentDialog(locale,"保留",true);
                    KeyboardConsistency report=new KeyboardConsistency(p);
                    if (!report.kept(p) || !en.encode().equals(p.getString(key,null)))
                        throw new AssertionError("kept layout changed");
                } else {
                    alignmentDialog(locale,"预览",true);
                    alignmentDialog(locale,"保存",false);
                    if (KeyboardLayout.read(p,"english").preset()!=KeyboardLayout.UNIFIED || !manual.encode().equals(p.getString(nine,null)))
                        throw new AssertionError("selection not respected");
                    alignmentDialog(locale,"撤销",false);
                    if (!en.encode().equals(p.getString(key,null))) throw new AssertionError("alignment undo");
                }
            }
        } finally {
            p.edit().putString(key,prior).putString(nine,t9).putString(KeyboardConsistency.KEEP,keep).commit();
            settle();
        }
    }

    private static Object field(Object o,String name) throws Exception {
        java.lang.reflect.Field f=o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    // HandOverlay draws directly on a canvas, outside the TextView checks.
    private int checkedHints;
    private static final class HintCanvas extends android.graphics.Canvas {
        String label;
        float left, right, size;
        @Override public void drawText(String text,float x,float y,android.graphics.Paint paint) {
            label=text;
            left=x;
            right=x+paint.measureText(text);
            size=paint.getTextSize();
        }
    }

    private void handwritingHints(Activity a,Class<?> keyboard,Object keys) throws Exception {
        Class<?> type=Class.forName("com.shurufa.ime.HandOverlay");
        View pad=(View)type.getDeclaredConstructor(Context.class,keyboard).newInstance(a,keys);
        Method hint=type.getDeclaredMethod("setHint",String.class);
        Method draw=type.getDeclaredMethod("onDraw",android.graphics.Canvas.class);
        float dp=a.getResources().getDisplayMetrics().density;
        for (String custom:new String[]{null,I18n.t("在这里试写"),I18n.t("在此区域试写")}) {
            if (custom!=null) hint.invoke(pad,custom);
            String expected=custom==null ? I18n.t("在整个屏幕上书写") : custom;
            for (int width:new int[]{360,180,360}) {
                pad.layout(0,0,Math.round(width*dp),Math.round(120*dp));
                HintCanvas canvas=new HintCanvas();
                draw.invoke(pad,canvas);
                boolean compact=custom==null && width<360 && I18n.t("手写板").equals(canvas.label);
                if ((!expected.equals(canvas.label) && !compact) || canvas.left<10*dp || canvas.right>pad.getWidth()-10*dp
                        || (width==360 && Math.abs(canvas.size-14*dp)>.1f))
                    throw new AssertionError("handwriting hint "+I18n.current()+" "+width);
                checkedHints++;
            }
        }
    }

    private int checkedActions;
    private void actionKeys(Activity a,Class<?> type) throws Exception {
        Object view=type.getConstructor(Context.class,Class.forName(type.getName()+"$Listener")).newInstance(a,null);
        type.getDeclaredMethod("setTrial").invoke(view);
        Method show=type.getDeclaredMethod("showDraft",KeyboardLayout.class);
        KeyboardLayout nine=new KeyboardLayout("t9");
        for (boolean digit:new boolean[]{false,true}) {
            nine.digitOne=digit;
            show.invoke(view,nine);
            Object one=((java.util.Map<?,?>)field(view,"keys")).get("T1");
            String label=digit ? "1" : I18n.t("分词");
            String code=digit ? KeyboardSymbols.literal("1") : "T1";
            if (!label.equals(field(one,"label")) || !code.equals(field(one,"code")))
                throw new AssertionError("T9 action "+I18n.current());
            checkedActions++;
        }
        KeyboardLayout manual=new KeyboardLayout("english");
        manual.presetCells(KeyboardLayout.UNIFIED);
        manual.cells.put("EMOJI",manual.cells.remove("DOT"));
        show.invoke(view,manual);
        Object key=((java.util.Map<?,?>)field(view,"keys")).get("EMOJI");
        Method icon=type.getDeclaredMethod("keyIcon",key.getClass());
        Method image=type.getDeclaredMethod("icon",String.class);
        icon.setAccessible(true);
        image.setAccessible(true);
        if (!"emoji".equals(icon.invoke(view,key)) || image.invoke(view,"emoji")==null)
            throw new AssertionError("custom emoji key must use toolbar artwork");
        checkedActions++;
    }

    private int checkedSwaps;
    private static void touchKey(View view, android.graphics.RectF key, int action) {
        long now = android.os.SystemClock.uptimeMillis();
        android.view.MotionEvent e = android.view.MotionEvent.obtain(now, now, action, key.centerX(), key.centerY(), 0);
        try { view.onTouchEvent(e); } finally { e.recycle(); }
    }

    // Apply the same immutable notification as a completed import. The test
    // view never writes or replaces the test user's actual catalogues.
    private void hotSwap(Activity activity) throws Exception {
        final boolean[] draft = { false };
        final StringBuilder sent = new StringBuilder();
        KeyboardView view = new KeyboardView(activity, new KeyboardView.Listener() {
            public void onKey(String code) { sent.append(code); }
            public boolean hasDraft() { return draft[0]; }
            public void onCandidate(int index) { }
            public void onTool(String tool) { }
            public void onClip(int index) { }
            public void onStrokes(java.util.List<float[]> strokes, float side) { }
            public float[] keyPrior() { return null; }
            public void onComposeTap(int index) { }
        });
        view.setMode("qwerty");
        view.setChinese(true);
        view.layout(0,0,1080,view.desiredHeight());
        KeyboardBinding binding = (KeyboardBinding)field(view,"extensions");
        KeyboardShelf layouts = KeyboardShelf.empty(KeyboardExtension.Kind.LAYOUT);
        KeyboardShelf styles = KeyboardShelf.empty(KeyboardExtension.Kind.STYLE);
        KeyboardShelf next, skin;
        try (java.io.InputStream in = activity.getAssets().open("extensions/qwertz.tsv")) {
            next = layouts.install(KeyboardExtension.parse(ExtensionFiles.read(in, KeyboardExtension.LIMIT)));
        }
        try (java.io.InputStream in = activity.getAssets().open("extensions/lagoon.tsv")) {
            skin = styles.install(KeyboardExtension.parse(ExtensionFiles.read(in, KeyboardExtension.LIMIT)));
        }
        Object y = ((java.util.Map<?,?>)field(view,"keys")).get("y");
        android.graphics.RectF hit = new android.graphics.RectF((android.graphics.RectF)field(y,"rect"));
        if (hit.isEmpty()) throw new AssertionError("empty Y hit target");
        touchKey(view,hit,android.view.MotionEvent.ACTION_DOWN);
        binding.changed(next,styles);
        binding.changed(next,skin);
        binding.run();
        if (field(view,"layoutExtension") != null) throw new AssertionError("swapped during touch");
        draft[0] = true;
        touchKey(view,hit,android.view.MotionEvent.ACTION_UP);
        binding.run();
        if (!sent.toString().equals("y") || field(view,"styleExtension") != null)
            throw new AssertionError("action or draft changed " + sent);
        draft[0] = false;
        binding.afterFrame();
        binding.run();
        if (field(view,"layoutExtension") != next.active || field(view,"styleExtension") != skin.active)
            throw new AssertionError("pending pair not applied");
        touchKey(view,hit,android.view.MotionEvent.ACTION_DOWN);
        touchKey(view,hit,android.view.MotionEvent.ACTION_UP);
        if (!sent.toString().equals("yz")) throw new AssertionError("remapped key didn't follow hit area " + sent);
        touchKey(view,hit,android.view.MotionEvent.ACTION_DOWN);
        binding.changed(layouts,skin);
        touchKey(view,hit,android.view.MotionEvent.ACTION_CANCEL);
        binding.run();
        if (field(view,"layoutExtension") != null || field(view,"styleExtension") != skin.active)
            throw new AssertionError("independent layout rollback");
        binding.changed(layouts,styles);
        binding.detach();
        checkedSwaps++;
    }

    private int checkedLetters;
    private void verifyLetters(Object view,boolean upper) throws Exception {
        java.util.Map<?,?> keys=(java.util.Map<?,?>)field(view,"keys");
        for (char letter='a';letter<='z';letter++) {
            String id=String.valueOf(letter),output=upper ? id.toUpperCase(java.util.Locale.ROOT) : id;
            Object key=keys.get(id);
            if (key==null || !output.equals(field(key,"label")) || !output.equals(field(key,"code"))
                    || field(key,"sub")!=null)
                throw new AssertionError("label/code/root "+id+" shift="+upper);
            checkedLetters++;
        }
    }

    private void englishCase(final Activity a) {
        SharedPreferences p=a.getSharedPreferences("settings",0);
        String key=KeyboardLayout.labelKey("english");
        java.util.Map<String,?> before=p.getAll();
        try {
            p.edit().putBoolean("key_upper",true).putBoolean(key,true).commit();
            runOnMainSync(new Runnable(){ public void run(){
                try {
                    // The instrumentation APK compiles against local service stubs.
                    // Exercise the real KeyboardView from the installed preview.
                    Class<?> type=Class.forName("com.shurufa.ime.KeyboardView");
                    Object view=type.getConstructor(Context.class,Class.forName(type.getName()+"$Listener")).newInstance(a,null);
                    hotSwap(a);
                    handwritingHints(a,type,view);
                    actionKeys(a,type);
                    Method tap=type.getMethod("toggleShift"), consume=type.getMethod("consumeShift");
                    type.getMethod("setMode",String.class).invoke(view,"wubi");
                    type.getMethod("setChinese",boolean.class).invoke(view,false);
                    verifyLetters(view,false);
                    tap.invoke(view); verifyLetters(view,true);
                    consume.invoke(view); verifyLetters(view,false);
                    tap.invoke(view); tap.invoke(view); consume.invoke(view);
                    if (!(Boolean)type.getMethod("isCapsLock").invoke(view)) throw new AssertionError("case lock");
                    verifyLetters(view,true);
                    tap.invoke(view); verifyLetters(view,false);
                    type.getDeclaredMethod("setTrial").invoke(view);
                    type.getDeclaredMethod("showDraft",KeyboardLayout.class).invoke(view,KeyboardLayout.read(p,"english"));
                    verifyLetters(view,false);
                    type.getMethod("setShift",boolean.class).invoke(view,true); verifyLetters(view,true);
                    consume.invoke(view); verifyLetters(view,false);
                } catch(Throwable t){ error=t; }
            }});
            if (error!=null) throw new IllegalStateException(error);
        } finally {
            SharedPreferences.Editor editor=p.edit();
            for (String name:new String[]{"key_upper",key})
                if (!before.containsKey(name)) editor.remove(name); else editor.putBoolean(name,(Boolean)before.get(name));
            editor.commit();
        }
    }

    private void selectedTab(Activity a,int index) throws Exception {
        ViewGroup tabs=(ViewGroup)field(a,"tabs");
        if (tabs==null || !tabs.isShown()) return; // wide landscape uses a menu
        View selected=tabs.getChildAt(index);
        android.graphics.Rect visible=new android.graphics.Rect();
        if (selected==null || !selected.isSelected() || !selected.getLocalVisibleRect(visible)
                || visible.width()<selected.getWidth()-1)
            throw new AssertionError("selected tab off screen "+I18n.current()+"/"+index);
        selectedTabs++;
    }

    private void sections(Activity a,String locale,int tab) {
        View root=a.getWindow().getDecorView();
        String base=locale+"/settings/"+tab+"/";
        if (root.findViewWithTag("preference.clip_record")!=null || root.findViewWithTag("preference.instant_learning")!=null)
            throw new AssertionError(base+"unopened settings rendered");
        if (tab==0) {
            for (String name:new String[]{"extensions","typing","feedback","window","quick","privacy","about"}) {
                drill(a,base+name,"section."+name);
                if ("extensions".equals(name) && (root.findViewWithTag("extension.import.layout")==null
                        || root.findViewWithTag("extension.import.style")==null
                        || root.findViewWithTag("extension.examples")==null))
                    throw new AssertionError(base+"missing keyboard extension actions");
                if ("typing".equals(name) && root.findViewWithTag(DeleteSwipe.ENABLED)==null
                        || "privacy".equals(name) && root.findViewWithTag("preference.clip_record")==null)
                    throw new AssertionError(base+name+" misplaced controls");
                back(a);
                if (root.findViewWithTag("section."+name)==null) throw new AssertionError(base+name+" back");
            }
        } else {
            drill(a,base+"learning","section.learning");
            if (root.findViewWithTag("preference.instant_learning")==null)
                throw new AssertionError(base+"missing learning controls");
            if ("zh".equals(locale)) {
                drill(a,base+"review","learning.review");
                int flags=a.getWindow().getAttributes().flags;
                if ((flags & android.view.WindowManager.LayoutParams.FLAG_SECURE)==0)
                    throw new AssertionError("review lost secure flag");
                back(a);
                if (root.findViewWithTag("learning.review")==null) throw new AssertionError(base+"review back");
            }
            back(a);
        }
        drill(a,base+"models","resources.zh.manage");
        if (root.findViewWithTag("sentence.choose")==null || root.findViewWithTag("exact.choose")==null) throw new AssertionError(base+"missing model action");
        back(a);
        if (root.findViewWithTag(tab==0 ? "section.privacy" : "section.learning")==null)
            throw new AssertionError(base+"wrong resource return page");
    }

    private void chooseSettingsTab(Activity a, int page) {
        View root=a.getWindow().getDecorView();
        SettingsTab tab=SettingsTab.fromId(page);
        View button=root.findViewWithTag(tab);
        if (button==null || !button.isShown() || !button.performClick())
            throw new AssertionError("unreachable tab "+tab);
        View selected=root.findViewWithTag(tab);
        if (selected==null || !selected.isSelected() || !I18n.t(tab.label).contentEquals(selected.getContentDescription()))
            throw new AssertionError("wrong tab selection or accessible title "+tab);
        boolean secure=(a.getWindow().getAttributes().flags & android.view.WindowManager.LayoutParams.FLAG_SECURE)!=0;
        if (secure!=(tab==SettingsTab.RECORDS)) throw new AssertionError("screen capture policy "+tab);
    }

    private void exercise(final String locale, final int i) throws Exception {
        Context c=getTargetContext();
        Intent open=new Intent().setClassName(c,"com.shurufa.ime."+SCREENS[i])
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK);
        if (i==2) open.putExtra("edit_layout","t9"); // Also exercises the localized separator label.
        final Activity a=startActivitySync(open);
        try {
            final Method go=i==0 ? null : a.getClass().getDeclaredMethod(RENDER[i],int.class);
            if (go!=null) go.setAccessible(true);
            for (int j=0;j<PAGES[i];j++) {
                final int page=j;
                runOnMainSync(new Runnable(){ public void run(){
                    try {
                        if (i==0) chooseSettingsTab(a,page);
                        else go.invoke(a,page);
                    } catch(Throwable e){ error=e; }
                }});
                if (error!=null) throw new IllegalStateException(error);
                waitForIdleSync();
                android.os.SystemClock.sleep(80);
                runOnMainSync(new Runnable(){ public void run(){
                    try {
                        if (!I18n.current().equals(locale)) throw new AssertionError("locale "+locale);
                        if (i==2) selectedTab(a,page);
                        inspect(a.getWindow().getDecorView(),locale+"/"+i+"/"+page);
                        screens++;
                    } catch(Throwable t){ error=t; }
                }});
                if (error!=null) throw new IllegalStateException(error);
                if (i==0 && (page==0 || page==4)) sections(a,locale,page);
                if (i==0 && (page==1 || page==4)) languages(a,locale,page);
                if (i==0 && page==1) consistency(a,locale);
                if (i==2 && page==0) englishCase(a);
                if (i==2 && page==2) {
                    String path=locale+"/2/2/library";
                    drill(a,path,"layout.add");
                    for (String group:new String[]{"模块","九宫格","数字","符号","工具栏"})
                        drill(a,path+"/"+group,"library.section."+group);
                    drill(a,path+"/back","layout.add");
                }
            }
        } finally {
            runOnMainSync(new Runnable(){ public void run(){ a.finish(); }});
            waitForIdleSync();
        }
    }

    @Override public void onStart() {
        Bundle out=new Bundle();
        int result=0;
        try {
            Context c=getTargetContext();
            boolean offline=c.checkSelfPermission("android.permission.INTERNET")
                    ==android.content.pm.PackageManager.PERMISSION_DENIED;
            if (!c.getPackageName().equals("com.shurufa.ime.prediction") ||
                    !(offline || LanguagePacks.BASE.startsWith("https://preview.invalid/"))) throw new AssertionError("preview only");
            SharedPreferences prefs=c.getSharedPreferences("settings",0);
            Set<String> samples=new LinkedHashSet<>();
            for (KeyboardExtension sample:KeyboardDocuments.examples(c.getAssets())) {
                if (!samples.add(sample.id)) throw new AssertionError("duplicate sample "+sample.id);
            }
            for (String id:new String[]{"qwertz","left-hand","colemak-26","reach","lagoon","apricot"})
                if (!samples.contains(id)) throw new AssertionError("missing sample "+id);
            out.putInt("examples",samples.size());
            for (KeyboardExtension.Kind kind:KeyboardExtension.Kind.values())
                for (KeyboardExtension entry:KeyboardShelf.read(c.getFilesDir(),kind).installed.values())
                    extensionNames.add(entry.name);
            String current=prefs.getString(I18n.PREF,"");
            boolean done=prefs.getBoolean("onboarded",false);
            try {
                prefs.edit().putBoolean("onboarded",true).commit();
                for (String code:I18n.CODES) {
                    if (!filter.isEmpty() && !filter.equals(code)) continue;
                    I18n.change(c,code);
                    for (int i=0;i<SCREENS.length;i++) exercise(code,i);
                }
            } finally {
                prefs.edit().putBoolean("onboarded",done).putString(I18n.PREF,current).commit();
                I18n.load(c);
            }
            out.putInt("handwritingHints",checkedHints);
            out.putInt("caseKeys",checkedLetters);
            out.putInt("keyboardSwaps",checkedSwaps);
            out.putInt("actionKeys",checkedActions);
            out.putInt("selectedTabs",selectedTabs);
            out.putInt("screens",screens);
            out.putInt("labels",labels);
            out.putInt("warnings",warnings.size());
            if (!warnings.isEmpty()) out.putString("issues",warnings.toString());
            if (screens>0 && warnings.isEmpty()) result=-1;
        } catch (Throwable t) {
            out.putString("failure",android.util.Log.getStackTraceString(t));
        }
        finish(result,out);
    }
}
