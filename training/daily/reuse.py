"""Train a small residual scorer for dictionary words mentioned earlier in the same message.

Only public *training* integer streams are read. A training row is a prefix cut
before a randomly sampled real label. Find earlier words using only the input
characters, never using the source segmentation of the prefix. Calibration is
against the frozen, quantized whole-word scorer.
"""
import argparse
import hashlib
from pathlib import Path
import struct
import time

import numpy as np
import torch
from torch import nn
from torch.nn import functional as F

from attention import Attention
from pretrained import tags

SIZE, LIMIT, FEATURES, WIDTH = 16384, 512, 19, 24
SEED = 778343


def features(vocab, counts):
    pos = tags()
    def bucket(w):
        p = pos.get(w)
        if p in ('n','nz','vn','s','nt','ns','nl','ng'):
            return 1
        if p in ('v','vi','vd','vg'):
            return 2
        if p in ('r','m','q','u','d','p','c'):
            return 3
        if p in ('nr','nrt','nrfg'):
            return 4
        return 0

    with counts.open('rb') as src:
        count = np.fromfile(src, '<u4', count=SIZE+1)
    if len(count) != SIZE+1:
        raise ValueError('missing counts')
    background = np.log((count[1:].astype('f8')+5)/(count[0]*6.)).astype('f4')
    return np.array(list(map(bucket, vocab)), dtype='u1'), background


