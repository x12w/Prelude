#!/usr/bin/env python3
"""Train the independent cold-start nine-key initial encoder and export P9I1.

Reads the four pinned training streams, the shipped character model and a
curated set of independent conversational forms. No evaluation file is read.
"""
import argparse
import csv
import hashlib
import math
from pathlib import Path
import time

import numpy as np
import torch
from torch import nn
from pypinyin import lazy_pinyin

import adapt
from adapt import ROOT, VOCAB

SEED = 191209
REFINE_SEED = 341682
DIGITS = "e77e381bae5b60708ee0544708506b0f2afa61c85218e7fef02cf4fd103cc80e"
BASE = "fbc4deac820e94dc1b3aa7ceb2409c5529d67cbfa2855f560bf9f140e22f5fc8"
# The historical P9I1 uses BASE. New training may also start from the
# rank-32 mixed adapter. Never resume an optimizer across these snapshots.
MIXED = "4c58fb2b27c32a091f91391bf0773beb1922ea4a72a6e7791bf37a2e0dfe8300"
DIALOGUE = {
    "inventory": "ba9187f589846135fa568331e36b7481bac9e46658590e632489b7b64c573e4b",
    "counts": "5d71a44f0b9a1c193c4150c8d6bf14e6457ebf7b1aa9859b676dd55ba29cb694",
    "readings": "1d8df90b8e07b5a1910e0cbbe23dc6ed1336b6d223b958fc2a91df0dc7c9f1f3",
}


def rows(name):
    path = ROOT / "training/words/zh_dialogue" / (name + ".tsv")
    if hashlib.sha256(path.read_bytes()).hexdigest() != DIALOGUE[name]:
        raise ValueError(f"unexpected snapshot of {name}")
    with path.open(encoding="utf-8") as f:
        yield from csv.DictReader(f, delimiter="\t", quoting=csv.QUOTE_NONE)


def supplements(labels):
    # Counts are lower bounds from the training stream. Never treat the
    # curated list as another independent conversation corpus.
    ids = {chr(ch): i + 1 for i, ch in enumerate(np.frombuffer(labels, "<u2"))}
    # Only the cleaned, held-out-protected view. The last three columns
    # are raw message statistics and must not influence this model.
    usage = {r["写法"]: int(r["整分句"]) for r in rows("counts")}
    readings = {r["写法"]: r["首选键序"].split() for r in rows("readings")}
    forms = {v for r in rows("inventory")
             if r["位置"] == "可独立" and r["适用"] in ("日常", "轻松")
             for v in r["写法"].split() if 3 <= len(v) <= 24 and usage.get(v, 0) >= 64}
    extra = {i: [] for i in range(3, 25)}
    unique = 0
    for word in sorted(forms):
        if any(c not in ids for c in word):
            continue
        py = readings.get(word) or lazy_pinyin(word)
        if len(py) != len(word) or not all(s.isascii() and s.isalpha() and s.islower() for s in py):
            raise ValueError("invalid reading of selected expression")
        keys = adapt.digit("".join(p[0] for p in py))
        sequence = [(VOCAB + int(k) - 2, ids[c]) for k, c in zip(keys, word, strict=True)]
        extra[len(word)].extend([sequence] * min(256, round(6 * math.sqrt(usage[word]))))
        unique += 1
    print("extra forms", unique, "weighted rows", sum(map(len, extra.values())), flush=True)
    return extra


@torch.no_grad()
def warm_start(source, labels):
    data = source.read_bytes()
    if hashlib.sha256(data).hexdigest() not in (BASE, MIXED) or data[4:4 + len(labels)] != labels:
        raise ValueError("unexpected input model or label order")
    # Every input here is numeric, so the old adapter is always active.
    # Fold its low-rank matrices once, then fine-tune a private copy.
    graph = adapt.onnx.load_from_string(data[adapt.OFFSET + 4:])
    weights = {v.name: adapt.numpy_helper.to_array(v) for v in graph.graph.initializer}

    def decoded(name):
        return torch.from_numpy(weights[name].astype("f4") * weights[name + ".scale"][:, None])

    net = adapt.restore(adapt.base_model(source))
    net.emb = nn.Embedding.from_pretrained(net.emb.base.clone(), freeze=False)
    net.emb.weight[VOCAB:VOCAB + 8].copy_(decoded("emb.weight")[adapt.EMB:adapt.EMB + 8])
    folded = 0
    for name, param in net.named_parameters():
        key = "spoken." + name
        if key + ".a" in weights:
            param.add_(decoded(key + ".b") @ decoded(key + ".a"))
            folded += 1
    if folded != len(net.layers) * 3:
        raise ValueError("incomplete initial adaptation")
    net.requires_grad_(True)
    return net


