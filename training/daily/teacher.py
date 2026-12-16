"""Produce optional, training-only distributions for longer Mandarin prefixes.

The model is read from a local, pinned safetensors snapshot. A partial next
token distribution never supplies a history token. The predictor always reads
the visible characters from the original training stream.
"""
import argparse
import hashlib
import json
from pathlib import Path
import time

import numpy as np

from pretrained import MANIFEST, snapshot

PART = 2048
TOP = 24
DEFAULT = 'Qwen3-0.6B-Base'
LARGE = 'Qwen3-1.7B-Base'


def digest(path):
    with path.open('rb') as src:
        return hashlib.file_digest(src,'sha256').hexdigest()


def specification(work, teacher):
    streams = ['train.labels','train.words','train.lines','pack/vocab.txt']
    return {'version':1, 'streams':{k:digest(work/k) for k in streams}, 'name':teacher,
            'model':MANIFEST[teacher+'/model.safetensors'][0], 'top':TOP, 'size':PART}


def select(work):
    # One real, uninterrupted utterance per row. Never concatenate short
    # messages. Bias toward long training contexts, with two shorter controls.
    x = np.memmap(work/'train.words','<u2','r')
    offsets = np.flatnonzero(x==0)
    lengths = np.diff(offsets,append=len(x))-1
    rng = np.random.default_rng(156465)
    long = np.flatnonzero(lengths>=29)
    mid = rng.choice(np.flatnonzero((lengths>=18)&(lengths<29)),315000,replace=False)
    short = rng.choice(np.flatnonzero((lengths>=12)&(lengths<18)),140000,replace=False)
    selected = rng.permutation(np.r_[long,mid,short])
    order = np.zeros(len(lengths),dtype='i4')
    order[selected] = np.arange(1,len(selected)+1,dtype='i4')
    rows = [None]*len(selected)
    with (work/'train.lines').open() as src:
        for i,line in enumerate(src):
            pos = order[i]
            if pos>0:
                clean = line.replace(' ','').strip()
                if len(clean)!=lengths[i] or lengths[i]>64:
                    raise ValueError('expected a bounded stream with one ID per character')
                rows[pos-1] = int(offsets[i]),clean
    if i+1!=len(lengths) or not all(rows):
        raise ValueError('unaligned training text')
    return rows


def alignment(rows, labels, tokenizer):
    enc = tokenizer.encode_batch([text for offset,text in rows])
    length = np.array([len(e.ids) for e in enc])
    order = np.argsort(length,kind='stable')
    tokens = np.zeros((len(rows),length.max()),dtype='i8')
    prefix = np.zeros_like(tokens,dtype='i4')
    for i in order:
        start,text = rows[i]
        ids = enc[i].ids
        tokens[i,:len(ids)] = ids
        spans = enc[i].offsets
        for j,((_,end),(begin,_)) in enumerate(zip(spans,spans[1:])):
            # Require an original word boundary. Retokenizing the left in
            # isolation must give exactly the same IDs as the causal pass.
            if end<5 or end!=begin or not labels[start+1+end] or text[end]=='，':
                continue
            if tokenizer.encode(text[:end]).ids==ids[:j+1]:
                prefix[i,j] = end
    return tokens,prefix,order,length


def predict(rows, labels, tokenizer, net, weights, args):
    import torch
    tokens,valid,order,length = alignment(rows,labels,tokenizer)
    all_rows,choice,probs,positions = [],[],[],[]
    with torch.inference_mode():
        for i in range(0,len(order),args.batch):
            tick = time.monotonic()
            select = order[i:i+args.batch]
            width = length[select].max()
            x = torch.from_numpy(tokens[select,:width]).to(args.device)
            row,pos = np.nonzero(valid[select,:width])
            if len(row)==0:
                continue
            h = net(input_ids=x,use_cache=False).last_hidden_state[row,pos]
            best = (h @ weights.T).float().softmax(-1).topk(TOP)
            all_rows.append(select[row])
            positions.append(valid[select[row],pos])
            choice.append(best.indices.cpu().numpy().astype('<u2'))
            probs.append(best.values.cpu().numpy().astype('<f2'))
            if args.duty<1:
                time.sleep((time.monotonic()-tick)*(1/args.duty-1))
    p,ids,n,source = map(np.concatenate,(probs,choice,positions,all_rows))
    if not np.isfinite(p).all() or n.min()<5 or n.max()>63:
        raise ValueError('invalid teacher probabilities or history')
    return dict(starts=np.array([i for i,_ in rows],dtype='<i4'),
                length=np.array([len(s) for _,s in rows],dtype='u1'), probs=p, ids=ids,
                prefix=n.astype('u1'), sentence=source.astype('<u2'))


