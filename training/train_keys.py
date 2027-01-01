#!/usr/bin/env python3
"""Causal next-key Transformer for pinyin, English and nine-key pinyin.

Training sees only public training inputs. A repeated mode token separates a
previously accepted span from the editable prefix. It is not a target key.
"""
import argparse
import itertools
from pathlib import Path
import random
import re
import time

import torch
from torch import nn
import torch.nn.functional as F
from pypinyin import lazy_pinyin
from adapt_candidates import dialogue_clauses, TRAIN, SHA, GENERAL, verify
from tiny_lm import Block

CONTEXT = 24
PINYIN, ENGLISH, T9 = 1, 2, 3
LETTERS = "abcdefghijklmnopqrstuvwxyz"
KEYS = LETTERS + "23456789"
TO_DIGITS = str.maketrans(
    LETTERS, (Path(__file__).resolve().parents[1] / "prediction/t9.txt").read_text("ascii").strip()
)
EN_HASH = "4676e00b3bda0deea71ccf976224393da381405f1eb474abb761b65f056d9329"


def codes(text):
    return [KEYS.index(c) + 4 for c in text]


def row(spans, mode):
    tokens = list(itertools.chain.from_iterable([mode] + codes(span) for span in spans))
    return tokens[:CONTEXT+1] + [0] * max(0, CONTEXT+1-len(tokens))


def pinyin_rows(lines, rng):
    for text in lines:
        # Word-level pronunciations are preferable to one reading per codepoint.
        syllables = lazy_pinyin(text[:12])
        if len(syllables) < 2 or any(not re.fullmatch("[a-z]+", s) for s in syllables):
            continue
        r = rng.random()
        if r < .17:
            syllables = [s[:1] for s in syllables]
        elif r < .45:
            syllables = [s[:1] if rng.random() < .42 else s for s in syllables]
        split = rng.randint(1, min(len(syllables)-1, 5)) if rng.random() < .66 else 0
        parts = ["".join(syllables[split:])]
        if split:
            parts.insert(0, "".join(syllables[:split]))
        yield row(parts, PINYIN)
        if rng.random() < .52:
            yield row([s.translate(TO_DIGITS) for s in parts], T9)


def population(args):
    general = args.data / "corpus.txt"
    english = args.data / "en_bigram.tsv"
    verify(general, GENERAL)
    verify(english, EN_HASH)
    rng = random.Random(args.seed)
    chat = dialogue_clauses(args.cache / "train.gz", args.dialogues, TRAIN)
    train = list(pinyin_rows(itertools.chain(chat, general.read_text(encoding="utf-8").splitlines()), rng))
    bigrams = []
    weights = []
    for record in english.read_text(encoding="utf-8").splitlines():
        first, second, count = record.split("\t")
        if re.fullmatch("[a-z]+", first+second):
            bigrams.append((first, second))
            weights.append(int(count)**.72)
    for pair in rng.choices(bigrams, weights=weights, k=len(train)//4):
        train.append(row(pair, ENGLISH))
    # This sample is for reporting only. The final comparison uses the test split.
    valid = list(pinyin_rows(dialogue_clauses(args.cache / "valid.gz", 500, SHA["valid"]), rng))
    return torch.tensor(train, dtype=torch.int32), torch.tensor(valid, dtype=torch.int32)


class Keys(nn.Module):
    def __init__(self, heads=False, width=64, depth=3):
        super().__init__()
        self.heads = heads
        self.token = nn.Embedding(len(KEYS)+4, width)
        self.pos = nn.Embedding(CONTEXT, width)
        self.blocks = nn.ModuleList(Block(width, 4, CONTEXT) for _ in range(depth))
        self.output = nn.Sequential(nn.LayerNorm(width), nn.Linear(width, len(KEYS) + (26 if heads else 0)))
        self.register_buffer("positions", torch.arange(CONTEXT), persistent=False)

    def forward(self, ids):
        x = self.token(ids) + self.pos(self.positions[:ids.shape[1]])
        for block in self.blocks:
            x = block(x)
        logits = self.output(x)
        if not self.heads:
            return logits
        # Per-mode projections share the same causal encoder. Keep the Android
        # contract of 26 letters + 8 digits regardless of which head is active.
        mode = ids[:, :1, None]
        letters = torch.where(mode == ENGLISH, logits[:, :, 26:52], logits[:, :, :26])
        digits = logits[:, :, 52:]
        return torch.cat([letters.masked_fill(mode == T9, -10000.),
                          digits.masked_fill(mode != T9, -10000.)], dim=-1)


class LastPosition(nn.Module):
    def __init__(self, model):
        super().__init__()
        self.net = model

    def forward(self, ids):
        return torch.softmax(self.net(ids)[:, -1], -1)


@torch.no_grad()
def accuracy(net, rows):
    correct = count = 0
    for batch in rows.long().split(128):
        y = batch[:, 1:]-4
        correct += (net(batch[:, :-1]).argmax(-1) == y).sum().item()
        count += (y >= 0).sum().item()
    return correct/count


def train(args):
    if args.out.exists() and any(args.out.iterdir()):
        raise ValueError("use an empty output directory")
    torch.set_num_threads(args.threads)
    torch.manual_seed(args.seed)
    x, valid = population(args)
    print(f"training sequences={len(x)} validation={len(valid)}", flush=True)
    model = Keys(args.heads)
    opt = torch.optim.AdamW(model.parameters(), lr=.003, weight_decay=.01)
    schedule = torch.optim.lr_scheduler.OneCycleLR(opt, max_lr=.003, total_steps=args.steps, pct_start=.07)
    start = time.monotonic()
    for step in range(1, args.steps+1):
        batch = x[torch.randint(len(x), (128,))].long()
        scores = model(batch[:, :-1])
        targets = (batch[:, 1:]-4).clamp_min(-1)
        error = F.cross_entropy(scores.flatten(0, 1), targets.flatten(), ignore_index=-1)
        opt.zero_grad(set_to_none=True)
        error.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.)
        opt.step()
        schedule.step()
        if step == 1 or step % 400 == 0 or step == args.steps:
            print(f"{step} loss={error.item():.3f} valid={accuracy(model,valid):.3%} "
                  f"elapsed={time.monotonic()-start:.1f}s", flush=True)
    args.out.mkdir(parents=True, exist_ok=True)
    torch.save(model.state_dict(), args.out / "keys.pt")
    wrapper = LastPosition(model.eval())
    torch.onnx.export(wrapper, (torch.tensor([[PINYIN, 17, 12]]),), str(args.out / "keys.onnx"),
                      input_names=["ids"], output_names=["probabilities"], opset_version=17,
                      dynamo=False, dynamic_axes={"ids": {1: "length"}})


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--data", required=True, type=Path)
    ap.add_argument("--cache", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--dialogues", type=int, default=120000)
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--seed", type=int, default=20261215)
    ap.add_argument("--heads", action="store_true", help="separate mode-specific output layers")
    ap.add_argument("--steps", type=int, default=12800)
    train(ap.parse_args())