def refine_loss(net, x, y, spans):
    """Emphasize whole clauses without letting a single rare label dominate."""
    fn = torch.nn.functional
    logits, state = net.encode(x)
    shift = fn.pad(y, (2, 0))
    history = state + net.recent(shift[:, 1:-1]) + net.older(shift[:, :-2])
    aligned = logits + net.choices(fn.relu(history))

    def losses(values):
        return fn.cross_entropy(values.flatten(0, 1), y.flatten(), reduction="none").view(y.shape)

    final = losses(aligned)
    plain = losses(logits)
    # Treat both weights as sampling probabilities. Back-propagating
    # through the mean could reward a model for making a clause harder.
    cost = final.detach()
    center = cost.mean(1, keepdim=True)
    if spans:
        # Emphasize difficult positions within an otherwise likely clause.
        mass = ((1.86 - center) * .71).exp().clamp(.30, 2.45)
        penalty = (1. + (cost - center) * .23).clamp(.55, 1.5)
        return (mass * (final * penalty + (.41 if y.size(1) <= 6 else .48) * plain)).mean()
    mass = ((1.9 - center) * .88).exp().clamp(.20, 2.6)
    weight = (1.25 - .26 * (cost - 1.8).abs()).clamp(.35, 1.20)
    return (mass * (final * weight + .38 * plain)).mean()


