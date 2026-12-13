package com.shurufa.ime;

import java.nio.file.*;
import java.util.*;

/** 词包 v2 合并与模型清单回归：与 publish.py 的 snapshot/make_delta 逐字节对照 */
public class V2Probe {
    static int n, bad;
    static void ok(boolean c, String what) { n++; if (!c) { bad++; System.out.println("FAIL " + what); } }

    public static void main(String[] a) throws Exception {
        String pub = a[0];
        OfficialWords.Manifest.class.getName();
        byte[] f1 = Files.readAllBytes(Paths.get("full1.tsv")), f2 = Files.readAllBytes(Paths.get("full2.tsv")),
                f3 = Files.readAllBytes(Paths.get("full3.tsv")), d12 = Files.readAllBytes(Paths.get("d12.tsv")),
                d23 = Files.readAllBytes(Paths.get("d23.tsv"));
        int[] v = new int[1];
        TreeMap<String, int[]> r = WordPack.rows2(f1, v);
        ok(v[0] == 1 && Arrays.equals(WordPack.canonical2(1, r), f1), "full1 规范化往返");
        WordPack.applyDelta2(r, d12, 2);
        ok(Arrays.equals(WordPack.canonical2(2, r), f2), "增量 1→2 合并后与 full2 逐字节相同");
        WordPack.applyDelta2(r, d23, 3);
        ok(Arrays.equals(WordPack.canonical2(3, r), f3), "增量 2→3（删后加回沿用 since）");
        TreeMap<String, int[]> r3 = WordPack.rows2(f3, v);
        ok(v[0] == 3 && r3.size() == r.size(), "full3 解析");
        // 篡改：乱序、错条数、删除不存在的词
        String t = new String(f3, "UTF-8");
        String[] ls = t.split("\n");
        String swapped = ls[0] + "\n" + ls[2] + "\n" + ls[1] + "\n" + String.join("\n", Arrays.copyOfRange(ls, 3, ls.length)) + "\n";
        ok(fails(() -> WordPack.rows2(swapped.getBytes("UTF-8"), null)), "乱序拒绝");
        ok(fails(() -> WordPack.rows2(t.replaceFirst("\t" + r3.size() + "\n", "\t" + (r3.size() + 1) + "\n").getBytes("UTF-8"), null)), "条数不符拒绝");
        ok(fails(() -> { WordPack.applyDelta2(WordPack.rows2(f1, null), "-班味\tban wei\n-不存在词\tbu cun zai ci\n".getBytes("UTF-8"), 2); return null; }), "删除不存在词条拒绝");
        // since 与模型 baseline 加权
        WordPack w = WordPack.fromRows2(3, "x", r3);
        WordPack.Term old = null, fresh = null;
        for (WordPack.Term term : w.terms) { if (term.since == 1) old = term; if (term.since == 3) fresh = term; }
        ok(old != null && fresh != null, "存在 since=1 与 since=3 的词");
        WordPack.modelBaseline = 0;
        double base = WordPack.officialCost(old);
        WordPack.modelBaseline = 2;
        ok(WordPack.officialCost(old) == base + WordPack.includedPenalty, "since≤baseline 额外扣分");
        ok(WordPack.officialCost(fresh) == base, "since>baseline 照常");
        WordPack.modelBaseline = 0;
        ok(WordPack.officialCost(old) == base, "模型回退后加权恢复");
        // suppress
        WordPack.setSuppressed(Collections.singletonList(old.word + "\t" + old.reading));
        WordPack merged = WordPack.merge(WordPack.EMPTY, w);
        ok(merged.byWord(old.word) == null && merged.byWord(fresh.word) != null, "suppress 词条剔除");
        WordPack.setSuppressed(Collections.<String>emptyList());
        // 模型清单
        String[][] keys = {{a[1], pub}};
        long now = System.currentTimeMillis();
        Map<String,Object> app = OfficialWords.Manifest.payload(Files.readAllBytes(Paths.get("app-good.json")), keys);
        String pkg = "com.shurufa.ime";
        AppUpdate.Info release = AppUpdate.parse(app, "beta", pkg, 26, now);
        ok(release.versionCode == 43 && release.serial == 3, "应用更新清单");
        ok(release.channel.equals("beta"), "下载使用验签时的频道");
        DownloadTests.run();
        ok(fails(() -> AppUpdate.parse(app, "stable", pkg, 26, now)), "应用频道不匹配");
        ok(fails(() -> AppUpdate.parse(app, "beta", pkg, 25, now)), "应用系统版本过低");
        ok(fails(() -> AppUpdate.parse(app, "beta", pkg + ".prediction", 26, now)), "应用包名不兼容");
        ok(fails(() -> AppUpdate.parse(app, "beta", pkg, 26, release.expires * 1000)), "应用清单恰好过期");
        for (String field : new String[]{"serial", "versionCode", "minSdk"}) {
            Map<String,Object> invalid = new HashMap<>(app);
            invalid.put(field, 26.0);
            ok(fails(() -> AppUpdate.parse(invalid, "beta", pkg, 26, now)), "拒绝小数 " + field);
            invalid.put(field, (1L << 32) + 1);
            ok(fails(() -> AppUpdate.parse(invalid, "beta", pkg, 26, now)), "拒绝溢出 " + field);
        }
        ModelUpdates.Model m = ModelUpdates.parse(OfficialWords.Manifest.payload(Files.readAllBytes(Paths.get("model-good.json")), keys), "beta", now);
        ok(m.version == 2 && m.baseline == 3 && m.sha.length() == 64 && m.vocabSha.length() == 64 && m.maxApp == 0, "模型清单解析");
        for (String bad : new String[]{"model-arch.json", "model-files.json", "model-expired.json", "model-chan.json",
                "model-float-version.json", "model-large-version.json"}) {
            final byte[] b = Files.readAllBytes(Paths.get(bad));
            ok(fails(() -> ModelUpdates.parse(OfficialWords.Manifest.payload(b, keys), "beta", now)), "拒绝 " + bad);
        }
        for (String value : new String[]{"1.", ".5", "2e", "01", "-.1", "1e400", "null,\"x\":1"}) {
            ok(fails(() -> OfficialWords.Json.parse("{\"x\":" + value + "}")), "拒绝非法值或重复键 " + value);
        }
        ok(fails(() -> OfficialWords.Manifest.payload(Files.readAllBytes(Paths.get("model-good.json")), OfficialWords.KEYS)), "正式公钥不接受测试签名");
        System.out.println((bad == 0 ? "PASS " : "FAIL ") + n + " assertions" + (bad == 0 ? "" : "，失败 " + bad));
        if (bad != 0) System.exit(1);
    }

    interface Th { Object run() throws Exception; }
    static boolean fails(Th t) { try { t.run(); return false; } catch (Exception e) { return true; } }
}
