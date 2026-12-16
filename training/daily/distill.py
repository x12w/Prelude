"""Mix partial next-word distributions with observed Mandarin completions.

Training only. Teacher IDs refer to a subset of the fixed student dictionary.
Rows are identified by offsets in the training stream, never by test text.
"""
import json

import numpy as np
import torch
from torch.nn import functional as F

from teacher import DEFAULT, LARGE, PART, TOP, specification


def read_part(path, base, allowed, offset):
    with np.load(path, allow_pickle=False) as data:
        x, n = data['starts'].astype('i8'), data['length'].astype('i4')
        sentence, pos = data['sentence'].astype('i4'), data['prefix'].astype('i4')
        p, labels = data['probs'], data['ids']
    if (x.ndim!=1 or not 1<=len(x)<=PART or x.shape!=n.shape or
            n.min()<1 or n.max()>64 or x.min()<0 or (x+n+1).max()>=len(base.x) or
            sentence.ndim!=1 or not len(sentence) or pos.shape!=sentence.shape or
            sentence.min()<0 or sentence.max()>=len(x) or pos.min()<5 or np.any(pos>=n[sentence]) or
            p.shape!=(len(pos),TOP) or labels.shape!=p.shape or labels.dtype.kind!='u' or
            labels.max()>=allowed or not np.isfinite(p).all() or p.min()<0 or
            p.sum(1,dtype='f4').max()>1.002 or np.any(base.x[x]) or np.any(base.x[x+n+1])):
        raise ValueError(f'unaligned or corrupt teacher distributions in {path}')
    index = np.full((len(x),65),-1,dtype='i4')
    index[sentence,pos] = offset + np.arange(len(pos))
    if np.count_nonzero(index>=0)!=len(pos):
        raise ValueError('duplicate teacher position')
    # Leave short contexts and word-internal labels to the original objective.
    index[:,:7] = -1
    return index, x, n, labels, p


def partial_loss(logits, selected, probs):
    # Conditional probability among *all* eligible tokens. The teacher only
    # stores the top 24 and the rest form one additional event. Renormalizing
    # just the stored probabilities would give weak guesses too much weight.
    total = probs.sum(1)
    p = probs / total.clamp_min(1)[:,None]
    q = logits.float().log_softmax(-1).gather(1,selected)
    extra = -(p*q).sum(1) - (1-total).clamp_min(0)*(1-q.exp().sum(1)).clamp_min(1.e-6).log()
    confidence = (p.max(1).values+.025).sqrt().clamp(min=.21,max=.72)
    confidence = confidence / confidence.mean().clamp(min=.01)
    return (extra*confidence).mean()


class Distillation:
    def __init__(self, mixture, args):
        root = args.soft
        meta = json.loads((root/'manifest.json').read_text())
        if meta.get('name') not in (DEFAULT,LARGE) or meta!=specification(args.work,meta['name']):
            raise ValueError('teacher stream, model, or dictionary mismatch')
        self.base = mixture.pools[0][0]
        self.mixture = mixture
        self.args = args
        words = (args.work/'pack/vocab.txt').read_text().splitlines()
        self.multi = np.array([False,False]+[len(w)>1 for w in words])
        allowed = np.load(root/'allowed.npy',allow_pickle=False).astype('i8')
        if (len(words)!=16382 or allowed.ndim!=1 or len(allowed)<TOP or
                allowed.min()<2 or allowed.max()>=16384 or np.any(np.diff(allowed)<=0)):
            raise ValueError('invalid teacher dictionary')
        self.enabled = torch.from_numpy(allowed-2).to(args.device)
        parts = []
        offset = 0
        for i in range(args.chunks):
            item = read_part(root/f'{i:05}.npz', self.base, len(allowed), offset)
            parts.append(item)
            offset += len(item[-1])
        self.index,self.start,self.n,self.ids,self.probs = map(np.concatenate,zip(*parts))
        print('aligned',len(self.n),offset,'distribution',len(allowed),'mean retained mass',
              self.probs.sum(axis=1,dtype='f4').mean(),flush=True)

    def batch(self, rng, batch):
        size = max(1,int(batch*self.args.share))
        x, y = self.mixture.batch(rng,batch-size)
        ix = rng.integers(0,len(self.n),size=size)
        n = self.n[ix]
        width = max(n.max(),x.size(1))
        delta = np.arange(width)[None,:]
        loc = delta+self.start[ix,None]
        sx = self.base.x[loc].astype('i8')
        sy = self.base.y[loc+1].astype('i8')
        sx[delta>=n[:,None]] = 0
        sy[delta>=n[:,None]] = 0
        # Place these rows first. Selecting y>1 is the same row-major mask
        # used by the student to avoid projecting unused hidden states.
        label = self.index[ix,:width][sy>1]
        at = np.flatnonzero(label>=0)
        self.selected = torch.from_numpy(at)
        self.top = torch.from_numpy(self.ids[label[at]].astype('i8'))
        self.pr = torch.from_numpy(self.probs[label[at]].astype('f4'))

        def merge(x,s):
            return torch.cat([torch.from_numpy(s),F.pad(x,(0,width-x.size(1)))],dim=0)
        return merge(x,sx),merge(y,sy)

    def loss(self, logits, gold, y):
        time_weight = np.clip(np.arange(y.shape[1])/24.,0,1)
        rate = (1.+self.args.boost*self.multi[y.numpy()])*(1.+self.args.long_boost*time_weight)
        weight = torch.from_numpy(rate[y.numpy()>1].astype('f4')).to(logits.device)
        primary = (F.cross_entropy(logits,gold,reduction='none')*weight).sum()/weight.sum()
        alpha = self.args.alpha
        if not alpha or not len(self.selected):
            return primary
        z = logits.index_select(0,self.selected.to(logits.device)).index_select(1,self.enabled)
        extra = partial_loss(z,self.top.to(logits.device),self.pr.to(logits.device))
        return (primary+alpha*extra)/(1+alpha)
