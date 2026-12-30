package com.shurufa.ime;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** Disposable preview only. Exercises real picker views, not a second implementation of the UI. */
public final class InterestUiTest extends Instrumentation {
    private Activity screen;
    private Bundle args;
    private Throwable error;
    private int checks;
    private InterestCatalog catalog;

    @Override public void onCreate(Bundle options) {
        super.onCreate(options);
        args=options==null ? new Bundle() : options;
        start();
    }

    private void check(boolean ok,String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private void ui(final Runnable operation) {
        runOnMainSync(new Runnable() {
            public void run() {
                try { operation.run(); } catch (Throwable failure) { error=failure; }
            }
        });
        if (error!=null) throw new AssertionError(error);
        waitForIdleSync();
    }

    private View tag(String name) {
        View v=screen.getWindow().getDecorView().findViewWithTag("interests."+name);
        check(v!=null && v.isShown() && v.getHeight()>0 && v.getWidth()>0,"not visible "+name);
        return v;
    }

    private void click(final String name) {
        ui(new Runnable() {
            public void run() {
                View v=tag(name);
                if (v instanceof Switch) {
                    Switch sw=(Switch)v;
                    check(sw.isEnabled(),"enabled "+name);
                    boolean previous=sw.isChecked();
                    sw.performClick(); // No OnClickListener when using a checked-change listener.
                    check(sw.isChecked()!=previous,"toggle "+name);
                } else check(v.isEnabled() && v.performClick(),"click "+name);
            }
        });
    }

    private void slideOff(final String name) {
        ui(new Runnable() {
            public void run() {
                Switch sw=(Switch)tag(name);
                check(sw.isEnabled() && sw.isChecked(),"switch enabled");
                long start=SystemClock.uptimeMillis();
                for (int i=0;i<=7;i++) {
                    int action=i==0 ? MotionEvent.ACTION_DOWN : i==7 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
                    MotionEvent touch=MotionEvent.obtain(start,start+i*24,action,
                            sw.getWidth()*(.8f-.1f*i),sw.getHeight()*.5f,0);
                    sw.dispatchTouchEvent(touch);
                    touch.recycle();
                }
                check(!sw.isChecked(),"drag thumb without a click");
            }
        });
    }

    private void query(final String key) {
        ui(new Runnable() {
            public void run() { ((TextView)tag("search")).setText(key); }
        });
        SystemClock.sleep(160);
        waitForIdleSync();
    }

    private boolean button(View v,String text) {
        if (v instanceof TextView && v.isClickable() && v.isShown() && text.contentEquals(((TextView)v).getText()))
            return v.performClick();
        if (v instanceof ViewGroup) {
            ViewGroup group=(ViewGroup)v;
            for (int i=0;i<group.getChildCount();i++) if (button(group.getChildAt(i),text)) return true;
        }
        return false;
    }

    private void confirm(final String label) {
        ui(new Runnable() {
            public void run() {
                for (View v:WindowInspector.getGlobalWindowViews())
                    if (v!=screen.getWindow().getDecorView() && button(v,I18n.t(label))) return;
                throw new AssertionError("dialog "+label);
            }
        });
    }

    private void open() { open("zh"); }
    private void open(String language) {
        Intent i=new Intent().setClassName(getTargetContext(),"com.shurufa.ime.InterestActivity")
                .putExtra("language",language)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        screen=startActivitySync(i);
        final boolean[] ready={false};
        long end=SystemClock.uptimeMillis()+12000;
        while (!ready[0] && SystemClock.uptimeMillis()<end) {
            SystemClock.sleep(60);
            ui(new Runnable() {
                public void run() {
                    ready[0]=screen.getWindow().getDecorView().findViewWithTag("interests.list")!=null;
                }
            });
        }
        check(ready[0],"catalog loaded");
    }

    private void closed() {
        long end=SystemClock.uptimeMillis()+12000;
        while (!screen.isDestroyed() && SystemClock.uptimeMillis()<end) {
            SystemClock.sleep(60);
            waitForIdleSync();
        }
        check(screen.isDestroyed(),"picker closed");
        screen=null;
    }

    private void selected(final int n,final boolean changed) {
        ui(new Runnable() {
            public void run() {
                check(I18n.format("已选 %d",n).contentEquals(((TextView)tag("tab.2")).getText()),"selection "+n);
                check(tag("apply").isEnabled()==changed,"dirty state "+n);
            }
        });
    }

    private void openSelection(final Context context) {
        open();
        selected(0,false);
        click("category.生活兴趣");
        click("pack.running");
        click("pack.cycling");
        click("back");
        selected(2,true);
        check(PredictionUpdates.chosenInterests(context).isEmpty(),"draft is private");
        click("back");
        confirm("继续编辑");
        selected(2,true);
        click("back");
        confirm("放弃更改");
        closed();
        check(PredictionUpdates.chosenInterests(context).isEmpty(),"discard");
    }

    private void searchAndApply(Context context) {
        open();
        query("riichi");
        click("pack.riichi");
        query("detective");
        click("pack.detective");
        click("tab.2");
        ui(new Runnable() {
            public void run() {
                ListView list=(ListView)tag("list");
                String note=String.valueOf(list.getItemAtPosition(0));
                check(list.getCount()==3 && note.contains("平和") && note.contains("ping he")
                        && note.contains(catalog.packs.get("detective").title),"explain conflicting pronunciations");
            }
        });
        click("pack.detective");
        ui(new Runnable() {
            public void run() { check(((ListView)tag("list")).getCount()==1,"no conflict with one reading"); }
        });
        click("pack.riichi");
        selected(0,false);
        click("tab.0");
        query("66868286");
        ui(new Runnable() {
            public void run() { tag("pack.naruto-memes"); }
        });
        query("not-a-topic-987654321");
        ui(new Runnable() {
            public void run() { check(((ListView)tag("list")).getCount()==1,"no results"); }
        });
        click("clear");
        query("mo tou cun");
        click("preview.naruto-memes");
        ui(new Runnable() {
            public void run() {
                check("mo tou cun".contentEquals(((TextView)tag("search")).getText()),"preview preserves match");
                check(((ListView)tag("list")).getCount()>=2,"filtered terms");
            }
        });
        click("bulk");
        click("back");
        selected(1,true);
        click("tab.1");
        click("bundle.naruto-speech");
        Set<String> speech=new LinkedHashSet<>();
        catalog.bundles.get("naruto-speech").select(speech,true);
        selected(speech.size(),true);
        click("members.naruto-all");
        click("bulk");
        click("back");
        int count=catalog.bundles.get("naruto-all").members.size();
        selected(count,true);
        click("tab.0");
        click("pack.naruto-memes");
        selected(count-1,true);
        click("bulk");
        selected(count,true);
        Set<String> expected=new LinkedHashSet<>();
        catalog.bundles.get("naruto-all").select(expected,true);
        click("apply");
        if (catalog.missing(expected)>0 && UpdateChecks.metered(context)) confirm("继续");
        closed();
        check(PredictionUpdates.chosenInterests(context).equals(expected),"saved member IDs");
        open();
        selected(count,false);
        click("tab.3");
        query("motoucun");
        slideOff("enable.naruto-memes");
        await(context,"naruto-memes",false,true);
        click("enable.naruto-memes");
        await(context,"naruto-memes",true,true);
        click("delete.naruto-memes");
        confirm("取消");
        check(PredictionUpdates.chosenInterests(context).equals(expected),"delete canceled");
        click("delete.naruto-memes");
        confirm("删除");
        await(context,"naruto-memes",false,false);
        selected(count-1,false);
        click("check");
        if (UpdateChecks.metered(context)) confirm("继续");
        await(context,"naruto-memes",false,false);
        click("tab.2");
        click("bulk");
        confirm("取消");
        selected(count-1,false);
        click("bulk");
        confirm("清空选择");
        selected(0,true);
        click("apply");
        closed();
        check(PredictionUpdates.chosenInterests(context).isEmpty(),"clear selection");
    }

    private void await(Context context,String id,boolean on,boolean installed) {
        long end=SystemClock.uptimeMillis()+12000;
        final boolean[] idle={false};
        do {
            SystemClock.sleep(65);
            ui(new Runnable() {
                public void run() { idle[0]=tag("check").isEnabled(); }
            });
        } while (!idle[0] && SystemClock.uptimeMillis()<end);
        check(idle[0] && PredictionUpdates.chosenInterests(context).contains(id)==on,"independent state");
        try {
            check(InterestStore.browse(context).catalog.packs.get(id).downloaded()==installed,"independent file");
        } catch (Exception bad) { throw new AssertionError(bad); }
    }

    private void shot(String key) throws Exception {
        if (!"yes".equals(args.getString("shots"))) return;
        waitForIdleSync();
        // Keep the previous language's download toast out of the screenshot.
        SystemClock.sleep(key.startsWith("preview-") ? 320 : 3100);
        android.graphics.Bitmap bitmap=getUiAutomation().takeScreenshot();
        check(bitmap!=null,"screenshot "+key);
        try (java.io.OutputStream out=new java.io.FileOutputStream(new java.io.File(
                getTargetContext().getExternalFilesDir(null),"locales-"+key+".png"))) {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out),"saved "+key);
        } finally { bitmap.recycle(); }
    }

    // Run first on a fresh offline fixture. The display seed is newer than
    // the first signed catalog, while the second one authorizes the new rows.
    private void upgrade(Context context) throws Exception {
        android.content.SharedPreferences fixture=context.getSharedPreferences("fixture",0);
        check(InterestStore.checked(context)==0,"upgrade needs a fresh preview");
        fixture.edit().putBoolean("earlier",true).commit();
        try {
            check(InterestStore.check(context).forLanguage("en").packs.get("en-valorant").previewOnly(),
                    "available for preview over an older signed directory");
            open("en");
            query("en-valorant");
            selected(0,false);
            ui(new Runnable() { public void run() {
                check(I18n.t("检查更新").contentEquals(((TextView)tag("bulk")).getText()),"no select all on previews");
            }});
            click("pack.en-valorant");
            ui(new Runnable() { public void run() {
                check(I18n.t("检查更新").contentEquals(((TextView)tag("bulk")).getText()),"preview-only detail");
                check(((ListView)tag("list")).getCount()>=4,"show description and examples");
            }});
        } finally { fixture.edit().remove("earlier").commit(); }
        click("bulk");
        if (UpdateChecks.metered(context)) confirm("继续");
        final boolean[] ready={false};
        long end=SystemClock.uptimeMillis()+12000;
        while (!ready[0] && SystemClock.uptimeMillis()<end) {
            SystemClock.sleep(60);
            ui(new Runnable() { public void run() {
                ready[0]=I18n.t("选用词库").contentEquals(((TextView)tag("bulk")).getText());
            }});
        }
        check(ready[0] && InterestStore.installedCount(context)==0,"refresh only makes the pack selectable");
        click("bulk");
        click("back");
        selected(1,true);
        click("pack.en-valorant");
        selected(0,false);
        click("back");
        closed();
    }

    private void localized(Context context) throws Exception {
        String[] packs={"en-gbcraft","ja-genshin","ko-coop","es-lollat","fr-groupe","de-zocken","pt-papo","ru-game","zh-sf"};
        Set<String> expected=new LinkedHashSet<>();
        for (final String id:packs) {
            String code=id.substring(0,2);
            if ("yes".equals(args.getString("native"))) I18n.change(context,code);
            open(code);
            selected(0,false);
            if (code.equals("en")) {
                click("region.en-GB");
                query("crochet");
                ui(new Runnable() { public void run() {
                    check(((ListView)tag("list")).getCount()==1,"British bundle only");
                    tag("pack.en-gbcraft");
                }});
                click("bulk");
                selected(1,true);
                click("region.en-US");
                ui(new Runnable() { public void run() { tag("pack.en-uscraft"); }});
                selected(1,true);
                click("region.en-GB");
                query("");
                shot("regions");
                click("tab.2");
            } else {
                shot(code);
                query(id);
                click("pack."+id);
                selected(1,true);
                click("tab.2");
            }
            click("preview."+id);
            shot("preview-"+code);
            click("back");
            click("apply");
            if (catalog.packs.get(id).local==null && UpdateChecks.metered(context)) confirm("继续");
            closed();
            expected.add(id);
            check(PredictionUpdates.chosenInterests(context).equals(expected),"isolated additions "+code);
        }
        // Downloaded phrases are explicit shortcuts, never dictionary readings.
        java.util.List<String> old=QuickText.list(context);
        try {
            if ("yes".equals(args.getString("native"))) I18n.change(context,"fr");
            open("fr");
            click("tab.2");
            click("preview.fr-groupe");
            click("shortcuts");
            shot("expressions");
            query("mise a jour");
            click("shortcut.mise à jour");
            confirm("取消");
            check(QuickText.list(context).equals(old),"cancelled shortcut");
            click("shortcut.mise à jour");
            confirm("保存");
            check(QuickText.list(context).contains("mise à jour"),"exact spelling in Shortcuts");
            click("shortcut.mise à jour");
            check(QuickText.list(context).size()==old.size()+1,"no duplicate shortcut");
            click("back");
            click("back");
            closed();
            if ("yes".equals(args.getString("native"))) I18n.change(context,"zh");
            open("zh");
            query("SF6");
            click("preview.zh-sf");
            click("shortcut.SF6");
            confirm("保存");
            check(QuickText.list(context).contains("SF6"),"special forms retain case and digits");
            click("back");
            click("back");
            closed();
            check(PredictionUpdates.chosenInterests(context).equals(expected),"no implicit selection");
        } finally { QuickText.save(context,old); }
        open("en");
        selected(1,false);
        click("tab.2");
        click("bulk");
        confirm("清空选择");
        click("apply");
        closed();
        expected.remove("en-gbcraft");
        check(PredictionUpdates.chosenInterests(context).equals(expected),"scoped clear");
        check(InterestStore.installedCount(context,"en")>0,"disabled file retained");
    }

    @Override public void onStart() {
        Context context=getTargetContext();
        Set<String> before=null;
        String locale=null;
        Bundle result=new Bundle();
        int status=Activity.RESULT_CANCELED;
        try {
            check("yes".equals(args.getString("disposable")) && "com.shurufa.ime.prediction".equals(context.getPackageName()),
                    "Use only with a disposable preview");
            InterestStore.Library start=InterestStore.browse(context);
            before=start.chosen;
            locale=context.getSharedPreferences("settings",0).getString(I18n.PREF,"");
            I18n.change(context,args.getString("locale","zh"));
            check(Endpoints.BASE.isEmpty() && InterestSource.available(),"build a PREVIEW_INTERESTS=fixture preview");
            if ("yes".equals(args.getString("upgrade"))) {
                upgrade(context);
                start=InterestStore.browse(context);
            }
            Set<String> prepare=new LinkedHashSet<>();
            prepare.add("riichi");
            prepare.add("detective");
            prepare.removeAll(start.catalog.installed.keySet());
            catalog=InterestStore.change(context,start,Collections.<String>emptySet(),prepare,null,null).catalog;
            if ("yes".equals(args.getString("multilingual"))) localized(context);
            else { openSelection(context); searchAndApply(context); }
            result.putString("result","ok");
            status=Activity.RESULT_OK;
        } catch (Throwable failure) {
            result.putString("failure",android.util.Log.getStackTraceString(failure));
        } finally {
            if (screen!=null && !screen.isDestroyed()) runOnMainSync(new Runnable() {
                public void run() { screen.finish(); }
            });
            if (locale!=null) I18n.change(context,locale);
            if (before!=null) {
                try {
                    InterestStore.Library current=InterestStore.browse(context);
                    Set<String> fetch=new LinkedHashSet<>(before);
                    fetch.removeAll(current.catalog.installed.keySet());
                    InterestStore.change(context,current,before,fetch,null,null);
                } catch (Exception e) {
                    status=Activity.RESULT_CANCELED;
                    result.putString("restoreFailure",e.toString());
                }
            }
        }
        result.putInt("checks",checks);
        finish(status,result);
    }
}
