#!/usr/bin/env python3
"""Build the supplementary model and portable word packs. No keyboard data is read.

    python3 training/build_prediction.py model --cache <temporary> --fetch
    python3 training/build_prediction.py pack words.txt words.tsv --version 20261213
    python3 training/build_prediction.py refresh words.txt words.tsv
"""
import argparse
import collections
import hashlib
import os
import re
import tempfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1] / "prediction"
SYLLABLES = set((ROOT / "syllables.txt").read_text(encoding="utf-8").split())
SOURCE = "https://raw.githubusercontent.com/irvin/cc0-sentences/b473f2a3ee52920dce26d86cc02117479e257c18/zh-TW/"
HASHES = {
    "lms": "3fbbe5110e2b6dea7bcd8b78ff1b607f501bf67d28af3c97c9420fd0c9662d22",
    "gov_press_release": "17bc82327a57dac2f1684ebb0395824462a127c64863e111522a527411d5a1c8",
    "exam_text": "b152df7f85b996556093249270f12061e22a0e8f2c3b4adde9b5b690de1d9593",
    "cvsprint_201902": "5a73483f97a33e61064eb9b54f2fd39b85be0a92e8a7863fa1614f682874bf45",
    "g0v_slack_rand0m": "6bde40bb34ddc97b860876d03de1a04171787854bfb6aefaf596a0d2ded8086f",
    "chatlogs": "b40e2adf456cfaee38683faf52df1e4f46e8fd0dbec4a76d9619f4a0d0a55a54",
    "sayit": "87b59d5c4c80984e36877c8ff2c70fc7619ea2ce18d886db6ec579451835c58d",
    "setences": "53db978baebacf126f11dfdd19a48a61a4c46bec77c64766e328b8911733e90d",
}
VOICE = "https://raw.githubusercontent.com/common-voice/common-voice/d0e798bd58863940558aba849b68c48a29265cc9/server/data/zh-"
VOICE_HASHES = {
    "CN-cn": "f2ff2dd62368539d1de60bc6f92c1bd2a55814817afee3772bd7264ffe253f00",
    "CN-sentence-collector": "c3431534ec4dc0a087546c6e9f254295babec6a42f70bce738da629d41c76ca8",
    "CN-wiki.zh-cn": "a4ca1650995b070d72cb200123d3bd592c69668cd270870cc994c08c39135050",
    "TW-sentence-collector": "c85d4b4cb9f20195c015d4c74c947c520e6bdc9e50c83d75d0eaa77c67cf2e7b",
}
FIXES = {
    "长文导读": "chang wen dao du", "长链推理": "chang lian tui li", "长按复制": "chang an fu zhi",
    "录音转文字": "lu yin zhuan wen zi", "微调数据": "wei tiao shu ju",
    "重构": "chong gou", "重排": "chong pai", "微调": "wei tiao", "调休": "tiao xiu",
    "指令微调": "zhi ling wei tiao", "联调": "lian tiao", "调试": "tiao shi",
    "一会儿": "yi hui er", "长上下文": "chang shang xia wen", "蓝牙耳机": "lan ya er ji",
    "折叠屏": "zhe die ping", "出行": "chu xing", "好好": "hao hao", "开会": "kai hui",
    "我觉得": "wo jue de", "记得": "ji de", "什么时候": "shen me shi hou",
}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def lines(path):
    for raw in path.read_text(encoding="utf-8-sig").splitlines():
        if raw.strip() and not raw.lstrip().startswith("#"):
            yield raw.strip()


def pronounce(word):
    if word in FIXES:
        return FIXES[word]
    from pypinyin import lazy_pinyin
    return " ".join(lazy_pinyin(word))


def body_for(source):
    terms = {}
    for line in lines(source):
        fields = line.split("\t")
        if len(fields) > 3:
            raise ValueError("expected word, optional reading and optional weight")
        for word in (fields[0].split() if len(fields) == 1 else [fields[0]]):
            if not re.fullmatch("[一-鿿]{2,8}", word):
                raise ValueError(f"expected 2 to 8 Han characters: {word}")
            spelling = fields[1] if len(fields) > 1 else pronounce(word)
            weight = int(fields[2]) if len(fields) == 3 else 30
            parts = spelling.split(" ")
            if not 1 <= weight <= 100 or len(parts) != len(word) or not all(s in SYLLABLES for s in parts):
                raise ValueError(f"bad reading or weight for {word}")
            if word in terms:
                raise ValueError(f"duplicate term: {word}")
            terms[word] = f"{word}\t{spelling}\t{weight}\n"
            if len(terms) > 5000:
                raise ValueError("a pack supports at most 5000 words")
    if not terms:
        raise ValueError("empty pack")
    return "".join(terms.values()).encode()


