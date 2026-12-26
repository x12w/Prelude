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

/// Prefer sentences made of plausible words. `count` limits the comparison and
/// `overlap` is the share of the character model that the words replace.
fn rank_words(
    (words, rows): (&Words, &mut Prefixes),
    lm: &Model,
    context: &str,
    pool: &mut Vec<(f32, String)>,
    count: usize,
    overlap: f32,
) {
    pool.truncate(count);
    let texts: Vec<_> = pool.iter().map(|p| p.1.as_str()).collect();
    let scores = words.paths(context, &texts, 16, rows);
    if scores.is_empty() {
        return;
    }
    pool.truncate(scores.len());
    let hist = lm.history(context);
    for ((score, text), s) in pool.iter_mut().zip(scores) {
        *score += 1.5 * s;
        if overlap > 0. {
            *score -= overlap * lm.score(hist, text).1;
        }
    }
    pool.sort_by(|a, b| b.0.total_cmp(&a.0));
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
            for (score, text) in &mut pool {
                let support = prefixes
                    .iter()
                    .filter(|(word, _)| text.starts_with(word))
                    .map(|(word, p)| (1. + 1000. * p).ln() * word.chars().count() as f32)
                    .fold(0f32, f32::max);
                *score += 1.2 * support;
            }
        }
        pool.sort_by(|a, b| b.0.total_cmp(&a.0));
        if let Some(words) = &data.words {
            rank_words((words, rows), lm, context, &mut pool, 8, 0.4);
        }
        pool.truncate(if n <= 6 { 5 } else { 3 });
        pool.into_iter().map(|(_, word)| word).collect()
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
        scores.retain(|(score, text)| score.is_finite() && crate::review::eligible(text));
        scores.sort_by(|a, b| b.0.total_cmp(&a.0));
        scores
    }

    fn search(
        &self,
        ids: &[usize],
        allowed: &[&[usize]],
        mut seeds: Vec<PathScore>,
        width: usize,
        extra: Option<&Adapter>,
    ) -> Vec<PathScore> {
        let n = allowed.len();
        let mut input = Vec::with_capacity(ids.len() * DIM);
        for &id in ids {
            let mut emb = [0.; DIM];
            if id < VOCAB + 26 {
                self.net.embedding(id, &mut emb);
            } else if let Some(m) = extra {
                m.embedding.row(id - VOCAB - 26, &mut emb);
            } else {
                return Vec::new();
            }
            input.extend(emb.map(|x| x * (DIM as f32).sqrt()));
        }
        let states = self.net.aligned(input, ids.len() - n, extra);
        let mut condition = vec![0.; HIDDEN * n];
        self.condition.run(&states, &mut condition);
        let mut seed_scores = [0.; 4];
        let mut beam = vec![PathScore::default()];
        let mut next = Vec::with_capacity(width + 1);
        let mut options = Vec::new();
        // Transpose the shortlist once per key. Score all characters
        // together for every beam, preserving the feature addition order.
        let mut embeddings = vec![[0.; SHORT]; HIDDEN];
        for (i, (state, &legal)) in states.as_chunks::<DIM>().0.iter().zip(allowed).enumerate() {
            options.clear();
            let logit = self.net.logits(state, 0);
            for &id in legal {
                options.push((id, logit(id)));
            }
            if options.is_empty() {
                return Vec::new();
            }
            let order =
                |a: &(usize, f32), b: &(usize, f32)| b.1.total_cmp(&a.1).then(a.0.cmp(&b.0));
            if options.len() > SHORT {
                options.select_nth_unstable_by(SHORT, order);
                options.truncate(SHORT);
            }
            options.sort_unstable_by(order);
            let mut candidate = [0.; HIDDEN];
            for (j, &(id, _)) in options.iter().enumerate() {
                self.choices.row(id, &mut candidate);
                for (out, &v) in embeddings.iter_mut().zip(&candidate) {
                    out[j] = v;
                }
            }
            next.clear();
            for (idx, path) in beam.iter().chain(&seeds).copied().enumerate() {
                let mut features = [0.; HIDDEN];
                let mut older = [0.; HIDDEN];
                if i > 0 {
                    self.recent.row(path.ids[i - 1], &mut features);
                }
                if i > 1 {
                    self.older.row(path.ids[i - 2], &mut older);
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
                let base = path.score - peak - sum.ln();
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
                    let pos = next.partition_point(|x: &PathScore| x.score >= score);
                    if pos >= width {
                        continue;
                    }
                    let mut child = path;
                    child.score = score;
                    child.ids[i] = id;
                    next.insert(pos, child);
                    next.truncate(width);
                }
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
    ) -> Vec<(f32, String)> {
        let hist = lm.history(context);
        let mut pool = Vec::new();
        for path in predictions {
            let word = path.ids[..n]
                .iter()
                .map(|&id| self.labels[id])
                .collect::<String>();
            if pool.iter().any(|(_, s)| s == &word) {
                continue;
            }
            let prior = lm.score(hist, &word).1;
            // All candidates here consume exactly one key per character.
            // Let the desktop five-gram help resolve homophone ties without
            // the length penalty needed on the mixed-spelling lattice.
            pool.push((path.score + weight * prior, word));
        }
        pool
    }
}

// iOS uses a separate, digit-only model. Never load this asset on the
// ordinary spelling path or retain a user's input between queries.
pub(super) struct NineSource {
    path: PathBuf,
    model: OnceLock<Option<Nine>>,
}

struct Nine {
    encoder: Initials,
    allowed: [Vec<usize>; 8],
    orders: Vec<u8>,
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
        Ok(Self {
            encoder,
            allowed,
            orders,
        })
    }

    // Same base-8 index and UTF-16 list tag as Android. Floating-point
    // differences can change the beam: never apply its indices blindly.
    fn order(&self, keys: &str, scores: &[(f32, String)]) -> Option<u16> {
        if keys.len() > 6 || self.orders.is_empty() {
            return None;
        }
        let mut index = 0;
        for (i, b) in keys.bytes().enumerate() {
            index = index * 8 + (b - b'2') as usize + if i >= 3 { 512 } else { 0 };
        }
        let row = u32::from_be_bytes(self.orders[4 + 4 * index..][..4].try_into().ok()?);
        if row == 0 {
            return None;
        }
        let mut hash = 1u32;
        for (_, s) in scores {
            let h = s
                .encode_utf16()
                .fold(0u32, |h, c| h.wrapping_mul(31).wrapping_add(c as u32));
            hash = hash.wrapping_mul(31).wrapping_add(h);
        }
        ((hash ^ (hash >> 16)) as u16 == (row >> 16) as u16).then_some(row as u16)
    }
}

