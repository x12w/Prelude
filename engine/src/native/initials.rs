//! One character per key. PIN1 sees letter initials and up to eight visible
//! characters, P9N1 sees only digits and is used for an empty context.
use super::{
    data::{invalid, read_blob, Resources, Trie},
    model::Model,
    network::{Adapter, Projection, Quantized, Transformer, DIM},
    spelling::{Spelling, VOCAB},
    words::{Prefixes, Words},
    Choice,
};
use std::{
    io,
    path::{Path, PathBuf},
    sync::OnceLock,
};

const MAX: usize = 24;
const HIDDEN: usize = 128;
const SHORT: usize = 24;
const BEAM: usize = 8;

pub(super) struct Initials {
    pub(super) labels: Vec<char>,
    pub(super) compact: bool,
    recent: Quantized,
    older: Quantized,
    choices: Quantized,
    condition: Projection,
    net: Transformer,
}

struct Features {
    short: Vec<Vec<(usize, f32)>>,
    characters: Vec<Vec<f32>>,
    condition: Vec<f32>,
}

// The digit encoder sees the keys, not the selected Chinese characters.
// Reuse its activations only for an exact remaining suffix of this edit.
pub(super) struct DigitFrame {
    keys: String,
    features: Features,
}

pub(super) struct DigitResult {
    pub keep: usize,
    pub sentences: Vec<String>,
    pub frame: Option<DigitFrame>,
}

#[derive(Clone, Copy, Default)]
struct PathScore {
    ids: [usize; MAX],
    score: f32,
}

pub(super) fn accepts(keys: &str) -> bool {
    (7..=MAX).contains(&keys.len())
        && keys.bytes().all(|b| b.is_ascii_lowercase())
        && !keys.contains(['i', 'u', 'v'])
        && keys.matches(['a', 'e', 'o']).count() * 5 <= keys.len()
}

// A separate gate keeps the long-code path and its beam size unchanged.
pub(super) fn short(keys: &str) -> bool {
    (3..=6).contains(&keys.len())
        && keys.bytes().all(|b| b.is_ascii_lowercase())
        && !keys.contains(['a', 'e', 'i', 'o', 'u', 'v'])
        && (keys.len() == 3 || keys.as_bytes()[keys.len() - 2] != keys.as_bytes()[keys.len() - 1])
        && keys.bytes().any(|b| b != keys.as_bytes()[0])
}

// The character score was already computed for the shortlist. Keep it
// with its path during word reranking, including when the order changes.
struct Ranked {
    text: String,
    score: f32,
    prior: f32,
    original: usize,
}

#[derive(PartialEq, Eq)]
enum WordPass {
    Letters,
    Digits,
    DigitAlternatives,
}

/// Prefer sentences made of plausible words. `overlap` is the share of
/// the character model that is accounted for by the word model.
fn rank_words(
    (words, rows): (&Words, &mut Prefixes),
    context: &str,
    pool: &mut [Ranked],
    pass: WordPass,
) -> usize {
    const DIGIT_PATHS: usize = 12;
    let (count, overlap) = match pass {
        WordPass::Letters => (8, 0.4),
        WordPass::Digits => (DIGIT_PATHS, 0.),
        WordPass::DigitAlternatives => (16, 0.),
    };
    let texts: Vec<_> = pool.iter().take(count).map(|p| p.text.as_str()).collect();
    let (scores, primary) = if pass == WordPass::DigitAlternatives {
        let (scores, ordinary) = words.digit_initials(&texts, rows);
        (scores, ordinary.min(DIGIT_PATHS))
    } else {
        (words.paths(context, &texts, 16, rows), count)
    };
    let k = scores.len();
    if k == 0 {
        return texts.len();
    }
    for (i, (item, s)) in pool.iter_mut().zip(scores).enumerate() {
        item.score += 1.5 * s;
        item.score -= overlap * item.prior;
        // The word model cannot see the typed digits. Require a
        // one-nat word advantage for paths outside the usual shortlist.
        if i >= primary {
            item.score -= 1.5;
        }
    }
    // Do not compare the unscored tail against the newly ordered prefix.
    pool[..k].sort_by(|a, b| b.score.total_cmp(&a.score));
    k
}

impl Initials {
    pub(super) fn load(path: &Path, spelling: &Spelling) -> io::Result<Self> {
        Self::read(path, Some(spelling), false)
    }

    pub(super) fn compact(path: &Path) -> io::Result<Self> {
        Self::read(path, None, false)
    }

    fn read(path: &Path, spelling: Option<&Spelling>, nine: bool) -> io::Result<Self> {
        let compact = spelling.is_none_or(|s| s.compact);
        let magic = if nine { b"P9N1" } else { b"PIN1" };
        let bytes = read_blob(path, 5_000_000)?;
        let Some(raw) = bytes.strip_prefix(magic) else {
            return Err(invalid("bad initials index"));
        };
        let (table, mut r) = raw
            .split_at_checked((VOCAB - 1) * 2)
            .ok_or_else(|| invalid("truncated initials index"))?;
        let mut labels = vec!['\0'];
        for word in table.as_chunks::<2>().0 {
            let ch = char::from_u32(u16::from_le_bytes(*word).into())
                .ok_or_else(|| invalid("invalid initial label"))?;
            if !('一'..='鿿').contains(&ch) || spelling.is_some_and(|s| s.id(ch) != labels.len())
            {
                return Err(invalid("mismatched spelling and initials alphabets"));
            }
            labels.push(ch);
        }
        Ok(Self {
            labels,
            compact,
            recent: Quantized::read(&mut r, VOCAB, HIDDEN)?,
            older: Quantized::read(&mut r, VOCAB, HIDDEN)?,
            choices: Quantized::read(&mut r, VOCAB, HIDDEN)?,
            condition: Projection::read(&mut r, HIDDEN, DIM, true, compact)?,
            net: Transformer::read_tiled(r, VOCAB + 26, VOCAB, 6, compact)?,
        })
    }

    pub(super) fn predict(
        &self,
        data: &Resources,
        context: &str,
        keys: &str,
        existing: &[Choice],
        prefixes: &[(String, f32)],
        rows: &mut Prefixes,
    ) -> Vec<String> {
        let Some(spelling) = data.spelling.as_ref() else {
            return Vec::new();
        };
        let lm = &data.model;
        if !accepts(keys) && !short(keys) {
            return vec![];
        }
        let mut ids = context
            .trim_end()
            .chars()
            .rev()
            .take(8)
            .map(|ch| spelling.id(ch))
            .take_while(|&id| id != 0)
            .collect::<Vec<_>>();
        ids.reverse();
        ids.extend(keys.bytes().map(|b| VOCAB + (b - b'a') as usize));
        let n = keys.len();
        let allowed = keys
            .bytes()
            .map(|b| spelling.initials[(b - b'a') as usize].as_slice())
            .collect::<Vec<_>>();
        let mut seeds = Vec::new();
        for item in existing.iter().take(8) {
            if item.consumed != n || !item.hint.is_empty() || item.text.chars().count() != n {
                continue;
            }
            let mut path = PathScore::default();
            for (i, ch) in item.text.chars().enumerate() {
                path.ids[i] = spelling.id(ch);
            }
            if keys.bytes().zip(&path.ids).all(|(key, id)| {
                spelling.initials[(key - b'a') as usize]
                    .binary_search(id)
                    .is_ok()
            }) {
                seeds.push(path);
            }
            if seeds.len() == 4 {
                break;
            }
        }
        let predictions = self.search(&ids, &allowed, seeds, BEAM, None);
        // A short prefix in isolation has little history to disambiguate
        // it. With preceding text, use the full desktop sentence model.
        let weight = if n <= 6 && prefixes.is_empty() {
            0.32
        } else {
            0.65
        };
        let mut pool = self.score(predictions, n, lm, context, weight);
        // A generated clause can start with a likely next word even if
        // the lexical beam used a different segmentation. Reuse the word
        // predictions cached for this composition. Overlapping prefixes
        // describe the same evidence, so count only the strongest one.
        if n >= 4 && !prefixes.is_empty() {
            for item in &mut pool {
                let support = prefixes
                    .iter()
                    .filter(|(word, _)| item.text.starts_with(word))
                    .map(|(word, p)| (1. + 1000. * p).ln() * word.chars().count() as f32)
                    .fold(0f32, f32::max);
                item.score += 1.2 * support;
            }
        }
        pool.sort_by(|a, b| b.score.total_cmp(&a.score));
        if let Some(words) = &data.words {
            let k = rank_words((words, rows), context, &mut pool, WordPass::Letters);
            pool.truncate(k);
        }
        pool.truncate(if n <= 6 { 5 } else { 3 });
        pool.into_iter().map(|p| p.text).collect()
    }

    pub(super) fn convert(
        &self,
        lm: &Model,
        context: &str,
        ids: &[usize],
        allowed: &[&[usize]],
        extra: Option<&Adapter>,
        weight: f32,
    ) -> Vec<(f32, String)> {
        let paths = self.search(ids, allowed, Vec::new(), BEAM, extra);
        let mut scores = self.score(paths, allowed.len(), lm, context, weight);
        scores.retain(|p| p.score.is_finite() && crate::review::eligible(&p.text));
        scores.sort_by(|a, b| b.score.total_cmp(&a.score));
        scores.into_iter().map(|p| (p.score, p.text)).collect()
    }

    fn search(
        &self,
        ids: &[usize],
        allowed: &[&[usize]],
        seeds: Vec<PathScore>,
        width: usize,
        extra: Option<&Adapter>,
    ) -> Vec<PathScore> {
        let Some(encoded) = self.prepare(ids, allowed, extra, false) else {
            return Vec::new();
        };
        self.extend(&encoded, 0, seeds, width, [0; 2], None)
    }

    // Evaluate each legal character once. Only an active abbreviation
    // needs the lower-scoring rows for subsequent character selections.
    fn prepare(
        &self,
        ids: &[usize],
        allowed: &[&[usize]],
        extra: Option<&Adapter>,
        retain: bool,
    ) -> Option<Features> {
        let n = allowed.len();
        let mut input = Vec::with_capacity(ids.len() * DIM);
        for &id in ids {
            let mut emb = [0.; DIM];
            if id < VOCAB + 26 {
                self.net.embedding(id, &mut emb);
            } else {
                extra?.embedding.row(id - VOCAB - 26, &mut emb);
            }
            input.extend(emb.map(|x| x * (DIM as f32).sqrt()));
        }
        let states = self.net.aligned(input, ids.len() - n, extra);
        let mut condition = vec![0.; HIDDEN * n];
        self.condition.run(&states, &mut condition);
        let mut short = Vec::with_capacity(n);
        let mut characters = Vec::new();
        for (state, &legal) in states.as_chunks::<DIM>().0.iter().zip(allowed) {
            if legal.is_empty() {
                return None;
            }
            let logit = self.net.logits(state, 0);
            let mut options = legal.iter().map(|&id| (id, logit(id))).collect::<Vec<_>>();
            if retain {
                characters.push(options.iter().map(|&(_, value)| value).collect());
            }
            let order =
                |a: &(usize, f32), b: &(usize, f32)| b.1.total_cmp(&a.1).then(a.0.cmp(&b.0));
            if options.len() > SHORT {
                options.select_nth_unstable_by(SHORT, order);
                options.truncate(SHORT);
                options.shrink_to_fit();
            }
            options.sort_unstable_by(order);
            short.push(options);
        }
        Some(Features {
            short,
            characters,
            condition,
        })
    }

