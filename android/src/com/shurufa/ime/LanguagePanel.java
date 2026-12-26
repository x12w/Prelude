package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/** Shared onboarding/settings picker. Display language and installed keyboards are independent. */
final class LanguagePanel extends LinearLayout {
    private final SettingsActivity host;
    private final String detail;
    private final boolean prediction;
    private final PreludeUi ui;
    private final SharedPreferences prefs;
    private final Runnable selection;
    private final boolean guide;
    private String pendingChoice;
    private final LinkedHashMap<String,TextView> actions=new LinkedHashMap<>();

    LanguagePanel(PreludeUi ui, Runnable selected) {
        this(null,ui,false,null,selected);
    }

    LanguagePanel(SettingsActivity host, PreludeUi ui, boolean prediction, String detail) {
        this(host,ui,prediction,detail,null);
    }

    private LanguagePanel(SettingsActivity host,PreludeUi ui,boolean prediction,String detail,Runnable selected) {
        super(ui.ctx);
        this.host=host;
        this.ui=ui;
        this.detail=detail;
        this.prediction=prediction;
        guide=host==null;
        selection=selected;
        prefs=ui.ctx.getSharedPreferences("settings",Context.MODE_PRIVATE);
        setOrientation(VERTICAL);
        redraw();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        LanguageDownloads.attach(this);
        if (!guide && detail==null) LanguageDownloads.onList(ui.ctx);
        redraw();
    }

    @Override protected void onDetachedFromWindow() {
        LanguageDownloads.detach(this);
        super.onDetachedFromWindow();
    }

    static View displayLanguage(final PreludeUi ui,final Runnable refresh) {
        final SharedPreferences pref=ui.ctx.getSharedPreferences("settings",Context.MODE_PRIVATE);
        final int selected=I18n.index(pref.getString(I18n.PREF,""))+1;
        final String[] names=new String[I18n.NATIVE.length+1];
        names[0]=I18n.t("系统");
        System.arraycopy(I18n.NATIVE,0,names,1,I18n.NATIVE.length);
        LinearLayout row=new LinearLayout(ui.ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.px(16),ui.px(12),ui.px(14),ui.px(12));
        row.setMinimumHeight(ui.px(58));
        row.setBackground(ui.ripple(ui.round(ui.card,20)));
        TextView title=ui.label(I18n.t("界面语言"),16,ui.text,true);
        row.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        TextView value=ui.label(selected==0 ? I18n.name(I18n.current())+" · "+names[0] : names[selected],14,ui.accent,true);
        value.setMaxWidth(ui.px(155));
        value.setPadding(ui.px(6),0,ui.px(8),0);
        row.addView(value);
        row.addView(ui.icon(R.drawable.ic_layout_down,ui.dim,18));
        row.setOnClickListener(new OnClickListener() { public void onClick(View v) {
            ui.choice(I18n.t("界面语言"),names,selected,new PreludeUi.OnPick() {
                public void pick(int i) {
                    if (i==selected) return;
                    I18n.change(ui.ctx,i==0 ? "" : I18n.CODES[i-1]);
                    refresh.run();
                }
            }).show();
        } });
        return row;
    }

    void changed(String code) {
        if (!isAttachedToWindow()) return;
        redraw();
        if (LanguageDownloads.busy(code)!=null) return;
        boolean choose=code.equals(pendingChoice);
        if (choose) pendingChoice=null;
        if (choose && hasWindowFocus() && !LanguageProfile.forCode(code).isEmpty())
            manage(code);
        if (guide) selection.run();
    }

    void progress(String code,int percent) {
        TextView label=actions.get(code);
        if (label!=null) label.setText(percent==100 ? I18n.t("正在验证") : percent+"%");
    }

