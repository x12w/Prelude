//! One character per key. PIN1 sees letter initials and up to eight visible
//! characters, P9N1 sees only digits and is used for an empty context.
use super::{
    data::{invalid, read_blob, Trie},
    model::Model,
    network::{Adapter, Projection, Quantized, Transformer, DIM},
    spelling::{Spelling, VOCAB},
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

impl Initials {
    pub(super) fn load(path: &Path, spelling: &Spelling) -> io::Result<Self> {
        Self::read(path, Some(spelling), false)
    }

    pub(super) fn compact(path: &Path) -> io::Result<Self> {
        Self::read(path, None, false)
    }

    fn read(path: &Path, spelling: Option<&Spelling>, nine: bool) -> io::Result<Self> {
        let compact = spelling.is_none();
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
            recent: Quantized::read(&mut r, VOCAB, HIDDEN)?,
            older: Quantized::read(&mut r, VOCAB, HIDDEN)?,
            choices: Quantized::read(&mut r, VOCAB, HIDDEN)?,
            condition: Projection::read(&mut r, HIDDEN, DIM, true, compact)?,
            net: Transformer::read_tiled(r, VOCAB + 26, VOCAB, 6, compact)?,
        })
    }

    pub(super) fn predict(
        &self,
        spelling: &Spelling,
        lm: &Model,
        context: &str,
        keys: &str,
        existing: &[Choice],
        prefixes: &[(String, f32)],
    ) -> Vec<String> {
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

impl Nine {
    // P9R2 stores four ranked indices per short code followed by one
    // signed log-odds vector per history (0..5 preceding digits).
    const ORDER_END: usize = 4 + 4 * (512 + 4096 + 32768 + 262144);
    const SUFFIX: usize = 1 << 15;
    const FIRST: usize = (Self::SUFFIX - 1) / 7;
    const HISTORIES: usize = Self::FIRST + Self::SUFFIX;
    const SIZE: usize = Self::ORDER_END + Self::HISTORIES * 9;

    fn odds(table: &[u8], keys: &str) -> f32 {
        if table.len() != Self::SIZE {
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
        let orders = read_blob(&path.with_file_name("nine-order.bin"), Self::SIZE)
            .ok()
            .filter(|b| b.len() == Self::SIZE && b.starts_with(b"P9R2"))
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

    pub(super) fn predict(
        &self,
        trie: &Trie,
        lm: &Model,
        keys: &str,
        head: Option<&Choice>,
    ) -> Option<(usize, Vec<String>)> {
        let m = head.map(|c| c.text.chars().count()).unwrap_or(0);
        let mixed = m > 0 && m < keys.len();
        let dense = mixed && m * 2 <= keys.len();
        if !nine_abbreviation(keys, &trie.digits) {
            return None;
        }
        // In the native T9 lattice only the final syllable can be
        // unfinished. Protect fluent, full-span paths that use more
        // keys than characters, including when the last key is an initial.
        if m >= 3
            && keys.len() >= m + 2
            && head.is_some_and(|c| {
                c.consumed == keys.len() && lm.score(lm.history(""), &c.text).1 >= -5. * m as f32
            })
        {
            return None;
        }
        let model = self
            .model
            .get_or_init(|| Nine::load(&self.path, trie).ok())
            .as_ref()?;
        let odds = Nine::odds(&model.orders, keys);
        if head.is_none() && keys.len() > 6 && !model.orders.is_empty() && odds < 0. {
            return None;
        }
        if mixed && (odds < 0. || dense && odds < 1.25) {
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
        let scores =
            model
                .encoder
                .score(paths, keys.len(), lm, "", if short { 0.15 } else { 0.35 });
        let order = model.order(keys, &scores);
        let mut ranked = scores
            .into_iter()
            .enumerate()
            .filter(|(_, (_, text))| crate::review::safe_han(text, MAX))
            .collect::<Vec<_>>();
        ranked.sort_by(|(_, a), (_, b)| b.0.total_cmp(&a.0));
        let evidence = ranked.first()?.1 .0;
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
        let threshold = if short { 1.75 } else { 2.85 };
        let pos = if cautious {
            3
        } else {
            usize::from(head.is_some() && evidence < -threshold * keys.len() as f32)
        };
        let count = if cautious {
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
