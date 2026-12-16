#!/usr/bin/env python3
"""Replay a prepared English delta and optionally two signed catalogs with the same JVM engine."""
from __future__ import annotations

import argparse
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
import csv
from itertools import zip_longest
from pathlib import Path
import subprocess
import tempfile

from adapt_lexicon import CODES, SOURCE, check, save, sha
from catalog import public_der, upgrade, verify

ROOT = Path(__file__).resolve().parents[2]
TESTS = ROOT / "android/jvmtest"
RAW = ROOT / "data"
PRED = ROOT / "prediction"


def hits(old, new):
    return [int(0 < rank <= n) for n in (1, 3, 5) for rank in (old, new)]


def targets(out):
    metrics = defaultdict(lambda: [0] * 11)
    keys = ("code", "mode", "kind", "query", "word")
    detail = ["code layout kind query word oldrank newrank oldstrip newstrip oldspace newspace".split()]
    with (out / "target-before.tsv").open(encoding="utf-8") as a, \
            (out / "target-after.tsv").open(encoding="utf-8") as b:
        for x, y in zip_longest(csv.DictReader(a, delimiter="\t"), csv.DictReader(b, delimiter="\t")):
            check(x and y and all(x[k] == y[k] for k in keys), "different target probes")
            old, new = int(x["rank"]), int(y["rank"])
            fields = tuple(x[k] for k in keys)
            detail.append((*fields, old, new, x["top5"], y["top5"], x["space"], y["space"]))
            row = metrics[fields[:3]]
            values = [1, *hits(old, new), old > 0, new > 0, x["space"] == x["word"], y["space"] == y["word"]]
            for i, n in enumerate(values):
                row[i] += n
    header = "code layout kind n old1 new1 old3 new3 old5 new5 old_any new_any old_space_word new_space_word"
    save(out / "target-metrics.tsv", [header.split()] + [(*k, *v) for k, v in metrics.items()])
    save(out / "target-detail.tsv", detail)


