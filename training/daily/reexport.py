"""Rebuild the selected neural assets from local training checkpoints, on CPU.

No corpus or teacher is required. This verifies exports from a completed run,
not bitwise determinism of a second training run. Use trusted checkpoints only.
"""
import argparse
from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory

import torch

from attention import Attention, Compact
from attention_export import export, restore_rotary, verify
from builtin import pack
from recurrent import network
from rotkey import RotaryKeys, export as export_keys

EXTRA = ('ja','ko','es','fr','de','pt','ru')


def load(path):
    return torch.load(path, map_location='cpu', weights_only=True)


def match(label, data, path, digest=None):
    actual = sha256(data).hexdigest()
    if data != path.read_bytes() or (digest is not None and actual != digest):
        raise ValueError(f'{label} export differs from {path} (rebuilt {actual})')
    print(label, len(data), actual, flush=True)


def check_model(work, tmp, code, kind):
    run = work/'out'/code
    source = run/'pack'
    if code == 'zh':
        model = Attention(width=192, heads=6, layers=6, window=64, vocabulary=source/'vocab.txt')
    elif code == 'en':
        model = Attention(size=12288, window=32)
    elif kind == 'words' and code != 'ko':
        model = Compact()
    else:
        model = network(code, kind, source)
    model.load_state_dict(load(run/(kind+'.pt')))
    model.eval()
    if code in ('zh','en'):
        restore_rotary(model,run)
    data = export(model, paths=True, integer_output=True) if code == 'zh' else model.quantize()
    meta = json.loads((run/(kind+'.json')).read_bytes())
    match(f'{code}-{kind}', data, source/(kind+'.bin'), meta['sha256'])
    if code in ('zh','en'):
        verify(model, data)
        # Also validate the ordered vocabulary and the actual app envelope.
        folder = tmp/code/'pack'
        folder.mkdir(parents=True)
        (folder/'vocab.txt').write_bytes((source/'vocab.txt').read_bytes())
        (folder/'words.bin').write_bytes(data)
        name = f'daily-{code}.bin'
        pack(folder.parent, tmp/name)
        match(name, (tmp/name).read_bytes(), work/'assets'/name)


def check_keys(work, tmp):
    exp = work/'experiments'
    share = json.loads((exp/'keys/trace.json').read_bytes())['transition_share']
    base, tuned = [load(exp/k/'full.pt') for k in ('rotkey','rotmix')]
    weights = load(exp/'keys/full.pt')
    if (base.keys() != tuned.keys() or base.keys() != weights.keys() or not 0 <= share <= 1
            or any(not torch.equal(torch.lerp(v, tuned[k], share), weights[k]) for k,v in base.items())):
        raise ValueError('key checkpoint differs from the two source checkpoints')
    model = RotaryKeys()
    model.load_state_dict(weights)
    restore_rotary(model,exp/'keys')
    export_keys(model, tmp)
    match('keys.onnx', (tmp/'keys.onnx').read_bytes(), work/'assets/keys.onnx')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work',type=Path)
    parser.add_argument('--only',choices=('zh','en','keys',*EXTRA),nargs='+',
                        default=('zh','en','keys',*EXTRA))
    args = parser.parse_args()
    torch.set_num_threads(3)
    torch.set_num_interop_threads(1)
    torch.use_deterministic_algorithms(True)
    with TemporaryDirectory() as folder:
        tmp = Path(folder)
        for code in dict.fromkeys(args.only):
            if code == 'keys':
                check_keys(args.work, tmp)
                continue
            check_model(args.work,tmp,code,'words')
            if code in EXTRA:
                check_model(args.work,tmp,code,'keys')


if __name__ == '__main__':
    main()
