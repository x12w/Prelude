//! PLE1 is data only. The network topology, operator implementations and
//! tensor boundaries belong to the client. A live composition pins one
//! immutable snapshot; the next word can see an atomic resource replacement.
use super::{
    data::{invalid, read_blob},
    network::{floats, Quantized, Transformer},
    Choice,
};
use std::{
    collections::HashMap,
    fs, io,
    path::{Path, PathBuf},
    sync::{Arc, Mutex, OnceLock, Weak},
    time::SystemTime,
};

pub const LIMIT: usize = (12 << 20) + (448 << 10) + 66;
const LABELS: usize = 12286;
const SLOTS: &[u8] = include_bytes!("../../../android/models/en-slots.bin");
const TEMPLATE: [u8; 32] = [
    0xb3, 0x6c, 0x6a, 0x17, 0x13, 0xd5, 0xfa, 0x2f, 0xef, 0xf0, 0xe1, 0xf4, 0x20, 0x38, 0x73, 0xa2,
    0xc7, 0x48, 0x86, 0x50, 0x70, 0x60, 0x4c, 0x5e, 0x75, 0x21, 0xfa, 0x98, 0x4f, 0xb2, 0x83, 0xaf,
];

type Reader = fn(&Path) -> io::Result<English>;
type Stamp = Option<(u64, SystemTime)>;

#[derive(Default)]
struct Cache {
    stamp: Stamp,
    model: Weak<English>,
    // Keep only immutable resources between desktop focus changes. iOS
    // extensions should release this memory when the last session lets go.
    #[cfg(not(target_os = "ios"))]
    _resident: Option<Arc<English>>,
}

pub(super) struct EnglishSource {
    bundled: PathBuf,
    update: OnceLock<(PathBuf, Reader)>,
    cache: Mutex<Cache>,
}

impl EnglishSource {
    pub fn new(dir: &Path) -> Self {
        Self {
            bundled: dir.join("english.bin"),
            update: OnceLock::new(),
            cache: Mutex::default(),
        }
    }

    pub fn configure(&self, path: PathBuf, read: Reader) {
        let _ = self.update.set((path, read));
    }

    fn acquire(&self) -> Option<Arc<English>> {
        let mut cache = self.cache.lock().ok()?;
        let stamp = self.update.get().and_then(|(file, _)| {
            let m = fs::metadata(file).ok()?;
            Some((m.len(), m.modified().ok()?))
        });
        if cache.stamp == stamp {
            if let Some(snapshot) = cache.model.upgrade() {
                return Some(snapshot);
            }
        }
        let parsed = stamp
            .and_then(|_| self.update.get())
            .and_then(|(path, read)| read(path).ok())
            .or_else(|| English::parse(&read_blob(&self.bundled, LIMIT).ok()?, 1).ok())?;
        let snapshot = Arc::new(parsed);
        *cache = Cache {
            stamp,
            model: Arc::downgrade(&snapshot),
            #[cfg(not(target_os = "ios"))]
            _resident: Some(snapshot.clone()),
        };
        Some(snapshot)
    }
}

fn pop<'a>(src: &mut &'a [u8], n: usize) -> io::Result<&'a [u8]> {
    let (bytes, rest) = src
        .split_at_checked(n)
        .ok_or_else(|| invalid("truncated PLE1"))?;
    *src = rest;
    Ok(bytes)
}

fn u32be(src: &mut &[u8]) -> io::Result<u32> {
    Ok(u32::from_be_bytes(pop(src, 4)?.try_into().unwrap()))
}

fn section<'a>(src: &mut &'a [u8], cap: usize) -> io::Result<&'a [u8]> {
    let len = u32be(src)? as usize;
    if len == 0 || len > cap {
        return Err(invalid("bad PLE1 size"));
    }
    pop(src, len)
}