def write_answers(work, cache, output, args):
    from tokenizers import Tokenizer
    teacher = snapshot(cache,args.teacher,args.fetch)
    output.mkdir(exist_ok=True,parents=True)
    meta = specification(work,args.teacher)
    manifest = output/'manifest.json'
    if manifest.exists() and json.loads(manifest.read_text())!=meta:
        raise ValueError('use a separate folder for a different vocabulary, stream, or teacher')
    if not manifest.exists() and any(output.glob('*.npz')):
        raise ValueError('unidentified teacher labels in output folder')
    tokenizer = Tokenizer.from_file(str(teacher/'tokenizer.json'))
    words = ['','']+(work/'pack/vocab.txt').read_text().splitlines()
    pieces = [x.ids for x in tokenizer.encode_batch(words)]
    allowed = np.array([i for i in range(2,len(words)) if len(pieces[i])==1],dtype='<u2')
    codes = [pieces[i][0] for i in allowed]
    if len(words)!=16384 or len(codes)<TOP or len(set(codes))!=len(codes):
        raise ValueError('ambiguous or unsupported teacher dictionary')
    manifest.write_text(json.dumps(meta,sort_keys=True)+'\n')
    dictionary = output/'allowed.npy'
    if dictionary.exists():
        if not np.array_equal(np.load(dictionary),allowed):
            raise ValueError('teacher vocabulary mismatch')
    else:
        np.save(dictionary,allowed)
    rows = select(work)
    parts = (len(rows)+PART-1)//PART
    print('training utterances',len(rows),'parts',parts,'one-token dictionary',len(codes),flush=True)
    selections = [j for j in range(args.start,min(parts,args.stop or parts))
                  if not (output/f'{j:05}.npz').is_file()]
    if not selections:
        return
    import torch
    from transformers import AutoModelForCausalLM
    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    if args.device=='cuda':
        torch.cuda.set_per_process_memory_fraction(.26 if args.teacher==DEFAULT else .51)
    lm = AutoModelForCausalLM.from_pretrained(teacher,local_files_only=True,trust_remote_code=False,
            use_safetensors=True,dtype=torch.bfloat16).eval()
    # The full output projection contains many tokens that are unusable by
    # the keyboard. Only move the eligible rows and decoder to the device.
    weights = lm.lm_head.weight.detach()[codes].contiguous().to(args.device)
    decoder = lm.model.to(args.device)
    del lm
    labels = np.memmap(work/'train.labels','<u2','r')
    begin = time.monotonic()
    total = 0
    for j in selections:
        pred = predict(rows[j*PART:(j+1)*PART],labels,tokenizer,decoder,weights,args)
        path = output/f'{j:05}.npz'
        with path.with_suffix('.tmp').open('wb') as dst:
            np.savez(dst,**pred)
        path.with_suffix('.tmp').replace(path)
        total += len(pred['prefix'])
        print('part',j,'aligned',len(pred['prefix']),'total',total,
              'seconds',round(time.monotonic()-begin,1),flush=True)


if __name__=='__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('work','cache','output'):
        parser.add_argument(name,type=Path)
    parser.add_argument('--teacher',choices=[DEFAULT,LARGE],default=DEFAULT)
    parser.add_argument('--fetch',action='store_true')
    parser.add_argument('--device',choices=['cpu','cuda'],default='cpu')
    parser.add_argument('--threads',type=int,default=5)
    parser.add_argument('--batch',type=int,default=24)
    parser.add_argument('--start',type=int,default=0)
    parser.add_argument('--stop',type=int,help='exclusive final part index')
    parser.add_argument('--duty',type=float,default=1.)
    args = parser.parse_args()
    if (args.threads<1 or args.batch<1 or args.start<0 or not 0<args.duty<=1 or
            args.stop is not None and args.stop<=args.start):
        parser.error('invalid worker or part selection')
    write_answers(args.work,args.cache,args.output,args)
