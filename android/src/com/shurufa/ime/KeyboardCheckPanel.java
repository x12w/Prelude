package com.shurufa.ime;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Settings-only notice. No keyboard, onboarding or language download changes
 * a user's saved canvas without the selection and preview below. */
final class KeyboardCheckPanel extends LinearLayout implements SharedPreferences.OnSharedPreferenceChangeListener {
    private final SettingsActivity host;
    private final PreludeUi ui;
    private final SharedPreferences prefs;
    private final boolean manual;
    private final String language,mode;
    private final Runnable update=new Runnable() { public void run() {
        if (isAttachedToWindow()) refresh(new KeyboardConsistency(prefs));
    } };

    KeyboardCheckPanel(SettingsActivity host,PreludeUi ui,SharedPreferences prefs,KeyboardConsistency report,
                       boolean manual,String language,String mode) {
        super(host);
        this.host=host; this.ui=ui; this.prefs=prefs; this.manual=manual;
        this.language=language; this.mode=mode;
        setOrientation(VERTICAL);
        refresh(report);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        prefs.registerOnSharedPreferenceChangeListener(this);
    }
    @Override protected void onDetachedFromWindow() {
        prefs.unregisterOnSharedPreferenceChangeListener(this);
        removeCallbacks(update);
        super.onDetachedFromWindow();
    }
    @Override public void onSharedPreferenceChanged(SharedPreferences p,String key) {
        if (KeyboardSize.setting(key) || InputChoices.REVISION.equals(key) || LanguagePacks.REVISION.equals(key) || KeyboardConsistency.KEEP.equals(key)) {
            removeCallbacks(update);
            post(update);
        }
    }

