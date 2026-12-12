#!/usr/bin/env python3
"""字级小型 Transformer 语言模型：训练 / 用户数据增量微调 / 导出 ONNX。

用途：作为候选词重排序器（reranker）。引擎给出 N 个候选，模型计算
  score(c) = Σ log P(c_i | 上文, c_<i)
与 n-gram / 用户模型分数做对数线性融合。

设计约束（端侧）：
  - 参数量 ~2-3M，INT8 量化后 < 3MB；上下文窗口 32 字
  - 导出 [batch, 32] 的 ONNX（序列长度固定），避免端侧推理框架对动态形状支持不一
  - 右侧填充 + 因果掩码，填充位不影响有效位置的输出

用法：
  python3 training/tiny_lm.py train    --corpus data/corpus.txt --out data/lm
  python3 training/tiny_lm.py finetune --base data/lm --user-text history.txt --out data/lm_user
  python3 training/tiny_lm.py export   --ckpt data/lm   # 生成 data/lm/model.onnx + vocab.txt
"""
import argparse
import json
import math
import os
import random
import time
from collections import Counter

import torch
import torch.nn as nn
import torch.nn.functional as F

PAD, UNK, BOS = 0, 1, 2
SPECIALS = ["<pad>", "<unk>", "<bos>"]


class Vocab:
    def __init__(self, itos):
        self.itos = itos
        self.stoi = {c: i for i, c in enumerate(itos)}

    @classmethod
    def build(cls, text, min_freq=2):
        cnt = Counter(ch for ch in text if ch != "\n")
        return cls(SPECIALS + [c for c, n in cnt.most_common() if n >= min_freq])

    def encode(self, s):
        return [self.stoi.get(c, UNK) for c in s]

    def save(self, path):
        with open(path, "w", encoding="utf-8") as f:
            f.write("\n".join(self.itos))

    @classmethod
    def load(cls, path):
        with open(path, encoding="utf-8") as f:
            return cls(f.read().split("\n"))


class Block(nn.Module):
    def __init__(self, d, h, ctx):
        super().__init__()
        self.h = h
        self.ln1 = nn.LayerNorm(d)
        self.qkv = nn.Linear(d, 3 * d)
        self.proj = nn.Linear(d, d)
        self.ln2 = nn.LayerNorm(d)
        self.ff = nn.Sequential(nn.Linear(d, 4 * d), nn.GELU(approximate="tanh"), nn.Linear(4 * d, d))
        mask = torch.full((ctx, ctx), float("-inf")).triu(1)
        self.register_buffer("mask", mask, persistent=False)

    def forward(self, x):
        B, T, D = x.shape
        hd = D // self.h
        q, k, v = self.qkv(self.ln1(x)).split(D, dim=-1)
        q = q.view(B, T, self.h, hd).transpose(1, 2)
        k = k.view(B, T, self.h, hd).transpose(1, 2)
        v = v.view(B, T, self.h, hd).transpose(1, 2)
        # 手写注意力，导出的 ONNX 只含 MatMul/Softmax 等基础算子，端侧兼容性最好
        att = (q @ k.transpose(-2, -1)) * (1.0 / math.sqrt(hd)) + self.mask[:T, :T]
        y = att.softmax(-1) @ v
        y = y.transpose(1, 2).reshape(B, T, D)
        x = x + self.proj(y)
        return x + self.ff(self.ln2(x))


class TinyLM(nn.Module):
    def __init__(self, vocab_size, d=192, layers=4, heads=4, ctx=32):
        super().__init__()
        self.cfg = dict(vocab_size=vocab_size, d=d, layers=layers, heads=heads, ctx=ctx)
        self.tok = nn.Embedding(vocab_size, d)
        self.pos = nn.Embedding(ctx, d)
        self.blocks = nn.ModuleList(Block(d, heads, ctx) for _ in range(layers))
        self.ln = nn.LayerNorm(d)
        self.register_buffer("pos_ids", torch.arange(ctx), persistent=False)
        self.apply(self._init)

    @staticmethod
    def _init(m):
        if isinstance(m, (nn.Linear, nn.Embedding)):
            nn.init.normal_(m.weight, std=0.02)
        if isinstance(m, nn.Linear) and m.bias is not None:
            nn.init.zeros_(m.bias)

    def forward(self, ids):
        T = ids.shape[1]
        x = self.tok(ids) + self.pos(self.pos_ids[:T])
        for b in self.blocks:
            x = b(x)
        return self.ln(x) @ self.tok.weight.T  # 输出层与词嵌入共享权重