    fn extend(
        &self,
        encoded: &Features,
        start: usize,
        mut seeds: Vec<PathScore>,
        width: usize,
        before: [usize; 2],
        mut opening: Option<&mut Vec<char>>,
    ) -> Vec<PathScore> {
        let condition = &encoded.condition[HIDDEN * start..];
        let mut seed_scores = [0.; 4];
        let mut beam = vec![PathScore::default()];
        let mut next = Vec::with_capacity(width);
        let mut best: Vec<(usize, usize, f32)> = Vec::with_capacity(width + 1);
        let mut histories = Vec::with_capacity(width + seeds.len());
        // Transpose the shortlist once per key. Score all characters
        // together for every beam, preserving the feature addition order.
        let mut embeddings = vec![[0.; SHORT]; HIDDEN];
        for (i, options) in encoded.short[start..].iter().enumerate() {
            let mut candidate = [0.; HIDDEN];
            for (j, &(id, _)) in options.iter().enumerate() {
                self.choices.row(id, &mut candidate);
                for (out, &v) in embeddings.iter_mut().zip(&candidate) {
                    out[j] = v;
                }
            }
            best.clear();
            histories.clear();
            for (idx, path) in beam.iter().chain(&seeds).enumerate() {
                // The head only sees the two preceding characters. A
                // shared suffix has the same conditional logits, even
                // across different paths or externally supplied seeds.
                let history = match i {
                    0 => (before[0], before[1]),
                    1 => (before[1], path.ids[0]),
                    _ => (path.ids[i - 2], path.ids[i - 1]),
                };
                let entry = histories.iter().position(|(key, _, _, _)| *key == history);
                let at = if let Some(at) = entry {
                    at
                } else {
                    let mut features = [0.; HIDDEN];
                    let mut older = [0.; HIDDEN];
                    if history.1 != 0 {
                        self.recent.row(history.1, &mut features);
                    }
                    if history.0 != 0 {
                        self.older.row(history.0, &mut older);
                    }
                    for j in 0..HIDDEN {
                        features[j] = (condition[i * HIDDEN + j] + features[j] + older[j]).max(0.);
                    }
                    let mut values = [0.; SHORT];
                    for (row, &v) in embeddings.iter().zip(&features) {
                        for (out, &weight) in values.iter_mut().zip(row) {
                            *out += weight * v;
                        }
                    }
                    let mut peak = f32::NEG_INFINITY;
                    for (j, &(_, unary)) in options.iter().enumerate() {
                        values[j] += unary;
                        peak = peak.max(values[j]);
                    }
                    let sum = values[..options.len()]
                        .iter()
                        .map(|v| (v - peak).exp())
                        .sum::<f32>();
                    histories.push((history, peak, sum.ln(), values));
                    histories.len() - 1
                };
                let (_, peak, log_sum, values) = &histories[at];
                let base = path.score - peak - log_sum;
                if !base.is_finite() {
                    return Vec::new();
                }
                if idx >= beam.len() {
                    let slot = &mut seed_scores[idx - beam.len()];
                    *slot = options
                        .iter()
                        .position(|&(id, _)| id == path.ids[i])
                        .map_or(path.score - 10., |j| base + values[j]);
                    continue;
                }
                for (j, &(id, _)) in options.iter().enumerate() {
                    let score = base + values[j];
                    if best.len() == width && best[width - 1].2 >= score {
                        continue;
                    }
                    let pos = best.partition_point(|x| x.2 >= score);
                    best.insert(pos, (idx, id, score));
                    best.truncate(width);
                }
            }
            if let Some(out) = opening.take() {
                out.extend(best.iter().take(3).map(|&(_, id, _)| self.labels[id]));
            }
            // Copy full paths only once the survivors are known.
            next.clear();
            for &(idx, id, score) in &best {
                let mut child = beam[idx];
                child.score = score;
                child.ids[i] = id;
                next.push(child);
            }
            for (path, &score) in seeds.iter_mut().zip(&seed_scores) {
                path.score = score;
            }
            std::mem::swap(&mut beam, &mut next);
        }
        beam.extend(seeds);
        beam
    }

    fn score(
        &self,
        predictions: Vec<PathScore>,
        n: usize,
        lm: &Model,
        context: &str,
        weight: f32,
    ) -> Vec<Ranked> {
        let hist = lm.history(context);
        let mut pool: Vec<Ranked> = Vec::with_capacity(predictions.len());
        for path in predictions {
            let word = path.ids[..n]
                .iter()
                .map(|&id| self.labels[id])
                .collect::<String>();
            if pool.iter().any(|p| p.text == word) {
                continue;
            }
            let prior = lm.score(hist, &word).1;
            // All candidates here consume exactly one key per character.
            // Let the desktop five-gram help resolve homophone ties without
            // the length penalty needed on the mixed-spelling lattice.
            pool.push(Ranked {
                score: path.score + weight * prior,
                prior,
                text: word,
                original: pool.len(),
            });
        }
        pool
    }
}

// iOS uses a separate, digit-only model. Never load this asset on the
// ordinary spelling path or retain a user's input between queries.
pub(super) struct NineSource {
    path: PathBuf,
    model: OnceLock<Option<Nine>>,
    clauses: OnceLock<Option<super::phrases::Phrases>>,
}

// Several ranking passes consult the same short-code alternatives.
// Unpack at most once, including misses. Nothing outlives this query.
pub(super) struct DigitReplies<'a> {
    keys: &'a str,
    cache: std::cell::OnceCell<Option<Vec<String>>>,
    terms: std::cell::OnceCell<Vec<super::exact::Hit>>,
}

impl<'a> DigitReplies<'a> {
    pub(super) fn new(keys: &'a str) -> Self {
        Self {
            keys,
            cache: std::cell::OnceCell::new(),
            terms: std::cell::OnceCell::new(),
        }
    }

    // The short-code and late-clause passes both protect exact terms.
    fn field_terms(&self, table: &super::exact::ExactWords) -> &[super::exact::Hit] {
        self.terms.get_or_init(|| {
            let mut terms = table.initials(self.keys, true, 1);
            terms.sort_by_key(|h| std::cmp::Reverse(h.term_score()));
            terms
        })
    }

    fn short(&self, model: &Nine) -> Option<&[String]> {
        self.cache
            .get_or_init(|| {
                model
                    .short
                    .as_ref()?
                    .replies(self.keys, &model.encoder.labels)
            })
            .as_deref()
    }
}

struct Nine {
    encoder: Initials,
    ids: Vec<u16>,
    allowed: [Vec<usize>; 8],
    orders: Vec<u8>,
    short: Option<ShortCodes>,
}

// Cold starts only. The sorted tables contain decoder beams and short
// alternatives respectively, never a previous query or its surrounding text.
struct ShortCodes {
    data: Vec<u8>,
    split: usize,
}

impl ShortCodes {
    const BEAM: usize = 264;
    const REPLIES: usize = 40;

    // Two vocabulary IDs share three bytes. Four to eight complete
    // readings fit in a fixed-size row depending on the code length.
    fn reply_id(row: &[u8], i: usize) -> usize {
        let at = i * 3 / 2;
        let pair = u16::from_be_bytes([row[at], row[at + 1]]) as usize;
        if i & 1 == 0 {
            pair >> 4
        } else {
            pair & 4095
        }
    }

    fn load(path: &Path, labels: &[char], allowed: &[Vec<usize>; 8]) -> io::Result<Self> {
        Self::parse(read_blob(path, 2 << 20)?, labels, allowed)
    }

    fn parse(data: Vec<u8>, labels: &[char], allowed: &[Vec<usize>; 8]) -> io::Result<Self> {
        let number = |i| u32::from_be_bytes(data[i..i + 4].try_into().unwrap());
        let tag = labels
            .iter()
            .fold(1u32, |h, c| h.wrapping_mul(31).wrapping_add(*c as u32));
        if data.len() < 20
            || !data.starts_with(b"P9S3")
            || number(4) as usize != data.len()
            || number(12) != tag
            || number(8) != super::dialogue::crc32(&data[12..])
        {
            return Err(invalid("bad short digit model"));
        }
        let split = 20 + Self::BEAM * (number(16) >> 16) as usize;
        if split + Self::REPLIES * (number(16) & 65535) as usize != data.len() {
            return Err(invalid("bad short digit directory"));
        }
        let mut mask = [0u8; VOCAB];
        for (i, group) in allowed.iter().enumerate() {
            for &id in group {
                mask[id] |= 1 << i;
            }
        }
        for (bytes, stride) in [
            (&data[20..split], Self::BEAM),
            (&data[split..], Self::REPLIES),
        ] {
            let mut previous = 0;
            for row in bytes.chunks_exact(stride) {
                let key = u32::from_be_bytes(row[..4].try_into().unwrap());
                if key <= previous || !matches!(key.ilog2(), 9 | 12 | 15 | 18) {
                    return Err(invalid("bad short digit order"));
                }
                previous = key;
                let n = (key.ilog2() / 3) as usize;
                if stride == Self::REPLIES {
                    for i in 0..24 {
                        let id = Self::reply_id(&row[4..], i);
                        let digit = (key >> (3 * (n - 1 - i % n))) & 7;
                        let padding = i >= 24 / n * n;
                        if padding && id != 0
                            || !padding && (id == 0 || mask[id] & (1 << digit) == 0)
                        {
                            return Err(invalid("bad short reply label"));
                        }
                    }
                    continue;
                }
                if n > 4 && row[4..8] != [0; 4] {
                    return Err(invalid("bad short digit prior"));
                }
                for item in row[8..].as_chunks::<16>().0 {
                    for (j, pair) in item[..12].as_chunks::<2>().0.iter().enumerate() {
                        let id = u16::from_be_bytes(*pair) as usize;
                        if j < n {
                            let d = (key >> (3 * (n - j - 1))) & 7;
                            if id == 0 || id >= VOCAB || mask[id] & (1 << d) == 0 {
                                return Err(invalid("bad short digit label"));
                            }
                        } else if id != 0 {
                            return Err(invalid("bad short digit padding"));
                        }
                    }
                    let score = f32::from_be_bytes(item[12..].try_into().unwrap());
                    if !(-128.0..=0.0).contains(&score) {
                        return Err(invalid("bad short digit score"));
                    }
                }
            }
        }
        Ok(Self { data, split })
    }

    fn row<'a, const SIZE: usize>(bytes: &'a [u8], keys: &str) -> Option<&'a [u8]> {
        if !(3..=6).contains(&keys.len()) || !keys.bytes().all(|d| (b'2'..=b'9').contains(&d)) {
            return None;
        }
        let key = keys
            .bytes()
            .fold(1u32, |s, d| 8 * s + u32::from(d - b'2'))
            .to_be_bytes();
        let rows = bytes.as_chunks::<SIZE>().0;
        let i = rows.binary_search_by(|r| r[..4].cmp(&key)).ok()?;
        Some(&rows[i][4..])
    }

    fn replies(&self, keys: &str, labels: &[char]) -> Option<Vec<String>> {
        let row = Self::row::<{ Self::REPLIES }>(&self.data[self.split..], keys)?;
        let n = keys.len();
        Some(
            (0..24 / n)
                .map(|i| {
                    (0..n)
                        .map(|j| labels[Self::reply_id(row, i * n + j)])
                        .collect()
                })
                .collect(),
        )
    }

    fn lookup(&self, keys: &str) -> Option<(Vec<PathScore>, Option<u32>)> {
        let row = Self::row::<{ Self::BEAM }>(&self.data[20..self.split], keys)?;
        let mut beam = Vec::with_capacity(16);
        for item in row[4..].as_chunks::<16>().0 {
            let mut path = PathScore::default();
            for (i, pair) in item[..12].as_chunks::<2>().0.iter().enumerate() {
                path.ids[i] = u16::from_be_bytes(*pair) as usize;
            }
            path.score = f32::from_be_bytes(item[12..].try_into().unwrap());
            beam.push(path);
        }
        let order = (keys.len() <= 4).then(|| u32::from_be_bytes(row[..4].try_into().unwrap()));
        Some((beam, order))
    }
}

struct Usage<'a> {
    entries: &'a [[u8; 8]],
    vocabulary: Option<u32>,
    openings: &'a [[u8; 12]],
}

impl Nine {
    // P9R2 stores four ranked indices per short code followed by one
    // signed log-odds vector per history (0..5 preceding digits).
    const ORDER_END: usize = 4 + 4 * (512 + 4096 + 32768 + 262144);
    const SUFFIX: usize = 1 << 15;
    const FIRST: usize = (Self::SUFFIX - 1) / 7;
    const HISTORIES: usize = Self::FIRST + Self::SUFFIX;
    const SIZE: usize = Self::ORDER_END + Self::HISTORIES * 9;
    const MAX_USAGE: usize = 100_000;

