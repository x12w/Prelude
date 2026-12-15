#!/usr/bin/env python3
"""Train two separate autoregressive Transformers. Export only fixed-shape int16 tensors."""
import argparse
import json
import math
import struct
from pathlib import Path

import numpy as np
import torch
from torch import nn

SEED = 982311
HEADS = 4


class Next(nn.Module):
    """Only the last causal query is needed when training one next-token label per context."""
    def __init__(self, size, width, window):
        super().__init__()
        self.size, self.width, self.window = size, width, window
        self.embed = nn.Embedding(size, width)
        self.pos = nn.Parameter(torch.randn(window, width) * .2)
        self.query = nn.Linear(width, width)
        self.key = nn.Linear(width, width)
        self.value = nn.Linear(width, width)
        self.out = nn.Linear(width, width)
        self.norm = nn.LayerNorm(width)
        self.hidden = nn.Linear(width, 2 * width)
        self.back = nn.Linear(2 * width, width)
        self.final = nn.LayerNorm(width)
        self.head = nn.Linear(width, size - 2)
        self.drop = nn.Dropout(.1)

    def forward(self, ids):
        n, d = self.window, self.width // HEADS
        x = self.embed(ids) + self.pos
        q = self.query(x[:, -1]).reshape(-1, 1, HEADS, d)
        k = self.key(x).reshape(-1, n, HEADS, d)
        v = self.value(x).reshape(-1, n, HEADS, d)
        attn = ((q * k).sum(-1) / math.sqrt(d)).softmax(1)
        z = (v * attn.unsqueeze(-1)).sum(1).reshape(-1, self.width)
        y = self.norm(x[:, -1] + self.drop(self.out(z)))
        y = self.final(y + self.drop(self.back(torch.relu(self.hidden(y)))))
        return self.head(y)

    def tensors(self):
        yield self.embed.weight
        yield self.pos
        for block in [self.query, self.key, self.value, self.out, self.norm,
                      self.hidden, self.back, self.final, self.head]:
            yield block.weight
            yield block.bias

    @torch.no_grad()
    def export(self, target):
        with target.open('wb') as stream:
            stream.write(struct.pack(">4siiii", b'PLT1', self.size, self.width, self.window, HEADS))
            for parameter in self.tensors():
                a = parameter.detach().numpy()
                scale = max(float(abs(a).max()), 1e-8) / 32760
                v = np.rint(a / scale).astype(">i2")
                stream.write(struct.pack(">f", scale))
                stream.write(v.tobytes())
                # All metrics and reference vectors include quantization error.
                parameter.copy_(torch.tensor(v.astype(np.float32) * np.float32(scale)))


class Corpus:
    def __init__(self, file, net):
        seq = np.fromfile(file, dtype='u1' if net.width == 32 else '<u2')
        self.data = np.pad(seq, (net.window, 0))
        self.data[self.data >= net.size] = 1
        self.steps = np.arange(1, net.window + 1)
        self.all = int((self.data > 0).sum())
        self.idx = np.flatnonzero(self.data > 1)

    def batch(self, positions):
        # Looking backwards, discard all tokens from before the start-of-sentence marker.
        x = self.data[positions[:, None] - self.steps].astype(np.int64)
        x[np.logical_or.accumulate(x == 0, axis=1)] = 0
        return torch.from_numpy(x[:, ::-1].copy()), torch.from_numpy(self.data[positions].astype(np.int64) - 2)


@torch.no_grad()
def evaluate(net, corpus, reference, limit=40000):
    net.eval()
    hits = np.zeros(3, dtype=np.int64)
    idx = corpus.idx
    if len(idx) > limit:
        idx = np.random.default_rng(SEED + 17).choice(idx, limit, replace=False)
    for begin in range(0, len(idx), 256):
        x, y = corpus.batch(idx[begin:begin+256])
        p = net(x).topk(5).indices
        m = p.eq(y.view(-1, 1))
        hits += [y.eq(reference).sum().item(), m[:, 0].sum().item(), m.sum().item()]
    return dict(n=len(idx), eligible=len(corpus.idx), positions=corpus.all,
                popular=int(hits[0]), top1=int(hits[1]), top5=int(hits[2]))


