#!/usr/bin/env python3
"""为本地 CTC 样包重建跨端测试样本，保留原模型、词表和评测集。"""
import argparse
import hashlib
import json
import re
import shutil
import tempfile
from pathlib import Path

import kaldi_native_fbank as knf
import numpy as np
import onnxruntime as ort
import soundfile as sf


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def choose(path, rejected):
    # 按语料顺序选第一条合格的 Common Voice 录音。选择过程不访问模型输出。
    with path.open(encoding="utf-8") as rows:
        for line in rows:
            item = json.loads(line)
            if item["set"] == "cv" and item["path"] not in rejected and item["text"].strip():
                return item
    raise ValueError(f"{path} 没有通过审查且带人工标注的 Common Voice 录音")


def features(samples, spec):
    options = knf.FbankOptions()
    options.frame_opts.dither = 0
    options.frame_opts.snip_edges = False
    options.frame_opts.samp_freq = 16000
    options.mel_opts.num_bins = 80
    options.mel_opts.low_freq = spec["low_hz"]
    options.mel_opts.high_freq = spec["high_hz"]
    bank = knf.OnlineFbank(options)
    bank.accept_waveform(16000, (samples.astype("float32") / 32768).tolist())
    bank.input_finished()
    return np.stack([bank.get_frame(i) for i in range(bank.num_frames_ready)]).astype("float32")


def build(source, data, dest):
    info = load(source / "model.json")
    expected = dict(kind="fbank", bins=80, frame_ms=25, shift_ms=10, window="povey",
                    scale=1, normalize="none", dither=0, snip_edges=False)
    if (info["type"] != "ctc-offline" or info["sample_rate"] != 16000
            or not expected.items() <= info["features"].items()):
        raise ValueError("需要 16 kHz 单声道、80 维 fbank 的离线 CTC 样包")
    rejected = {entry["path"] for f in (data / "extra/analysis").glob("evalbad_*.json")
                for entry in load(f)}
    selected = {}
    for code in info["languages"]:
        if not re.fullmatch("[a-z]{2,3}", code) or code in selected:
            raise ValueError(f"语言标记重复或不合法 {code}")
        selected[code] = choose(data / "eval" / f"{code}.jsonl", rejected)
    if not selected:
        raise ValueError("缺少样包语言")

    shutil.copyfile(source / "model.json", dest / "model.json")
    for kind in ("model", "tokens"):
        name = info["files"][kind]
        if Path(name).name != name or name in ("", ".", ".."):
            raise ValueError(f"无效文件名 {name}")
        shutil.copyfile(source / name, dest / name)
        if hashlib.sha256((dest / name).read_bytes()).hexdigest() != info["sha256"][name]:
            raise ValueError(f"{name} 与清单不符")
    tokens = {}
    for line in (dest / info["files"]["tokens"]).read_text(encoding="utf-8").splitlines():
        token, idx = line.rsplit(" ", 1)
        tokens[int(idx)] = token
    # Match the exporter. Overriding the CPU thread count changed some
    # close CTC decisions for the same INT8 model and input features.
    session = ort.InferenceSession(str(dest / info["files"]["model"]),
                                   providers=["CPUExecutionProvider"])
    samples = dest / "samples"
    samples.mkdir()
    rows = []
    for code, item in selected.items():
        sound, rate = sf.read(item["path"], dtype="int16")
        if rate != 16000 or sound.ndim != 1 or not len(sound):
            raise ValueError(f"{code} 需要非空的 16 kHz 单声道录音")
        name = f"{code}.wav"
        sf.write(samples / name, sound, rate, subtype="PCM_16")
        x = features(sound, info["features"])
        inputs = {"x": x[None], "x_lens": np.array([len(x)], dtype=np.int64)}
        if "language_input" in info:
            inputs["language"] = np.array([info["language_input"][code]], dtype=np.int64)
        scores, lengths = session.run(["log_probs", "log_probs_len"], inputs)
        best = scores[0, :lengths.item()].argmax(-1)
        ids = [int(c) for i, c in enumerate(best)
               if c != info["blank"] and (i == 0 or c != best[i - 1])]
        text = "".join(tokens[i] for i in ids).replace("▁", " ").strip()
        rows.append(dict(wav=name, language=code, frames=len(x), out_frames=len(best),
                         features_first5=[[round(float(v), 4) for v in row] for row in x[:5]],
                         ids=ids, text=text, reference=item["text"]))
        print(f"{code}  {len(sound) / rate:.2f}s  {len(ids)} tokens" + ("" if text else "  空输出"))
    (samples / "samples.json").write_text(json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="原始样包目录")
    parser.add_argument("output", type=Path, help="新建的本地测试目录")
    parser.add_argument("--data", type=Path, default=Path(__file__).resolve().parents[1] / "data/speech")
    args = parser.parse_args()
    if args.output.exists():
        parser.error("输出目录已存在，请指定新路径")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as tmp:
        dest = Path(tmp) / "pack"
        dest.mkdir()
        build(args.source, args.data, dest)
        dest.rename(args.output)


if __name__ == "__main__":
    main()