    // A P9R3 suffix contains sorted frequency fingerprints, then up
    // to four combinations of existing word IDs per numeric key.
    fn extension(table: &[u8]) -> Option<Usage<'_>> {
        let (size, rest) = table.get(Self::SIZE..)?.split_first_chunk::<4>()?;
        let n = u32::from_be_bytes(*size) as usize;
        if !(1..=Self::MAX_USAGE).contains(&n) {
            return None;
        }
        let (usage, rest) = rest.split_at_checked(8 * n)?;
        if rest.is_empty() {
            return Some(Usage {
                entries: usage.as_chunks::<8>().0,
                vocabulary: None,
                openings: &[],
            });
        }
        let (vocabulary, rest) = if let Some(data) = rest.strip_prefix(b"VOC1") {
            let (tag, rest) = data.split_first_chunk::<4>()?;
            (Some(u32::from_be_bytes(*tag)), rest)
        } else {
            (None, rest)
        };
        let (count, data) = rest.split_first_chunk::<4>()?;
        let m = u32::from_be_bytes(*count) as usize;
        if m > n || data.len() != m * 12 {
            return None;
        }
        Some(Usage {
            entries: usage.as_chunks::<8>().0,
            vocabulary,
            openings: data.as_chunks::<12>().0,
        })
    }

    fn code(record: &[u8; 12]) -> u32 {
        u32::from_be_bytes(record[..4].try_into().unwrap())
    }

    fn tokens(record: &[u8; 12]) -> impl Iterator<Item = usize> + '_ {
        record[4..]
            .as_chunks::<2>()
            .0
            .iter()
            .map(|v| u16::from_be_bytes(*v) as usize)
    }

    fn valid_orders(table: &[u8]) -> bool {
        if table.starts_with(b"P9R2") {
            return table.len() == Self::SIZE;
        }
        if !table.starts_with(b"P9R3") {
            return false;
        }
        let Some(Usage {
            entries, openings, ..
        }) = Self::extension(table)
        else {
            return false;
        };
        entries.iter().all(|v| v[0] <= 127 && v[7] != 0)
            && entries.windows(2).all(|w| w[0][..7] < w[1][..7])
            && openings.iter().enumerate().all(|(i, row)| {
                let code = Self::code(row);
                let mut padding = false;
                matches!(code.checked_ilog2(), Some(9 | 12 | 15 | 18 | 21 | 24))
                    && (i == 0 || Self::code(&openings[i - 1]) <= code)
                    && (i < 4 || Self::code(&openings[i - 4]) != code)
                    && Self::tokens(row).enumerate().all(|(j, id)| {
                        if j > 0 && id == 0 {
                            padding = true;
                            true
                        } else {
                            !padding && (2..16384).contains(&id)
                        }
                    })
            })
    }

    fn support(table: &[u8], text: &str) -> f32 {
        let Some(Usage { entries, .. }) = Self::extension(table) else {
            return 0.;
        };
        let hash = text.encode_utf16().fold(0xcbf29ce484222325u64, |h, c| {
            (h ^ c as u64).wrapping_mul(0x100000001b3)
        });
        let key = (hash & 0x7fffffffffffff00).to_be_bytes();
        entries
            .binary_search_by(|v| v[..7].cmp(&key[..7]))
            .map_or(0., |i| entries[i][7] as f32 / 16.)
    }

    fn odds(table: &[u8], keys: &str) -> f32 {
        if table.len() < Self::SIZE {
            return f32::NEG_INFINITY;
        }
        let weights = &table[Self::ORDER_END..];
        let mut history = 0;
        let mut score = 0i32;
        for b in keys.bytes() {
            let digit = (b - b'2') as usize;
            score += weights[history * 9 + digit] as i8 as i32;
            let next = 1 + 8 * history + digit;
            history = if next < Self::HISTORIES {
                next
            } else {
                Self::FIRST + (next - Self::HISTORIES) % Self::SUFFIX
            };
        }
        (score + weights[history * 9 + 8] as i8 as i32) as f32 / 16.
    }

    fn load(path: &Path, trie: &Trie) -> io::Result<Self> {
        let encoder = Initials::read(path, None, true)?;
        let mut ids = vec![0u16; 0xa000 - 0x4e00];
        for (id, &ch) in encoder.labels.iter().enumerate().skip(1) {
            let slot = &mut ids[ch as usize - 0x4e00];
            if *slot != 0 {
                return Err(invalid("duplicate nine-key label"));
            }
            *slot = id as u16;
        }
        let mut allowed: [Vec<usize>; 8] = std::array::from_fn(|_| Vec::new());
        for (child, sy) in trie.children(0) {
            let digit = trie.digits[sy as usize].as_bytes()[0] - b'2';
            for (word, _) in trie.words(child) {
                let mut chars = word.chars();
                let Some(ch) = chars.next() else { continue };
                if chars.next().is_some() {
                    continue;
                }
                if let Some(&id) = ids
                    .get((ch as usize).wrapping_sub(0x4e00))
                    .filter(|&&id| id != 0)
                {
                    allowed[digit as usize].push(id as usize);
                }
            }
        }
        for list in &mut allowed {
            list.sort_unstable();
            list.dedup();
        }
        let orders = read_blob(
            &path.with_file_name("nine-order.bin"),
            Self::SIZE + 16 + 20 * Self::MAX_USAGE,
        )
        .ok()
        .filter(|b| Self::valid_orders(b))
        .unwrap_or_default();
        let short = ShortCodes::load(
            &path.with_file_name("nine-short.bin"),
            &encoder.labels,
            &allowed,
        )
        .ok();
        Ok(Self {
            encoder,
            ids,
            allowed,
            orders,
            short,
        })
    }

    // Same base-8 index and UTF-16 list tag as Android. Floating-point
    // differences can change the beam: never apply its indices blindly.
    fn search_digits(
        &self,
        keys: &str,
        retain: bool,
    ) -> Option<(Vec<PathScore>, Option<DigitFrame>)> {
        let columns = keys.bytes().map(|v| (v - b'2') as usize);
        let ids = columns
            .clone()
            .map(|digit| VOCAB + digit)
            .collect::<Vec<_>>();
        let allowed = columns
            .map(|d| self.allowed[d].as_slice())
            .collect::<Vec<_>>();
        let features = self.encoder.prepare(&ids, &allowed, None, retain)?;
        let width = if keys.len() <= 6 { 16 } else { 24 };
        let paths = self
            .encoder
            .extend(&features, 0, Vec::new(), width, [0; 2], None);
        let frame = retain.then(|| DigitFrame {
            keys: keys.to_owned(),
            features,
        });
        Some((paths, frame))
    }

    fn order(&self, keys: &str, scores: &[Ranked], prior: Option<u32>) -> Option<u16> {
        if keys.len() > 6 || self.orders.is_empty() {
            return None;
        }
        let mut index = 0;
        for (i, b) in keys.bytes().enumerate() {
            index = index * 8 + (b - b'2') as usize + if i >= 3 { 512 } else { 0 };
        }
        let row = if let Some(value) = prior {
            value
        } else {
            u32::from_be_bytes(self.orders[4 + 4 * index..][..4].try_into().ok()?)
        };
        if row == 0 {
            return None;
        }
        let mut hash = 1u32;
        for item in scores {
            let h = item
                .text
                .encode_utf16()
                .fold(0u32, |h, c| h.wrapping_mul(31).wrapping_add(c as u32));
            hash = hash.wrapping_mul(31).wrapping_add(h);
        }
        ((hash ^ (hash >> 16)) as u16 == (row >> 16) as u16).then_some(row as u16)
    }
}

fn initial_digits(keys: &str) -> bool {
    (3..=MAX).contains(&keys.len())
        && keys.bytes().all(|b| (b'2'..=b'9').contains(&b))
        && keys.bytes().any(|b| b != keys.as_bytes()[0])
}

// A public, key-aligned sentence can contain laughter. Check the whole
// sentence with a single short interjection collapsed. Nothing is learned
// from that spelling: storage and context still check the original text.
fn displayable_reply(text: &str, interjections: bool) -> bool {
    if crate::review::safe_han(text, MAX) {
        return true;
    }
    if !interjections {
        return false;
    }
    let mut last = '\0';
    let mut repeats = 0;
    for (i, ch) in text.char_indices() {
        repeats = if last == ch { repeats + 1 } else { 1 };
        last = ch;
        if repeats == 3 {
            let end = text[i..].trim_start_matches(ch);
            let run = (text.len() - i - end.len()) / ch.len_utf8();
            let familiar = run <= 4 && "哈嘻嘿呵呜啊哇嘤喵嗯".contains(ch)
                || run == 1
                    && text.chars().count() >= 7
                    && "不来对好啦啧买吃哦是呀美约哟走别快行".contains(ch);
            if !familiar {
                return false;
            }
            let normalized = [&text[..i], end].concat();
            return crate::review::safe_han(&normalized, MAX);
        }
    }
    false
}

// Verify full readings even if beam pruning discarded their edges.
// Running out of work budget protects the ordinary spelling.
fn literal_nine_word(trie: &Trie, root: usize, keys: &str, budget: &mut usize) -> bool {
    if *budget == 0 {
        return true;
    }
    *budget -= 1;
    trie.children(root).any(|(node, id)| {
        keys.strip_prefix(&trie.digits[id as usize])
            .is_some_and(|tail| {
                if tail.is_empty() {
                    trie.words(node).next().is_some()
                } else {
                    literal_nine_word(trie, node, tail, budget)
                }
            })
    })
}

fn nine_abbreviation(keys: &str, syllables: &[String]) -> bool {
    if !initial_digits(keys) {
        return false;
    }
    // Test every split, not just the best dictionary path. Ambiguous
    // abbreviations must not displace valid full-spelling queries.
    let mut reachable = [false; MAX + 1];
    reachable[0] = true;
    for i in 0..keys.len() {
        if !reachable[i] {
            continue;
        }
        for s in syllables {
            if keys[i..].starts_with(s.as_str()) {
                reachable[i + s.len()] = true;
            }
        }
    }
    !reachable[keys.len()]
}

impl Nine {
    fn sentence_openings(&self, data: &Resources, keys: &str, row: &mut Vec<Choice>) {
        let n = keys.len();
        if n < 7 || row.len() < 10 || Nine::odds(&self.orders, keys) < 1.5 {
            return;
        }
        let whole = |c: &Choice| {
            c.consumed == n
                && c.hint.is_empty()
                && c.text.len() == 3 * n
                && c.text.chars().all(|ch| ('一'..='鿿').contains(&ch))
        };
        if !whole(&row[0]) {
            return;
        }
        let head = row[0].text.clone();
        let second = row
            .iter()
            .take(18)
            .filter(|c| whole(c))
            .map(|c| &c.text[..6])
            .find(|text| *text != &head[..6])
            .map(str::to_owned);
        let short = &head[..6];
        let word = if data.trie.known_word(&head[..9])
            || !data.trie.known_word(&head[6..12]) && data.trie.known_word(&head[3..9])
        {
            &head[..9]
        } else {
            &head[..12]
        };
        let shown = |text: &str| {
            row[..9]
                .iter()
                .any(|c| c.text == text && c.consumed * 3 == text.len())
        };
        let donor = (1..9).rev().find(|&i| {
            let c = &row[i];
            c.hint.is_empty()
                && c.consumed == n
                && (6..3 * n).contains(&c.text.len())
                && !data.trie.known_word(&c.text)
        });
        if let Some(slot) = donor {
            let further = row
                .iter()
                .take(36)
                .skip(9)
                .find(|c| whole(c))
                .map(|c| c.text.clone());
            let next = if !shown(short) {
                Some(short)
            } else if n <= 10
                && further.is_some()
                && row[..9].iter().filter(|c| whole(c)).count() <= 5
            {
                further.as_deref()
            } else if !shown(word) {
                Some(word)
            } else {
                second
                    .as_deref()
                    .filter(|w| !shown(w))
                    .or(further.as_deref())
            };
            if let Some(text) = next {
                row[slot..9].rotate_left(1);
                offer_cut(row, keys, text, 8);
            }
        }
        // Long beams often differ only at the very end. Retain at least
        // five whole readings (four for very long messages), and spend
        // duplicate openings on useful two- and three-character boundaries.
        if n > 10 {
            let limit = if n > 16 { 4 } else { 5 };
            let mut count = row[..9].iter().filter(|c| whole(c)).count();
            for cut in [
                Some(short),
                second.as_deref(),
                Some(&head[..9]),
                Some(&head[..12]),
            ]
            .into_iter()
            .flatten()
            {
                if count <= limit {
                    break;
                }
                if row[..9]
                    .iter()
                    .any(|c| c.text == cut && c.consumed * 3 == cut.len())
                {
                    continue;
                }
                if cut.len() == 9
                    && word.len() == 12
                    && !data.trie.known_word(cut)
                    && row[..9].iter().any(|c| c.text == short && c.consumed == 2)
                    && row[..9].iter().any(|c| c.text == word && c.consumed == 4)
                {
                    continue;
                }
                let Some(i) = (limit..9).rev().find(|&i| {
                    let c = &row[i];
                    whole(c)
                        && row[..i]
                            .iter()
                            .any(|prev| whole(prev) && prev.text[..6] == c.text[..6])
                        && !data.trie.known_word(&c.text)
                }) else {
                    break;
                };
                row[i..9].rotate_left(1);
                offer_cut(row, keys, cut, 8);
                count -= 1;
            }
        }
        offer_cut(row, keys, short, 9);
        offer_cut(row, keys, word, 11);
        if let Some(other) = second {
            offer_cut(row, keys, &other, 13);
        }
    }

    fn label(&self, ch: char) -> usize {
        self.ids
            .get((ch as usize).wrapping_sub(0x4e00))
            .copied()
            .unwrap_or_default() as usize
    }

