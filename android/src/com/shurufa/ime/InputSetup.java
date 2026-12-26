package com.shurufa.ime;

import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.Switch;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** First use and resource changes use an isolated draft. Existing selections
 * can be paused and resumed without granting additional resources. */
final class InputSetup {
    private final PreludeUi ui;
    private final SharedPreferences prefs;
    private final String code;
    private final Runnable changed;
    private final LinearLayout body;
    private final LinkedHashMap<String,CheckBox> modes=new LinkedHashMap<>();
    private final CheckBox dictionary,model,keys,writing;
    private final TextView hint;
    private final Dialog dialog;
    private final boolean guide;

    static View manage(final SettingsActivity host,final PreludeUi ui,final String code) {
        SharedPreferences prefs=host.getSharedPreferences("settings",Context.MODE_PRIVATE);
        LinearLayout group=host.card();
        Switch language=toggle(host,ui,code,null);
        TextView state=host.row(group,R.drawable.ic_switch_ime,I18n.t("启用此语言"),
                I18n.t("停用会保留键盘、资源和设置。"),new View.OnClickListener() {
                    public void onClick(View v) { language.toggle(); }
                });
        ((LinearLayout)state.getParent()).addView(language);
        String detail=InputChoices.uses(prefs,code) ? resourceSummary(prefs,code)
                : I18n.t("选择键盘、词库和预测模型");
        TextView name=host.row(group,R.drawable.ic_tune,I18n.t("键盘与资源"),detail,new View.OnClickListener() {
            public void onClick(View v) {
                new InputSetup(ui,code,null).show();
            }
        });
        name.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,ui.dim,19),null);
        ((View)name.getParent()).setTag("selection."+code);
        if (InterestActivity.available(prefs,code)) host.interestLink(group,code);
        return group;
    }

    /** Language and layout switches share validation and roll back pending
     * changes until the explicit resource dialog has been confirmed. */
    static Switch toggle(SettingsActivity host,PreludeUi ui,String code,String mode) {
        SharedPreferences p=host.getSharedPreferences("settings",Context.MODE_PRIVATE);
        Switch item=host.makeSwitch();
        item.setMinHeight(ui.px(48));
        item.setTag(mode==null ? "selection.language."+code : "selection.layout."+mode);
        item.setContentDescription(mode==null ? I18n.name(code) : SettingsActivity.methodName(mode));
        item.setChecked(mode==null ? InputChoices.uses(p,code) : InputChoices.enabled(p,mode));
        item.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton button,boolean on) {
                if (mode==null) {
                    if (on==InputChoices.uses(p,code)) return;
                    if (on ? InputChoices.resume(p,code) : InputChoices.disable(p,code,false)) return;
                } else if (InputChoices.setLayout(p,mode,on)) {
                    if (on && mode.equals("double")) host.chooseScheme(true);
                    return;
                }
                item.setChecked(!on);
                if (!on) { host.toast(I18n.t("请至少选择一种键盘。")); return; }
                InputSetup draft=new InputSetup(ui,code,null);
                if (mode!=null) for (String id:draft.modes.keySet())
                    draft.modes.get(id).setChecked(id.equals(mode) || InputChoices.enabled(p,id));
                draft.show();
            }
        });
        return item;
    }

    static String keyboardSummary(SharedPreferences prefs,String code) {
        List<String> selected=InputChoices.methods(prefs,code);
        if (selected.size()==1) return SettingsActivity.methodName(selected.get(0));
        return I18n.format("已选 %d 种键盘",selected.size());
    }

    static String resourceSummary(SharedPreferences prefs,String code) {
        java.util.ArrayList<String> items=new java.util.ArrayList<>();
        boolean model=InputChoices.uses(prefs,code,InputChoices.CANDIDATES);
        boolean keys=InputChoices.uses(prefs,code,InputChoices.KEYS);
        if (model && keys) items.add(I18n.t("候选与按键预测"));
        else {
            if (model) items.add(I18n.t("候选模型"));
            else if (InputChoices.uses(prefs,code,InputChoices.DICTIONARY)) items.add(I18n.t("基础词库"));
            if (keys) items.add(I18n.t("按键预测"));
        }
        if ("zh".equals(code) && InputChoices.handwriting(InputChoices.saved(prefs,code))) items.add(I18n.t("手写识别"));
        return items.isEmpty() ? I18n.t("仅输入原文") : String.join(" · ",items);
    }

    InputSetup(PreludeUi ui,String code,Runnable changed) {
        this.ui=ui;
        this.code=code;
        this.changed=changed;
        guide=changed!=null;
        prefs=ui.ctx.getSharedPreferences("settings",Context.MODE_PRIVATE);
        body=new LinearLayout(ui.ctx);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setTag("selection.draft."+code);
        List<String> saved=new java.util.ArrayList<>(InputChoices.saved(prefs,code));
        section(I18n.t("选择键盘"));
        for (String mode:KeyboardLayout.modes()) if (code.equals(InputChoices.owner(mode))) {
            CheckBox choice=row(mode,SettingsActivity.methodName(mode),saved.contains(mode),true);
            modes.put(mode,choice);
        }
        section(I18n.t("词库与模型"));
        dictionary=resource(InputChoices.DICTIONARY,I18n.t("基础词库"));
        model=resource(InputChoices.CANDIDATES,I18n.t("候选模型"));
        keys=resource(InputChoices.KEYS,I18n.t("按键预测"));
        writing=row("writing",I18n.t("手写识别"),InputChoices.writing(prefs),false);
        hint=ui.label("",13,ui.dim,false);
        hint.setPadding(ui.px(6),ui.px(10),ui.px(6),ui.px(6));
        hint.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        hint.setTag("selection.hint");
        body.addView(hint);
        if (InputChoices.uses(prefs,code) && (guide && !prefs.getBoolean(OnboardingActivity.DONE,false) || InputChoices.codes(prefs).size()>1)) {
            TextView off=ui.pillButton(I18n.t("停用此语言"),0,new View.OnClickListener() {
                public void onClick(View v) { disable(); }
            });
            off.setTag("selection.disable");
            body.addView(off);
        }
        dialog=ui.dialog(I18n.name(code),null,body,new PreludeUi.Btn(I18n.t("取消"),0,null),
                new PreludeUi.Btn(I18n.t("保存"),1,new Runnable() {
                    public void run() { save(); }
                },false));
        update();
    }

    void show() {
        close(ui);
        ui.inputDraft=this;
        body.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) { }
            public void onViewDetachedFromWindow(View v) {
                if (ui.inputDraft==InputSetup.this) ui.inputDraft=null;
                v.removeOnAttachStateChangeListener(this);
            }
        });
        dialog.show();
    }

    static void close(PreludeUi ui) {
        if (ui!=null && ui.inputDraft!=null) {
            ui.inputDraft.dialog.dismiss();
            ui.inputDraft=null;
        }
    }

    // Save only layout identifiers, option flags and scroll position. A draft
    // must never trigger a download, a language change, or a settings write.
    static void snapshot(PreludeUi ui,android.os.Bundle state) {
        InputSetup d=ui.inputDraft;
        if (d==null || !d.dialog.isShowing()) return;
        state.putString("draft.code",d.code);
        state.putStringArray("draft.layouts",d.selected().toArray(new String[0]));
        state.putBooleanArray("draft.options",new boolean[]{d.dictionary.isChecked(),d.model.isChecked(),
                d.keys.isChecked(),d.writing.isChecked()});
        android.widget.ScrollView scroll=d.scrollParent();
        if (scroll!=null) state.putInt("draft.scroll",scroll.getScrollY());
    }

    private android.widget.ScrollView scrollParent() {
        android.view.ViewParent parent=body.getParent();
        while (parent!=null && !(parent instanceof android.widget.ScrollView)) parent=parent.getParent();
        return (android.widget.ScrollView)parent;
    }

    static void restore(PreludeUi ui,android.os.Bundle state,String detail,Runnable changed) {
        if (state==null || state.getString("draft.code")==null) return;
        String code=state.getString("draft.code");
        if (changed==null && !code.equals(detail)) return;
        String[] layouts=state.getStringArray("draft.layouts");
        boolean[] flags=state.getBooleanArray("draft.options");
        if (layouts==null || flags==null || flags.length!=4) return;
        InputSetup d=new InputSetup(ui,code,changed);
        java.util.List<String> selected=java.util.Arrays.asList(layouts);
        if (d.modes.isEmpty() || !d.modes.keySet().containsAll(selected)) return;
        for (String id:d.modes.keySet()) d.modes.get(id).setChecked(selected.contains(id));
        d.dictionary.setChecked(flags[0]);
        d.model.setChecked(flags[1]);
        d.keys.setChecked(flags[2]);
        d.writing.setChecked(flags[3]);
        d.show();
        android.widget.ScrollView scroll=d.scrollParent();
        if (scroll!=null) PreludeUi.restoreScroll(scroll,state.getInt("draft.scroll",0));
    }

    private void section(String title) {
        TextView section=ui.label(title,14,ui.accent,true);
        section.setPadding(ui.px(6),ui.px(10),ui.px(6),ui.px(6));
        body.addView(section);
    }

    private CheckBox resource(String option,String name) {
        return row(option,name,InputChoices.option(prefs,code,option),false);
    }

    private CheckBox row(String id,String name,boolean selected,boolean layout) {
        CheckBox choice=new CheckBox(ui.ctx);
        choice.setText(name);
        choice.setContentDescription(name);
        choice.setTag("selection.toggle."+id);
        choice.setTextSize(15);
        choice.setTextColor(ui.text);
        choice.setButtonTintList(ColorStateList.valueOf(ui.accent));
        choice.setGravity(Gravity.CENTER_VERTICAL);
        choice.setChecked(selected);
        choice.setMinHeight(ui.px(48));
        choice.setPadding(ui.px(6),ui.px(5),ui.px(6),ui.px(5));
        LinearLayout line=new LinearLayout(ui.ctx);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(ui.px(5),0,ui.px(10),0);
        line.addView(choice,new LinearLayout.LayoutParams(0,-2,1));
        if (layout) line.addView(new KeyboardArt(ui,id,false),new LinearLayout.LayoutParams(ui.px(44),ui.px(31)));
        line.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { choice.toggle(); }
        });
        line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        choice.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton button,boolean checked) { update(); }
        });
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
        lp.bottomMargin=ui.px(3);
        body.addView(line,lp);
        return choice;
    }

    private static boolean enabled(CheckBox b) {
        return ((View)b.getParent()).getVisibility()==View.VISIBLE && b.isChecked();
    }

    private void refresh(CheckBox choice,boolean show) {
        View line=(View)choice.getParent();
        line.setVisibility(show ? View.VISIBLE : View.GONE);
        line.setBackground(ui.ripple(ui.round(choice.isChecked() ? ui.tonal : ui.field,14)));
        choice.setTextColor(choice.isChecked() ? ui.onTonal : ui.text);
    }

    private Set<String> selected() {
        Set<String> selected=new LinkedHashSet<>();
        for (String mode:modes.keySet()) if (modes.get(mode).isChecked()) selected.add(mode);
        return selected;
    }

    private String error(Set<String> layouts) {
        if (layouts.isEmpty()) return I18n.t("请至少选择一种键盘。");
        if (InputChoices.requiresDictionary(code,layouts) && !enabled(dictionary))
            return I18n.t("拼音和五笔需要基础词库。");
        if (InputChoices.handwriting(layouts) && !enabled(writing))
            return I18n.t("手写键盘需要手写识别。");
        if (enabled(model) && !enabled(dictionary)) return I18n.t("候选模型需要基础词库。");
        return "";
    }

    private void update() {
        Set<String> selected=selected();
        for (CheckBox choice:modes.values()) refresh(choice,true);
        boolean noTyping="zh".equals(code) && !selected.isEmpty() && !InputChoices.requiresDictionary(code,selected);
        refresh(dictionary,!noTyping);
        refresh(model,selected.isEmpty() || InputChoices.supportsCandidates(code,selected));
        refresh(keys,selected.isEmpty() || InputChoices.supportsKeys(code,selected));
        refresh(writing,InputChoices.handwriting(selected));
        String error=error(selected);
        hint.setTextColor(ui.dim);
        if (!error.isEmpty()) hint.setText(error);
        else if (noTyping) hint.setText(I18n.t("稍后可在设置中修改。"));
        else {
            String detail=!enabled(dictionary) ? I18n.t("仅输入原文，不显示词库候选。")
                    : !InputChoices.supportsCandidates(code,selected) ? ""
                    : code.equals("en") ? I18n.t("词库提供单词补全，候选模型预测下一个词。")
                    : I18n.t("词库提供候选词，候选模型结合上文排序。");
            hint.setText((detail.isEmpty() ? "" : detail+" ")+I18n.t("按键预测微调触控范围，键位保持不变。"));
        }
    }

    private void disable() {
        if (InputChoices.disable(prefs,code,guide && !prefs.getBoolean(OnboardingActivity.DONE,false))) finish();
        else android.widget.Toast.makeText(ui.ctx,I18n.t("请至少选择一种键盘。"),android.widget.Toast.LENGTH_SHORT).show();
    }

    private void save() {
        Set<String> selected=selected();
        String error=error(selected);
        if (!error.isEmpty()) {
            hint.setTextColor(ui.danger);
            hint.requestRectangleOnScreen(new android.graphics.Rect(0,0,hint.getWidth(),hint.getHeight()),true);
            android.widget.Toast.makeText(ui.ctx,error,android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (InputChoices.save(prefs,code,selected,enabled(dictionary),enabled(model),enabled(keys))) finish();
    }

    private void finish() {
        dialog.dismiss();
        if (changed!=null) changed.run();
    }
}
