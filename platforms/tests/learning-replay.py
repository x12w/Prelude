#!/usr/bin/env python3
"""Replay held-out chat through the desktop ABI. Never read a real user profile.

Linux example (from the project root):
  cargo build --manifest-path platforms/Cargo.toml --release --locked --lib
  python3 platforms/tests/learning-replay.py --models /path/to/prepared/data
Add --population everyday to include first choices and an independent control set.
Use --mode trained to approve only these synthetic replay choices and fit a local model.
Use --population reopen --mode all for a disjoint set and a fresh session per pass.
"""
import argparse
import ctypes as c
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
HANDLE, I32, U64, STRING = c.c_void_p, c.c_int32, c.c_uint64, c.c_char_p
PAGE, NEXT_PAGE = 9, 267  # engine/include/prelude.h


class View(c.Structure):
    _fields_ = [("revision", U64)] + [
        (name, I32) for name in "mode punct composing cursor total page highlighted count".split()
    ] + [("draft", STRING), ("commit", STRING), ("words", STRING*PAGE), ("hints", STRING*PAGE)]


class Client:
    def __init__(self, lib, models, directory):
        for name, result, *types in (
            ("load_user", HANDLE, STRING, STRING), ("unload", None, HANDLE),
            ("create", HANDLE, HANDLE, c.c_uint32), ("destroy", None, HANDLE),
            ("option", I32, STRING, STRING, I32), ("reset", None, HANDLE),
            ("command", HANDLE, STRING, STRING, STRING, STRING, STRING), ("free_text", None, HANDLE),
            ("view", I32, HANDLE, c.POINTER(View)), ("key", I32, HANDLE, c.c_uint32, c.c_uint32),
            ("choose", I32, HANDLE, U64, I32), ("acknowledge", I32, HANDLE, U64),
        ):
            f = getattr(lib, "prelude_" + name)
            f.restype, f.argtypes = result, types
            setattr(self, name, f)
        self.folder = os.fsencode(directory)
        self.configure("learn", 1)
        self.configure("clock", 0)
        self.configure("adaptive", 0)
        self.models = os.fsencode(models)
        self.session = None
        self.open_session()

    def open_session(self):
        data = self.load_user(self.models, self.folder)
        if not data:
            raise RuntimeError("A prepared desktop resource directory is required")
        self.session = self.create(data, 0)
        self.unload(data)
        if not self.session:
            raise RuntimeError("Cannot open desktop session")

    def close(self):
        if self.session:
            self.destroy(self.session)
            self.session = None

    def reopen(self):
        before = self.history("list"), self.history("status")
        self.close()
        self.open_session()
        if before != (self.history("list"), self.history("status")):
            raise RuntimeError("History or model changed on reload")

    def configure(self, key, value):
        if self.option(self.folder, key.encode(), value) != value:
            raise RuntimeError("Cannot set " + key)

    def history(self, action, code="", word=""):
        text = self.command(self.folder, ("history." + action).encode(),
                            b"pinyin" if code else b"", code.encode(), word.encode())
        if not text:
            raise RuntimeError("Cannot update temporary history")
        try:
            return c.string_at(text).decode()
        finally:
            self.free_text(text)

    def train(self, picked):
        self.configure("reviewOnly", 1)
        for word, full, _, _ in picked:
            self.history("approve", full, word)
        status = self.history("train").split("\t")
        if list(map(int, status[:2])) != [len(picked)] * 2:
            raise RuntimeError("Incomplete training snapshot")

    def state(self):
        result = View()
        if not self.view(self.session, c.byref(result)):
            raise RuntimeError("Cannot read candidate page")
        return result

    def press(self, key):
        if not self.key(self.session, key, 0):
            raise RuntimeError("Unexpected key passthrough")

    def rank(self, code, target, record=False):
        """Reset the editor and count only an exact, complete commit."""
        self.reset(self.session)
        for key in code.encode("ascii"):
            self.press(key)
        word = target.encode()
        for page in range(2):
            v = self.state()
            for i in range(v.count):
                if v.words[i] != word:
                    continue
                if not self.choose(self.session, v.revision, i):
                    raise RuntimeError("Stale candidate")
                edited = self.state()
                if edited.composing or edited.commit != word:
                    return 0
                if record and not self.acknowledge(self.session, edited.revision):
                    return 0
                return page * PAGE + i + 1
            if page or v.total <= PAGE:
                break
            self.press(NEXT_PAGE)
        return 0


def samples(path):
    rows = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        group, kind, context, key, word = line.split("\t")
        if group.startswith(("daily-", "lccc-")):
            rows.setdefault((group, context, word), {})[kind] = key
    exclusions = (ROOT / "prediction/exclusions.txt").read_text(encoding="utf-8").strip().split("|")

    def order(item):
        group, _, word = item
        return hashlib.sha256((group + word).encode()).digest()

    used = set()
    for group, context, word in sorted(rows, key=order):
        codes = rows[group, context, word]
        if word in used or "mixed" not in codes or any(q in word for q in exclusions):
            continue
        f, i, m = codes["full"], codes["initial"], codes["mixed"]
        if (len(f) <= 40 and len(i) == len(word) and len({f, i, m}) == 3
                and re.fullmatch("[a-z]+", f+i+m) and re.fullmatch("[一-鿿]+", word)):
            used.add(word)
            yield word, f, i, m


