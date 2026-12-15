package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import java.nio.charset.StandardCharsets;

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

/** 签名重排模型更新。下载许可独立于官方词包，生效版本必须满足本机的词包基线。 */
final class ModelUpdates {
    static final String HOST = Endpoints.BASE + "/prelude/model/v1/";
    static final int BUILTIN_VERSION = 2, BUILTIN_BASELINE = 0;
    static final String ARCH = "tinylm-onnx-1";
    static final long MAX_MODEL = 32L * 1024 * 1024, MAX_VOCAB = 256 * 1024;
    static final String ON = "rerank_updates", AUTO = "rerank_auto", DAYS = "rerank_days",
            CHANNEL = "rerank_beta", METERED = "rerank_metered";

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("settings", Context.MODE_PRIVATE); }
    static boolean enabled(Context c) { return !Endpoints.BASE.isEmpty() && prefs(c).getBoolean(ON, false)
            && InputChoices.uses(prefs(c),"zh",InputChoices.CANDIDATES); }
    static String channel(Context c) { return prefs(c).getBoolean(CHANNEL, false) ? "beta" : "stable"; }

    static void enable(Context c) {
        prefs(c).edit().putBoolean(ON, true).apply();
        state(c).edit().remove("tried").apply();
    }

    static void disable(Context c, boolean keep) {
        prefs(c).edit().putBoolean(ON, false).apply();
        if (!keep) reset(c);
    }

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
        return canRollback(c) ? s.getInt("version", BUILTIN_VERSION) : BUILTIN_VERSION;
    }

    static int activeBaseline(Context c) {
        SharedPreferences s = state(c);
        return canRollback(c) ? s.getInt("baseline", BUILTIN_BASELINE) : BUILTIN_BASELINE;
    }

    private static Model stored(SharedPreferences s, boolean previous) {
        String prefix = previous ? "prev_" : "";
        Model m = new Model();
        m.sha = s.getString(previous ? "prev" : "sha", "");
        m.vocabSha = s.getString(prefix + "vocab", "");
        m.version = s.getInt(prefix + "version", 0);
        m.baseline = s.getInt(prefix + "baseline", 0);
        m.minApp = s.getInt(previous ? "prev_min" : "minApp", 0);
        m.maxApp = s.getInt(previous ? "prev_max" : "maxApp", 0);
        m.notes = s.getString(prefix + "notes", "");
        return m;
    }

    private static SharedPreferences.Editor store(SharedPreferences.Editor e, Model m, boolean previous) {
        String prefix = previous ? "prev_" : "";
        return e.putString(previous ? "prev" : "sha", m.sha).putString(prefix + "vocab", m.vocabSha)
                .putInt(prefix + "version", m.version).putInt(prefix + "baseline", m.baseline)
                .putInt(previous ? "prev_min" : "minApp", m.minApp).putInt(previous ? "prev_max" : "maxApp", m.maxApp)
                .putString(prefix + "notes", m.notes);
    }

    private static boolean revoked(Model m, HashSet<String> rev) {
        return rev.contains(m.sha) || rev.contains(m.vocabSha);
    }

    private static boolean compatible(Context c, Model m) {
        int app = AppUpdate.installedVersion(c);
        return m.version > BUILTIN_VERSION && !m.sha.isEmpty() && !m.vocabSha.isEmpty()
                && m.minApp <= app && (m.maxApp == 0 || m.maxApp >= app)
                && m.baseline <= OfficialWords.installedV2(c) && !revoked(m, UpdateChecks.revoked(state(c)));
    }

    /** APK 更新后清理不再比内置版本新的快照，保留防回退记录、撤回清单和更新授权。 */
    private static void retireBundled(Context c, SharedPreferences s) {
        boolean old = !s.getString("sha","").isEmpty() && s.getInt("version",0)<=BUILTIN_VERSION;
        boolean prev = !s.getString("prev","").isEmpty() && s.getInt("prev_version",0)<=BUILTIN_VERSION;
        boolean pending = !s.getString("pending","").isEmpty() && s.getInt("pending_version",0)<=BUILTIN_VERSION;
        if (!old && !prev && !pending) return;
        SharedPreferences.Editor e = s.edit().remove("etag").remove("tried");
        if (old) store(e,new Model(),false).remove("wait").remove("wait_baseline").remove("issue");
        if (old || prev) store(e,new Model(),true);
        if (pending) UpdateChecks.clearPending(e);
        e.apply();
        cleanupUnused(c);
    }

    /** 冷启动和回退都校验实际文件、声明的依赖和试算结果。仅限本地读取，不等待网络检查。 */
    static synchronized Neural open(Context c) {
        SharedPreferences s = state(c);
        retireBundled(c,s);
        Model m = stored(s, false);
        WordPack.modelBaseline = BUILTIN_BASELINE;
        if (m.sha.isEmpty()) return null;
        if (compatible(c, m)) {
            try {
                Neural n = smoke(c, m);
                WordPack.modelBaseline = m.baseline;
                return n;
            } catch (IOException ignored) { }
        }
        Model prev = stored(s, true);
        Neural n = previous(c, prev);
        s.edit().remove("tried").remove("etag").apply();
        restore(s, n == null ? new Model() : prev, "已下载的模型不可用，已恢复兼容版本", false);
        if (n != null) WordPack.modelBaseline = prev.baseline;
        return n;
    }

    private static Neural previous(Context c, Model prev) {
        if (compatible(c, prev)) {
            try { return smoke(c, prev); } catch (IOException ignored) { }
        }
        return null;
    }

    static synchronized boolean wordsChanged(Context c, boolean urgent) {
        SharedPreferences s = state(c);
        int words = OfficialWords.installedV2(c);
        if (!s.getString("wait", "").isEmpty() && s.getInt("wait_baseline", 0) <= words)
            s.edit().remove("tried").apply();
        if (activeBaseline(c) <= words) return false;
        revert(c, false, urgent, "词包版本不足，已恢复兼容模型");
        return true;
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

    static String check(Context c, boolean force) {
        if (!enabled(c)) return "模型更新未开启";
        SharedPreferences s = state(c);
        String ch = channel(c);
        return UpdateChecks.check(c, s, force, prefs(c).getInt(DAYS, 7), prefs(c).getBoolean(METERED, false),
                "模型", new UpdateChecks.Fetch() { public String run() throws IOException { return fetch(c, s, ch); } });
    }

    static Model parse(Map<String, Object> o, String ch, long now) throws IOException {
        if (!"PreludeModel1".equals(OfficialWords.Manifest.str(o, "format"))) throw new IOException("模型清单格式不符");
        if (!ch.equals(OfficialWords.Manifest.str(o, "channel"))) throw new IOException("清单频道不符");
        if (!"rerank".equals(OfficialWords.Manifest.str(o, "kind")) || !ARCH.equals(OfficialWords.Manifest.str(o, "arch")))
            throw new IOException("模型类型不受支持");
        Model m = new Model();
        m.serial = OfficialWords.Manifest.integer(o, "serial");
        m.version = OfficialWords.Manifest.integer(o, "version");
        m.minApp = OfficialWords.Manifest.integer(o, "minApp");
        m.maxApp = OfficialWords.Manifest.integer(o, "maxApp");
        m.expires = OfficialWords.Manifest.num(o, "expires");
        if (m.version <= 0 || m.serial <= 0 || (m.maxApp > 0 && m.maxApp < m.minApp)) throw new IOException("模型版本范围无效");
        if (m.expires <= now / 1000L) throw new IOException("清单已过期");
        Object wb = o.get("wordsBaseline");
        if (!(wb instanceof Map)) throw new IOException("清单缺少 wordsBaseline");
        @SuppressWarnings("unchecked") Map<String, Object> wbm = (Map<String, Object>) wb;
        m.baseline = OfficialWords.Manifest.integer(wbm, "version");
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

    private static String fetch(Context c, SharedPreferences s, String ch) throws IOException {
        String base = HOST + ch + "/";
        byte[] raw = UpdateChecks.manifest(s, base, "");
        if (raw == null) return "此频道暂无可更新的模型";
        requireSource(c, ch);
        Map<String, Object> o = OfficialWords.Manifest.payload(raw, OfficialWords.KEYS);
        Model m = parse(o, ch, System.currentTimeMillis());
        HashSet<String> rev = UpdateChecks.accept(s, ch, "", m.serial, o);
        String note = "";
        Model current = stored(s, false);
        if (revoked(current, rev)) {
            note = "原模型已撤回。" + revert(c, false, true, "原模型已撤回") + "。";
            current = stored(s, false);
        }
        SharedPreferences.Editor e = s.edit().remove("wait").remove("wait_baseline");
        if (!m.sha.equals(s.getString("pending", "")) || !m.vocabSha.equals(s.getString("pending_vocab", ""))
                || !hasPending(c)) UpdateChecks.clearPending(e);
        e.apply();
        if (revoked(m, rev)) return note + "最新模型已撤回";
        int app = AppUpdate.installedVersion(c);
        if (m.minApp > app) return note + "新模型需要更新 App 后使用";
        if (m.maxApp != 0 && m.maxApp < app) return note + "服务器上的模型不适用于当前 App 版本";
        if (m.version <= BUILTIN_VERSION || m.version < activeVersion(c))
            return note + "模型已是最新（版本 " + activeVersion(c) + "）";
        if (m.sha.equals(s.getString("skip", "")) && m.version <= s.getInt("highest_" + ch, 0))
            return note + "已回退此版本，暂不自动应用";
        checkVersion(s, m, ch);
        if (m.version == current.version && m.sha.equals(current.sha) && m.vocabSha.equals(current.vocabSha)
                && m.baseline == current.baseline && filesIntact(c, m))
            return note + "模型已是最新（版本 " + m.version + "）";
        // 模型检查不得代替用户开启词库、越过词库的手动周期或计费网络限制。
        if (m.baseline > OfficialWords.installedV2(c)) {
            if (OfficialWords.enabled(c)) OfficialWords.check(c, false);
            if (m.baseline > OfficialWords.installedV2(c)) {
                s.edit().putString("wait", m.sha).putInt("wait_baseline", m.baseline).apply();
                return note + "模型版本 " + m.version + " 需要先更新官方新词到版本 " + m.baseline;
            }
        }
        requireSource(c, ch);
        download(c, base + "files/" + m.sha, onnx(c, m.sha), m.sha, m.size);
        requireSource(c, ch);
        download(c, base + "files/" + m.vocabSha, vocab(c, m.vocabSha), m.vocabSha, m.vocabSize);
        requireSource(c, ch);
        boolean auto = prefs(c).getBoolean(AUTO, true);
        if (!auto) smoke(c, m).close();
        UpdateChecks.save(s.edit().putString("pending", m.sha).putString("pending_vocab", m.vocabSha)
                .putInt("pending_version", m.version).putInt("pending_baseline", m.baseline)
                .putString("pending_channel", ch).putString("pending_manifest", new String(raw, StandardCharsets.UTF_8))
                .putString("pending_notes", m.notes));
        if (auto) return note + applyPendingNow(c);
        cleanupUnused(c);
        return note + "发现新模型（版本 " + m.version + "），可在设置中应用";
    }

    private static void requireSource(Context c, String ch) throws IOException {
        if (!enabled(c) || !ch.equals(channel(c))) throw new IOException("更新设置已改变，请重新检查");
    }

    private static void checkVersion(SharedPreferences s, Model m, String ch) throws IOException {
        String key = "highest_" + ch;
        int highest = s.getInt(key, 0);
        String previous = s.getString(key + "_sha", "");
        if (m.version < highest || (m.version == highest && !previous.isEmpty()
                && !previous.equals(m.sha + m.vocabSha))) throw new IOException("模型版本回退或同版内容不同");
    }

    private static boolean filesIntact(Context c, Model m) {
        try {
            File a = onnx(c, m.sha), b = vocab(c, m.vocabSha);
            return a.length() == m.size && b.length() == m.vocabSize && m.sha.equals(fileSha(a)) && m.vocabSha.equals(fileSha(b));
        } catch (IOException bad) { return false; }
    }

    private static Neural smoke(Context c, Model m) throws IOException {
        if (!m.sha.matches("[0-9a-f]{64}") || !m.vocabSha.matches("[0-9a-f]{64}"))
            throw new IOException("模型摘要无效");
        byte[] model = read(onnx(c, m.sha), MAX_MODEL), vocab = read(vocab(c, m.vocabSha), MAX_VOCAB);
        if ((m.size != 0 && model.length != m.size) || (m.vocabSize != 0 && vocab.length != m.vocabSize)
                || !WordPack.sha256(model).equals(m.sha) || !WordPack.sha256(vocab).equals(m.vocabSha))
            throw new IOException("模型文件已损坏");
        Neural n = null;
        try {
            n = new Neural(model, StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(vocab)).toString());
            float[] sc = n.scoreBatch("今天", new String[]{"天气很好", "天器很好"});
            if (sc == null || sc.length != 2 || Float.isNaN(sc[0]) || Float.isInfinite(sc[0])
                    || Float.isNaN(sc[1]) || Float.isInfinite(sc[1]))
                throw new IOException("模型试算失败");
            float[] next = n.nextLogProbs("今天");
            if (next == null || n.topNext(next, 1).isEmpty()) throw new IOException("下一字试算失败");
            return n;
        } catch (Throwable bad) {
            if (n != null) n.close();
            throw new IOException("模型无法加载或试算失败");
        }
    }

    /** 手动确认、自动应用和 304 共用。即使文件已经下载，应用前仍要验签、校验两个文件并复核依赖。 */
    static synchronized String applyPendingNow(Context c) throws IOException {
        SharedPreferences s = state(c);
        if (!hasPending(c)) return "没有可应用的模型，请重新检查";
        String ch = channel(c);
        Model m;
        Neural n;
        try {
            byte[] raw = s.getString("pending_manifest", "").getBytes(StandardCharsets.UTF_8);
            m = parse(OfficialWords.Manifest.payload(raw, OfficialWords.KEYS), ch, System.currentTimeMillis());
            if (m.serial != UpdateChecks.lastSerial(s, ch, "") || !m.sha.equals(s.getString("pending", ""))
                    || !m.vocabSha.equals(s.getString("pending_vocab", "")) || m.version < activeVersion(c))
                throw new IOException("待应用模型已失效");
            checkVersion(s, m, ch);
            if (m.baseline > OfficialWords.installedV2(c)) return "需要先更新官方新词到版本 " + m.baseline;
            if (!compatible(c, m)) throw new IOException("模型已撤回或不兼容");
            n = smoke(c, m);
        } catch (IOException bad) {
            UpdateChecks.clearPending(s.edit()).remove("etag").remove("tried").apply();
            throw bad;
        }
        Model old = stored(s, false);
        String key = "highest_" + ch;
        SharedPreferences.Editor e = store(UpdateChecks.clearPending(s.edit()), m, false);
        if (!old.sha.equals(m.sha) || !old.vocabSha.equals(m.vocabSha)) store(e, old, true);
        if (!ch.equals(channel(c)) || !e.putInt(key, m.version).putString(key + "_sha", m.sha + m.vocabSha)
                .remove("skip").remove("wait").remove("wait_baseline").remove("issue")
                .putLong("applied", System.currentTimeMillis()).commit()) {
            n.close();
            throw new IOException("频道已改变或无法保存模型状态");
        }
        install(c, n, m.baseline, false);
        cleanupUnused(c);
        return "已应用重排模型版本 " + m.version;
    }

    private static void install(Context c, Neural n, int baseline, boolean urgent) {
        if (ShurufaIME.engine() == null) {
            if (n != null) n.close(); // 冷启动将从已确认的本地状态加载
            return;
        }
        if (n == null) n = builtin(c);
        ShurufaIME.installUpdate(PredictionUpdates.merged(), n, baseline, urgent);
    }

    private static Neural builtin(Context c) {
        try (InputStream m = c.getAssets().open("model.onnx"); InputStream v = c.getAssets().open("vocab.txt")) {
            return new Neural(ShurufaIME.readAll(m), new String(ShurufaIME.readAll(v), StandardCharsets.UTF_8));
        } catch (Throwable e) { return null; }
    }

    static String rollback(Context c) {
        return revert(c, true, false, "");
    }

    private static void restore(SharedPreferences s, Model target, String issue, boolean manual) {
        SharedPreferences.Editor e = store(store(s.edit(), target, false), new Model(), true);
        if (manual) UpdateChecks.clearPending(e).putString("skip", s.getString("sha", ""))
                .remove("wait").remove("wait_baseline");
        if (issue.isEmpty()) e.remove("issue"); else e.putString("issue", issue);
        e.apply();
    }

    private static synchronized String revert(Context c, boolean manual, boolean urgent, String issue) {
        SharedPreferences s = state(c);
        Model prev = stored(s, true);
        Neural n = previous(c, prev);
        if (n == null) prev = new Model();
        restore(s, prev, issue, manual);
        install(c, n, prev.baseline, urgent);
        cleanupUnused(c);
        return n == null ? "已改用内置模型（版本 " + BUILTIN_VERSION + "）" : "已回退到模型版本 " + prev.version;
    }

    static boolean canRollback(Context c) {
        SharedPreferences s = state(c);
        return s.getInt("version",0)>BUILTIN_VERSION && !s.getString("sha","").isEmpty();
    }

    static boolean hasPending(Context c) {
        SharedPreferences s = state(c);
        HashSet<String> rev = UpdateChecks.revoked(s);
        String sha = s.getString("pending", "");
        return s.getInt("pending_version",0)>BUILTIN_VERSION && !sha.isEmpty() && !rev.contains(sha) && !rev.contains(s.getString("pending_vocab", ""))
                && channel(c).equals(s.getString("pending_channel", "")) && s.contains("pending_manifest");
    }

    static String status(Context c) {
        SharedPreferences s = state(c);
        StringBuilder b = new StringBuilder();
        if (!canRollback(c)) b.append("内置模型 · 版本 ").append(BUILTIN_VERSION);
        else {
            b.append("已下载 · 版本 ").append(activeVersion(c)).append(" · 词包基线 ").append(activeBaseline(c));
            if (!s.getString("notes", "").isEmpty()) b.append("\n").append(s.getString("notes", ""));
        }
        if (hasPending(c)) b.append("\n待应用版本 ").append(s.getInt("pending_version", 0));
        if (!s.getString("wait", "").isEmpty()) b.append("\n新模型等待官方新词版本 ").append(s.getInt("wait_baseline", 0));
        long ok = s.getLong("ok", 0);
        if (ok > 0) b.append("\n最近成功检查 ").append(PredictionSettings.date(ok));
        if (s.contains("issue")) b.append("\n").append(s.getString("issue", ""));
        return b.toString();
    }

    private static void cleanupUnused(Context c) {
        SharedPreferences s = state(c);
        cleanup(c, s.getString("sha", ""), s.getString("vocab", ""), s.getString("prev", ""),
                s.getString("prev_vocab", ""), s.getString("pending", ""), s.getString("pending_vocab", ""));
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
            if (code == 429 || code == 503) throw new UpdateChecks.Busy(60_000L);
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
        for (File f : fs) if (!k.contains(f.getName())) f.delete();
    }

    static synchronized void reset(Context c) {
        UpdateChecks.clearLocal(state(c));
        cleanup(c);
        install(c, null, BUILTIN_BASELINE, true);
    }
}
