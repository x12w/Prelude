#!/usr/bin/env python3
"""Compile the curated Chinese dictionaries for the two Android builds, offline."""
import sys
from pathlib import Path

from domain import Lexicons, encode, tsv


def stage(destination):
    lib = Lexicons()
    packs = destination / 'packs'
    packs.mkdir(parents=True, exist_ok=False)
    index = []
    for key, item in lib.catalog.items():
        words = lib.entries[key]
        data = encode(words, item['version'])
        (packs / (key + '.tsv')).write_bytes(data)
        body_sha = data.partition(b'\n')[0].split(b'\t')[-1].decode('ascii')
        index.append((key, item['category'], item['title'], item['intro'], ' '.join(item['tags']),
                      item['version'], len(words), body_sha))
    tsv(destination / 'catalog.tsv', ('id', 'category', 'title', 'intro', 'tags', 'version', 'count', 'sha256'), index)
    # A combination is a selection shortcut, not a duplicate vocabulary.
    tsv(destination / 'bundles.tsv', ('id', 'title', 'members'),
        ((k, v['title'], ' '.join(v['members'])) for k, v in lib.bundles.items()))
    tsv(destination / 'glossary.tsv', ('id', 'word', 'note'),
        ((k, w, note) for (k, w), note in lib.notes.items() if (k, w) in lib.meta))


if __name__ == '__main__':
    if len(sys.argv) != 2:
        sys.exit('Usage: stage_android.py NEW_ASSET_FOLDER')
    stage(Path(sys.argv[1]))