fn validate(mut data: &[u8], slots: &mut &[u8]) -> io::Result<()> {
    let header = pop(slots, 38)?;
    let count = u16::from_be_bytes([header[4], header[5]]);
    for _ in 0..count {
        let _ = u32be(slots)?;
        let size = u32be(slots)? as usize;
        let kind = pop(slots, 1)?[0];
        let bytes = pop(&mut data, size)?;
        if kind == 0 {
            continue;
        }
        for part in bytes.as_chunks::<4>().0 {
            let x = f32::from_le_bytes(*part);
            if !x.is_finite() || x.abs() > 128. || kind == 2 && !(x > 0. && x <= 1.) {
                return Err(invalid("bad English weight"));
            }
        }
    }
    if !data.is_empty() {
        return Err(invalid("trailing English weights"));
    }
    Ok(())
}

fn lines(data: &[u8], limit: usize) -> io::Result<impl Iterator<Item = &str>> {
    let text = std::str::from_utf8(data).map_err(|_| invalid("English text encoding"))?;
    if !text.ends_with('\n') || data.iter().filter(|&&b| b == b'\n').count() > limit {
        return Err(invalid("English row limit or terminator"));
    }
    Ok(text.split_terminator('\n'))
}

fn entry(row: &str) -> io::Result<(&str, u32)> {
    let (item, n) = row
        .rsplit_once('\t')
        .ok_or_else(|| invalid("English row"))?;
    if n.len() > 9 || n.starts_with('0') || !n.bytes().all(|b| b.is_ascii_digit()) {
        return Err(invalid("English count"));
    }
    Ok((item, n.parse().map_err(|_| invalid("empty count"))?))
}

struct Word {
    start: u32,
    length: u8,
    label: u16,
    followers: u32,
    logf: f32,
}

impl Word {
    fn name<'a>(&self, lex: &'a str) -> &'a str {
        &lex[self.start as usize..self.start as usize + self.length as usize]
    }
}

/// A validated offline English dictionary, transition table and both models.
pub struct English {
    version: u32,
    lex: String,
    words: Vec<Word>,
    labels: Vec<u32>,
    pairs: Vec<(u32, u32)>,
    network: Transformer<128>,
    keys: Transformer<128>,
    head: Quantized,
    bias: Vec<f32>,
}

impl English {
    pub fn version(&self) -> u32 {
        self.version
    }

