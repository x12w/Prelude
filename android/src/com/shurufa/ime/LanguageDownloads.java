package com.shurufa.ime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;

/** User-initiated downloads only. A rotating screen can reattach without reissuing the request. */
final class LanguageDownloads {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final String CHANNEL="language_downloads";
    private static final ArrayList<LanguagePanel> views=new ArrayList<>();
    private static final LinkedHashMap<String,Integer> status=new LinkedHashMap<>();
    static final String CHECK="catalog", AUTO="check_pack_catalog";
    private static boolean includeBuiltins;
    static boolean checkingBuiltins() { return includeBuiltins; }
    static void appChecked() {
        for (LanguagePanel panel:new ArrayList<>(views)) if (panel.isAttachedToWindow()) panel.redraw();
    }

    static void attach(LanguagePanel panel) {
        if (!views.contains(panel)) views.add(panel);
        restore(panel.getContext(),null);
    }

    static void restore(Context context,final android.view.View menu) {
        final Context app=context.getApplicationContext();
        LanguagePacks.IO.execute(new Runnable() { public void run() {
            final boolean refreshed=LanguagePacks.restore(app);
            MAIN.post(new Runnable() { public void run() {
                if (refreshed) for (LanguagePanel panel:new ArrayList<>(views)) panel.redraw();
                if (menu!=null && menu.isAttachedToWindow()) menu.invalidate();
            } });
        } });
    }
    static void detach(LanguagePanel panel) { views.remove(panel); }
    static Integer busy(String code) { return status.get(code); }
    private static void update(String code) {
        for (LanguagePanel panel : new ArrayList<>(views)) panel.changed(code);
    }

