#!/usr/bin/env python3
"""Reproduce cold-start replays; keep all text and per-row outcomes local."""
import argparse
from collections import Counter
import csv
from hashlib import sha256
import json
from pathlib import Path
import re
import subprocess
import tempfile

from pypinyin import lazy_pinyin

from cases import HERE, ROOT, PRIVATE, NOISE, create, utterances, variants
from cold_cases import generate
from mandarin import dialogues

# https://github.com/scutcyr/CPED/tree/1e4b81c28a123f22387e06664f37e5dc9322380f
CPED_TEST = "a4bcde678438ba1f95224d8e772e40f1f1df7c72f348796b3fafd421c2443a53"

REPLIES_TEST = "f9739fe14e27c54d1e32cc58bcba7689a5fe289901bc245a740206b4d8a2dc39"


def complete_turn(text):
    # Preserve internal clause boundaries. Never join two replies or use a
    # short prefix as the target in this additional whole-turn benchmark.
    text = re.sub(r"[。？?！!…]+$", "", text.strip().replace(" ", ""))
    if (not re.fullmatch("[一-鿿]{3,24}", text) or PRIVATE.search(text) or NOISE.search(text)
            or re.search("我叫|名字叫|手机号|身份证号", text)):
        return None
    return text


def conversations(raw, work, part):
    for msg in dialogues(raw, part):
        yield "lccc", msg
    for source, msg in utterances(raw, work, part):
        if source != "lccc":
            yield source, msg


def cped(path):
    if sha256(path.read_bytes()).hexdigest() != CPED_TEST:
        raise ValueError("expected the pinned CPED test split")
    with path.open(encoding="utf-8-sig", newline="") as f:
        for row in csv.DictReader(f):
            yield "cped", row["Utterance"]


def replies(path):
    # One *typed target* per alternative. Do not infer a response from a
    # partner's text. Never read the negative examples as positive targets.
    if sha256(path.read_bytes()).hexdigest() != REPLIES_TEST:
        raise ValueError("expected the pinned reply test scenarios")
    with path.open(encoding="utf-8") as f:
        for line in f:
            item = json.loads(line)
            if item["split"] != "test" or len(item["alternatives"]) != 3:
                raise ValueError("expected three test responses")
            for answer in item["alternatives"]:
                yield "reply", answer


def write_turns(path, source):
    counts = Counter()
    with path.open("w", encoding="utf-8") as f:
        for name, msg in source:
            word = complete_turn(msg)
            if word:
                for task, context, raw, target in variants(word):
                    if task == "t9_initial":
                        group = name + ("-short" if len(word) <= 6 else "-long")
                        print(group, task, context, raw, target, sep="\t", file=f)
                        counts[group] += 1
    print(path.name, dict(counts), sha256(path.read_bytes()).hexdigest())


def controls(out, split):
    """Regression inputs on a deterministic 1/8 of the held-out long clauses."""
    path = out / f"{split}-controls.tsv"
    counts = Counter()
    with (out / f"{split}-cold.tsv").open(encoding="utf-8") as src, path.open("w", encoding="utf-8") as dest:
        for line in src:
            name, _, _, initials, word = line.rstrip("\n").split("\t")
            if sha256(word.encode()).digest()[0] % 8:
                continue
            for task, ctx, keys, target in variants(word):
                if task in ("full", "mixed", "t9"):
                    print(name, task, ctx, keys, target, sep="\t", file=dest)
                    counts[task] += 1
            for task, ctx, keys, target in (
                    ("t9_context", word[:2], initials[2:], word[2:]),
                    ("t9_locked", "", initials[:2] + "'" + initials[2:], word)):
                print(name, task, ctx, keys, target, sep="\t", file=dest)
                counts[task] += 1
    print(path.name, dict(counts), sha256(path.read_bytes()).hexdigest())


def blends(out, part):
    """Ambiguous numeric inputs. Score separately, never count them as initials or full."""
    path = out / f"{part}-blends.tsv"
    counts = Counter()
    with path.open("w", encoding="utf-8") as dest:
        for split, task in (("chat", "t9_initial"), ("controls", "t9_locked")):
            with (out / f"{part}-{split}.tsv").open(encoding="utf-8") as src:
                for line in src:
                    name, kind, _, _, word = line.rstrip("\n").split("\t")
                    if kind != task:
                        continue
                    py = lazy_pinyin(word)
                    # One final initial, or alternating full/initial syllables.
                    start = sha256(word.encode()).digest()[1] % 2
                    for mode, keys in (
                            ("t9_tail", "".join(py[:-1]) + py[-1][0]),
                            ("t9_blend", "".join(p if i % 2 == start else p[0] for i, p in enumerate(py)))):
                        if len(word) < len(keys) < len("".join(py)):
                            print(name, mode, "", keys, word, sep="\t", file=dest)
                            counts[mode] += 1
    print(path.name, dict(counts), sha256(path.read_bytes()).hexdigest())


def unseen_short(out, streams):
    # Separate out recurring phrases without leaking the test partition to
    # training. Match even inside a longer phrase, across word boundaries.
    candidates = {}
    for split in ("valid", "test"):
        with (out / f"{split}-chat.tsv").open(encoding="utf-8") as f:
            for line in f:
                _, task, _, _, text = line.rstrip("\n").split("\t")
                if task == "t9_initial":
                    candidates.setdefault(text, (split, line))
    paths = [streams / (prefix + "train.lines") for prefix in ("", "general.", "daily.", "travel.")]
    with tempfile.TemporaryDirectory() as tmp:
        exe = Path(tmp) / "overlap"
        src = HERE.parent / "daily/overlap.rs"
        subprocess.run(["rustc", "-O", "--edition=2021", src, "-o", exe], check=True)
        result = subprocess.check_output([exe, "--short", *paths], input="\n".join(candidates), encoding="utf-8")
    seen = set(map(int, result.splitlines()))
    for part in ("valid", "test"):
        lines = [line for i, (split, line) in enumerate(candidates.values()) if split == part and i not in seen]
        path = out / f"{part}-novel.tsv"
        path.write_text("".join(lines), encoding="utf-8")
        print(path.name, len(lines), sha256(path.read_bytes()).hexdigest())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--cped", type=Path)
    parser.add_argument("--replies", type=Path, help="Optional zh_dialogue 接话/test.jsonl")
    parser.add_argument("--raw", type=Path, default=ROOT / "data/daily/raw")
    parser.add_argument("--streams", type=Path, default=ROOT / "data/daily/out/zh")
    args = parser.parse_args()
    out = args.output
    out.mkdir(parents=True)
    create(args.raw, args.streams, out)
    generate(args.raw, args.streams, out)
    unseen_short(out, args.streams)
    for part in ("valid", "test"):
        controls(out, part)
        blends(out, part)
        data = (out / (part + "-cold.tsv")).read_text(encoding="utf-8")
        path = out / (part + "-long.tsv")
        path.write_text(data.replace("\tinitial\t", "\tt9_initial\t"), encoding="utf-8")
        print(path.name, sha256(path.read_bytes()).hexdigest())
        write_turns(out / (part + "-whole.tsv"), conversations(args.raw, args.streams, part))
    if args.cped:
        write_turns(out / "test-cped.tsv", cped(args.cped))
    if args.replies:
        write_turns(out / "test-replies.tsv", replies(args.replies))


if __name__ == "__main__":
    main()
