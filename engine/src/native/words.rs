//! Word predictions from the Mandarin PLQ3 model in prediction/daily-zh.bin.
use super::data::{invalid, read_blob};
use super::network::{Transformer, DIM, WINDOW};
use std::collections::HashMap;
use std::io;
use std::path::Path;

const VOCAB: usize = 16384;

/// A single process may host multiple clients. All scratch storage and input
/// IDs live on the caller's side of this immutable model.
pub(super) struct Words {
    ids: HashMap<String, usize>,
    labels: Vec<String>,
    codes: Vec<String>,
    network: Transformer,
}

impl Words {
    pub(super) fn load(path: &Path) -> io::Result<Self> {
        let bytes = read_blob(path, 6_000_000)?;
        if !bytes.starts_with(b"PWW1") || bytes.len() < 8 {
            return Err(invalid("bad word model header"));
        }
        let n = u32::from_le_bytes(bytes[4..8].try_into().unwrap()) as usize;
        let (vocab, r) = bytes[8..]
            .split_at_checked(n)
            .ok_or_else(|| invalid("short word labels"))?;
        let mut labels = vec![String::new(); 2];
        let mut codes = vec![String::new(); 2];
        let mut ids = HashMap::with_capacity(VOCAB);
        for row in std::str::from_utf8(vocab)
            .map_err(|_| invalid("word labels"))?
            .lines()
        {
            let (label, code) = row
                .split_once('\t')
                .ok_or_else(|| invalid("word spelling"))?;
            if label.is_empty()
                || label.len() > 15
                || code.is_empty()
                || code.len() > 40
                || !code.bytes().all(|b| b.is_ascii_lowercase())
                || !label.chars().all(|c| ('一'..='鿿').contains(&c))
                || ids.insert(label.into(), labels.len()).is_some()
            {
                return Err(invalid("bad word labels"));
            }
            labels.push(label.into());
            codes.push(code.into());
        }
        if labels.len() != VOCAB {
            return Err(invalid("word label count"));
        }
        let network = Transformer::read(r, VOCAB, VOCAB - 2, 6)?;
        Ok(Self {
            ids,
            labels,
            codes,
            network,
        })
    }

    pub(super) fn spelling(&self, text: &str) -> &str {
        self.ids.get(text).map_or("", |&id| &self.codes[id])
    }

    fn input(&self, context: &str) -> Vec<f32> {
        let mut ids = Vec::with_capacity(WINDOW);
        for c in context.trim_end().chars().rev().take(WINDOW) {
            match c {
                '一'..='鿿' => ids.push(
                    self.ids
                        .get(c.encode_utf8(&mut [0; 4]))
                        .copied()
                        .unwrap_or(1),
                ),
                '，' | ',' | '、' | '：' | ':' => ids.push(1),
                ' ' | '\t' | '“' | '”' | '‘' | '’' | '「' | '」' | '『' | '』' | '《' | '》' =>
                    {}
                _ => break,
            }
        }
        if !ids.iter().any(|&id| id > 1) {
            return Vec::new();
        }
        ids.push(0); // beginning of sequence
        let mut x = Vec::with_capacity(ids.len() * DIM);
        let mut suffix = String::new();
        for &id in ids.iter().rev() {
            let mut term = id;
            if id < 2 {
                suffix.clear();
            } else {
                // All words in this vocabulary use 3-byte Han scalars.
                if suffix.len() == 15 {
                    suffix.drain(..3);
                }
                suffix.push_str(&self.labels[id]);
                for i in (0..suffix.len()).step_by(3) {
                    if let Some(&v) = self.ids.get(&suffix[i..]) {
                        term = v;
                        break;
                    }
                }
            }
            let mut ch = [0.; DIM];
            let mut word = [0.; DIM];
            self.network.embedding(id, &mut ch);
            self.network.embedding(term, &mut word);
            for j in 0..DIM {
                x.push((ch[j] + 0.35 * (word[j] - ch[j])) * (DIM as f32).sqrt());
            }
        }
        x
    }

    pub(super) fn next(&self, context: &str) -> Vec<(&str, f32)> {
        let x = self.input(context);
        if x.is_empty() {
            return vec![];
        }
        let start = x.len() / DIM - 1;
        let state = self.network.run(x, true, start);
        let logit = self.network.logits(state.as_slice().try_into().unwrap(), 2);
        let mut scores: Vec<_> = (2..VOCAB).map(|id| (id, logit(id - 2))).collect();
        let peak = scores
            .iter()
            .map(|&(_, s)| s)
            .fold(f32::NEG_INFINITY, f32::max);
        let z = scores.iter().map(|(_, s)| (s - peak).exp()).sum::<f32>();
        if !z.is_finite() || z == 0. {
            return vec![];
        }
        let order = |a: &(usize, f32), b: &(usize, f32)| b.1.total_cmp(&a.1).then(a.0.cmp(&b.0));
        scores.select_nth_unstable_by(32, order);
        scores.truncate(32);
        scores.sort_unstable_by(order);
        scores
            .into_iter()
            .map(|(id, s)| (self.labels[id].as_str(), (s - peak).exp() / z))
            .collect()
    }
}