def make_segments(lines, vocab, ctx):
    """把句子拼成 [BOS] + 句子 的片段，截断/填充到 ctx。"""
    seqs = []
    for ln in lines:
        ids = [BOS] + vocab.encode(ln.strip())
        for i in range(0, max(1, len(ids) - 1), ctx - 1):
            chunk = ids[i : i + ctx]
            if len(chunk) >= 2:
                seqs.append(chunk + [PAD] * (ctx - len(chunk)))
    return seqs


def make_batches(lines, vocab, ctx, bs, shuffle=True):
    """按 bs 分批；不足一批的尾批也保留（小样本微调和评估不会因此一个批次都没有）。"""
    seqs = make_segments(lines, vocab, ctx)
    if shuffle:
        random.shuffle(seqs)
    for i in range(0, len(seqs), bs):
        yield torch.tensor(seqs[i : i + bs])


def run_epochs(model, lines, vocab, steps, lr, bs=64, log_every=200):
    ctx = model.cfg["ctx"]
    opt = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=0.01)
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, max_lr=lr, total_steps=steps, pct_start=0.1)
    n_seg = len(make_segments(lines, vocab, ctx))
    if n_seg == 0:
        raise ValueError("没有可训练的片段（样本不足或全是空行），已停止")
    if n_seg < bs:
        print(f"注意：只有 {n_seg} 个片段，少于批大小 {bs}，每步使用全部片段", flush=True)
    model.train()
    step, t0, run = 0, time.time(), 0.0
    while step < steps:
        before = step
        for x in make_batches(lines, vocab, ctx, bs):
            logits = model(x[:, :-1])
            loss = F.cross_entropy(logits.reshape(-1, logits.shape[-1]), x[:, 1:].reshape(-1), ignore_index=PAD)
            opt.zero_grad()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step()
            sched.step()
            step += 1
            run = 0.98 * run + 0.02 * loss.item() if step > 1 else loss.item()
            if step % log_every == 0:
                print(f"step {step}/{steps} loss {run:.3f} ({time.time() - t0:.0f}s)", flush=True)
            if step >= steps:
                break
        if step == before:   # 防御：一个 epoch 没取到任何批次时不再空转
            raise RuntimeError("一个 epoch 内没有产生批次，已停止")
    return run


@torch.no_grad()
def eval_ppl(model, lines, vocab):
    """返回困惑度；没有任何可评估的 token 时返回 None（不可评估），不再返回 1.0"""
    model.eval()
    tot, n = 0.0, 0
    for x in make_batches(lines, vocab, model.cfg["ctx"], 64, shuffle=False):
        logits = model(x[:, :-1])
        y = x[:, 1:]
        loss = F.cross_entropy(logits.reshape(-1, logits.shape[-1]), y.reshape(-1), ignore_index=PAD, reduction="sum")
        tot += loss.item()
        n += (y != PAD).sum().item()
    if n == 0:
        return None
    return math.exp(tot / n)


def fmt_ppl(v):
    return "不可评估（没有样本）" if v is None else f"{v:.1f}"


def save(model, vocab, out):
    os.makedirs(out, exist_ok=True)
    torch.save(model.state_dict(), os.path.join(out, "model.pt"))
    json.dump(model.cfg, open(os.path.join(out, "config.json"), "w"))
    vocab.save(os.path.join(out, "vocab.txt"))


def load(path):
    cfg = json.load(open(os.path.join(path, "config.json")))
    model = TinyLM(**cfg)
    model.load_state_dict(torch.load(os.path.join(path, "model.pt")))
    return model, Vocab.load(os.path.join(path, "vocab.txt"))


