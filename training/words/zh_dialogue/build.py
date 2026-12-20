#!/usr/bin/env python3
"""Export Chinese dialogue research data to a new directory. No release, model or network writes."""

import argparse
import json
from pathlib import Path
import shutil
import tempfile
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

from common import HERE, ROOT, digest, inventory, require
from evaluation import evaluate
from guide import guide
from materials import EVIDENCE, writing, authored, aggregates, vocab, entry_points, position_pairs
from phonetic import syllables, source_ids, decode
from replay import MODEL

LICENSES = [
    'pypinyin-MIT.txt',
    'phrase-pinyin-data-MIT.txt',
    'jieba-MIT.txt',
    'CDial-GPT-MIT.txt',
    'THUOCL-MIT.txt',
    'CC-BY-4.0.txt',
]


def export(out, work=None):
    forms = inventory()
    keys = dict(syllables(forms))
    info = {'date': '2026-12-19', 'locale': 'zh', 'format': 1}
    aliases, families = writing(out, info, forms, keys)
    authored(out, info, keys)
    counts, web = aggregates(out, info, forms, keys)
    position_pairs(out, info, forms, counts)
    src = work if work else ROOT
    base = source_ids(src / 'data/lexicon.tsv')
    old = decode(src / MODEL, base)
    info['baseline'] = {
        key: digest(src / key) for key in ('data/lexicon.tsv', MODEL, 'prediction/exclusions.txt')
    }
    words = vocab(out, info, forms, keys, base, old, counts, web, aliases, families)
    entry_points(out, info, forms, keys, counts, web, old)
    if work:
        evaluate(work, out, info, forms, keys, base, old, words)
    for file in LICENSES:
        path = out / EVIDENCE / '许可' / file
        path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / 'licenses' / file, path)
    shutil.copyfile(HERE / 'method.md', out / EVIDENCE / '统计口径.md')
    guide(out, info)
    # Include input fingerprints without embedding a local checkout path.
    info['source'] = {
        file.name: digest(file)
        for file in sorted(HERE.iterdir())
        if file.is_file() and file.suffix in ('.py', '.cpp', '.java', '.json', '.tsv', '.txt', '.md')
    }
    (out / 'summary.json').write_text(
        json.dumps(info, ensure_ascii=False, sort_keys=True, indent=2) + '\n', encoding='utf-8'
    )
    checks = ''.join(
        digest(f) + '  ' + f.relative_to(out).as_posix() + '\n'
        for f in sorted(out.rglob('*'))
        if f.is_file()
    )
    (out / 'SHA256SUMS').write_text(checks, encoding='utf-8')
    return info


def pack(folder, archive):
    with ZipFile(archive, 'x', compression=ZIP_DEFLATED, compresslevel=8) as z:
        for f in sorted(folder.rglob('*')):
            if f.is_file():
                zi = ZipInfo(f.relative_to(folder.parent).as_posix(), (2026, 12, 19, 0, 0, 0))
                zi.create_system = 3
                zi.external_attr = 0o100644 << 16
                z.writestr(zi, f.read_bytes(), compress_type=ZIP_DEFLATED, compresslevel=8)
    with ZipFile(archive) as z:
        require(z.testzip() is None, 'bad archive')


def build(target, work=None, archive=False):
    zip_target = target.with_name(target.name + '.zip')
    require(not target.exists() and not target.is_symlink(), 'choose a new output directory')
    require(
        not archive or (not zip_target.exists() and not zip_target.is_symlink()),
        'archive already exists',
    )
    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.dialogue-', dir=target.parent) as d:
        folder = Path(d) / target.name
        scratch = Path(d) / zip_target.name
        folder.mkdir()
        info = export(folder, work)
        if archive:
            pack(folder, scratch)
            scratch.chmod(0o644)
        folder.chmod(0o755)
        for node in folder.rglob('*'):
            node.chmod(0o755 if node.is_dir() else 0o644)
        require(not target.exists(), 'output appeared during export')
        if archive:
            zip_target.hardlink_to(scratch)  # Same parent filesystem, fail on concurrent publication.
        try:
            folder.rename(target)
        except OSError:
            if archive:
                zip_target.unlink()
            raise
    return info


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('target', type=Path)
    cli.add_argument('--replay', type=Path, help='finished replay.py scratch directory')
    cli.add_argument('--archive', action='store_true', help='also create <target>.zip')
    args = cli.parse_args()
    info = build(args.target.absolute(), args.replay.resolve() if args.replay else None, args.archive)
    print(
        args.target,
        info['forms'],
        'forms,',
        info['dialogues'],
        'situations,',
        info['suffixes'],
        'suffix cases',
    )
