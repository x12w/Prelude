"""Export a low-rank residual that is active only for extended input IDs.

The PIN1 desktop reader and ordinary letter-only Android path keep their
original matrices. No new character, word or output label is introduced.
"""

import numpy as np
from torch import nn
import onnx
from onnx import numpy_helper, helper, TensorProto
import struct


def strip(graph):
    original = []
    for node in graph.graph.node:
        if node.name.startswith("spoken."):
            continue
        if node.output[0].endswith(".frozen"):
            node.output[0] = node.output[0].removesuffix(".frozen")
        original.append(node)
    initializers = [v for v in graph.graph.initializer if not v.name.startswith("spoken.")]
    graph.graph.ClearField("node")
    graph.graph.node.extend(original)
    graph.graph.ClearField("initializer")
    graph.graph.initializer.extend(initializers)


class Residual(nn.Module):
    def __init__(self, base, rank):
        super().__init__()
        self.base = base
        self.a = nn.Linear(base.in_features, rank, bias=False)
        self.b = nn.Linear(rank, base.out_features, bias=False)
        nn.init.zeros_(self.b.weight)

    def forward(self, x):
        return self.base(x) + self.b(self.a(x))


def install(model, rank=8):
    for layer in model.layers:
        for name in ("qkv", "down", "out"):
            setattr(layer, name, Residual(getattr(layer, name), rank))
    return model


def export(data, model, offset):
    graph = onnx.load_from_string(data[offset + 4 :])
    params = {name + ".weight": m for name, m in model.named_modules() if isinstance(m, Residual)}
    tensors = list(graph.graph.initializer)
    original = list(graph.graph.node)
    ops = []

    def const(v, name):
        name = "spoken." + name
        tensors.append(numpy_helper.from_array(np.array(v), name))
        return name

    def op(kind, args, name, **kw):
        ops.append(helper.make_node(kind, args, [name], name="spoken." + name, **kw))
        return name

    maximum = op("ReduceMax", ["ids"], "spoken.maximum", keepdims=0)
    new = op("Greater", [maximum, const(np.int64(4121), "limit")], "spoken.encoded")
    flag = op("Cast", [new], "spoken.flag", to=TensorProto.FLOAT)

    def mm(x, v, key):
        m = v.weight.detach().cpu().numpy()
        scale = np.maximum(np.abs(m).max(axis=1), 1e-9) / np.float32(127)
        q = np.rint(m / scale[:, None]).clip(-127, 127).astype("i1")
        w = op(
            "DequantizeLinear",
            [const(q, key), const(scale, key + ".scale")],
            "spoken." + key + ".w",
            axis=0,
        )
        return op("Gemm", [x, w], "spoken." + key + ".y", transB=1)

    for node in original:
        ops.append(node)
        if node.op_type != "Gemm":
            continue
        key = next(
            (
                a.input[0]
                for a in original
                if a.output[0] == node.input[1] and a.op_type == "DequantizeLinear"
            ),
            None,
        )
        if key not in params:
            continue
        pair = params.pop(key)
        target = node.output[0]
        node.output[0] = target + ".frozen"
        h = mm(node.input[0], pair.a, key + ".a")
        y = mm(h, pair.b, key + ".b")
        gated = op("Mul", [flag, y], "spoken." + target + ".enabled")
        op("Add", [node.output[0], gated], target)
    if params:
        raise ValueError(list(params))
    graph.graph.ClearField("initializer")
    graph.graph.initializer.extend(tensors)
    graph.graph.ClearField("node")
    graph.graph.node.extend(ops)
    onnx.checker.check_model(graph)
    raw = graph.SerializeToString()
    return data[:offset] + struct.pack("<I", len(raw)) + raw
