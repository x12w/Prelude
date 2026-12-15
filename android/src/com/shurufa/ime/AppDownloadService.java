package com.shurufa.ime;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Locale;

/** 只在设置页确认下载 APK 后启动。任务归服务所有，重新打开页面时可以接回同一份进度。 */
public final class AppDownloadService extends Service {
    static final String OPEN = "com.shurufa.ime.OPEN_DOWNLOAD";
    static final String PERMISSION = "android.permission.POST_NOTIFICATIONS";
    private static final String CHANNEL = "app_downloads";
    private static final int PROGRESS = 1701, RESULT = 1702;

    // 只在主线程交换状态。Intent 不接收外部传来的下载地址、文件名或安装指令。
    private static AppUpdate.Info active;
    private static String summary = "";
    private static int percent;
    private static WeakReference<SettingsActivity> screen = new WeakReference<>(null);
    private final Handler main = new Handler(Looper.getMainLooper());
    private AppUpdate.Info task;

    static boolean running() { return active != null; }
    static String progress() { return summary; }
    static void attach(SettingsActivity a) { screen = new WeakReference<>(a); }
    static void detach(SettingsActivity a) { if (screen.get() == a) screen.clear(); }

    static void start(Context c, AppUpdate.Info checked) {
        if (running()) return;
        active = checked;
        percent = -1;
        summary = I18n.t("准备下载…");
        try {
            if (c.startForegroundService(new Intent(c, AppDownloadService.class)) == null)
                throw new IllegalStateException(I18n.t("无法启动下载服务"));
            clearResult(c);
        } catch (RuntimeException err) {
            active = null;
            summary = "";
            throw err;
        }
    }

    private static SharedPreferences state(Context c) {
        return c.getSharedPreferences("app_update", MODE_PRIVATE);
    }

    static String result(Context c) {
        SharedPreferences prefs = state(c);
        String saved = prefs.getString("download_result", "");
        if (saved.isEmpty()) return "";
        if (prefs.getInt("download_version", 0) <= AppUpdate.installedVersion(c)
                || !AppUpdate.channel(c).equals(prefs.getString("download_channel", ""))) {
            clearResult(c);
            return "";
        }
        return saved;
    }

    static void clearResult(Context c) {
        state(c).edit().remove("download_result").remove("download_channel")
                .remove("download_version").remove("download_name").apply();
        try { c.getSystemService(NotificationManager.class).cancel(RESULT); }
        catch (RuntimeException ignored) { }
    }

    static boolean notificationsOn(Context c) {
        NotificationManager n = c.getSystemService(NotificationManager.class);
        if (n == null || !n.areNotificationsEnabled()) return false;
        NotificationChannel channel = n.getNotificationChannel(CHANNEL);
        return channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        I18n.load(this);
        if (active == null) { stopSelf(); return START_NOT_STICKY; }
        if (task != null) return START_NOT_STICKY;
        task = active;
        try {
            NotificationManager notifications = getSystemService(NotificationManager.class);
            NotificationChannel channel = new NotificationChannel(CHANNEL, I18n.t("应用更新"), NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(I18n.t("安装包下载进度和校验结果"));
            channel.setShowBadge(false);
            notifications.createNotificationChannel(channel);
            startForeground(PROGRESS, progressNotification(this));
        } catch (RuntimeException unavailable) {
            finish(null, I18n.t("无法启动下载，请检查系统设置"));
            return START_NOT_STICKY;
        }
        final AppUpdate.Info checked = task;
        new Thread(new Runnable() {
            public void run() {
                File apk = null;
                String error = null;
                try {
                    apk = AppUpdate.download(getApplicationContext(), checked, new AppUpdate.Progress() {
                        long last = -1;
                        public void update(final long done, final long total) {
                            long now = SystemClock.uptimeMillis();
                            if (last >= 0 && done < total && now - last < 400) return;
                            last = now;
                            main.post(new Runnable() { public void run() { publish(done, total); } });
                        }
                    });
                } catch (IOException e) { error = I18n.t(e.getMessage()); }
                catch (RuntimeException e) { error = I18n.t("下载出错"); }
                final File file = apk;
                final String issue = error;
                main.post(new Runnable() { public void run() { finish(file, issue); } });
            }
        }, "PreludeAppDownload").start();
        return START_NOT_STICKY;
    }

    private static Notification.Builder notice(Context c, String title, String detail) {
        Intent i = new Intent(c, SettingsActivity.class).setAction(OPEN)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(c, 0, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_download).setContentTitle(title).setContentText(detail)
                .setContentIntent(open).setOnlyAlertOnce(true).setShowWhen(false);
    }

    private static Notification progressNotification(Context c) {
        Notification.Builder b = notice(c, I18n.t("正在下载闻弦 ") + active.versionName, summary)
                .setCategory(Notification.CATEGORY_PROGRESS).setOngoing(true)
                .setProgress(100, Math.max(0, percent), percent < 0 || percent == 100);
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    // 授权窗口可能比下载持续得更久。授权后立即补发当前进度或已完成的结果。
    static void refreshNotification(Context c) {
        try {
            NotificationManager n = c.getSystemService(NotificationManager.class);
            if (running()) {
                n.notify(PROGRESS, progressNotification(c));
                return;
            }
            String saved = result(c);
            if (saved.isEmpty() || !notificationsOn(c)) return;
            boolean ready = !"failed".equals(saved);
            String name = state(c).getString("download_name", "");
            Notification.Builder b = notice(c, ready ? I18n.t("闻弦 ") + name + I18n.t(" 已下载") : I18n.t("更新下载未完成"),
                    ready ? I18n.t("安装包已校验，点按返回确认安装") : I18n.t("点按返回重试"));
            n.notify(RESULT, b.setAutoCancel(true).build());
        } catch (RuntimeException ignored) { } // 通知被系统限制时仍继续下载
    }

    private void publish(long done, long total) {
        if (task == null || task != active) return;
        percent = (int) (100L * done / total);
        String next = done == total ? I18n.t("正在校验安装包…") : String.format(Locale.ROOT,
                "%d%%  ·  %.1f / %.1f MB", percent, done / 1048576.0, total / 1048576.0);
        if (next.equals(summary)) return;
        summary = next;
        SettingsActivity a = screen.get();
        if (a != null) a.updateDownloadProgress();
        refreshNotification(this);
    }

    private void finish(File apk, String error) {
        if (task == null || task != active) return;
        AppUpdate.Info checked = task;
        task = null;
        active = null;
        summary = "";
        stopForeground(STOP_FOREGROUND_REMOVE);
        SettingsActivity a = screen.get();
        if (!checked.channel.equals(AppUpdate.channel(this))) {
            if (a != null) a.handleDownloadResult(null, I18n.t("更新频道已改变，请重新检查"));
        } else if (a == null || !a.handleDownloadResult(apk, error)) {
            state(this).edit().putString("download_result", apk == null ? "failed" : checked.sha256)
                    .putInt("download_version", checked.versionCode).putString("download_name", checked.versionName)
                    .putString("download_channel", checked.channel).apply();
            if (a != null) a.updateDownloadProgress();
            refreshNotification(this);
        }
        stopSelf();
    }

    @Override public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (task == active) { active = null; summary = ""; }
        super.onDestroy();
    }
}
