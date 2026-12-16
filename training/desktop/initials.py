#!/usr/bin/env python3
"""Train the aligned initials model. Only the four pinned training streams are read.

The bidirectional encoder sees letters, never the answers. A second, causal
head adds a correction based on the last two *decoded* characters. The
auxiliary independent-character loss keeps a small shortlist useful enough
that we can run the causal head on that shortlist at inference.
"""
import argparse
import math
from pathlib import Path
import tempfile
import time

import numpy as np
import torch
from torch import nn
import torch.nn.functional as F

from spelling import DIM, Layer, ROOT, Spelling, VOCAB, samples

DEPTH = 6
HIDDEN = 128
SEED = 161224


class Aligned(Spelling):
    def __init__(self):
        super().__init__()
        self.layers.extend(Layer() for _ in range(DEPTH - len(self.layers)))
        self.condition = nn.Linear(DIM, HIDDEN)
        self.recent = nn.Embedding(VOCAB, HIDDEN, padding_idx=0)
        self.older = nn.Embedding(VOCAB, HIDDEN, padding_idx=0)
        for matrix in (self.recent.weight, self.older.weight):
            nn.init.normal_(matrix[1:], std=0.16)
        self.choices = nn.Linear(HIDDEN, VOCAB, bias=False)

    def encode(self, ids):
        x = self.emb(ids) * math.sqrt(DIM)
        n = x.shape[1]
        mask = (ids != 0)[:, None, None, :]
        dtype = torch.bfloat16 if x.is_cuda else x.dtype
        cos, sin = self.cos[:n].to(dtype), self.sin[:n].to(dtype)
        for layer in self.layers:
            x = layer(x, mask, cos, sin)
        x = self.norm(x)
        return F.linear(x, self.emb.weight[:VOCAB], self.bias), self.condition(x)

    def forward(self, ids, target):
        logits, state = self.encode(ids)
        # The left context, if any, is already visible in the encoder.
        # Do not make the trigram head depend on it as well.
        past = F.pad(target.clamp_min(0), (2, 0))
        state = state + self.recent(past[:, 1:-1]) + self.older(past[:, :-2])
        refined = logits + self.choices(F.relu(state))

        def loss(scores):
            return F.cross_entropy(scores.reshape(-1, VOCAB), target.reshape(-1), ignore_index=-1)
        return loss(refined) + .36 * loss(logits)


def train(folder, dest, device, epochs=4, tokens=6144, steps=None, save=0, adapt=None,
          whole=False, stop_after=None):
    torch.manual_seed(SEED)
    rng = np.random.default_rng(SEED + (2 if whole else int(bool(adapt))))
    cuda = device == 'cuda'
    model = Aligned().to(device)
    opt = torch.optim.AdamW(model.parameters(), lr=.001, betas=(.9, .98), weight_decay=.05, fused=cuda)
    labels = (folder / 'labels').read_bytes()
    if len(labels) != (VOCAB - 1)*2:
        raise ValueError('wrong alphabet')
    if adapt:
        start = torch.load(adapt, map_location='cpu', weights_only=True)
        if start['labels'] != labels:
            raise ValueError('different character order')
        model.load_state_dict(start['weights'])
    corpus = [np.memmap(folder / f'{i}.bin', dtype='<i2', mode='r').reshape(-1, 8*i, 2)
              for i in range(1, 5)]
    rows = [tokens // x.shape[1] for x in corpus]
    per = sum(len(data)//n for n, data in zip(rows, corpus))
    if per <= 0 or epochs < 1 or steps is not None and not 1 <= steps <= epochs*per:
        raise ValueError('empty corpus or invalid step count')
    steps = steps or epochs*per
    end = steps if stop_after is None else stop_after
    if not 1 <= end <= steps:
        raise ValueError('invalid early stop')
    print(f'{sum(p.numel() for p in model.parameters()):,} parameters, {steps*tokens:,} positions, '
          f'{per} steps per epoch', flush=True)
    begin = time.monotonic()
    count = 0
    total = torch.zeros((), device=device)
    dest.parent.mkdir(parents=True, exist_ok=True)
    for epoch in range(epochs):
        batches = []
        for b, data in enumerate(corpus):
            n = rows[b]
            order = rng.permutation(len(data))
            batches.extend((b, order[i:i+n]) for i in range(0, len(data)-n+1, n))
        rng.shuffle(batches)
        for b, batch in batches:
            count += 1
            ids, target = torch.from_numpy(corpus[b][batch]).to(device).long().unbind(-1)
            peak = .0004 if whole else .0007 if adapt else .0016
            lr = peak * min(1., count/1000) * (.55 + .45*math.cos(math.pi*count/steps))
            opt.param_groups[0]['lr'] = lr
            opt.zero_grad(set_to_none=True)
            with torch.autocast(device_type=device, dtype=torch.bfloat16, enabled=cuda):
                loss = model(ids, target)
            loss.backward()
            nn.utils.clip_grad_norm_(model.parameters(), 1.)
            opt.step()
            total += loss.detach()
            if count % 500 == 0 or count in (1, 50, steps):
                elapsed = time.monotonic() - begin
                print(f'{count}/{steps}  {elapsed:.1f}s  {count*tokens/elapsed:,.0f} keys/s  '
                      f'loss={loss.item():.4f}  mean={total.item()/count:.4f}', flush=True)
            if count % per == 0 or count == end or (save and count % save == 0):
                name = dest if count == end else dest.with_suffix(f'.{count}.pt')
                temp = name.with_suffix('.tmp')
                weights = model.state_dict()
                if whole and count == end:
                    # Blend at export time so the device needs one forward
                    # pass and retains short and contextual spelling skills.
                    weights = {k: start['weights'][k].lerp(v.cpu(), .75) for k, v in weights.items()}
                torch.save(dict(labels=labels, weights=weights, steps=count), temp)
                temp.replace(name)
            if count == end:
                return


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--streams', type=Path, default=ROOT / 'data/daily/out')
    parser.add_argument('--device', choices=('cuda', 'cpu'), default='cuda')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--steps', type=int)
    parser.add_argument('--epochs', type=int, default=4)
    parser.add_argument('--save', type=int, default=0)
    parser.add_argument('--adapt', type=Path, help='start a balanced fine-tuning run from a trained checkpoint')
    parser.add_argument('--whole', action='store_true', help='final pass with whole first clauses and weight averaging')
    parser.add_argument('--stop-after', type=int, help='save early while retaining the original LR schedule')
    args = parser.parse_args()
    if args.whole and not args.adapt:
        parser.error('--whole requires --adapt')
    with tempfile.TemporaryDirectory() as tmp:
        samples(Path(tmp), args.streams, initials=True, balanced=bool(args.adapt), whole=args.whole)
        train(Path(tmp), args.output, args.device, args.epochs, steps=args.steps, save=args.save,
              adapt=args.adapt, whole=args.whole, stop_after=args.stop_after)
