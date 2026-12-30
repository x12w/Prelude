#!/usr/bin/env python3
"""Pick specific editorial packs and their tested vocabulary deltas. Offline only."""
import argparse
from collections import defaultdict
import json
from pathlib import Path
from tempfile import TemporaryDirectory

from adapter import check, identity, read, save, tab
from build import SUMS, checksum, verify
from library import domain
from tables import INDEX, write_json


def restrict(row, ids):
    """Do not report unselected packs as if they were active."""
    names = [x for x in row["packs"].split() if x in ids]
    return dict(row, packs=" ".join(names)) if names else None


class Selection:
    def __init__(self, folder):
        self.folder = folder.resolve()
        verify(self.folder)
        self.catalog = json.loads((self.folder / "catalog.json").read_text(encoding="utf-8"))
        self.packs = {x["id"]: x for x in self.catalog["packs"]}
        self.groups = {x["id"]: x["members"] for x in self.catalog["groups"]}
        self.cache = {}
        self.owners = defaultdict(set)
        for r in read(self.folder / "data/terms.tsv"):
            if r["type"] == "word":
                code = self.packs[r["id"]]["lang"]
                self.owners[code, *identity(code, r["term"], r["reading"])].add(r["id"])

    def expand(self, choices):
        by_code = defaultdict(dict)
        for name in choices:
            check(name in self.packs or name in self.groups, f"Unknown pack or group: {name}")
            for k in self.groups.get(name, [name]):
                by_code[self.packs[k]["lang"]][k] = None
        check(by_code, "select a pack or group")
        return {c: list(ids) for c, ids in by_code.items()}

    def chinese(self, ids, prior, version):
        if "zh" not in self.cache:
            self.cache["zh"] = {}
        files = self.cache["zh"]
        original = domain.read_pack(prior) if prior else None
        readings = defaultdict(dict)
        if original:
            for w, py, _ in original[1]:
                readings[w][py] = "existing"
        source = []
        for k in ids:
            if k not in files:
                files[k] = domain.read_pack(self.folder / "zh/packs" / (k + ".tsv"))[1]
            source.append(files[k])
            for w, py, _ in files[k]:
                readings[w].setdefault(py, k)
        data = domain.combine(source, original, version)
        v, actual = domain.parse(data)
        collisions = [(w, py, options[py], other, owner)
                      for w, py, n in actual for options in [readings[w]]
                      for other, owner in options.items() if other != py]
        return data, v, len(actual), collisions

    def foreign(self, code, ids):
        """Subset the accepted proposals, without re-ranking other regions.

        The Japanese table also uses standalone dictionary words as endpoints.
        A new endpoint can be owned by a different pack. Carry only that word
        and label the dependency instead of including the unrelated pack.
        """
        if code not in self.cache:
            root = self.folder / "delta" / code
            self.cache[code] = read(root / "inventory.tsv"), read(root / "transitions.tsv")
        inventory, links = self.cache[code]
        wanted = set(ids)
        links = [kept for row in links if (kept := restrict(row, wanted))]
        pairs = [(r["left"], r["right"], int(r["weight"])) for r in links if r["status"] == "added"]
        required = defaultdict(set)
        for r in links:
            if r["status"] == "added":
                for side in ("left", "right"):
                    required[r[side]].update(r["packs"].split())
        records, words = [], []
        for r in inventory:
            needed = required.get(r["display"])
            owners = self.owners[code, *identity(code, r["requested"], r["reading"])]
            direct = owners & wanted
            if direct:
                kept = dict(r, packs=" ".join(sorted(direct)))
                reason = "所选包"
            elif needed and (code != "ja" or r["status"] == "new"):
                kept = dict(r, packs=" ".join(sorted(needed)))
                reason = "联想引用" if code == "ja" else "联想成分"
            else:
                continue
            records.append([*kept.values(), reason, r["packs"] if reason == "联想引用" else ""])
            if kept["status"].startswith("new"):
                words.append((r["display"], r["reading"], int(r["weight"])))
        words.sort(key=lambda x: (-x[2], x[0], x[1]))
        check(len(words) == len({w[:2] for w in words}), "duplicate vocabulary delta")
        check(len(pairs) == len({p[:2] for p in pairs}), "duplicate transition delta")
        fresh = {r["display"] for r in inventory if r["status"].startswith("new")}
        check((set(required) & fresh) <= {w[0] for w in words}, "missing phrase component")
        return records, words, links, pairs

    def extract(self, choices, out, prior=None, version=None):
        selected = self.expand(choices)
        check("zh" in selected or (prior is None and version is None), "Chinese file or version needs a zh pack")
        out = out.absolute()
        check(not out.exists() and not out.is_symlink(), "choose a fresh output folder")
        check(not out.resolve().is_relative_to(self.folder), "output would change verified data")
        out.parent.mkdir(parents=True, exist_ok=True)
        report = {"format": "PreludeLocaleSelection", "schema": 1, "snapshot": self.catalog["snapshot"],
                  "defaultEnabled": False, "selected": selected, "counts": {}}
        with TemporaryDirectory(prefix=".select-", dir=out.parent) as tmp:
            work = Path(tmp) / "selection"
            editor = []
            for c, ids in selected.items():
                target = work / c
                target.mkdir(parents=True)
                for k in ids:
                    rows = read(self.folder / self.packs[k]["file"])
                    editor.extend([[r[col] for col in INDEX.split()] for r in rows])
                if c == "zh":
                    data, v, size, collisions = self.chinese(ids, prior, version)
                    (target / "personal.tsv").write_bytes(data)
                    save(target / "同形异读.tsv", "词条 保留读音 来源 未合入读音 另一来源", collisions)
                    report["counts"][c] = dict(words=size, version=v, conflicts=len(collisions))
                    continue
                records, added, links, pairs = self.foreign(c, ids)
                save(target / "inventory.tsv", "requested display reading keys initials weight status packs 选取原因 原词所属包",
                     records)
                save(target / "transitions.tsv", "left right weight status packs", (r.values() for r in links))
                if c == "ja" and "japanesePairs" in self.catalog["counts"]:
                    examples = read(self.folder / "日语联想出处.tsv")
                    rows = [row for row in examples if row["包ID"] in ids]
                    check({(r["上词"], r["下词"]) for r in rows} == {(r["left"], r["right"]) for r in links},
                          "Japanese transition context")
                    save(target / "日语联想出处.tsv", list(examples[0]), (row.values() for row in rows))
                if c == "en":
                    (target / "en_words.tsv").write_bytes(tab((w, n) for w, _, n in added))
                    (target / "en_bigram.tsv").write_bytes(tab(pairs))
                else:
                    (target / "words.tsv").write_bytes(tab(added))
                    (target / "phrases.tsv").write_bytes(tab(pairs))
                trial = self.catalog["trial"][c]
                report["counts"][c] = dict(added=len(added), phrases=len(pairs),
                                           baseVersion=trial["version"], baseSha256=trial["sha256"])
            save(work / "词条.tsv", INDEX, editor)
            report["records"] = len(editor)
            write_json(work / "selection.json", report)
            (work / SUMS).write_bytes(checksum(work).encode())
            check(not out.exists() and not out.is_symlink(), "output exists")
            work.rename(out)
        return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True, help="unpacked locale domain export")
    parser.add_argument("--out", type=Path, required=True, help="an unused directory outside the export")
    parser.add_argument("--existing", type=Path, help="existing Chinese personal TSV to preserve")
    parser.add_argument("--version", type=int, help="optional Chinese personal dictionary version")
    parser.add_argument("ids", nargs="+", help="pack or group IDs, separated by spaces")
    args = parser.parse_args()
    report = Selection(args.source).extract(args.ids, args.out, args.existing, args.version)
    print(json.dumps(report["counts"], ensure_ascii=False))
    if report["counts"].get("zh", {}).get("conflicts"):
        print("中文同一词形有多个读音，请核对 zh/同形异读.tsv。")
    if set(report["counts"]) - {"zh"}:
        print("外语文件为构建增量，沿用全量模拟中的取舍，不能直接导入。")


if __name__ == "__main__":
    main()