def daily_stats(out, before, after, codes, split):
    summary = ["code metric n base1 new1 base3 new3 base5 new5 gain3 loss3".split()]
    changes = ["code subset pos group history length metric was now".split()]
    for code in codes:
        scores = defaultdict(lambda: [0] * 9)
        with (before / f"{code}.tsv").open() as a, (after / f"{code}.tsv").open() as b:
            for line, other in zip_longest(a, b):
                check(line and other, f"{code}: different replay lengths")
                x, y = line.split("\t"), other.split("\t")
                check(x[:7] == y[:7], f"{code}: mismatched target position")
                prev, now = int(x[7]), int(y[7])
                row = scores[x[6]]
                for i, n in enumerate([1, *hits(prev, now)]):
                    row[i] += n
                if (0 < prev <= 3) != (0 < now <= 3):
                    row[7 if 0 < now <= 3 else 8] += 1
                    changes.append([*x[:7], prev, now])
        summary.extend((code, name, *row) for name, row in scores.items())
    save(out / ("holdout.tsv" if split == "test" else "validation.tsv"), summary)
    save(out / "changes-top3.tsv", changes)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("build", type=Path, help="output of adapt_lexicon.py including --english")
    cli.add_argument("results", type=Path, help="empty destination")
    cli.add_argument("--ort", type=Path, required=True, help="desktop ONNX Runtime jar")
    cli.add_argument("--previous", type=Path)
    cli.add_argument("--current", type=Path)
    cli.add_argument("--pub", type=Path)
    cli.add_argument("--source", type=Path, default=SOURCE)
    cli.add_argument("--daily", choices=("valid", "test"), help="also run DailyReplay on data/daily")
    cli.add_argument("--jobs", type=int, default=1, help="concurrent DailyReplay JVMs")
    args = cli.parse_args()
    if len({bool(args.previous), bool(args.current), bool(args.pub)}) > 1 or args.jobs < 1:
        cli.error("provide all three catalog arguments together and choose a positive job count")
    build, out = args.build.resolve(), args.results.resolve()
    merged, delta = build / "english", build / "delta/en"
    for sums, folder in (("base.sha256", RAW), ("SHA256SUMS", delta)):
        for line in (delta / sums).read_text().splitlines():
            digest, name = line.split()
            check(name in ("en_words.tsv", "en_bigram.tsv", "base.sha256") and sha(folder / name) == digest,
                  f"{folder}/{name}: digest mismatch")
    out.mkdir(parents=True, exist_ok=True)
    check(not any(out.iterdir()), "choose an empty results directory")
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        classes = work / "classes"
        classes.mkdir()
        names = ["PredictionEval", "DailyReplay", "languages/LanguageTest", "LexiconReplay",
                 "EnglishDeltaTest", "RetiredInputTest"]
        subprocess.run(["javac", "--release", "8", "-nowarn", "-encoding", "UTF-8", "-cp", args.ort,
                        "-d", classes, "-sourcepath", ROOT / "android/src",
                        *(TESTS / (name + ".java") for name in names)], check=True)
        cmd = ["java", "-XX:ActiveProcessorCount=2", "-Xmx1g", "-Dstdout.encoding=UTF-8",
               "-cp", f"{classes}:{args.ort.resolve()}"]

        def run(dest, name, *params, flags=()):
            with dest.open("wb") as stream:
                subprocess.run(cmd + [*flags, "-Dcold=true", "com.shurufa.ime." + name,
                                      *params], stdout=stream, check=True)

        run(out / "english-space.log", "EnglishDeltaTest", RAW, merged, delta)
        run(out / "phrase-isolation.tsv", "EnglishDeltaTest", "--phrases", merged, delta, PRED)
        folders = [work / "before", work / "after"]
        for folder, words in zip(folders, [RAW, merged]):
            folder.mkdir()
            (folder / "english").symlink_to(words, target_is_directory=True)
        archives = {}
        if args.previous:
            key = public_der(args.pub)
            old = verify(args.previous, key, allow_expired=True)
            new = verify(args.current, key)
            upgrade(old, new)
            for folder, path, catalog in zip(folders, [args.previous, args.current], [old, new]):
                packs = catalog["packs"]
                check({p["code"] for p in packs} == set(CODES) - {"en"}, "expected seven languages")
                flags = [f"-DlanguageVersion.{p['code']}={p['version']}" for p in packs]
                (folder / "v1").symlink_to(path.resolve(), target_is_directory=True)
                with (folder / "pack.log").open("w") as f:
                    for item in packs:
                        code, digest = item["code"], item["sha256"]
                        print(code, item["size"], digest, file=f)
                        archives[folder, code] = (folder / "v1" / (digest + ".plp"), str(item["version"]))
                run(out / f"target-{folder.name}.tsv", "LexiconReplay", folder, build / "audit",
                    args.source / "phrases.tsv", PRED, flags=flags)
                run(out / f"retired-{folder.name}.tsv", "RetiredInputTest", folder,
                    args.source / "retire.tsv", flags=flags)
        else:
            for folder in folders:
                run(out / f"target-{folder.name}.tsv", "LexiconReplay", folder, build / "audit",
                    args.source / "phrases.tsv", PRED, flags=("-DenglishOnly=true",))
        targets(out)
        if args.daily:
            codes = CODES if archives else ("en",)

            def replay(job):
                folder, code = job
                blob, version = archives.get(job, ("-", "1"))
                run(folder / f"{code}.tsv", "DailyReplay", code, RAW / "daily" / args.daily, folder / "english",
                    PRED, ROOT / "android/models/keys.onnx", blob, version)
                print("replayed", args.daily, folder.name, code, flush=True)

            with ThreadPoolExecutor(max_workers=args.jobs) as pool:
                list(pool.map(replay, ((folder, code) for code in codes for folder in folders)))
            daily_stats(out, *folders, codes, args.daily)


if __name__ == "__main__":
    main()
