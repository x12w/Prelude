"""Adapt the shipped three-headed key predictor to public daily text.

The caller supplies the previous release checkpoint, never user key history.
Rows use the Android mode separator and reserve room for the current word.
"""
import argparse
import copy
import json
import math
import os
from pathlib import Path
import random
import re
import sys
import time

import numpy as np
from pypinyin import lazy_pinyin
import torch
import torch.nn.functional as F

from sources import ROOT, verify

sys.path.insert(0, str(ROOT / 'training'))
from train_keys import CONTEXT, ENGLISH, PINYIN, T9, Keys, LastPosition, row, TO_DIGITS

SEED = 813632
BASE = '016bef77492e8243bfe317e7f65d07699fb2a1116d69ded67110b9ab12708b11'


def sample(work, split, limit, rng):
    """Uniform sentence sample without materializing a corpus in RAM."""
    n = json.loads((work / 'stats.json').read_text())[split]
    take = min(n, limit)
    with (work / (split + '.lines')).open(encoding='utf-8') as f:
        for s in f:
            if rng.random() * n < take:
                yield s.strip()
                take -= 1
                if not take:
                    break
            n -= 1
    if take:
        raise ValueError('incomplete split: ' + split)


def pinyin(text, rng, balanced=False, adapt=False):
    parts = [s for s in text.replace(' ', '').split('，') if len(s) >= 2]
    if not parts:
        return
    part = rng.choice(parts)
    syllables = lazy_pinyin(part)
    if not all(re.fullmatch('[a-z]+', s) for s in syllables):
        return
    # Include beginnings and later spans of long messages. Full, initial and
    # mixed input share a vocabulary, as on both pinyin layouts.
    start = 0 if rng.random() < .52 else rng.randrange(len(syllables)-1)
    syllables = syllables[start:start+24]
    mode = rng.random()
    initial = .12 if adapt else .36 if balanced else .16
    if mode < initial:
        syllables = [s[0] for s in syllables]
    elif mode < (.55 if adapt else .62 if balanced else .47):
        rate = rng.uniform(.23,.68) if adapt else .45
        syllables = [s[0] if rng.random() < rate else s for s in syllables]
    split = rng.randint(1, min(len(syllables)-1, 5)) if rng.random() < .53 else 0
    prev, now = ''.join(syllables[:split])[-12:], ''.join(syllables[split:])
    # The mode token must always be present, including for cropped prefixes.
    if adapt and len(now) > CONTEXT:
        # A long active composition pushes the accepted history out of the
        # app's key window. Include such endings, not just the first 24 keys.
        offset = rng.randint(1, len(now)-CONTEXT) if rng.random() < .55 else 0
        prev, now = ('' if offset else prev), now[offset:offset+CONTEXT]
    elif len(now) > CONTEXT and rng.random() < .38:
        offset = rng.randint(1, len(now)-CONTEXT)
        prev, now = '', now[offset:]
    spans = [prev, now] if prev else [now]
    yield row(spans, PINYIN)
    if (balanced or adapt) and mode < initial:
        # No abbreviated input is assumed by the nine-key evaluation.
        return
    if rng.random() < ((.92 if mode>=.55 else .33) if adapt else .86 if balanced else .64):
        yield row([s.translate(TO_DIGITS) for s in spans], T9)


def english(text, rng):
    words = text.replace("'", '').split()
    j = rng.randrange(len(words))
    spans = [words[j]]
    if j and rng.random() < .65:
        spans.insert(0, words[j-1][-12:])
    yield row(spans, ENGLISH)