def train(work, kind, steps=None, korean_chat=False):
    torch.manual_seed(SEED)
    torch.set_num_threads(1)
    torch.use_deterministic_algorithms(True)
    rng = np.random.default_rng(SEED)
    keys = kind == "keys"
    if korean_chat and work.name != 'ko':
        raise ValueError('Korean revision requires a ko directory from korean.py')
    pack = work / "pack"
    net = (Next(2 + len((pack / 'alphabet.txt').read_text()), 32, 16) if keys
           else Next(4096 if korean_chat else 3072, 48, 8))
    data = Corpus(work / f'train.{kind}', net)
    dev = Corpus(work / f'valid.{kind}', net)
    chat = Corpus(work / f'chat.valid.{kind}', net) if korean_chat else None
    ref = int(np.bincount(data.data[data.idx]).argmax()) - 2
    optimizer = torch.optim.AdamW(net.parameters(), lr=.003, weight_decay=.02)
    loss_fn = nn.CrossEntropyLoss()
    # Chosen on the development split. Keep separate stopping points for the word
    # and key models: more training of one does not necessarily help the other.
    default = 48000 if work.name in ("ja", "ko") else 60000
    if not keys:
        default = {"ko": 24000, "fr": 30000}.get(work.name, default)
    if korean_chat:
        default = 120000 if keys else 48000
    steps = steps or default
    batch = 192
    best = -1
    for step in range(steps):
        lr = .0035 * min(1., (step+1)/160) * (.60 + .40 * math.cos(math.pi * step/steps))
        optimizer.param_groups[0]["lr"] = lr
        x, y = data.batch(rng.choice(data.idx, batch))
        # Learn a mixture of message starts and words with missing left context.
        # This uses the same padding as the IME when no previous token is available.
        if korean_chat and not keys:
            x[rng.random(batch) < .08] = 0
        net.train()
        logits = net(x)
        loss = loss_fn(logits, y)
        optimizer.zero_grad(set_to_none=True)
        loss.backward()
        nn.utils.clip_grad_norm_(net.parameters(), 1.5)
        optimizer.step()
        if (step + 1) % max(1, steps // 5) == 0 or step+1 == steps:
            result = evaluate(net, dev, ref, 12000)
            print(work.name, kind, step+1, round(loss.item(), 4), result, flush=True)
            merit = result["top1"] + .4 * result["top5"]
            if chat is not None:
                result2 = evaluate(net, chat, ref, 12000)
                print("chat.valid", step+1, result2, flush=True)
                merit = merit/result["n"] + (result2["top1"] + .4 * result2["top5"])/result2["n"]
            if merit > best:
                best = merit
                selected = {k: v.detach().clone() for k, v in net.state_dict().items()}
                checkpoint = step + 1
    net.load_state_dict(selected)
    net.export(pack / f'{kind}.bin')
    report = {"chosen": checkpoint, "train": len(data.idx), "valid": evaluate(net, dev, ref)}
    if chat is not None:
        report["chat_valid"] = evaluate(net, chat, ref)
    (work / f'{kind}.json').write_text(json.dumps(report, sort_keys=True) + "\n")
    with torch.no_grad():
        x, _ = dev.batch(dev.idx[:16])
        p = net(x).softmax(-1)
        with (work / f'{kind}.vectors').open('w') as sink:
            for ids, row in zip(x.tolist(), p.tolist()):
                print(*ids, '|', *row, file=sink)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument('work', type=Path)
    p.add_argument('--steps', type=int)
    p.add_argument('--mode', choices=['keys', 'words', 'both'], default='both')
    p.add_argument('--korean-chat', action='store_true', help='Korean v2 training and validation mixture')
    args = p.parse_args()
    for kind in (['words', 'keys'] if args.mode == "both" else [args.mode]):
        train(args.work, kind, args.steps, args.korean_chat)
