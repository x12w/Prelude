"""Independent cloze norms. Only sentence text, target words and aggregate rates.

Keep the original word in Mandarin, Japanese, Russian and Korean. Use
modal completions in the other five languages. Compare keyboard versions
within each study only. The elicitation protocols and target units differ.
"""
import argparse
from collections import Counter, defaultdict
import csv
from math import exp, isfinite
from pathlib import Path
import re
import unicodedata
import xml.etree.ElementTree as ET
from zipfile import ZipFile

from sources import source

WORD = re.compile("[a-z]+(?:'[a-z]+)?")


def bsc_votes(pred):
    """Invert the published half-logit, including the half-vote zero correction."""
    if not isfinite(pred):
        raise ValueError('non-finite BSC score')
    votes = 74/(1+exp(-2*pred))
    if abs(votes-.5)<1e-6:
        return 0
    if abs(votes-round(votes))>1e-6:
        raise ValueError('unexpected BSC vote count')
    return round(votes)


def bsc_scores(path):
    # Read only SN, NW, WORD and PRED in the word table of this fixed XLSX.
    left = defaultdict(str)
    count = Counter()
    for i,(sn,nw,word,pred) in enumerate(xlsx(path,'ABCI',2)):
        if not i:
            if (sn,nw,word,pred)!=('SN','NW','WORD','PRED'):
                raise ValueError('unexpected BSC headers')
            continue
        count[sn] += 1
        if (count[sn]!=int(nw) or not re.fullmatch('[一-鿿]+',word)
                or not isfinite(float(pred))):
            raise ValueError('invalid word or order in BSC')
        prefix = left[sn]
        if prefix:
            # PRED = 0.5 * log(p / (1 - p)). Zero is 37 of 74 readers.
            yield sn, prefix, word, bsc_votes(float(pred)), len(prefix)
        left[sn] += word
    if len(count)!=150 or sum(count.values())!=1685:
        raise ValueError('incomplete BSC')


def bsc(path):
    for sn,prefix,word,votes,n in bsc_scores(path):
        yield sn,prefix,word,votes>=37,n


