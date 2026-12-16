"""Train, select on validation only, export, then evaluate the dequantized checkpoint."""
import argparse
import copy
import hashlib
import json
import math
import os
from pathlib import Path
import time

import numpy as np
import torch
from torch.nn import functional as F

from recurrent import network

SEED = 841521


class Rows:
    """Sentence-bounded ID streams. 0=BOS, 1=unknown token or space. Neither is a label."""
    def __init__(self, work, name, kind, model, inside=0, tails_only=False, multi_only=False,
                 closing=0.):
        data = np.fromfile(work / f'{name}.{kind}', dtype='u1' if model.keys else '<u2')
        self.start = np.flatnonzero(data == 0).astype('i4')
        if len(self.start) == 0 or self.start[0] != 0:
            raise ValueError(f'{name}: bad start')
        self.length = np.diff(self.start, append=len(data)).astype('i4') - 1
        data[data >= model.size] = 1
        self.x = np.pad(data, (0, model.window + 1))
        self.y = self.x
        if work.name == 'zh' and kind == 'words':
            labels = np.fromfile(work / f'{name}.labels', dtype='<u2')
            if len(labels) != len(data) or labels.max() >= model.size:
                raise ValueError('unaligned word labels')
            if inside or tails_only:
                tails = np.memmap(work / f'{name}.tails', dtype='<u2', mode='r')
                if len(labels)!=len(tails) or tails.max()>=model.size:
                    raise ValueError('unaligned word suffixes')
                multi = np.array([False, False] + [
                    len(w)>1 for w in (work/'pack/vocab.txt').read_text().splitlines()
                ]) if multi_only else None
                if multi is not None and len(multi) != model.size:
                    raise ValueError('unaligned suffix vocabulary')
                rng = np.random.default_rng(SEED+101)
                for i in range(0,len(labels),1<<20):
                    a = labels[i:i+(1<<20)]
                    b = tails[i:i+(1<<20)]
                    if np.any((a!=0) & (b!=0)):
                        raise ValueError('overlapping targets')
                    if tails_only:
                        # A following tail means there are still at least two
                        # characters to enter. Retain unknown labels as misses.
                        if multi_only:
                            next_tail = tails[i+1:i+1+len(a)]
                            a[:] = 0
                            a[:len(next_tail)] = np.where(next_tail > 0, b[:len(next_tail)], 0)
                        else:
                            a[:] = b
                    else:
                        draw = rng.random(len(b), dtype='f4')
                        choose = (b>1) & (draw<inside)
                        if multi is not None:
                            # Sample the last missing character less frequently
                            # than longer completions. Do not mask whole words.
                            choose &= multi[b] | (draw<closing)
                        a[choose] = b[choose]
            self.y = np.pad(labels, (0, model.window + 1))

    def take(self, indices, rng, length):
        n = self.length[indices]
        # Leave room for the first *real* context token when cropping a long sequence.
        offset = (rng.random(len(indices)) * np.maximum(n - length + 1, 1)).astype('i4')
        ix = self.start[indices] + offset
        pos = ix[:, None] + np.arange(length)
        x, y = self.x[pos], self.y[pos + 1]
        valid = np.arange(length) < (n - offset)[:, None]
        # Never feed tokens from the next sentence even in masked padding.
        x[~valid] = 0
        y[~valid] = 0
        x[:, 0] = 0
        return x, y


class Mixture:
    def __init__(self, work, kind, net, inside=0, multi_only=False, long_ratio=0., supplement=0.,
                 closing=0.):
        self.length = net.window + 1
        self.pools = []
        lang = work.name
        ratios = {'zh': .035, 'en': .045, 'ko': .06, 'ja': .085}
        daily = ratios.get(lang, .06)
        def stream(name):
            return Rows(work, name, kind, net, inside, multi_only=multi_only, closing=closing)
        base = stream('train')

        def add(rows, ratio, begin=0, end=None):
            self.pools.append((rows, ratio, begin, end or len(rows.start)))

        if lang == 'ko':
            groups = json.loads((work/'stats.json').read_text())['base']['groups']
            edge = groups['core']
            last = len(base.start) - groups['casual']
            add(base, .39, 0, edge)
            add(base, .32, edge, last)
            add(base, 1 - daily - .71, last)
        elif lang in ('zh', 'en'):
            general = .08 if lang == 'zh' else .38
            travel = .045 if lang == 'zh' else 0
            add(base, 1 - daily - general - travel - long_ratio - supplement)
            if supplement:
                add(stream('supplement.train'),supplement)
            if long_ratio:
                # Re-use full natural sentences. No padding with other messages.
                longer = copy.copy(base)
                keep = base.length >= (23 if lang=='zh' else 13)
                longer.start, longer.length = base.start[keep], base.length[keep]
                if not len(longer.start):
                    raise ValueError('no long utterances')
                add(longer, long_ratio)
            add(stream('general.train'), general)
            if travel:
                add(stream('travel.train'), travel)
        else:
            add(base, 1 - daily)
        add(stream('daily.train'), daily)
        self.ratios = [p[1] for p in self.pools]

    def batch(self, rng, count):
        xs, ys = [], []
        for (rows, _, low, high), n in zip(self.pools, rng.multinomial(count, self.ratios)):
            if n:
                x, y = rows.take(rng.integers(low, high, size=n), rng, self.length)
                xs.append(x)
                ys.append(y)
        x, y = (np.concatenate(a) for a in (xs, ys))
        width = np.flatnonzero(np.any(y > 1, axis=0))[-1] + 1
        return tuple(torch.from_numpy(a[:, :width].astype('i8')) for a in (x, y))


