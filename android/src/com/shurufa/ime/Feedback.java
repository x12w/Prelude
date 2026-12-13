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
    static final String ENDPOINT = "";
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
        b.append("反馈内容：").append(it.text.length()).append(" 字\n");
        b.append("联系方式：").append(it.contact.isEmpty() ? "未填写" : it.contact).append('\n');
        b.append("应用版本：").append(version(c)).append('\n');
        b.append("机型与系统：").append(it.device ? deviceInfo() : "不附带").append("\n\n");
        b.append("不包含输入记录、学习数据、词库和剪贴板内容。");
        return b.toString();
    }

    static String json(Context c, Item it) {
        StringBuilder b = new StringBuilder("{");
        field(b, "text", it.text).append(',');
        field(b, "contact", it.contact).append(',');
        field(b, "version", version(c)).append(',');
        if (it.device) field(b, "device", deviceInfo()).append(',');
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
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法保存反馈");
        File f = new File(dir, it.time + ".json");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f), "UTF-8")) { w.write(json(c, it)); }
        if (ENDPOINT.isEmpty()) return "已保存在本机，反馈服务开通后会自动发送";
        return "已加入发送队列，谢谢反馈";
    }
}