    // Reorder only the one-digit character slots. Leave other syllables,
    // selectable words, and the original leading choice at their positions.
    fn sort_singles(
        &self,
        frame: &DigitFrame,
        keys: &str,
        before: [usize; 2],
        choices: &mut Vec<Choice>,
    ) {
        let n = keys.len();
        let mut positions = [u16::MAX; VOCAB];
        let mut slots = Vec::new();
        let mut aliases = [false; VOCAB];
        for (i, c) in choices.iter().enumerate().take(u16::MAX as usize) {
            if c.text.len() != 3 {
                continue;
            }
            let id = self.label(c.text.chars().next().unwrap());
            if id == 0 {
                continue;
            }
            if c.consumed != 1 {
                aliases[id] = true;
                continue;
            }
            if positions[id] != u16::MAX {
                continue;
            }
            if i == 0 || !c.hint.is_empty() && !c.is_opening(keys) {
                positions[id] = 0;
            } else {
                positions[id] = (slots.len() + 1) as u16;
                slots.push((i, id));
            }
        }
        if slots.is_empty() {
            return;
        }
        let features = &frame.features;
        let at = frame.keys.len() - n;
        let unary = &features.characters[at];
        let mut conditional = [0.; HIDDEN];
        let mut older = [0.; HIDDEN];
        if before[1] != 0 {
            self.encoder.recent.row(before[1], &mut conditional);
        }
        if before[0] != 0 {
            self.encoder.older.row(before[0], &mut older);
        }
        for j in 0..HIDDEN {
            conditional[j] =
                (features.condition[at * HIDDEN + j] + conditional[j] + older[j]).max(0.);
        }
        let head = self.encoder.choices.logits(&conditional, 0, &[0.; VOCAB]);
        let legal = &self.allowed[(keys.as_bytes()[0] - b'2') as usize];
        let mut rank = Vec::with_capacity(legal.len());
        for (&id, &logit) in legal.iter().zip(unary) {
            if positions[id] == 0 {
                continue;
            }
            let prior = (positions[id].min(420) as f32 + 3.).ln();
            let score = logit + 0.9 * head(id) - 0.45 * prior;
            if !score.is_finite() {
                return;
            }
            rank.push((id, score));
        }
        let compare = |a: &(usize, f32), b: &(usize, f32)| b.1.total_cmp(&a.1).then(a.0.cmp(&b.0));
        let count = slots.len().min(180);
        if rank.len() > count {
            rank.select_nth_unstable_by(count, compare);
            rank.truncate(count);
        }
        rank.sort_unstable_by(compare);
        for (j, &(id, _)) in rank.iter().enumerate() {
            let at = usize::from(positions[id]) - 1;
            let (slot, old) = slots[j];
            if at == j {
                continue;
            }
            if at < slots.len() {
                positions[old] = (at + 1) as u16;
                slots[at].1 = old;
                choices.swap(slot, slots[at].0);
            } else {
                let mut pick = Choice::new(self.encoder.labels[id].encode_utf8(&mut [0; 4]), 1);
                if aliases[id] {
                    pick.hint = format!("{}'", &keys[..1]);
                }
                let displaced = std::mem::replace(&mut choices[slot], pick);
                slots.push((choices.len(), old));
                positions[old] = slots.len() as u16;
                choices.push(displaced);
            }
        }
    }
}

impl DigitFrame {
    pub(super) fn accepts(&self, keys: &str, selected: &str) -> bool {
        !keys.is_empty()
            && self.keys.ends_with(keys)
            && selected.chars().count() + keys.len() == self.keys.len()
    }
}

// The provisional text must consume one digit per selected character.
// A second spelling of the same character can consume more digits, so
// retain both actions and distinguish the short one with a cut marker.
fn offer_cut(choices: &mut Vec<Choice>, keys: &str, text: &str, slot: usize) {
    let end = text.chars().count();
    let mut other = false;
    for (i, item) in choices.iter().enumerate() {
        if item.text != text {
            continue;
        }
        if item.consumed == end {
            if i > slot {
                choices[slot..=i].rotate_right(1);
            }
            return;
        }
        other = true;
    }
    if other && end == keys.len() {
        return;
    }
    let mut choice = Choice::new(text, end);
    if other {
        choice.hint = format!("{}'", &keys[..end]);
    }
    choices.insert(slot.min(choices.len()), choice);
}

impl NineSource {
    pub(super) fn prepare(&self, trie: &Trie, words: Option<&Words>) -> io::Result<()> {
        let model = super::data::optional(&self.path, true, |path| Nine::load(path, trie))?;
        if self.path.with_file_name("nine-order.bin").try_exists()?
            && model.as_ref().is_none_or(|m| m.orders.is_empty())
        {
            return Err(invalid("invalid or unpaired nine-key ordering"));
        }
        if self.path.with_file_name("nine-short.bin").try_exists()?
            && model.as_ref().is_none_or(|m| m.short.is_none() || m.orders.is_empty())
        {
            return Err(invalid("invalid or unpaired short digit paths"));
        }
        let clauses = super::data::optional(
            &self.path.with_file_name("nine-phrases.bin"),
            true,
            |path| {
                let words = words
                    .filter(|_| model.as_ref().is_some_and(|m| !m.orders.is_empty()))
                    .ok_or_else(|| invalid("unpaired nine-key phrases"))?;
                super::phrases::Phrases::load(path, trie, words)
            },
        )?;
        let _ = self.clauses.set(clauses);
        let _ = self.model.set(model);
        Ok(())
    }

    pub(super) fn first_digits(
        &self,
        frame: &DigitFrame,
        data: &Resources,
        keys: &str,
        choices: &mut Vec<Choice>,
    ) {
        if !frame.accepts(keys, "") || keys.len() < 6 {
            return;
        }
        if let Some(model) = self.model.get().and_then(Option::as_ref) {
            model.sentence_openings(data, keys, choices);
            model.sort_singles(frame, keys, [0, 0], choices);
        }
    }

    // The character head uses just the previous two characters. After a
    // verified cut, re-open the beam on the actual selection, even when
    // the user chose a word outside all earlier sentence hypotheses.
    pub(super) fn continue_digits(
        &self,
        frame: &DigitFrame,
        data: &Resources,
        selected: &str,
        keys: &str,
        choices: &mut Vec<Choice>,
    ) {
        let n = keys.len();
        if !frame.accepts(keys, selected) || selected.is_empty() {
            return;
        }
        let Some(model) = self.model.get().and_then(Option::as_ref) else {
            return;
        };
        let mut left = selected.chars().rev().take(2).map(|c| model.label(c));
        let recent = left.next().unwrap_or_default();
        let older = left.next().unwrap_or_default();
        let mut openings = Vec::with_capacity(3);
        let paths = model.encoder.extend(
            &frame.features,
            frame.keys.len() - n,
            Vec::new(),
            12,
            [older, recent],
            Some(&mut openings),
        );
        if paths.is_empty() {
            return;
        }
        let mut ranked = model.encoder.score(paths, n, &data.model, selected, 0.25);
        ranked.retain(|p| displayable_reply(&p.text, true));
        ranked.sort_by(|a, b| b.score.total_cmp(&a.score));
        let reserved = choices.iter().take(9).any(|c| {
            c.consumed == n
                && c.hint.is_empty()
                && c.text.len() == n * 3
                && data.trie.known_word(&c.text)
        });
        let first = if reserved { 9 } else { 0 };
        if let Some(lead) = ranked.first().filter(|_| n >= 2) {
            let word = lead.text.as_str();
            offer_cut(choices, keys, word, first + if n > 4 { 1 } else { 2 });
            if n >= 4 {
                offer_cut(choices, keys, &word[..6], first + 4);
            }
            if n >= 7 {
                offer_cut(choices, keys, &word[..12], first + 6);
            }
            for (i, p) in ranked.iter().skip(1).take(3).enumerate() {
                offer_cut(choices, keys, &p.text, first + 9 + i * 4);
            }
        }
        for (index, ch) in openings.iter().take(3).enumerate() {
            let place = first + [3, 7, 11][index];
            offer_cut(choices, keys, ch.encode_utf8(&mut [0; 4]), place);
        }
        model.sort_singles(frame, keys, [older, recent], choices);
    }

    #[cfg(test)]
    pub(super) fn attempted(&self) -> bool {
        self.model.get().is_some()
    }

    pub(super) fn new(dir: &Path) -> Self {
        Self {
            path: dir.join("nine-initials.bin"),
            model: OnceLock::new(),
            clauses: OnceLock::new(),
        }
    }

    pub(super) fn unattested(&self, text: &str) -> bool {
        self.model.get().and_then(Option::as_ref).is_some_and(|m| {
            m.orders.len() > Nine::SIZE
                && Nine::support(&m.orders, text) == 0.
                && !text.char_indices().any(|(start, _)| {
                    text[start..].char_indices().skip(2).take(3).any(|(i, ch)| {
                        Nine::support(&m.orders, &text[start..start + i + ch.len_utf8()]) >= 4.
                    })
                })
        })
    }

