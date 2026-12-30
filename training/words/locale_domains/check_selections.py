"""Verify opt-in selections end to end, without writing to the export."""
import argparse
from collections import defaultdict
from pathlib import Path
from tempfile import TemporaryDirectory

from adapter import check, identity, read
from build import checksum, SUMS
from library import LANG, domain
from select_packs import Selection


def validate(source):
    pick = Selection(source)
    docs = read(source / "data/terms.tsv")
    expected = defaultdict(set)
    for r in docs:
        code = pick.packs[r["id"]]["lang"]
        if r["type"] == "word":
            expected[r["id"]].add(identity(code, r["term"], r["reading"]))
    tested = 0
    for option in [*pick.packs, *pick.groups]:
        expanded = pick.expand([option, option])
        check(len(expanded) == 1, option)
        c, ids = next(iter(expanded.items()))
        direct = set.union(*(expected[k] for k in ids))
        if c == "zh":
            data, version, n, issues = pick.chinese(ids, None, None)
            _, members = domain.parse(data)
            check(not issues and n == len(direct) and version == 1, option)
            check({identity(c, w, py) for w, py, _ in members} == direct, option)
        else:
            inventory, words, transitions, pairs = pick.foreign(c, ids)
            check({identity(c, r[0], r[2]) for r in inventory if r[8] == "所选包"} == direct, option)
            check(all(set(r[7].split()) <= set(ids) for r in inventory), option)
            check(all(set(r["packs"].split()) <= set(ids) for r in transitions), option)
            check({(r[1], r[2], int(r[5])) for r in inventory if r[6].startswith("new")} == set(words), option)
            check(all(r[0] for r in words) and len(pairs) == sum(r["status"] == "added" for r in transitions),
                  option)
        tested += 1
    with TemporaryDirectory() as tmp:
        base = Path(tmp)
        choices = ["bundle-zh-naruto", "zh-naruto-echo", "en-gbcraft", "ja-genshin",
                   "ko-transit", "es-lollat", "fr-qcnum", "de-sbb", "pt-pttech", "ru-kz"]
        dest = base / "chosen"
        info = pick.extract(choices, dest)
        check(set(info["counts"]) == LANG.keys(), "multilingual pick")
        check((dest / SUMS).read_text() == checksum(dest), "selection checksums")
        selected = read(dest / "词条.tsv")
        check(len(selected) == len({(r["包ID"], r["词条"]) for r in selected}), "duplicate selected term")
        check(all(r["包ID"] not in {"en-uscraft", "es-loles", "ja-pokemon"} for r in selected),
              "unselected context")
        check(any(r["词条"] == "我方向键坏了" and r["交流场景"] == "熟人玩笑" and
                  r["常见对象"] and r["用法提示"] for r in selected), "missing conversation context")
        if "japanesePairs" in pick.catalog["counts"]:
            refs = read(dest / "ja/日语联想出处.tsv")
            check({r["包ID"] for r in refs} == {"ja-genshin"} and all(r["公开链接"] for r in refs),
                  "unexpected Japanese references")
        deps = read(dest / "ja/inventory.tsv")
        check(any(r["display"] == "厳選" and r["选取原因"] == "联想引用" and
                  r["原词所属包"] == "ja-pokemon" for r in deps), "missing Japanese continuation")
        check(any(r["词条"] == "dc" and "短针" in r["释义"] for r in selected), "missing British context")
        for ids, out in [(["unknown-option"], base / "unused"), (choices, dest), (choices, source / "invalid")]:
            try:
                pick.extract(ids, out)
            except ValueError:
                continue
            raise AssertionError("unexpected acceptance of invalid selection")
        old = base / "prior.tsv"
        given = ("重炮", "zhong pao", 12)
        old.write_bytes(domain.encode([given], 9))
        combo = base / "selected"
        pick.extract(["zh-uma", "zh-xiangqi"], combo, old)
        check(domain.read_pack(old) == (9, [given]), "changed existing dictionary")
        version, actual = domain.read_pack(combo / "zh/personal.tsv")
        check(version == 10 and given in actual, "prior retention")
        rows = read(combo / "zh/同形异读.tsv")
        check(any(r["词条"] == "重炮" and r["未合入读音"] == "chong pao" for r in rows), "polyphonic report")
    return tested


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    print(validate(parser.parse_args().source), "independent pack and group selections checked")