    pub fn parse(mut src: &[u8], version: u32) -> io::Result<Self> {
        if version == 0
            || version > i32::MAX as u32
            || pop(&mut src, 4)? != b"PLE1"
            || u32be(&mut src)? != version
            || pop(&mut src, 2)? != b"en"
            || pop(&mut src, 32)? != TEMPLATE
        {
            return Err(invalid("incompatible PLE1 header"));
        }
        let text = section(&mut src, 3 << 20)?;
        let bigrams = section(&mut src, 4 << 20)?;
        let vocab = section(&mut src, 256 << 10)?;
        let mut lm = section(&mut src, 3 << 20)?;
        let mut km = section(&mut src, 2 << 20)?;
        let notice = section(&mut src, 192 << 10)?;
        if !src.is_empty()
            || notice.contains(&0)
            || std::str::from_utf8(notice).map_or(true, |s| s.trim().is_empty())
        {
            return Err(invalid("bad PLE1 notice or trailer"));
        }
        let mut slots = &SLOTS[4..];
        validate(lm, &mut slots)?;
        validate(km, &mut slots)?;
        if !slots.is_empty() {
            return Err(invalid("unexpected PET1 slots"));
        }
        let lex = std::str::from_utf8(text)
            .map_err(|_| invalid("English dictionary encoding"))?
            .to_owned();
        let mut words = Vec::with_capacity(text.len().div_ceil(12).min(90000));
        let mut last = 1_000_000_000;
        let mut total = 0u64;
        let mut offset = 0;
        for row in lines(text, 90000)? {
            let (s, n) = entry(row)?;
            let mut chunks = s.split('\'');
            if s.len() > 32
                || chunks.clone().count() > 2
                || !chunks.all(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_lowercase()))
                || n > last
            {
                return Err(invalid("bad English dictionary order or word"));
            }
            total += n as u64;
            last = n;
            words.push(Word {
                start: offset,
                length: s.len() as u8,
                label: 0,
                followers: 0,
                logf: (n as f32).ln(),
            });
            offset += row.len() as u32 + 1;
        }
        words.sort_unstable_by(|a, b| a.name(&lex).cmp(b.name(&lex)));
        // The transition table refers to words by spelling. A temporary
        // index avoids searching the sorted dictionary twice per transition.
        let ids: HashMap<_, _> = words
            .iter()
            .enumerate()
            .map(|(i, w)| (w.name(&lex), i))
            .collect();
        if ids.len() != words.len() {
            return Err(invalid("duplicate English word"));
        }
        let find = |name: &str| {
            ids.get(name)
                .copied()
                .ok_or_else(|| invalid("unknown English word"))
        };
        let mut labels = Vec::with_capacity(LABELS);
        for label in lines(vocab, LABELS)? {
            let id = find(label)?;
            if label.len() > 24 || words[id].label != 0 {
                return Err(invalid("bad English label"));
            }
            words[id].label = labels.len() as u16 + 2;
            labels.push(id as u32);
        }
        if labels.len() != LABELS {
            return Err(invalid("wrong English label count"));
        }
        // Keep the file's frequency order within each source word without
        // retaining a per-word hash map in the keyboard extension.
        let mut pairs = Vec::new();
        {
            let mut all = Vec::with_capacity((bigrams.len() / 12).min(250000));
            for (index, row) in lines(bigrams, 250000)?.enumerate() {
                let (pair, count) = entry(row)?;
                let (a, b) = pair
                    .split_once('\t')
                    .ok_or_else(|| invalid("English pair"))?;
                all.push((find(a)? as u32, index as u32, find(b)? as u32, count));
            }
            drop(ids);
            all.sort_unstable_by_key(|x| (x.0, x.1));
            let mut seen = vec![u32::MAX; words.len()];
            let mut it = all.into_iter().peekable();
            let norm = (total as f32).ln();
            for (id, w) in words.iter_mut().enumerate() {
                w.logf -= norm;
                w.followers = pairs.len() as u32;
                let mut prev = u32::MAX;
                while let Some((_, _, b, count)) = it.next_if(|p| p.0 == id as u32) {
                    if seen[b as usize] == id as u32 || count > prev {
                        return Err(invalid("bad English transition"));
                    }
                    prev = count;
                    seen[b as usize] = id as u32;
                    if pairs.len() < w.followers as usize + 24 {
                        pairs.push((b, count));
                    }
                }
            }
        }
        let network = Transformer::english(&mut lm, false)?;
        let keys = Transformer::english(&mut km, true)?;
        let head = Quantized::read(&mut km, 60, 128)?;
        let bias = floats(&mut km, 60)?;
        if !lm.is_empty() || !km.is_empty() {
            return Err(invalid("wrong PLE1 weights"));
        }
        Ok(Self {
            version,
            lex,
            words,
            labels,
            pairs,
            network,
            keys,
            head,
            bias,
        })
    }

    fn find(&self, value: &str) -> Option<usize> {
        self.words
            .binary_search_by(|w| w.name(&self.lex).cmp(value))
            .ok()
    }
    fn followers(&self, id: Option<usize>) -> &[(u32, u32)] {
        let Some(id) = id else {
            return &[];
        };
        let start = self.words[id].followers as usize;
        let end = self
            .words
            .get(id + 1)
            .map_or(self.pairs.len(), |w| w.followers as usize);
        &self.pairs[start..end]
    }

    fn key_distribution(&self, previous: &str, prefix: &str) -> [f32; 26] {
        let letters = |s: &str| {
            s.bytes()
                .filter(u8::is_ascii_alphabetic)
                .map(|b| 4 + (b.to_ascii_lowercase() - b'a') as usize)
                .collect::<Vec<_>>()
        };
        let now = letters(prefix);
        let old = letters(previous);
        let keep = now.len().min(23);
        let before = old.len().min(22usize.saturating_sub(keep));
        let mut ids = Vec::with_capacity(24);
        if before > 0 {
            ids.push(2);
            ids.extend_from_slice(&old[old.len() - before..]);
        }
        ids.push(2);
        ids.extend_from_slice(&now[now.len() - keep..]);
        let hidden = self.keys.final_state(&ids);
        let mut out = [0.; 26];
        for (i, v) in out.iter_mut().enumerate() {
            let mut row = [0.; 128];
            self.head.row(26 + i, &mut row);
            *v = self.bias[26 + i] + row.iter().zip(&hidden).map(|(a, b)| a * b).sum::<f32>();
        }
        softmax(&mut out);
        for v in &mut out {
            *v = 0.96 * *v + 0.04 / 26.;
        }
        out
    }
}