    private static void notice(Context context,String code,int percent) { notice(context,code,percent,null); }
    private static void notice(Context context,String code,int percent,String interestLanguage) {
        if (CHECK.equals(code)) return;
        boolean interests=code==null;
        int id=interests ? 76609 : 77000+code.hashCode();
        try {
            NotificationManager n=context.getSystemService(NotificationManager.class);
            if (n==null || !n.areNotificationsEnabled()) return;
            if (percent<0) { n.cancel(id); return; }
            String channel=interests ? "interest_downloads" : CHANNEL;
            String label=interests ? I18n.t("兴趣词库") : I18n.t("语言包");
            n.createNotificationChannel(new NotificationChannel(channel,label,NotificationManager.IMPORTANCE_LOW));
            Intent open=interests ? new Intent(context,InterestActivity.class).putExtra("language",interestLanguage) :
                    new Intent(context,SettingsActivity.class).putExtra(SettingsTab.EXTRA,SettingsTab.INPUT.id).putExtra("language",code);
            open.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pending=PendingIntent.getActivity(context,id,open,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
            n.notify(id,new Notification.Builder(context,channel).setSmallIcon(R.drawable.ic_download)
                    .setContentTitle(label+" · "+I18n.name(interests ? interestLanguage : code)).setContentIntent(pending)
                    .setCategory(Notification.CATEGORY_PROGRESS).setOnlyAlertOnce(true).setOngoing(true)
                    .setContentText(percent>0 ? percent+"%" : I18n.t("正在检查"))
                    .setProgress(100,percent,percent==0).build());
        } catch (RuntimeException denied) { /* The in-app progress indicator remains available. */ }
    }

    static void interestNotice(Context c,int percent,String language) { notice(c,null,percent,language); }

    // A language pack's four components share a signed revision. Only a catalogue is
    // fetched here. The user always chooses which packages to install or repair.
    static void onList(Context context) {
        if (Endpoints.BASE.isEmpty() || busy(CHECK)!=null) return;
        final Context app=context.getApplicationContext();
        if (InterestStore.autoDue(app)) InterestStore.IO.execute(new Runnable() {
            public void run() {
                if (!InterestStore.autoDue(app)) return;
                try { InterestStore.check(app); }
                catch (IOException | RuntimeException ignored) { return; }
                MAIN.post(new Runnable() { public void run() { update(CHECK); }});
            }
        });
        android.content.SharedPreferences p=context.getSharedPreferences("settings",Context.MODE_PRIVATE);
        if (!p.getBoolean(AUTO,false)) return;
        long now=System.currentTimeMillis();
        if (!ReviewHistory.due(Math.max(LanguagePacks.lastCheck(context),p.getLong("catalog_attempt",0)),1,now)
                || UpdateChecks.metered(context)) return;
        p.edit().putLong("catalog_attempt",now).apply();
        check(context,false,false,false,true);
    }

    static void checkAll(final PreludeUi ui) {
        final Context app=ui.ctx.getApplicationContext();
        if (Endpoints.BASE.isEmpty()) { Toast.makeText(app,I18n.t("离线版无法下载语言包"),Toast.LENGTH_SHORT).show(); return; }
        final boolean words=OfficialWords.enabled(app), model=ModelUpdates.enabled(app);
        if (!words && !model) { check(app,true,false,false,false); return; }
        // Chinese subscriptions can download data and apply it. Never include a
        // newly enabled subscription in an operation the user did not confirm.
        String sources=(words ? I18n.t("官方新词") : "")+(words && model ? " · " : "")
                +(model ? I18n.t("通用重排模型") : "");
        String message=sources+"\n"+I18n.t("同时检查应用和语言包。已订阅的中文资源按设置下载和应用，语言包需单独确认。");
        if (InterestStore.any(app)) message+="\n"+I18n.t("兴趣词库")+" · "+I18n.t("仅检查版本，不自动下载。");
        boolean metered=UpdateChecks.metered(app);
        if (metered) message+="\n"+(words ? I18n.t("每个词包最多 512 KB。") : "")
                +(model ? I18n.t("模型约 12 MB。") : "");
        ui.dialog(metered ? I18n.t("使用计费网络检查？") : I18n.t("检查更新"),message,null,
                new PreludeUi.Btn(I18n.t("取消"),0,null),
                new PreludeUi.Btn(I18n.t("继续"),1,new Runnable() {
                    public void run() { check(app,true,words,model,false); }
                })).show();
    }

    private static final class Result {
        final ArrayList<String> failures=new ArrayList<>();
        void subscription(Context c,boolean model) {
            if (!(model ? ModelUpdates.enabled(c) : OfficialWords.enabled(c))) return;
            try {
                if (model) ModelUpdates.check(c,true); else OfficialWords.check(c,true);
                android.content.SharedPreferences s=model ? ModelUpdates.state(c) : OfficialWords.state(c);
                if (s.getString("issue","").isEmpty() && s.getLong("next_at",0)<=System.currentTimeMillis()) return;
            } catch (RuntimeException ignored) { }
            failures.add(model ? I18n.t("模型更新") : I18n.t("词库更新"));
        }

        String message(Context c,boolean all) {
            if (!failures.isEmpty()) return I18n.t("检查失败")+" · "+String.join(" · ",failures);
            int count=LanguagePacks.attention(c,"en") ? 1 : 0;
            for (String code:LanguagePacks.codes()) if (LanguagePacks.attention(c,code)) count++;
            if (all) {
                if (!AppUpdate.available(c).isEmpty()) count++;
                if (OfficialWords.hasPending(c)) count++;
                if (ModelUpdates.hasPending(c)) count++;
                count+=InterestStore.attention(c);
            }
            if (count>0) return I18n.format("有 %d 项资源待处理",count);
            return I18n.t(all ? "资源检查完成" : "已检查语言包");
        }
    }

    private static void check(Context c,final boolean all,final boolean words,final boolean model,final boolean silent) {
        if (busy(CHECK)!=null) return;
        final Context app=c.getApplicationContext();
        status.put(CHECK,0);
        includeBuiltins=all;
        update(CHECK);
        LanguagePacks.IO.execute(new Runnable() { public void run() {
            final Result result=new Result();
            try { LanguagePacks.check(app); LanguagePacks.verifyInstalled(app); }
            catch (IOException | RuntimeException bad) { result.failures.add(I18n.t("语言包")); }
            // Use the same serialized queue as the individual Chinese update cards.
            final Runnable finish=new Runnable() { public void run() {
                if (all) try { AppUpdate.check(app); }
                catch (IOException | RuntimeException bad) { result.failures.add(I18n.t("应用更新")); }
                if (words) result.subscription(app,false);
                if (model) result.subscription(app,true);
                MAIN.post(new Runnable() { public void run() {
                    includeBuiltins=false;
                    status.remove(CHECK);
                    update(CHECK);
                    if (!silent) Toast.makeText(app,result.message(app,all),Toast.LENGTH_LONG).show();
                } });
            } };
            if (all && InterestStore.any(app)) InterestStore.IO.execute(new Runnable() {
                public void run() {
                    try { InterestStore.check(app); }
                    catch (IOException | RuntimeException bad) { result.failures.add(I18n.t("兴趣词库")); }
                    PredictionUpdates.IO.execute(finish);
                }
            });
            else if (all) PredictionUpdates.IO.execute(finish);
            else finish.run();
        } });
    }

    static void run(Context c,final String code,final boolean remove) {
        if (CHECK.equals(code)) {
            if (!LanguageSource.BUNDLED && Endpoints.BASE.isEmpty()) {
                Toast.makeText(c,I18n.t("离线版无法下载语言包"),Toast.LENGTH_SHORT).show();
                return;
            }
            check(c,false,false,false,false);
            return;
        }
        if (status.containsKey(code)) return;
        final Context app=c.getApplicationContext();
        status.put(code,0); update(code);
        if (!remove) notice(app,code,0);
        LanguagePacks.IO.execute(new Runnable() { public void run() {
            String msg;
            try {
                if (remove) {
                    LanguagePacks.remove(app,code);
                    msg="en".equals(code) ? "已恢复内置版本" : "语言包已移除";
                } else {
                    boolean updating=LanguagePacks.version(app,code)>0;
                    LanguagePacks.install(app,code,new OfficialWords.Progress() {
                        int last;
                        public void received(int current,int total) {
                            final int percent=Math.min(100,current*100/Math.max(1,total));
                            if (percent<last+5 && percent!=100) return;
                            last=percent;
                            MAIN.post(new Runnable() { public void run() {
                                status.put(code,percent);
                                for (LanguagePanel view : views) view.progress(code,percent);
                                notice(app,code,percent);
                            } });
                        }
                    });
                    msg=updating ? "语言包已更新" : "已安装，点选版型即可使用";
                }
            } catch (IOException | RuntimeException failure) {
                msg=remove ? "移除失败，请重试" : !LanguageSource.BUNDLED && Endpoints.BASE.isEmpty() ? "离线版无法下载语言包"
                        : "无法验证或下载语言包，请稍后重试";
            }
            final String outcome=msg;
            MAIN.post(new Runnable() { public void run() {
                status.remove(code);
                notice(app,code,-1);
                update(code);
                String prefix=I18n.name(code)+" · ";
                Toast.makeText(app,prefix+I18n.t(outcome),Toast.LENGTH_SHORT).show();
            } });
        } });
    }
}
