#!/usr/bin/env python3
"""Adapt the existing 32-character decoder without changing the ONNX contract.

Usage and pinned data sources are in docs/dual-prediction.md. Training never opens
an editor history or a test split. Only model weights are written to the output.
"""
import argparse
import gzip
import itertools
import json
import math
from pathlib import Path
import random
import time

import torch
import torch.nn.functional as F

from chat_prior import CHINESE, EXCLUDE, TRAIN, verify
from chat_eval import SHA
from tiny_lm import BOS, PAD, UNK, export, load, save

CHECKPOINT = "c8b1229115c84f91d4079c7996c5772e14cb1301df3fc7f2d54875c8255f5896"
VOCAB = "e8bc2e04a66617224e91fc0e2a2880addbe5855b9dc4c877bc6dfef8ef83150a"
GENERAL = "3c0d5d382017c0fe7f0e0a659fdf56c489f23272ee4cffc6774ee7ff4f12bb6e"


def dialogue_clauses(source, limit, expected):
    verify(source, expected)
    with gzip.open(source, "rt", encoding="utf-8") as f:
        for row in itertools.islice(f, limit):
            for turn in json.loads(row):
                text = turn.replace(" ", "")
                if len(text) > 60 or EXCLUDE.search(text):
                    continue
                for match in CHINESE.finditer(text):
                    yield match.group()


def encode(lines, vocab, width):
    # Same Chinese character vocabulary as the shipped decoder. Don't teach
    # the model to predict the unknown token for out-of-vocabulary characters.
    samples, chunks = [], []
    for line in lines:
        seq = vocab.encode(line.strip()[:width - 1])
        if len(seq) >= 2 and UNK not in seq:
            samples.append([BOS] + seq + [PAD] * (width - len(seq) - 1))
            if len(samples) == 32768:
                chunks.append(torch.tensor(samples, dtype=torch.int32))
                samples = []
    if samples:
        chunks.append(torch.tensor(samples, dtype=torch.int32))
    if not chunks:
        raise ValueError("no usable Chinese training sentences")
    return torch.cat(chunks)


def loss(model, batch, reduction="mean"):
    x = batch.long()
    # Padding is masked by causal attention. Only project real training
    # targets into the 4264-character vocabulary, saving most of the CPU work.
    target = x[:, 1:]
    real = target != PAD
    hidden = model.tok(x[:, :-1]) + model.pos(model.pos_ids[:target.shape[1]])
    for block in model.blocks:
        hidden = block(hidden)
    logits = model.ln(hidden[real]) @ model.tok.weight.T
    return F.cross_entropy(logits, target[real], reduction=reduction)


@torch.no_grad()
def evaluate(model, validation):
    model.eval()
    total = sum(loss(model, chunk, "sum").item() for chunk in validation.split(64))
    return math.exp(total / (validation[:, 1:] != PAD).sum().item())


def train(args):
    if args.data.resolve() in args.out.resolve().parents or args.data.resolve() == args.out.resolve():
        raise ValueError("use a separate output directory")
    if args.out.exists() and any(args.out.iterdir()):
        raise ValueError("use an empty output directory")
    args.out.mkdir(parents=True, exist_ok=True)
    base = args.data / "lm"
    verify(base / "model.pt", CHECKPOINT)
    verify(base / "config.json", "93f9169f3772ad4b0e967bb59fef6b57b589fca80d0497033a739d5bc84477c2")
    verify(base / "vocab.txt", VOCAB)
    verify(args.data / "corpus.txt", GENERAL)
    torch.manual_seed(args.seed)
    torch.set_num_threads(args.threads)
    model, vocabulary = load(base)
    width = 17
    chat = encode(dialogue_clauses(args.cache / "train.gz", args.dialogues, TRAIN), vocabulary, width)
    general = encode((args.data / "corpus.txt").read_text(encoding="utf-8").splitlines(), vocabulary, width)
    valid = encode(dialogue_clauses(args.cache / "valid.gz", 1000, SHA["valid"]), vocabulary, width)
    print(f"chat={len(chat)} general={len(general)} validation={len(valid)}", flush=True)
    # Keep a quarter of every batch in the original CC0 domain. Sample whole
    # clauses and truncated contexts so the start token also learns short replies.
    rng = random.Random(args.seed)
    optimizer = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=.01)
    schedule = torch.optim.lr_scheduler.OneCycleLR(
        optimizer, max_lr=args.lr, total_steps=args.steps, pct_start=.08)
    start = time.monotonic()
    best = evaluate(model, valid)
    print(f"base validation ppl={best:.3f}", flush=True)
    for step in range(1, args.steps + 1):
        model.train()
        batch = torch.cat([lines[torch.randint(len(lines), (n,))]
                           for lines, n in ((chat, 54), (general, 18))])
        if rng.random() < .4:
            pos = rng.randint(1, 4)
            rows = batch[:, pos+2] != PAD
            batch[rows, 1:-pos] = batch[rows, pos+1:]
            batch[rows, -pos:] = PAD
        optimizer.zero_grad(set_to_none=True)
        err = loss(model, batch)
        err.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.)
        optimizer.step()
        schedule.step()
        if step == 1 or step % 100 == 0:
            print(f"{step} loss={err.item():.4f} seconds={time.monotonic()-start:.1f}", flush=True)
        if step % 1600 == 0 or step == args.steps:
            ppl = evaluate(model, valid)
            print(f"{step} validation ppl={ppl:.3f}", flush=True)
            if ppl < best:
                best = ppl
                save(model, vocabulary, str(args.out))
    if not (args.out / "model.pt").exists():
        raise RuntimeError("no improvement on held-out validation")
    export(str(args.out))


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--data", type=Path, required=True)
    ap.add_argument("--cache", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--seed", type=int, default=20261214)
    ap.add_argument("--threads", type=int, default=6)
    ap.add_argument("--dialogues", type=int, default=400000)
    ap.add_argument("--steps", type=int, default=16000)
    ap.add_argument("--lr", type=float, default=.00036)
    train(ap.parse_args())