    // A valid segmentation can be a sequence of unrelated words. Use
    // short cached replies or, only if the primary pass skipped it, the
    // aligned model. Neither path runs the word encoder a second time.
    pub(super) fn alternate_replies(
        &self,
        cache: &DigitReplies<'_>,
        data: &Resources,
        row: &mut Vec<Choice>,
        abbreviated: bool,
        exact: &[super::exact::Hit],
        decoded: bool,
    ) {
        let keys = cache.keys;
        let trie = &data.trie;
        let n = keys.len();
        let aligned = |c: &Choice| c.consumed == n && c.text.len() == 3 * n && c.hint.is_empty();
        if !initial_digits(keys)
            || n > 16
            || decoded && n > 6
            || row.len() < 9
            || n <= 4
                && !abbreviated
                && !row.iter().take(9).any(aligned)
                && !row[6..9].iter().any(|c| {
                    c.consumed == n
                        && c.text.len() >= 6
                        && c.hint.is_empty()
                        && !trie.known_word(&c.text)
                        && !exact.iter().any(|hit| hit.text == c.text)
                })
            || n >= 5
                && row[0].consumed == n
                && (trie.known_word(&row[0].text) || exact.iter().any(|h| h.text == row[0].text))
        {
            return;
        }
        let Some(model) = self
            .model
            .get_or_init(|| Nine::load(&self.path, trie).ok())
            .as_ref()
        else {
            return;
        };
        let visible = row
            .iter()
            .take(9)
            .filter(|c| c.consumed == n && c.text.chars().count() == n)
            .count();
        if n >= 5 && visible >= 6 {
            return;
        }
        let longer;
        let replies = if n <= 6 {
            let Some(replies) = cache.short(model) else {
                return;
            };
            replies
        } else {
            if visible > 0 || model.orders.len() <= Nine::SIZE {
                return;
            }
            let odds = Nine::odds(&model.orders, keys);
            if odds < -1.75 || !abbreviated && odds < -0.75 {
                return;
            }
            let Some((paths, _)) = model.search_digits(keys, false) else {
                return;
            };
            let mut items = model.encoder.score(paths, n, &data.model, "", 0.35);
            items.retain(|r| crate::review::safe_han(&r.text, n));
            items.sort_by(|a, b| b.score.total_cmp(&a.score));
            if items.first().is_none_or(|r| r.score < -4.5 * n as f32) {
                return;
            }
            longer = items
                .into_iter()
                .take(3)
                .map(|r| r.text)
                .collect::<Vec<_>>();
            &longer
        };
        // Require independent support before promoting a visible
        // aligned reply over a combination of unrelated characters.
        let mixed = row[0].consumed == n
            && (6..3 * n).contains(&row[0].text.len())
            && row[0].hint.is_empty()
            && !trie.known_word(&row[0].text)
            && !exact.iter().any(|h| h.text == row[0].text);
        if (mixed || n <= 4 && aligned(&row[0])) && replies[0] != row[0].text {
            let current = Nine::support(&model.orders, &row[0].text);
            let alternative = Nine::support(&model.orders, &replies[0]);
            if alternative >= (if mixed { 1.5 } else { 3. })
                && alternative >= current + 1.5
                && (current > 0. || !trie.known_word(&row[0].text))
                && !trie.frequent_word(&row[0].text, -10.3)
            {
                if let Some(i) = row
                    .iter()
                    .take(9)
                    .position(|v| aligned(v) && v.text == replies[0])
                {
                    if mixed {
                        row.swap(0, i);
                    } else {
                        row[..=i].rotate_right(1);
                    }
                }
            }
        }
        // A common expression seen both at the start and end of clauses
        // is stronger evidence than a free combination of characters.
        if (4..=6).contains(&n)
            && aligned(&row[0])
            && aligned(&row[1])
            && !trie.known_word(&row[0].text)
            && trie.known_word(&row[1].text)
            && !exact.iter().any(|h| h.text == row[0].text)
            && data.text_prior(&row[1].text) > data.text_prior(&row[0].text)
            && self
                .clauses
                .get()
                .and_then(Option::as_ref)
                .zip(data.words.as_ref())
                .is_some_and(|(p, w)| p.common_ending(keys, w, &row[0].text, &row[1].text))
        {
            row.swap(0, 1);
        }
        let protected =
            |text: &str| trie.known_word(text) || exact.iter().any(|hit| hit.text == text);
        let daily = |c: &Choice| {
            abbreviated
                && (4..=6).contains(&n)
                && aligned(c)
                && data
                    .dialogue
                    .as_ref()
                    .is_some_and(|d| d.daily_reply(&c.text))
        };
        // An opening and a single-character cut can push all of the dialogue
        // readings onto page two. Recover one over a repeated ending, keeping
        // both cuts and any independent complete reading in place.
        if abbreviated && (4..=6).contains(&n) && !row[..9].iter().any(daily) {
            if let Some(offset) = row[9..].iter().take(6).position(daily) {
                if let Some(i) = (4..9).rev().find(|&i| {
                    let c = &row[i];
                    aligned(c)
                        && Nine::support(&model.orders, &c.text) < 3.75
                        && !exact.iter().any(|h| h.text == c.text)
                        && row[..i].iter().any(|p| {
                            aligned(p)
                                && p.text.as_bytes()[3 * n - 6..] == c.text.as_bytes()[3 * n - 6..]
                        })
                }) {
                    row.swap(i, 9 + offset);
                }
            }
        }
        let mut used = 0;
        for text in replies {
            if !crate::review::safe_han(text, n) {
                continue;
            }
            let old = row.iter().position(|c| &c.text == text);
            if old.is_some_and(|i| i < 9 || !aligned(&row[i])) {
                continue;
            }
            let evidence = if text == &replies[0] {
                Nine::support(&model.orders, text)
            } else {
                0.
            };
            let slot = (3..9)
                .rev()
                .filter_map(|i| {
                    let c = &row[i];
                    if !c.hint.is_empty()
                        || replies.contains(&c.text)
                        || i == 3 && (evidence < 3. || !aligned(c))
                    {
                        return None;
                    }
                    if c.consumed < n
                        && row[..i].iter().any(|v| {
                            v.consumed < n
                                && v.hint.is_empty()
                                && (v.text.len() == 3) == (c.text.len() == 3)
                        })
                    {
                        Some((0, i))
                    } else if c.consumed == n
                        && (6..3 * n).contains(&c.text.len())
                        && (n >= 5
                            || abbreviated
                            || n <= 4
                                && i >= 6
                                && text == &replies[0]
                                && Nine::support(&model.orders, text) >= 3.)
                        && !protected(&c.text)
                    {
                        Some((1, i))
                    } else if aligned(c) && !protected(&c.text) {
                        Some((2, i))
                    } else if aligned(c)
                        && evidence >= 3.
                        && evidence >= Nine::support(&model.orders, &c.text) + 1.
                    {
                        Some((3, i))
                    } else {
                        None
                    }
                })
                .min_by_key(|&(rank, _)| rank)
                .map(|(_, i)| i);
            let Some(slot) = slot else {
                if n > 4 {
                    break;
                }
                // Only a strongly attested reply can displace a weak
                // generated sentence high on a crowded short code.
                let support = Nine::support(&model.orders, text);
                if support < 2.5 {
                    continue;
                }
                if let Some(i) = (2..4).rev().find(|&i| {
                    let c = &row[i];
                    aligned(c)
                        && !replies.contains(&c.text)
                        && !protected(&c.text)
                        && !data.dialogue.as_ref().is_some_and(|d| d.curated(&c.text))
                        && Nine::support(&model.orders, &c.text) <= (support - 2.).min(2.)
                }) {
                    // Leave literal readings on the second page in place.
                    let j = old.unwrap_or_else(|| {
                        let j = row.len().min(18);
                        row.insert(j, Choice::new(text, n));
                        j
                    });
                    row.swap(i, j);
                    if j > 18 {
                        row[18..=j].rotate_right(1);
                    }
                    break;
                }
                continue;
            };
            // Don't exchange a curated reply for a statistical alternative
            // or take a slot normally reserved for a complete spelling or cut.
            if daily(&row[slot]) && Nine::support(&model.orders, text) < 3.75 {
                break;
            }
            if n > 6 {
                // Preserve page two of long full spellings, including
                // compound readings absent from the base dictionary.
                let i = old.unwrap_or_else(|| {
                    let i = row.len().min(36);
                    row.insert(i, Choice::new(text, n));
                    i
                });
                row.swap(slot, i);
            } else {
                // Avoid shifting any of the single-character readings.
                let Some(i) = old.or_else(|| {
                    (9..row.len().min(36)).rev().find(|&i| {
                        let c = &row[i];
                        c.consumed == n
                            && c.hint.is_empty()
                            && c.text.len() > 3
                            && !replies.contains(&c.text)
                            && !protected(&c.text)
                    })
                }) else {
                    continue;
                };
                if &row[i].text != text {
                    let other = std::mem::replace(&mut row[i], Choice::new(text, n));
                    row.insert(row.len().min(225), other);
                }
                row.swap(slot, i);
                let mut pos = i;
                for j in (9..i).rev() {
                    if row[j].text.len() > 3 && row[j].hint.is_empty() && !protected(&row[j].text) {
                        row.swap(pos, j);
                        pos = j;
                    }
                }
            }
            used += 1;
            if used == 2 || n >= 5 && visible > 0 {
                break;
            }
        }
    }

    // Keep full words, same-length abbreviations and all prefix cuts.
    // Compare only weak assemblies with whole replies.
    pub(super) fn replace_digit_guesses(
        &self,
        cache: &DigitReplies<'_>,
        data: &Resources,
        row: &mut Vec<Choice>,
        exact: &[super::exact::Hit],
    ) {
        let keys = cache.keys;
        let n = keys.len();
        if !(4..=6).contains(&n) || !initial_digits(keys) || row.len() < 9 {
            return;
        }
        let Some(model) = self.model.get().and_then(Option::as_ref) else {
            return;
        };
        let head = &row[0];
        let literal = head.consumed == n
            && head.text.len() < n * 3
            && (exact.iter().any(|e| e.text == head.text)
                || data.trie.known_word(&head.text)
                    && data.trie.leading_reading(&head.text, keys).is_some());
        let weak = |c: &Choice| {
            c.consumed == n
                && c.hint.is_empty()
                && (6..n * 3).contains(&c.text.len())
                && !c
                    .text
                    .ends_with(['吧', '吗', '呢', '呀', '啊', '哦', '啦', '么', '嘛'])
                && !data.trie.known_word(&c.text)
                && !exact.iter().any(|e| e.text == c.text)
                && !data.fields.as_ref().is_some_and(|f| f.contains(&c.text))
                && !data.dialogue.as_ref().is_some_and(|d| d.contains(&c.text))
                && Nine::support(&model.orders, &c.text) == 0.
        };
        let offer = |row: &mut Vec<Choice>, slot: usize, end: usize, limit: usize, text: &str| {
            if !crate::review::safe_han(text, n) {
                return false;
            }
            let old = row.iter().position(|c| c.text == text);
            if old.is_some_and(|i| i < end || row[i].consumed != n || !row[i].hint.is_empty()) {
                return false;
            }
            let i = old.unwrap_or_else(|| {
                let i = row.len().min(limit);
                row.insert(i, Choice::new(text, n));
                i
            });
            row.swap(slot, i);
            true
        };
        if !literal {
            for (start, end) in [(5, 9), (9, row.len().min(18))] {
                let Some(slot) = (start..end).rev().find(|&i| weak(&row[i])) else {
                    continue;
                };
                let Some(replies) = cache.short(model) else {
                    break;
                };
                replies.iter().any(|text| offer(row, slot, end, 18, text));
            }
        }

        // Even a full spelling may leave unrelated pairs on the first
        // page. After chat ranking, offer at most one supported reply and
        // one indexed term. Keep the first two choices and all prefixes.
        if n != 4 || data.trie.digits.iter().any(|s| s == keys) {
            return;
        }
        let Some(table) = &data.exact else { return };
        let mut added_reply = false;
        for slot in (2..9).rev() {
            let c = &row[slot];
            if c.text.len() != 6 || !weak(c) || data.text_prior(&c.text) >= -10.5 {
                continue;
            }
            if !added_reply
                && cache.short(model).is_some_and(|replies| {
                    replies.iter().take(3).any(|text| {
                        Nine::support(&model.orders, text) >= 2.25 && offer(row, slot, 9, 36, text)
                    })
                })
            {
                added_reply = true;
                continue;
            }
            table
                .short_terms(keys)
                .any(|word| offer(row, slot, 9, 36, &word));
            break;
        }
    }

    // Some valid spellings share their keys with an entire sentence.
    // Keep every prefix cut. Replace weak assemblies first. On very
    // short codes we can also exchange a late mixture or completion for
    // a well-supported alternative. Leave the first four untouched.
    pub(super) fn reserve_short_reply(
        &self,
        cache: &DigitReplies<'_>,
        data: &Resources,
        row: &mut Vec<Choice>,
        exact: &[super::exact::Hit],
    ) {
        let keys = cache.keys;
        let n = keys.len();
        if n > 6 || !initial_digits(keys) || row.len() < 9 {
            return;
        }
        let Some(model) = self.model.get().and_then(Option::as_ref) else {
            return;
        };
        if model.short.is_none() {
            return;
        }
        let head = &row[0];
        if n >= 5 && head.consumed == n && data.trie.frequent_word(&head.text, -11.7) {
            return;
        }
        let crowded = row[..9]
            .iter()
            .filter(|c| c.consumed == n && c.text.len() == 3 * n)
            .count()
            > 4;
        if crowded && n >= 5 {
            return;
        }
        let mut slot = None;
        let mut spare = None;
        let mut extension = None;
        for i in (4..9).rev() {
            let c = &row[i];
            if c.consumed != n
                || c.text.len() < 6
                || (c.hint.is_empty() && c.text.len() >= 3 * n)
                || exact.iter().any(|h| h.text == c.text)
                || data.dialogue.as_ref().is_some_and(|d| d.curated(&c.text))
                || Nine::support(&model.orders, &c.text) != 0.
            {
                continue;
            }
            if i >= 5
                && !crowded
                && c.hint.is_empty()
                && slot.is_none()
                && !data.trie.known_word(&c.text)
            {
                slot = Some(i);
                continue;
            }
            if n > 4
                || (extension.is_some() && (spare.is_some() || i < 6))
                || data.trie.leading_reading(&c.text, keys).is_some()
            {
                continue;
            }
            let prior = data
                .trie
                .selected_node(&c.text)
                .and_then(|node| {
                    data.trie
                        .words(node)
                        .filter(|(word, _)| *word == c.text)
                        .map(|(_, p)| p)
                        .reduce(f32::max)
                })
                .unwrap_or(f32::NEG_INFINITY);
            if i >= 6 && spare.is_none() && c.hint.is_empty() && prior < -10.3 {
                spare = Some(i);
            } else if extension.is_none()
                && prior < -9.
                && (!c.hint.is_empty() || data.text_prior(&c.text) < -8.5)
            {
                extension = Some(i);
            }
        }
        if slot.is_none() && spare.is_none() && extension.is_none() {
            return;
        }
        let Some(replies) = cache.short(model) else {
            return;
        };
        let mut place = |index: usize, floor: f32, keep_displaced: bool| {
            for text in replies {
                if !crate::review::safe_han(text, n)
                    || floor > 0. && Nine::support(&model.orders, text) < floor
                {
                    continue;
                }
                let old = row.iter().position(|c| c.text == *text);
                if old.is_some_and(|i| i < 9 || row[i].consumed != n || !row[i].hint.is_empty()) {
                    continue;
                }
                let i = old.unwrap_or_else(|| {
                    row.push(Choice::new(text, n));
                    row.len() - 1
                });
                row.swap(index, i);
                // Keep the displaced choice reachable without pushing
                // exact readings off the second page.
                if keep_displaced && i > 18 {
                    row[18..=i].rotate_right(1);
                }
                return true;
            }
            false
        };
        if let Some(i) = slot {
            place(i, 0., false);
        }
        let mut unused = None;
        for (target, floor) in [(spare, 2.), (extension, 2.5)] {
            let Some(i) = target else { continue };
            if !place(i, floor, extension == Some(i)) && i >= 5 && unused.is_none() {
                unused = Some(i);
            }
        }
        // If neither a common reply nor a literal reading used this
        // slot, let a lower-frequency whole sentence compete once. Keep
        // a high support threshold on likely full-spelling codes.
        if let Some(i) = unused {
            let floor = if Nine::odds(&model.orders, keys) < -0.5 {
                3.
            } else {
                0.
            };
            place(i, floor, true);
        }
    }

