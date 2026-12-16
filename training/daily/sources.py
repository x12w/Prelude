"""Download only pinned public corpora. Never extract untrusted paths or execute dataset scripts."""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import shutil
import tarfile
import tempfile
import urllib.request

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
SOURCES = {name: (sha, url) for name, sha, url in csv.reader(
    (r for r in (HERE / "sources.tsv").read_text().splitlines() if r and not r.startswith("#")),
    delimiter="\t")}
LOCALES = {s[:2]: s for s in 'zh-CN en-US ja-JP ko-KR es-ES fr-FR de-DE pt-PT ru-RU'.split()}


def verify(path, expected):
    with path.open("rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != expected:
            raise ValueError(f"unexpected snapshot: {path} (do not silently change the split)")


def source(cache, name, fetch=False, manifest=SOURCES):
    sha, url = manifest[name]
    path = cache / name
    if not path.exists() and fetch:
        path.parent.mkdir(exist_ok=True, parents=True)
        with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
            pending = Path(tmp) / path.name
            with urllib.request.urlopen(url, timeout=180) as stream, pending.open("wb") as out:
                shutil.copyfileobj(stream, out, 1 << 20)
            verify(pending, sha)
            os.replace(pending, path)
    verify(path, sha)
    return path


def massive(cache, code):
    locale = LOCALES[code]
    with tarfile.open(source(cache, 'massive.tar.gz'), 'r|gz') as tar:
        for member in tar:
            if member.name != f'1.1/data/{locale}.jsonl':
                continue
            if not member.isfile() or member.size > 40 << 20:
                raise ValueError('unexpected MASSIVE file')
            with tar.extractfile(member) as stream:
                for line in stream:
                    row = json.loads(line)
                    if row["locale"] != locale:
                        raise ValueError('MASSIVE language')
                    split = {"dev": "valid", "train": "train", "test": "test"}[row['partition']]
                    yield split, row['utt']
            return
    raise ValueError('missing MASSIVE locale')


def external(cache, code):
    """Independent informal speech and original (not translated) bilingual chat. Test only."""
    field = {'zh': 'chinese', 'ko': 'korean', 'en': 'english', 'ja': 'japanese'}.get(code)
    if field:
        with source(cache, 'omni.csv').open(encoding='utf-8-sig', newline='') as f:
            for row in csv.DictReader(f):
                if row[field]:
                    yield 'omni', row[field]

    if code in ('en', 'fr'):
        language = 'english' if code == 'en' else 'french'
        dialogues = json.loads(source(cache, 'DiaBLa.json').read_text())['dialogues']
        for conversation in dialogues.values():
            for utterance in conversation['utterances'].values():
                if utterance['language'] == language and utterance['original_text']:
                    yield 'diabla', utterance['original_text']


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('cache', type=Path)
    p.add_argument('--fetch', action='store_true')
    p.add_argument('--only', choices=SOURCES, action='append')
    a = p.parse_args()
    for name in a.only or SOURCES:
        print(source(a.cache, name, a.fetch), "OK", flush=True)
