"""Side-by-side JVM probes. The full archive is always ephemeral."""
from collections import Counter
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import subprocess
import adapter
import replay
from adapter import CODES, ROOT, HERE, INDEX, save, read, check
from library import domain
from tables import MODE, write_json


def english_weights(item, entries, classes, work, audit):
    """Calibrate the added English mass before running the combined preview.

    Adding frequency mass changes normalized old scores even if every old
    count stays the same. Use the smallest trial with the best attainable
    rank bands for each new candidate. Probe actual pairs and controls in
    the final pass, never fit a separate weight per historical transition.
    """
    attempts = {}
    for factor in (.10, .33, .60, 1.0):
        with TemporaryDirectory(prefix="en-weights-", dir=work) as folder:
            candidate = Path(folder)
            data, out = candidate / "data", candidate / "out"
            adapter.synthesize(item, entries, data, out, scale=factor)
            replay.run_test(classes, item, data, out)
            counts = {r["display"]: int(r["weight"]) for r in read(out / "delta/en/inventory.tsv")
                      if r["status"].startswith("new")}
            ranks = {w: {} for w in counts}
            for r in read(out / "qa/en/ranks.tsv"):
                if r["cohort"] in ("new", "new_member"):
                    ranks[r["target"]][r["test"]] = int(r["after_rank"])
            check(not attempts or attempts.keys() == ranks.keys(), "English trial inventory changed")
            for w, probes in ranks.items():
                check("full" in probes, "missing English probe")
                full = probes["full"]
                short = probes.get("prefix60", 0)
                end = probes.get("minus1", 0)
                score = (100 * (1 <= full <= 5) + 5 * (1 <= end <= 5)
                         + 4 * (1 <= short <= 5) + 2 * (full == 1))
                attempts.setdefault(w, []).append((-score, counts[w], full, short, end))
    result = {w: min(options)[1] for w, options in attempts.items()}
    save(audit, "term default chosen trial_full trial_prefix60 trial_minus1",
         ((w, a[-1][1], *min(a)[1:]) for w, a in attempts.items()))
    return result


def evaluate(lib, work, root):
    items = adapter.load_index()
    check(items.keys() == set(CODES), "reference snapshot languages")
    stats = {}
    metrics = []
    classes = replay.compile_test(work)
    for code in CODES:
        dest = work / code
        weights = english_weights(items[code], lib.by_lang[code], classes, work,
                                  root / "qa/en/weights.tsv") if code == "en" else None
        stat = adapter.synthesize(items[code], lib.by_lang[code], dest, root, calibrated=weights)
        result = replay.run_test(classes, items[code], dest, root)
        metrics.extend(result)
        actual = next(r[4] for r in result if r[1:4] == (MODE[code], "new", "full"))
        check(actual + stat["members_new"] == stat["new"], (code, "incomplete inventory"))
        matrices = sorted({m[1] for m in result})
        stat["layouts"] = matrices
        stat["probesWithLayouts"] = sum(row[4] for row in result)
        stat["compositionIssues"] = len(read(root / "qa" / code / "composition.tsv"))
        stats[code] = stat
        print(code, "new", stat["new"], "trial only substitutions", stat["temporary_slots"],
              "layouts", len(matrices), "checks", stat["probesWithLayouts"], flush=True)
    save(root / "qa" / "all_layouts.tsv", replay.METRICS, metrics)
    write_json(root / "qa" / "snapshots.json", stats)
    tested = [
        INDEX / "manifest.json", adapter.PUBLIC,
        ROOT / "prediction/daily-en.bin", replay.JAR,
        *(ROOT / "android/src/com/shurufa/ime" / name for name in (
            "LanguageArchive.java", "LanguageEngine.java", "EnglishArchive.java",
            "EnglishEngine.java", "EnglishCandidates.java", "CandidateRow.java", "EmojiSuggestions.java",
            "ScriptInput.java", "InterestCatalog.java",
            "KeyGeometry.java", "TypingRules.java")),
        *sorted(adapter.LANG.glob("*.py")), ROOT / "common/typing_rules.py", ROOT / "prediction/t9.txt",
        *(HERE.parent / "domains" / f for f in ("domain.py", "stage_android.py", "interest_feed.py", "qa.py")),
        *sorted(HERE.glob("*.py")), *sorted(HERE.glob("*.java"))
    ]
    write_json(root / "qa" / "runtime.json", {
        "classes": {p.relative_to(classes).as_posix(): domain.digest(p.read_bytes())
                    for p in sorted(classes.rglob("*.class"))},
        "files": {p.relative_to(ROOT).as_posix(): domain.digest(p.read_bytes())
                  for p in tested if p.is_file()},
        "java": subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT).decode().strip(),
    })
    return stats, classes


