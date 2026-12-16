"""First key of the following word while a spelling is still being composed."""
import numpy as np
from pypinyin import lazy_pinyin


def first(word):
    if not word:
        return 0
    c = lazy_pinyin(word)[0][0]
    return ord(c)-96 if 'a'<=c<='z' else 0


def pairs(chars, labels, length, onset, block=1<<22):
    """Labels mark word starts, 1 is OOV and 0 marks non-starts and breaks."""
    if len(chars)!=len(labels):
        raise ValueError('unaligned word streams')
    total = np.zeros(len(length)*27,dtype='i8')
    for start in range(0,len(labels),block):
        ids = labels[start:start+block]
        i = np.flatnonzero(ids>1)+start
        j = i+length[labels[i]]
        valid = j<len(labels)
        i,j = i[valid],j[valid]
        # Use the first character for an unknown whole term. A comma, BOS
        # or the end of a sentence must not lead into a different message.
        target = np.where(labels[j]==1,chars[j],labels[j])
        keys = 27*labels[i].astype('i4')+onset[target]
        total += np.bincount(keys,minlength=len(total))
    return total.reshape(-1,27)[:,1:]


def build(folder, vocabulary):
    if (folder/'pack/vocab.txt').read_bytes()!=vocabulary.read_bytes():
        raise ValueError('onset table belongs to another vocabulary')
    words = ['','']+vocabulary.read_text().splitlines()
    if len(words)!=16384:
        raise ValueError('Mandarin vocabulary size')
    length = np.asarray(list(map(len,words)),dtype='i4')
    onset = np.asarray(list(map(first,words)),dtype='i4')
    counts = np.zeros((len(words),26),dtype='i8')
    for name,weight in [('train',1),('daily.train',16),('travel.train',18),('general.train',4)]:
        chars = np.memmap(folder/(name+'.words'),mode='r',dtype='<u2')
        labels = np.memmap(folder/(name+'.labels'),mode='r',dtype='<u2')
        counts += weight*pairs(chars,labels,length,onset)
    if not counts.sum():
        raise ValueError('empty training streams')
    background = counts.sum(axis=0)/counts.sum()
    p = (counts+60*background)/(counts.sum(axis=1,keepdims=True)+60)
    return np.rint(255*np.sqrt(p[2:])).astype('u1').tobytes()
