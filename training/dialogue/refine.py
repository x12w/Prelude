#!/usr/bin/env python3
"""Fit mixed pinyin and keypad embeddings on the existing PIS1 base.
The ordinary letter path and the native PIN1 model remain byte-identical.
"""
import argparse
import hashlib
import math
from pathlib import Path
import sys
import tempfile
import time

import numpy as np
import torch
from torch import nn

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "spoken"))
import adapt
from adapt import DIM, VOCAB, ROOT, INDEX, SYLLABLES, digit
import residual

SEED = 20261220
RANK = 32


def make_batch(batches, tables, rng, tokens):
    # Each row has its own pattern. A code mixes whole syllables and
    # initials, but never switches keyboard layout partway through a word.
    stream = batches[rng.choice(3, p=[.64, .34, .02])]
    batch = stream[rng.integers(len(stream), size=tokens // stream.shape[1])]
    ids = batch[:, :, 0]
    active = ids >= VOCAB
    numeric = rng.random((len(ids), 1)) < .51
    mode = rng.random((len(ids), 1))
    tail = np.arange(ids.shape[1]) == (ids != 0).sum(axis=1)[:, None] - 1
    mixed = rng.random(ids.shape) < rng.uniform(.2, .8, size=(len(ids), 1))
    short = ((mode < .07) & numeric) | ((mode >= .07) & (mode < .34) & tail) | (
        (mode >= .34) & (mode < .60) & mixed)
    # Pure letter initials use the original (ungated) graph at inference.
    # Ensure at least one whole syllable for rows on that keyboard.
    short &= numeric | ~np.all(short | ~active, axis=1, keepdims=True)
    columns = numeric.astype(np.uint8) * 2 + short
    ids[active] = tables[columns[active], ids[active] - VOCAB]
    return batch


def export(model, original, output):
    extension = adapt.change(original, model.emb.extra.detach().cpu().numpy())
    data = residual.export(extension, model, adapt.OFFSET)
    if adapt.change(data) != original or len(data) - adapt.OFFSET - 4 > 4 << 20:
        raise ValueError("frozen graph changed or export outside runtime bounds")
    output.write_bytes(data)
    print(output, len(data), hashlib.sha256(data).hexdigest(), flush=True)


def train(data, folder, args):
    if (folder / "labels").read_bytes() != data[4:4 + (VOCAB - 1) * 2] or (
            folder / "syllables").read_text().splitlines() != SYLLABLES:
        raise ValueError("unexpected encoding")
    torch.manual_seed(SEED)
    rng = np.random.default_rng(SEED)
    cuda = args.device == "cuda"
    model = residual.install(adapt.restore(data), RANK).to(args.device)
    params = [p for p in model.parameters() if p.requires_grad]
    if sum(p.numel() for p in params) != len(adapt.KEYS) * DIM + 6 * RANK * DIM * 10:
        raise ValueError("unexpected trainable weights")
    opt = torch.optim.AdamW(params, lr=.0015, betas=(.9, .98), weight_decay=.02, fused=cuda)
    tables = np.array([
        [INDEX["+" + s] for s in SYLLABLES],
        [VOCAB + ord(s[0]) - 97 for s in SYLLABLES],
        [INDEX["+" + digit(s)] for s in SYLLABLES],
        [INDEX[digit(s[0])] for s in SYLLABLES],
    ], dtype="<i2")
    batches = [np.memmap(folder / f"{i}.bin", dtype="<i2", mode="r").reshape(-1, 8*i, 2)
               for i in (1, 2, 3)]
    total = torch.zeros((), device=args.device)
    start = time.monotonic()
    for step in range(1, args.steps+1):
        batch = make_batch(batches, tables, rng, args.tokens)
        x = torch.from_numpy(batch).to(args.device, dtype=torch.long)
        opt.zero_grad(set_to_none=True)
        decay = .04 + .96 * math.cos(.5 * math.pi * step / args.steps)**2
        opt.param_groups[0]["lr"] = .0015 * min(1., step/300) * decay
        with torch.autocast(device_type="cuda", dtype=torch.bfloat16, enabled=cuda):
            loss = model(x[:, :, 0], x[:, :, 1])
        loss.backward()
        nn.utils.clip_grad_norm_(params, 1.)
        opt.step()
        total += loss.detach()
        if step in (1, 50, args.steps) or step % 500 == 0:
            print(f"{step}/{args.steps} mean={total.item()/step:.5f} loss={loss.item():.5f} "
                  f"time={time.monotonic()-start:.1f}s", flush=True)
        if args.save and step % args.save == 0 and step < args.steps:
            export(model, data, args.output.with_suffix(f".{step}.bin"))
    export(model, data, args.output)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("output", type=Path)
    cli.add_argument("--base", type=Path, default=ROOT / "prediction/aligned-zh.bin")
    cli.add_argument("--streams", type=Path, default=ROOT / "data/daily/out")
    cli.add_argument("--device", choices=["cpu", "cuda"], default="cuda")
    cli.add_argument("--tokens", type=int, default=3072)
    cli.add_argument("--steps", type=int, default=30000)
    cli.add_argument("--save", type=int, default=0)
    args = cli.parse_args()
    base = adapt.base_model(args.base)
    with tempfile.TemporaryDirectory() as tmp:
        (Path(tmp) / "syllables").write_text("\n".join(SYLLABLES) + "\n")
        adapt.samples(Path(tmp), args.streams, syllables=True, balanced=True)
        train(base, Path(tmp), args)
