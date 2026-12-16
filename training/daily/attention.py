"""Causal whole-word scorer for the long-context experiment.

No right-hand segmentation features. Each output sees BOS and the characters
already entered, even for positions in the middle of a dictionary word.
"""
import math

import torch
from torch import nn
from torch.nn import functional as F


class Suffixes(nn.Module):
    """Longest complete dictionary word ending at each *visible* character.

    A table at depth k maps (node at k-1 one position earlier, current
    character) to a new prefix node and an optional whole-word ID. Exact
    integer keys avoid hash collisions. A BOS, comma or unknown cannot match.
    These tables are derived from the training vocabulary, never from a gold
    segmentation, and carry no gradients or checkpoint parameters.
    """
    def __init__(self, vocabulary):
        super().__init__()
        words = vocabulary.read_text().splitlines()
        ids = {word:i for i,word in enumerate(words,2)}
        if len(ids)!=16382 or len(words)!=len(ids) or max(map(len,ids))>5:
            raise ValueError('expected the Mandarin training vocabulary')
        terms = [w for w in ids if len(w)>1 and all(c in ids for c in w)]
        nodes = {c:i for c,i in ids.items() if len(c)==1}
        self.depths = []
        for length in range(2,6):
            prefixes = {w[:length] for w in terms if len(w)>=length}
            entries = sorted((nodes[w[:-1]]*16384+ids[w[-1]], w) for w in prefixes)
            if not entries:
                break
            nodes = {w:i for i,(_,w) in enumerate(entries,1)}
            # Include a sentinel larger than every possible query.
            keys = [key for key,_ in entries] + [1<<40]
            labels = [ids.get(w,0) for _,w in entries] + [0]
            names = 'keys%d'%length, 'labels%d'%length
            for name, values in zip(names,(keys,labels)):
                self.register_buffer(name,torch.tensor(values,dtype=torch.long),persistent=False)
            self.depths.append(names)

    def forward(self, x):
        nodes = result = x
        for key_name, label_name in self.depths:
            keys = getattr(self,key_name)
            pairs = F.pad(nodes[:,:-1],(1,0))*16384+x
            row = torch.searchsorted(keys,pairs)
            matched = keys[row]==pairs
            nodes = (row+1)*matched
            term = getattr(self,label_name)[row]
            result = torch.where(matched & (term>1),term,result)
        return result


class Layer(nn.Module):
    def __init__(self, width, heads, dropout):
        super().__init__()
        self.heads = heads
        self.size = width // heads
        self.norm = nn.LayerNorm(width)
        self.ffnorm = nn.LayerNorm(width)
        self.qkv = nn.Linear(width, 3*width, bias=False)
        self.out = nn.Linear(width, width, bias=False)
        self.up = nn.Linear(width, 3*width)
        self.down = nn.Linear(3*width, width)
        self.drop = nn.Dropout(dropout)

    def forward(self, x, cos, sin):
        b,t,d = x.shape
        q,k,v = self.qkv(self.norm(x)).view(b,t,3,self.heads,self.size).permute(2,0,3,1,4).unbind(0)

        def rotate(a):
            lower, upper = a.chunk(2, -1)
            return torch.cat((cos*lower - sin*upper, sin*lower + cos*upper), -1)

        cos,sin = cos.to(v.dtype), sin.to(v.dtype)
        q,k = rotate(q), rotate(k)
        h = F.scaled_dot_product_attention(q,k,v,is_causal=True)
        x = x + self.drop(self.out(h.transpose(1,2).reshape(b,t,d)))
        return x + self.drop(self.down(F.gelu(self.up(self.ffnorm(x)), approximate='tanh')))


class Attention(nn.Module):
    def __init__(self, size=16384, width=128, heads=4, layers=4, window=64, vocabulary=None):
        super().__init__()
        self.size, self.window, self.keys = size, window, False
        self.emb = nn.Embedding(size,width)
        self.suffixes = Suffixes(vocabulary) if vocabulary else None
        self.word_share = .35
        self.layers = nn.ModuleList(Layer(width,heads,.1) for _ in range(layers))
        self.out = nn.LayerNorm(width)
        self.bias = nn.Parameter(torch.zeros(size-2))
        self.drop = nn.Dropout(.10)
        self.width = width
        freqs = 1000. ** (-torch.arange(0,width//heads,2) / (width//heads))
        angle = torch.outer(torch.arange(window+1),freqs)
        self.register_buffer('cos',angle.cos(),persistent=False)
        self.register_buffer('sin',angle.sin(),persistent=False)
        nn.init.normal_(self.emb.weight, std=.07)
        for mod in self.layers:
            nn.init.normal_(mod.down.weight,std=.025)
            nn.init.normal_(mod.out.weight,std=.035)

    def forward(self, x, mask=None):
        n = x.size(1)
        h = self.emb(x)
        if self.suffixes is not None:
            word = self.emb(self.suffixes(x))
            h = h + self.word_share * (word-h)
        h = self.drop(h) * math.sqrt(self.width)
        for layer in self.layers:
            h = layer(h,self.cos[:n],self.sin[:n])
        if mask is not None:
            h = h[mask]
        return F.linear(self.out(h),self.emb.weight[2:],self.bias)

    @torch.no_grad()
    def quantize(self):
        # Round once per output channel. Retain the dequantized reference so
        # loss, top-k and the device parity vectors measure the exported weights.
        from attention_export import export
        return export(self)


class Compact(Attention):
    """Fixed four-layer word scorer for optional languages. PLT2 is data-only."""
    def __init__(self):
        super().__init__(size=8192,width=80,window=16,layers=4)

    @torch.no_grad()
    def quantize(self):
        import struct
        import numpy as np
        parts=[struct.pack('>4s4H',b'PLT2',self.size,self.width,self.window,len(self.layers))]
        tensors=[self.bias,self.emb.weight]
        for block in self.layers:
            tensors.extend([block.norm.weight,block.norm.bias,block.ffnorm.weight,block.ffnorm.bias,
                            block.qkv.weight,block.out.weight,block.up.weight,block.up.bias,
                            block.down.weight,block.down.bias])
        tensors.extend([self.out.weight,self.out.bias])
        for param in tensors:
            value=param.detach().cpu().numpy()
            if value.ndim==1:
                parts.append(value.astype('>f4').tobytes())
            else:
                scale=np.maximum(np.max(np.abs(value),axis=1),1.e-8)/np.float32(127.)
                byte=np.rint(value/scale[:,None]).clip(-127,127).astype('i1')
                parts.extend([scale.astype('>f4').tobytes(),byte.tobytes()])
                param.copy_(torch.from_numpy(byte.astype('f4')*scale[:,None]))
        data=b''.join(parts)
        if len(data)>1<<20:
            raise ValueError('word network exceeds the language pack limit')
        return data