def agreement(work, output):
    """Post-hoc breakdown of the same frozen BSC trials, with no new inference."""
    from report import conversation_ids, paired, read
    folder = work/'cloze'
    source_rows = list(bsc_scores(source(work/'raw','BSC.Word.Info.v2.xlsx')))
    units = conversation_ids(folder)['zh']
    labels = {}
    with (folder/'zh.tsv').open() as src:
        for corpus,i,part,length,text,target,_ in csv.reader(src, delimiter='\t'):
            sid,prefix,word,votes,n = source_rows[int(i)]
            span = 'long' if n>=12 else 'short'
            if ((sid,prefix,word,n) != (units[corpus,i],text,target,int(length))
                    or part != span+('-high' if votes>=37 else '-lower')):
                raise ValueError('BSC cases changed since replay')
            band = ('00-24','25-49','50-74','75-100')[4*votes//74 if votes<74 else 3]
            labels['zh',corpus,i,part,length,str(len(word)),'next'] = span+'-'+band

    def ranks(name):
        rows = read(folder/name/'zh.tsv')
        if rows.keys()!=labels.keys():
            raise ValueError('incomplete BSC replay '+name)
        return {k[:3]+(label,)+k[4:]:rows[k] for k,label in labels.items()}

    after = ranks('after')
    results = [dict(reference=name, **r) for name in ('before','last3','clip10')
               for r in paired(ranks(name),after,clusters=units) if r['task']=='next']
    with output.open('w',newline='') as out:
        writer = csv.DictWriter(out,delimiter='\t',fieldnames=list(results[0]),lineterminator='\n')
        writer.writeheader()
        writer.writerows(results)


def english(path):
    with path.open() as f:
        reader = csv.reader(f,delimiter='\t')
        if next(reader)[:5]!=['Question','Number_of_Unique_Responses','Response_Entropy',
                              'Highest_Response_Percent','Answer_1']:
            raise ValueError('unexpected response table')
        for i, r in enumerate(reader):
            n = int(r[1])
            if (n<1 or len(r)!=4+2*n or not re.fullmatch('[^_]+_+[.]',r[0])
                    or not 0<float(r[3])<=1 or float(r[3])!=float(r[4+n])):
                raise ValueError('bad response row')
            # First listed mode even if tied. Keep OOV targets. For a clean
            # input test omit non-word blanks and prefixes with hard stops.
            target = r[4].lower().replace('’',"'")
            text = r[0].split('_',1)[0].strip().lower().replace('’',"'")
            if not WORD.fullmatch(target) or not re.fullmatch("[a-z', ]+",text):
                continue
            words = WORD.findall(text)
            if words and max(map(len,words))<=24:
                yield str(i), ' '.join(words), target, float(r[3])>=.50, len(words)


def xlsx(path, columns, part=1):
    """Read selected columns from a pinned word table. Ignore formulas and other sheets."""
    with ZipFile(path) as book:
        strings = []
        if 'xl/sharedStrings.xml' in book.namelist():
            strings = [''.join(s.itertext()) for s in ET.fromstring(book.read('xl/sharedStrings.xml'))]
        with book.open(f'xl/worksheets/sheet{part}.xml') as sheet:
            for _,row in ET.iterparse(sheet,events=('end',)):
                if not row.tag.endswith('}row'):
                    continue
                cells = {}
                for c in row:
                    col = c.get('r','').rstrip('0123456789')
                    if col not in columns:
                        continue
                    val = c.findtext('{*}v')
                    if c.get('t')=='s':
                        val = strings[int(val)]
                    elif c.get('t')=='inlineStr':
                        val = ''.join(c.itertext())
                    if val is not None:
                        cells[col] = val.strip()
                row.clear()
                yield tuple(cells.get(k,'') for k in columns)


def rate(value):
    p = float(value)
    if not 0<=p<=1:
        raise ValueError('invalid cloze proportion')
    return p>=.5


def german(path):
    # The original report codes e.g. ü as ue. Keep the published alternative
    # spelling too. Use one row per sentence, preferring the first listed tie.
    modes = {}
    with path.open() as f:
        for row in csv.DictReader(f):
            key = row['sentence']
            p = float(row['cloze'])
            if key not in modes or modes[key][0]<p:
                variants = dict.fromkeys((row['sp_response'],row['umlaute_response']))
                modes[key] = p,'|'.join(word for word in variants if word and word!='NA')
    for text,(p,word) in modes.items():
        yield text,word,rate(p)


def korean(path):
    # Use the native listeners' rates for the actual final word, not
    # alternatives supplied by another group or deliberately anomalous items.
    for part in (1,2):
        data = xlsx(path,'ABF',part)
        for _,_,header in data:
            if header=='Cloze probability for native listeners (%)':
                break
        else:
            raise ValueError('unexpected KSR headers')
        for _,line,percent in data:
            if line:
                left,target = line.rsplit(None,1)
                yield left,target,rate(float(percent)/100)


def endings(cache,code):
    if code=='ko':
        return korean(source(cache,'cloze-ko.xlsx'))
    if code=='de':
        return german(source(cache,'cloze-de.csv'))
    # All three studies supply a per-sentence modal response table. In
    # Portuguese use experiment 2, first response only, without pooling lists.
    columns,part,heading = dict(es=('BFG',2,'Spanish sentences'),
                                fr=('BEH',1,'Sentence'),
                                pt=('ALM',2,'EP-Sentence'))[code]
    data = xlsx(source(cache,f'cloze-{code}.xlsx'),columns,part)
    if next(data)[0]!=heading:
        raise ValueError('unexpected cloze file')
    return ((left.rstrip('… .'),word,rate(p)) for left,word,p in data if left and word)


def modal_cases(cache,code,pattern):
    seen = set()
    for text,answer,high in endings(cache,code):
        text = unicodedata.normalize('NFC',text).lower().replace('’',"'")
        words = pattern.findall(text)
        # Retain word separators accepted by the public input stream.
        if (not words or max(map(len,words))>24 or
                re.search(r"[^\s,'-]",pattern.sub('',text))):
            continue
        choices = [x for x in answer.lower().split('|') if pattern.fullmatch(x)]
        prefix = ' '.join(words)
        if not choices or prefix in seen:
            continue
        seen.add(prefix)
        yield str(len(seen)), prefix, '|'.join(choices), high, len(words)


def russian(cache,pattern):
    data = xlsx(source(cache,'cloze-ru.xlsx'),'BCDEN')
    if next(data)!=('word.id','item.id','word.serial.no','item.text','average.accuracy'):
        raise ValueError('unexpected RSC words')
    for target,sid,pos,sentence,p in data:
        # Some unscored positions are absent from the table. Rebuild the
        # left context from the actual stimulus, never by joining scored rows.
        i = int(pos)-1
        if not i or p=='NA' or not pattern.fullmatch(target):
            continue
        tokens = sentence.lower().split()
        if tokens[i].strip('[]«»().,!?;:"‚–—-')!=target:
            continue
        words = pattern.findall(' '.join(tokens[:i]))
        if words:
            yield sid,' '.join(words),target,rate(p),len(words)


def japanese(cache,tokenize):
    data = xlsx(source(cache,'cloze-ja.xlsx'),'ACEI')
    if next(data)!=('wordJP','sn','wn','pred'):
        raise ValueError('unexpected JSC words')
    count = Counter()
    left = defaultdict(str)
    for unit,sid,position,p in data:
        count[sid] += 1
        if count[sid]!=int(position):
            raise ValueError('out of order Japanese unit')
        if left[sid]:
            # Count Japanese tokens in the visible prefix alone. The replay
            # then removes the separators and passes raw text to the editor.
            words = [surface for surface,_ in tokenize(left[sid])]
            if words and ''.join(words)==left[sid]:
                yield sid, ' '.join(words), unit, rate(p), len(words)
        left[sid] += unit


def languages(cache):
    import sys
    sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'languages'))
    from prepare import WORD as words, tokenizer
    yield 'zh','bsc',12,bsc(source(cache,'BSC.Word.Info.v2.xlsx'))
    yield 'en','peelle',8,english(source(cache,'eng-norms.tsv'))
    yield 'ja','jsc',8,japanese(cache,tokenizer('ja'))
    yield 'ru','rsc',8,russian(cache,words['ru'])
    for code,name in [('de','muse'),('es','mexico'),('fr','phraseem'),('pt','ep2'),('ko','ksr')]:
        yield code,name,8,modal_cases(cache,code,words[code])


