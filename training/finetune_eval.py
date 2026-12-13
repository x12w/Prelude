#!/usr/bin/env python3
# 端侧微调评估（docs/on-device-finetune-eval-2026-12-13.md）。用法：finetune_eval.py 500 bias,lora,last1,full
# 需要 /tmp/ftdata/{train,test}.conllu（UD_Chinese-GSDSimp r2.17，raw.githubusercontent.com）
# 微调效果：UD 中文（维基体，训练语料之外）当作“用户数据”；评估领域内/外困惑度和下一字 top1
import sys, math, random, time, torch, torch.nn as nn, torch.nn.functional as F
sys.path.insert(0, '/home/user/shurufa/training')
from tiny_lm import TinyLM, Vocab, make_batches, PAD
torch.set_num_threads(1); torch.manual_seed(0); random.seed(0)
voc = Vocab.load('/home/user/shurufa/data/lm/vocab.txt')
def sents(p): return [l[9:].strip() for l in open(p, encoding='utf-8') if l.startswith('# text = ')]
user = sents('/tmp/ftdata/train.conllu'); held = sents('/tmp/ftdata/test.conllu')
random.shuffle(user)
gen = [l.split('\t')[2] for l in open('/home/user/shurufa/data/test.tsv', encoding='utf-8') if l.split('\t')[2]][:1500]
def evaluate(m, lines):
    m.eval(); tot=n=hit=0
    with torch.no_grad():
        for x in make_batches(lines, voc, 32, 64, shuffle=False):
            lg = m(x[:, :-1]); y = x[:, 1:]; mask = y != PAD
            tot += F.cross_entropy(lg.reshape(-1, lg.shape[-1]), y.reshape(-1), ignore_index=PAD, reduction='sum').item()
            hit += ((lg.argmax(-1) == y) & mask).sum().item(); n += mask.sum().item()
    return math.exp(tot/n), hit/n
def load():
    m = TinyLM(len(voc.itos), 192, 4, 4, 32); m.load_state_dict(torch.load('/home/user/shurufa/data/lm/model.pt', map_location='cpu')); return m
def setup(m, scheme):
    for p in m.parameters(): p.requires_grad = False
    extra = []
    if scheme == 'full':
        for p in m.parameters(): p.requires_grad = True
    elif scheme == 'last1':
        for p in list(m.blocks[-1].parameters()) + list(m.ln.parameters()): p.requires_grad = True
    elif scheme == 'lora':
        for b in m.blocks:
            for name in ['qkv', 'proj']:
                lin = getattr(b, name)
                A = nn.Parameter(torch.randn(8, lin.in_features) * 0.01); B = nn.Parameter(torch.zeros(lin.out_features, 8)); extra += [A, B]
                lin.forward = (lambda o, A, B: (lambda x: o(x) + (x @ A.T) @ B.T * 2.0))(lin.forward, A, B)
    elif scheme == 'bias':
        ob = nn.Parameter(torch.zeros(len(voc.itos))); extra.append(ob)
        f = m.forward; m.forward = lambda ids: f(ids) + ob
    return [p for p in m.parameters() if p.requires_grad] + extra
LR = {'full': 1e-4, 'last1': 3e-4, 'lora': 1e-3, 'bias': 1e-2}
base = load()
print('base', 'user-held ppl/top1 %.1f %.3f' % evaluate(base, held), 'general %.1f %.3f' % evaluate(base, gen))
for N in [int(a) for a in sys.argv[1].split(',')]:
    corpus=[l.strip() for l in open('/home/user/shurufa/data/corpus.txt',encoding='utf-8') if l.strip()]
    random.seed(1); replay=random.sample(corpus,N)
    data = user[:N] + replay
    for scheme in sys.argv[2].split(','):
        m = load(); params = setup(m, scheme); opt = torch.optim.AdamW(params, lr=LR[scheme], weight_decay=0.0)
        t = time.time(); steps = 0
        for ep in range(3):
            m.train()
            for x in make_batches(data, voc, 32, 16):
                lg = m(x[:, :-1]); loss = F.cross_entropy(lg.reshape(-1, lg.shape[-1]), x[:, 1:].reshape(-1), ignore_index=PAD)
                opt.zero_grad(); loss.backward(); torch.nn.utils.clip_grad_norm_(params, 1.0); opt.step(); steps += 1
        dt = time.time() - t
        print(f'N={N} {scheme:5s} steps={steps} train={dt:.1f}s', 'user-held %.1f %.3f' % evaluate(m, held), 'general %.1f %.3f' % evaluate(m, gen), flush=True)