    // The keyboard links to one language. Opening the settings screen itself must
    // never start a download (including when another app dispatches an Intent).
    void focus(final String code) {
        post(new Runnable() { public void run() {
            final TextView target=actions.get(code);
            if (target==null || !isAttachedToWindow()) return;
            View line=(View)target.getParent();
            line.requestRectangleOnScreen(new android.graphics.Rect(0,-ui.px(12),
                    line.getWidth(),line.getHeight()+ui.px(12)),true);
            if (LanguageDownloads.busy(code)!=null) return;
            if ("en".equals(code) || !LanguageProfile.forCode(code).isEmpty()) { manage(code); return; }
            if (requiresApp(code)) return;
            if (LanguagePacks.action(ui.ctx,code)==LanguagePacks.Action.UNAVAILABLE) {
                android.widget.Toast.makeText(ui.ctx,I18n.t("当前没有可下载的版本"),android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            LanguagePacks.Item item=LanguagePacks.available(code);
            String title=I18n.name(code)+" · "+I18n.t("语言包");
            if (item!=null) title=I18n.name(code)+String.format(Locale.forLanguageTag(I18n.current()),
                    " · %.1f\u202fMB",item.size/1e6);
            ui.dialog(title,I18n.t(LanguageSource.BUNDLED ? "从预览包安装键盘和预测模型，无需联网。" : "按需下载键盘和两套预测模型。安装后可离线使用，输入内容不会上传。"),null,
                    new PreludeUi.Btn(I18n.t("取消"),0,null),
                    new PreludeUi.Btn(I18n.t(LanguageSource.BUNDLED ? "安装" : "下载"),1,new Runnable() { public void run() {
                        install(code);
                    } })).show();
        } });
    }

    private boolean requiresApp(String code) {
        if (LanguagePacks.action(ui.ctx,code)!=LanguagePacks.Action.APP) return false;
        if (host!=null) host.checkAppUpdate();
        else android.widget.Toast.makeText(ui.ctx,I18n.t("请先更新应用"),android.widget.Toast.LENGTH_SHORT).show();
        return true;
    }

    private void install(String code) {
        if (requiresApp(code)) return;
        if (guide) pendingChoice=code;
        LanguageDownloads.run(getContext(),code,false);
    }

    void redraw() {
        removeAllViews();
        actions.clear();
        if (detail!=null) {
            setTag("resources."+detail);
            if ("en".equals(detail) || LanguageProfile.validCode(detail)) packControls();
            else builtinControls();
            return;
        }
        String active=InputChoices.primary(prefs);
        String current=active.isEmpty() ? "" : InputChoices.owner(active);
        LinearLayout top=new LinearLayout(ui.ctx);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(ui.px(4),ui.px(8),0,ui.px(2));
        top.addView(ui.label(guide ? I18n.t("键盘语言") : I18n.t("已启用"),15,ui.accent,true),
                new LayoutParams(0,-2,1));
        boolean fetching=LanguageDownloads.busy(LanguageDownloads.CHECK)!=null;
        TextView check=ui.pillButton(I18n.t(fetching ? "正在检查" : "检查更新"),0,new OnClickListener(){
            public void onClick(View v) {
                if (guide) LanguageDownloads.run(getContext(),LanguageDownloads.CHECK,false);
                else LanguageDownloads.checkAll(ui);
            }
        });
        check.setTag("language.check");
        check.setTextSize(13);
        check.setMaxWidth(ui.px(Math.min(175, getResources().getConfiguration().screenWidthDp*43/100)));
        check.setPadding(ui.px(6),ui.px(6),ui.px(6),ui.px(6));
        check.setEnabled(!fetching);
        top.addView(check);
        addView(top);
        java.util.Set<String> selected=InputChoices.codes(prefs);
        java.util.List<String> all=new java.util.ArrayList<>();
        all.add("zh"); all.add("en"); all.addAll(LanguagePacks.codes());
        if (!guide) {
            for (String code:selected)
                card(code,summary(code),code.equals(current),!LanguageProfile.validCode(code));
            boolean disabled=false, more=false;
            for (String code:all) {
                boolean builtIn=!LanguageProfile.validCode(code);
                if (selected.contains(code)) continue;
                if (!builtIn && LanguagePacks.version(ui.ctx,code)==0) { more=true; continue; }
                if (!disabled) addView(host.header(I18n.t("未启用")));
                disabled=true;
                card(code,summary(code),false,builtIn);
            }
            if (more) addView(host.header(I18n.t("更多语言")));
        }
        for (String code:new String[]{"zh","en"}) if (guide)
            card(code,summary(code),code.equals(current),true);
        for (String code:LanguagePacks.codes()) {
            List<LanguageProfile> items=LanguageProfile.forCode(code);
            if (!guide && (selected.contains(code) || LanguagePacks.version(ui.ctx,code)>0)) continue;
            LanguagePacks.Item item=LanguagePacks.available(code);
            StringBuilder hints=new StringBuilder();
            if (items.isEmpty()) {
                Locale locale=Locale.forLanguageTag(I18n.current());
                String name=Locale.forLanguageTag(code).getDisplayLanguage(locale);
                if (!I18n.name(code).equalsIgnoreCase(name)) hints.append(name);
                if (item!=null) {
                    if (hints.length()>0) hints.append(" · ");
                    hints.append(String.format(locale,"%.1f\u202fMB",item.size/1e6));
                }
            } else {
                hints.append("v").append(LanguagePacks.version(ui.ctx,code));
                for (LanguageProfile p:items) hints.append(" · ").append(I18n.t(p.title));
            }
            card(code,selected.contains(code) ? summary(code) : hints.toString(),code.equals(current),false);
        }
        if (!guide) listSettings();
    }

    private void listSettings() {
        if (Endpoints.BASE.isEmpty()) return;
        addView(host.header(I18n.t("语言资源")));
        LinearLayout group=host.card();
        host.info(I18n.t("打开语言列表时，每天在非计费网络上检查一次。仅检查版本，不自动下载。"))
                .switchRow(group,R.drawable.ic_delay,I18n.t("自动检查语言包"),null,LanguageDownloads.AUTO,false);
        host.info(I18n.t("打开语言列表或兴趣词库时，每天在非计费网络上检查一次已下载的词库。仅检查版本，不自动下载。"))
                .switchRow(group,R.drawable.ic_interests,I18n.t("自动检查兴趣词库"),null,InterestStore.AUTO,false);
        addView(group);
    }

    private void card(final String code,String sub,boolean selected,boolean builtIn) {
        List<LanguageProfile> profiles=LanguageProfile.forCode(code);
        final boolean installed=builtIn || !profiles.isEmpty() || !guide && LanguagePacks.version(ui.ctx,code)>0;
        boolean chinese="zh".equals(code);
        LanguagePacks.Action next=chinese ? null : LanguagePacks.action(ui.ctx,code);
        boolean enabled=InputChoices.uses(prefs,code);
        boolean update=chinese ? !AppUpdate.available(ui.ctx).isEmpty()
                || OfficialWords.hasPending(ui.ctx) || ModelUpdates.hasPending(ui.ctx) || InterestStore.attention(ui.ctx)>0
                : next==LanguagePacks.Action.UPDATE;
        if (next==LanguagePacks.Action.APP) sub=I18n.t("请先更新应用");
        if (next==LanguagePacks.Action.REPAIR) sub=I18n.t("需要修复");
        if (next==LanguagePacks.Action.UNAVAILABLE) sub=I18n.t("当前没有可下载的版本");
        Integer percent=LanguageDownloads.busy(code);
        LinearLayout line=new LinearLayout(ui.ctx);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setMinimumHeight(ui.px(68));
        line.setPadding(ui.px(13),ui.px(10),ui.px(12),ui.px(10));
        line.setBackground(ui.ripple(ui.round(selected ? ui.tonal : ui.card,19)));
        line.setSelected(selected);
        line.setTag("language."+code);
        TextView marker=ui.label(code.toUpperCase(Locale.ROOT),13,selected ? ui.onAccent : ui.accent,true);
        marker.setGravity(Gravity.CENTER);
        marker.setBackground(ui.round(selected ? ui.accent : ui.tonal,14));
        line.addView(marker,new LayoutParams(ui.px(40),ui.px(40)));
        LinearLayout info=new LinearLayout(ui.ctx);
        info.setOrientation(VERTICAL);
        info.setPadding(ui.px(12),0,ui.px(6),0);
        info.addView(ui.label(I18n.name(code),16,selected ? ui.onTonal : ui.text,true));
        if (!sub.isEmpty()) {
            TextView summary=ui.label(sub,12,selected ? ui.onTonal : ui.dim,false);
            summary.setPadding(0,ui.px(3),0,0);
            info.addView(summary);
        }
        line.addView(info,new LayoutParams(0,-2,1));
        String action=percent!=null ? percent+"%" : !installed ? (guide && next==LanguagePacks.Action.INSTALL ? (LanguageSource.BUNDLED ? "安装" : "下载") : "")
                : update && !guide ? "可更新" : selected ? "当前" : enabled && guide ? "已启用" : guide ? "选择" : "";
        TextView label=ui.label(I18n.t(action),13,selected ? ui.onTonal : ui.accent,true);
        label.setGravity(Gravity.CENTER); label.setMaxWidth(ui.px(104));
        if (!installed && guide && !action.isEmpty()) {
            label.setBackground(ui.round(ui.tonal,24));
            label.setPadding(ui.px(12),ui.px(8),ui.px(12),ui.px(8));
        }
        line.addView(label);
        actions.put(code,label);
        if (!guide || installed) line.addView(ui.icon(
                !installed && percent==null ? R.drawable.ic_download : R.drawable.ic_next,
                selected ? ui.onTonal : ui.dim,19));
        line.setEnabled(!guide || percent==null);
        line.setOnClickListener(new OnClickListener() { public void onClick(View v) {
            if (!guide) { host.openLanguage(code); return; }
            if (LanguageDownloads.busy(code)!=null) return;
            if (!installed) focus(code);
            else manage(code);
        } });
        LayoutParams lp=new LayoutParams(-1,-2);
        lp.bottomMargin=ui.px(5);
        addView(line,lp);
    }

    private String summary(String code) {
        if (InputChoices.uses(prefs,code)) {
            String edition=LanguageProfile.validCode(code) || "en".equals(code) && LanguagePacks.downloadedEnglish(ui.ctx)
                    ? "v"+LanguagePacks.version(ui.ctx,code) : I18n.t("内置");
            if (prediction) return edition+" · "+InputSetup.resourceSummary(prefs,code);
            java.util.List<String> selected=InputChoices.methods(prefs,code);
            if (guide || selected.size()==1) return edition+" · "+InputSetup.keyboardSummary(prefs,code);
            String layout=selected.size()<=2
                    ? SettingsActivity.methodName(selected.get(0))+" / "+SettingsActivity.methodName(selected.get(1))
                    : SettingsActivity.methodName(InputChoices.preferred(prefs,code))+"  +"+(selected.size()-1);
            return edition+" · "+layout;
        }
        if (code.equals("zh")) return prediction ? I18n.t("我的词库")+" · "+I18n.t("个人模型训练")
                : I18n.t("内置")+" · "+I18n.t("拼音、五笔、手写");
        if (code.equals("en")) return prediction ? I18n.t("英文单词候选")+" · "+I18n.t("下一词联想")
                : (LanguagePacks.downloadedEnglish(ui.ctx) ? "v"+LanguagePacks.version(ui.ctx,"en") : I18n.t("内置"))+" · QWERTY";
        return I18n.t("语言包")+" · v"+LanguagePacks.version(ui.ctx,code);
    }

    private void builtinControls() {
        addView(host.header(I18n.t("语言资源")+" · "+I18n.t("内置")));
        LinearLayout group=host.card();
        boolean busy=LanguageDownloads.checkingBuiltins();
        boolean offline=Endpoints.BASE.isEmpty();
        String next=AppUpdate.available(ui.ctx);
        String title=busy ? I18n.t("正在检查") : next.isEmpty() ? I18n.t("应用更新") : I18n.t("可更新")+" · "+next;
        String desc=I18n.t("键盘与按键模型随应用更新");
        if (offline) desc+=" · "+I18n.t("离线");
        desc+="\nPrelude "+host.versionText();
        TextView app=host.row(group,R.drawable.ic_download,title,desc,busy || offline ? null : new OnClickListener() {
            public void onClick(View v) { host.checkAppUpdate(); }
        });
        if (!busy && !offline) arrow(app);
        if (InputChoices.uses(prefs,"zh",InputChoices.DICTIONARY)) {
            int version=OfficialWords.installedV2(ui.ctx);
            String state=I18n.t("官方新词")+(version>0 ? " · v"+version : "");
            if (InputChoices.uses(prefs,"zh",InputChoices.CANDIDATES))
                state+="\n"+I18n.t("通用重排模型")+" · v"+ModelUpdates.activeVersion(ui.ctx);
            TextView link=host.row(group,R.drawable.ic_book,I18n.t("词库与模型"),state,new OnClickListener() {
                public void onClick(View v) { host.openChineseResources(); }
            });
            ((View)link.getParent()).setTag("resources.zh.manage");
            arrow(link);
        }
        addView(group);
    }

    private void arrow(TextView label) {
        label.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,ui.dim,19),null);
    }

