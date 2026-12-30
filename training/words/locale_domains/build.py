#!/usr/bin/env python3
"""Offline collection builder. Never writes to a release, asset, model, or user store."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import tempfile
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

import chinese
import collision
import evaluation
import tables
from adapter import CODES, HERE, ROOT, check, read, save
from library import LANG, Library, SNAPSHOT, SOURCE_FILES, domain

SUMS = "SHA256SUMS"


def files(root):
    paths = sorted(root.rglob("*"))
    check(not any(p.is_symlink() for p in paths), "linked file in export")
    return [p for p in paths if p.is_file()]


def checksum(root):
    return "".join(f"{domain.digest(p.read_bytes())}  {p.relative_to(root).as_posix()}\n"
                   for p in files(root) if p != root / SUMS)


def ordered_scope(lib, item, row, ids):
    k = row["pack"], row["term"]
    example = {"pack": k[0], "term": k[1], "note": lib.terms[k]["note"], "url": lib.links(*k)[0]}
    return (item["label"] == row["label"] and item["note"] == row["note"] and
            item["example"] == example and item["packs"] == ids and
            all(o in lib.scopes and o.split("-")[0] == item["code"] and o != item["locale"]
                for o in item["optional"]))


def verify(root):
    check((root / SUMS).read_bytes() == checksum(root).encode(), "wrong file list or file digest")
    lib = Library(root / "data")
    doc = json.loads((root / "catalog.json").read_text(encoding="utf-8"))
    counts = doc["counts"]
    check(doc["defaultEnabled"] is False and doc["format"] == "PreludeLocaleDomains"
          and doc["schema"] == 1 and set(doc["languages"]) == LANG.keys(), "version or language")
    check(set(doc["trial"]) == set(CODES), "missing language replay")
    check(counts["records"] == len(lib.terms) and counts["sources"] == len(lib.src)
          and counts["packs"] == len(lib.catalog) and counts["groups"] == len(lib.groups)
          and counts["contrasts"] == len(lib.contrasts) and doc["topics"] == list(lib.topics.values())
          and counts["topics"] == len(lib.topics) and counts["scopes"] == len(lib.scopes), "counts")
    check(not any(p.suffix in (".class", ".bin", ".plp", ".onnx", ".pem", ".jsonl", ".pyc")
                  for p in files(root)), "temporary data in export")
    index = read(root / "词条索引.tsv")
    expected = {(k, w) for k, w in lib.terms}
    check(len(index) == len(expected) and {(x["包ID"], x["词条"]) for x in index} == expected, "term index")
    for key, filename in (("notes", "口语释义"), ("evidence", "公开用例"), ("unique", "去重总表"),
                          ("scopes", "地区分包"), ("naruto", "火影忍者专题"), ("contrasts", "地区用语对照"),
                          ("topics", "同主题查词"), ("contextRecords", "同词不同场景")):
        check(len(read(root / (filename + ".tsv"))) == counts[key], filename)
    if "scenarios" in counts or lib.scenarios:
        grid = read(root / "九语场景对照.tsv")
        cells = read(root / "九语场景出处.tsv")
        check(len(grid) == len(lib.scenarios) == counts["scenarios"], "scenario index")
        check([(r["场景"], r["提示"], *(r[k] for k in LANG.values())) for r in grid] ==
              [(r["intent"], r["guidance"], *(r[k] for k in LANG)) for r in lib.scenarios], "scenario terms")
        by_term = {(r["包ID"], r["词条"]): r for r in index}
        check(cells == [dict(对照场景=r["intent"], **by_term[k, r[c]]) for r in lib.scenarios
                        for c in LANG for k in [c + "-" + r["suffix"]]], "scenario records")
        check(all(r["公开链接1"] == lib.links(r["包ID"], r["词条"])[0] for r in cells), "scenario links")
    if "japanesePairs" in counts or lib.ja_examples:
        pairs = read(root / "日语联想出处.tsv")
        check(len(pairs) == counts["japanesePairs"] and pairs == list(tables.japanese_pairs(lib)),
              "Japanese pair references")
    usage = read(root / "交流场景.tsv")
    source_keys = set(lib.usage)
    check(len(usage) == len(source_keys) == counts["usage"] and
          {(r["包ID"], r["词条"]) for r in usage} == source_keys and
          len({r["交流场景"] for r in usage}) == counts["activities"], "usage index")
    check(counts["notesLinked"] == sum(bool(r["释义"] and r["公开链接1"]) for r in index) and
          counts["contrastsLinked"] == sum(bool(r["词形链接一"] and r["词形链接二"])
                                          for r in read(root / "地区用语对照.tsv")), "source counts")
    for r in [*usage, *index]:
        tip = lib.usage.get((r["包ID"], r["词条"]), {})
        check((r["交流场景"], r["常见对象"], r["用法提示"]) ==
              tuple(tip.get(field, "") for field in ("activity", "audience", "guidance")), "usage fields")
    for collection, attr, group in (("packs", "id", "packs"), ("groups", "id", "groups"),
                                    ("scopes", "locale", "locales")):
        parts = doc[collection]
        check(len(parts) == len(set(g[attr] for g in parts)) == counts[collection], collection)
        seen = set()
        for item in parts:
            name = item[attr]
            if collection == "packs":
                ids = [name]
            elif collection == "groups":
                ids = lib.groups[name]["members"]
            else:
                ids = [k for k, p in lib.catalog.items() if p["locale"] == name]
                row = lib.scopes[name]
                check(ordered_scope(lib, item, row, ids), ("scope data", name))
            code = lib.catalog[ids[0]]["lang"]
            target = root / group / ("" if group == "locales" else code) / (name + ".tsv")
            check(all(item[k] == v for k, v in tables.file_info(root, target).items()), item["file"])
            rows = read(target)
            test = [(p, t["term"]) for p in ids for t in lib.by_pack[p]]
            check([(r["包ID"], r["词条"]) for r in rows] == test, name)
            if collection != "groups":
                seen.update(test)
        check(collection == "groups" or seen == expected, collection)
    zh = domain.verify(root / "zh")
    check(len(zh["packs"]) == doc["zh"]["packs"], "Chinese count")
    meta, content = chinese.check_feed(domain.Lexicons(root / "zh/data"))
    folder = root / "zh/unsigned"
    check((folder / "catalog.tsv").read_bytes() == meta and len(list(folder.iterdir())) == len(content)+1
          and all((folder / k).read_bytes() == v for k, v in content.items()), "Chinese content mismatch")
    for code in CODES:
        stats = doc["trial"][code]
        inv = read(root / "delta" / code / "inventory.tsv")
        pairs = read(root / "delta" / code / "transitions.tsv")
        actual = sum(r["status"].startswith("new") for r in inv)
        qa = root / "qa" / code
        check(actual == stats["new"] and stats["temporary_slots"] == len(read(qa / "temporary_slots.tsv"))
              and stats["base"] + actual - stats["temporary_slots"] == stats["preview"]
              and Counter(x["status"] for x in pairs) == stats["pairs"], code)
        for filename, n in (("en_words.tsv" if code == "en" else "words.tsv", actual),
                            ("en_bigram.tsv" if code == "en" else "phrases.tsv", stats["pairs"]["added"])):
            check((root / "delta" / code / filename).read_bytes().count(b"\n") == n, filename)
        check(sum(int(r["probes"]) for r in read(qa / "metrics.tsv")) == stats["probesWithLayouts"],
              "missing replay")
    return counts


def archive(root, name):
    stamp = tuple(int(n) for n in SNAPSHOT.split("-")) + (0, 0, 0)
    with ZipFile(name, "x", compression=ZIP_DEFLATED, compresslevel=6) as z:
        for p in files(root):
            info = ZipInfo(p.relative_to(root).as_posix(), stamp)
            info.external_attr = 0o100644 << 16
            z.writestr(info, p.read_bytes(), compress_type=ZIP_DEFLATED)
    check_zip(name, root)


def check_zip(path, root):
    with ZipFile(path, "r") as z:
        names = [p.relative_to(root).as_posix() for p in files(root)]
        check(z.namelist() == names and z.testzip() is None, "archive members or CRC")
        for rel in names:
            check(z.read(rel) == (root / rel).read_bytes(), "archive differs: " + rel)


def build(out, cache, jobs, zipped, catalog_weights=False):
    out = out.resolve()
    target = out.parent / (out.name + ".zip")
    check(not out.exists() and (not zipped or not target.exists()), "choose an unused output name")
    check(cache is None or (cache != out and not cache.is_relative_to(out)), "cache inside export")
    check(1 <= jobs <= 8, "jobs must be between 1 and 8")
    lib = Library()
    inputs = [HERE / p for p in SOURCE_FILES] + [chinese.locale_feed.ROOT / "locale_versions.tsv"]
    caps = chinese.locale_feed.ROOT / "locale_weights.tsv"
    if catalog_weights:
        inputs.append(caps)
    frozen = {p: p.read_bytes() for p in inputs}
    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".locale-build-", dir=out.parent) as tmp:
        work = Path(tmp)
        root = work / "dist"
        if cache is None:
            cache = work / "cache"
        if catalog_weights:
            # Replaying the distributed weights keeps unrelated packs byte-for-byte stable.
            weights = chinese.locale_feed.weights(lib)
            (root / "qa/zh").mkdir(parents=True)
            (root / "qa/zh/catalog_weights.tsv").write_bytes(frozen[caps])
        else:
            weights = collision.tune(lib, work / "collisions", cache / "weights", jobs, root / "qa/zh/weights.tsv")
        info, zh = chinese.export(lib, root, work, weights)
        print("Chinese supplement verified", zh, flush=True)
        stats, classes = evaluation.evaluate(lib, work, root)
        chinese.run_test(root / "zh", info, classes, cache / "packages", jobs)
        doc = tables.generate(lib, root, weights)
        doc.update(zh=zh, trial=stats)
        tables.write_json(root / "catalog.json", doc)
        measures = evaluation.overview(root, stats)
        tables.guide(root, doc, measures)
        check(all(p.read_bytes() == data for p, data in frozen.items()), "source changed during build")
        (root / SUMS).write_bytes(checksum(root).encode())
        counts = verify(root)
        if zipped:
            archive(root, work / "export.zip")
        check(not out.exists() and (not zipped or not target.exists()), "output exists")
        root.rename(out)
        if zipped:
            (work / "export.zip").rename(target)
    return counts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--out", type=Path)
    group.add_argument("--verify", type=Path)
    group.add_argument("--check", action="store_true", help="validate all editable TSVs")
    parser.add_argument("--zip", action="store_true", help="create or verify the adjacent .zip")
    parser.add_argument("--catalog-weights", action="store_true",
                        help="replay the existing Chinese catalog weights without global retuning")
    parser.add_argument("--cache", type=Path, help="optional Chinese QA cache outside output")
    parser.add_argument("--jobs", type=int, default=2, help="Chinese JVM workers")
    args = parser.parse_args()
    if args.check:
        lib = Library()
        print(len(lib.catalog), "packs", len(lib.terms), "entries", len(lib.groups), "bundles")
    elif args.verify:
        print(verify(args.verify))
        if args.zip:
            check_zip(args.verify.parent / (args.verify.name + ".zip"), args.verify)
            print("ZIP OK")
    else:
        print(build(args.out, args.cache.resolve() if args.cache else None, args.jobs, args.zip, args.catalog_weights))


if __name__ == "__main__":
    main()