fn nine_abbreviation(keys: &str, syllables: &[String]) -> bool {
    if !(3..=MAX).contains(&keys.len())
        || !keys.bytes().all(|b| (b'2'..=b'9').contains(&b))
        || keys.bytes().all(|b| b == keys.as_bytes()[0])
    {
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

impl NineSource {
    #[cfg(test)]
    pub(super) fn attempted(&self) -> bool {
        self.model.get().is_some()
    }

    pub(super) fn new(dir: &Path) -> Self {
        Self {
            path: dir.join("nine-initials.bin"),
            model: OnceLock::new(),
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
        trie: &Trie,
        lm: &Model,
        context: &str,
        keys: &str,
        head: Option<&Choice>,
        words: Option<(&Words, &mut Prefixes)>,
    ) -> Option<(usize, Vec<String>)> {
        // The digit model has seen no context. It needs the word model there.
        if !context.is_empty() && words.is_none() {
            return None;
        }
        let m = head.map(|c| c.text.chars().count()).unwrap_or(0);
        let mixed = m > 0 && m < keys.len();
        let dense = mixed && m * 2 <= keys.len();
        if !nine_abbreviation(keys, &trie.digits) {
            return None;
        }
        // In the native T9 lattice only the final syllable can be
        // unfinished. Protect fluent, full-span paths that use more
        // keys than characters, including when the last key is an initial.
        let fluent = m >= 3
            && keys.len() >= m + 2
            && head.is_some_and(|c| {
                c.consumed == keys.len() && lm.score(lm.history(""), &c.text).1 >= -5. * m as f32
            });
        if fluent && (keys.len() < 7 || dense || !context.is_empty()) {
            return None;
        }
        let model = self
            .model
            .get_or_init(|| Nine::load(&self.path, trie).ok())
            .as_ref()?;
        let odds = Nine::odds(&model.orders, keys);
        let calibrated = context.is_empty() && model.orders.len() > Nine::SIZE;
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
        let digits = keys.bytes().map(|v| (v - b'2') as usize);
        let ids = digits.clone().map(|v| VOCAB + v).collect::<Vec<_>>();
        let allowed = digits
            .map(|v| model.allowed[v].as_slice())
            .collect::<Vec<_>>();
        let short = keys.len() <= 6;
        let paths = model.encoder.search(
            &ids,
            &allowed,
            Vec::new(),
            if short { 16 } else { 24 },
            None,
        );
        let scores = model.encoder.score(
            paths,
            keys.len(),
            lm,
            context,
            if short { 0.15 } else { 0.35 },
        );
        let order = if context.is_empty() {
            model.order(keys, &scores)
        } else {
            None
        };
        let mut ranked = scores
            .into_iter()
            .enumerate()
            .filter(|(_, (_, text))| crate::review::safe_han(text, MAX))
            .collect::<Vec<_>>();
        ranked.sort_by(|(_, a), (_, b)| b.0.total_cmp(&a.0));
        let evidence = ranked.first()?.1 .0;
        if let Some(words) = words.filter(|_| order.is_none()) {
            let mut pool: Vec<_> = ranked.drain(..).map(|(_, p)| p).collect();
            rank_words(words, lm, context, &mut pool, 12, 0.);
            ranked.extend(pool.into_iter().enumerate());
        }
        if let Some(order) = order {
            let mut slot = 0;
            for j in 0..4 {
                let wanted = ((order >> (4 * j)) & 15) as usize;
                if let Some(i) = ranked
                    .iter()
                    .position(|(k, _)| *k == wanted)
                    .filter(|&i| i >= slot)
                {
                    ranked[slot..=i].rotate_right(1);
                    slot += 1;
                }
            }
        }
        // Native word scores already distinguish most homophones. Let a
        // much more frequent utterance break a tie inside the leading group
        // only when the digit model also favors an abbreviation.
        if calibrated && short && odds >= 1.25 {
            let usage = |i: usize| Nine::support(&model.orders, &ranked[i].1 .1);
            let floor = 5f32.max(usage(0) + 2.);
            // A large count for a stock reply (including repeated words)
            // must not erase a substantially stronger aligned sentence.
            let near = ranked[0].1 .0 - 0.5 * keys.len() as f32;
            if let Some(i) = (1..ranked.len().min(4))
                .filter(|&i| ranked[i].1 .0 >= near && usage(i) >= floor)
                .max_by(|&i, &j| usage(i).total_cmp(&usage(j)))
            {
                ranked[..=i].rotate_right(1);
            }
        }
        let threshold = if short { 1.75 } else { 2.85 };
        let common =
            calibrated && odds >= 1.75 && Nine::support(&model.orders, &ranked[0].1 .1) >= 4.5;
        // A one-character prefix is weak evidence against an aligned
        // sentence. A complete mixed reading still needs a strong margin.
        let certain =
            long && (partial || !dense && odds >= 1.5) && evidence >= -1.5 * keys.len() as f32;
        let pos = if certain {
            0
        } else if fluent || calibrated && cautious {
            1
        } else if cautious {
            3
        } else {
            usize::from(!common && head.is_some() && evidence < -threshold * keys.len() as f32)
        };
        let count = if fluent || calibrated && cautious {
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
        let items = ranked
            .into_iter()
            .take(count)
            .map(|(_, (_, text))| text)
            .collect();
        Some((pos, items))
    }
}

#[cfg(test)]
mod tests {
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