    // Three or four digits can identify hundreds of words. Retain the
    // strongest everyday and technical readings, replacing at most two
    // weak mixed or unsupported four-character paths. Keep full spellings,
    // confirmed replies and prefix choices in place.
    pub(super) fn short_terms(
        &self,
        replies: &DigitReplies<'_>,
        data: &Resources,
        row: &mut Vec<Choice>,
        exact: &[super::exact::Hit],
    ) {
        let keys = replies.keys;
        let n = keys.len();
        if n > 6
            || !initial_digits(keys)
            || row.len() < 9
            || data.trie.digits.iter().any(|s| s == keys)
        {
            return;
        }
        let Some(table) = &data.exact else { return };
        let Some(model) = self.model.get().and_then(Option::as_ref) else {
            return;
        };
        if model.orders.len() <= Nine::SIZE {
            return;
        }
        let mut bound = 9;
        for word in table.short_terms(keys) {
            if !crate::review::safe_han(&word, n) {
                continue;
            }
            let old = row.iter().position(|c| c.text == word);
            if old.is_some_and(|i| i < 9 || row[i].consumed != n || !row[i].hint.is_empty()) {
                continue;
            }
            let Some(slot) = (5..bound)
                .rev()
                .filter(|&i| {
                    let c = &row[i];
                    c.consumed == n
                        && c.hint.is_empty()
                        && (6..=n * 3).contains(&c.text.len())
                        && !data.trie.has_compound(&c.text)
                        && data.trie.leading_reading(&c.text, keys).is_none()
                        && !exact.iter().any(|h| h.text == c.text)
                        && Nine::support(&model.orders, &c.text) == 0.
                        && if c.text.len() == 3 * n {
                            n == 4
                                && !c
                                    .text
                                    .starts_with(['我', '你', '他', '她', '咱', '您', '谁'])
                                && !c.text.ends_with([
                                    '吧', '吗', '呢', '呀', '啊', '哦', '了', '啦', '么', '嘛',
                                ])
                                && data.text_prior(&c.text) < -4.2 * n as f32
                        } else {
                            !data.trie.frequent_word(&c.text, -10.3)
                        }
                })
                .min_by_key(|&i| row[i].text.len() == 3 * n)
            else {
                break;
            };
            let old = old.unwrap_or_else(|| {
                let at = row.len().min(36);
                row.insert(at, Choice::new(&word, n));
                at
            });
            row.swap(old, slot);
            bound = slot;
        }
        if !literal_nine_word(&data.trie, 0, keys, &mut 64) {
            Self::offer_field_readings(replies, data, row, model, table, exact);
        } else if n <= 4 {
            let terms = replies.field_terms(table);
            Self::later_terms(keys, data, row, model, terms, exact);
        }
    }

    // A valid full word does not preclude a technical abbreviation.
    // Initials are ambiguous even when the digits form full syllables.
    // As on Android, prefer redundant cuts, then weak assemblies, then
    // unlikely whole replies. Don't displace a confirmed vocabulary entry.
    fn offer_field_readings(
        replies: &DigitReplies<'_>,
        data: &Resources,
        row: &mut Vec<Choice>,
        model: &Nine,
        table: &super::exact::ExactWords,
        exact: &[super::exact::Hit],
    ) {
        let keys = replies.keys;
        let n = keys.len();
        let terms = replies.field_terms(table);
        let floor = match n {
            3 => 80,
            4 => 54,
            5 => 32,
            _ => 26,
        };
        let cost = |page: &[Choice], i: usize| -> Option<u8> {
            let c = &page[i];
            if !c.hint.is_empty() {
                return None;
            }
            let penalty = if i < 9 { 0 } else { 3 };
            if c.consumed < n {
                let single = c.text.len() == 3;
                if single && i < 9 {
                    return None;
                }
                let needed = if i < 9 { 1 } else { 3 };
                let similar = page[..i]
                    .iter()
                    .filter(|p| {
                        p.consumed < n && p.hint.is_empty() && (p.text.len() == 3) == single
                    })
                    .take(needed)
                    .count();
                return (similar == needed).then_some(penalty);
            }
            if c.consumed != n
                || !(6..=3 * n).contains(&c.text.len())
                || Nine::support(&model.orders, &c.text) > 0.
                || data.trie.known_word(&c.text)
                || exact.iter().any(|e| e.text == c.text)
                || terms.iter().any(|e| e.text == c.text)
            {
                return None;
            }
            let repeated_edge = |width: usize| {
                let bytes = c.text.as_bytes();
                let tail = bytes.len() - width;
                page[..i].iter().any(|p| {
                    p.consumed == n
                        && p.text.len() == bytes.len()
                        && (p.text.as_bytes().starts_with(&bytes[..width])
                            || p.text.as_bytes().ends_with(&bytes[tail..]))
                })
            };
            if c.text.len() < n * 3 {
                if data
                    .dialogue
                    .as_ref()
                    .is_some_and(|d| d.daily_reply(&c.text))
                {
                    return None;
                }
                let literal = data.trie.leading_reading(&c.text, keys).is_some();
                let chars = c.text.len() / 3;
                return (!literal
                    || n == 4
                        && c.text.len() == 6
                        && repeated_edge(3)
                        && data.text_prior(&c.text) < -11.5
                        // Leave one weak assembly for the spoken fallback.
                        && (i >= 9 || page[5..i].iter().any(|p| {
                            p.consumed == n && p.hint.is_empty() && p.text.len() == 6
                                && !data.trie.known_word(&p.text)
                                && !exact.iter().any(|e| e.text == p.text)
                        }))
                    || n >= 5
                        && (i >= 9 || chars >= 3)
                        && data.text_prior(&c.text) < -5.4 * chars as f32)
                    .then_some(penalty + 1);
            }
            if data.dialogue.as_ref().is_some_and(|d| d.curated(&c.text)) {
                return None;
            }
            if i < 9 && n >= 4 && repeated_edge(6) && data.text_prior(&c.text) < -3.65 * n as f32 {
                return Some(penalty + 2);
            }
            if c.text
                .starts_with(['我', '你', '他', '她', '咱', '您', '谁'])
                || c.text
                    .ends_with(['吧', '吗', '呢', '呀', '啊', '哦', '了', '啦', '么', '嘛'])
            {
                return None;
            }
            let limit = if i < 9 {
                5.
            } else if n == 3 {
                4.5
            } else {
                4.1
            };
            (data.text_prior(&c.text) < -limit * n as f32).then_some(penalty + 2)
        };
        let mut upper = [9, row.len().min(18)];
        let mut prices = [None; 18];
        let mut ready = [false; 2];
        let mut next = 18;
        for hit in terms.iter().take(4) {
            if hit.term_score() < floor {
                break;
            }
            if hit.references == 0 && hit.familiar < 2 && !(hit.supported && hit.topic)
                || !crate::review::safe_han(&hit.text, n)
            {
                continue;
            }
            let old = row.iter().position(|c| c.text == hit.text);
            if old.is_some_and(|p| p < 9 || row[p].consumed != n || !row[p].hint.is_empty()) {
                continue;
            }
            // Score a page only after the previous page has settled.
            // Its remaining slots always precede the last swap on that page.
            let mut slot = None;
            for (page, start) in [5, 9].into_iter().enumerate() {
                let range = start..upper[page];
                if !ready[page] {
                    for i in range.clone() {
                        prices[i] = cost(row, i);
                    }
                    ready[page] = true;
                }
                slot = range
                    .rev()
                    .filter_map(|i| prices[i].map(|v| (v, i)))
                    .min_by_key(|&(v, _)| v)
                    .map(|(_, i)| i);
                if slot.is_some() {
                    break;
                }
            }
            if old.is_some_and(|p| p < 18) && slot.is_none_or(|i| i >= 9) {
                continue;
            }
            // After page two, interleave confirmed terms with the
            // existing readings. Never delete an existing candidate.
            let Some(i) = slot.or_else(|| {
                (next..row.len().min(36)).find(|&i| {
                    let c = &row[i];
                    if !c.hint.is_empty() || c.text.len() < 6 {
                        return false;
                    }
                    if c.consumed < n {
                        return row[..i]
                            .iter()
                            .filter(|p| p.consumed < n && p.hint.is_empty() && p.text.len() >= 6)
                            .take(2)
                            .count()
                            == 2;
                    }
                    c.consumed == n
                        && !data.trie.known_word(&c.text)
                        && !table.indexed_opening(keys, &c.text)
                        && Nine::support(&model.orders, &c.text) == 0.
                        && !terms.iter().any(|e| e.text == c.text)
                        && data.trie.leading_reading(&c.text, keys).is_none()
                })
            }) else {
                break;
            };
            if old.is_some_and(|p| p <= i) {
                continue;
            }
            let at = old.unwrap_or_else(|| {
                let at = row.len().min(36);
                row.insert(at, Choice::new(&hit.text, n));
                at
            });
            row.swap(i, at);
            if i < 18 {
                upper[i / 9] = i;
            } else {
                next = i + 3;
            }
        }
        if n >= 4 {
            Self::prefer_digit_term(keys, data, row, model, terms, exact);
        }
        if n <= 4 {
            Self::later_terms(keys, data, row, model, terms, exact);
        }
    }

    // Reserve page one. Page two can exchange an unsupported pair for
    // a well-attested abbreviation. Deeper in the list we can also defer
    // redundant cuts. Keep displaced guesses in the same list.
    fn later_terms(
        keys: &str,
        data: &Resources,
        row: &mut Vec<Choice>,
        model: &Nine,
        terms: &[super::exact::Hit],
        exact: &[super::exact::Hit],
    ) {
        const LIMIT: usize = 180;
        let n = keys.len();
        let mut early = 9;
        let mut start = 18;
        let mut places = 6;
        for hit in terms {
            if !crate::review::safe_han(&hit.text, n) {
                continue;
            }
            let old = row.iter().position(|c| c.text == hit.text);
            if old.is_some_and(|k| k < 18 || row[k].consumed != n || !row[k].hint.is_empty()) {
                continue;
            }
            if early < 18 && hit.initial_score() >= 72 && (hit.references > 0 || hit.familiar >= 2)
            {
                if let Some(pos) = (early..row.len().min(18)).find(|&i| {
                    let c = &row[i];
                    c.consumed == n
                        && c.text.len() == 6
                        && c.hint.is_empty()
                        && !data.trie.known_word(&c.text)
                        && !exact.iter().any(|h| h.text == c.text)
                        && Nine::support(&model.orders, &c.text) == 0.
                }) {
                    let index = old.unwrap_or_else(|| {
                        row.push(Choice::new(&hit.text, n));
                        row.len() - 1
                    });
                    row.swap(index, pos);
                    early = pos + 1;
                    continue;
                }
                early = 18;
            }
            if old.is_some_and(|k| k < LIMIT) {
                continue;
            }
            let Some(pos) = (start..row.len().min(LIMIT)).find(|&i| {
                let c = &row[i];
                if !c.hint.is_empty() || c.text.len() <= 3 || exact.iter().any(|t| t.text == c.text)
                {
                    return false;
                }
                c.consumed > c.text.chars().count()
                    && data.trie.leading_reading(&c.text, keys).is_none()
                    || i >= 30 && c.consumed < n && c.covered_pair(&row[..row.len().min(144)])
            }) else {
                break;
            };
            let index = old.unwrap_or_else(|| {
                row.push(Choice::new(&hit.text, n));
                row.len() - 1
            });
            row.swap(index, pos);
            start = pos + 1;
            places -= 1;
            if places == 0 {
                break;
            }
        }
    }

    // Compare an attested initialism only with a weak assembly of
    // characters. Never move a word, reply, correction or shorter cut.
    fn prefer_digit_term(
        keys: &str,
        data: &Resources,
        row: &mut Vec<Choice>,
        model: &Nine,
        terms: &[super::exact::Hit],
        exact: &[super::exact::Hit],
    ) {
        let n = keys.len();
        let Some(i) = [0, 4, 3].into_iter().find(|&i| {
            let c = &row[i];
            c.consumed == n
                && c.hint.is_empty()
                && (6..3 * n).contains(&c.text.len())
                && !data.trie.known_word(&c.text)
                && !exact.iter().any(|h| h.text == c.text)
                && !data
                    .dialogue
                    .as_ref()
                    .is_some_and(|d| d.curated(&c.text) || d.daily_reply(&c.text))
                && Nine::support(&model.orders, &c.text) == 0.
                && data.text_prior(&c.text)
                    < (if i == 0 { -4.5 } else { -5.75 }) * (c.text.len() / 3) as f32
        }) else {
            return;
        };
        let mut high = if n == 4 { 63 } else { 33 };
        let mut best = None;
        for h in terms {
            if h.references == 0 && !(h.supported && h.nominal) {
                continue;
            }
            let value = h.base_score()
                + 6 * h.supported as u8
                + 16 * h.topic as u8
                + 11 * h.references
                + 7 * (h.familiar >= 2) as u8;
            if value > high {
                high = value;
                best = Some(h.text.as_str());
            }
        }
        let Some(text) = best.filter(|s| crate::review::safe_han(s, n)) else {
            return;
        };
        let old = row.iter().position(|c| c.text == text);
        if old.is_some_and(|p| i > 0 && p < 9 || row[p].consumed != n || !row[p].hint.is_empty()) {
            return;
        }
        let at = old.unwrap_or_else(|| {
            let at = row.len().min(36);
            row.insert(at, Choice::new(text, n));
            at
        });
        row.swap(i, at);
    }