fn softmax(logits: &mut [f32]) {
    let peak = logits.iter().copied().fold(f32::NEG_INFINITY, f32::max);
    let mut sum = 0.;
    for x in logits.iter_mut() {
        *x = (*x - peak).exp();
        sum += *x;
    }
    if sum.is_finite() && sum > 0. {
        for x in logits {
            *x /= sum;
        }
    } else {
        logits.fill(0.);
    }
}

// Walk backwards through this clause only. Identifiers and URL/email
// fragments must not masquerade as ordinary word context.
fn history(context: &str) -> Vec<String> {
    let mut text = context;
    let mut result = Vec::new();
    while result.len() < 24 {
        text = text.trim_end_matches([' ', '\t', ',', '、', '，']);
        let mut start = text.len();
        while let Some(c) = text[..start].chars().next_back() {
            let next = start - c.len_utf8();
            if !c.is_ascii_alphabetic()
                && !(matches!(c, '\'' | '’')
                    && start < text.len()
                    && text[..next].ends_with(|x: char| x.is_ascii_alphabetic()))
            {
                break;
            }
            start = next;
        }
        if start == text.len()
            || start == 0 && context.chars().count() >= 64
            || blocked(&text[..start])
        {
            break;
        }
        let part = text[start..].to_ascii_lowercase().replace('’', "'");
        if part.len() > 24 {
            break;
        }
        result.push(part);
        text = &text[..start];
    }
    result.reverse();
    result
}

pub(super) fn blocked(before: &str) -> bool {
    let mut it = before.chars().rev();
    match it.next() {
        Some('@' | '/' | '_' | '#' | '\\') => true,
        Some('.') => it.next().is_some_and(char::is_alphanumeric),
        Some(c) => c.is_numeric(),
        None => false,
    }
}

fn case(name: &str, typed: &str) -> String {
    if typed.len() > 1 && typed.bytes().all(|b| !b.is_ascii_lowercase()) {
        return name.to_ascii_uppercase();
    }
    let mut result = name.to_owned();
    if typed.as_bytes().first().is_some_and(u8::is_ascii_uppercase)
        || name == "i"
        || name.starts_with("i'")
    {
        result[..1].make_ascii_uppercase();
    }
    if typed.len() > 1
        && typed[1..].bytes().any(|b| b.is_ascii_uppercase())
        && name.starts_with(&typed.to_ascii_lowercase())
    {
        result.replace_range(..typed.len(), typed);
    }
    result
}

#[derive(Default)]
pub(super) struct State {
    model: Option<Arc<English>>,
    context: Vec<usize>,
    scores: Vec<f32>,
    previous: String,
}

impl State {
    pub fn reset(&mut self) {
        self.context.clear();
        self.scores.clear();
        self.previous.clear();
    }

    pub fn contains(&self, word: &str) -> bool {
        self.model
            .as_ref()
            .is_some_and(|m| m.find(&word.to_ascii_lowercase()).is_some())
    }

    pub fn key_prior(&self, typed: &str) -> Option<[f32; 26]> {
        if self.context.is_empty() {
            return None;
        }
        Some(self.model.as_ref()?.key_distribution(&self.previous, typed))
    }

