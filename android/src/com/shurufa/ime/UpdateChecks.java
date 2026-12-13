package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** 官方新词与通用模型共用的下载约束。所有写入都在 PredictionUpdates.IO，联网期间不持有引擎或类锁。 */
final class UpdateChecks {
    private static final long MINUTE = 60_000L;
    private static final long[] RETRY = {15 * MINUTE, 60 * MINUTE, 360 * MINUTE, 1440 * MINUTE};
    private UpdateChecks() {}

    interface Fetch { String run() throws IOException; }

    static final class Busy extends IOException {
        final long wait;
        Busy(long delay) { super("服务器繁忙"); wait = Math.max(MINUTE, delay); }
    }

    static boolean metered(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm == null || cm.isActiveNetworkMetered();
        } catch (RuntimeException unavailable) { return true; }
    }

    static String check(Context c, SharedPreferences s, boolean force, int days, boolean allowMetered,
                        String label, Fetch fetch) {
        long now = System.currentTimeMillis(), retry = s.getLong("next_at", 0);
        if (!force) {
            if (days <= 0 || (retry == 0 && !ReviewHistory.due(s.getLong("tried", 0), days, now))) return "";
            if (!allowMetered && metered(c)) return "";
        }
        if (now < retry) return force ? "请稍后再试，可在 " + PredictionSettings.date(retry) + " 后重新检查" : "";
        s.edit().putLong("tried", now).apply();
        try {
            String result = fetch.run();
            s.edit().putLong("ok", System.currentTimeMillis()).remove("issue").remove("fails").remove("next_at").apply();
            return result;
        } catch (IOException failed) {
            int fails = Math.min(10, s.getInt("fails", 0) + 1);
            long wait = failed instanceof Busy ? Math.max(((Busy) failed).wait, MINUTE << Math.min(fails, 6))
                    : RETRY[Math.min(fails, RETRY.length) - 1];
            String result = label + "检查失败，" + failed.getMessage();
            // 一次未完成的下载不能仅凭 HTTP 304 当成成功。重试时间优先于常规周期。
            s.edit().remove("etag").remove("etag2").putString("issue", result).putInt("fails", fails)
                    .putLong("next_at", System.currentTimeMillis() + wait).apply();
            return result;
        }
    }

    /** 304 只复用上一次的签名信封，仍执行验签、时效、撤回、兼容性和文件校验。 */
    static byte[] manifest(SharedPreferences s, String base, String suffix) throws IOException {
        String envelope = s.getString("envelope" + suffix, "");
        String tag = !envelope.isEmpty() && base.equals(s.getString("base" + suffix, ""))
                ? s.getString("etag" + suffix, "") : "";
        OfficialWords.Http h = OfficialWords.get(base + "manifest.json", tag, OfficialWords.Manifest.MAX);
        if (h.code == 304 && !tag.isEmpty()) return envelope.getBytes(StandardCharsets.UTF_8);
        if (h.code == 429 || h.code == 503) throw new Busy(h.retryAfter);
        if (h.code == 404) return null;
        if (h.code != 200 || h.body == null) throw new IOException("服务器返回 " + h.code);
        // 存原文而非解析后的字段。若后续任一步失败，check 清除 ETag 强制重取。
        s.edit().putString("base" + suffix, base).putString("etag" + suffix, h.etag)
                .putString("envelope" + suffix, new String(h.body, StandardCharsets.UTF_8)).apply();
        return h.body;
    }

    static int lastSerial(SharedPreferences s, String ch, String suffix) {
        int legacy = ch.equals(s.getString("channel" + suffix, "")) ? s.getInt("serial" + suffix, 0) : 0;
        return Math.max(legacy, s.getInt("serial" + suffix + "_" + ch, 0));
    }

    static HashSet<String> revoked(SharedPreferences s) {
        HashSet<String> out = new HashSet<>();
        for (String x : s.getString("revoked", "").split(",")) if (!x.isEmpty()) out.add(x);
        return out;
    }

    /** 先持久化已确认的撤回，即使随后取文件失败也不再允许激活。 */
    static HashSet<String> accept(SharedPreferences s, String ch, String suffix, int serial,
                                  Map<String, Object> payload) throws IOException {
        if (serial <= 0 || serial < lastSerial(s, ch, suffix)) throw new IOException("清单序号回退，已拒绝");
        HashSet<String> rev = revoked(s);
        Object list = payload.get("revoked");
        if (list != null && !(list instanceof List)) throw new IOException("撤回列表不符");
        if (list != null) for (Object x : (List<?>) list) {
            if (!(x instanceof String) || !((String) x).matches("[0-9a-f]{64}")) throw new IOException("撤回摘要不符");
            rev.add((String) x);
        }
        StringBuilder revoked = new StringBuilder();
        for (String sha : rev) {
            if (revoked.length() > 0) revoked.append(',');
            revoked.append(sha);
        }
        SharedPreferences.Editor e = s.edit().putInt("serial" + suffix + "_" + ch, serial)
                .putString("revoked", revoked.toString());
        if (rev.contains(s.getString("pending", "")) || rev.contains(s.getString("pending_vocab", "")))
            clearPending(e);
        if (rev.contains(s.getString("prev", "")) || rev.contains(s.getString("prev_vocab", "")))
            e.remove("prev").remove("prev_vocab");
        if (rev.contains(s.getString("wait", ""))) e.remove("wait").remove("wait_baseline");
        save(e);
        return rev;
    }

    static SharedPreferences.Editor clearPending(SharedPreferences.Editor e) {
        return e.remove("pending").remove("pending_manifest").remove("pending_channel")
                .remove("pending_version").remove("pending_count").remove("pending_rule_count").remove("pending_notes").remove("pending_v2")
                .remove("pending_vocab").remove("pending_baseline").remove("pending_min").remove("pending_max");
    }

    static void save(SharedPreferences.Editor e) throws IOException {
        if (!e.commit()) throw new IOException("无法保存更新状态");
    }

    /** 清除本地包，但保留所有频道已接受的版本、序号、摘要和撤回记录。 */
    static void clearLocal(SharedPreferences s) {
        SharedPreferences.Editor e = s.edit();
        for (String k : s.getAll().keySet()) {
            if (k.startsWith("highest") || k.startsWith("serial") || k.startsWith("channel")
                    || k.equals("revoked")) continue;
            e.remove(k);
        }
        e.apply();
    }
}
