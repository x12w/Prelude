#!/usr/bin/env python3
"""Fit the optional desktop bidirectional keystroke model using training streams only."""
import argparse
import hashlib
import math
import os
from pathlib import Path
import subprocess
import tempfile
import time

import numpy as np
import torch
from torch import nn
import torch.nn.functional as F

from train import HERE, ROOT, sources

DIM, HEAD, VOCAB = 192, 32, 4096
LAYERS = 4


def samples(directory, streams, *, initials=False, balanced=False, whole=False, syllables=False, nine=False):
    vocab, files = sources(streams)
    if nine and (initials or whole or syllables):
        raise ValueError("nine-key samples require an independent encoder")
    if balanced:
        # Every pass uses further deterministic crops from the same TRAIN
        # split. Shorter conversational sources are otherwise <1% of rows.
        repeat = (1, 5, 12, 12) if whole else (1, 6, 24, 24)
        files = [path for path, times in zip(files, repeat) for _ in range(times)]
    lexicon = ROOT / 'data/lexicon.tsv'
    pins = {name: sha for sha, name in (row.split() for row in
            (ROOT / 'android/models/prediction.sha256').read_text().splitlines())}
    if hashlib.sha256(lexicon.read_bytes()).hexdigest() != pins['lexicon.tsv']:
        raise ValueError('Unexpected lexicon version')
    exe = directory / ('samples.exe' if os.name == 'nt' else 'samples')
    subprocess.run(['rustc', '-O', '--edition=2021', HERE / 'samples.rs', '-o', exe], check=True)
    flags = ['--syllables'] if syllables else ['--whole'] if whole else ['--initials'] if initials else []
    if nine:
        flags = ["--nine"]
    subprocess.run([exe, directory, vocab, lexicon, *flags, *files], check=True)


