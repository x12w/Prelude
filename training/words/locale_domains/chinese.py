"""Export an independent, opt-in Chinese supplement in both existing data formats."""
from types import SimpleNamespace
import subprocess
from library import domain, effective_zh_weight
from adapter import check, save, HERE, ROOT

# library imports domain and puts its directory at the front of sys.path.
import stage_android
import interest_feed
import locale_feed
import qa


def make_source(lib, dest, weights):
    dest.mkdir(parents=True)
    packs = {k: p for k, p in lib.catalog.items() if p["lang"] == "zh"}
    terms = lib.by_lang["zh"]
    ids = {s: "ref-" + s[1:13] for p in packs.values() for s in p["refs"].split()}
    check(len(set(ids.values())) == len(ids), "short hash collision")
    refs = lib.src
    versions = locale_feed.revisions()

    def extras():
        for r in terms:
            if r["type"] != "word":
                w = r["term"]
                reason = "单字" if len(w) == 1 else "长度" if len(w) > 8 and all(
                    "\u4e00" <= c <= "\u9fff" for c in w) else "混写或符号"
                yield (r["id"], w, r["scene"], reason)

    def catalog():
        for k, p in packs.items():
            labels = dict.fromkeys([p["category"], *(x["scene"] for x in lib.by_pack[k])])
            yield (k, p["category"], p["title"], p["usage"], " ".join(labels),
                   " ".join(ids[s] for s in p["refs"].split()), versions.get(k, 1))

    def evidence():
        for (k, w), rows in lib.examples.items():
            if k in packs:
                for e in rows:
                    yield k, w, ids[e["source"]], e["position"], (
                        "原样" if e["match"] == "原样" else "字形或大小写")

    save(dest / "catalog.tsv", "id category title intro tags sources version", catalog())
    save(dest / "terms.tsv", "id word pinyin weight scene tier",
         ((r["id"], r["term"], r["reading"], effective_zh_weight(r, weights), r["scene"], "CBA"[int(r["tier"])-1])
          for r in terms if r["type"] == "word"))
    save(dest / "extras.tsv", "id term scene reason", extras())
    save(dest / "sources.tsv", "id platform scope label url",
         ((v, refs[s]["site"], "口语用例", "公开词形用例", refs[s]["url"]) for s, v in ids.items()))
    save(dest / "evidence.tsv", "id term source matched normalization", evidence())
    # The existing Chinese format expects a citation for every gloss.
    save(dest / "glossary.tsv", "id word note",
         ((r["id"], r["term"], r["note"]) for r in terms if r["note"]
          and (r["id"], r["term"]) in lib.examples))
    save(dest / "bundles.tsv", "id title members",
         ((k, b["title"], " ".join(b["members"])) for k, b in lib.groups.items() if b["lang"] == "zh"))
    return domain.Lexicons(dest)


def check_feed(library):
    data, files = stage_android.compile_feed(library)
    headers = interest_feed.entries(dict(size=len(data), sha256=domain.digest(data), revoked=[]), data)
    check(set(headers) == set(library.catalog), "feed IDs")
    for k, meta in headers.items():
        interest_feed.validate_file(k, meta, files[meta["sha256"] + ".pdi"])
    return data, files


def export(lib, root, work, weights):
    source = make_source(lib, work / "zh-data", weights)
    folder = root / "zh"
    domain.write_catalog(source, folder)
    info = domain.verify(folder)
    data, files = check_feed(source)
    feed = folder / "unsigned"
    feed.mkdir()
    (feed / "catalog.tsv").write_bytes(data)
    for name, value in files.items():
        (feed / name).write_bytes(value)
    previous = domain.Lexicons()
    check(not ((set(source.catalog) | set(source.bundles)) &
               (set(previous.catalog) | set(previous.bundles))), "supplement ID already exists")
    both = SimpleNamespace(**{name: {**getattr(previous, name), **getattr(source, name)}
                              for name in ("catalog", "entries", "notes", "bundles")})
    # Test coexistence, but never export the original dictionaries again.
    joined, contents = check_feed(both)
    stats = dict(**info["counts"], legacyPacks=len(previous.catalog),
                 sharedWords=len({w for k, w in source.meta} & {w for k, w in previous.meta}),
                 jointIndexBytes=len(joined), jointPackBytes=sum(map(len, contents.values())),
                 jointPacks=len(contents), jointWords=sum(map(len, both.entries.values())))
    return info, stats


def run_test(folder, info, classes, cache, jobs):
    cache.mkdir(parents=True, exist_ok=True)
    subprocess.run(["javac", "--release", "8", "-nowarn", "-encoding", "UTF-8",
                    "-cp", qa.JAR, "-d", classes, "-sourcepath", ROOT / "android/src",
                    HERE / "ChineseReplay.java"], check=True)
    subprocess.run(["java", "-cp", str(classes) + ":" + str(qa.JAR), "com.shurufa.ime.ChineseReplay",
                    folder / "unsigned", str(info["counts"]["words"])], check=True)
    records = info["packs"] + info["bundles"]
    evaluation = folder / "evaluation"
    evaluation.mkdir()
    saved, env = qa.batch(records, folder, cache, 250, 15000, jobs)
    qa.summary(evaluation, records, saved, env)
