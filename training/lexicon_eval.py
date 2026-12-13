#!/usr/bin/env python3
"""词典更新的评测任务：UD GSD（通用书面语）、评论测试集（旧词典的同领域语料）、现代常用词探针。

Tatoeba 在部分网络环境下载不到，这里只用 prediction_eval.py 里的 UD 和评论两组，另加 training/lexicon_probe.txt。
输出与 prediction_eval.py 同格式（组\t任务\t上文\t编码\t目标），用 android/jvmtest/compare.sh 跑：

  python3 training/lexicon_eval.py --cache CACHE --data data --split test --out tasks.tsv --fetch
  bash android/jvmtest/compare.sh . data-old ort-1.20.0.jar tasks.tsv
  bash android/jvmtest/compare.sh . data-new ort-1.20.0.jar tasks.tsv
"""
import argparse
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import prediction_eval as pe  # noqa: E402
from pypinyin import lazy_pinyin  # noqa: E402

HAN = re.compile(r"[一-鿿]+")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cache", type=Path, required=True)
    ap.add_argument("--data", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--split", choices=["dev", "test"], default="test")
    ap.add_argument("--fetch", action="store_true")
    args = ap.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    args.new_snapshot = False
    pe.jieba.dt.tmp_dir = str(args.cache)
    rows = []
    groups = [("UD", pe.ud(pe.ensure_source(args, f"ud-{args.split}.conllu"))),
              ("Review", pe.reviews(args.data / "test.tsv", args.split))]
    for name, items in groups:
        for row in pe.build(items, 0):
            rows.append("\t".join((name,) + row))
    if args.split == "test":
        probe = Path(__file__).resolve().parent / "lexicon_probe.txt"
        for line in probe.read_text(encoding="utf-8").splitlines():
            if line.startswith("#"):
                continue
            for w in line.split():
                if HAN.fullmatch(w):
                    py = lazy_pinyin(w)
                    rows.append("\t".join(("Probe", "word", "", "".join(py), w)))
                    rows.append("\t".join(("Probe", "initials", "", "".join(s[0] for s in py), w)))
    args.out.write_text("\n".join(rows) + "\n", encoding="utf-8")
    print(args.out, "tasks", len(rows), "sha256", pe.sha(args.out.read_bytes()))


if __name__ == "__main__":
    main()