    private static String owner(KeyboardLayout page) {
        return page.profile!=null ? page.profile.code : page.mode.equals("english") ? "en" : "zh";
    }
    static String name(KeyboardLayout page) {
        return I18n.name(owner(page))+" · "+SettingsActivity.methodName(page.mode);
    }
    private boolean relevant(KeyboardConsistency report) {
        if (language==null) return true;
        for (KeyboardConsistency.Entry e:report.differences)
            if (mode==null ? language.equals(owner(e.page)) : mode.equals(e.page.mode)) return true;
        return false;
    }
    private void refresh(KeyboardConsistency report) {
        removeAllViews();
        int n=report.differences.size();
        boolean alert=n>0 && !report.kept(prefs) && relevant(report);
        android.content.res.Configuration screen=getResources().getConfiguration();
        List<KeyboardLayout> small=new ArrayList<>();
        if (mode==null) for (KeyboardLayout page:report.crowded(screen.screenWidthDp,screen.screenHeightDp))
            if (language==null || language.equals(owner(page))) small.add(page);
        setVisibility(VISIBLE);
        if (!small.isEmpty()) {
            final String[] labels=new String[small.size()];
            for (int i=0;i<labels.length;i++) labels[i]=name(small.get(i));
            final PreludeUi.OnPick open=new PreludeUi.OnPick() { public void pick(int index) {
                host.openKeyboardEditor(small.get(index).mode,KeyboardSizeActivity.OPEN_LAYOUT);
            } };
            LinearLayout issues=host.card();
            TextView item=host.row(issues,R.drawable.ic_tune,I18n.t("按键过小")+" · "+labels.length,
                    labels.length==1 ? labels[0] : I18n.t("调整布局"),new OnClickListener() {
                public void onClick(View v) {
                    if (labels.length==1) open.pick(0);
                    else ui.choice(I18n.t("按键过小"),labels,-1,open).show();
                }
            });
            item.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,ui.danger,19),null);
            ((View)item.getParent()).setTag("keyboard.small");
            addView(issues);
        }
        if (report.total()<2 || !manual && !alert) {
            if (small.isEmpty()) setVisibility(GONE);
            return;
        }
        String text=n==0 ? I18n.format("%d 个键盘的常用键位置一致",report.total())
                : I18n.format("%d 个键盘的常用键位置不同",n);
        if (alert) text+="\n"+I18n.t("查看差异，选择保留或调整");
        LinearLayout group=host.card();
        TextView label=host.row(group,R.drawable.ic_tune,I18n.t("键位检查"),text,new OnClickListener() {
            public void onClick(View v) { show(new KeyboardConsistency(prefs)); }
        });
        ((View)label.getParent()).setTag("keyboard.check");
        label.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,alert ? ui.accent : ui.dim,19),null);
        setPadding(0,ui.px(manual ? 10 : 4),0,ui.px(8));
        addView(group);
    }

    private CheckBox choice(LinearLayout list,String name,String tag,boolean selected) {
        CheckBox check=new CheckBox(host);
        check.setText(name);
        check.setTag(tag);
        check.setTextColor(ui.text);
        check.setTextSize(15);
        check.setMinHeight(ui.px(42));
        check.setPadding(ui.px(6),ui.px(5),0,ui.px(2));
        check.setSaveEnabled(false);
        check.setChecked(selected);
        check.setButtonTintList(ColorStateList.valueOf(ui.accent));
        list.addView(check);
        return check;
    }
    private void note(LinearLayout list,String text) {
        TextView sub=ui.label(text,13,ui.dim,false);
        sub.setPadding(ui.px(38),0,0,ui.px(8));
        list.addView(sub);
    }

    private void show(final KeyboardConsistency report) {
        if (report.differences.isEmpty()) {
            ui.textDialog(I18n.t("键位检查"),I18n.format("%d 个键盘的常用键位置一致",report.total())).show();
            return;
        }
        final LinkedHashMap<String,CheckBox> choices=new LinkedHashMap<>();
        LinearLayout list=host.column();
        boolean hasSize=false;
        final List<String> shortcuts=InputChoices.quick(prefs);
        List<KeyboardConsistency.Entry> sorted=new ArrayList<>(report.differences);
        java.util.Collections.sort(sorted,new java.util.Comparator<KeyboardConsistency.Entry>() {
            private int position(String id) {
                int index=shortcuts.indexOf(id);
                return index<0 ? shortcuts.size() : index;
            }
            public int compare(KeyboardConsistency.Entry a,KeyboardConsistency.Entry b) {
                return position(a.page.mode)-position(b.page.mode);
            }
        });
        for (KeyboardConsistency.Entry e:sorted) {
            boolean customized=e.page.preset()<0;
            CheckBox box=choice(list,name(e.page),"align."+e.page.mode,!customized && e.layout);
            choices.put(e.page.mode,box);
            ArrayList<String> parts=new ArrayList<>();
            int index=shortcuts.indexOf(e.page.mode);
            if (index>=0) parts.add(I18n.t("点按切换")+" "+(index+1));
            if (customized) parts.add(I18n.t("自定"));
            if (e.size) { parts.add(I18n.t("尺寸")); hasSize=true; }
            for (String id:e.keys) parts.add(I18n.t(id.equals("LANG") ? "切换语言" : e.page.label(id)));
            note(list,String.join(" · ",parts));
        }
        final CheckBox sizes=hasSize ? choice(list,I18n.t("同时恢复标准尺寸"),"align.size",false) : null;
        if (hasSize) note(list,I18n.t("仅调整所选键盘中的尺寸差异")+" · 54 dp · 100%");
        final Dialog[] dialog=new Dialog[1];
        dialog[0]=ui.dialog(I18n.t("键位检查"),I18n.t("按键位置从底部对比。选中要调整的键盘，或保留当前布局，直到键位再次变化。"),list,
                new PreludeUi.Btn(I18n.t("保留"),0,new Runnable() { public void run() { report.keep(prefs); host.refreshKeyboardLayouts(); } }),
                new PreludeUi.Btn(I18n.t("预览"),1,new Runnable() { public void run() {
                    LinkedHashSet<String> selected=new LinkedHashSet<>();
                    for (Map.Entry<String,CheckBox> pair:choices.entrySet()) if (pair.getValue().isChecked()) selected.add(pair.getKey());
                    if (selected.isEmpty()) { host.toast(I18n.t("请选择要调整的键盘")); return; }
                    boolean size=sizes!=null && sizes.isChecked();
                    for (KeyboardConsistency.Entry e:report.differences)
                        if (e.size && !e.layout && selected.contains(e.page.mode) && !size) {
                            host.toast(I18n.t("仅有尺寸差异，请勾选恢复标准尺寸")); return;
                        }
                    KeyboardConsistency.Change change=report.prepare(prefs,selected,size);
                    dialog[0].dismiss();
                    if (change.after.isEmpty()) { host.toast(I18n.t("键位已变化，请重新检查")); return; }
                    Map<String,KeyboardLayout> targets=new LinkedHashMap<>();
                    for (KeyboardConsistency.Entry entry:sorted) targets.put(entry.page.mode,entry.page);
                    String message=report.reference==KeyboardLayout.UNIFIED
                            ? I18n.t("选中键盘的冲突键将按统一预设重排。无法容纳时会重置该键盘的布局。保留符号映射和配色。")
                            : I18n.t(KeyboardLayout.PRESETS[report.reference])+" · "+I18n.t("对齐常用键");
                    confirm(host,ui,prefs,change,targets,message,new Runnable(){ public void run(){ show(report); } }).show();
                } },false));
        dialog[0].show();
    }

    static Dialog confirm(final SettingsActivity host,final PreludeUi ui,final SharedPreferences prefs,
                          final KeyboardConsistency.Change change,Map<String,KeyboardLayout> targets,
                          String message,Runnable back) {
        List<String> names=new ArrayList<>();
        LinearLayout preview=host.column();
        for (KeyboardLayout current:targets.values()) if (change.after.containsKey(current.mode)) {
            KeyboardLayout next=KeyboardLayout.decode(current.mode,change.after.get(current.mode),false);
            if (next==null) return ui.textDialog(I18n.t("键位检查"),I18n.t("键位已变化，请重新检查"));
            names.add(name(current));
            String heading=name(current)+(current.preset()<0 ? " · "+I18n.t("自定") : "");
            TextView label=ui.label(heading,15,ui.text,true);
            label.setPadding(0,ui.px(12),0,ui.px(6));
            preview.addView(label);
            LinearLayout pair=new LinearLayout(host);
            for (int side=0;side<2;side++) {
                KeyboardLayout page=side==0 ? current : next;
                LinearLayout column=host.column();
                column.setBackground(ui.round(ui.card,12));
                column.addView(new KeyboardKeyPreview(ui,page,side==0 ? next : current),new LayoutParams(-1,ui.px(88)));
                TextView spec=ui.label(I18n.t(side==0 ? "当前" : "调整后")+" · "+page.size.row+" dp · "+page.size.width+"%",12,ui.dim,false);
                spec.setPadding(ui.px(6),0,ui.px(6),ui.px(8));
                spec.setGravity(android.view.Gravity.CENTER);
                column.addView(spec);
                LayoutParams slot=new LayoutParams(0,-1,1);
                if (side!=0) slot.leftMargin=ui.px(6);
                pair.addView(column,slot);
            }
            preview.addView(pair);
        }
        preview.setTag("keyboard.preview");
        return ui.dialog(I18n.t("确认调整键位"),message,preview,
                new PreludeUi.Btn(I18n.t("返回"),0,back),
                new PreludeUi.Btn(I18n.t("保存"),1,new Runnable(){ public void run(){
                    if (!change.write(prefs,false)) { host.toast(I18n.t("键位已变化，请重新检查")); return; }
                    host.refreshKeyboardLayouts();
                    String result=names.size()>3 ? I18n.format("已调整 %d 个键盘",names.size()) : String.join("\n",names);
                    ui.dialog(I18n.t("已调整键位"),result,null,
                            new PreludeUi.Btn(I18n.t("撤销"),0,new Runnable(){ public void run(){
                                if (!change.write(prefs,true)) host.toast(I18n.t("键位已变化，请重新检查"));
                                else host.refreshKeyboardLayouts();
                            } }),new PreludeUi.Btn(I18n.t("完成"),1,null)).show();
                } }));
    }
}