def normalized(code,line):
    if code=='zh':
        return line.strip().replace(' ','')
    if code=='en':
        return line.strip()
    words = [t.partition(':')[0].lower() for t in line.split()]
    return ('' if code=='ja' else ' ').join(words)


def coverage(out, cases, report):
    """Language-model coverage, independent of the actual candidate pool."""
    rows = []
    for table in sorted(cases.glob('??.tsv')):
        code = table.stem
        pack = out/code/'pack'
        builtin = code in ('zh','en')
        vocab = (pack/('vocab.txt' if builtin else 'words.tsv')).read_text().splitlines()
        terms = [s.partition('\t')[0].lower() for s in vocab]
        model = set(terms if builtin else terms[:8190])
        lexicon = set(terms)
        counts = defaultdict(Counter)
        with table.open() as src:
            for name,_,label,_,_,target,_ in csv.reader(src,delimiter='\t'):
                choices = target.split('|')
                for key in [label]+([label+'-multi'] if code=='zh' and len(target)>1 else []):
                    count = counts[name,key]
                    count['n'] += 1
                    count['model'] += not model.isdisjoint(choices)
                    count['lexicon'] += not lexicon.isdisjoint(choices)
        for (name,label),count in sorted(counts.items()):
            rows.append((code,name,label,count['n'],count['model'],count['lexicon']))
    with report.open('w') as dest:
        print('code','corpus','slice','n','model','word_table',file=dest,sep='\t')
        for row in rows:
            print(*row,file=dest,sep='\t')


def prepare(cache, out, dest):
    dest.mkdir(exist_ok=True,parents=True)
    with (dest/'clusters.tsv').open('w') as groups:
        for code,name,threshold,examples in languages(cache):
            cases = list(examples)
            # Exclude any complete norm sentence identical to a normalized
            # training sentence. Do not discard just the uncommon answers.
            full = {}
            for sid,text,target,_,_ in cases:
                # In these word tables the last scored position includes the
                # entire preceding stimulus. Include both encoded spellings.
                prefix = text.replace(' ','') if code=='ja' else text
                full[sid] = [prefix+('' if code in ('zh','ja') else ' ')+answer
                             for answer in target.split('|')]
            lookup = {text for values in full.values() for text in values}
            seen = set()
            files = sorted((out/code).glob('*train.lines'))
            if not files:
                raise ValueError('missing training streams')
            for path in files:
                with path.open() as f:
                    for line in f:
                        sentence = normalized(code,line)
                        if sentence in lookup:
                            seen.add(sentence)
            counts = Counter()
            with (dest/(code+'.tsv')).open('w') as rows:
                for i,(sid,text,target,high,n) in enumerate(cases):
                    if any(text in seen for text in full[sid]):
                        continue
                    label = ('long-' if n>=threshold else 'short-')+('high' if high else 'lower')
                    counts[label] += 1
                    print(code,name,i,sid,file=groups,sep='\t')
                    print(name,i,label,n,text,target,'',file=rows,sep='\t')
            print(code,'sentences',len(full),'train matches',len(seen),'cases',dict(counts),flush=True)


if __name__=='__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ('cache','out','dest'):
        parser.add_argument(arg,type=Path)
    a = parser.parse_args()
    prepare(a.cache,a.out,a.dest)
