#!/usr/bin/env python3
"""Tune new syllable and T9 inputs and gated low-rank residuals.

The letter embeddings, all attention and output weights and the conditional
trigram head are frozen. Removing the extension restores the pinned PIS1 file.
"""

import argparse
import hashlib
import math
from pathlib import Path
import struct
import sys
import tempfile

import numpy as np
import onnx
from onnx import numpy_helper
import torch
from torch import nn
import residual
import torch.nn.functional as F

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "desktop"))
from initials import Aligned, VOCAB, DIM, HIDDEN
from spelling import samples, ROOT

BASE = "f3aa9341944346e04fe88336051ca40ca19000635acc0793f832db9a9c27751a"
DIGITS = (ROOT / "prediction/t9.txt").read_text("ascii").strip()
EMB = VOCAB + 26
OFFSET = 4 + (VOCAB - 1) * 2 + 3 * VOCAB * (HIDDEN + 4)
MARKER = "prelude.spoken_rows"
SYLLABLES = sorted(
    {
        s
        for line in (ROOT / "data/lexicon.tsv").read_text().splitlines()
        for s in line.split("\t")[1].split()
    }
)


def digit(text):
    return "".join(DIGITS[ord(ch) - 97] for ch in text)


# Single-letter syllables are separate from onsets. Keep the exact key order
# with the graph so the reader does not depend on a Java collection order.
KEYS = list("23456789") + sorted({"+" + v for s in SYLLABLES for v in (s, digit(s))})
INDEX = {key: EMB + i for i, key in enumerate(KEYS)}


def change(data, extra=None):
    """Strip a previous extension or append only quantized rows and a version tag."""
    if data[:4] != b"PIS1" or struct.unpack_from("<I", data, OFFSET)[0] != len(data) - OFFSET - 4:
        raise ValueError("expected PIS1")
    graph = onnx.load_from_string(data[OFFSET + 4 :])
    if extra is None:
        residual.strip(graph)
    props = {p.key: p.value for p in graph.metadata_props}
    expected = EMB
    if props.pop(MARKER, None) == ",".join(KEYS):
        expected += len(KEYS)
    if extra is not None:
        if extra.shape != (len(KEYS), DIM) or not np.isfinite(extra).all():
            raise ValueError("phonetic embeddings")
        scale = np.maximum(np.abs(extra).max(axis=1), 1.0e-9) / np.float32(127)
        quant = np.rint(extra / scale[:, None]).clip(-127, 127).astype("i1")
        props[MARKER] = ",".join(KEYS)
    onnx.helper.set_model_props(graph, props)
    for t in graph.graph.initializer:
        if t.name not in ("emb.weight", "emb.weight.scale"):
            continue
        x = numpy_helper.to_array(t)
        if x.shape[0] != expected:
            raise ValueError("token table length")
        x = x[:EMB]
        if extra is not None:
            x = np.concatenate((x, scale if x.ndim == 1 else quant))
        t.CopyFrom(numpy_helper.from_array(x, t.name))
    onnx.checker.check_model(graph)
    raw = graph.SerializeToString()
    return data[:OFFSET] + struct.pack("<I", len(raw)) + raw


def base_model(source):
    data = change(source.read_bytes())
    if hashlib.sha256(data).hexdigest() != BASE:
        raise ValueError("different frozen encoder")
    return data


class WithSpellings(nn.Module):
    def __init__(self, weights):
        super().__init__()
        self.register_buffer("base", weights.detach())
        starts = []
        for form in KEYS:
            ch = form.lstrip("+")[0]
            if ch.isdigit():
                ids = [VOCAB + i for i, d in enumerate(DIGITS) if d == ch and chr(97 + i) not in "iuv"]
            else:
                ids = [VOCAB + ord(ch) - 97]
            starts.append(weights.detach()[ids].mean(0))
        self.extra = nn.Parameter(torch.stack(starts))

    @property
    def weight(self):
        return torch.cat([self.base, self.extra], dim=0)

    def forward(self, ids):
        return F.embedding(ids, self.weight)


def restore(data):
    graph = onnx.load_from_string(data[OFFSET + 4 :])
    weights = {t.name: numpy_helper.to_array(t) for t in graph.graph.initializer}
    pos = 4 + (VOCAB - 1) * 2
    for name in ("recent.weight", "older.weight", "choices.weight"):
        weights[name] = np.frombuffer(data, "i1", VOCAB * HIDDEN, pos).reshape(VOCAB, HIDDEN)
        pos += VOCAB * HIDDEN
        weights[name + ".scale"] = np.frombuffer(data, "<f4", VOCAB, pos)
        pos += VOCAB * 4
    model = Aligned()
    with torch.no_grad():
        for key, param in model.named_parameters():
            array = weights[key].astype("f4")
            if array.ndim == 2:
                array *= weights[key + ".scale"][:, None]
            param.copy_(torch.from_numpy(array))
    model.requires_grad_(False)
    model.emb = WithSpellings(model.emb.weight)
    return model


