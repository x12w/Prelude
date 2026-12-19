"""JVM before/after tests. Only write metrics and text diagnostics to the export."""
from collections import defaultdict
from pathlib import Path
import subprocess
from itertools import zip_longest
from adapter import HERE, ROOT, check, save

JAR = ROOT / "android/jvmtest/onnxruntime-1.20.0.jar"
METRICS = "lang layout cohort test probes before_top1 after_top1 before_top5 after_top5 gained_top5 lost_top5 before_top12 after_top12"
DIFF = "layout cohort test input target before_rank after_rank before_top5 after_top5 before_conversion after_conversion composition"


def compile_test(tmp):
    classes = tmp / "classes"
    classes.mkdir(parents=True)
    subprocess.run(["javac", "--release", "8", "-nowarn", "-encoding", "UTF-8", "-cp", JAR,
                    "-d", classes, "-sourcepath", ROOT / "android/src",
                    HERE / "InterestReplay.java"], check=True)
    return classes


def run_test(classes, item, folder, export):
    lang = item["code"]
    cmd = ["java", "-XX:ActiveProcessorCount=2", "-Xmx1g", "-Dstdout.encoding=UTF-8",
           "-cp", str(classes) + ":" + str(JAR), "-Dcold=true",
           "com.shurufa.ime.InterestReplay", str(ROOT), str(folder), lang, str(item["version"])]
    for name in ("base", "preview"):
        with (folder / ("replay." + name)).open("wb") as out:
            subprocess.run(cmd + [name], check=True, stdout=out)
    return report(lang, folder, export)


def report(lang, folder, export):
    summary, ranks, samples, errors = defaultdict(lambda: [0]*9), [], [], []
    qa = export / "qa" / lang
    before = (folder / "replay.base").read_text().splitlines()
    after = (folder / "replay.preview").read_text().splitlines()
    check(len(before) == len(after) and len(before) > 1000, "truncated test")
    for a, b in zip_longest(before, after):
        p, q = a.split("\t"), b.split("\t")
        check(len(p) == len(q) == 9 and p[:5] == q[:5], (lang, p[:5], q[:5]))
        mode, group, kind, raw, target = q[:5]
        i, j = int(p[5]), int(q[5])
        old5, new5 = 1 <= i <= 5, 1 <= j <= 5
        cells = summary[mode, group, kind]
        for col, bit in enumerate((1, i == 1, j == 1, old5, new5, not old5 and new5,
                                   old5 and not new5, 1 <= i <= 12, 1 <= j <= 12)):
            cells[col] += bit
        ranks.append((*p[:5], i, j))
        if kind == "full" and q[8] != "ok":
            errors.append((mode, group, raw, target, q[8]))
        if kind in ("full", "next") and (not new5 or (old5 and j > i)) and group != "slot_cost":
            samples.append((*p[:5], i, j, p[6], q[6], p[7], q[7], q[8]))
    result = [(lang, *k, *s) for k, s in sorted(summary.items())]
    expected = sum(1 for _ in (folder / "words").read_text().splitlines())
    count = sum(1 for k in summary if k[1:] == ("new", "full"))
    check(count and sum(v[0] for k, v in summary.items() if k[2] == "full") == expected * count,
          (lang, "missing layout or full queries"))
    save(qa / "metrics.tsv", METRICS, result)
    save(qa / "ranks.tsv", "layout cohort test input target before_rank after_rank", ranks)
    save(qa / "inspect.tsv", DIFF, samples)
    save(qa / "composition.tsv", "layout cohort input target result", errors)
    return result