@torch.no_grad()
def evaluate(net, rows, limit):
    # Use one sample of individual positions, not just known words or short sentences.
    # Words with ID 1 count as misses. Space in a key stream is not a key target.
    gen = np.random.default_rng(SEED + 19)
    label = rows.y
    positions = np.flatnonzero(label > (1 if net.keys else 0))
    if len(positions) > limit:
        positions = np.sort(gen.choice(positions, limit, replace=False))
    net.eval()
    device = next(net.parameters()).device
    hits = np.zeros((2, 4), dtype=np.int64)
    window = net.window
    history = np.arange(window, 0, -1)
    for start in range(0, len(positions), 128):
        pos = positions[start:start+128]
        left = rows.start[np.searchsorted(rows.start, pos, side='right')-1]
        length = np.minimum(pos-left-1, window)
        # Right-pad and gather the last *real* hidden state, matching the Java GRU.
        ix = pos[:, None] - length[:, None] + window - history
        x = rows.x[ix].astype('i8')
        x[np.arange(window) >= length[:, None]] = 0
        x = torch.from_numpy(np.pad(x, ((0, 0), (1, 0))))
        y = torch.from_numpy(label[pos].astype('i8')) - 2
        mask = torch.arange(window+1) == torch.from_numpy(length[:, None])
        out = net(x.to(device), mask.to(device)).topk(5).indices.cpu().eq(y[:, None])
        longest = torch.from_numpy(length >= (12 if net.keys or net.size == 16384 else 6))
        for j, keep in enumerate((torch.ones_like(longest), longest)):
            hits[j] += [keep.sum().item(), (out[:, 0] & keep).sum().item(),
                        (out.any(1) & keep).sum().item(), ((y >= 0) & keep).sum().item()]
    def result(row):
        return dict(zip(('n', 'top1', 'top5', 'known'), map(int, row)))
    return {'all': result(hits[0]), 'long': result(hits[1])}


def merit(counts):
    def part(kind):
        row = counts[kind]
        return (row['top1'] + .4 * row['top5']) / max(row['n'], 1)
    return .55 * part('all') + .45 * part('long')