    private void packControls() {
        final String code=detail;
        final int version=LanguagePacks.version(ui.ctx,code);
        final boolean installed=version>0;
        final boolean english="en".equals(code);
        final boolean bundled=english && !LanguagePacks.downloadedEnglish(ui.ctx);
        final LanguagePacks.Item latest=LanguagePacks.available(code);
        final LanguagePacks.Action next=LanguagePacks.action(ui.ctx,code);
        final Integer percent=LanguageDownloads.busy(code);
        boolean checking=LanguageDownloads.busy(LanguageDownloads.CHECK)!=null;
        boolean busy=checking || percent!=null;
        boolean offline=!LanguageSource.BUNDLED && Endpoints.BASE.isEmpty();
        String shown=installed ? " · v"+version : "";
        if (bundled) shown=" · "+I18n.t("内置")+shown;
        addView(host.header(I18n.t("语言包")+("beta".equals(LanguagePacks.CHANNEL) ? " · Beta" : "")+shown));
        LinearLayout tools=host.card();
        String action=I18n.t("检查更新");
        String sub=I18n.t(english ? "词库、候选模型和按键模型一起更新"
                : installed ? "键盘、词库和两套预测模型一起更新" : "按需下载键盘和两套预测模型。安装后可离线使用，输入内容不会上传。");
        switch (next) {
            case INSTALL:
                action=I18n.t(LanguageSource.BUNDLED ? "安装" : "下载语言包");
                if (LanguageSource.BUNDLED) sub=I18n.t("从预览包安装键盘和预测模型，无需联网。");
                break;
            case UPDATE: action=I18n.t("更新语言包"); break;
            case REPAIR:
                if (latest!=null) action=I18n.t("重新下载");
                sub=I18n.t(english ? "资源损坏，正在使用内置版本" : "需要修复");
                break;
            case APP: action=I18n.t("应用更新"); sub=I18n.t("请先更新应用"); break;
            case UNAVAILABLE: sub=I18n.t("当前没有可下载的版本"); break;
            case CHECK: break;
        }
        if (offline) sub=I18n.t("本地预览版不联网检查更新。");
        else if (latest!=null && next!=LanguagePacks.Action.CHECK) {
            sub+="\n"+(installed && version<latest.version ? "v"+version+" → " : "")
                    +String.format(Locale.forLanguageTag(I18n.current()),"v%d · %.1f\u202fMB",latest.version,latest.size/1e6);
        } else if (installed) {
            long when=LanguagePacks.lastCheck(ui.ctx);
            sub+="\n"+(when>0 ? I18n.t("上次检查 ")+PredictionSettings.date(when) : I18n.t("尚未检查更新"));
        }
        boolean download=next==LanguagePacks.Action.UPDATE || next==LanguagePacks.Action.INSTALL
                || next==LanguagePacks.Action.REPAIR;
        TextView status=host.row(tools,download ? R.drawable.ic_download : R.drawable.ic_spark,
                action,sub,busy || offline ? null : new OnClickListener() {
            public void onClick(View v) {
                if (next==LanguagePacks.Action.CHECK || next==LanguagePacks.Action.UNAVAILABLE
                        || next==LanguagePacks.Action.REPAIR && latest==null)
                    LanguageDownloads.run(ui.ctx,LanguageDownloads.CHECK,false);
                else install(code);
            }
        });
        ((View)status.getParent()).setTag("resources.action."+code);
        status.setTextColor(ui.accent);
        if (percent!=null) status.setText(percent==100 ? I18n.t("正在验证") : percent+"%");
        else if (checking) status.setText(I18n.t("正在检查"));
        else if (!offline) arrow(status);
        actions.put(code,status);
        if (installed && !bundled) {
            arrow(host.row(tools,R.drawable.ic_book,I18n.t("数据来源与许可"),null,new OnClickListener() {
                public void onClick(View v) { showNotice(code); }
            }));
            TextView remove=host.row(tools,R.drawable.ic_delete,I18n.t(english ? "恢复内置版本" : "移除语言包"),null,busy ? null : new OnClickListener() {
                public void onClick(View v) { removePack(code); }
            });
            ((View)remove.getParent()).setTag("resources.remove."+code);
        }
        addView(tools);
    }

