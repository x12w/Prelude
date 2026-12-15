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
    private static final String[] RENDER = {"showTab","go","changeTab"};
    private static final int[] PAGES = {5,7,4};
    private String filter;
    private final Set<String> warnings=new LinkedHashSet<>();
    private int screens, labels;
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
        boolean foreign=!I18n.current().equals("zh") && !I18n.current().equals("ja");
        if ((text.length()>1 && !I18n.t(text).equals(text)) ||
                foreign && java.util.regex.Pattern.compile("[一-鿿]{2,}").matcher(cleaned).find())
            warnings.add(id+" untranslated"+identify(text));
        if (v.getWidth()<=t.getCompoundPaddingLeft()+t.getCompoundPaddingRight()) warnings.add(id+" no width"+identify(text));
        if (l.getHeight()+t.getCompoundPaddingTop()+t.getCompoundPaddingBottom()>v.getHeight()+3)
            warnings.add(id+" clipped height"+identify(text));
        for (int line=0;line<l.getLineCount();line++) {
            if (l.getEllipsisCount(line)>0) warnings.add(id+" ellipsis "+t.getWidth()+"px"+identify(text));
        }
    }

    private void exercise(final String locale, final int i) throws Exception {
        Context c=getTargetContext();
        final Activity a=startActivitySync(new Intent().setClassName(c,"com.shurufa.ime."+SCREENS[i])
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
        try {
            final Method go=a.getClass().getDeclaredMethod(RENDER[i],int.class);
            go.setAccessible(true);
            for (int j=0;j<PAGES[i];j++) {
                final int page=j;
                runOnMainSync(new Runnable(){ public void run(){
                    try { go.invoke(a,page); } catch(Exception e){ error=e; }
                }});
                if (error!=null) throw new IllegalStateException(error);
                waitForIdleSync();
                android.os.SystemClock.sleep(80);
                runOnMainSync(new Runnable(){ public void run(){
                    try {
                        if (!I18n.current().equals(locale)) throw new AssertionError("locale "+locale);
                        inspect(a.getWindow().getDecorView(),locale+"/"+i+"/"+page);
                        screens++;
                    } catch(Throwable t){ error=t; }
                }});
                if (error!=null) throw new IllegalStateException(error);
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
            if (!c.getPackageName().equals("com.shurufa.ime.prediction") ||
                    !LanguagePacks.BASE.startsWith("https://preview.invalid/")) throw new AssertionError("preview only");
            SharedPreferences prefs=c.getSharedPreferences("settings",0);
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
