package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * 重排模型更新（PreludeModel1）：与官方新词同一把密钥、同一种信封、同一个开关。
 * 时序：先词包后模型——模型的 wordsBaseline 高于本机已装的 v2 词包版本时，先补词包，补不上就挂起。
 * 生效状态（模型摘要、版本、wordsBaseline）一次提交；wordsBaseline 跟着当前模型走，回退模型时自动恢复。
 * APK 内置模型占 version 1、wordsBaseline 0。只下载，不上传。
 */
final class ModelUpdates {
    static final String HOST = Endpoints.BASE + "/prelude/model/v1/";
    static final int BUILTIN_VERSION = 1, BUILTIN_BASELINE = 0;
    static final String ARCH = "tinylm-onnx-1";
    static final long MAX_MODEL = 32L * 1024 * 1024, MAX_VOCAB = 256 * 1024;
    private static final long MINUTE = 60_000L;

    static SharedPreferences state(Context c) { return c.getSharedPreferences("official_model", Context.MODE_PRIVATE); }
    private static File dir(Context c) { File d = new File(c.getFilesDir(), "models"); d.mkdirs(); return d; }
    private static File onnx(Context c, String sha) { return new File(dir(c), sha + ".onnx"); }
    private static File vocab(Context c, String sha) { return new File(dir(c), sha + ".vocab"); }

    static final class Model {
        String sha = "", vocabSha = "", notes = "";
        int version, baseline, minApp, maxApp, serial;
        long size, vocabSize, expires;
    }

    /** 当前生效模型的版本（未下载过则为内置） */
    static int activeVersion(Context c) {
        SharedPreferences s = state(c);
        return s.getString("sha", "").isEmpty() ? BUILTIN_VERSION : s.getInt("version", BUILTIN_VERSION);
    }

    static int activeBaseline(Context c) {
        SharedPreferences s = state(c);
        return s.getString("sha", "").isEmpty() ? BUILTIN_BASELINE : s.getInt("baseline", BUILTIN_BASELINE);
    }

    private static int appVersion(Context c) { return AppUpdate.installedVersion(c); }

    /** 冷启动：返回下载的模型 {onnx, vocab}，不可用（未下载、损坏、撤回、App 不兼容、内置更新）时返回 null 用内置 */
    static synchronized byte[][] open(Context c) {
        SharedPreferences s = state(c);
        String sha = s.getString("sha", "");
        if (sha.isEmpty()) { WordPack.modelBaseline = BUILTIN_BASELINE; return null; }
        int maxApp = s.getInt("maxApp", 0), version = s.getInt("version", 0);
        boolean ok = revoked(s).isEmpty() || !revoked(s).contains(sha);
        ok = ok && version > BUILTIN_VERSION && s.getInt("minApp", 0) <= appVersion(c) && (maxApp == 0 || maxApp >= appVersion(c));
        if (ok) {
            try {
                byte[] m = read(onnx(c, sha), MAX_MODEL), v = read(vocab(c, s.getString("vocab", "")), MAX_VOCAB);
                if (WordPack.sha256(m).equals(sha) && WordPack.sha256(v).equals(s.getString("vocab", ""))) {
                    WordPack.modelBaseline = s.getInt("baseline", BUILTIN_BASELINE);
                    return new byte[][]{m, v};
                }
            } catch (IOException ignored) { }
        }
        // 不可用：退回内置，词包加权随之恢复
        s.edit().remove("sha").remove("vocab").remove("version").remove("baseline").remove("maxApp").remove("minApp")
                .putString("issue", "下载的模型不可用，已改用内置模型").apply();
        WordPack.modelBaseline = BUILTIN_BASELINE;
        return null;
    }

    private static byte[] read(File f, long limit) throws IOException {
        if (!f.isFile() || f.length() > limit) throw new IOException("模型文件缺失");
        byte[] b = new byte[(int) f.length()];
        try (InputStream in = new FileInputStream(f)) {
            int off = 0;
            for (int n; off < b.length && (n = in.read(b, off, b.length - off)) > 0; ) off += n;
            if (off != b.length) throw new IOException("读取中断");
        }
        return b;
    }

    private static HashSet<String> revoked(SharedPreferences s) {
        HashSet<String> out = new HashSet<>();
        for (String x : s.getString("revoked", "").split(",")) if (!x.isEmpty()) out.add(x);
        return out;
    }