    // A low-count clause can replace one uncertain sentence, never
    // a known word, an established reply, a prefix or a full spelling.
    pub(super) fn offer_clause_fallback(
        &self,
        replies: &DigitReplies<'_>,
        data: &Resources,
        row: &mut Vec<Choice>,
    ) {
        let keys = replies.keys;
        let n = keys.len();
        if !(5..=10).contains(&n) || row.len() < 9 || !initial_digits(keys) {
            return;
        }
        let Some(model) = self.model.get().and_then(Option::as_ref) else {
            return;
        };
        let Some(index) = self.clauses.get().and_then(Option::as_ref) else {
            return;
        };
        let Some(words) = &data.words else {
            return;
        };
        if Nine::odds(&model.orders, keys) < 0.5 {
            return;
        }
        let Some(word) = index.fallback(keys, words) else {
            return;
        };
        let old = row.iter().position(|c| c.text == word);
        if old.is_some_and(|i| i < 9 || row[i].consumed != n || !row[i].hint.is_empty()) {
            return;
        }
        // For short codes replace only a redundant variation, and
        // only with a reading that adds a different three-character span.
        let repeated = |text: &str, skip: usize| {
            row[..9].iter().enumerate().any(|(i, other)| {
                if i == skip
                    || other.consumed != n
                    || other.text.len() != n * 3
                    || !other.hint.is_empty()
                {
                    return false;
                }
                let mut run = 0;
                text.chars().zip(other.text.chars()).any(|(a, b)| {
                    run = if a == b { run + 1 } else { 0 };
                    run == 3
                })
            })
        };
        let terms = data
            .exact
            .as_ref()
            .map_or(&[][..], |table| replies.field_terms(table));
        let Some(slot) = (5..9).rev().find(|&i| {
            let c = &row[i];
            c.consumed == n
                && c.text.len() == n * 3
                && c.hint.is_empty()
                && !data.trie.known_word(&c.text)
                && !terms.iter().any(|t| t.text == c.text)
                && !data
                    .dialogue
                    .as_ref()
                    .is_some_and(|d| d.curated(&c.text) || d.daily_reply(&c.text))
                && Nine::support(&model.orders, &c.text) == 0.
                && (n > 6 || repeated(&c.text, i) && !repeated(&word, i))
        }) else {
            return;
        };
        let old = old.unwrap_or_else(|| {
            row.insert(9, Choice::new(&word, n));
            9
        });
        row.swap(slot, old);
    }

    // A complete or fluent mixed spelling may also be initials. In
    // that case do not load the neural encoder, promote a reply, or
    // place it ahead of the leading literal readings.
    pub(super) fn add_replies(
        &self,
        keys: &str,
        data: &Resources,
        words: &Words,
        decoded: bool,
        row: &mut Vec<Choice>,
    ) {
        let trie = &data.trie;
        let n = keys.len();
        if !(3..=16).contains(&n)
            || !keys.bytes().all(|b| (b'2'..=b'9').contains(&b))
            || keys.bytes().all(|b| b == keys.as_bytes()[0])
        {
            return;
        }
        let aligned = |c: &Choice| c.consumed == n && c.hint.is_empty() && c.text.len() == 3 * n;
        let model = if decoded {
            self.model.get().and_then(Option::as_ref)
        } else {
            None
        };
        let odds = model.map_or(-1., |m| Nine::odds(&m.orders, keys));
        let cautious = odds < 0.5;
        if cautious && (n > 10 || row.is_empty() || row.iter().take(3).any(aligned)) {
            return;
        }
        let Some(index) = self.clauses.get_or_init(|| {
            super::phrases::Phrases::load(
                &self.path.with_file_name("nine-phrases.bin"),
                trie,
                words,
            )
            .ok()
        }) else {
            return;
        };
        let items = index.replies(keys, words, !cautious);
        let Some(first) = items.first() else {
            return;
        };
        let runner = items.get(1).filter(|c| !c.joined).map_or(0, |c| c.weight);
        let lead = !first.joined
            && n >= 4
            && odds >= 0.75
            && first.weight >= 32
            && first.weight >= runner + 5
            && row.first().is_some_and(|head| {
                head.hint.is_empty()
                    && head.text != first.text
                    // A close runner-up supported by both models is not a
                    // weak guess, even when a repeated reply is more common.
                    && !items.iter().any(|r| !r.joined && r.text==head.text && r.weight+24>first.weight)
                    && !trie.has_compound(&head.text)
                    && (aligned(head) || head.consumed < n)
                    && model.is_some_and(|m| {
                        Nine::support(&m.orders, &head.text) * 16. + 10. <= first.weight as f32
                    })
            });
        let mut slot = if cautious {
            6
        } else if n >= 7 {
            2
        } else {
            3
        };
        // Several low-count homophones can share one short code. Do not
        // exhaust the continuation budget on equally weak alternatives.
        let limit = if n <= 6 && first.weight < 48 { 2 } else { 5 };
        for (i, reply) in items.into_iter().take(limit).enumerate() {
            if cautious && (i >= 2 || reply.weight < if n < 4 { 72 } else { 34 }) {
                break;
            }
            let mut pos = if i == 0 && lead { 0 } else { slot };
            let mut exchange = None;
            if cautious && !decoded && pos < 9 && row.len() >= 9 {
                // Keep the leading complete readings, one opening of each
                // length and any existing aligned reply on this page.
                exchange = (pos..9).rev().find(|&j| {
                    let item = &row[j];
                    item.hint.is_empty()
                        && item.consumed < n
                        && row[..j]
                            .iter()
                            .any(|p| p.hint.is_empty() && p.consumed == item.consumed)
                });
                // When a full parse leaves only weak guesses after the
                // leaders, one attested alternative is worth a late slot.
                if exchange.is_none() && i == 0 && n >= 4 && reply.weight >= 48 {
                    let literal = data.exact.as_ref().map(|table| table.lookup(keys, true));
                    exchange = (pos..9).rev().find(|&j| {
                        let item = &row[j];
                        item.consumed == n
                            && item.hint.is_empty()
                            && (2..n).contains(&item.text.chars().count())
                            && !trie.has_compound(&item.text)
                            && literal
                                .as_ref()
                                .is_some_and(|hits| hits.iter().all(|h| h.text != item.text))
                    });
                }
                // A common reply need not push an exact character
                // off the page. Reuse only a redundant completion.
                if exchange.is_none()
                    && row[8].text.len() == 3
                    && row[8].consumed == n
                    && row[8].hint.is_empty()
                {
                    exchange = Choice::spare_completion(row);
                    pos = exchange.map_or(9, |j| pos.min(j));
                }
                // The same digits may also form a complete two-syllable
                // word at the end of the page despite a single-glyph lead.
                if exchange.is_none()
                    && (row[0].text.chars().count() >= 2
                        || row[8].consumed == n
                            && row[8].text.chars().count() > 1
                            && (trie.has_compound(&row[8].text)
                                || trie.leading_reading(&row[8].text, keys).is_some()))
                {
                    pos = 9;
                }
            }
            if let Some(old) = row.iter().position(|c| c.text == reply.text) {
                if old <= pos || !aligned(&row[old]) || cautious && old < 9 {
                    continue;
                }
                row.remove(old);
            }
            row.insert(pos.min(row.len()), Choice::new(&reply.text, n));
            if let Some(j) = exchange {
                row[j + 1..10].rotate_left(1);
            }
            if pos != 0 {
                slot = pos + 2;
            }
        }
    }

    /// Recover one frequent reply pruned from the character beam.
    /// Never replace an automatic selection or displace another attested reply.
    pub(super) fn add_opening(&self, keys: &str, words: &Words, row: &mut Vec<Choice>) {
        let Some(Some(model)) = self.model.get() else {
            return;
        };
        if keys.len() > 8 || Nine::odds(&model.orders, keys) < 0.5 {
            return;
        }
        let Some(Usage { openings, .. }) = Nine::extension(&model.orders)
            .filter(|u| u.vocabulary.is_none_or(|tag| tag == words.vocabulary_tag))
        else {
            return;
        };
        let key = keys.bytes().fold(1u32, |v, k| (v << 3) + (k - b'2') as u32);
        let start = openings.partition_point(|x| Nine::code(x) < key);
        let at = if Choice::protect_single(row, keys.len())
            || row.get(4).is_some_and(|c| {
                Nine::support(&model.orders, &c.text) > 0. || !words.spelling(&c.text).is_empty()
            }) {
            5
        } else {
            row.len().min(4)
        };
        for entry in openings[start..]
            .iter()
            .take_while(|x| Nine::code(x) == key)
        {
            let text = Nine::tokens(entry)
                .take_while(|&id| id != 0)
                .map(|id| words.label(id))
                .collect::<String>();
            if text.chars().count() != keys.len()
                || !crate::review::eligible(&text)
                || Nine::support(&model.orders, &text) == 0.
                || row.iter().take(at + 1).any(|c| c.text == text)
                || !text.chars().zip(keys.bytes()).all(|(ch, k)| {
                    model.allowed[(k - b'2') as usize]
                        .iter()
                        .any(|&id| model.encoder.labels[id] == ch)
                })
            {
                continue;
            }
            row.retain(|c| c.text != text);
            row.insert(at, Choice::new(&text, keys.len()));
            break;
        }
    }

