#!/usr/bin/env python3
"""Check both exported networks against local training outputs on synthetic IDs.

Without --apk this reads the ONNX files in the specified training directories.
With --apk it checks the exact bytes loaded by the Android input method,
after undoing the packaging of model.onnx where present.
"""
import argparse
from pathlib import Path
import sys
from zipfile import ZipFile

import numpy as np
import onnxruntime as ort
import torch

from bundled_model import read_model
from tiny_lm import BOS, ExportWrapper, load
from train_keys import CONTEXT, PINYIN, ENGLISH, T9, Keys, LastPosition


def session(data):
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    options.inter_op_num_threads = 1
    return ort.InferenceSession(data, sess_options=options, providers=["CPUExecutionProvider"])


def difference(net, runtime, ids, shape, atol):
    expected = net(ids).numpy()
    feed = {"ids": ids.numpy()}
    names = {item.name for item in runtime.get_inputs()}
    if "positions" in names:
        feed["positions"] = np.arange(ids.shape[1], dtype=np.int64)
    if "targets" in names:
        # Use full causal chains and request every log probability. The
        # Android decoder asks for only the edges of its candidate tree.
        n = ids.shape[1]
        feed.update(depth=feed["positions"], targets=np.arange(expected.size, dtype=np.int64),
                    mask=np.triu(np.full((n, n), -10000, dtype=np.float32), 1))
    actual, = runtime.run(None, feed)
    if "targets" in names:
        if actual.shape != (expected.size,):
            raise ValueError(f"wrong number of transitions {actual.shape}")
        actual = actual.reshape(shape)
    if actual.shape != shape or expected.shape != shape:
        raise ValueError(f"wrong output dimensions {actual.shape}, {expected.shape}, expected {shape}")
    if not np.isfinite(actual).all():
        raise ValueError("non-finite result")
    np.testing.assert_allclose(actual, expected, rtol=0, atol=atol, equal_nan=False)
    return float(np.max(np.abs(actual-expected)))


@torch.no_grad()
def compare(lm_path, key_path, apk):
    torch.manual_seed(20261215)
    torch.set_num_threads(1)
    if apk:
        with ZipFile(apk) as z:
            if lm_path:
                if z.read("assets/vocab.txt") != (lm_path / "vocab.txt").read_bytes():
                    raise ValueError("APK vocabulary differs from the training vocabulary")
                decoder = session(read_model(z))
            predictor = session(z.read("assets/keys.onnx"))
    else:
        if lm_path:
            decoder = session((lm_path / "model.onnx").read_bytes())
        predictor = session((key_path / "keys.onnx").read_bytes())
    if lm_path:
        base, _ = load(lm_path)
        lm = ExportWrapper(base.eval())
    state = torch.load(key_path / "keys.pt", map_location="cpu", weights_only=True)
    if 'head.weight' in state:
        sys.path.insert(0,str(Path(__file__).resolve().with_name("daily")))
        from rotkey import RotaryKeys
        depth = sum(key.endswith('.qkv.weight') for key in state)
        keys = RotaryKeys(width=state["emb.weight"].size(1),depth=depth)
    else:
        keys = Keys(heads=True, width=96, depth=4) if state["token.weight"].size(1)==96 else Keys(heads=True)
    keys.load_state_dict(state)
    last = LastPosition(keys.eval())
    if lm_path:
        largest = 0.0
        for n in range(1, 33):
            batch = (1, 4, 16)[n % 3]
            x = torch.randint(3, 4264, (batch, n))
            x[:, 0] = BOS
            largest = max(largest, difference(lm, decoder, x, (batch, n, 4264), .0002))
        print(f"candidate lengths=32 max_abs_error={largest:.8g}")
    largest = 0.0
    for mode in (PINYIN, ENGLISH, T9):
        lo, hi = (30, 38) if mode == T9 else (4, 30)
        for n in range(1, CONTEXT+1):
            ids = torch.randint(lo, hi, (1, n))
            ids[0, 0] = mode
            if n > 4 and n % 2 == 0:
                ids[0, n//2] = mode
            largest = max(largest, difference(last, predictor, ids, (1, 34), .00002))
            row, = predictor.run(None, {"ids": ids.numpy()})
            inactive = row[:, :26] if mode == T9 else row[:, 26:]
            if np.max(np.abs(inactive)) > 1e-7 or abs(float(row.sum())-1) > 1e-5:
                raise ValueError("unexpected probability outside the current keyboard")
    print(f"key modes=3 lengths={CONTEXT} max_abs_error={largest:.8g}")


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    source = ap.add_mutually_exclusive_group(required=True)
    source.add_argument("--lm", type=Path)
    source.add_argument("--keys-only", action="store_true", help="check an independently trained key model")
    ap.add_argument("--keys", type=Path, required=True, help="output of train_keys.py --heads")
    ap.add_argument("--apk", type=Path)
    args = ap.parse_args()
    compare(args.lm, args.keys, args.apk)