    private static boolean metered(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm != null && cm.isActiveNetworkMetered();
        } catch (RuntimeException e) { return false; }
    }

    private static final class Busy extends IOException { final long wait; Busy(long w) { super("服务器繁忙"); wait = w; } }

    /** 检查并按需更新。force=手动。返回给用户看的结果；空串表示未到期或不检查 */
    static synchronized String check(Context c, boolean force) {
        if (!OfficialWords.enabled(c)) return "";
        SharedPreferences s = state(c);
        SharedPreferences settings = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (!force) {
            int days = settings.getInt(OfficialWords.DAYS, 7);
            if (days <= 0 || !ReviewHistory.due(s.getLong("tried", 0L), days, now)) return "";
            // 模型约 12 MB：自动更新只走不计费网络，除非允许移动数据
            if (!settings.getBoolean(OfficialWords.METERED, false) && metered(c)) return "";
        }
        if (now < s.getLong("next_at", 0L)) return "服务器繁忙，请稍后再试";
        SharedPreferences.Editor e = s.edit().putLong("tried", now);
        String result;
        try {
            result = fetch(c, s, e);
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
            result = "模型检查失败：" + failed.getMessage() + "，已保留当前模型";
            e.putString("issue", result);
        }
        e.commit();
        return result;
    }

    static Model parse(Map<String, Object> o, String ch, long now) throws IOException {
        if (!"PreludeModel1".equals(OfficialWords.Manifest.str(o, "format"))) throw new IOException("模型清单格式不符");
        if (!ch.equals(OfficialWords.Manifest.str(o, "channel"))) throw new IOException("清单频道不符");
        if (!"rerank".equals(OfficialWords.Manifest.str(o, "kind")) || !ARCH.equals(OfficialWords.Manifest.str(o, "arch")))
            throw new IOException("模型类型不受支持");
        Model m = new Model();
        m.serial = (int) OfficialWords.Manifest.num(o, "serial");
        m.version = (int) OfficialWords.Manifest.num(o, "version");
        m.minApp = (int) OfficialWords.Manifest.num(o, "minApp");
        m.maxApp = (int) OfficialWords.Manifest.num(o, "maxApp");
        m.expires = OfficialWords.Manifest.num(o, "expires");
        if (m.expires * 1000 < now) throw new IOException("清单已过期");
        Object wb = o.get("wordsBaseline");
        if (!(wb instanceof Map)) throw new IOException("清单缺少 wordsBaseline");
        @SuppressWarnings("unchecked") Map<String, Object> wbm = (Map<String, Object>) wb;
        m.baseline = (int) OfficialWords.Manifest.num(wbm, "version");
        Object fl = o.get("files");
        if (!(fl instanceof List) || ((List<?>) fl).size() != 2) throw new IOException("模型文件清单不符");
        for (Object x : (List<?>) fl) {
            if (!(x instanceof Map)) throw new IOException("模型文件清单不符");
            @SuppressWarnings("unchecked") Map<String, Object> f = (Map<String, Object>) x;
            String name = OfficialWords.Manifest.str(f, "name"), sha = OfficialWords.Manifest.str(f, "sha256");
            long size = OfficialWords.Manifest.num(f, "size");
            if (!sha.matches("[0-9a-f]{64}")) throw new IOException("清单摘要格式错误");
            if (name.equals("model.onnx") && m.sha.isEmpty() && size > 0 && size <= MAX_MODEL) { m.sha = sha; m.size = size; }
            else if (name.equals("vocab.txt") && m.vocabSha.isEmpty() && size > 0 && size <= MAX_VOCAB) { m.vocabSha = sha; m.vocabSize = size; }
            else throw new IOException("模型文件清单不符");
        }
        Object n = o.get("notes");
        m.notes = n instanceof String ? (String) n : "";
        if (m.notes.length() > 200) m.notes = m.notes.substring(0, 200);
        return m;
    }

    private static String fetch(Context c, SharedPreferences s, SharedPreferences.Editor e) throws IOException {
        String ch = OfficialWords.channel(c);
        boolean same = ch.equals(s.getString("channel", ""));
        long now = System.currentTimeMillis();
        OfficialWords.Http h = OfficialWords.get(HOST + ch + "/manifest.json", same ? s.getString("etag", "") : "", OfficialWords.Manifest.MAX);
        if (h.code == 304 && !s.getString("wait", "").isEmpty() && s.getInt("wait_baseline", 0) <= OfficialWords.installedV2(c))
            h = OfficialWords.get(HOST + ch + "/manifest.json", "", OfficialWords.Manifest.MAX);   // 词包已补上，重新取清单
        if (h.code == 429 || h.code == 503) throw new Busy(Math.max(60_000L, h.retryAfter));
        if (h.code == 404) return "暂无可更新的模型";
        if (h.code == 304) return applyPending(c, s, e, "模型已是最新");
        if (h.code != 200 || h.body == null) throw new IOException("服务器返回 " + h.code);
        Map<String, Object> o = OfficialWords.Manifest.payload(h.body, OfficialWords.KEYS);
        Model m = parse(o, ch, now);
        if (m.serial < (same ? s.getInt("serial", 0) : 0)) throw new IOException("清单序号回退，已拒绝");
        HashSet<String> rev = revoked(s);
        Object ro = o.get("revoked");
        if (ro instanceof List) for (Object x : (List<?>) ro)
            if (x instanceof String && ((String) x).matches("[0-9a-f]{64}")) rev.add((String) x);
        e.putString("revoked", join(rev)).putInt("serial", m.serial).putString("channel", ch);
        if (h.etag != null) e.putString("etag", h.etag);
        String note = "";
        String cur = s.getString("sha", "");
        if (!cur.isEmpty() && rev.contains(cur)) { note = "当前模型已被撤回，"; note += rollbackInto(c, s, e, rev); cur = ""; }
        if (rev.contains(m.sha)) return note + "最新模型已被撤回";
        if (m.sha.equals(cur)) return note + "模型已是最新（版本 " + m.version + "）";
        if (m.minApp > appVersion(c)) return note + "新模型需要更新 App 后使用";
        if (m.maxApp != 0 && m.maxApp < appVersion(c)) return note + "服务器上的模型不适用于当前 App 版本";
        int active = cur.isEmpty() ? BUILTIN_VERSION : s.getInt("version", BUILTIN_VERSION);
        if (m.version <= active) return note + "模型已是最新（版本 " + active + "）";
        if (m.version <= s.getInt("highest_" + ch, 0) && m.sha.equals(s.getString("skip", ""))) return note + "已回退此版本，暂不自动应用";
        // 先词包后模型
        if (m.baseline > OfficialWords.installedV2(c)) {
            OfficialWords.check(c, true);
            if (m.baseline > OfficialWords.installedV2(c)) {
                e.putString("wait", m.sha).putInt("wait_baseline", m.baseline);
                return note + "新模型（版本 " + m.version + "）等待词包更新到版本 " + m.baseline + " 后安装";
            }
        }
        download(c, HOST + ch + "/files/" + m.sha, onnx(c, m.sha), m.sha, m.size);
        download(c, HOST + ch + "/files/" + m.vocabSha, vocab(c, m.vocabSha), m.vocabSha, m.vocabSize);
        Neural n = smoke(c, m.sha, m.vocabSha);
        e.putString("pending", m.sha).putString("pending_vocab", m.vocabSha).putInt("pending_version", m.version)
                .putInt("pending_baseline", m.baseline).putInt("pending_min", m.minApp).putInt("pending_max", m.maxApp)
                .putString("pending_notes", m.notes).remove("wait").remove("wait_baseline");
        if (c.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(OfficialWords.AUTO, true)) {
            activate(c, s, e, m.sha, m.vocabSha, m.version, m.baseline, m.minApp, m.maxApp, m.notes, n);
            return note + "已更新重排模型到版本 " + m.version;
        }
        return note + "发现新模型（版本 " + m.version + "），可在设置中应用";
    }

    /** 加载并试算一次：能出有限分数才算可用 */
    private static Neural smoke(Context c, String sha, String vocabSha) throws IOException {
        try {
            Neural n = new Neural(read(onnx(c, sha), MAX_MODEL), new String(read(vocab(c, vocabSha), MAX_VOCAB), "UTF-8"));
            float[] sc = n.scoreBatch("今天", new String[]{"天气很好", "天器很好"});
            if (sc == null || sc.length != 2 || Float.isNaN(sc[0]) || Float.isInfinite(sc[0]) || Float.isNaN(sc[1]))
                throw new IOException("模型试算失败");
            return n;
        } catch (IOException bad) {
            throw bad;
        } catch (Throwable bad) {
            throw new IOException("模型无法加载");
        }
    }

    private static String applyPending(Context c, SharedPreferences s, SharedPreferences.Editor e, String fallback) throws IOException {
        String p = s.getString("pending", "");
        if (p.isEmpty() || p.equals(s.getString("sha", ""))) {
            // 之前在等词包：词包补上后自动继续
            if (!s.getString("wait", "").isEmpty() && s.getInt("wait_baseline", 0) <= OfficialWords.installedV2(c)) {
                e.remove("etag");
                return "词包已就绪，下次检查时安装新模型";
            }
            return fallback;
        }
        if (!c.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(OfficialWords.AUTO, true)) return fallback;
        String v = s.getString("pending_vocab", "");
        activate(c, s, e, p, v, s.getInt("pending_version", 0), s.getInt("pending_baseline", 0),
                s.getInt("pending_min", 0), s.getInt("pending_max", 0), s.getString("pending_notes", ""), smoke(c, p, v));
        return "已应用重排模型版本 " + s.getInt("pending_version", 0);
    }

    /** 手动应用已下载的新模型 */
    static synchronized String applyPendingNow(Context c) throws IOException {
        SharedPreferences s = state(c);
        String p = s.getString("pending", "");
        if (p.isEmpty() || p.equals(s.getString("sha", ""))) return "没有待应用的模型";
        if (s.getInt("pending_baseline", 0) > OfficialWords.installedV2(c)) return "需要先更新官方新词";
        SharedPreferences.Editor e = s.edit();
        String v = s.getString("pending_vocab", "");
        activate(c, s, e, p, v, s.getInt("pending_version", 0), s.getInt("pending_baseline", 0),
                s.getInt("pending_min", 0), s.getInt("pending_max", 0), s.getString("pending_notes", ""), smoke(c, p, v));
        if (!e.commit()) throw new IOException("无法保存状态");
        return "已应用重排模型版本 " + s.getInt("version", 0);
    }

    private static void activate(Context c, SharedPreferences s, SharedPreferences.Editor e, String sha, String vocabSha,
                                 int version, int baseline, int minApp, int maxApp, String notes, Neural n) {
        String ch = OfficialWords.channel(c);
        e.putString("prev", s.getString("sha", "")).putString("prev_vocab", s.getString("vocab", ""))
                .putInt("prev_version", s.getInt("version", 0)).putInt("prev_baseline", s.getInt("baseline", 0))
                .putInt("prev_min", s.getInt("minApp", 0)).putInt("prev_max", s.getInt("maxApp", 0))
                .putString("sha", sha).putString("vocab", vocabSha).putInt("version", version).putInt("baseline", baseline)
                .putInt("minApp", minApp).putInt("maxApp", maxApp).putString("notes", notes)
                .putInt("highest_" + ch, Math.max(s.getInt("highest_" + ch, 0), version))
                .remove("pending").remove("pending_vocab").remove("skip").putLong("applied", System.currentTimeMillis());
        install(c, n, baseline);
        cleanup(c, sha, vocabSha, s.getString("sha", ""), s.getString("vocab", ""));
    }

    /** 引擎换模型 + 词包按新的 wordsBaseline 重新加权 */
    private static void install(Context c, Neural n, int baseline) {
        WordPack.modelBaseline = baseline;
        Engine engine = ShurufaIME.engine();
        if (engine != null) {
            if (n == null) n = builtin(c);
            if (n != null) engine.setNeural(n);
        }
        PredictionUpdates.reinstall(c);
    }

    private static Neural builtin(Context c) {
        try (InputStream m = c.getAssets().open("model.onnx"); InputStream v = c.getAssets().open("vocab.txt")) {
            return new Neural(ShurufaIME.readAll(m), new String(ShurufaIME.readAll(v), "UTF-8"));
        } catch (Throwable e) { return null; }
    }

    /** 回退：上一版（未撤回）或内置；被回退的版本暂停自动应用 */
    static synchronized String rollback(Context c) throws IOException {
        SharedPreferences s = state(c);
        SharedPreferences.Editor e = s.edit().putString("skip", s.getString("sha", "")).remove("pending");
        String r = rollbackInto(c, s, e, revoked(s));
        if (!e.commit()) throw new IOException("无法保存状态");
        return r;
    }

    private static String rollbackInto(Context c, SharedPreferences s, SharedPreferences.Editor e, HashSet<String> rev) {
        String prev = s.getString("prev", ""), pv = s.getString("prev_vocab", "");
        int app = appVersion(c), pmax = s.getInt("prev_max", 0);
        if (!prev.isEmpty() && !rev.contains(prev) && s.getInt("prev_version", 0) > BUILTIN_VERSION
                && s.getInt("prev_min", 0) <= app && (pmax == 0 || pmax >= app)) {
            try {
                Neural n = smoke(c, prev, pv);
                e.putString("sha", prev).putString("vocab", pv).putInt("version", s.getInt("prev_version", 0))
                        .putInt("baseline", s.getInt("prev_baseline", 0)).putInt("minApp", s.getInt("prev_min", 0))
                        .putInt("maxApp", pmax).remove("prev").remove("prev_vocab");
                install(c, n, s.getInt("prev_baseline", 0));
                return "已回退到模型版本 " + s.getInt("prev_version", 0);
            } catch (IOException ignored) { }
        }
        e.remove("sha").remove("vocab").remove("version").remove("baseline").remove("minApp").remove("maxApp")
                .remove("prev").remove("prev_vocab");
        install(c, null, BUILTIN_BASELINE);
        return "已改用内置模型（版本 " + BUILTIN_VERSION + "）";
    }

    static boolean canRollback(Context c) { return !state(c).getString("sha", "").isEmpty(); }

    static boolean hasPending(Context c) {
        SharedPreferences s = state(c);
        String p = s.getString("pending", "");
        return !p.isEmpty() && !p.equals(s.getString("sha", ""));
    }

    static String status(Context c) {
        SharedPreferences s = state(c);
        StringBuilder b = new StringBuilder();
        if (s.getString("sha", "").isEmpty()) b.append("内置模型 · 版本 ").append(BUILTIN_VERSION);
        else b.append("版本 ").append(s.getInt("version", 0)).append(" · 含官方新词至版本 ").append(s.getInt("baseline", 0));
        if (hasPending(c)) b.append("\n待应用：版本 ").append(s.getInt("pending_version", 0));
        if (!s.getString("wait", "").isEmpty()) b.append("\n新模型等待词包版本 ").append(s.getInt("wait_baseline", 0));
        if (s.contains("issue")) b.append("\n").append(s.getString("issue", ""));
        return b.toString();
    }

    private static void download(Context c, String url, File target, String sha, long size) throws IOException {
        if (target.isFile() && target.length() == size && sha.equals(fileSha(target))) return;
        File part = new File(target.getPath() + ".part");
        long have = part.length() < size ? part.length() : 0;
        if (part.length() >= size) part.delete();
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        try {
            h.setConnectTimeout(15000);
            h.setReadTimeout(30000);
            h.setInstanceFollowRedirects(false);
            h.setUseCaches(false);
            if (have > 0) h.setRequestProperty("Range", "bytes=" + have + "-");
            int code = h.getResponseCode();
            if (code == 429 || code == 503) throw new Busy(60_000L);
            if (code == 200) have = 0;
            else if (code != 206) throw new IOException(code == 404 ? "模型文件暂不可用，稍后重新检查" : "服务器返回 " + code);
            try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(part, have > 0)) {
                byte[] buf = new byte[65536];
                long done = have;
                for (int n; (n = in.read(buf)) != -1; ) {
                    done += n;
                    if (done > size) throw new IOException("模型大小不符");
                    out.write(buf, 0, n);
                }
            }
        } finally { h.disconnect(); }
        if (part.length() != size || !sha.equals(fileSha(part))) { part.delete(); throw new IOException("模型校验失败"); }
        if (!part.renameTo(target)) throw new IOException("无法保存模型");
    }

    static String fileSha(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) != -1; ) md.update(buf, 0, n);
            StringBuilder s = new StringBuilder();
            for (byte b : md.digest()) s.append(Integer.toHexString((b & 255) | 256).substring(1));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    private static void cleanup(Context c, String... keep) {
        HashSet<String> k = new HashSet<>();
        for (String x : keep) if (!x.isEmpty()) { k.add(x + ".onnx"); k.add(x + ".vocab"); }
        File[] fs = dir(c).listFiles();
        if (fs == null) return;
        for (File f : fs) if (!k.contains(f.getName()) && !f.getName().endsWith(".part")) f.delete();
    }

    /** 关闭官方更新且不保留：删除下载的模型，改用内置 */
    static synchronized void reset(Context c) {
        SharedPreferences s = state(c);
        String revoked = s.getString("revoked", "");
        int hs = s.getInt("highest_stable", 0), hb = s.getInt("highest_beta", 0);
        s.edit().clear().putString("revoked", revoked).putInt("highest_stable", hs).putInt("highest_beta", hb).commit();
        cleanup(c);
        install(c, null, BUILTIN_BASELINE);
    }

    private static String join(HashSet<String> set) {
        StringBuilder b = new StringBuilder();
        for (String x : set) { if (b.length() > 0) b.append(','); b.append(x); }
        return b.toString();
    }
}
