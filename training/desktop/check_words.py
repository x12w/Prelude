#!/usr/bin/env python3
"""Compare the native next-word distribution to the original ONNX graph, offline.

Optional development dependencies: numpy and onnxruntime. Only reads the
version-pinned project graph and the public validation or test split.
"""
import argparse
import hashlib
from pathlib import Path
import subprocess

import numpy as np
import onnxruntime as rt

ROOT = Path(__file__).resolve().parents[2]


class Oracle:
    def __init__(self):
        blob = (ROOT / 'prediction/daily-zh.bin').read_bytes()
        pins = {name: sha for sha, name in (row.split() for row in
                (ROOT / 'android/models/prediction.sha256').read_text().splitlines())}
        if hashlib.sha256(blob).hexdigest() != pins['daily-zh.bin']:
            raise ValueError('Unexpected ONNX model version')
        length = int.from_bytes(blob[6:10], 'big')
        self.words = ['', ''] + blob[10:10+length].decode().splitlines()
        self.ids = {w: i for i, w in enumerate(self.words)}
        so = rt.SessionOptions()
        so.intra_op_num_threads = 1
        so.graph_optimization_level = rt.GraphOptimizationLevel.ORT_ENABLE_BASIC
        self.session = rt.InferenceSession(blob[length+26:], so, providers=['CPUExecutionProvider'])

    def encode(self, context):
        chars = []
        for c in context.rstrip()[-64:][::-1]:
            if '一' <= c <= '鿿':
                chars.append(self.ids.get(c, 1))
            elif c in '，,、：:':
                chars.append(1)
            elif c not in ' \t“”‘’「」『』《》':
                break
        if not any(k > 1 for k in chars):
            return []
        suffix = ''
        inputs = [[0, 0, 0]]
        for i, token in enumerate(reversed(chars), 1):
            suffix = (suffix + self.words[token])[-5:] if token > 1 else ''
            term = next((self.ids[suffix[j:]] for j in range(len(suffix))
                         if suffix[j:] in self.ids), token)
            inputs.append([token, term, i])
        return inputs

    def score(self, context):
        inputs = self.encode(context)
        if not inputs:
            return []
        n = len(inputs)
        p = self.session.run(None, {
            'ids': np.array(inputs, dtype=np.int64),
            'mask': np.triu(np.full((n, n), -1.e4, np.float32), 1),
            'choices': np.arange(len(self.words)-2, dtype=np.int64)[None, :],
        })[0][0]
        top = p.argpartition(-32)[-32:]
        return [(self.words[t+2], float(p[t])) for t in top[np.argsort(-p[top])]]


def compare(args):
    graph = Oracle()
    cases = ROOT / 'data/daily' / args.split / 'zh.tsv'
    contexts = [line.split('\t')[4] for line in cases.read_text(encoding='utf-8').splitlines()]
    out = subprocess.run([args.executable, args.assets, '--word-scores'], check=True,
                         input='\n'.join(contexts) + '\n', encoding='utf-8', stdout=subprocess.PIPE)
    rows = out.stdout.splitlines()
    if not contexts or len(rows) != len(contexts):
        raise ValueError('Missing replay results')
    matched = {k: 0 for k in (1, 3, 10)}
    worst, empty = 0., 0
    for ctx, row in zip(contexts, rows):
        actual = {w: float(p) for w, p in (item.rsplit(' ', 1) for item in row.split('\t') if item)}
        expected = graph.score(ctx)
        if not expected and not actual:
            empty += 1
            continue
        for k in matched:
            matched[k] += list(actual)[:k] == [w for w, _ in expected[:k]]
        for word, p in expected:
            if word in actual:
                worst = max(worst, abs(actual[word] - p))
    count = len(rows) - empty
    print(f'{count} contexts, {empty} empty, identical ordered lists {matched}, max shared error {worst:.7f}')
    if not count or matched[3] / count < 0.999 or worst > 0.001:
        raise ValueError('Check the vocabulary and native Transformer arithmetic')


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('assets', type=Path)
    cli.add_argument('--split', choices=['valid', 'test'], default='valid')
    cli.add_argument('--executable', type=Path, default=ROOT / 'engine/target/release/native-eval')
    compare(cli.parse_args())
