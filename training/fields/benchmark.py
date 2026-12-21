"""Prepare offline replays for PredictionEval. Never read these cases in fit.py."""
import argparse
import csv
import json
import sys
from pathlib import Path


def rows(path):
    with path.open(encoding="utf-8") as f:
        yield from csv.DictReader(f, delimiter="\t")


MODES = {"全拼": "full", "首字母": "initial", "九键全拼": "t9_full", "九键首字母": "t9_initial",
         "首全后简": "mixed", "直接续写": "next"}


def readings(root):
    # Read the spellings from the research tables, including polyphonic words.
    phonetic = {}
    for section in ["01-行业场景", "02-日常与网聊"]:
        for r in rows(root / section / "用法明细.tsv"):
            phonetic[r["写法"]] = r["普通话拼音"].split()
    return phonetic


def scene_cases(root, split):
    phonetic = readings(root)
    path = root / "06-预测研究" / "场景续写" / (split + ".jsonl")
    for line in path.read_text(encoding="utf-8").splitlines():
        r = json.loads(line)
        word, left, tail = r["text"], r["prefix"], r["continuation"]
        yield "scene-" + split, "next", left, "", tail
        py = phonetic[word]
        assert len(py) == len(word) and word == left + tail
        for typ, ctx, target, syllables in [("cold", "", word, py),
                                            ("context", left, tail, py[len(left):])]:
            full = "".join(syllables)
            abbr = "".join(x[0] for x in syllables)
            for key, code in (("full", full), ("initial", abbr), ("mixed", syllables[0] + abbr[1:]),
                              ("t9_full", full), ("t9_initial", abbr)):
                yield f"{typ}-{split}", key, ctx, code, target


def partial_cases(root):
    """Diagnostic only. A prompt has to be independently typeable before it can be continued."""
    phonetic = readings(root)
    seen = set()
    train = root / "06-预测研究" / "场景续写" / "train.jsonl"
    for line in train.read_text(encoding="utf-8").splitlines():
        item = json.loads(line)
        prompt = item["prefix"]
        if len(prompt) >= 3 and prompt not in seen:
            seen.add(prompt)
            code = "".join(phonetic[item["text"]][:len(prompt)])
            yield "scene-prompt", "full", "", code, prompt
    for dataset, task, _, _, word in diagnostics(root):
        if dataset == "coverage" and task == "full" and len(word) >= 4:
            yield "one-left", "next", word[:-1], "", word[-1]


def diagnostics(root):
    # Known materials and collision controls. These are NOT held-out accuracy.
    replay = root / "09-引擎回放"
    groups = {"目标": "coverage", "常用对照": "common", "同码对照": "collision",
              "暂缓": "withheld", "另组同码": "other-code", "包内前两字": "first-two"}
    for table in ("词包回放逐项.tsv", "续写和另组回放逐项.tsv"):
        for r in rows(replay / table):
            if r["分包"] == "all" and r["用途"] in groups:
                yield groups[r["用途"]], MODES[r["模式"]], r["上文"], r["实际按键"], r["目标"]
    for r in rows(replay / "同码语境逐项.tsv"):
        yield "homophones", MODES[r["模式"]], r["上文"], r["键码"], r["目标"]
    for r in rows(root / "06-预测研究" / "训练相邻对照.tsv"):
        group = "pair-chat" if r["参考场景"] == "完整分句" else "pair-work"
        yield group, "next", r["左段"], "", r["右段"]
    for path, label in (("训练搭配续写缺口.tsv", "pair-gaps"), ("整句能打出但续写未中.tsv", "public-gaps")):
        for r in rows(replay / path):
            yield label, "next", r["上文"], "", r["目标"]


def natural_cases(folder, split):
    # No selection by prediction or lexicon membership. Evaluate a single
    # token and the rest of a short clause separately; both are useful.
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from dialogue.benchmarks import fragments, running_words, word_endings
    yield from running_words(folder, split)
    yield from word_endings(folder, split)
    for name, _, left, _, tail in fragments(folder, split):
        yield name, "phrase_end", left, "", tail


def input_cases(folder, name):
    """Keep the published daily cases intact, plus context-free sentence replays."""
    with (folder / (name + ".tsv")).open(encoding="utf-8") as f:
        for line in f:
            source, task, left, code, word = line.rstrip("\n").split("\t")
            yield source, task, left, code, word
            if name == "sentence" and task in ("full", "t9_full", "initial"):
                yield source + "-cold", task, "", code, word
                if task == "initial":
                    yield source + "-cold", "t9_initial", "", code, word


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("root", type=Path)
    cli.add_argument("out", type=Path)
    cli.add_argument("--streams", type=Path, help="optional pinned daily/out/zh folder")
    cli.add_argument("--daily", type=Path, help="optional daily/test folder with fixed input cases")
    args = cli.parse_args()
    if args.daily and args.out.resolve() == args.daily.resolve():
        cli.error("use a separate output directory for the augmented sentence cases")
    args.out.mkdir(exist_ok=True, parents=True)
    tasks = [("diagnostics", diagnostics(args.root)), ("partial", partial_cases(args.root))]
    tasks.extend((s, scene_cases(args.root, s)) for s in ("train", "dev", "test"))
    if args.streams:
        tasks.extend(("natural-" + s, natural_cases(args.streams, s)) for s in ("valid", "test"))
    if args.daily:
        tasks.extend((s, input_cases(args.daily, s)) for s in ("typed", "mistakes", "sentence"))
    for name, cases in tasks:
        with (args.out / (name + ".tsv")).open("w", encoding="utf-8") as out:
            for row in cases:
                print(*row, sep="\t", file=out)


if __name__ == "__main__":
    main()
