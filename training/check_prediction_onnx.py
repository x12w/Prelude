#!/usr/bin/env python3
"""Check both exported networks against local training outputs on synthetic IDs.

Without --apk this reads the ONNX files in the specified training directories.
With --apk it checks the exact bytes loaded by the Android input method.
"""
import argparse
from pathlib import Path
from zipfile import ZipFile

import numpy as np
import onnxruntime as ort
import torch

from tiny_lm import BOS, ExportWrapper, load
from train_keys import CONTEXT, PINYIN, ENGLISH, T9, Keys, LastPosition


def session(data):
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    options.inter_op_num_threads = 1
    return ort.InferenceSession(data, sess_options=options, providers=["CPUExecutionProvider"])


def difference(net, runtime, ids, shape, atol):
    expected = net(ids).numpy()
    actual, = runtime.run(None, {"ids": ids.numpy()})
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
            if z.read("assets/vocab.txt") != (lm_path / "vocab.txt").read_bytes():
                raise ValueError("APK vocabulary differs from the training vocabulary")
            decoder = session(z.read("assets/model.onnx"))
            predictor = session(z.read("assets/keys.onnx"))
    else:
        decoder = session((lm_path / "model.onnx").read_bytes())
        predictor = session((key_path / "keys.onnx").read_bytes())
    base, _ = load(lm_path)
    lm = ExportWrapper(base.eval())
    keys = Keys(heads=True)
    keys.load_state_dict(torch.load(key_path / "keys.pt", map_location="cpu", weights_only=True))
    last = LastPosition(keys.eval())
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
    ap.add_argument("--lm", type=Path, required=True)
    ap.add_argument("--keys", type=Path, required=True, help="output of train_keys.py --heads")
    ap.add_argument("--apk", type=Path)
    args = ap.parse_args()
    compare(args.lm, args.keys, args.apk)
