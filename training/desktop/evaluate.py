#!/usr/bin/env python3
"""Compare the native profiles on the existing daily validation/test cases.

Use a fresh Session per example for --keystrokes. No simulated personal data.
All models and generated assets are local. This script never trains on a split.
"""
import argparse
from pathlib import Path
import random
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
PROFILES = ('light', 'wide', 'five', 'words', 'desktop')


def typos(data):
    """Fixed diagnostic on frequent words, separate from the held-out sets."""
    rng = random.Random(978)
    seen = set()
    with (data / 'lexicon.tsv').open(encoding='utf-8') as rows:
        for row in rows:
            word, spelling, count = row.rstrip().split('\t')
            keys = spelling.replace(' ', '')
            if int(count) < 1000 or len(word) < 2 or not 5 <= len(keys) <= 11 or keys in seen:
                continue
            seen.add(keys)
            i = rng.randrange(1, len(keys)-1)
            left, right = keys[:i], keys[i:]
            for mode, edited in [
                ('clean', keys),
                ('swapped', left + right[1] + right[0] + right[2:]),
                ('repeat', left + right[0] + right),
                ('extra', left + chr(rng.randrange(97, 123)) + right),
                ('missing', left + right[1:]),
            ]:
                if edited != keys or mode == 'clean':
                    yield '\t'.join(('synth', mode, '', edited, word))


def cases(split, source, replay):
    folder = ROOT / 'data/daily' / split
    for line in (folder / 'sentence.tsv').read_text(encoding='utf-8').splitlines():
        group, mode, context, keys, target = line.split('\t')
        if source != 'all' and group != source + '-sentence':
            continue
        if not replay or mode == 'full':
            yield line
    if replay:
        return
    for line in (folder / 'zh.tsv').read_text(encoding='utf-8').splitlines():
        group, _, length, _, context, target, keys = line.split('\t')
        if length != 'long' or source not in ('all', group):
            continue
        fields = [('next', '')]
        if keys:
            fields.append(('word', keys))
        if len(keys) >= 2:
            fields.append(('half', keys[:len(keys)//2]))
        for mode, spelling in fields:
            yield '\t'.join((group + '-long', mode, context, spelling, target))


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--executable', type=Path, default=ROOT / 'engine/target/release/native-eval')
    cli.add_argument('--data', type=Path, default=ROOT / 'data')
    cli.add_argument('--split', choices=('valid', 'test'), default='valid')
    cli.add_argument('--source', choices=('all', 'lccc', 'travel', 'daily', 'typos'), default='lccc')
    cli.add_argument('--profiles', choices=PROFILES, nargs='+', default=['light', 'desktop'])
    cli.add_argument('--keystrokes', action='store_true', help='Replay each key for full pinyin sentences')
    args = cli.parse_args()
    if args.source == 'typos':
        if args.keystrokes:
            cli.error('Use --keystrokes with a sentence set')
        rows = typos(args.data)
        name = 'synthetic'
    else:
        rows = cases(args.split, args.source, args.keystrokes)
        name = args.split
    text = '\n'.join(rows) + '\n'
    print(f'{name}  {args.source}  {text.count(chr(10))} cases', flush=True)
    with tempfile.TemporaryDirectory() as tmp:
        directory = Path(tmp)
        for profile in args.profiles:
            print(f'\n[{profile}]', flush=True)
            out = directory / profile
            command = [sys.executable, ROOT / 'platforms/prepare.py', out, '--data', args.data]
            if profile not in ('light', 'wide'):
                command.extend(['--desktop', args.data / 'desktop.bin'])
            if profile == 'five':
                command.append('--no-transformer')
            if profile == 'desktop':
                command.extend(['--spelling', args.data / 'spelling.bin'])
            subprocess.run(command, check=True)
            exe = [args.executable, out, '6' if profile == 'light' else '24']
            if args.keystrokes:
                exe.append('--keystrokes')
            subprocess.run(exe, input=text, encoding='utf-8', check=True)


if __name__ == '__main__':
    main()
