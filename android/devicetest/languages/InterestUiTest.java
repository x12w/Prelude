package com.shurufa.ime;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.ListView;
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
                check(v.isEnabled() && v.performClick(),"click "+name);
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

    private void open() {
        Intent i=new Intent().setClassName(getTargetContext(),"com.shurufa.ime.InterestActivity")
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
        click("apply");
        closed();
        Set<String> expected=new LinkedHashSet<>();
        catalog.bundles.get("naruto-all").select(expected,true);
        check(PredictionUpdates.chosenInterests(context).equals(expected),"saved member IDs");
        open();
        selected(count,false);
        click("tab.2");
        click("bulk");
        confirm("取消");
        selected(count,false);
        click("bulk");
        confirm("清空选择");
        selected(0,true);
        click("apply");
        closed();
        check(PredictionUpdates.chosenInterests(context).isEmpty(),"clear selection");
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
            catalog=InterestCatalog.browse(PredictionUpdates.interestAssets(context));
            before=PredictionUpdates.chosenInterests(context);
            locale=context.getSharedPreferences("settings",0).getString(I18n.PREF,"");
            I18n.change(context,args.getString("locale","zh"));
            PredictionUpdates.saveInterests(context,catalog,before,Collections.<String>emptySet());
            openSelection(context);
            searchAndApply(context);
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
                    PredictionUpdates.saveInterests(context,catalog,PredictionUpdates.chosenInterests(context),before);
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
