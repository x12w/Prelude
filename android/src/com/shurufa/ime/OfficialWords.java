package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;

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
 * 官方新词：从 Prelude 服务器（Endpoints.BASE，构建时注入）下载签名清单和它指向的小词包（v2，按需兼容 v1）。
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
    // 从已验签的 v2 第 3 版固定到 APK。订阅控制联网，不把内置基线冒充为下载记录。
    private static final String BASE_SHA = "99997221abc4a56494a0bd642e230d2637f9417ad17ec97ad09357caf3cfa8a0";
    private static final String BASE_RULES = "b702b9e961c6465d99eba76f38cab6124b99777d13079127af3310305ee2cd54";
    private static int bundledBytes;
    private static volatile WordPack bundled = WordPack.EMPTY;
    private static volatile WordPack active = WordPack.EMPTY;
    private static volatile boolean loaded;

    static SharedPreferences state(Context c) { return c.getSharedPreferences("official_words", Context.MODE_PRIVATE); }
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("settings", Context.MODE_PRIVATE); }
    private static File dir(Context c) { File d = new File(c.getFilesDir(), "official"); d.mkdirs(); return d; }
    private static File file(Context c, String sha) { return new File(dir(c), sha + ".tsv"); }

    static boolean enabled(Context c) { return !Endpoints.BASE.isEmpty() && prefs(c).getBoolean(ON, false)
            && InputChoices.uses(prefs(c),"zh",InputChoices.DICTIONARY); }
    static String channel(Context c) { return prefs(c).getBoolean(CHANNEL, false) ? "beta" : "stable"; }
    static WordPack words() { return active; }

    private static WordPack readBundled(Context c) {
        try (InputStream words = c.getAssets().open("official.tsv");
             InputStream rules = c.getAssets().open("spellings.tsv")) {
            byte[] bytes = WordPack.readBytes(words);
            WordPack pack = decode(bytes, BASE_SHA);
            SpellingRules table = SpellingRules.read(rules);
            if (!pack.v2 || !BASE_RULES.equals(table.digest)) return WordPack.EMPTY;
            bundledBytes = bytes.length;
            return pack.withSpellings(table);
        } catch (IOException unavailable) { return WordPack.EMPTY; }
    }

    private static WordPack fallback(SharedPreferences s) {
        return UpdateChecks.revoked(s).contains(bundled.digest) ? WordPack.EMPTY : bundled;
    }

    private static boolean newerThanBundle(boolean v2, int version) {
        return !bundled.v2 || (v2 && version > bundled.version);
    }

    /** 只串行化本地初始化。订阅开关只控制下载，保留的已安装副本可以离线使用。 */
    static synchronized void attach(Context c) {
        if (loaded) return;
        SharedPreferences s = state(c);
        bundled = readBundled(c);
        WordPack.setSuppressed(lines(s.getString("suppress", "")));
        HashSet<String> rev = UpdateChecks.revoked(s);
        String sha = s.getString("sha", "");
        WordPack w = tryLoad(c, sha, rev);
        SharedPreferences.Editor e = s.edit();
        if (w == null) {
            String prev = s.getString("prev", "");
            w = tryLoad(c, prev, rev);
            if (!sha.isEmpty() || !prev.isEmpty()) {
                e.remove("prev").remove("notes").remove("etag").remove("etag2").remove("tried")
                        .putString("issue", w == null ? "本机词包不可用，等待重新下载" : "本机词包不可用，已恢复上一版");
            }
            sha = w == null ? "" : prev;
        }
        if (w == null || !newerThanBundle(w.v2, w.version)) {
            // 从旧 APK 升级时自动采用较新的基线。保留用户的订阅、回退选择和撤回记录。
            sha = "";
            w = fallback(s);
            e.remove("prev").remove("prev_notes").remove("notes");
        }
        if (!bundled.digest.equals(s.getString("bundle", ""))) {
            e.putString("bundle", bundled.digest).remove("tried").remove("etag2").remove("etag");
        }
        if (!validPending(s, channel(c))) UpdateChecks.clearPending(e);
        installed(e, sha, w).apply();
        active = w;
        loaded = true;
    }

    private static SharedPreferences.Editor installed(SharedPreferences.Editor e, String sha, WordPack w) {
        return e.putString("sha", sha).putBoolean("v2", w.v2).putInt("version", w.version)
                .putInt("count", w.terms.size());
    }

    private static WordPack tryLoad(Context c, String sha, HashSet<String> rev) {
        if (sha.isEmpty() || rev.contains(sha)) return null;
        try {
            WordPack pack = load(c, sha);
            if (!pack.v2) return pack;
            SharedPreferences s = state(c);
            String envelope = s.getString("rules_" + sha, "");
            SpellingRules rules = null;
            if (!envelope.isEmpty()) {
                // 过期时间约束新安装，已验收的离线副本和回退版本仍可用。每次从磁盘读都重新验签、绑定快照。
                java.util.Map<String, Object> signed = Manifest.payload(envelope.getBytes(StandardCharsets.UTF_8), KEYS);
                Manifest m = parse(signed, Manifest.str(signed, "channel"), true, false);
                if (!sha.equals(m.sha256) || m.spellings == null) return null;
                verifyFile(pack, m, true);
                rules = m.spellings;
            }
            checkBinding(s, sha, rules);
            return pack.withSpellings(rules);
        } catch (IOException bad) { return null; }
    }

    private static WordPack load(Context c, String sha) throws IOException {
        if (!sha.matches("[0-9a-f]{64}")) throw new IOException("词包摘要无效");
        byte[] bytes;
        try (InputStream in = new FileInputStream(file(c, sha))) { bytes = WordPack.readBytes(in); }
        return decode(bytes, sha);
    }

    private static WordPack decode(byte[] bytes, String sha) throws IOException {
        if (!WordPack.sha256(bytes).equals(sha)) throw new IOException("本机词包已损坏");
        if (WordPack.isV2(bytes)) {
            int[] v = new int[1];
            java.util.TreeMap<String, int[]> rows = WordPack.rows2(bytes, v);
            return WordPack.fromRows2(v[0], sha, rows);
        }
        return WordPack.parse(bytes).markOfficial();
    }

    static final class Http { int code; byte[] body; String etag; long retryAfter; }

    interface Progress { void received(int current,int total); }
    static Http get(String url, String etag, int limit) throws IOException {
        return get(url,etag,limit,null);
    }

    static Http get(String url, String etag, int limit, Progress progress) throws IOException {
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
                        if (progress!=null) progress.received(out.size(),declared>0 ? (int)declared : limit);
                    }
                    r.body = out.toByteArray();
                }
            }
            return r;
        } finally { h.disconnect(); }
    }

    /** force 只供用户主动点“立即检查”时使用，不越过服务端退避。 */
    static String check(Context c, boolean force) {
        attach(c);
        if (!enabled(c)) return "官方新词未开启";
        SharedPreferences s = state(c);
        String ch = channel(c);
        return UpdateChecks.check(c, s, force, prefs(c).getInt(DAYS, 7), prefs(c).getBoolean(METERED, false),
                "词包", new UpdateChecks.Fetch() { public String run() throws IOException { return fetch(c, s, ch); } });
    }

    private static java.util.List<String> lines(String text) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (String x : text.split("\n")) if (!x.isEmpty()) out.add(x);
        return out;
    }

    static int installedV2(Context c) {
        attach(c);
        WordPack w = active;
        return w.v2 ? w.version : 0;
    }

    static final int MAX_DELTAS = 10;

    static Manifest parse(java.util.Map<String, Object> o, String ch, boolean v2) throws IOException {
        return parse(o, ch, v2, true);
    }

    private static Manifest parse(java.util.Map<String, Object> o, String ch, boolean v2, boolean checkTime) throws IOException {
        if (!(v2 ? WordPack.FORMAT2 : "PreludeWords1").equals(Manifest.str(o, "format")))
            throw new IOException("词包格式不受支持");
        Manifest m = new Manifest();
        m.channel = Manifest.str(o, "channel");
        if (!ch.equals(m.channel)) throw new IOException("清单频道不符");
        m.expires = Manifest.num(o, "expires");
        if (checkTime && m.expires <= System.currentTimeMillis() / 1000L) throw new IOException("清单已过期");
        m.serial = Manifest.integer(o, "serial");
        m.minApp = Manifest.integer(o, "minApp");
        m.version = Manifest.integer(o, "version");
        if (m.version == 0) throw new IOException("词包版本无效");
        Object full = v2 ? o.get("full") : o;
        if (!(full instanceof java.util.Map)) throw new IOException("清单缺少 full");
        @SuppressWarnings("unchecked") java.util.Map<String, Object> f = (java.util.Map<String, Object>) full;
        m.sha256 = Manifest.str(f, "sha256");
        if (!m.sha256.matches("[0-9a-f]{64}") || Manifest.integer(f, "version") != m.version
                || (v2 && !m.sha256.equals(Manifest.str(o, "resultSha256")))) throw new IOException("清单摘要或版本不符");
        m.count = Manifest.integer(f, "count");
        m.size = Manifest.num(f, "size");
        if (m.count > WordPack.MAX_TERMS || m.size <= 0 || m.size > WordPack.MAX_BYTES)
            throw new IOException("词包大小超出范围");
        if (v2 && o.containsKey("spellings")) m.spellings = SpellingRules.parse(Manifest.str(o, "spellings"));
        if (o.get("notes") instanceof String) m.notes = (String) o.get("notes");
        if (m.notes.length() > 200) m.notes = m.notes.substring(0, 200);
        return m;
    }

    private static String fetch(Context c, SharedPreferences s, String ch) throws IOException {
        String base = HOST2 + ch + "/";
        byte[] raw = UpdateChecks.manifest(s, base, "2");
        boolean v2 = raw != null;
        if (!v2) {
            if (active.v2 || bundled.v2) return "此频道暂无新版官方词包";
            base = HOST + ch + "/";
            raw = UpdateChecks.manifest(s, base, "");
            if (raw == null) return "暂无官方词包";
        }
        if (!enabled(c) || !ch.equals(channel(c))) throw new IOException("更新设置已改变，请重新检查");
        java.util.Map<String, Object> o = Manifest.payload(raw, KEYS);
        Manifest m = parse(o, ch, v2);
        HashSet<String> rev = UpdateChecks.accept(s, ch, v2 ? "2" : "", m.serial, o);
        String note = "";
        if (rev.contains(active.digest) || rev.contains(s.getString("sha", ""))) {
            revert(c, s, false, true);
            note = "原词包已撤回。";
        }
        if (!m.sha256.equals(s.getString("pending", "")) || !validPending(s, ch))
            UpdateChecks.clearPending(s.edit()).apply();
        if (rev.contains(m.sha256)) return note + "最新词包已撤回";
        if (m.minApp > AppUpdate.installedVersion(c)) return note + "新词包需要更新 App 后使用";
        if (v2 && bundled.v2 && m.version < bundled.version)
            return note + "此频道词包早于内置版本，无需下载";
        checkVersion(s, m, v2);
        boolean sameBundle = v2 && bundled.v2 && m.version == bundled.version;
        if (sameBundle) {
            verifyFile(bundled, m, true);
            if (m.size != bundledBytes) throw new IOException("同版词包长度与内置版本不一致");
            if (m.spellings == null || !bundled.spellings.digest.equals(m.spellings.digest))
                throw new IOException("同版拼音规则与内置版本不一致");
        }
        if (v2) updateSuppression(c, s, o.get("suppress"));
        if (sameBundle)
            return note + "官方新词已是最新（内置版本 " + bundled.version + "）";
        String cur = s.getString("sha", "");
        if (m.sha256.equals(s.getString("skip", ""))) return note + "已回退此版本，暂不自动应用";
        WordPack w = tryLoad(c, m.sha256, rev);
        File f = file(c, m.sha256);
        if (w == null || f.length() != m.size) {
            byte[] body = null;
            if (v2 && active.v2 && !cur.equals(m.sha256)) {
                try { body = viaDeltas(c, base, o, active.digest, active.version, m.version, m.sha256); }
                catch (UpdateChecks.Busy busy) { throw busy; }
                catch (IOException badChain) { /* 无法合并时使用完整快照 */ }
            }
            if (body == null) {
                Http p = get(base + (v2 ? "full/" : "") + m.sha256 + ".tsv", null, (int) m.size);
                if (p.code == 429 || p.code == 503) throw new UpdateChecks.Busy(p.retryAfter);
                if (p.code != 200 || p.body == null) throw new IOException("词包暂不可用，服务器返回 " + p.code);
                body = p.body;
            }
            if (body.length != m.size || !WordPack.sha256(body).equals(m.sha256)) throw new IOException("词包校验失败");
            File tmp = new File(dir(c), m.sha256 + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(body); out.getFD().sync(); }
            if (!tmp.renameTo(f)) throw new IOException("无法保存词包");
            w = load(c, m.sha256);
        }
        verifyFile(w, m, v2);
        if (!enabled(c) || !ch.equals(channel(c))) throw new IOException("更新设置已改变，请重新检查");
        // 旧客户端只安装过同版词条，升级后仍须按用户选择安装该版本的规则。
        if (cur.equals(m.sha256) && !(m.spellings != null && !s.contains("rules_" + cur))) {
            s.edit().putString("notes", m.notes).apply();
            return note + "官方新词已是最新（版本 " + m.version + "）";
        }
        UpdateChecks.save(s.edit().putString("pending", m.sha256).putInt("pending_version", m.version)
                .putInt("pending_rule_count", m.spellings == null ? -1 : m.spellings.count)
                .putInt("pending_count", m.count).putString("pending_notes", m.notes).putBoolean("pending_v2", v2)
                .putString("pending_channel", ch).putString("pending_manifest", new String(raw, StandardCharsets.UTF_8)));
        if (prefs(c).getBoolean(AUTO, true)) return note + applyPending(c);
        cleanup(c, cur, s.getString("prev", ""), m.sha256);
        return note + "发现新版本 " + m.version + "，可在设置中应用";
    }

    private static void updateSuppression(Context c, SharedPreferences s, Object value) throws IOException {
        StringBuilder b = new StringBuilder();
        if (value != null && !(value instanceof java.util.List)) throw new IOException("压低列表不符");
        if (value != null) for (Object x : (java.util.List<?>) value) {
            if (!(x instanceof String) || ((String) x).length() > 64 || ((String) x).indexOf('\n') >= 0)
                throw new IOException("压低词条格式错误");
            b.append(x).append('\n');
        }
        String next = b.toString();
        if (next.equals(s.getString("suppress", ""))) return;
        UpdateChecks.save(s.edit().putString("suppress", next));
        WordPack.setSuppressed(lines(next));
        PredictionUpdates.reinstall(c, true);
    }

    private static void checkVersion(SharedPreferences s, Manifest m, boolean v2) throws IOException {
        String key = (v2 ? "highest2_" : "highest_") + m.channel;
        int highest = s.getInt(key, 0);
        String known = s.getString(key + "_sha", "");
        if (m.version < highest || (m.version == highest && !known.isEmpty() && !known.equals(m.sha256)))
            throw new IOException("词包版本回退或同版内容不同，已拒绝");
        if (v2 && active.v2 && (m.version < active.version
                || (m.version == active.version && !m.sha256.equals(active.digest))))
            throw new IOException("词包版本低于当前版本或内容冲突");
        if (v2) checkBinding(s, m.sha256, m.spellings);
    }

    // 两个频道共用内容版本线，同一份词表不能换一套规则重签。
    private static void checkBinding(SharedPreferences s, String sha, SpellingRules rules) throws IOException {
        String digest = rules == null ? "" : rules.digest;
        for (String key : new String[]{"highest2_stable", "highest2_beta"}) {
            if (sha.equals(s.getString(key + "_sha", "")) && s.contains(key + "_rules")
                    && !digest.equals(s.getString(key + "_rules", ""))) throw new IOException("同版拼音规则不一致");
        }
    }

    private static void verifyFile(WordPack w, Manifest m, boolean v2) throws IOException {
        if (w.version != m.version || w.v2 != v2 || w.terms.size() != m.count
                || (v2 && !w.digest.equals(m.sha256)))
            throw new IOException("词包与清单不符");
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
            try (InputStream in = bundled.v2 && bundled.digest.equals(curSha)
                    ? c.getAssets().open("official.tsv") : new FileInputStream(file(c, curSha))) {
                mine = WordPack.readBytes(in);
            }
            if (!WordPack.isV2(mine) || !WordPack.sha256(mine).equals(curSha)) return null;
            rows = WordPack.rows2(mine, null);
        } catch (IOException damaged) { return null; }
        int at = curVersion;
        for (Object x : deltas) {
            if (!(x instanceof java.util.Map)) return null;
            @SuppressWarnings("unchecked") java.util.Map<String, Object> d = (java.util.Map<String, Object>) x;
            int b = Manifest.integer(d, "base"), v = Manifest.integer(d, "version");
            if (b < at) continue;            // 比本机旧的增量
            if (b != at || v <= b) return null;   // 不首尾相接
            String sha = Manifest.str(d, "sha256");
            long size = Manifest.num(d, "size");
            if (!sha.matches("[0-9a-f]{64}") || size < 0 || size > WordPack.MAX_BYTES) return null;
            // 只有签名清单里的拼写表改变时，词条增量为空。仍要校验最终版本的规范快照。
            if (size == 0 && sha.equals(WordPack.sha256(new byte[0]))) { at = v; continue; }
            Http p = get(base + "delta/" + sha + ".tsv", null, (int) size + 1);
            if (p.code == 429 || p.code == 503) throw new UpdateChecks.Busy(p.retryAfter);
            if (p.code != 200 || p.body == null || p.body.length != size || !WordPack.sha256(p.body).equals(sha)) return null;
            try { WordPack.applyDelta2(rows, p.body, v); } catch (IOException bad) { return null; }
            at = v;
        }
        if (at != target) return null;
        byte[] merged = WordPack.canonical2(target, rows);
        return WordPack.sha256(merged).equals(result) ? merged : null;
    }

    private static boolean validPending(SharedPreferences s, String ch) {
        String p = s.getString("pending", "");
        boolean upgrade = s.getInt("pending_rule_count", -1) >= 0 && !s.contains("rules_" + p);
        return !p.isEmpty() && newerThanBundle(s.getBoolean("pending_v2", false), s.getInt("pending_version", 0))
                && (upgrade || !p.equals(s.getString("sha", ""))) && !UpdateChecks.revoked(s).contains(p)
                && ch.equals(s.getString("pending_channel", "")) && s.contains("pending_manifest");
    }

    /** 自动、手动、304 复用同一入口，旧版没有签名信封的待应用项须重新检查。 */
    static String applyPending(Context c) throws IOException {
        attach(c);
        SharedPreferences s = state(c);
        String ch = channel(c);
        if (!validPending(s, ch)) return "没有可应用的版本，请重新检查";
        boolean v2 = s.getBoolean("pending_v2", false);
        String sha = s.getString("pending", ""), cur = s.getString("sha", "");
        Manifest m;
        WordPack w;
        try {
            byte[] raw = s.getString("pending_manifest", "").getBytes(StandardCharsets.UTF_8);
            m = parse(Manifest.payload(raw, KEYS), ch, v2);
            if (m.serial != UpdateChecks.lastSerial(s, ch, v2 ? "2" : "") || !m.sha256.equals(sha)
                    || m.minApp > AppUpdate.installedVersion(c) || m.size != file(c, sha).length()
                    || !newerThanBundle(v2, m.version) || (!v2 && active.v2) || sha.equals(s.getString("skip", ""))) throw new IOException("待应用词包已失效");
            checkVersion(s, m, v2);
            w = load(c, sha).withSpellings(m.spellings);
            verifyFile(w, m, v2);
        } catch (IOException bad) {
            UpdateChecks.clearPending(s.edit()).remove("etag").remove("etag2").remove("tried").apply();
            throw bad;
        }
        if (!ch.equals(channel(c))) throw new IOException("词包频道已改变");
        String key = (v2 ? "highest2_" : "highest_") + ch;
        SharedPreferences.Editor next = installed(UpdateChecks.clearPending(s.edit()), sha, w);
        if (!sha.equals(cur)) next.putString("prev", cur).putString("prev_notes", s.getString("notes", ""));
        if (v2) next.putString(key + "_rules", m.spellings == null ? "" : m.spellings.digest)
                .putString("rules_" + sha, m.spellings == null ? "" : s.getString("pending_manifest", ""));
        UpdateChecks.save(next.putInt(key, w.version).putString(key + "_sha", sha).remove("skip")
                .putString("notes", m.notes).putLong("applied", System.currentTimeMillis()));
        install(c, w, false);
        cleanup(c, sha, s.getString("prev", ""), "");
        return "已应用官方新词版本 " + w.version + "（" + w.terms.size() + " 词" + ruleCount(w) + "）";
    }

    static String rollback(Context c) throws IOException {
        attach(c);
        return revert(c, state(c), true, false);
    }

    private static String revert(Context c, SharedPreferences s, boolean manual, boolean urgent) throws IOException {
        String cur = s.getString("sha", ""), prev = s.getString("prev", "");
        WordPack w = tryLoad(c, prev, UpdateChecks.revoked(s));
        if (w == null || !newerThanBundle(w.v2, w.version)) { prev = ""; w = fallback(s); }
        SharedPreferences.Editor e = installed(s.edit(), prev, w).remove("prev").remove("prev_notes")
                .putString("notes", prev.isEmpty() ? "" : s.getString("prev_notes", ""));
        if (manual) UpdateChecks.clearPending(e).putString("skip", cur);
        UpdateChecks.save(e);
        install(c, w, urgent);
        cleanup(c, prev, s.getString("pending", ""), "");
        if (w == bundled && w.v2) return "已回退到内置词包版本 " + w.version;
        return prev.isEmpty() ? "已停用官方新词（没有更早的版本）" : "已回退到版本 " + w.version;
    }

    static void disable(Context c, boolean keep) {
        prefs(c).edit().putBoolean(ON, false).apply();
        attach(c);
        if (keep) return;
        UpdateChecks.clearLocal(state(c));
        WordPack.setSuppressed(java.util.Collections.<String>emptyList());
        install(c, fallback(state(c)), true);
        cleanup(c, "", "", "");
    }

    static void enable(Context c) {
        prefs(c).edit().putBoolean(ON, true).apply();
        state(c).edit().remove("tried").apply();
    }

    private static void install(Context c, WordPack w, boolean urgent) {
        active = w;
        if (!ModelUpdates.wordsChanged(c, urgent)) PredictionUpdates.reinstall(c, urgent);
    }

    private static void cleanup(Context c, String keep1, String keep2, String keep3) {
        SharedPreferences s = state(c);
        SharedPreferences.Editor e = s.edit();
        for (String name : s.getAll().keySet()) {
            if (name.startsWith("rules_") && !name.equals("rules_" + keep1)
                    && !name.equals("rules_" + keep2) && !name.equals("rules_" + keep3)) e.remove(name);
        }
        e.apply();
        File[] fs = dir(c).listFiles();
        if (fs == null) return;
        for (File f : fs) {
            String n = f.getName();
            if (n.equals(keep1 + ".tsv") || n.equals(keep2 + ".tsv") || n.equals(keep3 + ".tsv")) continue;
            f.delete();
        }
    }

    private static String ruleCount(WordPack w) {
        return w.spellings == null ? "" : " · " + w.spellings.count + " 条拼音适配";
    }

    static String status(Context c) {
        attach(c);
        SharedPreferences s = state(c);
        StringBuilder b = new StringBuilder();
        int v = s.getInt("version", 0);
        WordPack current = active;
        if (current.version > 0) b.append(current == bundled ? "内置版本 " : "已下载 · 版本 ").append(current.version)
                .append(" · ").append(current.terms.size()).append(" 词").append(ruleCount(current));
        else if (bundled.v2 && UpdateChecks.revoked(s).contains(bundled.digest)) b.append("内置词包已撤回，等待新版本");
        else b.append(v > 0 ? "版本 " + v : "尚未下载");
        String notes = s.getString("notes", "");
        if (!notes.isEmpty() && active.version > 0) b.append("\n").append(notes);
        if (hasPending(c)) {
            b.append("\n待应用：版本 ").append(s.getInt("pending_version", 0)).append(" · ").append(s.getInt("pending_count", 0)).append(" 词");
            int count = s.getInt("pending_rule_count", -1);
            if (count >= 0) b.append(" · ").append(count).append(" 条拼音适配");
        }
        long ok = s.getLong("ok", 0);
        if (ok > 0) b.append("\n最近成功检查 ").append(PredictionSettings.date(ok));
        if (s.contains("issue")) b.append("\n").append(s.getString("issue", ""));
        return b.toString();
    }

    static boolean hasPending(Context c) {
        SharedPreferences s = state(c);
        return validPending(s, channel(c));
    }

    static boolean canRollback(Context c) { return !state(c).getString("sha", "").isEmpty(); }

    // —— 清单：签名信封 + 平铺 JSON（无外部依赖，便于 JVM 测试） ——
    static final class Manifest {
        static final int MAX = 32 * 1024;
        String channel = "", notes = "", sha256 = "";
        SpellingRules spellings;
        int serial, minApp, version, count;
        long expires, size;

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

        static int integer(java.util.Map<String, Object> o, String k) throws IOException {
            long value = num(o, k);
            if (value < 0 || value > Integer.MAX_VALUE) throw new IOException("清单数值越界 " + k);
            return (int) value;
        }
    }

    /** 评测指标可含有限小数。保留整数类型，版本号、大小和时间戳不能用浮点数代替。 */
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
        private boolean digit() { return i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9'; }
        private void digits() throws IOException {
            if (!digit()) throw bad();
            do { i++; } while (digit());
        }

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
                    if (m.containsKey(k)) throw bad();
                    m.put(k, value(depth + 1));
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
                if (i < s.length() && s.charAt(i) == '0') i++;
                else digits();
                boolean decimal = false;
                if (i < s.length() && s.charAt(i) == '.') { decimal = true; i++; digits(); }
                if (i < s.length() && "eE".indexOf(s.charAt(i)) >= 0) {
                    decimal = true;
                    i++;
                    if (i < s.length() && "+-".indexOf(s.charAt(i)) >= 0) i++;
                    digits();
                }
                try {
                    String number = s.substring(st, i);
                    if (!decimal) return Long.valueOf(number);
                    double d = Double.parseDouble(number);
                    if (Double.isInfinite(d) || Double.isNaN(d)) throw bad();
                    return d;
                } catch (NumberFormatException e) { throw bad(); }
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
