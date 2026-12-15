package com.shurufa.ime;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Map;

/**
 * App 自身更新：签名清单（与官方新词同一把密钥、同一种信封）→ 下载 APK → 核对大小、SHA-256、
 * 包名、版本号和签名证书（须与清单和当前安装的一致）→ 交给系统安装器（PackageInstaller，需要用户确认）。
 * 只下载，不上传；请求不带设备标识。
 */
final class AppUpdate {
    static final String HOST = Endpoints.BASE + "/prelude/app/v1/";
    static final String BETA = "app_beta";
    static final long MAX_APK = 64L * 1024 * 1024;
    private static final String ACTION = "com.shurufa.ime.UPDATE_STATUS";

    static final class Info {
        int versionCode, serial;
        String versionName = "", sha256 = "", cert = "", notes = "", channel = "";
        long size, expires;
    }

    private static SharedPreferences state(Context c) { return c.getSharedPreferences("app_update", Context.MODE_PRIVATE); }
    static String channel(Context c) {
        return c.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(BETA, false) ? "beta" : "stable";
    }

    static int installedVersion(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode; }
        catch (PackageManager.NameNotFoundException e) { return 0; }
    }

    @SuppressWarnings("deprecation")
    static String certOf(PackageInfo info) {
        if (info == null || info.signatures == null || info.signatures.length != 1) return "";
        return sha256(info.signatures[0].toByteArray());
    }

    @SuppressWarnings("deprecation")
    static String installedCert(Context c) {
        try { return certOf(c.getPackageManager().getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNATURES)); }
        catch (PackageManager.NameNotFoundException e) { return ""; }
    }

    static String sha256(byte[] b) { return WordPack.sha256(b); }

    // Only a hint for the language pages. Installation always rechecks the signed
    // manifest, channel, expiry and certificate through the normal update dialog.
    static String available(Context c) {
        SharedPreferences s=state(c);
        if (!channel(c).equals(s.getString("offer_channel",""))
                || s.getLong("offer_expires",0)<=System.currentTimeMillis()/1000L
                || s.getInt("offer_version",0)<=installedVersion(c)) return "";
        return s.getString("offer_name","");
    }

    private static Info remember(SharedPreferences s,Info next) {
        SharedPreferences.Editor e=s.edit().putLong("checked",System.currentTimeMillis());
        if (next==null) e.remove("offer_channel").remove("offer_expires").remove("offer_version").remove("offer_name");
        else e.putString("offer_channel",next.channel).putLong("offer_expires",next.expires)
                .putInt("offer_version",next.versionCode).putString("offer_name",next.versionName);
        e.apply();
        return next;
    }

    /** 检查清单。返回 null 表示已是最新；抛出异常带可读原因 */
    static Info check(Context c) throws IOException {
        SharedPreferences s = state(c);
        String ch = channel(c);
        OfficialWords.Http m = OfficialWords.get(HOST + ch + "/manifest.json", null, OfficialWords.Manifest.MAX);
        if (!ch.equals(channel(c))) throw new IOException("更新频道已改变，请重新检查");
        if (m.code == 404) return remember(s,null);
        if (m.code == 429 || m.code == 503) throw new IOException("服务器繁忙，请稍后再试");
        if (m.code != 200 || m.body == null) throw new IOException("服务器返回 " + m.code);
        Map<String, Object> o = OfficialWords.Manifest.payload(m.body, OfficialWords.KEYS);
        Info i = parse(o, ch, c.getPackageName(), Build.VERSION.SDK_INT, System.currentTimeMillis());
        if (UpdateChecks.accept(s, ch, "", i.serial, o).contains(i.sha256))
            throw new IOException("该版本已被撤回");
        if (i.versionCode <= installedVersion(c)) return remember(s,null);
        if (!i.cert.equals(installedCert(c))) throw new IOException("新版本签名与当前安装不一致，已拒绝");
        return remember(s,i);
    }

    static Info parse(Map<String, Object> o, String ch, String packageName, int sdk, long now) throws IOException {
        Info i = new Info();
        if (!"PreludeApp1".equals(OfficialWords.Manifest.str(o, "format"))) throw new IOException("清单格式不符");
        if (!ch.equals(OfficialWords.Manifest.str(o, "channel"))) throw new IOException("清单频道不符");
        i.channel = ch;
        if (!packageName.equals(OfficialWords.Manifest.str(o, "package"))) throw new IOException("清单包名不符");
        i.versionCode = OfficialWords.Manifest.integer(o, "versionCode");
        i.serial = OfficialWords.Manifest.integer(o, "serial");
        if (i.versionCode == 0 || i.serial == 0) throw new IOException("版本或清单序号无效");
        i.expires = OfficialWords.Manifest.num(o, "expires");
        i.size = OfficialWords.Manifest.num(o, "size");
        i.versionName = OfficialWords.Manifest.str(o, "versionName");
        i.sha256 = OfficialWords.Manifest.str(o, "sha256");
        i.cert = OfficialWords.Manifest.str(o, "certSha256").toLowerCase(java.util.Locale.ROOT).replace(":", "");
        Object n = o.get("notes");
        i.notes = n instanceof String ? (String) n : "";
        if (i.notes.length() > 500) i.notes = i.notes.substring(0, 500);
        if (o.containsKey("minSdk") && OfficialWords.Manifest.integer(o, "minSdk") > sdk)
            throw new IOException("新版本需要更高的 Android 版本");
        if (i.expires <= now / 1000L) throw new IOException("清单已过期");
        if (!i.sha256.matches("[0-9a-f]{64}") || !i.cert.matches("[0-9a-f]{64}")) throw new IOException("清单摘要格式错误");
        if (i.size <= 0 || i.size > MAX_APK) throw new IOException("安装包大小超出范围");
        return i;
    }

    interface Progress { void update(long done, long total); }

    /** 下载并逐项校验，返回校验过的 APK 文件 */
    @SuppressWarnings("deprecation")
    static File download(Context c, Info i, Progress p) throws IOException {
        File dir = new File(c.getCacheDir(), "update");
        dir.mkdirs();
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) if (!f.getName().startsWith(i.sha256)) f.delete();
        File apk = new File(dir, i.sha256 + ".apk");
        if (!(apk.length() == i.size && i.sha256.equals(fileSha(apk)))) {
            HttpURLConnection h = (HttpURLConnection) new URL(HOST + i.channel + "/" + i.sha256 + ".apk").openConnection();
            transfer(i, h, new File(dir, i.sha256 + ".part"), apk, p);
        } else if (p != null) p.update(i.size, i.size);
        PackageInfo info = c.getPackageManager().getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNATURES);
        if (info == null || !c.getPackageName().equals(info.packageName)) { apk.delete(); throw new IOException("安装包内容不符"); }
        if (info.versionCode != i.versionCode) { apk.delete(); throw new IOException("安装包版本与清单不符"); }
        String cert = certOf(info);
        // 部分系统读不到归档签名（返回空）：此时以清单证书 + 当前安装证书为准，系统安装器也会拒绝签名不同的覆盖安装
        if (!cert.isEmpty() && !cert.equals(i.cert)) { apk.delete(); throw new IOException("安装包签名不符"); }
        return apk;
    }

    /** 续传起点以实际响应为准，进度只计入已写入的字节。校验成功后才把临时文件移为 APK。 */
    static void transfer(Info i, HttpURLConnection h, File part, File apk, Progress p) throws IOException {
        long have = part.length() < i.size ? part.length() : 0;
        try {
            h.setConnectTimeout(15000);
            h.setReadTimeout(30000);
            h.setInstanceFollowRedirects(false);
            if (have > 0) h.setRequestProperty("Range", "bytes=" + have + "-");
            int code = h.getResponseCode();
            if (code == 200) have = 0;
            else if (code != 206) throw new IOException(code == 404 ? "安装包暂不可用，请重新检查" : "服务器返回 " + code);
            else if (!("bytes " + have + "-" + (i.size - 1) + "/" + i.size).equals(h.getHeaderField("Content-Range")))
                throw new IOException("续传位置不符，请稍后重试");
            if (p != null) p.update(have, i.size);
            try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(part, have > 0)) {
                byte[] buf = new byte[65536];
                long done = have;
                for (int n; (n = in.read(buf)) != -1; ) {
                    done += n;
                    if (done > i.size) throw new IOException("安装包大小不符");
                    out.write(buf, 0, n);
                    if (p != null) p.update(done, i.size);
                }
            }
        } finally { h.disconnect(); }
        if (part.length() < i.size) throw new IOException("下载中断，下次将继续下载");
        if (part.length() != i.size || !i.sha256.equals(fileSha(part))) { part.delete(); throw new IOException("安装包校验失败"); }
        if (!part.renameTo(apk)) throw new IOException("无法保存安装包");
    }

    private static String fileSha(File f) {
        if (!f.isFile()) return "";
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) != -1; ) md.update(buf, 0, n);
            StringBuilder b = new StringBuilder();
            for (byte x : md.digest()) b.append(Integer.toHexString((x & 255) | 256).substring(1));
            return b.toString();
        } catch (Exception e) { return ""; }
    }

    /** Android 8+ 需要用户允许"安装未知应用" */
    static boolean canInstall(Context c) {
        try {
            return (Boolean) PackageManager.class.getMethod("canRequestPackageInstalls").invoke(c.getPackageManager());
        } catch (Exception e) { return true; }
    }

    static Intent unknownSourcesSettings(Context c) {
        return new Intent("android.settings.MANAGE_UNKNOWN_APP_SOURCES", Uri.parse("package:" + c.getPackageName()));
    }

    /** 用 PackageInstaller 会话交给系统安装器，系统会弹出确认 */
    static void install(Context c, File apk) throws IOException {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(c.getPackageName());
        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("prelude.apk", 0, apk.length())) {
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) != -1; ) out.write(buf, 0, n);
                s.fsync(out);
            }
            Intent cb = new Intent(c, Receiver.class).setAction(ACTION);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? 0x02000000 /* FLAG_MUTABLE */ : 0);
            s.commit(PendingIntent.getBroadcast(c, id, cb, flags).getIntentSender());
        } catch (IOException | RuntimeException e) {
            try { pi.abandonSession(id); } catch (RuntimeException ignored) { }
            throw e instanceof IOException ? (IOException) e : new IOException("无法启动安装");
        }
    }

    /** 安装会话回调：需要用户确认时打开系统确认页 */
    public static final class Receiver extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { c.startActivity(confirm); } catch (RuntimeException ignored) { }
                }
            } else if (status != PackageInstaller.STATUS_SUCCESS) {
                String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                android.widget.Toast.makeText(c, "安装未完成" + (msg == null ? "" : "：" + msg), android.widget.Toast.LENGTH_LONG).show();
            }
        }
    }
}