    pub fn suggest(
        &mut self,
        source: &EnglishSource,
        context: &str,
        typed: &str,
        private: bool,
        append: bool,
    ) -> Vec<Choice> {
        if typed.len() > 32
            || !typed.bytes().all(|b| b.is_ascii_alphabetic() || b == b'\'')
            || !private && blocked(context)
        {
            self.reset();
            return Vec::new();
        }
        if self.context.is_empty() || self.model.is_none() {
            self.model = source.acquire();
        }
        let Some(model) = self.model.as_deref() else {
            return Vec::new();
        };
        let tokens = if private {
            Vec::new()
        } else {
            history(context)
        };
        let mut input = vec![0];
        input.extend(tokens.iter().map(|token| {
            model
                .find(token)
                .map_or(1, |id| model.words[id].label.max(1) as usize)
        }));
        if input != self.context {
            self.scores.clear();
            if input.len() > 1 {
                self.scores = model.network.word_logits(&input);
                softmax(&mut self.scores);
            }
            self.context = input;
        }
        self.previous = tokens.last().cloned().unwrap_or_default();
        let links = model.followers(model.find(&self.previous));
        let mass = links.iter().map(|p| p.1 as f32).sum::<f32>();
        let count = |id: usize| {
            links
                .iter()
                .find(|p| p.0 as usize == id)
                .map_or(0., |p| p.1 as f32)
        };
        let score = |id: usize| {
            let index = model.words[id].label as usize;
            if index < 2 || self.scores.is_empty() {
                0.
            } else {
                self.scores[index - 2]
            }
        };
        let boost = |id: usize| (20. * count(id) / mass.max(1.)).ln_1p();
        let mut ranked = Vec::<(usize, f32)>::new();
        if typed.is_empty() {
            if self.previous.is_empty() {
                return vec![];
            }
            let mut top: Vec<usize> = (0..self.scores.len()).collect();
            if top.len() > 32 {
                top.select_nth_unstable_by(32, |&a, &b| {
                    self.scores[b].total_cmp(&self.scores[a]).then(a.cmp(&b))
                });
                top.truncate(32);
            }
            let mut ids: Vec<usize> = top.into_iter().map(|i| model.labels[i] as usize).collect();
            for &(id, _) in links {
                if !ids.contains(&(id as usize)) {
                    ids.push(id as usize);
                }
            }
            for id in ids {
                let mut s = score(id) + 0.01 * (boost(id) + 0.3 * model.words[id].logf).exp();
                if links.len() <= 8 && tokens.len() == 1 {
                    s += 0.09 * count(id) / (mass + 16.);
                }
                ranked.push((id, s));
            }
        } else {
            let prefix = typed.to_ascii_lowercase();
            let start = model
                .words
                .partition_point(|w| w.name(&model.lex) < prefix.as_str());
            for (id, w) in model.words.iter().enumerate().skip(start) {
                let name = w.name(&model.lex);
                if !name.starts_with(&prefix) {
                    break;
                }
                let extra = name.len() - prefix.len();
                if append && extra == 0 {
                    continue;
                }
                let s = w.logf
                    + boost(id)
                    + (score(id) / w.logf.exp().max(1e-7)).ln_1p() * 0.82
                    + if extra == 0 { 2. } else { -0.25 * extra as f32 };
                ranked.push((id, s));
            }
            if !private
                && !append
                && prefix.len() >= 3
                && !typed[1..].bytes().any(|b| b.is_ascii_uppercase())
            {
                // Offer a repair only on explicit selection. Space and
                // punctuation preserve the literal input, including names.
                let mut repair = |s: &str, penalty: f32| {
                    if !s.starts_with(&prefix) {
                        if let Some(id) = model.find(s) {
                            ranked.push((id, model.words[id].logf + boost(id) - penalty));
                        }
                    }
                };
                let mut s = prefix.clone();
                for i in 0..prefix.len() {
                    let c = s.remove(i);
                    if i > 0 && s.as_bytes()[i - 1] == c as u8 {
                        repair(&s, 1.3);
                    }
                    for other in neighbours(c) {
                        s.insert(i, other);
                        repair(&s, 3.4);
                        s.remove(i);
                    }
                    s.insert(i, c);
                    if i > 0 {
                        s.insert(i, '\'');
                        repair(&s, 0.9);
                        s.remove(i);
                        if s.as_bytes()[i - 1] != c as u8 {
                            s.remove(i);
                            s.insert(i - 1, c);
                            repair(&s, 1.7);
                            s.remove(i - 1);
                            s.insert(i, c);
                        }
                    }
                }
            }
        }
        ranked.sort_unstable_by(|(a, x), (b, y)| y.total_cmp(x).then(a.cmp(b)));
        let mut out = Vec::<Choice>::new();
        for (id, _) in ranked {
            let mut text = case(model.words[id].name(&model.lex), typed);
            if append && !text.starts_with(typed) {
                // A suffix-only client cannot capitalize an existing "i".
                text.replace_range(..typed.len(), typed);
            }
            if !out.iter().any(|c| c.text == text) {
                out.push(Choice {
                    text,
                    consumed: typed.len(),
                    hint: String::new(),
                });
                if out.len() == 18 {
                    break;
                }
            }
        }
        out
    }
}