def encode_pack(body, version):
    if not 0 < version <= 2147483647:
        raise ValueError("version must be in 1..2147483647")
    count = body.count(b"\n")
    header = f"PreludeWords1\t{version}\t{count}\t{sha(body)}\n"
    data = header.encode() + body
    if len(data) > 512 * 1024:
        raise ValueError("oversized pack")
    return data


def pack(source, destination, version=None):
    """With no explicit version, publish only a changed snapshot and increment the current version."""
    source, destination = Path(source), Path(destination)
    if source.resolve() == destination.resolve():
        raise ValueError("source and destination must differ")
    body = body_for(source)
    if version is None:
        version = 1
        if destination.exists():
            if destination.stat().st_size > 512 * 1024:
                raise ValueError("oversized active pack")
            previous = destination.read_bytes()
            line, _, old_body = previous.partition(b"\n")
            header = line.split(b"\t")
            if len(header) != 4 or header[0] != b"PreludeWords1" or not header[1].isdigit():
                raise ValueError("invalid active pack header")
            old_version = int(header[1])
            if not old_body or not old_body.endswith(b"\n") or encode_pack(old_body, old_version) != previous:
                raise ValueError("invalid active pack checksum or count")
            if old_body == body:
                print(destination, "unchanged", old_version)
                return False
            version = old_version + 1
    data = encode_pack(body, version)
    # A file sync client should not see a partial header or body.
    with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as f:
        tmp = Path(f.name)
        try:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        except BaseException:
            tmp.unlink(missing_ok=True)
            raise
    try:
        tmp.replace(destination)
    finally:
        tmp.unlink(missing_ok=True)
    print(destination, data.partition(b"\n")[0].decode())
    return True


def model(args):
    import jieba
    from opencc import OpenCC

    args.cache.mkdir(parents=True, exist_ok=True)
    jieba.dt.tmp_dir = str(args.cache)
    cc = OpenCC("t2s")
    counts = collections.defaultdict(collections.Counter)
    seen = set()
    for key, expected in {**HASHES, **VOICE_HASHES}.items():
        path = args.cache / (key + ".txt")
        if args.fetch and not path.is_file():
            url = VOICE + path.name.replace("-", "/", 1) if key in VOICE_HASHES else SOURCE + path.name
            with urllib.request.urlopen(url, timeout=60) as response:
                path.write_bytes(response.read())
        if sha(path.read_bytes()) != expected:
            raise ValueError(f"unexpected sha256 for {path}")
        for row in lines(path):
            for text in re.findall("[一-鿿]{3,}", cc.convert(row)):
                if text in seen or len(text) > 64 or re.search("地址|电话|身份证|密码|账号|验证码|手机号", text):
                    continue
                seen.add(text)
                index = 0
                for word in jieba.cut(text, HMM=False):
                    if index and len(word) <= 4:
                        for size in range(1, min(4, index) + 1):
                            counts[text[index-size:index]][word] += 1
                    index += len(word)

    # Keep aggregate, repeated suffix transitions only. Starters are curated.
    for prefix, bucket in counts.items():
        for word in list(bucket):
            if bucket[word] < 2 or word == prefix:
                del bucket[word]
    for line in lines(ROOT / "links.txt"):
        key, *options = line.split()
        for i, word in enumerate(options):
            counts[key][word] += max(3, round(42 * .73**i)) if key != "*" else 100 - 5*i
            if key != "*":
                # A whole short utterance carries stronger intent than its last character.
                counts["!" + key][word] = max(1, round(100 * .73**i))
    out = []
    for prefix, bucket in sorted(counts.items()):
        for word, count in sorted(bucket.items(), key=lambda it: (-it[1], it[0]))[:24]:
            out.append(f"{prefix}\t{word}\t{count}\n")
    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / "context.tsv").write_bytes("".join(out).encode())
    print("segments", len(seen), "transitions", len(out))
    pack(ROOT / "modern.txt", args.out / "words.tsv", 20261213)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="task", required=True)
    m = sub.add_parser("model")
    m.add_argument("--cache", required=True, type=Path)
    m.add_argument("--fetch", action="store_true")
    m.add_argument("--out", type=Path, default=ROOT)
    for name in ("pack", "refresh"):
        p = sub.add_parser(name)
        p.add_argument("source", type=Path)
        p.add_argument("out", type=Path)
        if name == "pack":
            p.add_argument("--version", type=int, required=True)
    args = parser.parse_args()
    if args.task == "model":
        model(args)
    else:
        pack(args.source, args.out, getattr(args, "version", None))


if __name__ == "__main__":
    main()
