//! Aligned long abbreviations. The encoder sees only the letters and up
//! to eight characters of visible left context. The conditional prediction
//! head evaluates a small beam plus existing five-gram hypotheses.
use super::{
    data::{invalid, read_blob},
    model::Model,
    network::{Projection, Quantized, Transformer, DIM},
    spelling::{Spelling, VOCAB},
    Choice,
};
use std::{io, path::Path};

const MAX: usize = 24;
const HIDDEN: usize = 128;
const SHORT: usize = 24;
const BEAM: usize = 8;

pub(super) struct Initials {
    labels: Vec<char>,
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

impl Initials {
    pub(super) fn load(path: &Path, spelling: &Spelling) -> io::Result<Self> {
        let bytes = read_blob(path, 5_000_000)?;
        let Some(raw) = bytes.strip_prefix(b"PIN1") else {
            return Err(invalid("bad initials index"));
        };
        let (table, mut r) = raw
            .split_at_checked((VOCAB - 1) * 2)
            .ok_or_else(|| invalid("truncated initials index"))?;
        let mut labels = vec!['\0'];
        for word in table.as_chunks::<2>().0 {
            let ch = char::from_u32(u16::from_le_bytes(*word).into())
                .ok_or_else(|| invalid("invalid initial label"))?;
            if spelling.id(ch) != labels.len() {
                return Err(invalid("mismatched spelling and initials alphabets"));
            }
            labels.push(ch);
        }
        Ok(Self {
            labels,
            recent: Quantized::read(&mut r, VOCAB, HIDDEN)?,
            older: Quantized::read(&mut r, VOCAB, HIDDEN)?,
            choices: Quantized::read(&mut r, VOCAB, HIDDEN)?,
            condition: Projection::read(&mut r, HIDDEN, DIM, true)?,
            net: Transformer::read(r, VOCAB + 26, VOCAB, 6)?,
        })
    }

    fn states(&self, spelling: &Spelling, context: &str, keys: &str) -> Vec<f32> {
        let mut ids = context
            .trim_end()
            .chars()
            .rev()
            .take(8)
            .map(|ch| spelling.id(ch))
            .take_while(|&id| id != 0)
            .collect::<Vec<_>>();
        ids.reverse();
        let start = ids.len();
        ids.extend(keys.bytes().map(|b| VOCAB + (b - b'a') as usize));
        let mut input = Vec::with_capacity(ids.len() * DIM);
        for id in ids {
            let mut emb = [0.; DIM];
            self.net.embedding(id, &mut emb);
            input.extend(emb.map(|x| x * (DIM as f32).sqrt()));
        }
        self.net.aligned(input, start)
    }

    pub(super) fn predict(
        &self,
        spelling: &Spelling,
        lm: &Model,
        context: &str,
        keys: &str,
        existing: &[Choice],
    ) -> Vec<String> {
        if !accepts(keys) {
            return vec![];
        }
        let states = self.states(spelling, context, keys);
        let mut condition = vec![0.; HIDDEN * keys.len()];
        self.condition.run(&states, &mut condition);
        let n = keys.len();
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
        let mut seed_scores = [0.; 4];
        let mut beam = vec![PathScore::default()];
        let mut next = Vec::with_capacity(BEAM + 1);
        let mut options = Vec::new();
        // Transpose the shortlist once per key. Score all characters
        // together for every beam, preserving the feature addition order.
        let mut embeddings = vec![[0.; SHORT]; HIDDEN];
        for (i, (state, b)) in states
            .as_chunks::<DIM>()
            .0
            .iter()
            .zip(keys.bytes())
            .enumerate()
        {
            options.clear();
            let logit = self.net.logits(state, 0);
            for &id in &spelling.initials[(b - b'a') as usize] {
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
                    if pos >= BEAM {
                        continue;
                    }
                    let mut child = path;
                    child.score = score;
                    child.ids[i] = id;
                    next.insert(pos, child);
                    next.truncate(BEAM);
                }
            }
            for (path, &score) in seeds.iter_mut().zip(&seed_scores) {
                path.score = score;
            }
            std::mem::swap(&mut beam, &mut next);
        }
        let hist = lm.history(context);
        let mut pool = Vec::new();
        for path in beam.iter().chain(&seeds) {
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
            pool.push((path.score + 0.65 * prior, word));
        }
        pool.sort_by(|a, b| b.0.total_cmp(&a.0));
        pool.into_iter().take(3).map(|(_, word)| word).collect()
    }
}

#[cfg(test)]
mod tests {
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
