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
            if (!LanguageProfile.forCode(code).isEmpty()) { manage(code); return; }
            LanguagePacks.Item item=LanguagePacks.available(code);
            String title=I18n.name(code)+" · "+I18n.t("语言包");
            if (item!=null) title=I18n.name(code)+String.format(Locale.forLanguageTag(I18n.current()),
                    " · %.1f\u202fMB",item.size/1e6);
            ui.dialog(title,I18n.t("按需下载键盘和两套预测模型。安装后可离线使用，输入内容不会上传。"),null,
                    new PreludeUi.Btn(I18n.t("取消"),0,null),
                    new PreludeUi.Btn(I18n.t("下载"),1,new Runnable() { public void run() {
                        install(code);
                    } })).show();
        } });
    }

    private void install(String code) {
        if (guide) pendingChoice=code;
        LanguageDownloads.run(getContext(),code,false);
    }

    void redraw() {
        removeAllViews();
        actions.clear();
        if (detail!=null) { packControls(); return; }
        boolean en=prefs.getBoolean("start_english",false);
        String mode=LanguagePacks.mode(ui.ctx);
        LanguageProfile current=LanguageProfile.get(mode);
        if (guide) {
            card("zh",I18n.t("内置")+" · "+I18n.t("拼音、五笔、手写"),!en && current==null,true);
            card("en",I18n.t("内置")+" · QWERTY",en,true);
        }
        LinearLayout top=new LinearLayout(ui.ctx);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(ui.px(4),ui.px(8),0,ui.px(2));
        top.addView(ui.label(guide ? I18n.t("语言包")+" · Beta" : I18n.t("已添加的语言"),15,ui.accent,true),
                new LayoutParams(0,-2,1));
        boolean fetching=LanguageDownloads.busy(LanguageDownloads.CHECK)!=null;
        TextView check=ui.pillButton(I18n.t(fetching ? "正在检查" : "检查更新"),0,new OnClickListener(){
            public void onClick(View v){LanguageDownloads.run(getContext(),LanguageDownloads.CHECK,false);}
        });
        check.setTextSize(13);
        check.setMaxWidth(ui.px(Math.min(175, getResources().getConfiguration().screenWidthDp*43/100)));
        check.setPadding(ui.px(6),ui.px(6),ui.px(6),ui.px(6));
        check.setEnabled(!fetching);
        top.addView(check);
        addView(top);
        if (!guide) {
            card("zh",summary("zh"),!en && current==null,true);
            card("en",summary("en"),en,true);
            boolean more=false;
            for (String code:LanguagePacks.codes()) {
                if (LanguageProfile.forCode(code).isEmpty()) { more=true; continue; }
                card(code,summary(code),!en && current!=null && code.equals(current.code),false);
            }
            if (!more) return;
            addView(host.header(I18n.t("更多语言")+" · Beta"));
        }
        TextView subtitle=ui.label(I18n.t("按需下载键盘和两套预测模型。安装后可离线使用，输入内容不会上传。"),13,ui.dim,false);
        subtitle.setLineSpacing(0,1.16f);
        subtitle.setPadding(ui.px(guide ? 4 : 12),0,ui.px(6),ui.px(12));
        addView(subtitle);
        for (String code:LanguagePacks.codes()) {
            List<LanguageProfile> items=LanguageProfile.forCode(code);
            if (!guide && !items.isEmpty()) continue;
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
                for (LanguageProfile p:items) hints.append(" · ").append(p.title);
            }
            card(code,hints.toString(),!en && current!=null && code.equals(current.code),false);
        }
    }

    private void card(final String code,String sub,boolean selected,boolean builtIn) {
        List<LanguageProfile> profiles=LanguageProfile.forCode(code);
        final boolean installed=builtIn || !profiles.isEmpty();
        LanguagePacks.Item latest=LanguagePacks.available(code);
        boolean update=latest!=null && latest.version>LanguagePacks.version(ui.ctx,code);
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
        String action=percent!=null ? percent+"%" : !installed ? (guide ? "下载" : "")
                : update ? "可更新" : selected ? "当前" : guide ? "使用" : "";
        TextView label=ui.label(I18n.t(action),13,selected ? ui.onTonal : ui.accent,true);
        label.setGravity(Gravity.CENTER); label.setMaxWidth(ui.px(104));
        if (!installed && guide) {
            label.setBackground(ui.round(ui.tonal,24));
            label.setPadding(ui.px(12),ui.px(8),ui.px(12),ui.px(8));
        }
        line.addView(label);
        actions.put(code,label);
        if (!guide || installed && !builtIn) line.addView(ui.icon(
                !installed && percent==null ? R.drawable.ic_download : R.drawable.ic_next,
                selected ? ui.onTonal : ui.dim,19));
        line.setEnabled(!guide || percent==null);
        line.setOnClickListener(new OnClickListener() { public void onClick(View v) {
            if (!guide) { host.openLanguage(code); return; }
            if (LanguageDownloads.busy(code)!=null) return;
            if (code.equals("en") || code.equals("zh")) {
                SharedPreferences.Editor edit=prefs.edit().putBoolean("start_english",code.equals("en"));
                if (code.equals("zh") && LanguageProfile.get(LanguagePacks.mode(ui.ctx))!=null)
                    edit.putString("mode",LanguagePacks.chineseMode(ui.ctx));
                edit.apply();
                selection.run();
            } else if (!installed) focus(code);
            else manage(code);
        } });
        LayoutParams lp=new LayoutParams(-1,-2);
        lp.bottomMargin=ui.px(5);
        addView(line,lp);
    }

    private String summary(String code) {
        if (code.equals("zh")) return prediction ? I18n.t("我的词库")+" · "+I18n.t("个人模型训练")
                : I18n.t("内置")+" · "+I18n.t("拼音、五笔、手写");
        if (code.equals("en")) return prediction ? I18n.t("英文单词候选")+" · "+I18n.t("下一词联想")
                : I18n.t("内置")+" · QWERTY";
        Locale locale=Locale.forLanguageTag(I18n.current());
        String local=Locale.forLanguageTag(code).getDisplayLanguage(locale);
        String prefix=I18n.name(code).equalsIgnoreCase(local) ? "" : local+" · ";
        LanguageProfile p=LanguageProfile.get(LanguagePacks.preferred(ui.ctx,code));
        String description=prediction ? I18n.t("候选与按键预测") : p==null ? "" : p.title;
        return prefix+description+" · v"+LanguagePacks.version(ui.ctx,code);
    }

    private void packControls() {
        final String code=detail;
        final boolean installed=!LanguageProfile.forCode(code).isEmpty();
        final int version=LanguagePacks.version(ui.ctx,code);
        final LanguagePacks.Item latest=LanguagePacks.available(code);
        final boolean update=latest!=null && version<latest.version;
        final boolean needApp=latest!=null && latest.minApp>AppUpdate.installedVersion(ui.ctx);
        final Integer percent=LanguageDownloads.busy(code);
        boolean checking=LanguageDownloads.busy(LanguageDownloads.CHECK)!=null;
        boolean busy=checking || percent!=null;
        String shown=installed ? " · v"+version : "";
        addView(host.header(I18n.t("语言包")+" · Beta"+shown));
        LinearLayout tools=host.card();
        String action=installed ? (update ? I18n.t("更新语言包") : I18n.t("检查更新")) : I18n.t("下载语言包");
        String sub=installed ? null : I18n.t("按需下载键盘和两套预测模型。安装后可离线使用，输入内容不会上传。");
        if (needApp) sub=I18n.t("请先更新应用");
        if (latest!=null && (update || !installed) && !needApp) {
            String size=String.format(Locale.forLanguageTag(I18n.current()),"v%d · %.1f\u202fMB",latest.version,latest.size/1e6);
            sub=sub==null ? size : sub+"\n"+size;
        }
        TextView status=host.row(tools,installed && !update ? R.drawable.ic_spark : R.drawable.ic_download,
                action,sub,busy || needApp ? null : new OnClickListener() {
            public void onClick(View v) {
                if (installed && !update) LanguageDownloads.run(ui.ctx,LanguageDownloads.CHECK,false);
                else install(code);
            }
        });
        status.setTextColor(ui.accent);
        if (percent!=null) status.setText(percent==100 ? I18n.t("正在验证") : percent+"%");
        else if (checking) status.setText(I18n.t("正在检查"));
        else if (!needApp) status.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,ui.dim,19),null);
        actions.put(code,status);
        if (installed) {
            host.row(tools,R.drawable.ic_book,I18n.t("数据来源与许可"),null,new OnClickListener() {
                public void onClick(View v) { showNotice(code); }
            }).setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,ui.dim,19),null);
            host.row(tools,R.drawable.ic_delete,I18n.t("移除语言包"),null,busy ? null : new OnClickListener() {
                public void onClick(View v) { removePack(code); }
            });
        }
        addView(tools);
    }

    private void removePack(final String code) {
        ui.dialog(I18n.t("移除语言包"),I18n.name(code)+"\n"+I18n.t("将删除下载的资源和选词偏好，保留键盘排布。"),null,
                new PreludeUi.Btn(I18n.t("取消"),0,null),
                new PreludeUi.Btn(I18n.t("移除"),1,new Runnable() {
                    public void run() { LanguageDownloads.run(ui.ctx,code,true); }
                })).show();
    }

    private void manage(final String code) {
        final List<LanguageProfile> profiles=LanguageProfile.forCode(code);
        if (profiles.isEmpty()) return;
        final String mode=LanguagePacks.preferred(ui.ctx,code);
        final LanguagePacks.Item latest=LanguagePacks.available(code);
        boolean update=latest!=null && latest.version>LanguagePacks.version(ui.ctx,code);
        int n=profiles.size(), active=-1;
        final String[] opts=new String[n+2+(update?1:0)];
        for (int i=0;i<n;i++) {
            opts[i]=profiles.get(i).title;
            if (profiles.get(i).mode.equals(mode) && mode.equals(LanguagePacks.mode(ui.ctx))
                    && !prefs.getBoolean("start_english",false)) active=i;
        }
        final int details=n;
        opts[n++]=I18n.t("数据来源与许可");
        if (update) opts[n++]=I18n.t("更新语言包");
        opts[n]=I18n.t("移除语言包");
        ui.choice(I18n.name(code),opts,active,new PreludeUi.OnPick() { public void pick(int index) {
            if (index<profiles.size()) {
                LanguagePacks.select(ui.ctx,profiles.get(index));
                selection.run();
            } else if (index==details) showNotice(code);
            else if (index==opts.length-1) removePack(code);
            else LanguageDownloads.run(getContext(),code,false);
        } }).show();
    }

    private void showNotice(final String code) {
        LanguagePacks.IO.execute(new Runnable() { public void run() {
            try {
                final String text=LanguagePacks.read(ui.ctx,code).notice;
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
