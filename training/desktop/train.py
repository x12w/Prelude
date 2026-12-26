#!/usr/bin/env python3
"""Train the five-gram character models on the pinned daily training splits."""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
PHONE = 80  # Smallest loss in nats that keeps a record in the phone model


def sources(folder):
    pins = {name: sha for sha, name in (row.split() for row in
            (ROOT / 'docs/daily-prediction/streams.sha256').read_text().splitlines())}
    files = [folder / 'zh' / name for name in
             ('train.lines', 'general.train.lines', 'daily.train.lines', 'travel.train.lines')]
    vocab = ROOT / 'data/lm/vocab.txt'
    for path in files + [vocab]:
        expected = pins['zh/' + path.name] if path != vocab else (
            'e8bc2e04a66617224e91fc0e2a2880addbe5855b9dc4c877bc6dfef8ef83150a')
        with path.open('rb') as source:
            h = hashlib.sha256()
            for block in iter(lambda: source.read(1 << 20), b''):
                h.update(block)
        if h.hexdigest() != expected:
            raise ValueError(f'Not the expected snapshot: {path}')
    return vocab, files


def train(folder, output, prune=0):
    vocab, files = sources(folder)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        exe = Path(tmp) / ('train.exe' if os.name == 'nt' else 'train')
        model = Path(tmp) / 'desktop.bin'
        subprocess.run(['rustc', '--edition=2021', '-O', HERE / 'train.rs', '-o', exe], check=True)
        subprocess.run([exe, vocab, model, str(prune), *files], check=True)
        print(f'{output}  {model.stat().st_size} bytes  sha256={hashlib.sha256(model.read_bytes()).hexdigest()}')
        os.replace(model, output)


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--streams', type=Path, default=ROOT / 'data/daily/out')
    cli.add_argument('--phone', action='store_true', help='Prune the model for the iOS keyboard')
    cli.add_argument('--output', type=Path)
    args = cli.parse_args()
    output = args.output or ROOT / ('prediction/phone.bin' if args.phone else 'data/desktop.bin')
    train(args.streams.resolve(), output.resolve(), PHONE if args.phone else 0)
