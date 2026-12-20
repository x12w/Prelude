#!/usr/bin/env python3
"""Train a PLG1 model for complete next words and short conversational endings."""
import argparse
import collections
import hashlib
import math
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile
import time
import zlib

import numpy as np
import torch
import torch.nn.functional as F

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
for name in ('daily', 'desktop'):
    sys.path.insert(0, str(HERE.parent/name))
from recurrent import Next
from train import sources

SIZE, DIM, HIDDEN, WINDOW = 12288, 96, 192, 16
SEED = 122013
BLOCK = re.compile((ROOT/'prediction/exclusions.txt').read_text().strip()
                   + r'|[零〇一二三四五六七八九两兩幺壹贰叁肆伍陆柒捌玖]{3,}|(.)\1\1')


def vocabulary(daily, phrases):
    # Only the two closed label sets are eligible, never a piece of raw chat.
    with daily.open('rb') as f:
        if f.read(6) != b'PLW1zh':
            raise ValueError('missing Mandarin labels')
        words = f.read(int.from_bytes(f.read(4), 'big')).decode().splitlines()
    if len(words) != 16382 or len(set(words)) != 16382:
        raise ValueError('unexpected daily vocabulary')
    approved = {w for w in words if len(w) <= 4 and not BLOCK.search(w)}
    ordered = [w for w in words if w in approved]
    labels = ordered[:10862]
    raw = memoryview(phrases.read_bytes())
    magic, _, alphabet, rows, crc = struct.unpack_from('>4s4I', raw)
    raw = raw[20:]
    if magic != b'PDL1' or zlib.crc32(raw) != crc:
        raise ValueError('invalid dialogue table')
    chars = []
    for _ in range(alphabet):
        _, ch, n = struct.unpack_from('>IHB', raw)
        chars.append(chr(ch))
        raw = raw[7+n:]
    endings = collections.Counter()
    for _ in range(rows):
        length, kind = raw[0] & 15, raw[0] >> 4
        text = ''.join(chars[id_] for id_ in struct.unpack_from(f'>{length}H', raw, 8))
        if length <= 4 and kind >= 2:
            endings[text] += 4 * raw[1]
        # Attestation across different phrases is useful even if the
        # ending would not stand alone as a dictionary entry ("了吗").
        # Only take tails of closed-list phrases, never raw chat fragments.
        for k in range(2, min(5, length)):
            suffix = text[-k:]
            if re.search(r'傻|蠢|丑|死|操|滚|笨|贱|屎|骂|妈的|垃圾|白痴|脑残', suffix):
                continue
            score = raw[1] + (raw[k+3] if length-k >= 2 else 0)
            endings[suffix] += score if k <= 3 else score // 2
        raw = raw[8+2*length:]
    known = set(labels)
    for w in sorted(endings, key=lambda w: (-endings[w], w)):
        if len(labels) >= SIZE-2:
            break
        if w not in known and not BLOCK.search(w):
            labels.append(w)
            known.add(w)
    if len(labels) != SIZE-2 or not all(re.fullmatch('[一-鿿]{1,4}', w) for w in labels):
        raise ValueError('invalid labels')
    return ('\n'.join(labels)+'\n').encode()


def prepare(folder, args):
    _, files = sources(args.streams)
    labels = vocabulary(args.daily, args.phrases)
    folder.mkdir(parents=True, exist_ok=True)
    (folder/'labels').write_bytes(labels)
    exe = folder/'continuations'
    subprocess.run(['rustc', '-O', '--edition=2021', HERE/'continuations.rs', '-o', exe], check=True)
    subprocess.run([exe, folder, *files], check=True)


def save(model, labels, path):
    # quantize updates weights in place for the training library's own tests.
    import copy
    body = struct.pack('>I', len(labels)) + labels + copy.deepcopy(model).cpu().eval().quantize()
    raw = struct.pack('>4sI', b'PDC1', zlib.crc32(body)) + body
    path.write_bytes(raw)
    print(path, len(raw), hashlib.sha256(raw).hexdigest(), flush=True)


def train(folder, args):
    labels = (folder/'labels').read_bytes()
    if labels != vocabulary(args.daily, args.phrases):
        raise ValueError('stale vocabulary')
    files = [np.memmap(folder/f'{i}.ids', dtype='<u2', mode='r').reshape(-1, WINDOW, 3) for i in range(4)]
    torch.manual_seed(SEED)
    rng = np.random.default_rng(SEED)
    cuda = args.device == 'cuda'
    model = Next(SIZE, DIM, HIDDEN, WINDOW).to(args.device).train()
    opt = torch.optim.AdamW(model.parameters(), lr=.003, betas=(.9,.98), weight_decay=.01, fused=cuda)
    start = time.monotonic()
    loss_sum = torch.zeros((), device=args.device)
    for step in range(1, args.steps+1):
        counts = rng.multinomial(args.batch, [.85,.06,.04,.05])
        rows = np.concatenate([stream[rng.integers(len(stream), size=k)] for k,stream in zip(counts, files)])
        x = np.zeros((args.batch, WINDOW+1), dtype='i8')
        x[:,1:] = rows[:,:,0]
        y = rows[:,:,1]
        suffix = rows[:,:,2]
        # Present both possible answers when a phrase ends with two words.
        use_tail = (suffix != 0) & ((y == 0) | (rng.random(y.shape)<.57))
        target = np.where(use_tail, suffix, y)
        use = (target!=0) & ((target<32768) | (rng.random(y.shape)<.32))
        idx = np.flatnonzero(use)
        y = (target.reshape(-1)[idx] & 0x7fff).astype('i8') - 2
        inputs, at, targets = [torch.from_numpy(a).to(args.device) for a in (x,idx,y)]
        opt.zero_grad(set_to_none=True)
        opt.param_groups[0]['lr'] = .003 * min(1., step/400) * (.04+.96*math.cos(.5*math.pi*step/args.steps)**2)
        with torch.autocast(device_type='cuda', dtype=torch.bfloat16, enabled=cuda):
            h = model.gru(model.drop(model.emb(inputs)))[0]
            z = h[:,1:].reshape(-1,HIDDEN).index_select(0,at)
            output = F.linear(model.norm(model.proj(model.drop(z))), model.emb.weight[2:], model.bias)
            loss = F.cross_entropy(output, targets)
        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(),1.)
        opt.step()
        loss_sum += loss.detach()
        if step in (1,50,args.steps) or step%1000==0:
            print(f'{step}/{args.steps} n={len(y)} average={loss_sum.item()/step:.4f} '
                  f'loss={loss.item():.4f} elapsed={time.monotonic()-start:.1f}s', flush=True)
        if args.save and step % args.save==0 and step<args.steps:
            save(model, labels, args.output.with_suffix(f'.{step}.bin'))
    save(model, labels, args.output)


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('output', type=Path)
    cli.add_argument('--streams', type=Path, default=ROOT/'data/daily/out')
    cli.add_argument('--daily', type=Path, default=ROOT/'prediction/daily-zh.bin')
    cli.add_argument('--phrases', type=Path, default=ROOT/'prediction/dialogue-zh.bin')
    cli.add_argument('--device', choices=['cuda','cpu'], default='cuda')
    cli.add_argument('--steps', type=int, default=64000)
    cli.add_argument('--batch', type=int, default=384)
    cli.add_argument('--save', type=int, default=0)
    args = cli.parse_args()
    with tempfile.TemporaryDirectory() as path:
        prepare(Path(path), args)
        train(Path(path), args)