def select(ime, bank, everyday, size, *, all_controls=False):
    """With exact-only learning each distinct full code has a clean first lookup."""
    picked, control, used = [], [], set()
    limit = size or (512 if everyday else 384)
    held = size or (640 if everyday else 512)
    # Keep the original 768-code control pool disjoint, including homophones.
    # Report its preselected first 512. The everyday split is independent.
    reserve = held if everyday or size else 768
    attempts = 0
    for item in (reversed(bank) if everyday else bank):
        word, full, _, _ = item
        if full in used:
            continue
        if attempts < limit and (everyday or 2 <= ime.rank(full, word) <= 18):
            rank = ime.rank(full, word, record=True)
            if not everyday or rank:
                attempts += 1
            if not rank:
                continue  # respect privacy exclusions in the real engine
            picked.append(item)
        elif len(control) < reserve:
            control.append(item)
        else:
            continue
        used.add(full)
        if attempts == limit and len(control) == reserve:
            break
    if not picked or not control:
        raise ValueError("Not enough daily/lccc examples for both groups")
    return picked, control if all_controls else control[:held]


def disjoint_bank(lib, models, tmp, bank):
    """Exclude both earlier populations by full code, including the reserved controls."""
    used = set()
    for everyday in (False, True):
        ime = Client(lib, models, tmp / ("daily" if everyday else "corrections"))
        try:
            groups = select(ime, bank, everyday, None, all_controls=True)
            used.update(full for group in groups for _, full, _, _ in group)
        finally:
            ime.close()
    rows = [item for item in bank if item[1] not in used]
    return sorted(rows, key=lambda x: hashlib.sha256(x[1].encode()).digest())


def scores(ime, items):
    ranks = {kind: [] for kind in ("full", "initial", "mixed", "tail")}
    for word, full, initial, mixed in items:
        for name, code in zip(ranks, (full, initial, mixed, full[:-1])):
            if name == "tail" and (len(code) < 3 or code == mixed):
                continue
            ranks[name].append(ime.rank(code, word))
    return ranks


def main():
    args = argparse.ArgumentParser(description=__doc__)
    target = Path(os.environ.get("CARGO_TARGET_DIR", ROOT/"platforms/target"))
    args.add_argument("--library", type=Path, default=target/"release/libprelude_platform.a")
    args.add_argument("--models", required=True, type=Path)
    args.add_argument("--corpus", type=Path, default=ROOT/"data/daily/test/typed.tsv")
    args.add_argument("--population", choices=["corrections", "everyday", "reopen"], default="corrections")
    args.add_argument("--size", type=int, help="smaller sample for a smoke test")
    args.add_argument("--mode", choices=["both", "all", "exact", "adaptive", "trained"], default="both")
    args.add_argument("--digests", action="store_true",
                      help="Include hashes of each ordered sample and its complete rank vector")
    opt = args.parse_args()
    if opt.size is not None and not 1 <= opt.size <= 2048:
        args.error("--size must be between 1 and 2048")
    bank = list(samples(opt.corpus))
    with tempfile.TemporaryDirectory(prefix="prelude-history-") as folder:
        tmp = Path(folder)
        so = opt.library.resolve()
        if so.suffix == ".a":
            so = tmp / "test.so"
            subprocess.run(["cc", "-shared", "-o", so, "-Wl,--whole-archive", opt.library,
                            "-Wl,--no-whole-archive", "-lpthread", "-ldl", "-lm"], check=True)
        lib = c.CDLL(str(so))
        if opt.population == "reopen":
            bank = disjoint_bank(lib, opt.models, tmp, bank)
            opt.size = opt.size or 384
        ime = Client(lib, opt.models, tmp / "profile")
        try:
            groups = select(ime, bank, opt.population != "corrections", opt.size)
            extra = ["sample_sha256", "ranks_sha256"] if opt.digests else []
            print("population mode group spelling n top1 top5 top9 top18", *extra, flush=True)
            modes = {"both": ("exact", "adaptive"),
                     "all": ("exact", "adaptive", "trained")}.get(opt.mode, (opt.mode,))
            baseline = ime.history("list")
            for mode in modes:
                ime.configure("adaptive", int(mode != "exact"))
                if mode == "trained":
                    ime.train(groups[0])
                if opt.population == "reopen":
                    ime.reopen()
                for name, items in zip(("selected", "control"), groups):
                    for kind, ranks in scores(ime, items).items():
                        totals = [sum(0 < r <= k for r in ranks) for k in (1, 5, 9, 18)]
                        # Equal totals can hide different sets of eligible
                        # commits or changes in opposite directions.
                        digests = ([hashlib.sha256(json.dumps(rows).encode()).hexdigest()
                                    for rows in (items, ranks)] if opt.digests else [])
                        print(opt.population, mode, name, kind, len(ranks), *totals, *digests, flush=True)
                if ime.history("list") != baseline:
                    raise RuntimeError("Evaluation modified the selection history")
        finally:
            ime.close()


if __name__ == "__main__":
    main()