class ExportWrapper(nn.Module):
    """ONNX 输出 log_softmax，端侧直接查表求和即可。"""

    def __init__(self, m):
        super().__init__()
        self.m = m

    def forward(self, ids):
        return F.log_softmax(self.m(ids), dim=-1)


def export(path):
    model, vocab = load(path)
    model.eval()
    ctx = model.cfg["ctx"]
    dummy = torch.full((2, ctx), PAD, dtype=torch.long)
    onnx_path = os.path.join(path, "model.onnx")
    # batch 与序列长度均动态：端侧按实际长度选择预编译的形状档位（如 12/20/32）
    torch.onnx.export(ExportWrapper(model), (dummy,), onnx_path, input_names=["ids"],
                      output_names=["logprobs"], opset_version=17, dynamo=False,
                      dynamic_axes={"ids": {0: "batch", 1: "seq"}, "logprobs": {0: "batch", 1: "seq"}})
    print(f"导出 {onnx_path} ({os.path.getsize(onnx_path) / 1e6:.1f} MB)")


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    t = sub.add_parser("train")
    t.add_argument("--corpus", required=True)
    t.add_argument("--out", required=True)
    t.add_argument("--steps", type=int, default=3000)
    t.add_argument("--lr", type=float, default=2e-3)
    f = sub.add_parser("finetune")
    f.add_argument("--base", required=True)
    f.add_argument("--user-text", required=True, help="用户上屏历史，每行一句（仅本地）")
    f.add_argument("--replay", default=None, help="通用语料，混入以防遗忘")
    f.add_argument("--out", required=True)
    f.add_argument("--steps", type=int, default=150)
    f.add_argument("--lr", type=float, default=3e-4)
    e = sub.add_parser("export")
    e.add_argument("--ckpt", required=True)
    a = ap.parse_args()
    torch.manual_seed(0)
    random.seed(0)

    if a.cmd == "train":
        lines = [l for l in open(a.corpus, encoding="utf-8").read().split("\n") if l]
        random.shuffle(lines)
        n_val = len(lines) // 50
        val, tr = lines[:n_val], lines[n_val:]
        vocab = Vocab.build("\n".join(tr))
        model = TinyLM(len(vocab.itos))
        print(f"词表 {len(vocab.itos)}，参数量 {sum(p.numel() for p in model.parameters()) / 1e6:.2f}M")
        run_epochs(model, tr, vocab, a.steps, a.lr)
        print(f"验证集困惑度 {fmt_ppl(eval_ppl(model, val, vocab))}")
        save(model, vocab, a.out)
        export(a.out)
    elif a.cmd == "finetune":
        model, vocab = load(a.base)
        user = [l for l in open(a.user_text, encoding="utf-8").read().split("\n") if l]
        if not user:
            raise SystemExit("用户文本为空，不微调")
        # 独立留出：最后 20% 不参与训练，用来判断是否替换模型（不再把训练句复制后当验证集）
        random.shuffle(user)
        n_hold = len(user) // 5
        held, user = user[:n_hold], user[n_hold:]
        before = eval_ppl(model, held, vocab)
        print(f"微调前 留出集困惑度 {fmt_ppl(before)}（{len(held)} 句）")
        mix = list(user) * 8
        if a.replay:
            rep = [l for l in open(a.replay, encoding="utf-8").read().split("\n") if l]
            mix += random.sample(rep, min(len(rep), len(mix)))  # 1:1 回放通用语料
        # 只训练最后两层 + LayerNorm，降低端侧算力与遗忘风险
        for name, p in model.named_parameters():
            p.requires_grad = name.startswith(("blocks.2", "blocks.3", "ln."))
        run_epochs(model, mix, vocab, a.steps, a.lr, bs=32, log_every=50)
        after = eval_ppl(model, held, vocab)
        print(f"微调后 留出集困惑度 {fmt_ppl(after)}")
        if before is None or after is None:
            print("留出集为空，无法判断效果：仍保存模型，但不应据此替换线上模型")
        elif after >= before:
            print("留出集困惑度没有下降：不建议替换模型")
        save(model, vocab, a.out)
        export(a.out)
    else:
        export(a.ckpt)


if __name__ == "__main__":
    main()