def train(data, folder, device, steps, tokens):
    if (folder / "labels").read_bytes() != data[4 : 4 + (VOCAB - 1) * 2]:
        raise ValueError("character order changed")
    torch.manual_seed(191226)
    rng = np.random.default_rng(191226)
    model = residual.install(restore(data)).to(device)
    params = [p for p in model.parameters() if p.requires_grad]
    if sum(p.numel() for p in params) != len(KEYS) * DIM + 6 * 8 * DIM * 10:
        raise ValueError("unexpected trainable weights")
    opt = torch.optim.AdamW(params, lr=0.002, betas=(0.9, 0.98), weight_decay=0.02)
    if (folder / "syllables").read_text().splitlines() != SYLLABLES:
        raise ValueError("syllable order changed")
    full = np.array([INDEX["+" + s] for s in SYLLABLES], dtype=np.int16)
    numeric = np.array([INDEX["+" + digit(s)] for s in SYLLABLES], dtype=np.int16)
    initial = np.array([VOCAB + ord(s[0]) - 97 for s in SYLLABLES], dtype=np.int16)
    nine = np.array([INDEX[digit(s[0])] for s in SYLLABLES], dtype=np.int16)
    batches = [
        np.memmap(folder / f"{i}.bin", dtype="<i2", mode="r").reshape(-1, 8 * i, 2) for i in (1, 2, 3)
    ]
    total = torch.zeros((), device=device)
    for step in range(steps):
        stream = batches[rng.choice(3, p=[0.64, 0.34, 0.02])]
        batch = stream[rng.integers(len(stream), size=tokens // stream.shape[1])]
        ids = batch[:, :, 0]
        selected = ids >= VOCAB
        # Mix full QWERTY, full numeric, and initial-only spellings in each
        # batch. Some rows lose only the last final, as during live editing.
        row = rng.random((len(ids), 1))
        tail = selected & (np.arange(ids.shape[1]) == (ids != 0).sum(axis=1)[:, None] - 1)
        short = (row < 0.16) | (tail & (rng.random((len(ids), 1)) < 0.37))
        for mask, keys in (
            (~short & (row >= 0.58), full),
            (~short & (row < 0.58), numeric),
            (short & (row >= 0.58), initial),
            (short & (row < 0.58), nine),
        ):
            take = selected & mask
            ids[take] = keys[ids[take] - VOCAB]
        x = torch.from_numpy(batch).to(device, dtype=torch.long)
        opt.zero_grad(set_to_none=True)
        opt.param_groups[0]["lr"] = 0.002 * (0.06 + 0.94 * math.cos(0.5 * math.pi * step / steps) ** 2)
        with torch.autocast(device_type="cuda", dtype=torch.bfloat16, enabled=device == "cuda"):
            loss = model(x[:, :, 0], x[:, :, 1])
        loss.backward()
        nn.utils.clip_grad_norm_(params, 1.0)
        opt.step()
        total += loss.detach()
        if step % 200 == 199:
            print("step", step + 1, "loss", round(total.item() / 200, 5), flush=True)
            total.zero_()
    extended = change(data, model.emb.extra.detach().cpu().numpy())
    extended = residual.export(extended, model, OFFSET)
    if change(extended) != data:
        raise ValueError("frozen parameters changed")
    return extended


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("output", type=Path)
    p.add_argument("--base", type=Path, default=ROOT / "prediction/aligned-zh.bin")
    p.add_argument("--streams", type=Path, default=ROOT / "data/daily/out")
    p.add_argument("--steps", type=int, default=10000)
    p.add_argument("--tokens", type=int, default=2048)
    p.add_argument("--device", choices=["cpu", "cuda"], default="cuda")
    p.add_argument("--strip", action="store_true", help="recover and verify original letter encoder")
    args = p.parse_args()
    data = base_model(args.base)
    if not args.strip:
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "syllables").write_text("\n".join(SYLLABLES) + "\n")
            samples(Path(tmp), args.streams, syllables=True, balanced=True)
            data = train(data, Path(tmp), args.device, args.steps, args.tokens)
    print(len(data), hashlib.sha256(data).hexdigest())
    args.output.write_bytes(data)


if __name__ == "__main__":
    main()