class Layer(nn.Module):
    def __init__(self):
        super().__init__()
        self.norm = nn.LayerNorm(DIM)
        self.ffnorm = nn.LayerNorm(DIM)
        self.qkv = nn.Linear(DIM, DIM * 3, bias=False)
        self.out = nn.Linear(DIM, DIM, bias=False)
        self.up = nn.Linear(DIM, DIM * 3)
        self.down = nn.Linear(DIM * 3, DIM)

    def forward(self, x, mask, cos, sin):
        b, n, _ = x.shape
        q, k, v = self.qkv(self.norm(x)).view(b, n, 3, DIM // HEAD, HEAD).permute(2, 0, 3, 1, 4)

        def rotate(h):
            a, b = h.chunk(2, dim=-1)
            return torch.cat([a * cos - b * sin, b * cos + a * sin], dim=-1)

        h = F.scaled_dot_product_attention(rotate(q), rotate(k), v, attn_mask=mask)
        x = x + self.out(h.transpose(1, 2).reshape(b, n, DIM))
        return x + self.down(F.gelu(self.up(self.ffnorm(x)), approximate='tanh'))


class Spelling(nn.Module):
    def __init__(self):
        super().__init__()
        angle = torch.arange(65)[:, None] / 10000. ** (torch.arange(0, HEAD, 2) / HEAD)
        self.register_buffer('cos', angle.cos())
        self.register_buffer('sin', angle.sin())
        self.emb = nn.Embedding(VOCAB + 26, DIM)
        self.bias = nn.Parameter(torch.zeros(VOCAB))
        self.layers = nn.ModuleList(Layer() for _ in range(LAYERS))
        self.norm = nn.LayerNorm(DIM)
        nn.init.normal_(self.emb.weight, std=0.035)

    def forward(self, ids):
        x = self.emb(ids) * math.sqrt(DIM)
        n = x.shape[1]
        mask = (ids != 0)[:, None, None, :]
        dtype = torch.bfloat16 if x.is_cuda else x.dtype
        cos, sin = self.cos[:n].to(dtype), self.sin[:n].to(dtype)
        for layer in self.layers:
            x = layer(x, mask, cos, sin)
        return F.linear(self.norm(x), self.emb.weight[:VOCAB], self.bias)


@torch.no_grad()
def export(model, labels, dest):
    """Write the same row-wise int8 projection layout as the word network."""
    assert len(labels) == (VOCAB - 1) * 2
    dest.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
        path = Path(tmp) / dest.name
        with path.open('wb') as out:
            def write(v):
                out.write(v.detach().cpu().numpy().astype('<f4').tobytes())

            def norm(m):
                write(m.weight)
                write(m.bias)

            def matrix(m):
                x = m.weight.float()
                scale = x.abs().amax(dim=1).clamp_min(1e-9) / 127.
                out.write((x / scale[:, None]).round().to(torch.int8).cpu().numpy().tobytes())
                write(scale)
                if getattr(m, 'bias', None) is not None:
                    write(m.bias)

            out.write(b'PSP1' + labels)
            write(model.bias)
            matrix(model.emb)
            for layer in model.layers:
                norm(layer.norm)
                norm(layer.ffnorm)
                for m in (layer.qkv, layer.out, layer.up, layer.down):
                    matrix(m)
            norm(model.norm)
            write(model.cos)
            write(model.sin)
        path.replace(dest)
    print(f'{dest}  {dest.stat().st_size} bytes  sha256={hashlib.sha256(dest.read_bytes()).hexdigest()}', flush=True)


def train(folder, dest, device='cuda', steps=None, tokens=6144, save=None):
    torch.manual_seed(121641)
    rng = np.random.default_rng(121641)
    cuda = device == 'cuda'
    model = Spelling().to(device)
    optimizer = torch.optim.AdamW(model.parameters(), lr=0.001, betas=(0.9, 0.98),
                                  weight_decay=0.05, fused=cuda)
    labels = (folder / 'labels').read_bytes()
    corpus = [np.memmap(folder / f'{i}.bin', dtype='<i2', mode='r').reshape(-1, 8*i, 2)
              for i in range(1, 9)]
    # One shuffled pass. Keep only the current minibatch on the device.
    batches = []
    for b, data in enumerate(corpus):
        rows = tokens // data.shape[1]
        order = rng.permutation(len(data))
        batches.extend((b, order[i:i+rows]) for i in range(0, len(data)-rows+1, rows))
    rng.shuffle(batches)
    steps = min(steps or len(batches), len(batches))
    print(f'{sum(p.numel() for p in model.parameters()):,} parameters, {steps*tokens:,} positions', flush=True)
    begin = time.monotonic()
    total = torch.zeros((), device=device)
    for i, (bin_id, rows) in enumerate(batches[:steps], 1):
        # Padding uses -1 as the loss mask. Class 0 is a continuation key.
        pairs = torch.from_numpy(corpus[bin_id][rows]).to(device).long()
        ids, target = pairs.unbind(-1)
        lr = 0.0018 * min(1., i/700) * (0.55 + 0.45 * math.cos(math.pi*i/steps))
        optimizer.param_groups[0]['lr'] = lr
        optimizer.zero_grad(set_to_none=True)
        with torch.autocast(device_type=device, dtype=torch.bfloat16, enabled=cuda):
            logits = model(ids)
            loss = F.cross_entropy(logits.view(-1, VOCAB), target.reshape(-1), ignore_index=-1)
        loss.backward()
        nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        optimizer.step()
        total += loss.detach()
        if i % 250 == 0 or i in (1, 50, steps):
            elapsed = time.monotonic() - begin
            print(f'{i}/{steps}  {elapsed:.1f}s  {i*tokens/elapsed:,.0f} keys/s  '
                  f'loss={loss.item():.4f}  mean={total.item()/i:.4f}', flush=True)
        if (save and i % save == 0) or i == steps:
            export(model, labels, dest)


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--streams', type=Path, default=ROOT / 'data/daily/out')
    cli.add_argument('--output', type=Path, default=ROOT / 'data/spelling.bin')
    cli.add_argument('--device', choices=('cuda', 'cpu'), default='cuda')
    cli.add_argument('--steps', type=int, help='Stop early for a smoke test')
    args = cli.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        samples(Path(tmp), args.streams)
        train(Path(tmp), args.output, args.device, args.steps)
