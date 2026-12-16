package com.shurufa.ime;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.CheckBox;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.net.URLStreamHandlerFactory;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** An empty, disposable preview only. Exercise actual setup controls and dialogs.
 * Offline fixture by default. Live transport is a separate, explicit check. */
public final class InputSetupTest extends Instrumentation {
    private String locale;
    private boolean disposable, restart, live, bundled;
    private volatile int downloads, requests;
    private volatile boolean interrupted;
    private int checks;
    private SharedPreferences prefs;
    private volatile Throwable error;
    private volatile Activity current;

    @Override public void callActivityOnResume(Activity a) {
        super.callActivityOnResume(a);
        current=a;
    }

    private void recreate() {
        final Activity old=current;
        check(old!=null,"active screen");
        runOnMainSync(new Runnable() { public void run() { old.recreate(); }});
        for (int i=0;i<20 && current==old;i++) settle();
        check(current!=old && old.getClass()==current.getClass(),"activity recreation");
        settle();
    }

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        disposable=args!=null && "yes".equals(args.getString("disposable"));
        restart=args!=null && "yes".equals(args.getString("restart"));
        live=args!=null && "https".equals(args.getString("transport"));
        bundled=args!=null && "bundled".equals(args.getString("transport"));
        locale=args==null ? "zh" : args.getString("locale","zh");
        start();
    }

    private void check(boolean condition,String message) {
        if (!condition) throw new AssertionError(message);
        ++checks;
    }

    private void fixture() {
        final String origin=LanguagePacks.BASE;
        if (!origin.startsWith("https://preview.invalid/") && !restart) throw new AssertionError("fixture only");
        URL.setURLStreamHandlerFactory(new URLStreamHandlerFactory() {
            public URLStreamHandler createURLStreamHandler(String protocol) {
                if (!"https".equals(protocol) && !"http".equals(protocol)) return null;
                return new URLStreamHandler() {
                    protected URLConnection openConnection(final URL url) throws IOException {
                        requests++;
                        if (restart || !url.toString().startsWith(origin)) throw new IOException("offline");
                        final String name=url.toString().substring(origin.length());
                        if (!name.matches("manifest\\.json|[0-9a-f]{64}\\.plp")) throw new IOException("filename");
                        if (name.endsWith(".plp")) downloads++;
                        return new HttpURLConnection(url) {
                            public int getResponseCode() { return 200; }
                            public void connect() {}
                            public void disconnect() {}
                            public boolean usingProxy() { return false; }
                            public String getHeaderField(String k) { return null; }
                            public long getContentLengthLong() { return -1; }
                            public InputStream getInputStream() throws IOException {
                                if (interrupted && name.endsWith(".plp")) throw new IOException("interrupted");
                                return getContext().getAssets().open(name);
                            }
                        };
                    }
                };
            }
        });
    }

    private void settle() {
        if (error!=null) throw new IllegalStateException(error);
        waitForIdleSync();
        SystemClock.sleep(105);
        waitForIdleSync();
    }

    private View label(View root,String label) {
        if (root instanceof TextView && label.contentEquals(((TextView)root).getText())) {
            if (root.isClickable()) return root;
            if (root.getParent() instanceof View && ((View)root.getParent()).isClickable()) return (View)root.getParent();
        }
        if (root instanceof ViewGroup) for(int i=0;i<((ViewGroup)root).getChildCount();i++) {
            View found=label(((ViewGroup)root).getChildAt(i),label);
            if (found!=null) return found;
        }
        return null;
    }

    private View locate(String id) {
        List<View> windows=WindowInspector.getGlobalWindowViews();
        for (int i=windows.size()-1;i>=0;i--) {
            View root=windows.get(i);
            if (!root.hasWindowFocus()) continue;
            View found=id.startsWith("@") ? label(root,I18n.t(id.substring(1))) : root.findViewWithTag(id);
            if (found!=null) return found;
        }
        return null;
    }

    private void step(final String id,final int action) {
        final boolean[] found={false};
        for (int i=0;i<24 && !found[0];i++) {
            runOnMainSync(new Runnable() { public void run() {
                try {
                    View v=locate(id);
                    if (v==null) return;
                    found[0]=true;
                    if (action==0) check(!v.isEnabled() || !v.isShown(),"must be unavailable "+id);
                    else if (action==6) {
                        android.widget.Switch sw=(android.widget.Switch)v;
                        check(!sw.isChecked() && sw.isShown(),"pending "+id);
                        sw.performClick();
                        check(!sw.isChecked(),"no activation until confirmation "+id);
                    }
                    else if (action==1 && v instanceof android.widget.CompoundButton) {
                        android.widget.CompoundButton box=(android.widget.CompoundButton)v;
                        boolean old=box.isChecked();
                        check(box.isShown() && box.isEnabled(),"unavailable "+id);
                        box.performClick();
                        check(old!=box.isChecked(),"toggle "+id);
                    } else if (action==1) check(v.isEnabled() && v.isShown() && v.performClick(),"tap "+id);
                    else if (action==2) check(!((CheckBox)v).isChecked(),"preselected "+id);
                    else if (action==5) check(((CheckBox)v).isChecked(),"lost draft "+id);
                    else if (action==3) {
                        CheckBox box=(CheckBox)v;
                        if (!box.isChecked()) box.performClick();
                        check(box.isChecked(),"select "+id);
                    }
                    else check(v.isEnabled() && v.isShown(),"missing "+id);
                } catch(Throwable t) { error=t; }
            } });
            if (!found[0] || action==1) settle();
        }
        if (error!=null) throw new IllegalStateException(error);
        check(found[0],"cannot find "+id);
    }

    private void tap(String id) { step(id,1); }
    private void choose(String id) { step("selection.toggle."+id,3); }
    private void idleIO() throws Exception {
        // Real downloads can make continuous progress over slow connections.
        // Only the test wait changes. The client keeps its usual IO timeouts.
        LanguagePacks.IO.submit(new Runnable(){public void run(){}}).get(live ? 600 : 120,TimeUnit.SECONDS);
        settle();
    }

    private void setup() throws Exception {
        Context c=getTargetContext();
        check(!prefs.getBoolean("onboarded",false) && InputChoices.modes(prefs).length==0,"fresh install only");
        check(InputChoices.resources(prefs)==0 && requests==0,"no early download");
        step("guide.skip",0);
        tap("guide.next");
        step("guide.next",0);
        tap("language.zh");
        for (String name:new String[]{"qwerty","t9","wubi","hand","fullhand","dictionary","candidate_model","touch_prior"})
            step("selection.toggle."+name,2);
        choose("qwerty");
        recreate();
        step("selection.toggle.qwerty",5);
        step("selection.toggle.t9",2);
        check(requests==0 && InputChoices.modes(prefs).length==0,"rotation does not save the draft");
        tap("@保存");
        check(InputChoices.modes(prefs).length==0,"required lexical table");
        tap("@取消");
        tap("language.en");
        choose("english"); tap("@保存");
        check("english".equals(InputChoices.primary(prefs)) && requests==0 && InputChoices.resources(prefs)==0,
                "raw keyboard offline");
        tap("language.en");
        choose("dictionary"); choose("candidate_model"); choose("touch_prior");
        tap("@取消");
        check(requests==0 && InputChoices.resources(prefs)==0,"cancel keeps raw English");
        tap("language.en"); choose("dictionary"); choose("candidate_model"); choose("touch_prior");
        tap("@保存"); idleIO();
        check(requests==0 && InputChoices.uses(prefs,"en",InputChoices.CANDIDATES),"English activation offline");
        tap("language.zh");
        for (String name:new String[]{"qwerty","t9","wubi","hand","fullhand","writing","dictionary","candidate_model","touch_prior"})
            choose(name);
        tap("@保存"); idleIO();
        check(InputChoices.methods(prefs,"zh").size()==5 && requests==0 && InputChoices.resources(prefs)==31,
                "built-in Chinese and English need no connection");
        if (!live && !bundled) {
            String code=LanguageProfile.FIRST[0];
            tap("language."+code); tap("@取消");
            check(requests==0,"cancelled download");
            interrupted=true;
            tap("language."+code); tap("@下载"); idleIO();
            interrupted=false;
            check(LanguageProfile.forCode(code).isEmpty() && !InputChoices.uses(prefs,code),
                    "failed download cannot activate");
        }
        for (String code:LanguageProfile.FIRST) {
            tap("language."+code);
            tap(bundled ? "@安装" : "@下载"); idleIO();
            check(!LanguageProfile.forCode(code).isEmpty(),"pack "+code);
            check(!InputChoices.uses(prefs,code),"download does not select "+code);
            final boolean[] open={false};
            runOnMainSync(new Runnable() { public void run() { open[0]=locate("selection.draft."+code)!=null; }});
            if (!open[0]) tap("language."+code);
            for (LanguageProfile p:LanguageProfile.forCode(code)) {
                step("selection.toggle."+p.mode,2);
                choose(p.mode);
            }
            choose("dictionary"); choose("candidate_model"); choose("touch_prior");
            tap("@保存");
            check(InputChoices.uses(prefs,code),"enable "+code);
        }
        if (bundled) check(downloads==0 && requests==0,"no downloads for assets");
        else check(live || downloads==8,"seven requested packs and a failed attempt");
        check(InputChoices.modes(prefs).length==21,"all selected");
        tap("guide.next"); tap("guide.next"); tap("guide.next");
        step("guide.page.4",4);
        tap("guide.presets"); tap("@百度输入法"); tap("@全部已选键盘");
        check(KeyboardLayout.read(prefs,"english").preset()==KeyboardLayout.UNIFIED,"bulk draft not saved yet");
        tap("guide.presets"); tap("@统一"); tap("@全部已选键盘");
        tap("guide.next"); step("guide.page.5",4);
        for (String code:InputChoices.codes(prefs)) tap("practice."+code);
        check("english".equals(InputChoices.primary(prefs)),"exercises preserve startup keyboard");
        tap("guide.skip"); step("guide.page.6",4);
        tap("guide.next");
        check(prefs.getBoolean("onboarded",false),"setup finished");
        check("english".equals(InputChoices.primary(prefs)),"first selection remains primary");
    }

    private void settings(Context c) {
        // Exercise the same option through both entry points with every locale.
        for (int tab:new int[]{1,4}) {
            startActivitySync(new Intent().setClassName(c,"com.shurufa.ime.SettingsActivity")
                    .putExtra("tab",tab).putExtra("language","en")
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK|Intent.FLAG_ACTIVITY_NEW_TASK));
            settle();
            tap("selection.en"); tap("selection.toggle.candidate_model");
            if (tab==1) {
                recreate();
                step("selection.toggle.candidate_model",2);
                check(InputChoices.uses(prefs,"en",InputChoices.CANDIDATES),"unsubmitted change");
                tap("@取消");
                check(InputChoices.uses(prefs,"en",InputChoices.CANDIDATES),"cancelled change");
                tap("selection.en"); tap("selection.toggle.candidate_model");
            } else step("selection.toggle.candidate_model",5);
            tap("@保存");
            check(InputChoices.uses(prefs,"en",InputChoices.CANDIDATES)==(tab==4),"English option "+tab);
            check(InputChoices.uses(prefs,"zh",InputChoices.CANDIDATES)
                    && InputChoices.uses(prefs,"ko",InputChoices.CANDIDATES),"sibling languages "+tab);
        }
        startActivitySync(new Intent().setClassName(c,"com.shurufa.ime.SettingsActivity")
                .putExtra("tab",1).putExtra("language","ru")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK|Intent.FLAG_ACTIVITY_NEW_TASK));
        settle();
        tap("selection.ru"); tap("selection.disable");
        check(!InputChoices.uses(prefs,"ru") && LanguagePacks.version(c,"ru")>0,"disable retains pack");
        tap("selection.ru");
        for (LanguageProfile p:LanguageProfile.forCode("ru")) {
            step("selection.toggle."+p.mode,5);
            choose(p.mode);
        }
        tap("@保存");
        check(InputChoices.modes(prefs).length==21 && "english".equals(InputChoices.primary(prefs)),
                "restore all layouts without changing primary");
        shortcuts(c);
    }

    private void back() {
        runOnMainSync(new Runnable() { public void run() { current.onBackPressed(); } });
        settle();
    }

    private void presets() {
        String[] ids=InputChoices.modes(prefs);
        String initial=InputChoices.primary(prefs);
        tap("keyboard.presets");
        tap("preset.choice.3");
        step("preset.align",5);
        tap("preset.all");
        step("preset.target.english",2);
        tap("preset.target.t9"); tap("preset.target.english");
        recreate();
        step("preset.target.t9",5); step("preset.target.qwerty",2);
        step("preset.align",5);
        tap("@预览");
        step("keyboard.preview",4);
        check(KeyboardLayout.read(prefs,"t9").preset()==KeyboardLayout.UNIFIED,"preview does not commit");
        tap("@返回");
        step("preset.target.qwerty",2);
        tap("preset.all");
        for (String id:ids) step("preset.target."+id,5);
        tap("@预览"); tap("@保存");
        for (String id:ids) check(KeyboardLayout.read(prefs,id).preset()==KeyboardLayout.BAIDU_KEYS,"bulk apply "+id);
        check(new KeyboardConsistency(prefs).differences.isEmpty(),"Baidu controls agree");
        tap("@撤销");
        for (String id:ids) check(KeyboardLayout.read(prefs,id).preset()==KeyboardLayout.UNIFIED,"bulk undo "+id);
        check(initial.equals(InputChoices.primary(prefs)) && InputChoices.automatic(prefs),"unchanged primary and shortcuts");
    }

    private void shortcuts(Context c) {
        startActivitySync(new Intent().setClassName(c,"com.shurufa.ime.SettingsActivity")
                .putExtra("tab",1).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK|Intent.FLAG_ACTIVITY_NEW_TASK));
        settle();
        check(InputChoices.automatic(prefs) && InputChoices.quick(prefs).size()==9,"automatic grouping");
        presets();
        tap("switch.list");
        tap("switch.menu");
        check(InputChoices.quick(prefs).isEmpty() && !InputChoices.automatic(prefs),"tap for menu");
        for (String mode:new String[]{"english","qwerty","t9"}) tap("switch.toggle."+mode);
        tap("switch.up.t9");
        check(InputChoices.quick(prefs).equals(java.util.Arrays.asList("english","t9","qwerty")),"move up");
        recreate();
        tap("switch.down.english");
        tap("switch.toggle.qwerty");
        check(InputChoices.quick(prefs).equals(java.util.Arrays.asList("t9","english")),"move down and remove");
        tap("switch.auto"); tap("switch.auto");
        check(InputChoices.quick(prefs).equals(java.util.Arrays.asList("t9","english")),"restore custom after automatic");
        tap("switch.menu"); recreate(); tap("switch.restore");
        check(InputChoices.quick(prefs).equals(java.util.Arrays.asList("t9","english")),"restore custom after menu");
        back(); tap("language.zh");
        tap("selection.layout.t9");
        check(!InputChoices.enabled(prefs,"t9") && InputChoices.methods(prefs,"zh").size()==4
                && InputChoices.quick(prefs).equals(java.util.Arrays.asList("english")),"temporarily hide one");
        tap("method.t9");
        step("selection.layout.t9",4);
        back();
        tap("selection.layout.t9");
        check(InputChoices.quick(prefs).equals(java.util.Arrays.asList("t9","english")),"restore shortcut in place");
        tap("selection.language.zh");
        check(!InputChoices.uses(prefs,"zh") && InputChoices.saved(prefs,"zh").size()==5
                && InputChoices.resources(prefs)==(InputChoices.EN|InputChoices.EN_MODEL|InputChoices.KEY_MODEL),
                "suspend language without data loss");
        recreate();
        back();
        tap("keyboard.presets");
        step("preset.target.qwerty",2);
        tap("preset.all");
        step("preset.target.qwerty",5);
        tap("preset.enabled");
        step("preset.target.qwerty",2); step("preset.target.english",5);
        tap("@取消");
        check(!InputChoices.uses(prefs,"zh"),"preset scope does not resume language");
        tap("language.zh");
        tap("selection.language.zh");
        check(InputChoices.resources(prefs)==31 && InputChoices.quick(prefs).equals(java.util.Arrays.asList("t9","english")),
                "restore after restart");
        tap("selection.zh"); tap("selection.toggle.fullhand"); tap("selection.toggle.hand"); tap("@保存");
        step("selection.layout.hand",6);
        step("selection.toggle.hand",5); step("selection.toggle.writing",2);
        tap("@取消");
        check(!InputChoices.enabled(prefs,"hand"),"cancel does not grant recognition");
        step("selection.layout.hand",6); choose("writing"); tap("@保存");
        tap("selection.layout.fullhand");
        check(InputChoices.enabled(prefs,"hand") && InputChoices.enabled(prefs,"fullhand"),"shared writing consent");
        back();
        tap("switch.list"); tap("switch.all");
        check(InputChoices.quick(prefs).size()==21 && InputChoices.quick(prefs).get(0).equals("t9"),
                "include every variant explicitly and preserve existing order");
        tap("switch.auto");
        check(InputChoices.automatic(prefs) && InputChoices.quick(prefs).size()==9 && InputChoices.modes(prefs).length==21
                && "english".equals(InputChoices.primary(prefs)),"reset shortcut order independently");
    }

    @Override public void onStart() {
        Bundle out=new Bundle();
        int result=0;
        try {
            Context c=getTargetContext();
            check(disposable && "com.shurufa.ime.prediction".equals(c.getPackageName()),"disposable preview only");
            if (bundled) {
                check(c.checkSelfPermission("android.permission.INTERNET")==android.content.pm.PackageManager.PERMISSION_DENIED,
                        "offline preview has no network permission");
            } else if (!live || restart) fixture();
            else check(!LanguagePacks.BASE.startsWith("https://preview.invalid/"),"connected build required");
            prefs=c.getSharedPreferences("settings",Context.MODE_PRIVATE);
            if (!restart) check(!prefs.getBoolean("onboarded",false) && !InputChoices.managed(prefs),"new preview only");
            I18n.change(c,locale);
            Intent open=new Intent().setClassName(c,"com.shurufa.ime.SettingsActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK);
            Activity a=startActivitySync(open);
            settle();
            if (!restart) setup();
            else {
                check(prefs.getBoolean("onboarded",false) && InputChoices.modes(prefs).length==21,"offline restore");
                check("english".equals(InputChoices.primary(prefs)),"primary restored");
                check(requests==0,"no traffic on restart");
            }
            if (restart) settings(c);
            check(InputChoices.codes(prefs).size()==9,"all languages available");
            String expected;
            try (InputStream input=bundled ? c.getAssets().open("languages/manifest.json")
                    : getContext().getAssets().open("manifest.json")) {
                expected=new String(ShurufaIME.readAll(input),java.nio.charset.StandardCharsets.UTF_8);
            }
            SharedPreferences receipts=c.getSharedPreferences("prelude_languages",Context.MODE_PRIVATE);
            for (String code:LanguageProfile.FIRST) {
                check(expected.equals(receipts.getString("signed_"+code,"")),"unexpected receipt "+code);
                LanguageProfile p=LanguageProfile.forCode(code).get(0);
                LanguageEngine engine=LanguagePacks.engine(c,code);
                check(engine.code.equals(p.code),"validated "+code);
            }
            check(!restart || requests==0,"no second download");
            out.putInt("verifiedReceipts",LanguageProfile.FIRST.length);
            out.putString("transport",restart ? "offline" : bundled ? "bundled" : live ? "https" : "fixture");
            out.putString("result","ok");
            result=-1;
        } catch (Throwable failure) {
            java.io.StringWriter trace=new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(trace));
            out.putString("failure",trace.toString());
        }
        out.putInt("requests",requests);
        out.putInt("packAttempts",downloads);
        out.putInt("checks",checks);
        finish(result,out);
    }
}
