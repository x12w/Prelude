"""Small next-word / next-key GRU with a fixed, data-only int8 wire format.

Words share their input and output embeddings. In Mandarin the input units are
characters, including an explicit boundary for commas, and outputs are whole
lexicon entries. The runtime needs no segmenter, tokenizer package or Python.
"""
import io
import struct

import numpy as np
import torch
from torch import nn
import torch.nn.functional as F


class Next(nn.Module):
    def __init__(self, size, dim, hidden, window, keys=False):
        super().__init__()
        self.size, self.dim, self.hidden, self.window = size, dim, hidden, window
        self.keys = keys
        self.emb = nn.Embedding(size, dim)
        nn.init.normal_(self.emb.weight, std=.09 if not keys else .35)
        self.gru = nn.GRU(dim, hidden, batch_first=True)
        if keys:
            self.proj = nn.Linear(hidden, size - 2)
        else:
            self.proj = nn.Linear(hidden, dim)
            self.norm = nn.LayerNorm(dim)
            self.bias = nn.Parameter(torch.zeros(size - 2))
        self.drop = nn.Dropout(.09 if keys else .18)

    def forward(self, x, mask=None):
        hidden = self.gru(self.drop(self.emb(x)))[0]
        if mask is not None:
            hidden = hidden[mask]
        z = self.proj(self.drop(hidden))
        if self.keys:
            return z
        return F.linear(self.norm(z), self.emb.weight[2:], self.bias)

    @torch.no_grad()
    def quantize(self):
        """Export row-scaled matrices and retain the exact dequantized model for validation."""
        f = io.BytesIO()
        f.write(struct.pack('>4s5I', b'PLG1', self.size, self.dim, self.hidden,
                            self.window, int(self.keys)))

        def matrix(param):
            a = param.detach().cpu().numpy()
            scales = np.maximum(np.max(np.abs(a), axis=1), 1e-8) / np.float32(127)
            v = np.rint(a / scales[:, None]).clip(-127, 127).astype('i1')
            f.write(scales.astype('>f4').tobytes())
            f.write(v.tobytes())
            param.copy_(torch.from_numpy(v.astype('f4') * scales[:, None]))

        def vector(param):
            f.write(param.detach().cpu().numpy().astype('>f4').tobytes())

        matrix(self.emb.weight)
        matrix(self.gru.weight_ih_l0)
        matrix(self.gru.weight_hh_l0)
        vector(self.gru.bias_ih_l0)
        vector(self.gru.bias_hh_l0)
        matrix(self.proj.weight)
        vector(self.proj.bias)
        if not self.keys:
            vector(self.norm.weight)
            vector(self.norm.bias)
            vector(self.bias)
        return f.getvalue()


def network(code, kind, pack):
    if kind == 'keys':
        return Next(len((pack / 'alphabet.txt').read_text()) + 2, 32, 112, 24, True)
    if code == 'zh':
        return Next(16384, 128, 192, 32)
    if code == 'en':
        return Next(12288, 96, 160, 16)
    return Next(8192, 96, 160, 16)
