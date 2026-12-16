"""Synthetic local history from the visible part of each held-out sentence."""
import csv

from report import conversation_ids, paired, read


def trials(work):
    # Select one position per sentence. Use length only, never the outcome or
    # presence of the target in the vocabulary. Keep the longest available
    # position for out-of-range messages.
    selected = {}
    for name, bins in [('test', ('long',)), ('overflow-test', ('33-48','49-64','65-128','129plus'))]:
        with (work/name/'zh.tsv').open() as f:
            for row in csv.reader(f, delimiter='\t'):
                group, index, part, n, left, target, _ = row
                if part not in bins:
                    continue
                key = group, index
                if key not in selected or int(n) > int(selected[key][3]):
                    selected[key] = [group,index,'long',n,left,target,'']
    return list(selected.values())


def prepare(work):
    import mandarin
    mandarin.jieba.dt.tmp_dir = str((work/'out/zh').resolve())
    folder = work/'history-test'
    folder.mkdir(exist_ok=True)
    control = folder/'plain'
    control.mkdir(exist_ok=True)
    rows = trials(work)
    # Segment without the following word. Giving the engine the original
    # reference segmentation would allow right-side information to leak in.
    tokens = mandarin.segment([r[4] for r in rows]).splitlines()
    with (control/'zh.tsv').open('w') as plain, (folder/'zh.tsv').open('w') as typed:
        for row, pieces in zip(rows, tokens, strict=True):
            if not pieces or pieces.replace(' ','') != row[4]:
                raise ValueError('history changed the text before the cursor')
            print(*row, sep='\t', file=plain)
            row[4] = pieces.strip()
            print(*row, sep='\t', file=typed)
    return folder


def summarize(work, reports):
    folder = work/'history-test'
    ids = conversation_ids(work/'test').get('zh')
    groups = {}
    with (folder/'zh.tsv').open() as f:
        for corpus, index, part, n, tokens, target, _ in csv.reader(f, delimiter='\t'):
            groups[corpus,index] = 'repeated' if target in tokens.split() else 'other'

    def load(tag):
        out = read(folder/tag/'zh.tsv')
        if len(out)!=len(groups):
            raise ValueError('incomplete history replay')
        for (code,corpus,index,part,n,width,kind), value in list(out.items()):
            if code!='zh' or part!='long' or kind!='next':
                raise ValueError('expected next-word prediction only')
            label = groups[corpus,index]
            out[code,corpus,index,label,n,width,kind] = value
        return out

    for tag, left, right in [('history','before','after'),
                             ('history-old-effect','plain-before','before'),
                             ('history-new-effect','plain-after','after')]:
        rows = list(paired(load(left),load(right),clusters=ids))
        with (reports/(tag+'.tsv')).open('w',newline='') as dst:
            writer = csv.DictWriter(dst,fieldnames=list(rows[0]),delimiter='\t',lineterminator='\n')
            writer.writeheader()
            writer.writerows(rows)


def transfer(folder, reports):
    # Each model qualifies its own starting choices. These conditional rows
    # describe stability within that model, not a paired delta across models.
    from collections import defaultdict
    results = []
    for tag in ('before','after'):
        bins = defaultdict(list)
        records = {}
        with (folder/f'transfer-{tag}.tsv').open() as f:
            for source, index, scene, choice, count, before, after in csv.reader(f, delimiter='\t'):
                key = source,index,scene
                episode = records.setdefault(key, [])
                if (count!=('1','2','5')[len(episode)] or
                        episode and episode[0]!=(choice,before)):
                    raise ValueError('inconsistent sequence of choices')
                episode.append((choice,before))
                bins[scene,choice,int(count)].append((int(before),int(after)))
        if not records or any(len(t)!=3 for t in records.values()):
            raise ValueError('incomplete transfer replay')
        for (scene,choice,count), ranks in sorted(bins.items()):
            row = dict(model=tag,prompt=scene,accepted=choice,taps=count,n=len(ranks))
            for k in (1,3,5):
                row[f'cold{k}'] = sum(0<a<=k for a,b in ranks)
                row[f'after{k}'] = sum(0<b<=k for a,b in ranks)
                row[f'lost{k}'] = sum(0<a<=k and not 0<b<=k for a,b in ranks)
                row[f'gained{k}'] = sum(0<b<=k and not 0<a<=k for a,b in ranks)
            results.append(row)
    with (reports/'transfer.tsv').open('w',newline='') as dst:
        writer = csv.DictWriter(dst,fieldnames=list(results[0]),delimiter='\t',lineterminator='\n')
        writer.writeheader()
        writer.writerows(results)