def population(work, training, balanced=False, adapt=False):
    rng = random.Random(SEED + int(training) + 100*int(adapt))
    suffix = 'train' if training else 'valid'
    buf = bytearray()
    for lang, convert, sizes in [
            ('zh', pinyin, {'': 660000, 'daily.': 11000, 'travel.': 16000, 'general.': 68000}),
            ('en', english, {'': 365000, 'daily.': 11000, 'general.': 205000})]:
        for prefix, limit in sizes.items():
            if not training and lang == 'zh' and prefix == 'general.':
                continue
            if training and (balanced or adapt) and prefix not in ('travel.','daily.'):
                limit = int(limit*2.5)
            name = prefix + suffix
            start = len(buf)
            for text in sample(work / lang, name, limit if training else (3500 if not prefix else 1100), rng):
                spans = pinyin(text, rng, balanced, adapt) if training and lang=='zh' else convert(text,rng)
                for keys in spans:
                    buf.extend(keys)
            print(lang, name, (len(buf)-start)//(CONTEXT+1), flush=True)
    return torch.from_numpy(np.frombuffer(buf, 'u1').reshape(-1, CONTEXT+1))


@torch.no_grad()
def rates(net, valid):
    net.eval()
    stats = torch.zeros((3, 3), dtype=torch.long)
    for batch in valid.split(128):
        y = batch[:, 1:] - 4
        hit = net(batch[:, :-1].to(next(net.parameters()).device)).topk(3).indices.cpu().eq(y[:, :, None])
        for mode in range(1, 4):
            mask = (batch[:, :1] == mode) & (y >= 0)
            stats[mode-1] += torch.stack((mask.sum(), (hit[:, :, 0] & mask).sum(),
                                         (hit.any(-1) & mask).sum()))
    return stats.numpy()


def export(net, output):
    net.cpu()
    torch.onnx.export(LastPosition(net.eval()), (torch.tensor([[PINYIN, 17, 12]]),),
                      str(output/'keys.onnx'), input_names=['ids'], output_names=['probabilities'],
                      opset_version=17, dynamo=False, dynamic_axes={'ids': {1: 'length'}})


def combine(checkpoints, output, share=.75):
    """Two fine-tunes from the *same* starting state. Only one model runs on Android."""
    if not 0 <= share <= 1 or len(checkpoints)!=2:
        raise ValueError('expected two checkpoints and a mixing coefficient')
    net = Keys(heads=True, width=96, depth=4)
    a,b = (torch.load(path,map_location='cpu',weights_only=True) for path in checkpoints)
    net.load_state_dict(a)
    net.load_state_dict(b)
    result = {}
    for name, value in a.items():
        if torch.equal(value,b[name]):
            result[name] = value
        elif not (value.is_floating_point() and torch.isfinite(value).all() and torch.isfinite(b[name]).all()):
            raise ValueError('inconsistent key mask or non-finite input')
        else:
            result[name] = torch.lerp(value,b[name],share)
    net.load_state_dict(result)
    output.mkdir(exist_ok=True,parents=True)
    torch.save(result,output/'keys.pt')
    export(net,output)


def stroke_weights(inputs, targets, current):
    """Downweight the previous span while leaving the last mode token active.

    The first warm-start round only discounted the initial prediction in
    two-span examples. Preserve that round for reproducibility. In the final
    fit a later mode marker makes *all* preceding keys historical.
    """
    markers = (inputs>0) & (inputs<4)
    remaining = markers.flip(1).long().cumsum(1).flip(1)
    previous = (remaining-markers.long()>0) if current else (remaining>1)
    return (targets>=0).float() * (1.-.8*previous.float())


def fit(args):
    args.output.mkdir(parents=True, exist_ok=True)
    torch.manual_seed(SEED)
    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    torch.use_deterministic_algorithms(True)
    if args.combine:
        combine(args.combine,args.output)
        return
    if args.rows:
        data = np.fromfile(args.rows,dtype='u1').reshape(-1,CONTEXT+1)
        if not len(data) or data.max()>=38 or not np.isin(data[:,0],[1,2,3]).all():
            raise ValueError('invalid numeric training rows')
        train = torch.from_numpy(data)
    else:
        train = population(args.work, True, args.balanced, args.adapt)
    if args.prepare:
        train.numpy().tofile(args.output/'train.u8')
        return
    valid = population(args.work, False).long()
    if args.device=='cuda':
        os.environ.setdefault('CUBLAS_WORKSPACE_CONFIG', ':4096:8')
        torch.cuda.set_per_process_memory_fraction(.20)
    net = Keys(heads=True, width=96, depth=4) if args.wide else Keys(heads=True)
    if args.initial or not args.wide:
        if not args.initial:
            verify(args.checkpoint, BASE)
        net.load_state_dict(torch.load(args.initial or args.checkpoint,map_location='cpu',weights_only=True))
    net.to(args.device)
    opt = torch.optim.AdamW(net.parameters(), lr=args.lr, weight_decay=.01)
    best, selected, history = -1, -1, []
    begin = time.monotonic()
    end = args.until or args.steps
    for step in range(end+1):
        if step:
            start = time.monotonic()
            net.train()
            warmup = 1400 if args.wide else 280
            opt.param_groups[0]['lr'] = args.lr * min(1, step/warmup) * (.54 + .46*math.cos(math.pi*step/args.steps))
            batch = train[torch.randint(len(train), (args.batch,))].long().to(args.device)
            targets = (batch[:, 1:]-4).clamp_min(-1)
            logits = net(batch[:, :-1])
            if args.adapt or args.current:
                # Balance short English examples against longer pinyin sequences.
                raw = F.cross_entropy(logits.transpose(1,2),targets,ignore_index=-1,reduction='none')
                weights = stroke_weights(batch[:,:-1],targets,args.current)
                loss = ((raw*weights).sum(1)/weights.sum(1).clamp_min(1)).mean()
            else:
                loss = F.cross_entropy(logits.flatten(0, 1), targets.flatten(), ignore_index=-1)
            opt.zero_grad(set_to_none=True)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(net.parameters(), 1., error_if_nonfinite=True)
            opt.step()
            if args.duty < 1:
                if args.device=='cuda':
                    torch.cuda.synchronize()
                time.sleep((time.monotonic()-start)*(1/args.duty-1))
        if step % (2000 if args.wide else 500) == 0 or step == end:
            counts = rates(net, valid)
            score = np.mean((counts[:, 1] + .4*counts[:, 2]) / counts[:, 0])
            history.append(dict(step=step, counts=counts.tolist(), score=float(score)))
            print('%d %.1fs' % (step, time.monotonic()-begin), counts[:,1]/counts[:,0], float(score), flush=True)
            if score > best:
                best, selected = score, step
                state = copy.deepcopy(net.state_dict())
                torch.save(state, args.output/'keys.pt')
    (args.output / 'trace.json').write_text(json.dumps(dict(chosen=selected, trace=history))+'\n')
    net.load_state_dict(state)
    export(net,args.output)
    print('selected', selected, flush=True)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('work', type=Path)
    p.add_argument('checkpoint', type=Path, help='legacy key checkpoint. Use - for new wide training')
    p.add_argument('output', type=Path)
    p.add_argument('--threads', type=int, default=1)
    p.add_argument('--steps', type=int, default=22000)
    p.add_argument('--until', type=int, help='end this training stage early without shortening the LR schedule')
    p.add_argument('--lr', type=float, default=.00085)
    p.add_argument('--balanced', action='store_true', help='oversample initials on the letter layout')
    p.add_argument('--adapt', action='store_true', help='fresh mixed inputs with per-example normalization')
    p.add_argument('--current', action='store_true', help='lower loss weight on all previously accepted keys')
    p.add_argument('--prepare', action='store_true', help='only export numeric training rows')
    p.add_argument('--rows', type=Path, help='replay the public IDs written by --prepare')
    p.add_argument('--initial', type=Path)
    p.add_argument('--combine', type=Path, nargs=2, metavar=('BALANCED','ADAPTED'),
                   help='average two wide branches (25%% balanced, 75%% adapted) and export')
    p.add_argument('--batch', type=int, default=128)
    p.add_argument('--device', choices=['cpu','cuda'], default='cpu')
    p.add_argument('--duty', type=float, default=1.)
    p.add_argument('--wide', action='store_true', help='train a larger three-head network from scratch')
    args=p.parse_args()
    if args.until is not None and not 1 <= args.until <= args.steps:
        p.error('--until must be within this training schedule')
    if not 0 < args.duty <= 1 or min(args.batch,args.steps,args.threads)<=0:
        p.error('invalid schedule')
    if args.adapt and args.balanced:
        p.error('choose one key sampling strategy')
    fit(args)
