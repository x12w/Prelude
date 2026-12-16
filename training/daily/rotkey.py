"""Key distributions over spelling prefixes, with a shared causal rotary encoder."""
import argparse
import json
import math
import os
from pathlib import Path
import time

import numpy as np
import torch
from torch import nn
from torch.nn import functional as F

from attention import Layer
from keys import SEED, CONTEXT, ENGLISH, T9, rates, population, stroke_weights


class RotaryKeys(nn.Module):
    def __init__(self, width=128, depth=5, heads=4):
        super().__init__()
        self.size, self.width, self.window = 38, width, CONTEXT-1
        self.key_mode = True
        self.emb = nn.Embedding(38, width)
        self.layers = nn.ModuleList(Layer(width, heads, .045) for _ in range(depth))
        self.out = nn.LayerNorm(width)
        self.head = nn.Linear(width, 60)
        freqs = 300. ** (-torch.arange(0,width//heads,2) / (width//heads))
        angle = torch.outer(torch.arange(CONTEXT), freqs)
        self.register_buffer('cos',angle.cos(),persistent=False)
        self.register_buffer('sin',angle.sin(),persistent=False)
        nn.init.normal_(self.emb.weight, std=.07)
        for layer in self.layers:
            nn.init.normal_(layer.down.weight,std=.024)
            nn.init.normal_(layer.out.weight,std=.033)

    def forward(self, ids):
        h = self.emb(ids)*math.sqrt(self.width)
        for layer in self.layers:
            h = layer(h,self.cos[:ids.size(1)],self.sin[:ids.size(1)])
        logits = self.head(self.out(h))
        mode = ids[:, :1, None]
        letters = torch.where(mode == ENGLISH, logits[:,:,26:52], logits[:,:,:26])
        return torch.cat([letters.masked_fill(mode==T9,-10000.),
                          logits[:,:,52:].masked_fill(mode!=T9,-10000.)],dim=-1)


def export(net,output):
    from attention_export import export, save_rotary
    import onnxruntime as ort
    net.cpu().eval()
    graph = export(net)
    sess = ort.InferenceSession(graph,providers=['CPUExecutionProvider'])
    rng = np.random.default_rng(SEED+70)
    largest = 0
    with torch.no_grad():
        for k in range(1,25):
            for mode in range(1,4):
                test = rng.integers(30,38,size=(1,k)) if mode==T9 else rng.integers(4,30,size=(1,k))
                test[0,0] = mode
                if k>4:
                    test[0,k//2] = mode
                a = net(torch.from_numpy(test))[:,-1].softmax(-1).numpy()
                b = sess.run(None, {'ids':test})[0]
                e = np.abs(a-b).max()
                if not e < 2.e-5 or b.shape != (1,34):
                    raise ValueError(('ONNX mismatch',k,mode,e))
                largest = max(largest,e)
    print('exported',len(graph),'max_error',largest,flush=True)
    save_rotary(net,output)
    torch.save(net.state_dict(),output/'keys.pt')
    (output/'keys.onnx').write_bytes(graph)


def train(args):
    args.out.mkdir(parents=True,exist_ok=True)
    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    torch.manual_seed(SEED)
    torch.use_deterministic_algorithms(True)
    if args.device=='cuda':
        os.environ.setdefault('CUBLAS_WORKSPACE_CONFIG',':4096:8')
        torch.cuda.set_per_process_memory_fraction(.20)
    net = RotaryKeys(args.width,args.depth)
    if args.initial is not None:
        net.load_state_dict(torch.load(args.initial,map_location='cpu',weights_only=True))
    if args.transition:
        # Both states share the same initialization. Blend full-precision
        # weights before quantizing so phones run a single graph per prefix.
        target = torch.load(args.transition, map_location='cpu', weights_only=True)
        base = net.state_dict()
        if target.keys()!=base.keys() or any(target[k].shape!=v.shape for k,v in base.items()):
            raise ValueError('incompatible transition checkpoint')
        net.load_state_dict({k:torch.lerp(v,target[k],args.share) for k,v in base.items()})
        torch.save(net.state_dict(),args.out/'full.pt')
        (args.out/'trace.json').write_text(json.dumps({'transition_share':args.share})+'\n')
    if args.check:
        export(net,args.out)
        return
    rows = np.fromfile(args.rows,dtype='u1').reshape(-1,CONTEXT+1)
    if not len(rows) or rows.max()>=38 or not np.isin(rows[:,0],[1,2,3]).all():
        raise ValueError('invalid key training set')
    data = torch.from_numpy(rows)
    valid = population(args.work,False).long()
    net.to(args.device)
    opt = torch.optim.AdamW(net.parameters(), lr=args.lr, weight_decay=.015)
    begin = time.monotonic()
    best, chosen, trace = -1,0,[]
    for step in range(1,args.steps+1):
        start = time.monotonic()
        opt.param_groups[0]['lr'] = args.lr*min(step/(args.steps*.04),1)*(.54+.46*math.cos(math.pi*step/args.steps))
        net.train()
        rows = data[torch.randint(len(data),(args.batch,))].long().to(args.device)
        x = rows[:,:-1]
        y = (rows[:,1:]-4).clamp_min(-1)
        with torch.autocast(device_type=args.device,enabled=args.device=='cuda',dtype=torch.bfloat16):
            logits = net(x)
            raw = F.cross_entropy(logits.transpose(1,2),y,ignore_index=-1,reduction='none')
            weights = stroke_weights(x,y,True)
            # Early training sees more of the longer spelling sequences.
            # Slowly move toward equal word contributions at convergence.
            total = weights.sum(1).clamp_min(1)
            scale = total.pow(-min(1,.55+step/args.steps))
            loss = (((raw*weights).sum(1)*scale).sum()/(total*scale).sum())
        opt.zero_grad(set_to_none=True)
        loss.backward()
        torch.nn.utils.clip_grad_norm_(net.parameters(),1.,error_if_nonfinite=True)
        opt.step()
        if args.duty<1:
            if args.device=='cuda':
                torch.cuda.synchronize()
            time.sleep((time.monotonic()-start)*(1/args.duty-1))
        if step%500==0 or step==1:
            print(step,round(float(loss.detach()),5),round(time.monotonic()-begin,2),flush=True)
        if step % args.interval==0 or step==args.steps:
            counts = rates(net,valid)
            score = np.mean((counts[:,1]+.4*counts[:,2])/counts[:,0])
            trace.append(dict(step=step,counts=counts.tolist(),score=float(score)))
            print('validation',step,counts[:,1]/counts[:,0],float(score),flush=True)
            if score>best:
                best,chosen=score,step
                torch.save(net.state_dict(),args.out/'full.pt')
    (args.out/'trace.json').write_text(json.dumps(dict(chosen=chosen,trace=trace))+'\n')
    net.load_state_dict(torch.load(args.out/'full.pt',weights_only=True,map_location='cpu'))
    export(net,args.out)
    print('selected',chosen,flush=True)


if __name__=='__main__':
    p = argparse.ArgumentParser(description=__doc__)
    for name in ('work','rows','out'):
        p.add_argument(name,type=Path)
    p.add_argument('--device',choices=['cuda','cpu'],default='cpu')
    p.add_argument('--duty',type=float,default=1.)
    p.add_argument('--threads',type=int,default=2)
    p.add_argument('--initial',type=Path)
    p.add_argument('--check',action='store_true')
    p.add_argument('--transition',type=Path,help='blend the continuation into --initial before export')
    p.add_argument('--share',type=float)
    p.add_argument('--steps',type=int,default=120000)
    p.add_argument('--batch',type=int,default=256)
    p.add_argument('--width',type=int,default=128)
    p.add_argument('--depth',type=int,default=5)
    p.add_argument('--lr',type=float,default=.0018)
    p.add_argument('--interval',type=int,default=4000)
    args=p.parse_args()
    if args.transition or args.share is not None:
        if not (args.initial and args.transition and args.check and args.share is not None and 0<=args.share<=1):
            p.error('interpolation needs --check, --initial, --transition and --share in [0,1]')
    if not 0<args.duty<=1 or min(args.steps,args.interval,args.threads)<1:
        raise ValueError('training configuration')
    train(args)
