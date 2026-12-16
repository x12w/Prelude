#!/usr/bin/env python3
"""Export one quantized model for Android and the optional desktop packer.

Only the encoder runs in ONNX. The two-character head is evaluated lazily
on legal readings, not on every possible pair of 4096 labels.
"""
import argparse
import hashlib
import math
from pathlib import Path
import struct

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper
import onnxruntime as ort
import torch

from initials import Aligned, DEPTH, DIM, HIDDEN, VOCAB
from spelling import HEAD


@torch.no_grad()
def encode(model, labels):
    constants, graph, params = [], [], {}
    prefix = bytearray(b'PIS1' + labels)
    if len(labels) != 2 * (VOCAB-1):
        raise ValueError('unexpected label count')

    def const(value, name=None):
        name = name or 'k%d' % len(constants)
        constants.append(numpy_helper.from_array(np.asarray(value), name))
        return name

    def op(kind, *args, name=None, **kw):
        name = name or 'v%d' % len(graph)
        graph.append(helper.make_node(kind, list(args), [name], name=name, **kw))
        return name

    def scalar(a):
        return const(np.float32(a))

    for name, x in model.named_parameters():
        a = x.numpy()
        if not np.all(np.isfinite(a)):
            raise ValueError(name)
        if a.ndim == 1:
            params[name] = const(a, name)
            continue
        scale = np.maximum(np.abs(a).max(axis=1), 1.e-9)/np.float32(127)
        quant = np.rint(a/scale[:, None]).clip(-127, 127).astype('i1')
        x.copy_(torch.from_numpy(quant.astype('f4')*scale[:, None]))
        if name in ('recent.weight', 'older.weight', 'choices.weight'):
            if quant.shape != (VOCAB, HIDDEN):
                raise ValueError(name)
            prefix.extend(quant.tobytes())
            prefix.extend(scale.astype('<f4').tobytes())
        else:
            params[name] = op('DequantizeLinear', const(quant, name), const(scale, name+'.scale'), axis=0)

    def dense(x, key, name=None):
        bias = [params[key+'.bias']] if key+'.bias' in params else []
        return op('Gemm', x, params[key+'.weight'], *bias, transB=1, name=name)

    def norm(x, key):
        return op('LayerNormalization', x, params[key+'.weight'], params[key+'.bias'], epsilon=1e-5)

    n = op('Shape', 'ids')
    cos, sin = [op('Slice', const(getattr(model, name).numpy(), name), const([0]), n, const([0]))
                for name in ('cos', 'sin')]

    def rotary(x):
        a = op('Slice', x, const([0]), const([HEAD//2]), const([2]))
        b = op('Slice', x, const([HEAD//2]), const([HEAD]), const([2]))
        u = op('Sub', op('Mul', a, cos), op('Mul', b, sin))
        v = op('Add', op('Mul', b, cos), op('Mul', a, sin))
        return op('Concat', u, v, axis=2)

    x = op('Mul', op('Gather', params['emb.weight'], 'ids'), scalar(math.sqrt(DIM)))
    for i in range(DEPTH):
        p = f'layers.{i}.'
        qkv = dense(norm(x, p+'norm'), p+'qkv')
        r = op('Reshape', qkv, const([-1, 3, DIM//HEAD, HEAD]))
        q, k, v = [op('Transpose', op('Gather', r, const(np.int64(t)), axis=1), perm=[1, 0, 2])
                   for t in range(3)]
        q = op('Mul', rotary(q), scalar(1/math.sqrt(HEAD)))
        att = op('Softmax', op('MatMul', q, op('Transpose', rotary(k), perm=[0, 2, 1])), axis=-1)
        z = op('Transpose', op('MatMul', att, v), perm=[1, 0, 2])
        x = op('Add', x, dense(op('Reshape', z, const([-1, DIM])), p+'out'))
        h = dense(norm(x, p+'ffnorm'), p+'up')
        z = op('Add', h, op('Mul', scalar(.044715), op('Mul', op('Mul', h, h), h)))
        gelu = op('Mul', op('Mul', h, scalar(.5)),
                  op('Add', scalar(1), op('Tanh', op('Mul', scalar(math.sqrt(2/math.pi)), z))))
        x = op('Add', x, dense(gelu, p+'down'))
    state = norm(x, 'norm')
    head = op('Slice', params['emb.weight'], const([0]), const([VOCAB]), const([0]))
    op('Gemm', state, head, params['bias'], transB=1, name='letters')
    dense(state, 'condition', name='adjust')
    info = helper.make_tensor_value_info
    g = helper.make_graph(graph, 'initials', [info('ids', TensorProto.INT64, ['n'])],
                          [info('letters', TensorProto.FLOAT, ['n', VOCAB]),
                           info('adjust', TensorProto.FLOAT, ['n', HIDDEN])], initializer=constants)
    net = helper.make_model(g, ir_version=9, opset_imports=[helper.make_opsetid('', 17)])
    onnx.checker.check_model(net)
    raw = net.SerializeToString()
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 1
    session = ort.InferenceSession(raw, opts, providers=['CPUExecutionProvider'])
    rng = np.random.default_rng(161224)
    err = 0.
    for left, size in [(0, 6), (2, 9), (0, 16), (8, 24), (8, 32)]:
        ids = np.concatenate((rng.integers(1, VOCAB, size=left),
                              rng.integers(VOCAB, VOCAB+26, size=size))).astype('int64')
        outputs = session.run(None, {'ids': ids})
        for expected, actual in zip(model.encode(torch.from_numpy(ids[None])), outputs, strict=True):
            err = max(err, float(np.abs(expected[0].numpy()-actual).max()))
            np.testing.assert_allclose(expected[0].numpy(), actual, atol=1.e-4, rtol=1.e-5)
    print('encoder maximum uncached error', err)
    return bytes(prefix) + struct.pack('<I', len(raw)) + raw


def export(checkpoint, dest):
    saved = torch.load(checkpoint, weights_only=True, map_location='cpu')
    net = Aligned()
    net.load_state_dict(saved['weights'], strict=True)
    raw = encode(net.eval(), saved['labels'])
    dest.write_bytes(raw)
    print(saved['steps'], dest, len(raw), hashlib.sha256(raw).hexdigest())


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('checkpoint', type=Path)
    p.add_argument('dest', type=Path)
    args = p.parse_args()
    export(args.checkpoint, args.dest)
