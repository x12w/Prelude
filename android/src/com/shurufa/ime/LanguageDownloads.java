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
    static final String CHECK="catalog";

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

    private static void notice(Context context,String code,int percent) {
        if (CHECK.equals(code)) return;
        int id=77000+code.hashCode();
        try {
            NotificationManager n=context.getSystemService(NotificationManager.class);
            if (n==null || !n.areNotificationsEnabled()) return;
            if (percent<0) { n.cancel(id); return; }
            n.createNotificationChannel(new NotificationChannel(CHANNEL,I18n.t("语言包"),NotificationManager.IMPORTANCE_LOW));
            Intent open=new Intent(context,SettingsActivity.class).putExtra("tab",1).putExtra("language",code)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pending=PendingIntent.getActivity(context,id,open,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
            n.notify(id,new Notification.Builder(context,CHANNEL).setSmallIcon(R.drawable.ic_download)
                    .setContentTitle(I18n.t("语言包")+" · "+I18n.name(code)).setContentIntent(pending)
                    .setCategory(Notification.CATEGORY_PROGRESS).setOnlyAlertOnce(true).setOngoing(true)
                    .setContentText(percent>0 ? percent+"%" : I18n.t("正在检查"))
                    .setProgress(100,percent,percent==0).build());
        } catch (RuntimeException denied) { /* The in-app progress indicator remains available. */ }
    }

    static void run(Context c,final String code,final boolean remove) {
        if (status.containsKey(code)) return;
        final Context app=c.getApplicationContext();
        status.put(code,0); update(code);
        if (!remove) notice(app,code,0);
        LanguagePacks.IO.execute(new Runnable() { public void run() {
            String msg;
            try {
                if (CHECK.equals(code)) {
                    LanguagePacks.check(app);
                    msg="已检查语言包";
                } else if (remove) {
                    LanguagePacks.remove(app,code);
                    msg="语言包已移除";
                } else {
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
                    msg="已安装，点选版型即可使用";
                }
            } catch (IOException | RuntimeException failure) {
                msg=remove ? "移除失败，请重试" : Endpoints.BASE.isEmpty() ? "离线版无法下载语言包"
                        : "无法验证或下载语言包，请稍后重试";
            }
            final String outcome=msg;
            MAIN.post(new Runnable() { public void run() {
                status.remove(code);
                notice(app,code,-1);
                update(code);
                String prefix=CHECK.equals(code) ? "" : I18n.name(code)+" · ";
                Toast.makeText(app,prefix+I18n.t(outcome),Toast.LENGTH_SHORT).show();
            } });
        } });
    }
}