REVIEW = {("new", "full"): "新增单词完整输入", ("new_member", "full"): "搭配补入成分完整输入",
          ("added", "next"): "新增双词联想"}


def review_misses(folder):
    """Representative layouts only. Keep experimental substitutions separate."""
    for c in CODES:
        qa = folder / "qa" / c
        delta = folder / "delta" / c
        terms = {(r["keys"], r["display"]): r for r in read(delta / "inventory.tsv")
                 if r["status"].startswith("new")}
        pairs = {(r["left"], r["right"]): r for r in read(delta / "transitions.tsv")
                 if r["status"] == "added"}
        for r in read(qa / "inspect.tsv"):
            task = r["cohort"], r["test"]
            if r["layout"] != MODE[c] or task not in REVIEW or 1 <= int(r["after_rank"]) <= 5:
                continue
            a, b = r["input"], r["target"]
            doc = (pairs if task[1] == "next" else terms)[a, b]
            yield (c, REVIEW[task], MODE[c], a, b, doc.get("requested", ""), doc.get("reading", ""),
                   r["before_rank"], r["after_rank"], doc["packs"], r["after_top5"])


def overview(folder, stats):
    results = []
    tests = {
        ("new", "full"): "新增单词完整输入",
        ("new", "prefix60"): "新增单词约六成前缀",
        ("new", "minus1"): "新增单词少打一键",
        ("new", "marked"): "新增单词保留重音或特殊字母",
        ("new", "initials"): "新增单词韩语首辅音",
        ("new_member", "full"): "搭配补入成分完整输入",
        ("old", "full"): "原有同形词完整输入",
        ("added", "next"): "新增双词联想",
        ("reserved", "next"): "保留原有联想的暂缓项",
        ("added", "nextPrefix"): "新增双词联想补输前两键以内",
        ("prior_pairs", "next"): "原有联想对照",
        ("sample", "full"): "普通词抽样",
        ("prior_lexicon", "full"): "原热词表对照",
        ("slot_cost", "full"): "模拟让位词代价",
    }
    for row in read(folder / "qa" / "all_layouts.tsv"):
        c, m = row["lang"], row["layout"]
        label = tests.get((row["cohort"], row["test"]))
        if not label or m != MODE[c]:
            continue
        results.append([c, label, m, *[int(row[x]) for x in (
            "probes", "before_top1", "after_top1", "before_top5", "after_top5", "gained_top5", "lost_top5")]])
    labels = {"target": "独立包内目标", "common": "固定常用词", "rival": "同码常用词"}
    for row in read(folder / "zh/evaluation/汇总.tsv"):
        if row["范围"] == "独立":
            results.append(["zh", labels[row["样本组"]], row["输入方式"], *[int(row[x]) for x in
                            "样本数 原首选 后首选 原前五 后前五 新进前五 移出前五".split()]])
    save(folder / "评测汇总.tsv", "语言 场景 输入方案 样本 原首选 后首选 原前五 后前五 新进前五 移出前五 后前五率",
         ((*r, format(r[7] / r[3], ".3%")) for r in results))
    save(folder / "外语增量.tsv", "语言 对照版本 对照词数 拟增单词 其中日语新读音 另补搭配成分 临时让位 预览总词数 新加联想 原有联想 已有但窗口外 保护原联想 容量不足 重复词对 布局数 组合异常",
         ((c, s["version"], s["base"], s["new"] - s["members_new"], s["new_readings"], s["members_new"],
           s["temporary_slots"], s["preview"], *(s["pairs"].get(k, 0) for k in
            ("added", "existing", "outside_window", "reserved", "capacity", "repeat")), len(s["layouts"]), s["compositionIssues"])
          for c, s in stats.items()))
    missing = list(review_misses(folder))
    check(len(missing) == sum(row[3] - row[7] for row in results if row[1] in REVIEW.values()),
          "missed target accounting")
    save(folder / "qa/外语未进前五.tsv", "语言 场景 输入方案 输入码或上一个词 目标候选 原写法 读音或词典拼写 原排名 新排名 包ID 前五候选",
         missing)
    return results
