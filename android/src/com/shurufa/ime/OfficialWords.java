package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;

/**
 * 官方新词：从 Prelude 服务器（Endpoints.BASE，构建时注入）下载签名清单和它指向的小词包（PreludeWords1）。
 * 与"我的词库"（PredictionUpdates）分开保存、分开回退。只下载，不上传任何内容，请求不带设备标识。
 * 检查顺序：验签 → 频道/过期/最低版本 → 序号不回退 → 撤回列表 → 下载并核对长度与 SHA-256 → WordPack.parse。
 */
final class OfficialWords {
    static final String HOST = Endpoints.BASE + "/prelude/words/v1/";
    static final String HOST2 = Endpoints.BASE + "/prelude/words/v2/";
    // keyId（公钥 DER 的 SHA-256 前 16 位）→ SubjectPublicKeyInfo DER（Base64）。按 keyId 保存，换密钥时新旧并存。
    // 正式发布密钥（私钥只在发布者电脑上，见 server/words/publish.py）。
    static final String[][] KEYS = {
            {"3cc3a5dcac74f729", "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEkvO8VaxcAnoenjRVKQwNKrxUSygtDQAiPoIJb02D9xqkghCQqKDKFsufeqUbbjMQgGN8Xdri9nJXnoT9dgDjsQ=="},
    };
    static final String ON = "official_on", AUTO = "official_auto", DAYS = "official_days",
            CHANNEL = "official_beta", METERED = "official_metered";
    private static final long MINUTE = 60_000L;
    private static volatile WordPack active = WordPack.EMPTY;
    private static volatile boolean loaded;