def positions(work, groups, rng, long=False):
    for group, sample in groups:
        ids = np.memmap(work/(group+'.words'), dtype='<u2', mode='r')
        labels = np.memmap(work/(group+'.labels'), dtype='<u2', mode='r')
        left = np.flatnonzero(ids==0)
        length = np.diff(left, append=len(ids))-1
        if len(ids)!=len(labels) or length.max()>64:
            raise ValueError('unaligned streams')
        enrich = long and group=='train'
        pool = np.flatnonzero((length>=11) & (length<30)) if enrich else np.flatnonzero(length>=11)
        if len(pool)>sample:
            pool = np.sort(rng.choice(pool,sample,replace=False))
        if enrich:
            # All long training utterances, once each. Keep only one labelled
            # position per utterance, with additional weight on the last third.
            pool = np.r_[pool, np.flatnonzero(length>=30)]
        for start in range(0,len(pool),8192):
            chunk = pool[start:start+8192]
            n = length[chunk]
            ix = left[chunk,None]+np.arange(1,65)
            y = labels[np.minimum(ix, len(labels)-1)]
            # One uniformly random word boundary in the latter half. Unknown
            # gold words are negatives for every in-vocabulary hypothesis.
            begin = np.where(n>=30, 2*n//3, n//2) if enrich else n//2
            valid = (np.arange(64)>=np.maximum(7,begin)[:,None]) & (np.arange(64)<n[:,None]) & (y>0)
            at = np.argmax(valid*rng.random(valid.shape),axis=1)
            for j in np.flatnonzero(valid.any(axis=1)):
                yield ids[ix[j,0]:ix[j,at[j]]].tolist(), int(y[j,at[j]])


def mentions(h, words, index):
    n = len(h)
    matches = {}
    for i in range(n-2):
        if h[i]<2:
            continue
        s = words[h[i]]
        for j in range(i+1,min(i+5,n-1)):
            if h[j]<2:
                break
            s += words[h[j]]
            term = index.get(s)
            if term is None:
                continue
            # The latest occurrence supplies the location and neighbours.
            # Also keep the strongest parallel construction anywhere earlier.
            count,_,common = matches.get(term,(0,0,0))
            k = 0
            while k<min(3,i) and h[i-k-1]==h[n-k-1] and h[n-k-1]>1:
                k += 1
            matches[term] = (count+1,i,max(common,k))
    return matches


def lexical(h, at, length, repeats, common, logp, peak, tag, background):
    n = len(h)
    end = at+length
    prior = h[at-1] if at else 0
    after = h[end]
    return ([logp/10, (logp-background)/5, background/10, peak, length/4,
             n/64, (n-end)/64, min(1,(n-end)/10), min(3,repeats-1)/3, common/3,
             int(prior<=1), int(after==1), int(h[-1]==1), int(1 in h[end:]),
             int(h[-1]==after), int(tag==1), int(tag==2), int(tag==3), int(tag==4)],
            [x if x<LIMIT else 1 for x in (prior,after,h[-1])])


@torch.inference_mode()
def batch(model, samples, meta, words, local=64):
    tag, background = meta
    width = min(local,max(len(h) for h, *_ in samples))+1
    inputs = torch.zeros(len(samples),width,dtype=torch.long)
    mask = torch.zeros_like(inputs,dtype=torch.bool)
    for i,(h,*_) in enumerate(samples):
        h = h[-local:]
        inputs[i,1:len(h)+1] = torch.tensor(h)
        mask[i,len(h)] = True
    pred = model(inputs,mask).log_softmax(-1).numpy()
    x, ids, y = [], [], []
    for (h,ans,found), logits in zip(samples,pred):
        peak = float(np.exp(logits.max()))
        for term,(n,i,k) in found.items():
            feat, lookup = lexical(h,i,len(words[term]),n,k,float(logits[term-2]),peak,
                                   int(tag[term]),float(background[term]))
            x.append(feat)
            ids.append(lookup)
            y.append(ans==term)
    return np.array(x,dtype='f4'), np.array(ids,dtype='<i2'), np.array(y,dtype='u1')


def examples(work, counts, checkpoint, path, limit, local, long, lexical=False):
    weights = torch.load(checkpoint, map_location='cpu', weights_only=True)
    layers = sum(name.endswith('.qkv.weight') for name in weights)
    if layers not in (4,6):
        raise ValueError('unexpected number of attention layers')
    width = weights['emb.weight'].shape[1]
    if width not in (128,192):
        raise ValueError('unexpected attention width')
    model = Attention(width=width, heads=width//32, layers=layers,
                      vocabulary=work/'pack/vocab.txt' if lexical else None).eval()
    model.load_state_dict(weights)
    model.quantize()
    vocab = ['', '']+(work/'pack/vocab.txt').read_text().splitlines()
    index = {w:i for i,w in enumerate(vocab) if len(w)>1}
    meta = features(vocab,counts)
    groups = [('train',limit), ('general.train',32000), ('daily.train',15000), ('travel.train',16000)]
    samples, result = [], []
    start = time.monotonic()
    count = positives = 0
    for h,gold in positions(work,groups,np.random.default_rng(SEED),long):
        found = mentions(h,vocab,index)
        if found:
            samples.append((h,gold,found))
        if len(samples)>=192:
            result.append(batch(model,samples,meta,vocab,local))
            count += len(samples)
            positives += int(result[-1][2].sum())
            samples = []
            if len(result)%100==0:
                print(count,positives,'positive',round(time.monotonic()-start,1),'s',flush=True)
    if samples:
        result.append(batch(model,samples,meta,vocab,local))
    x, ids, y = map(np.concatenate,zip(*result))
    np.savez(path, x=x, ids=ids, y=y, tags=meta[0], background=meta[1])
    print(x.shape,'positive',y.sum(),flush=True)


class Reuse(nn.Module):
    def __init__(self):
        super().__init__()
        self.embed = nn.Embedding(LIMIT,4)
        self.hidden = nn.Linear(FEATURES+12,WIDTH)
        self.out = nn.Linear(WIDTH,1)

    def forward(self, x, ids):
        embedded = self.embed(ids).flatten(1)
        residual = self.out(F.relu(self.hidden(torch.cat((x,embedded),dim=1)))).squeeze(1)
        return 10*x[:,0] + residual


@torch.no_grad()
def references(path, vocab, output):
    """Independent numerical checks for Java. Only synthetic integer prefixes are written."""
    net = Reuse().eval()
    with path.open('rb') as src:
        if src.read(36) != b'PLR1' + hashlib.sha256(vocab.read_bytes()).digest():
            raise ValueError('wrong vocabulary')
        pos = np.fromfile(src,'u1',SIZE)
        bg = np.fromfile(src,'>f4',SIZE)
        for t in net.parameters():
            a = np.fromfile(src,'>f4',t.numel()).astype('f4')
            t.copy_(torch.from_numpy(a).reshape(t.shape))
        if src.read(1):
            raise ValueError('bad weight shape')
    rng = np.random.default_rng(SEED+1)
    with output.open('w') as dst:
        for i in range(128):
            term = int(rng.integers(2,SIZE))
            length = 2+i%4
            h = rng.integers(1,900,12+i%53).tolist()
            a = int(rng.integers(0,len(h)-length))
            starts = [a] if a<length or i%2 else [0,a]
            if i%3==0:
                h[a+length] = 1
            if i%5==0:
                h[-1] = 1
            k = min(3,a,i%4)
            if k:
                h[-k:] = h[a-k:a]
            shared = 0
            while shared<min(3,a) and h[-shared-1]>1 and h[a-shared-1]==h[-shared-1]:
                shared += 1
            prior = float(np.float32(np.exp(rng.uniform(-22,-2))))
            peak = float(np.float32(rng.uniform(.15,.9)))
            x,ids = lexical(h,a,length,len(starts),shared,float(np.log(prior)),peak,
                            int(pos[term]),float(bg[term]))
            score = net(torch.tensor([x]),torch.tensor([ids])).sigmoid().item()
            print(term,length,prior,peak,score,','.join(map(str,starts)),*h,file=dst)


def train(features, vocab, output, epochs):
    torch.manual_seed(SEED)
    with np.load(features,allow_pickle=False) as data:
        x = torch.from_numpy(data['x'])
        ids = torch.from_numpy(data['ids']).long()
        y = torch.from_numpy(data['y']).float()
        pos, bg = data['tags'],data['background']
    model = Reuse()
    opt = torch.optim.AdamW(model.parameters(), lr=.008, weight_decay=.002)
    for epoch in range(epochs):
        model.train()
        loss_sum = 0.
        opt.param_groups[0]['lr'] = .008*(1-.9*epoch/epochs)
        for batch_ids in torch.randperm(len(x)).split(4096):
            score = model(x[batch_ids],ids[batch_ids])
            loss = F.binary_cross_entropy_with_logits(score,y[batch_ids])
            opt.zero_grad(set_to_none=True)
            loss.backward()
            opt.step()
            loss_sum += loss.item()*len(batch_ids)
        print('epoch',epoch+1,'loss',round(loss_sum/len(x),6),flush=True)
    with output.open('wb') as out:
        out.write(b'PLR1'+hashlib.sha256(vocab.read_bytes()).digest())
        out.write(pos.tobytes())
        out.write(bg.astype('>f4').tobytes())
        for t in model.parameters():
            out.write(t.detach().cpu().numpy().astype('>f4').tobytes())


if __name__=='__main__':
    p = argparse.ArgumentParser(description=__doc__)
    for arg in ('work','counts','checkpoint','examples','output'):
        p.add_argument(arg,type=Path)
    p.add_argument('--limit',type=int,default=640000)
    p.add_argument('--threads',type=int,default=4)
    p.add_argument('--epochs',type=int,default=9)
    p.add_argument('--local',type=int,default=64,choices=[32,40,50,64])
    p.add_argument('--long',action='store_true',help='enrich rare longer prefixes')
    p.add_argument('--lexical',action='store_true',help='use the PLQ2 input representation')
    p.add_argument('--reuse',action='store_true')
    p.add_argument('--vectors',type=Path,help='write synthetic parity rows for DailyWordsTest')
    p.add_argument('--vectors-only',action='store_true',help='check an existing PLR1 export')
    args = p.parse_args()
    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    if not args.reuse and not args.vectors_only:
        examples(args.work,args.counts,args.checkpoint,args.examples,args.limit,args.local,args.long,args.lexical)
    torch.set_num_threads(1)
    if not args.vectors_only:
        train(args.examples,args.work/'pack/vocab.txt',args.output,args.epochs)
    if args.vectors:
        references(args.output,args.work/'pack/vocab.txt',args.vectors)
