"""Compare Chinese scoring rules using numeric features from WordValidation (validation only)."""
import argparse
from itertools import product
from pathlib import Path

import numpy as np


class Trials:
    def __init__(self, path):
        groups, sizes, features = [], [], []
        for row in path.read_text().splitlines():
            corpus, group, n, index, values = row.split('\t',4)
            groups.append((corpus, group=='long', int(n)>1, int(index)%2))
            values = np.fromstring(values, dtype='f4', sep=' ').reshape(-1,7)
            features.append(values)
            sizes.append(len(values))
        features = np.concatenate(features)
        self.sizes = np.asarray(sizes)
        self.offset = self.sizes.cumsum()-self.sizes
        self.y, self.width, self.old, self.gru, self.near, self.far, self.endings = features.T
        self.idx = (np.arange(len(self.y))*self.y).astype('i8')
        self.gold = np.maximum.reduceat(self.idx,self.offset)
        self.covered = np.maximum.reduceat(self.y,self.offset)>0
        corpus, long, multi, part = zip(*groups)
        self.corpus, self.long, self.multi, self.part = map(np.asarray,(corpus,long,multi,part))
        self.rewards = []
        for parity in (0,1):
            # Emphasize conversations. Both overall and whole multi-character
            # hits matter. The second half is a check on the parameter sweep.
            weights = np.zeros(len(groups))
            for name, share in [('lccc',.68),('daily',.16),('travel',.16)]:
                for is_long in (True,False):
                    mask = (self.corpus==name) & (self.long==is_long) & (self.part==parity)
                    amount = share * (.65 if is_long else .35)
                    weights[mask] += .7 * amount / max(mask.sum(),1)
                    mask &= self.multi
                    weights[mask] += .3 * amount / max(mask.sum(),1)
            self.rewards.append(weights)

    def evaluate(self, params):
        base, near, far, multi, *cut = params
        score = (self.gru + base*self.old + near*self.near + far*self.far + (cut[0] if cut else .5)*self.endings)
        if multi!=1:
            score[self.width>1]*=multi
        gt = score > np.repeat(score[self.gold], self.sizes)
        rank = 1+np.add.reduceat(gt.astype('i4'),self.offset)
        rank[(score[self.gold]<=0) | ~self.covered]=99
        return rank

    def metrics(self, rank):
        value = .35*(rank<=1) + .50*(rank<=3) + .15*(rank<=5)
        return tuple(round(float(value @ w),6) for w in self.rewards)

    def show(self, params):
        rank=self.evaluate(params)
        result=[]
        for name in ('lccc','daily','travel'):
            mask=self.corpus==name
            for group in (mask & ~self.long,mask & self.long,mask & self.long & self.multi):
                result.append('/'.join('%.1f' % (100*(rank[group]<=k).mean()) for k in (1,3,5)))
        print(params,self.metrics(rank),'  '.join(result),flush=True)


def sweep(data):
    for setting in [(0,0,0,1),(.4,0,0,1),(.25,0,0,1.5),(.15,.1,0,1.6),(.15,0,.1,1.6),
                    (.15,.12,.07,1.6),(.1,.15,.1,2),(.1,.25,.25,2.5)]:
        data.show(setting)
    table = []
    for params in product([.02,.07,.15,.30,.5], [0,.04,.12,.25,.45], [0,.025,.075,.15,.3], [1.,1.35,1.7,2.,2.5,3.]):
        train,check=data.metrics(data.evaluate(params))
        table.append((train,check,params))
    table.sort(reverse=True)
    for _,_,params in table[:4]:
        data.show(params)
    for weight in [0,.1,.25,.5,.8,1.,1.5]:
        data.show((*table[0][2],weight))
    for i in range(4):
        for v in sorted(set(row[2][i] for row in table)):
            print(i,v,np.round(np.mean([row[:2] for row in table if row[2][i]==v],axis=0),5))


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('features',type=Path)
    sweep(Trials(p.parse_args().features))