    static SharedPreferences state(Context c) { return c.getSharedPreferences("official_words", Context.MODE_PRIVATE); }
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("settings", Context.MODE_PRIVATE); }
    private static File dir(Context c) { File d = new File(c.getFilesDir(), "official"); d.mkdirs(); return d; }
    private static File file(Context c, String sha) { return new File(dir(c), sha + ".tsv"); }

    static boolean enabled(Context c) { return prefs(c).getBoolean(ON, false); }
    static String channel(Context c) { return prefs(c).getBoolean(CHANNEL, false) ? "beta" : "stable"; }
    static WordPack words() { return active; }

    /** 冷启动读取当前版本；文件损坏时尝试上一版，再不行就停用这一来源 */
    static synchronized void attach(Context c) {
        if (loaded) return;
        loaded = true;
        SharedPreferences s = state(c);
        WordPack.setSuppressed(lines(s.getString("suppress", "")));
        if (!enabled(c)) { active = WordPack.EMPTY; return; }
        for (String key : new String[]{"sha", "prev"}) {
            String sha = s.getString(key, "");
            if (sha.isEmpty() || revoked(s).contains(sha)) continue;
            try {
                active = load(c, sha);
                if (key.equals("prev")) s.edit().putString("sha", sha).remove("prev").apply();
                return;
            } catch (IOException ignored) { }
        }
        active = WordPack.EMPTY;
    }

    private static WordPack load(Context c, String sha) throws IOException {
        byte[] bytes;
        try (InputStream in = new FileInputStream(file(c, sha))) { bytes = WordPack.readBytes(in); }
        if (!WordPack.sha256(bytes).equals(sha)) throw new IOException("本机词包已损坏");
        if (WordPack.isV2(bytes)) {
            int[] v = new int[1];
            java.util.TreeMap<String, int[]> rows = WordPack.rows2(bytes, v);
            return WordPack.fromRows2(v[0], sha, rows);
        }
        return WordPack.parse(bytes).markOfficial();
    }

    private static HashSet<String> revoked(SharedPreferences s) {
        HashSet<String> out = new HashSet<>();
        for (String x : s.getString("revoked", "").split(",")) if (!x.isEmpty()) out.add(x);
        return out;
    }

    private static int appVersion(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode; }
        catch (Exception e) { return 0; }
    }

    static final class Http { int code; byte[] body; String etag; long retryAfter; }

    static Http get(String url, String etag, int limit) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        try {
            h.setConnectTimeout(15000);
            h.setReadTimeout(20000);
            h.setInstanceFollowRedirects(false);   // 不跟随跳转：只信任固定域名
            h.setUseCaches(false);
            if (etag != null && !etag.isEmpty()) h.setRequestProperty("If-None-Match", etag);
            Http r = new Http();
            r.code = h.getResponseCode();
            r.etag = h.getHeaderField("ETag");
            try { r.retryAfter = Long.parseLong(h.getHeaderField("Retry-After")) * 1000; } catch (Exception ignored) { }
            if (r.code == 200) {
                long declared = h.getContentLength();
                if (declared > limit) throw new IOException("下载内容超过上限");
                try (InputStream in = h.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    for (int n; (n = in.read(buf)) != -1; ) {
                        if (out.size() + n > limit) throw new IOException("下载内容超过上限");
                        out.write(buf, 0, n);
                    }
                    r.body = out.toByteArray();
                }
            }
            return r;
        } finally { h.disconnect(); }
    }

    private static boolean metered(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm != null && cm.isActiveNetworkMetered();
        } catch (RuntimeException e) { return false; }
    }

    /** 检查更新。force=手动（跳过周期和计费网络限制，但仍遵守服务端退避）。返回给用户看的结果，空串表示未到期 */
    static synchronized String check(Context c, boolean force) {
        attach(c);
        if (!enabled(c)) return "官方新词未开启";
        SharedPreferences s = state(c);
        long now = System.currentTimeMillis();
        int days = prefs(c).getInt(DAYS, 7);
        if (!force) {
            if (days <= 0 || !ReviewHistory.due(s.getLong("tried", 0L), days, now)) return "";
            if (!prefs(c).getBoolean(METERED, false) && metered(c)) return "";
        }
        if (now < s.getLong("next_at", 0L)) return "服务器繁忙，请稍后再试";
        SharedPreferences.Editor e = s.edit().putLong("tried", now);
        String result;
        try {
            result = fetch(c, s, e, now);
            e.putLong("ok", now).remove("issue").putInt("fails", 0).remove("next_at");
        } catch (Busy b) {
            int fails = s.getInt("fails", 0) + 1;
            e.putInt("fails", fails).putLong("next_at", now + Math.max(b.wait, MINUTE << Math.min(fails, 6)));
            result = "服务器繁忙，稍后自动重试";
            e.putString("issue", result);
        } catch (IOException failed) {
            int fails = s.getInt("fails", 0) + 1;
            long[] steps = {15 * MINUTE, 60 * MINUTE, 360 * MINUTE, 1440 * MINUTE};
            e.putInt("fails", fails).putLong("next_at", now + steps[Math.min(fails, steps.length) - 1]);
            result = "检查失败：" + failed.getMessage() + "，已保留当前词包";
            e.putString("issue", result);
        }
        e.apply();
        return result;
    }

    private static final class Busy extends IOException { final long wait; Busy(long w) { wait = w; } }

    private static java.util.List<String> lines(String text) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (String x : text.split("\n")) if (!x.isEmpty()) out.add(x);
        return out;
    }

    /** 当前已装的 v2 内容版本（0=没有 v2 词包）。模型清单的 wordsBaseline 与它比较 */
    static int installedV2(Context c) {
        SharedPreferences s = state(c);
        return enabled(c) && s.getBoolean("v2", false) && !s.getString("sha", "").isEmpty() ? s.getInt("version", 0) : 0;
    }

    private static String fetch(Context c, SharedPreferences s, SharedPreferences.Editor e, long now) throws IOException {
        String r = fetch2(c, s, e, now);
        if (r != null) return r;
        if (s.getBoolean("v2", false)) return "暂无官方词包";
        return fetch1(c, s, e, now);
    }

    // —— v2：full 快照 + 首尾相接的增量链；任何一步不符就退回 full ——
    static final int MAX_DELTAS = 10;

    /** 返回 null 表示服务器没有 v2（404），由调用方退回 v1 */
    private static String fetch2(Context c, SharedPreferences s, SharedPreferences.Editor e, long now) throws IOException {
        String ch = channel(c);
        String base = HOST2 + ch + "/";
        boolean sameChannel = ch.equals(s.getString("channel2", ""));
        Http m = get(base + "manifest.json", sameChannel ? s.getString("etag2", "") : "", Manifest.MAX);
        if (m.code == 429 || m.code == 503) throw new Busy(Math.max(60_000L, m.retryAfter));
        if (m.code == 404) return null;
        if (m.code == 304) return applyPendingIfAuto(c, s, e, "官方新词已是最新");
        if (m.code != 200 || m.body == null) throw new IOException("服务器返回 " + m.code);
        java.util.Map<String, Object> o = Manifest.payload(m.body, KEYS);
        if (!WordPack.FORMAT2.equals(Manifest.str(o, "format"))) throw new IOException("词包格式不受支持");
        if (!ch.equals(Manifest.str(o, "channel"))) throw new IOException("清单频道不符");
        if (Manifest.num(o, "expires") * 1000 < now) throw new IOException("清单已过期");
        int serial = (int) Manifest.num(o, "serial"), version = (int) Manifest.num(o, "version");
        if ((int) Manifest.num(o, "minApp") > appVersion(c)) return "新词包需要更新 App 后使用";
        if (serial < (sameChannel ? s.getInt("serial2", 0) : 0)) throw new IOException("清单序号回退，已拒绝");
        Object fo = o.get("full");
        if (!(fo instanceof java.util.Map)) throw new IOException("清单缺少 full");
        @SuppressWarnings("unchecked") java.util.Map<String, Object> full = (java.util.Map<String, Object>) fo;
        String fullSha = Manifest.str(full, "sha256"), result = Manifest.str(o, "resultSha256");
        long fullSize = Manifest.num(full, "size");
        int fullCount = (int) Manifest.num(full, "count");
        if (!fullSha.matches("[0-9a-f]{64}") || !fullSha.equals(result) || Manifest.num(full, "version") != version)
            throw new IOException("清单摘要格式错误");
        if (fullSize <= 0 || fullSize > WordPack.MAX_BYTES) throw new IOException("词包大小超出范围");
        // 撤回与压低
        HashSet<String> rev = revoked(s);
        Object ro = o.get("revoked");
        if (ro instanceof java.util.List) for (Object x : (java.util.List<?>) ro)
            if (x instanceof String && ((String) x).matches("[0-9a-f]{64}")) rev.add((String) x);
        StringBuilder sup = new StringBuilder();
        java.util.ArrayList<String> supList = new java.util.ArrayList<>();
        Object so = o.get("suppress");
        if (so instanceof java.util.List) for (Object x : (java.util.List<?>) so)
            if (x instanceof String && ((String) x).length() <= 64 && ((String) x).indexOf('\n') < 0) { supList.add((String) x); sup.append(x).append('\n'); }
        WordPack.setSuppressed(supList);
        Object no = o.get("notes");
        String notes = no instanceof String ? (String) no : "";
        if (notes.length() > 200) notes = notes.substring(0, 200);
        e.putString("revoked", join(rev)).putInt("serial2", serial).putString("channel2", ch).putString("suppress", sup.toString());
        if (m.etag != null) e.putString("etag2", m.etag);
        String cur = s.getBoolean("v2", false) ? s.getString("sha", "") : "";
        String revokedNote = "";
        if (!cur.isEmpty() && rev.contains(cur)) {
            revokedNote = "当前词包已被撤回。";
            String prev = s.getString("prev", "");
            if (!prev.isEmpty() && !rev.contains(prev)) { swapTo(c, e, prev, ""); cur = prev; }
            else { e.remove("sha").remove("prev"); install(c, WordPack.EMPTY); cur = ""; }
        } else PredictionUpdates.reinstall(c);   // suppress 可能变了
        if (rev.contains(result)) return revokedNote + "最新词包已被撤回";
        if (result.equals(cur)) return revokedNote + "官方新词已是最新（版本 " + version + "）";
        if (result.equals(s.getString("skip", ""))) return revokedNote + "已回退此版本，暂不自动应用";
        if (version < s.getInt("highest2_" + ch, 0) && !result.equals(s.getString("pending", "")))
            throw new IOException("词包版本回退，已拒绝");
        File f = file(c, result);
        if (!(f.exists() && f.length() == fullSize)) {
            byte[] body = null;
            if (!cur.isEmpty()) body = viaDeltas(c, base, o, cur, s.getInt("version", 0), version, result);
            if (body == null) {
                Http p = get(base + "full/" + fullSha + ".tsv", null, (int) fullSize + 1);
                if (p.code == 429 || p.code == 503) throw new Busy(Math.max(60_000L, p.retryAfter));
                if (p.code == 404) { e.remove("etag2"); throw new IOException("词包暂不可用，稍后重新检查"); }
                if (p.code != 200 || p.body == null) throw new IOException("服务器返回 " + p.code);
                if (p.body.length != fullSize || !WordPack.sha256(p.body).equals(fullSha)) throw new IOException("词包校验失败");
                body = p.body;
            }
            int[] v = new int[1];
            java.util.TreeMap<String, int[]> rows = WordPack.rows2(body, v);
            if (v[0] != version || rows.size() != fullCount) throw new IOException("词包与清单不符");
            File tmp = new File(dir(c), result + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(body); out.getFD().sync(); }
            if (!tmp.renameTo(f)) throw new IOException("无法保存词包");
        }
        WordPack w = load(c, result);
        e.putString("pending", result).putInt("pending_version", version)
                .putInt("pending_count", w.terms.size()).putString("pending_notes", notes).putBoolean("pending_v2", true);
        if (prefs(c).getBoolean(AUTO, true)) {
            applyNow(c, e, s, result, w);
            return revokedNote + "已更新到官方新词版本 " + version + "（" + w.terms.size() + " 词）";
        }
        return revokedNote + "发现新版本 " + version + "，可在设置中应用";
    }

    /** 沿增量链从本机版本合并到目标版本；链不连续、文件缺失或摘要不符时返回 null（改走 full） */
    private static byte[] viaDeltas(Context c, String base, java.util.Map<String, Object> o, String curSha, int curVersion,
                                    int target, String result) throws IOException {
        Object dl = o.get("deltas");
        if (!(dl instanceof java.util.List) || curVersion <= 0 || curVersion >= target) return null;
        java.util.List<?> deltas = (java.util.List<?>) dl;
        if (deltas.size() > MAX_DELTAS) return null;
        java.util.TreeMap<String, int[]> rows;
        try {
            byte[] mine;
            try (InputStream in = new FileInputStream(file(c, curSha))) { mine = WordPack.readBytes(in); }
            if (!WordPack.isV2(mine) || !WordPack.sha256(mine).equals(curSha)) return null;
            rows = WordPack.rows2(mine, null);
        } catch (IOException damaged) { return null; }
        int at = curVersion;
        for (Object x : deltas) {
            if (!(x instanceof java.util.Map)) return null;
            @SuppressWarnings("unchecked") java.util.Map<String, Object> d = (java.util.Map<String, Object>) x;
            int b = (int) Manifest.num(d, "base"), v = (int) Manifest.num(d, "version");
            if (b < at) continue;            // 比本机旧的增量
            if (b != at || v <= b) return null;   // 不首尾相接
            String sha = Manifest.str(d, "sha256");
            long size = Manifest.num(d, "size");
            if (!sha.matches("[0-9a-f]{64}") || size < 0 || size > WordPack.MAX_BYTES) return null;
            Http p = get(base + "delta/" + sha + ".tsv", null, (int) size + 1);
            if (p.code == 429 || p.code == 503) throw new Busy(Math.max(60_000L, p.retryAfter));
            if (p.code != 200 || p.body == null || p.body.length != size || !WordPack.sha256(p.body).equals(sha)) return null;
            try { WordPack.applyDelta2(rows, p.body, v); } catch (IOException bad) { return null; }
            at = v;
        }
        if (at != target) return null;
        byte[] merged = WordPack.canonical2(target, rows);
        return WordPack.sha256(merged).equals(result) ? merged : null;
    }

    private static String fetch1(Context c, SharedPreferences s, SharedPreferences.Editor e, long now) throws IOException {
        String base = HOST + channel(c) + "/";
        boolean sameChannel = channel(c).equals(s.getString("channel", ""));
        Http m = get(base + "manifest.json", sameChannel ? s.getString("etag", "") : "", Manifest.MAX);
        if (m.code == 429 || m.code == 503) throw new Busy(Math.max(60_000L, m.retryAfter));
        if (m.code == 404) return "暂无官方词包";
        if (m.code == 304) return applyPendingIfAuto(c, s, e, "官方新词已是最新");
        if (m.code != 200 || m.body == null) throw new IOException("服务器返回 " + m.code);
        Manifest man = Manifest.verify(m.body, KEYS);
        if (!man.channel.equals(channel(c))) throw new IOException("清单频道不符");
        if (man.expires * 1000 < now) throw new IOException("清单已过期");
        if (!"PreludeWords1".equals(man.format)) throw new IOException("词包格式不受支持");
        if (man.minApp > appVersion(c)) return "新词包需要更新 App 后使用";
        if (man.size <= 0 || man.size > WordPack.MAX_BYTES) throw new IOException("词包大小超出范围");
        int lastSerial = sameChannel ? s.getInt("serial", 0) : 0;
        if (man.serial < lastSerial) throw new IOException("清单序号回退，已拒绝");
        // 撤回：合并进本机列表，正在用的被撤回就退回上一版或停用
        HashSet<String> rev = revoked(s);
        for (String r : man.revoked) rev.add(r);
        e.putString("revoked", join(rev)).putInt("serial", man.serial).putString("channel", man.channel);
        if (m.etag != null) e.putString("etag", m.etag);
        String cur = s.getString("sha", "");
        String revokedNote = "";
        if (!cur.isEmpty() && rev.contains(cur)) {
            revokedNote = "当前词包已被撤回。";
            String prev = s.getString("prev", "");
            if (!prev.isEmpty() && !rev.contains(prev)) { swapTo(c, e, prev, ""); cur = prev; }
            else { e.remove("sha").remove("prev"); install(c, WordPack.EMPTY); cur = ""; }
        }
        if (rev.contains(man.sha256)) return revokedNote + "最新词包已被撤回";
        if (man.sha256.equals(cur)) return revokedNote + "官方新词已是最新（版本 " + man.version + "）";
        if (man.sha256.equals(s.getString("skip", ""))) return revokedNote + "已回退此版本，暂不自动应用";
        if (man.version <= s.getInt("highest_" + channel(c), 0) && !man.sha256.equals(s.getString("pending", "")))
            throw new IOException("词包版本回退，已拒绝");
        File f = file(c, man.sha256);
        if (!f.exists() || f.length() != man.size) {
            Http p = get(base + man.sha256 + ".tsv", null, (int) man.size + 1);
            if (p.code == 429 || p.code == 503) throw new Busy(Math.max(60_000L, p.retryAfter));
            if (p.code == 404) { e.remove("etag"); throw new IOException("词包暂不可用"); }
            if (p.code != 200 || p.body == null) throw new IOException("服务器返回 " + p.code);
            if (p.body.length != man.size || !WordPack.sha256(p.body).equals(man.sha256)) throw new IOException("词包校验失败");
            WordPack w = WordPack.parse(p.body);
            if (w.version != man.version || w.terms.size() != man.count) throw new IOException("词包与清单不符");
            File tmp = new File(dir(c), man.sha256 + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(p.body); out.getFD().sync(); }
            if (!tmp.renameTo(f)) throw new IOException("无法保存词包");
        }
        WordPack w = load(c, man.sha256);
        e.putString("pending", man.sha256).putInt("pending_version", man.version)
                .putInt("pending_count", w.terms.size()).putString("pending_notes", man.notes);
        if (prefs(c).getBoolean(AUTO, true)) {
            applyNow(c, e, s, man.sha256, w);
            return revokedNote + "已更新到官方新词版本 " + man.version + "（" + w.terms.size() + " 词）";
        }
        return revokedNote + "发现新版本 " + man.version + "，可在设置中应用";
    }

    private static String applyPendingIfAuto(Context c, SharedPreferences s, SharedPreferences.Editor e, String fallback) throws IOException {
        String pending = s.getString("pending", "");
        if (pending.isEmpty() || pending.equals(s.getString("sha", "")) || !prefs(c).getBoolean(AUTO, true)) return fallback;
        applyNow(c, e, s, pending, load(c, pending));
        return "已应用官方新词版本 " + s.getInt("pending_version", 0);
    }

    private static void applyNow(Context c, SharedPreferences.Editor e, SharedPreferences s, String sha, WordPack w) {
        String cur = s.getString("sha", "");
        boolean v2 = w.terms.isEmpty() ? s.getBoolean("pending_v2", false) : w.terms.get(0).since > 0;
        String hk = (v2 ? "highest2_" : "highest_") + channel(c);
        e.putString("sha", sha).putString("prev", cur).remove("pending").remove("skip").remove("pending_v2")
                .putBoolean("v2", v2).putBoolean("prev_v2", s.getBoolean("v2", false))
                .putInt(hk, Math.max(s.getInt(hk, 0), w.version))
                .putInt("version", w.version).putInt("count", w.terms.size())
                .putString("notes", s.getString("pending_notes", "")).putLong("applied", System.currentTimeMillis());
        install(c, w);
        cleanup(c, sha, cur, "");
    }

    private static void swapTo(Context c, SharedPreferences.Editor e, String sha, String prev) throws IOException {
        WordPack w = load(c, sha);
        boolean v2 = !w.terms.isEmpty() && w.terms.get(0).since > 0;
        e.putString("sha", sha).putString("prev", prev).putInt("version", w.version).putInt("count", w.terms.size()).putBoolean("v2", v2);
        install(c, w);
    }

    /** 手动应用已下载的新版本 */
    static synchronized String applyPending(Context c) throws IOException {
        SharedPreferences s = state(c);
        String pending = s.getString("pending", "");
        if (pending.isEmpty()) return "没有待应用的版本";
        SharedPreferences.Editor e = s.edit();
        applyNow(c, e, s, pending, load(c, pending));
        if (!e.commit()) throw new IOException("无法保存状态");
        return "已应用版本 " + s.getInt("version", 0);
    }

    /** 回退到上一版；被回退的版本暂停自动应用（更高版本发布后恢复） */
    static synchronized String rollback(Context c) throws IOException {
        SharedPreferences s = state(c);
        String cur = s.getString("sha", ""), prev = s.getString("prev", "");
        SharedPreferences.Editor e = s.edit().putString("skip", cur).remove("pending");
        if (!prev.isEmpty() && !revoked(s).contains(prev)) swapTo(c, e, prev, "");
        else { e.remove("sha").remove("prev").putInt("version", 0).putInt("count", 0); install(c, WordPack.EMPTY); }
        if (!e.commit()) throw new IOException("无法保存状态");
        cleanup(c, s.getString("sha", ""), "", cur);
        return prev.isEmpty() ? "已停用官方新词（没有更早的版本）" : "已回退到版本 " + s.getInt("version", 0);
    }

    /** 关闭订阅：keep=true 保留已装词条，只停止联网；否则清掉本机副本 */
    static synchronized void disable(Context c, boolean keep) {
        prefs(c).edit().putBoolean(ON, false).apply();
        if (keep) return;
        SharedPreferences s = state(c);
        int stable = s.getInt("highest_stable", 0), beta = s.getInt("highest_beta", 0);
        int stable2 = s.getInt("highest2_stable", 0), beta2 = s.getInt("highest2_beta", 0);
        String revoked = s.getString("revoked", "");
        s.edit().clear().putInt("highest_stable", stable).putInt("highest_beta", beta)
                .putInt("highest2_stable", stable2).putInt("highest2_beta", beta2).putString("revoked", revoked).commit();
        cleanup(c, "", "", "");
        install(c, WordPack.EMPTY);
    }

    static synchronized void enable(Context c) {
        prefs(c).edit().putBoolean(ON, true).apply();
        loaded = false;
        attach(c);
        install(c, active);
    }

    private static void cleanup(Context c, String keep1, String keep2, String keep3) {
        File[] fs = dir(c).listFiles();
        if (fs == null) return;
        for (File f : fs) {
            String n = f.getName();
            if (n.equals(keep1 + ".tsv") || n.equals(keep2 + ".tsv") || n.equals(keep3 + ".tsv")) continue;
            f.delete();
        }
    }

    private static void install(Context c, WordPack w) {
        active = w;
        PredictionUpdates.reinstall(c);
    }

    private static String join(HashSet<String> set) {
        StringBuilder b = new StringBuilder();
        for (String x : set) { if (b.length() > 0) b.append(','); b.append(x); }
        return b.toString();
    }

    static String status(Context c) {
        SharedPreferences s = state(c);
        StringBuilder b = new StringBuilder();
        int v = s.getInt("version", 0);
        if (active.version > 0) b.append("版本 ").append(active.version).append(" · ").append(active.terms.size()).append(" 词");
        else b.append(v > 0 ? "版本 " + v : "尚未下载");
        String notes = s.getString("notes", "");
        if (!notes.isEmpty() && active.version > 0) b.append("\n").append(notes);
        if (!s.getString("pending", "").isEmpty() && !s.getString("pending", "").equals(s.getString("sha", "")))
            b.append("\n待应用：版本 ").append(s.getInt("pending_version", 0)).append("（").append(s.getInt("pending_count", 0)).append(" 词）");
        long ok = s.getLong("ok", 0);
        if (ok > 0) b.append("\n最近成功检查 ").append(PredictionSettings.date(ok));
        if (s.contains("issue")) b.append("\n").append(s.getString("issue", ""));
        return b.toString();
    }

    static boolean hasPending(Context c) {
        SharedPreferences s = state(c);
        String p = s.getString("pending", "");
        return !p.isEmpty() && !p.equals(s.getString("sha", ""));
    }

    static boolean canRollback(Context c) { return !state(c).getString("sha", "").isEmpty(); }

    // —— 清单：签名信封 + 平铺 JSON（无外部依赖，便于 JVM 测试） ——
    static final class Manifest {
        static final int MAX = 32 * 1024;
        String channel = "", format = "", notes = "", sha256 = "";
        int serial, minApp, version, count;
        long issued, expires, size;
        final java.util.ArrayList<String> revoked = new java.util.ArrayList<>();

        /** 验签信封，返回已验证的清单原文（App 更新也用这一套） */
        static java.util.Map<String, Object> payload(byte[] raw, String[][] keys) throws IOException {
            if (raw.length > MAX) throw new IOException("清单过大");
            java.util.Map<String, Object> env = Json.parse(new String(raw, StandardCharsets.UTF_8));
            if (env.size() != 3 || !(env.get("keyId") instanceof String) || !(env.get("payload") instanceof String)
                    || !(env.get("signature") instanceof String)) throw new IOException("清单信封格式不符");
            String keyId = (String) env.get("keyId");
            String pub = null;
            for (String[] k : keys) if (k[0].equals(keyId)) pub = k[1];
            if (pub == null) throw new IOException("未知签名密钥");
            byte[] payload, sig;
            try {
                payload = b64((String) env.get("payload"));
                sig = b64((String) env.get("signature"));
            } catch (IllegalArgumentException bad) { throw new IOException("清单编码错误"); }
            try {
                java.security.PublicKey key = java.security.KeyFactory.getInstance("EC")
                        .generatePublic(new java.security.spec.X509EncodedKeySpec(b64(pub)));
                java.security.Signature v = java.security.Signature.getInstance("SHA256withECDSA");
                v.initVerify(key);
                v.update(payload);
                if (!v.verify(sig)) throw new IOException("清单签名无效");
            } catch (java.security.GeneralSecurityException bad) { throw new IOException("清单签名无效"); }
            return Json.parse(new String(payload, StandardCharsets.UTF_8));
        }

        static Manifest verify(byte[] raw, String[][] keys) throws IOException {
            java.util.Map<String, Object> o = payload(raw, keys);
            Manifest m = new Manifest();
            m.channel = str(o, "channel"); m.format = str(o, "format"); m.sha256 = str(o, "sha256");
            Object n = o.get("notes"); m.notes = n instanceof String ? (String) n : "";
            if (m.notes.length() > 200) m.notes = m.notes.substring(0, 200);
            m.serial = (int) num(o, "serial"); m.minApp = (int) num(o, "minApp");
            m.version = (int) num(o, "version"); m.count = (int) num(o, "count");
            m.issued = num(o, "issued"); m.expires = num(o, "expires"); m.size = num(o, "size");
            if (!m.sha256.matches("[0-9a-f]{64}")) throw new IOException("清单摘要格式错误");
            Object r = o.get("revoked");
            if (r instanceof java.util.List) for (Object x : (java.util.List<?>) r)
                if (x instanceof String && ((String) x).matches("[0-9a-f]{64}")) m.revoked.add((String) x);
            return m;
        }

        private static byte[] b64(String v) {
            if (!v.matches("[A-Za-z0-9+/]*={0,2}") || v.length() % 4 != 0) throw new IllegalArgumentException();
            return android.util.Base64.decode(v, android.util.Base64.NO_WRAP);
        }

        static String str(java.util.Map<String, Object> o, String k) throws IOException {
            Object v = o.get(k);
            if (!(v instanceof String)) throw new IOException("清单缺少 " + k);
            return (String) v;
        }

        static long num(java.util.Map<String, Object> o, String k) throws IOException {
            Object v = o.get(k);
            if (!(v instanceof Long)) throw new IOException("清单缺少 " + k);
            return (Long) v;
        }
    }

    /** 只支持对象、字符串、整数、字符串数组、true/false/null —— 清单用不到更多 */
    static final class Json {
        private final String s;
        private int i;
        private Json(String s) { this.s = s; }

        static java.util.Map<String, Object> parse(String text) throws IOException {
            Json j = new Json(text);
            j.ws();
            Object v = j.value(0);
            j.ws();
            if (j.i != text.length() || !(v instanceof java.util.Map)) throw new IOException("JSON 格式错误");
            @SuppressWarnings("unchecked") java.util.Map<String, Object> m = (java.util.Map<String, Object>) v;
            return m;
        }

        private void ws() { while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) i++; }
        private IOException bad() { return new IOException("JSON 格式错误"); }

        private Object value(int depth) throws IOException {
            if (depth > 4 || i >= s.length()) throw bad();
            char c = s.charAt(i);
            if (c == '{') {
                java.util.LinkedHashMap<String, Object> m = new java.util.LinkedHashMap<>();
                i++; ws();
                if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
                while (true) {
                    ws();
                    if (i >= s.length() || s.charAt(i) != '"') throw bad();
                    String k = string();
                    ws();
                    if (i >= s.length() || s.charAt(i++) != ':') throw bad();
                    ws();
                    if (m.put(k, value(depth + 1)) != null) throw bad();   // 重复键视为篡改
                    ws();
                    if (i >= s.length()) throw bad();
                    char d = s.charAt(i++);
                    if (d == '}') return m;
                    if (d != ',') throw bad();
                }
            }
            if (c == '[') {
                java.util.ArrayList<Object> l = new java.util.ArrayList<>();
                i++; ws();
                if (i < s.length() && s.charAt(i) == ']') { i++; return l; }
                while (true) {
                    ws();
                    l.add(value(depth + 1));
                    if (l.size() > 1000) throw bad();
                    ws();
                    if (i >= s.length()) throw bad();
                    char d = s.charAt(i++);
                    if (d == ']') return l;
                    if (d != ',') throw bad();
                }
            }
            if (c == '"') return string();
            if (c == '-' || (c >= '0' && c <= '9')) {
                int st = i;
                if (c == '-') i++;
                while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
                if (i < s.length() && ".eE".indexOf(s.charAt(i)) >= 0) throw bad();
                try { return Long.parseLong(s.substring(st, i)); } catch (NumberFormatException e) { throw bad(); }
            }
            for (String lit : new String[]{"true", "false", "null"}) if (s.startsWith(lit, i)) {
                i += lit.length();
                return lit.equals("null") ? null : Boolean.valueOf(lit.equals("true"));
            }
            throw bad();
        }

        private String string() throws IOException {
            StringBuilder b = new StringBuilder();
            i++;
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c < 0x20) throw bad();
                if (c != '\\') { b.append(c); continue; }
                if (i >= s.length()) throw bad();
                char e = s.charAt(i++);
                switch (e) {
                    case '"': case '\\': case '/': b.append(e); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case 'n': b.append('\n'); break;
                    case 'r': b.append('\r'); break;
                    case 't': b.append('\t'); break;
                    case 'u':
                        if (i + 4 > s.length()) throw bad();
                        try { b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); } catch (NumberFormatException x) { throw bad(); }
                        i += 4; break;
                    default: throw bad();
                }
            }
            throw bad();
        }
    }
}
