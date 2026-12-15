package com.shurufa.ime;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Real DocumentsUI round-trip on a freshly installed offline preview in an empty
 * AOSP emulator. Refuses any existing record files/lock. All input is artificial. */
public final class RecordUiTest extends Instrumentation {
    private static final String PASS="QA 七語 한글 5678";
    private static final String LOCK=UUID.randomUUID().toString();
    private static final String NAME="Prelude-QA-"+UUID.randomUUID().toString().substring(0,10)+".plr";
    private Activity screen;
    private UiAutomation automation;
    private boolean disposable;
    private String locale;
    private int checks;
    private Throwable failure;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        locale=args==null ? "en" : args.getString("locale","en");
        disposable=args!=null && "yes".equals(args.getString("disposable"));
        start();
    }

    private void check(boolean b,String label) {
        if (!b) throw new AssertionError(label);
        checks++;
    }

    private Object field(Object object,String name) throws Exception {
        Field f=object.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(object);
    }

    private interface Action { void run() throws Exception; }
    private void ui(final Action action) throws Exception {
        runOnMainSync(new Runnable() { public void run() {
            try { action.run(); } catch (Throwable t) { failure=t; }
        } });
        if (failure!=null) throw new IllegalStateException(failure);
        waitForIdleSync();
        SystemClock.sleep(90);
    }

    private View page() { return screen.getWindow().getDecorView(); }
    private boolean locked() throws Exception {
        return !((Boolean)field(screen,"recordsUnlocked")) && page().findViewWithTag("records.export")==null;
    }
    private View dialog() throws Exception {
        List<?> list=(List<?>)field(field(screen,"ui"),"sensitive");
        for (int i=list.size()-1;i>=0;i--) {
            Dialog d=(Dialog)list.get(i);
            if (d.isShowing()) {
                check((d.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE)!=0,"dialog secure");
                return d.getWindow().getDecorView();
            }
        }
        return null;
    }

    private View find(View root,String text) {
        if (root==null) return null;
        if (text==null && root instanceof EditText) return root;
        if (text!=null && root instanceof TextView && root.isClickable()
                && text.contentEquals(((TextView)root).getText())) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group=(ViewGroup)root;
            for (int i=0;i<group.getChildCount();i++) {
                View v=find(group.getChildAt(i),text);
                if (v!=null) return v;
            }
        }
        return null;
    }

    private void unlock() throws Exception {
        ui(new Action() { public void run() throws Exception {
            check(locked() && (screen.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE)!=0,"locked");
            EditText field=(EditText)find(page(),null);
            field.setText(LOCK);
            find(page(),I18n.t("解锁")).performClick();
        } });
        ui(new Action() { public void run() throws Exception { check(!locked() && page().findViewWithTag("records.export").getHeight()>0,"unlocked record actions"); } });
    }

    private void password(View root,String tag,String value) {
        EditText field=root.findViewWithTag(tag);
        check(!field.isSaveEnabled() && field.getImportantForAutofill()==View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
                "transient backup secret");
        field.setText(value);
    }

    private void waitDialog(String tag) throws Exception {
        for (int i=0;i<160;i++) {
            final boolean[] found={false};
            ui(new Action() { public void run() throws Exception {
                View v=dialog();
                found[0]=v!=null && v.findViewWithTag(tag)!=null;
            } });
            if (found[0]) return;
        }
        throw new AssertionError("expected dialog "+tag);
    }

    private AccessibilityNodeInfo match(AccessibilityNodeInfo node,String label) {
        if (node==null || !String.valueOf(node.getPackageName()).equals("com.android.documentsui")) return null;
        CharSequence text=node.getText();
        if (label==null && node.isEditable()) return node;
        if (label!=null && text!=null && text.toString().equalsIgnoreCase(label)) return node;
        for (int i=0;i<node.getChildCount();i++) {
            AccessibilityNodeInfo found=match(node.getChild(i),label);
            if (found!=null) return found;
        }
        return null;
    }

    private AccessibilityNodeInfo document(String label) {
        for (int i=0;i<120;i++) {
            SystemClock.sleep(125);
            AccessibilityNodeInfo result=match(automation.getRootInActiveWindow(),label);
            if (result!=null) return result;
        }
        throw new AssertionError(label==null ? "picker name" : label.equals(NAME) ? "picker fixture" : "picker save");
    }
    private void choose(String label) {
        AccessibilityNodeInfo node=document(label);
        while (node!=null && !node.isClickable()) node=node.getParent();
        check(node!=null && node.performAction(AccessibilityNodeInfo.ACTION_CLICK),"picker click");
        SystemClock.sleep(1200);
    }

    private static View text(View root,String label) {
        if (root instanceof TextView && label.contentEquals(((TextView)root).getText())) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group=(ViewGroup)root;
            for (int i=0;i<group.getChildCount();i++) {
                View hit=text(group.getChildAt(i),label);
                if (hit!=null) return hit;
            }
        }
        return null;
    }

    private void recordsLanguage(final String code) throws Exception {
        ui(new Action(){ public void run(){
            page().findViewWithTag("records.language").performClick();
        }});
        ui(new Action(){ public void run() throws Exception {
            View item=text(dialog(),I18n.name(code));
            while (item!=null && !item.isClickable())
                item=item.getParent() instanceof View ? (View)item.getParent() : null;
            check(item!=null && item.performClick(),"select records language "+code);
        }});
    }

    private void isolate(final Context c) throws Exception {
        ui(new Action(){ public void run() throws Exception {
            check(text(page(),"星河工坊")!=null && text(page(),"sample")==null,"Chinese-only list");
            ((EditText)page().findViewWithTag("records.search")).setText("星河");
        }});
        recordsLanguage("en");
        ui(new Action(){ public void run() throws Exception {
            check(((EditText)page().findViewWithTag("records.search")).length()==0 && text(page(),"星河工坊")==null
                    && text(page(),"sample")!=null,"English-only list and no previous query");
            page().findViewWithTag("records.export").performClick();
        }});
        ui(new Action(){ public void run() throws Exception {
            View root=dialog();
            for (int id:new int[]{1,2,4})
                check(((CheckBox)root.findViewWithTag("records.section."+id)).isChecked()==(id==4),"scope English export");
            find(root,I18n.t("取消")).performClick();
        }});
        recordsLanguage("ko");
        ui(new Action(){ public void run() throws Exception {
            check(text(page(),"안녕하세요")!=null && text(page(),"sample")==null && text(page(),"merci")==null
                    && page().findViewWithTag("records.export")==null,"Korean preferences only");
            find(page(),I18n.t("全部清空")).performClick();
        }});
        ui(new Action(){ public void run() throws Exception { find(dialog(),I18n.t("清空")).performClick(); }});
        ui(new Action(){ public void run() throws Exception {
            check(c.getSharedPreferences("settings",0).getString("language_counts_ko","").isEmpty()
                    && c.getSharedPreferences("settings",0).getString("language_counts_fr","").contains("merci"),
                    "scoped clearing");
        }});
        recordsLanguage("zh");
    }

    private void export() throws Exception {
        ui(new Action() { public void run() throws Exception { page().findViewWithTag("records.export").performClick(); } });
        ui(new Action() { public void run() throws Exception {
            View view=dialog();
            for (int id:new int[]{1,2,4}) {
                CheckBox section=view.findViewWithTag("records.section."+id);
                check(section.isChecked()==(id!=4),"only the selected language is checked initially");
                if (id==4) section.performClick();
            }
            password(view,"records.password","123");
            find(view,I18n.t("选择保存位置")).performClick();
            check(view.findViewWithTag("records.status").getVisibility()==View.VISIBLE,"reject short password");
            password(view,"records.password",PASS); password(view,"records.repeat","mismatch");
            find(view,I18n.t("选择保存位置")).performClick();
            check(((EditText)view.findViewWithTag("records.repeat")).length()==0,"reject mismatched password");
            password(view,"records.repeat",PASS);
            find(view,I18n.t("选择保存位置")).performClick();
        } });
        AccessibilityNodeInfo filename=document(null);
        Bundle value=new Bundle();
        value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,NAME);
        check(filename.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,value),"unique fixture name");
        SystemClock.sleep(250);
        choose("Save");
        ui(new Action() { public void run() throws Exception { check(locked() && dialog()==null,"lock after export"); } });
    }

    private void startImport(boolean bad) throws Exception {
        ui(new Action() { public void run() throws Exception { page().findViewWithTag("records.import").performClick(); } });
        choose(NAME);
        ui(new Action() { public void run() throws Exception { check(locked() && dialog()==null,"no preview before unlock"); } });
        unlock();
        waitDialog("records.password");
        if (bad) {
            ui(new Action() { public void run() throws Exception {
                View v=dialog();
                password(v,"records.password","deliberately wrong");
                find(v,I18n.t("预览")).performClick();
            } });
            boolean refused=false;
            for (int i=0;i<120 && !refused;i++) {
                boolean[] ok={false};
                ui(new Action() { public void run() throws Exception {
                    View v=dialog();
                    ok[0]=v!=null && v.findViewWithTag("records.password")!=null
                            && v.findViewWithTag("records.password").isEnabled()
                            && ((TextView)v.findViewWithTag("records.status")).getText().toString().equals(I18n.t("备份密码错误或文件无效"));
                } });
                refused=ok[0];
            }
            check(refused,"wrong password rejected");
        }
        ui(new Action() { public void run() throws Exception {
            View v=dialog();
            password(v,"records.password",PASS);
            find(v,I18n.t("预览")).performClick();
        } });
        waitDialog("records.section.1");
    }

    private void runTest(Context c) throws Exception {
        File uFile=new File(c.getFilesDir(),"user.tsv"),eFile=new File(c.getFilesDir(),"en_user.tsv");
        check(disposable && "ranchu".equals(Build.HARDWARE) && Build.VERSION.SDK_INT>=30
                && c.getPackageName().equals("com.shurufa.ime.prediction")
                && LanguagePacks.BASE.startsWith("https://preview.invalid/"),"fresh disposable emulator required");
        check(!uFile.exists() && !eFile.exists() && !RecordLock.hasPassword(c),"existing records or lock");
        automation=getUiAutomation();
        I18n.change(c,locale);
        c.getSharedPreferences("settings",0).edit().putBoolean("onboarded",true).putBoolean("lock_bio",false).commit();
        RecordLock.setPassword(c,LOCK);
        final UserModel u=ShurufaIME.userStore(c);
        Method store=ShurufaIME.class.getDeclaredMethod("englishStore",Context.class);
        store.setAccessible(true);
        final EnglishEngine en=(EnglishEngine)store.invoke(null,c);
        check(u.recordCount()==0 && u.wordCount()==0 && en.userWordCount()==0,"empty fixture");
        ReviewHistory.Row r=u.learnSentence("星河工坊","xing he/gong fang",null);
        u.learnSentence("测试文字","ce shi wen zi",r);
        u.learnWord(null,r.text,null,System.currentTimeMillis()/1000);
        u.putPhrase(r.text,"xing he gong fang");
        u.updateReviewed(uFile,Arrays.asList(r),true,0,System.currentTimeMillis());
        en.learn(null,"sample"); en.save(eFile);
        c.getSharedPreferences("settings",0).edit().putString("language_counts_ko","3\t안녕하세요\n")
                .putString("language_counts_fr","2\tmerci\n").apply();
        screen=startActivitySync(new Intent().setClassName(c,"com.shurufa.ime.SettingsActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK).putExtra("tab",2));
        unlock();
        isolate(c);
        export();
        unlock();
        check(u.recordCount()==2 && en.userWordCount()==1,"export did not mutate fixture");
        u.clear(); en.clearUser();
        u.learnSentence("保留本机","bao liu ben ji");
        u.save(uFile); en.save(eFile);
        startImport(true);
        ui(new Action() { public void run() throws Exception {
            View v=dialog();
            find(v,I18n.t("取消")).performClick();
            check(u.recordCount()==1 && u.wordCount()==0 && en.userWordCount()==0,"cancel does not import");
        } });
        startImport(false);
        ui(new Action() { public void run() throws Exception {
            View v=dialog();
            check(u.recordCount()==1 && u.wordCount()==0 && en.userWordCount()==0,"no changes before confirmation");
            check(((CheckBox)v.findViewWithTag("records.section.1")).isChecked(),"history default");
            for (int id:new int[]{2,4}) {
                CheckBox item=v.findViewWithTag("records.section."+id);
                check(!item.isChecked(),"word restoration is opt-in");
                item.performClick();
            }
            find(v,I18n.t("合并记录")).performClick();
        } });
        for (int i=0;i<60 && u.recordCount()!=3;i++) SystemClock.sleep(120);
        check(u.recordCount()==3 && u.records().get(0).text.equals("保留本机") && u.reviewed().selected.isEmpty()
                && u.isPhrase("星河工坊") && en.hasUserWord("sample"),"confirmed merge and review reset");
        startImport(false);
        ui(new Action() { public void run() throws Exception {
            View v=dialog();
            check(find(v,I18n.t("合并记录"))==null && !v.findViewWithTag("records.section.1").isEnabled(),"duplicate-only preview");
            find(v,I18n.t("完成")).performClick();
        } });
        UserModel disk=new UserModel(); disk.load(uFile);
        EnglishEngine reloaded=new EnglishEngine(); reloaded.loadUser(eFile);
        check(disk.recordCount()==3 && disk.reviewed().selected.isEmpty() && reloaded.hasUserWord("sample"),"persisted records");
        ui(new Action() { public void run() throws Exception { screen.finish(); } });
    }

    @Override public void onStart() {
        Bundle out=new Bundle();
        int result=0;
        out.putString("fixture",NAME);
        try {
            runTest(getTargetContext());
            result=-1;
        } catch (Throwable t) {
            out.putString("failure",android.util.Log.getStackTraceString(t));
        }
        out.putInt("checks",checks);
        finish(result,out);
    }
}