@torch.no_grad()
def references(net, rows, path):
    rng = np.random.default_rng(SEED + 4)
    out = []
    for length in range(16):
        n = min(int(rows.length.max()), (length * net.window + 7) // 15)
        j = rng.choice(np.flatnonzero(rows.length >= n))
        start = rows.start[j] + 1
        ids = rows.x[start:start+n].astype('i8')
        x = torch.from_numpy(np.r_[0, ids]).view(1, -1)
        probs = net(x)[0, -1].softmax(-1)
        out.append(' '.join(map(str, np.pad(ids, (net.window-n, 0)))) + ' | ' +
                   ' '.join(map(str, probs.numpy())) + '\n')
    path.write_text(''.join(out))


def train(args):
    work, kind = args.work, args.kind
    pack = work / 'pack'
    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    torch.manual_seed(args.seed)
    torch.use_deterministic_algorithms(True)
    rng = np.random.default_rng(args.seed)
    if args.device == 'cuda':
        os.environ.setdefault('CUBLAS_WORKSPACE_CONFIG', ':4096:8')
        torch.cuda.set_per_process_memory_fraction(.24)
    compact = args.attention and work.name in ('de','es','fr','ja','ko','pt','ru')
    if compact:
        from attention import Compact
        net = Compact()
    elif args.attention:
        from attention import Attention
        net = Attention(size=12288,window=32) if work.name=='en' else Attention(
            width=args.width, heads=args.width//32, window=args.window or 64, layers=args.layers,
            vocabulary=pack/'vocab.txt' if args.lexical else None)
    else:
        net = network(work.name, kind, pack)
        if args.window:
            net.window = args.window
    net.to(args.device)
    if args.initial:
        net.load_state_dict(torch.load(args.initial, map_location='cpu', weights_only=True))
    mix = Mixture(work, kind, net, args.inside, args.multi_only, args.long_ratio, args.supplement,
                  closing=args.closing)
    weights = {'valid': .7, 'daily.valid': .3}
    if work.name == 'ko':
        weights = {'valid': .4, 'chat.valid': .4, 'daily.valid': .2}
    if work.name == 'en':
        weights = {'valid': .4, 'general.valid': .4, 'daily.valid': .2}
    if work.name == 'zh':
        weights = {'valid': .65, 'travel.valid': .2, 'daily.valid': .15}
    dev = {name: Rows(work, name, kind, net) for name in weights}
    if args.inside:
        for name, weight in list(weights.items()):
            dev[name+'.inside'] = Rows(work,name,kind,net,tails_only=True, multi_only=args.multi_only)
            weights[name] = weight*.78
            weights[name+'.inside'] = weight*.22
    batch = args.batch or (128 if net.keys else 80)
    lr = args.lr or (.005 if net.keys else .0035)
    validation = net
    if args.soft:
        from distill import Distillation
        mix = Distillation(mix,args)
        validation = copy.deepcopy(net)
    optimizer = torch.optim.AdamW(net.parameters(), lr=lr, weight_decay=.015)
    start = time.monotonic()
    best, selected, trace = -1, 0, []
    steps = args.steps
    interval = max(1, steps // args.checks)
    count = 0
    dest = args.output or work
    (dest / 'pack').mkdir(parents=True, exist_ok=True)
    end = args.until or steps
    for step in range(1, end + 1):
        begin = time.monotonic()
        net.train()
        warmup = max(1,steps//20) if args.attention else min(400,max(1,steps//10))
        optimizer.param_groups[0]['lr'] = lr * min(step / warmup, 1) * (
            .55 + .45*math.cos(math.pi*step/steps))
        x, y = mix.batch(rng, batch)
        mask = y > 1
        gold = (y[mask] - 2).to(args.device)
        with torch.autocast(device_type=args.device, enabled=args.device == 'cuda', dtype=torch.bfloat16):
            logits = net(x.to(args.device), mask.to(args.device))
            loss = mix.loss(logits,gold,y) if args.soft else F.cross_entropy(logits,gold)
        optimizer.zero_grad(set_to_none=True)
        loss.backward()
        torch.nn.utils.clip_grad_norm_(net.parameters(), 1. if args.attention else 1.5, error_if_nonfinite=True)
        optimizer.step()
        if args.soft and step%16==0:
            # Score the slowly moving weights on validation and export those
            # same weights. The optimizer continues to update the student.
            with torch.no_grad():
                torch._foreach_lerp_(list(validation.parameters()),list(net.parameters()),.023)
        count += gold.numel()
        if args.duty < 1:
            # Let a shared workstation keep serving foreground graphics.
            if args.device == 'cuda':
                torch.cuda.synchronize()
            time.sleep((time.monotonic() - begin) * (1 / args.duty - 1))
        if step == 1 or step % 250 == 0 or step == end:
            elapsed = time.monotonic() - start
            print(f'{step} loss={loss.item():.4f} labels={count} elapsed={elapsed:.1f}s {count/elapsed:.0f}/s',
                  flush=True)
        if step % interval == 0 or step == end:
            report = {name: evaluate(validation, rows, args.limit) for name, rows in dev.items()}
            score = sum(weights[k] * merit(report[k]) for k in dev)
            trace.append(dict(step=step, score=score, valid=report))
            print('validation', step, round(score, 6), {k: round(merit(report[k]), 5) for k in dev}, flush=True)
            if score > best:
                best, selected = score, step
                state = copy.deepcopy(validation.state_dict())
                torch.save(state, dest / f'{kind}.pt')
            interim = dict(chosen=selected, labels=count, trace=trace)
            (dest / f'{kind}.trace.json').write_text(json.dumps(interim, sort_keys=True)+'\n')
    net.load_state_dict(state)
    net.cpu().eval()
    if args.paths:
        from attention_export import export
        data = export(net,paths=True,integer_output=args.integer_output)
    else:
        data = net.quantize()
    if args.attention and not compact:
        from attention_export import save_rotary, verify
        verify(net,data)
        save_rotary(net,dest)
    (dest / 'pack' / f'{kind}.bin').write_bytes(data)
    report = dict(chosen=selected, labels=count, trace=trace,
                  sha256=hashlib.sha256(data).hexdigest(), bytes=len(data),
                  quantized={name: evaluate(net, rows, args.limit) for name, rows in dev.items()})
    (dest / f'{kind}.json').write_text(json.dumps(report, sort_keys=True) + '\n')
    references(net, dev['valid'], dest / f'{kind}.vectors')
    print('selected', selected, len(data), report['quantized'], flush=True)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('work', type=Path)
    p.add_argument('kind', choices=['words', 'keys'])
    p.add_argument('--steps', type=int, required=True)
    p.add_argument('--until', type=int, help='export a checkpoint before the scheduled cosine decay ends')
    p.add_argument('--batch', type=int)
    p.add_argument('--threads', type=int, default=1)
    p.add_argument('--checks', type=int, default=8)
    p.add_argument('--limit', type=int, default=12000)
    p.add_argument('--lr', type=float)
    p.add_argument('--output', type=Path)
    p.add_argument('--initial', type=Path, help='optional checkpoint for continued training')
    p.add_argument('--inside', type=float, default=0, help='fraction of word-internal labels to add (zh)')
    p.add_argument('--multi-only', action='store_true', help='only add tails of two or more characters')
    p.add_argument('--closing', type=float, default=0., help='exception rate for one-character tails')
    p.add_argument('--long-ratio', type=float, default=0, help='oversample longer training utterances')
    p.add_argument('--seed', type=int, default=SEED)
    p.add_argument('--attention', action='store_true')
    p.add_argument('--layers',type=int,choices=(4,6),default=4,help='Mandarin attention blocks')
    p.add_argument('--width', type=int, choices=(128,192), default=128,
                   help='Mandarin hidden size, using 32 dimensions per head')
    p.add_argument('--paths',action='store_true',help='export the shared-prefix Chinese decoder graph')
    p.add_argument('--integer-output', action='store_true', help='keep the Mandarin output projection in int8')
    p.add_argument('--soft', type=Path, help='Mandarin training labels created by teacher.py')
    p.add_argument('--chunks', type=int, default=440, help='number of consecutive teacher files')
    p.add_argument('--alpha', type=float, default=.21, help='additional soft loss weight')
    p.add_argument('--share', type=float, default=.21, help='fraction of rows from the teacher stream')
    p.add_argument('--boost', type=float, default=.029, help='multi-character upweighting during distillation')
    p.add_argument('--long-boost', type=float, default=.16, help='upweighting at 24+ positions')
    p.add_argument('--lexical',action='store_true',help='also read the longest complete word at each Han position')
    p.add_argument('--supplement',type=float,default=0,
                   help='fraction of additional long training turns, using the unchanged vocabulary')
    p.add_argument('--window', type=int, choices=[32,64])
    p.add_argument('--device', choices=['cpu', 'cuda'], default='cpu')
    p.add_argument('--duty', type=float, default=1.0, help='fraction of elapsed time in active train steps')
    args = p.parse_args()
    if args.until is not None and not 1 <= args.until <= args.steps:
        p.error('--until must be a training step in the specified schedule')
    if args.attention and (args.work.name not in ('zh','en','de','es','fr','ja','ko','pt','ru')
                           or args.kind!='words'):
        p.error('attention requires a supported language and whole words')
    if not 0 <= args.long_ratio <= .4 or ((args.window or args.long_ratio or args.inside)
            and (args.work.name not in ('zh','en') or args.kind!='words')):
        p.error('invalid built-in word settings')
    if args.work.name=='en' and (args.inside or args.window and (not args.attention or args.window!=32)):
        p.error('English word training uses complete words, with 32 positions for attention')
    if args.paths and (args.work.name!='zh' or not args.attention or args.window==32):
        p.error('--paths needs the 64-position Mandarin attention model')
    if args.integer_output and not args.paths:
        p.error('--integer-output requires --paths')
    if args.soft and (not args.paths or not args.initial or args.chunks<1 or
                      not 0<args.share<1 or not 0<=args.alpha<=1 or not 0<=args.boost<=1 or
                      not 0<=args.long_boost<=1 or (args.batch or 80)<2 or
                      (args.until or args.steps)<16 or args.steps<16*args.checks):
        p.error('distillation needs a Mandarin checkpoint, labels and at least 16 steps per check')
    if not 0 <= args.inside <= 1 or args.multi_only and not args.inside:
        p.error('--inside is a probability specific to Mandarin word training')
    if not 0 <= args.closing <= args.inside or args.closing and not args.multi_only:
        p.error('--closing requires --multi-only and cannot exceed --inside')
    if (args.layers!=4 or args.lexical or args.width!=128) and not (args.work.name=='zh' and args.attention):
        p.error('extra layers, width and lexical features require Mandarin attention')
    if args.width!=128 and not args.paths:
        p.error('the wider network needs the Mandarin shared-prefix decoder')
    if (not 0 <= args.supplement <= .30 or args.supplement and (
            not args.attention or args.work.name not in ('en','zh')
            or args.work.name=='en' and args.long_ratio+args.supplement>.575)):
        p.error('invalid supplementary sampling ratio or network')
    if not 0 < args.duty <= 1 or min(args.steps, args.checks, args.limit, args.threads) < 1:
        p.error('invalid training schedule')
    train(args)
