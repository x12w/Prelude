#!/usr/bin/env python3
"""Exercise the installed CLI protocol with actual data in a disposable profile."""
from hashlib import sha256
import os
from pathlib import Path
import subprocess
import sys
import tempfile

EXAMPLES = Path(__file__).resolve().parents[2] / "extensions/examples"
FILES = {
    "sentence": "sentence.bin", "exact": "exact-zh.bin", "pinyin": "pinyin.bin",
    "wubi": "wubi.tsv", "words": "words.bin", "spelling": "spelling.bin",
    "links": "links.tsv", "dialogue": "dialogue-zh.bin", "fields": "fields-zh.bin",
    "continuation": "dialogue-next.bin", "classics": "classics.bin", "rare": "rare.tsv",
}


def check(cli, assets, home):
    env = dict(os.environ, HOME=home, XDG_DATA_HOME=home, LOCALAPPDATA=home)

    # Installed Linux entry and private build targets, respectively.
    command = [cli, "settings"] if cli.name == "prelude" else [cli]

    def run(*args, reject=False):
        result = subprocess.run([*command, *args], env=env, capture_output=True, encoding="utf-8", timeout=90)
        if (result.returncode != 0) != reject or result.returncode < 0:
            raise AssertionError((args, result.returncode, result.stderr, result.stdout))
        return result.stdout

    def catalog():
        rows = run("prediction", "catalog").splitlines()
        assert len(rows) == len(FILES)
        return {key: digest for key, title, fmt, digest in (r.split("\t") for r in rows) if title and fmt}

    assert catalog() == dict.fromkeys(FILES, "-")
    for example in sorted(EXAMPLES.glob("*.tsv")):
        source = example.read_text(encoding="utf-8")
        kind = {"PreludeLayout1": "layout", "PreludeStyle1": "style"}[source.split("\t")[0]]
        before = run("extension", kind, "list")
        header = source.splitlines()[0].split("\t")[1:]
        info = run("extension", kind, "check", example).rstrip("\n").split("\t")
        assert info == [*header, sha256(source.encode()).hexdigest()]
        assert run("extension", kind, "list") == before
        run("extension", kind, "install", example)
        assert run("extension", kind, "active") == source
    style = run("extension", "style", "active")
    assert style and run("extension", "layout", "active")
    run("extension", "layout", "pause")
    assert not run("extension", "layout", "active")
    assert run("extension", "style", "active") == style
    run("extension", "layout", "activate", "qwertz")
    run("extension", "style", "install", EXAMPLES / "qwertz.tsv", reject=True)

    expected = {}
    for key, filename in FILES.items():
        source = assets / filename
        if key in ("words", "spelling") and not source.exists():
            continue  # WX01 and builds without the spelling model
        run("prediction", "set", key, source, assets)
        expected[key] = sha256(source.read_bytes()).hexdigest()
    assert dict(row.split("\t") for row in run("prediction", "parts").splitlines()) == expected
    assert catalog() == {**dict.fromkeys(FILES, "-"), **expected}
    saved = run("prediction", "status")
    run("prediction", "set", "exact", assets / "links.tsv", assets, reject=True)
    assert run("prediction", "status") == saved
    run("prediction", "unset", "exact", assets)
    assert catalog() == {**dict.fromkeys(FILES, "-"), **expected, "exact": "-"}
    run("prediction", "install", assets)
    assert not run("prediction", "parts")
    assert run("prediction", "status").strip() != "prediction bundled"
    run("prediction", "restore")
    assert run("prediction", "status").strip() == "prediction bundled"
    assert run("extension", "style", "active") == style
    assert run("extension", "layout", "active").startswith("PreludeLayout1\tqwertz\t")
    print(f"Verified {len(expected)} prediction files and both independent keyboard catalogues.")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="prelude extensions ") as root:
        check(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve(), str(Path(root).resolve()))
