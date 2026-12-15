package com.shurufa.ime;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;

/** 使用反馈：只上传用户在反馈页里写的内容和明确勾选的信息，不含输入记录、词库、剪贴板。
 *  服务端接口还没定（由"搭建用户反馈服务"负责），ENDPOINT 为空时先存进本机待发队列。 */
final class Feedback {
    /** 反馈接口（HTTPS），对接时填；为空表示服务未开通 */
    static final String ENDPOINT = Endpoints.BASE + "/prelude/feedback";
    static final java.util.concurrent.ExecutorService NET = java.util.concurrent.Executors.newSingleThreadExecutor();
    static final int MAX_TEXT = 2000, MAX_CONTACT = 100;

    private Feedback() { }

    static final class Item {
        final String text, contact;
        final boolean device;
        final long time;
        Item(String text, String contact, boolean device, long time) {
            this.text = text; this.contact = contact; this.device = device; this.time = time;
        }
    }

    static String version(Context c) {
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionName + "（" + pi.versionCode + "）";
        } catch (Exception e) { return ""; }
    }

    static String deviceInfo() {
        return android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + " · Android " + android.os.Build.VERSION.RELEASE + "（API " + android.os.Build.VERSION.SDK_INT + "）";
    }

    /** 上传前给用户看的清单 */
    static String summary(Context c, Item it) {
        StringBuilder b = new StringBuilder();
        b.append(I18n.t("反馈内容：")).append(it.text.length()).append(I18n.t(" 字\n"));
        b.append(I18n.t("联系方式：")).append(it.contact.isEmpty() ? I18n.t("未填写") : it.contact).append('\n');
        b.append(I18n.t("应用版本：")).append(version(c)).append('\n');
        b.append(I18n.t("机型与系统：")).append(it.device ? deviceInfo() : I18n.t("不附带")).append("\n\n");
        b.append(I18n.t("不包含输入记录、学习数据、词库和剪贴板内容。"));
        return b.toString();
    }

    static String json(Context c, Item it) {
        StringBuilder b = new StringBuilder("{");
        field(b, "text", it.text).append(',');
        field(b, "contact", it.contact).append(',');
        field(b, "version", version(c)).append(',');
        if (it.device) { String d = deviceInfo(); field(b, "device", d.length() > 160 ? d.substring(0, 160) : d).append(','); }
        b.append("\"time\":").append(it.time).append('}');
        return b.toString();
    }

    private static StringBuilder field(StringBuilder b, String k, String v) {
        b.append('"').append(k).append("\":\"");
        for (int i = 0; i < v.length(); i++) {
            char ch = v.charAt(i);
            switch (ch) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch)); else b.append(ch);
            }
        }
        return b.append('"');
    }

    static File outbox(Context c) { return new File(c.getFilesDir(), "feedback_outbox"); }

    static int pending(Context c) {
        String[] f = outbox(c).list();
        return f == null ? 0 : f.length;
    }

    /** 保存到待发队列；服务开通后由 flush 发送。返回给用户的提示 */
    static String submit(Context c, Item it) throws IOException {
        File dir = outbox(c);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException(I18n.t("无法保存反馈"));
        File f = new File(dir, it.time + ".json");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f), "UTF-8")) { w.write(json(c, it)); }
        return I18n.t("已保存，正在发送");
    }

    /** 发送结果：已全部送达 / 稍后重试 / 有被服务端拒绝的 */
    static final int SENT = 0, LATER = 1, REJECTED = 2, NONE = 3;

    private static android.content.SharedPreferences state(Context c) {
        return c.getSharedPreferences("feedback_status", Context.MODE_PRIVATE);
    }

    /** 发送待发队列（在 NET 线程调用）。退避：429 至少 60 秒，之后逐次加倍，最长 1 小时 */
    static int flush(Context c, boolean force) {
        File[] files = outbox(c).listFiles();
        if (files == null || files.length == 0) return NONE;
        android.content.SharedPreferences st = state(c);
        long now = System.currentTimeMillis();
        if (!force && now < st.getLong("next_at", 0)) return LATER;
        java.util.Arrays.sort(files);
        int result = SENT;
        for (File f : files) {
            int code;
            try { code = post(read(f)); } catch (IOException e) { code = -1; }
            if (code == 200 || (code >= 200 && code < 300)) {
                f.delete();
                st.edit().putInt("fails", 0).putLong("next_at", 0).apply();
                continue;
            }
            if (code == 400 || code == 403 || code == 411 || code == 413 || code == 415 || code == 422) {
                // 请求本身有问题：不再自动重试，移到 rejected 以便排查
                File bad = new File(c.getFilesDir(), "feedback_rejected");
                bad.mkdirs();
                if (!f.renameTo(new File(bad, f.getName()))) f.delete();
                result = REJECTED;
                continue;
            }
            int fails = st.getInt("fails", 0) + 1;
            long wait = Math.min(3600_000L, (code == 429 ? 60_000L : 30_000L) << Math.min(6, fails - 1));
            st.edit().putInt("fails", fails).putLong("next_at", now + wait).apply();
            return LATER;   // 限流或网络问题：剩下的也稍后再发
        }
        return result;
    }

    private static String read(File f) throws IOException {
        byte[] b = new byte[(int) f.length()];
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            int n = 0;
            while (n < b.length) { int r = in.read(b, n, b.length - n); if (r < 0) break; n += r; }
        }
        return new String(b, "UTF-8");
    }

    private static int post(String body) throws IOException {
        byte[] data = body.getBytes("UTF-8");
        if (data.length > 16 * 1024) return 413;
        java.net.HttpURLConnection h = (java.net.HttpURLConnection) new java.net.URL(ENDPOINT).openConnection();
        try {
            h.setRequestMethod("POST");
            h.setConnectTimeout(10000);
            h.setReadTimeout(15000);
            h.setDoOutput(true);
            h.setUseCaches(false);
            h.setRequestProperty("Content-Type", "application/json");
            h.setRequestProperty("X-Prelude-App", "android");
            h.setFixedLengthStreamingMode(data.length);   // 服务端要求 Content-Length，不能 chunked
            try (java.io.OutputStream o = h.getOutputStream()) { o.write(data); }
            int code = h.getResponseCode();
            try {   // 读掉响应体以便连接复用；内容不用
                java.io.InputStream in = code < 400 ? h.getInputStream() : h.getErrorStream();
                if (in != null) { byte[] skip = new byte[1024]; while (in.read(skip) > 0) { } in.close(); }
            } catch (IOException ignored) { }
            return code;
        } finally { h.disconnect(); }
    }
}
