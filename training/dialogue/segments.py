#!/usr/bin/env python3
"""Learn syllable boundaries from simulated whole, abbreviated and mixed typing.

Only the validated training splits used by the PIS1 phonetic adapter are read.
The output scores splits of the user's *existing* keys; no text is generated.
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
import torch.nn.functional as F
import onnx
from onnx import helper, numpy_helper, TensorProto

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "spoken"))
import adapt
from adapt import ROOT, SYLLABLES, VOCAB, digit

WIDTH = 64
DILATIONS = (1, 1, 2, 1, 3, 2)
SEED = 201226


class Splitter(nn.Module):
    def __init__(self):
        super().__init__()
        self.emb = nn.Embedding(35, WIDTH, padding_idx=0)
        self.layers = nn.ModuleList(nn.Conv1d(WIDTH, WIDTH, 3, padding=d, dilation=d) for d in DILATIONS)
        self.head = nn.Conv1d(WIDTH, 13, 1)

    def forward(self, ids):
        mask = (ids != 0)[:, None, :]
        x = self.emb(ids).transpose(1, 2)
        for layer in self.layers:
            x = (x + F.relu(layer(x))) * mask
        z = self.head(x)
        # At each key, 0 is a continuation, 1/2 are abbreviated initials
        # and 3..8 are complete syllables of length 1..6. The last four
        # channels describe the most likely typing mode for the whole row.
        return z[:, :9], (z[:, 9:] * mask).sum(2) / mask.sum(2)


class Batches:
    def __init__(self, folder):
        if (folder / "syllables").read_text().splitlines() != SYLLABLES:
            raise ValueError("unexpected syllable order")
        self.streams = [np.memmap(folder / f"{i}.bin", dtype="<i2", mode="r").reshape(-1, 8*i, 2)
                        for i in (1, 2, 3)]
        self.codes = np.zeros((2, len(SYLLABLES), 6), dtype=np.int16)
        self.sizes = np.array([len(s) for s in SYLLABLES], dtype=np.int16)
        self.retro = np.array([s.startswith(("zh", "ch", "sh")) for s in SYLLABLES])
        for i, s in enumerate(SYLLABLES):
            self.codes[0, i, :len(s)] = [ord(c)-96 for c in s]
            self.codes[1, i, :len(s)] = [25+int(c) for c in digit(s)]
        self.rng = np.random.default_rng(SEED)

    def draw(self, batch):
        rng = self.rng
        data = self.streams[rng.choice(3, p=[.72, .26, .02])]
        src = data[rng.integers(len(data), size=batch), :, 0]
        # Remove padding and left context without copying their labels.
        row, pos = np.nonzero(src >= VOCAB)
        counts = np.bincount(row, minlength=batch)
        index = np.arange(len(row)) - (counts.cumsum()-counts)[row]
        # Include ordinary one- and two-character words as competing parses.
        counts = np.where(rng.random(batch) < .18, rng.integers(1, 3, batch), counts)
        keep = index < counts[row]
        row, pos, index = row[keep], pos[keep], index[keep]
        syllables = src[row, pos]-VOCAB
        layout = rng.integers(2, size=batch)
        mode = rng.random(batch)
        short = rng.random(len(row)) < rng.uniform(.15, .85, size=batch)[row]
        # Short sequences can start or end with consecutive initials,
        # or alternate runs of typed words and initials within the phrase.
        cut = rng.integers(1, counts+1)[row]
        m = mode[row]
        short = np.where(m < .075, index >= cut, short)
        short = np.where((m >= .075) & (m < .15), index < cut, short)
        size = rng.integers(1, 4, size=batch)
        period = size + rng.integers(1, 4, size=batch)
        spans = (index + rng.integers(0, period)[row]) % period[row] < size[row]
        short = np.where((m >= .15) & (m < .30), spans, short)
        short[m >= .50] = False
        short |= (m >= .73) & (index+1 == counts[row])
        short |= m >= .86
        retro = short & self.retro[syllables] & (rng.random(len(row)) < .10)
        lengths = np.where(short, 1+retro.astype(np.int16), self.sizes[syllables])
        n_short = np.bincount(row[short], minlength=batch)
        end_only = np.bincount(row[short & (index+1 == counts[row])], minlength=batch)
        kinds = np.where(n_short == 0, 0, np.where(n_short == counts, 1,
                         np.where((n_short == 1) & (end_only == 1), 2, 3)))
        sizes = np.bincount(row, weights=lengths, minlength=batch).astype(int)
        start = lengths.cumsum()-lengths-(sizes.cumsum()-sizes)[row]
        width = (int(sizes.max())+7)//8*8
        ids = np.zeros((batch, width), dtype=np.int16)
        target = np.zeros_like(ids)
        target[row, start] = np.where(short, lengths, lengths+2)
        word, k = np.nonzero(np.arange(6)[None, :] < lengths[:, None])
        ids[row[word], start[word]+k] = self.codes[layout[row[word]], syllables[word], k]
        target[ids == 0] = -1
        return ids, target, kinds


@torch.no_grad()
def export(model, dest):
    # Single unpadded sequence at inference, dynamic length. Exporting the
    # few operators explicitly avoids tracing a fixed training batch size.
    arrays, graph = [], []

    def weight(name, data):
        arrays.append(numpy_helper.from_array(data.detach().cpu().numpy(), name))
        return name

    def op(kind, args, name, **kwargs):
        graph.append(helper.make_node(kind, args, [name], name=name, **kwargs))
        return name

    emb = op("Gather", [weight("table", model.emb.weight), "ids"], "keys")
    state = op("Transpose", [emb], "input", perm=[0, 2, 1])
    for i, layer in enumerate([*model.layers, model.head]):
        tag = str(i)
        d, p = layer.dilation[0], layer.padding[0]
        x = op("Conv", [state, weight("w"+tag, layer.weight), weight("b"+tag, layer.bias)],
               "conv"+tag, pads=[p, p], dilations=[d])
        if layer is model.head:
            op("Transpose", [x], "scores", perm=[0, 2, 1])
        else:
            state = op("Add", [state, op("Relu", [x], "relu"+tag)], "block"+tag)
    g = helper.make_graph(graph, "Prelude Mandarin key boundaries",
                          [helper.make_tensor_value_info("ids", TensorProto.INT64, [1, "length"])],
                          [helper.make_tensor_value_info("scores", TensorProto.FLOAT, [1, "length", 13])],
                          arrays)
    model = helper.make_model(g, opset_imports=[helper.make_opsetid("", 17)], ir_version=8)
    onnx.checker.check_model(model)
    raw = model.SerializeToString()
    dest.write_bytes(raw)
    print(dest, len(raw), hashlib.sha256(raw).hexdigest(), flush=True)


def train(folder, args):
    torch.manual_seed(SEED)
    batches = Batches(folder)
    model = Splitter().to(args.device)
    cuda = args.device == "cuda"
    opt = torch.optim.AdamW(model.parameters(), lr=.002, weight_decay=.01, fused=cuda)
    start = time.monotonic()
    totals = torch.zeros(3, device=args.device)
    for step in range(1, args.steps+1):
        ids, target, kinds = [torch.from_numpy(x).to(args.device, dtype=torch.long)
                              for x in batches.draw(args.batch)]
        opt.zero_grad(set_to_none=True)
        decay = .04 + .96*math.cos(.5*math.pi*step/args.steps)**2
        opt.param_groups[0]["lr"] = .002 * min(1., step/200) * decay
        with torch.autocast(device_type="cuda", dtype=torch.bfloat16, enabled=cuda):
            splits, modes = model(ids)
            loss = F.cross_entropy(splits, target, ignore_index=-1) + .25*F.cross_entropy(modes, kinds)
        loss.backward()
        nn.utils.clip_grad_norm_(model.parameters(), 1.)
        opt.step()
        with torch.no_grad():
            totals[0] += loss.detach()
            totals[1] += ((splits.argmax(1) == target) | (target == -1)).all(1).float().mean()
            totals[2] += (modes.argmax(1) == kinds).float().mean()
        if step == 1 or step % 1000 == 0 or step == args.steps:
            print(step, (totals/step).tolist(), round(time.monotonic()-start, 2), flush=True)
    export(model.eval(), args.output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--streams", type=Path, default=ROOT / "data/daily/out")
    parser.add_argument("--batch", type=int, default=512)
    parser.add_argument("--steps", type=int, default=56000)
    parser.add_argument("--device", choices=["cpu", "cuda"], default="cuda")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        (Path(tmp) / "syllables").write_text("\n".join(SYLLABLES) + "\n")
        adapt.samples(Path(tmp), args.streams, syllables=True, balanced=True)
        train(Path(tmp), args)
