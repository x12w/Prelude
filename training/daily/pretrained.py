"""Offline lexical teachers. The only text embedded is the fixed training vocabulary."""
import argparse
import csv
from pathlib import Path

from sources import HERE, source, verify

MANIFEST = {name: (sha, url) for name, sha, url in csv.reader(
    (r for r in (HERE/'teachers.tsv').read_text().splitlines() if r and not r.startswith('#')),
    delimiter='\t')}
BGE = 'bge-small-zh-v1.5'


def snapshot(cache, model, fetch=False):
    for name in ('config.json', 'tokenizer_config.json', 'tokenizer.json', 'model.safetensors'):
        source(cache, model+'/'+name, fetch, MANIFEST)
    return cache / model


def tags():
    import jieba
    dictionary = Path(jieba.__file__).with_name('dict.txt')
    verify(dictionary, '7197c3211ddd98962b036cdf40324d1ea2bfaa12bd028e68faa70111a88e12a8')
    with dictionary.open() as file:
        return {row[0]: row[2] for row in map(str.split, file)}


def embed(folder, vocab, output):
    import numpy as np
    import torch
    from transformers import AutoModel, AutoTokenizer
    torch.set_num_threads(3)
    torch.set_num_interop_threads(1)
    options = dict(local_files_only=True, trust_remote_code=False)
    tok = AutoTokenizer.from_pretrained(folder, **options)
    net = AutoModel.from_pretrained(folder, use_safetensors=True, **options).eval()
    words = ['', ''] + vocab.read_text().splitlines()
    if len(words) != 16384:
        raise ValueError('unexpected Chinese vocabulary')
    vectors = []
    with torch.inference_mode():
        for i in range(0, len(words), 256):
            batch = tok(words[i:i+256], padding=True, return_tensors='pt')
            cls = net(**batch).last_hidden_state[:, 0, :]
            vectors.append(torch.nn.functional.normalize(cls, dim=-1))
    np.savez(output, terms=np.asarray(words), vectors=torch.cat(vectors).numpy())


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('cache', type=Path)
    parser.add_argument('vocab', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--fetch', action='store_true')
    args = parser.parse_args()
    embed(snapshot(args.cache, BGE, args.fetch), args.vocab, args.output)