fn neighbours(c: char) -> impl Iterator<Item = char> {
    use crate::keys::LETTERS as KEYS;
    // English repair uses its own ordered adjacency graph (e.g. a -> z),
    // distinct from the distance threshold used by pinyin.
    const NEAR: [&str; 26] = [
        "wa", "qase", "wsdr", "edft", "rfgy", "tghu", "yhji", "ujko", "iklp", "ol", "qwsz",
        "awedxz", "serfcx", "drtgvc", "ftyhbv", "gyujnb", "huikmn", "jiolm", "kop", "asx", "zsdc",
        "xdfv", "cfgb", "vghn", "bhjm", "njk",
    ];
    KEYS.find(c).map_or("", |i| NEAR[i]).chars()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clause_boundaries_and_case() {
        assert_eq!(history("I won’t, stop "), ["i", "won't", "stop"]);
        for text in [
            "mail@example.org ",
            "foo_bar ",
            "7word ",
            "prefix#word ",
            "go!",
            "你\n",
        ] {
            assert!(history(text).is_empty(), "{text}");
        }
        assert_eq!(history("not.me we are "), ["we", "are"]);
        assert_eq!(case("hello", "He"), "Hello");
        assert_eq!(case("hello", "HE"), "HELLO");
        assert_eq!(case("hello", "hE"), "hEllo");
        assert_eq!(case("i'm", "i"), "I'm");
    }

    #[test]
    fn invalid_header() {
        for data in [b"".as_slice(), b"PLE1", b"PLE1\0\0\0\x01en"] {
            assert!(English::parse(data, 1).is_err());
        }
    }

    #[test]
    fn prepared_english() {
        let Some(dir) = std::env::var_os("PRELUDE_TEST_ASSETS") else {
            return;
        };
        let dir = Path::new(&dir);
        let bytes = fs::read(dir.join("english.bin")).unwrap();
        assert!(English::parse(&bytes, 2).is_err());
        assert!(English::parse(&bytes[..bytes.len() - 1], 1).is_err());
        let source = EnglishSource::new(dir);
        #[cfg(not(target_os = "ios"))]
        {
            let first = Arc::downgrade(&source.acquire().unwrap());
            assert!(first.ptr_eq(&Arc::downgrade(&source.acquire().unwrap())));
        }
        let model = English::parse(&bytes, 1).unwrap();
        // Fixed reference points from the original Android ONNX graphs,
        // including the BOS token, rotary position and English key head.
        for (text, word, p) in [
            ("thank", "you", 0.992133),
            ("how are", "you", 0.599160),
            ("i was going to", "go", 0.069335),
        ] {
            let mut ids = vec![0];
            for token in text.split(' ') {
                ids.push(model.words[model.find(token).unwrap()].label as usize);
            }
            let mut logits = model.network.word_logits(&ids);
            softmax(&mut logits);
            let actual = logits[model.words[model.find(word).unwrap()].label as usize - 2];
            assert!((actual - p).abs() < 0.0003, "{text} -> {word}: {actual}");
        }
        for (prev, typed, c, p) in [
            ("", "thank", b's', 0.950187),
            ("good", "mor", b'n', 0.485532),
            ("how", "are", b'n', 0.539388),
        ] {
            let actual = model.key_distribution(prev, typed)[(c - b'a') as usize];
            assert!(
                (actual - p).abs() < 0.0003,
                "{prev} {typed} -> {c}: {actual}"
            );
        }
        let mut state = State::default();
        for (ctx, prefix, target) in [
            ("thank ", "", "you"),
            ("good ", "mor", "morning"),
            ("", "HELLO", "HELLO"),
            ("", "Hell", "Hello"),
            ("", "teh", "the"),
        ] {
            let choices = state.suggest(&source, ctx, prefix, false, false);
            assert!(
                choices.iter().take(6).any(|v| v.text == target),
                "{prefix} {choices:?}"
            );
        }
    }
}