    private void removePack(final String code) {
        boolean english="en".equals(code);
        if (!english && InputChoices.uses(prefs,code) && InputChoices.codes(prefs).size()==1) {
            android.widget.Toast.makeText(ui.ctx,I18n.t("请至少选择一种键盘。"),android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        ui.dialog(I18n.t(english ? "恢复内置版本" : "移除语言包"),I18n.name(code)+"\n"+I18n.t(english
                        ? "移除下载的资源，保留键盘设置和个人记录。" : "将删除下载的资源和选词偏好，保留键盘排布。"),null,
                new PreludeUi.Btn(I18n.t("取消"),0,null),
                new PreludeUi.Btn(I18n.t("移除"),1,new Runnable() {
                    public void run() { LanguageDownloads.run(ui.ctx,code,true); }
                })).show();
    }

    private void manage(final String code) {
        if (selection==null) { host.openLanguage(code); return; }
        new InputSetup(ui,code,selection).show();
    }

    private void showNotice(final String code) {
        LanguagePacks.IO.execute(new Runnable() { public void run() {
            try {
                final String text="en".equals(code) ? LanguagePacks.readEnglish(ui.ctx,LanguagePacks.englishToken(ui.ctx)).notice
                        : LanguagePacks.read(ui.ctx,code).notice;
                post(new Runnable(){public void run(){
                    if (isAttachedToWindow()) ui.textDialog(I18n.name(code),text).show();
                }});
            } catch(IOException bad) {
                post(new Runnable(){public void run(){
                    if (isAttachedToWindow()) ui.textDialog(I18n.name(code),I18n.t("本地资源损坏，请移除后重新下载。")).show();
                }});
            }
        } });
    }
}