    pub(super) fn predict(
        &self,
        data: &Resources,
        context: &str,
        keys: &str,
        head: Option<&Choice>,
        words: Option<(&Words, &mut Prefixes)>,
    ) -> Option<DigitResult> {
        // The digit model has seen no context. It needs the word model there.
        if !context.is_empty() && words.is_none() {
            return None;
        }
        let m = head.map(|c| c.text.chars().count()).unwrap_or(0);
        let mixed = m > 0 && m < keys.len();
        let dense = mixed && m * 2 <= keys.len();
        let (trie, lm) = (&data.trie, &data.model);
        let full = !nine_abbreviation(keys, &trie.digits);
        if full
            && (!context.is_empty()
                || keys.len() < 5
                || !initial_digits(keys)
                || m < 2
                || head.is_none_or(|c| {
                    c.consumed != keys.len() || !c.hint.is_empty() || trie.has_compound(&c.text)
                })
                || keys.len() < 7 && literal_nine_word(trie, 0, keys, &mut 64))
        {
            return None;
        }
        // In the native T9 lattice only the final syllable can be
        // unfinished. Protect fluent, full-span paths that use more
        // keys than characters, including when the last key is an initial.
        let plausible = (full || m >= 3 && keys.len() >= m + 2)
            && head.is_some_and(|c| {
                c.consumed == keys.len() && lm.score(lm.history(""), &c.text).1 >= -5. * m as f32
            });
        let fluent = !full && plausible;
        if fluent && (keys.len() < 7 || dense || !context.is_empty()) {
            return None;
        }
        let model = self
            .model
            .get_or_init(|| Nine::load(&self.path, trie).ok())
            .as_ref()?;
        let odds = Nine::odds(&model.orders, keys);
        let calibrated = context.is_empty() && model.orders.len() > Nine::SIZE;
        if full
            && (!calibrated
                || odds
                    < if plausible || keys.len() < 7 {
                        2.5
                    } else {
                        1.5
                    }
                || keys.len() >= 7 && literal_nine_word(trie, 0, keys, &mut 64)
                || data
                    .exact
                    .as_ref()
                    .is_some_and(|table| !table.lookup(keys, true).is_empty()))
        {
            return None;
        }
        let partial = head.is_some_and(|c| c.consumed < keys.len());
        let long = calibrated && keys.len() >= 7 && odds >= 0.5;
        if fluent && (!long || odds < 1.5) {
            return None;
        }
        if head.is_none() && keys.len() > 6 && !model.orders.is_empty() && odds < 0. {
            return None;
        }
        if dense && odds < 1.25 && !(long && partial)
            || mixed && odds < 0. && (!calibrated || keys.len() < 4 || odds < -0.75)
        {
            return None;
        }
        if mixed && !context.is_empty() && odds < 2.25 {
            return None;
        }
        let cautious = mixed && (odds < 1.25 || dense && odds < 2.25);
        let short = keys.len() <= 6;
        let cached = model
            .short
            .as_ref()
            .filter(|_| calibrated)
            .and_then(|small| small.lookup(keys));
        let (paths, prior, frame) = if let Some((paths, prior)) = cached {
            (paths, prior, None)
        } else {
            let retain = calibrated && !full && odds >= 0.5 && keys.len() >= 5;
            let (paths, frame) = model.search_digits(keys, retain)?;
            (paths, None, frame)
        };
        // Search emits paths in descending conditional probability. When
        // a pure abbreviation has a clear winner, a second, unconditional
        // language model often prefers a fluent but unrelated paraphrase.
        let decisive = long
            && !full
            && odds >= 0.75
            && paths.len() >= 2
            && paths[0].score >= paths[1].score + 1.5;
        let scores = model.encoder.score(
            paths,
            keys.len(),
            lm,
            context,
            if short { 0.15 } else { 0.35 },
        );
        let order = if context.is_empty() {
            model.order(keys, &scores, prior)
        } else {
            None
        };
        let mut ranked = scores;
        let expressive = calibrated && !full && odds >= 0.75;
        ranked.retain(|p| displayable_reply(&p.text, expressive));
        ranked.sort_by(|a, b| b.score.total_cmp(&a.score));
        let evidence = ranked.first()?.score;
        if let Some(words) = words.filter(|_| order.is_none()) {
            if calibrated && keys.len() >= 11 {
                // Keep eligibility independent of the longer text's prior.
                for item in ranked.iter_mut().take(12) {
                    item.score += 0.15 * item.prior;
                }
            }
            // Seven to nine initials often have several plausible
            // endings. Allow another twelve shared states for this
            // range only. Keep the normal cost for longer input,
            // complete spellings, mixed input and contextual replies.
            let pass =
                if long && keys.len() <= 9 && !full && odds >= 1.25 && (!fluent || odds >= 2.25) {
                    WordPass::DigitAlternatives
                } else {
                    WordPass::Digits
                };
            let k = rank_words(words, context, &mut ranked, pass);
            // Long T9 paths can exhaust the shared-prefix budget after
            // two or three sentences. Keep the other aligned alternatives.
            if !calibrated || short {
                ranked.truncate(k);
            }
        }
        if decisive {
            if let Some(i) = ranked
                .iter()
                .position(|p| p.original == 0 && p.prior >= -4. * keys.len() as f32)
            {
                ranked[..=i].rotate_right(1);
            }
        }
        if let Some(order) = order {
            let mut slot = 0;
            for j in 0..4 {
                let wanted = ((order >> (4 * j)) & 15) as usize;
                if let Some(i) = ranked
                    .iter()
                    .position(|item| item.original == wanted)
                    .filter(|&i| i >= slot)
                {
                    ranked[slot..=i].rotate_right(1);
                    slot += 1;
                }
            }
        }
        // A small beam ordering is a prior, not an unconditional override.
        // Mix attested usage and alignment only with comparable path scores.
        if calibrated && order.is_some() && odds >= 0.5 {
            let mut supported = false;
            for (i, item) in ranked.iter_mut().enumerate() {
                let usage = Nine::support(&model.orders, &item.text);
                supported |= usage > 0.;
                let prior = if i == 0 {
                    1.
                } else if i < 4 {
                    0.4
                } else {
                    0.
                };
                let short_code = keys.len() == 3;
                item.score += usage * if short_code { 1. } else { 1.4 }
                    + prior * if short_code { 0.3 } else { 2.4 };
            }
            if supported && !(keys.len() <= 4 && trie.has_compound(&ranked[0].text)) {
                ranked.sort_by(|a, b| b.score.total_cmp(&a.score));
            }
        } else if calibrated && short && odds >= 1.25 {
            let usage = |i: usize| Nine::support(&model.orders, &ranked[i].text);
            let floor = 5f32.max(usage(0) + 2.);
            // A large count for a stock reply (including repeated words)
            // must not erase a substantially stronger aligned sentence.
            let near = ranked[0].score - 0.5 * keys.len() as f32;
            if let Some(i) = (1..ranked.len().min(4))
                .filter(|&i| ranked[i].score >= near && usage(i) >= floor)
                .max_by(|&i, &j| usage(i).total_cmp(&usage(j)))
            {
                ranked[..=i].rotate_right(1);
            }
        }
        let threshold = if short { 1.75 } else { 2.85 };
        let common =
            calibrated && odds >= 1.75 && Nine::support(&model.orders, &ranked[0].text) >= 4.5;
        // A one-character prefix is weak evidence against an aligned
        // sentence. A complete mixed reading still needs a strong margin.
        let certain =
            long && (partial || !dense && odds >= 1.5) && evidence >= -1.5 * keys.len() as f32;
        let pos = if full
            && (odds < 2.
                || short
                || plausible && odds < 4.
                || evidence < -1.75 * keys.len() as f32
                || ranked[0].prior < -5. * keys.len() as f32)
        {
            1
        } else if certain {
            0
        } else if fluent || calibrated && cautious {
            1
        } else if cautious {
            3
        } else {
            usize::from(!common && head.is_some() && evidence < -threshold * keys.len() as f32)
        };
        let count = if long && odds >= 1.5 && !cautious {
            14
        } else if fluent || calibrated && cautious {
            3
        } else if calibrated && odds >= 1.25 {
            8
        } else if cautious {
            1
        } else if head.is_some() {
            4
        } else {
            5
        };
        let items = ranked.into_iter().take(count).map(|p| p.text).collect();
        Some(DigitResult {
            keep: pos,
            sentences: items,
            frame,
        })
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn expressive_predictions_do_not_relax_history_or_sensitive_text_checks() {
        let s = "好好好我知道了";
        assert!(super::displayable_reply(s, true));
        assert!(!super::displayable_reply(s, false));
        assert!(crate::review::sensitive(s));
        for blocked in [
            "好好好我知道",
            "好好好好我知道了",
            "好好好快说密码",
            "好好好是是是啊",
            "七七七我知道了",
        ] {
            assert!(!super::displayable_reply(blocked, true), "{blocked}");
        }
    }

    #[test]
    fn short_codes_bind_each_character_to_a_key_and_reject_corruption() {
        use super::{super::dialogue::crc32, ShortCodes};
        let labels = ['\0', '中', '午', '吃', '什', '么'];
        let mut allowed: [Vec<usize>; 8] = std::array::from_fn(|_| Vec::new());
        let keys = "99276";
        let mut code = 1u32;
        for (i, digit) in keys.bytes().enumerate() {
            allowed[(digit - b'2') as usize].push(i + 1);
            code = code * 8 + u32::from(digit - b'2');
        }
        let mut data = b"P9S3".to_vec();
        data.extend(((20 + ShortCodes::BEAM + ShortCodes::REPLIES) as u32).to_be_bytes());
        data.extend([0; 4]);
        let hash = labels
            .iter()
            .fold(1u32, |h, &ch| h.wrapping_mul(31).wrapping_add(ch as u32));
        data.extend(hash.to_be_bytes());
        data.extend([0, 1, 0, 1]);
        data.extend(code.to_be_bytes());
        data.extend([0; 4]);
        for i in 0..16 {
            for id in [1u16, 2, 3, 4, 5, 0] {
                data.extend(id.to_be_bytes());
            }
            data.extend((-(i as f32)).to_be_bytes());
        }
        data.extend(code.to_be_bytes());
        // Four five-character replies and four padding IDs.
        for _ in 0..2 {
            data.extend([0, 0x10, 2, 0, 0x30, 4, 0, 0x50, 1, 0, 0x20, 3, 0, 0x40, 5]);
        }
        data.extend([0; 6]);
        let seal = |v: &mut [u8]| {
            let sum = crc32(&v[12..]);
            v[8..12].copy_from_slice(&sum.to_be_bytes());
        };
        seal(&mut data);
        let parse = |v| ShortCodes::parse(v, &labels, &allowed);
        let table = parse(data.clone()).unwrap();
        assert!(table.lookup("99267").is_none());
        assert!(table.lookup("99'276").is_none());
        let (paths, order) = table.lookup(keys).unwrap();
        assert_eq!(paths.len(), 16);
        assert_eq!(paths[15].score, -15.);
        assert_eq!(order, None);
        assert_eq!(table.replies(keys, &labels).unwrap(), vec!["中午吃什么"; 4]);
        assert!(parse(data[..19].to_vec()).is_err());
        let mut stale = data.clone();
        stale[8] ^= 1;
        assert!(parse(stale).is_err());
        for i in [
            12,
            17,
            24,
            28,
            39,
            20 + ShortCodes::BEAM + 4,
            data.len() - 1,
        ] {
            let mut bad = data.clone();
            bad[i] ^= 1;
            seal(&mut bad);
            assert!(parse(bad).is_err(), "byte {i}");
        }
    }

    #[test]
    fn usage_requires_a_complete_sorted_extension() {
        use super::Nine;
        let mut table = vec![0; Nine::SIZE];
        table[..4].copy_from_slice(b"P9R2");
        assert!(Nine::valid_orders(&table));
        assert_eq!(Nine::support(&table, "早上好"), 0.);
        table[3] = b'3';
        assert!(!Nine::valid_orders(&table));
        table.extend(0u32.to_be_bytes());
        assert!(!Nine::valid_orders(&table));
        table[Nine::SIZE + 3] = 2;
        table.extend(0x309a78c68223a978u64.to_be_bytes());
        assert!(!Nine::valid_orders(&table));
        table.extend(0x3958889a0541de61u64.to_be_bytes());
        assert!(Nine::valid_orders(&table));
        table.extend(b"VOC1");
        table.extend(123u32.to_be_bytes());
        assert!(!Nine::valid_orders(&table));
        table.extend(0u32.to_be_bytes());
        assert!(Nine::valid_orders(&table));
        assert_eq!(Nine::support(&table, "早上好"), 7.5);
        assert_eq!(Nine::support(&table, "等你回来"), 6.0625);
        assert_eq!(Nine::support(&table, "再见"), 0.);
        let end = table.len() - 12;
        let mut bad = table.clone();
        bad[end + 11] = 1;
        bad.extend(512u32.to_be_bytes());
        bad.extend(0x0002000300040000u64.to_be_bytes());
        assert!(Nine::valid_orders(&bad));
        *bad.last_mut().unwrap() = 1;
        assert!(!Nine::valid_orders(&bad));
        table[end - 1] = 0;
        assert!(!Nine::valid_orders(&table));
        table.copy_within(end - 16..end - 8, end - 8);
        assert!(!Nine::valid_orders(&table));
    }

    #[test]
    fn digit_history_is_bounded_and_signed() {
        use super::Nine;
        let mut table = vec![0u8; Nine::SIZE];
        let final_row = Nine::SIZE - 9;
        table[Nine::ORDER_END + 7] = 32;
        table[final_row + 7] = (-4i8) as u8;
        table[final_row + 8] = 12;
        assert_eq!(Nine::odds(&table, "9999"), 2.);
        assert_eq!(Nine::odds(&table, "99999"), 2.75);
        assert_eq!(Nine::odds(&table, "9999999"), 2.25);
        assert_eq!(Nine::odds(&table, "299999"), 0.75);
        assert_eq!(Nine::odds(&[], "279"), f32::NEG_INFINITY);
    }

    #[test]
    fn cold_digits_require_an_unambiguous_abbreviation() {
        // Greedily taking the longest syllable, 644, would miss 64 + 426.
        let syllables = ["644", "64", "426"].map(String::from);
        for keys in [
            "", "67", "444", "644", "64426", "6442664", "64'426", "64126", "620", "pin", "拼",
        ] {
            assert!(!super::nine_abbreviation(keys, &syllables), "{keys}");
        }
        for keys in ["676", "6767445", "644265"] {
            assert!(super::nine_abbreviation(keys, &syllables), "{keys}");
        }
        let limit = "67".repeat(super::MAX / 2);
        assert!(super::nine_abbreviation(&limit, &syllables));
        assert!(!super::nine_abbreviation(&(limit + "7"), &syllables));
    }

    #[test]
    fn only_long_aligned_codes() {
        for positive in ["wyqcsfm", "nzmzyra", "wcztjdxhql"] {
            assert!(super::accepts(positive));
        }
        for negative in [
            "wxyz",
            "nizymsm",
            "shangban",
            "ws'msmjh",
            "5555555",
            "新词",
            "zzzzzzzzzzzzzzzzzzzzzzzzz",
        ] {
            assert!(!super::accepts(negative));
        }
    }
}