def train(folder, dest, args, *, previous=None, spans=False, milestones=()):
    labels = (folder / "labels").read_bytes()
    if len(labels) != (VOCAB - 1) * 2:
        raise ValueError("wrong label count")
    refine = previous is not None
    torch.manual_seed(REFINE_SEED if refine else SEED)
    device = args.device
    cuda = device == "cuda"
    if refine:
        data = previous.read_bytes()
        base = hashlib.sha256(data).hexdigest()
        if (not spans and base != DIGITS) or data[:4 + len(labels)] != b"P9I1" + labels:
            raise ValueError("expected the previous P9I1 and its original labels")
        torch.set_float32_matmul_precision("high")
        net = adapt.restore(data)
        net.emb = nn.Embedding.from_pretrained(net.emb.base.clone(), freeze=False)
        net = net.to(device).requires_grad_(True).train()
    else:
        base = hashlib.sha256(args.base.read_bytes()).hexdigest()
        net = warm_start(args.base, labels).to(device)
    peak = (.000111 if spans else .000195) if refine else args.peak
    opt = torch.optim.AdamW(net.parameters(), lr=peak, betas=(.9, .98),
                            weight_decay=.03 if refine else .04, fused=cuda)
    extra = supplements(labels)
    streams = {}
    for n, add in extra.items():
        data = np.memmap(folder / f"{n}.bin", dtype="<i2", mode="r").reshape(-1, n, 2)
        streams[n] = np.concatenate((data, np.array(add, dtype="<i2"))) if add else data
    per_epoch = sum(len(x) // (args.tokens // n) for n, x in streams.items())
    steps = (44_500 if spans else 78_000) if refine else per_epoch * args.epochs
    print("rows", sum(map(len, streams.values())), "batches/epoch", per_epoch, "steps", steps, flush=True)
    dest.mkdir(parents=True, exist_ok=True)
    resume = dest / "resume.pt"
    start = 0
    config = (peak, args.epochs, args.tokens, steps, device, base, DIALOGUE, "整分句")
    if refine:
        config += (REFINE_SEED, "spans" if spans else "clauses", milestones)
    if args.resume and (not refine or resume.is_file()):
        info = torch.load(resume, map_location=device, weights_only=True)
        if info["config"] != config:
            raise ValueError("different training plan")
        net.load_state_dict(info["weights"])
        opt.load_state_dict(info["optimizer"])
        start = info["steps"]
        del info
    step = start
    total = torch.zeros((), device=device)
    begin = time.monotonic()
    # When refining, use a single RNG stream across epochs. Replay the
    # permutations of skipped epochs on resume so the sample order is exact.
    rng = np.random.default_rng(REFINE_SEED)
    for epoch in range(0 if refine else start // per_epoch, math.ceil(steps / per_epoch)):
        if not refine:
            rng = np.random.default_rng(SEED + epoch)
        batches = []
        for n, x in streams.items():
            batch = args.tokens // n
            order = rng.permutation(len(x))
            batches.extend((n, order[j:j+batch]) for j in range(0, len(order)-batch+1, batch))
        rng.shuffle(batches)
        offset = max(0, start - epoch * per_epoch)
        for n, indexes in batches[offset:steps - epoch * per_epoch]:
            step += 1
            seq = streams[n][indexes]
            if spans and n >= 8 and step % 5 == 1:
                # Sample strictly within a single training utterance.
                cut = 1 + (step // 5) % (n - 6)
                seq = seq[:, :n-cut] if step % 3 else seq[:, cut:]
            ids, target = torch.from_numpy(seq).to(device=device, dtype=torch.long).unbind(-1)
            lr = peak * min(1., step / (500 if refine else 750)) * (.55 + .45 * math.cos(math.pi * step / steps))
            opt.param_groups[0]["lr"] = lr
            opt.zero_grad(set_to_none=True)
            with torch.autocast(device_type=device, dtype=torch.bfloat16, enabled=cuda):
                loss = refine_loss(net, ids, target, spans) if refine else net(ids, target)
            loss.backward()
            nn.utils.clip_grad_norm_(net.parameters(), 1.)
            opt.step()
            total += loss.detach()
            if step in (start+1, start+100, steps) or step % 500 == 0:
                elapsed = time.monotonic() - begin
                print(f"{step}/{steps} {elapsed:.1f}s {(step-start)*args.tokens/elapsed:,.0f} keys/s "
                      f"loss={loss.item():.4f} mean={total.item()/(step-start):.4f}", flush=True)
                if not torch.isfinite(total):
                    raise ValueError("non-finite training loss")
            if step % args.save == 0 or step % per_epoch == 0 or step in (args.stop, steps, *milestones):
                checkpoint = dict(labels=labels, steps=step, weights=net.state_dict())
                torch.save(checkpoint, dest / "step.tmp")
                (dest / "step.tmp").replace(dest / f"nine-{step}.pt")
                torch.save(dict(**checkpoint, optimizer=opt.state_dict(), config=config), dest / "resume.tmp")
                (dest / "resume.tmp").replace(resume)
                if step == args.stop:
                    return


def average(dest, name, parts):
    # Always average float parameters. Average neither quantization scales
    # nor rounded weights. Quantize once before the following stage.
    states = [torch.load(path, map_location="cpu", weights_only=True) for path, _ in parts]
    labels = states[0]["labels"]
    if any(s["labels"] != labels for s in states) or sum(w for _, w in parts) != 1:
        raise ValueError("incompatible checkpoint average")
    weights = {key: sum(s["weights"][key] * w for s, (_, w) in zip(states, parts, strict=True))
               for key in states[0]["weights"]}
    path = dest / f"{name}.pt"
    torch.save(dict(labels=labels, steps=sum(s["steps"] for s in states), weights=weights), path)
    export(path, dest / f"{name}.bin")


def refine(args):
    first, second = args.dest / "clauses", args.dest / "spans"
    train(args.folder, first, args, previous=args.previous, milestones=(48_000, 67_000))
    average(args.dest, "clauses", [(first / f"nine-{k}.pt", w)
                                   for k, w in [(48_000, .5), (67_000, .25), (78_000, .25)]])
    train(args.folder, second, args, previous=args.dest / "clauses.bin", spans=True,
          milestones=(12_000, 24_000, 36_000))
    average(args.dest, "nine-initials", [(second / f"nine-{k}.pt", .25)
                                         for k in (12_000, 24_000, 36_000, 44_500)])


def export(checkpoint, output):
    from export_initials import encode
    state = torch.load(checkpoint, map_location="cpu", weights_only=True)
    net = adapt.Aligned()
    net.load_state_dict(state["weights"])
    payload = b"P9I1" + encode(net.eval(), state["labels"])[4:]
    output.write_bytes(payload)
    print(state["steps"], output, len(payload), hashlib.sha256(payload).hexdigest())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    prep = actions.add_parser("samples")
    prep.add_argument("folder", type=Path)
    prep.add_argument("--streams", type=Path, default=ROOT / "data/daily/out")
    fit = actions.add_parser("train")
    fit.add_argument("folder", type=Path)
    fit.add_argument("dest", type=Path)
    fit.add_argument("--base", type=Path, default=ROOT / "prediction/aligned-zh.bin")
    fit.add_argument("--device", choices=["cpu", "cuda"], default="cuda")
    fit.add_argument("--tokens", type=int, default=6144)
    fit.add_argument("--epochs", type=int, default=2)
    fit.add_argument("--peak", type=float, default=.00045)
    fit.add_argument("--save", type=int, default=2500)
    fit.add_argument("--stop", type=int)
    fit.add_argument("--resume", action="store_true")
    tune = actions.add_parser("refine", help="two-stage cold-start training from the previous P9I1")
    tune.add_argument("folder", type=Path)
    tune.add_argument("dest", type=Path)
    tune.add_argument("previous", type=Path)
    tune.add_argument("--device", choices=["cpu", "cuda"], default="cuda")
    tune.add_argument("--resume", action="store_true")
    tune.set_defaults(tokens=6144, epochs=None, save=4000, stop=None)
    pack = actions.add_parser("export")
    pack.add_argument("checkpoint", type=Path)
    pack.add_argument("output", type=Path)
    args = parser.parse_args()
    if args.action == "samples":
        args.folder.mkdir(parents=True)
        adapt.samples(args.folder, args.streams, balanced=True, nine=True)
    elif args.action == "train":
        if args.tokens < 24 or args.save <= 0 or args.epochs <= 0:
            parser.error("tokens must be at least 24 and save/epochs must be positive")
        train(args.folder, args.dest, args)
    elif args.action == "refine":
        refine(args)
    else:
        export(args.checkpoint, args.output)


if __name__ == "__main__":
    main()
