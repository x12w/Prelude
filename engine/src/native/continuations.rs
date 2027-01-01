//! Optional PLG1 continuation model. Same GRU gate order, label set and
//! quantized tensors as Android, without a graph interpreter or editor cache.
use super::{
    data::{invalid, read_blob, Trie},
    dialogue::crc32,
    network::{Projection, Quantized},
};
use std::{
    collections::HashSet,
    io,
    path::{Path, PathBuf},
    sync::OnceLock,
};
const SIZE: usize = 12288;
const DIM: usize = 96;
const STATE: usize = 192;
const GATES: usize = 3 * STATE;
const WINDOW: usize = 16;

pub(super) struct Source {
    path: PathBuf,
    model: OnceLock<Option<Continuations>>,
    sounds: OnceLock<Vec<u16>>,
}

impl Source {
    pub(super) fn prepare(&self) -> io::Result<()> {
        let model = super::data::optional(&self.path, true, Continuations::load)?;
        let _ = self.model.set(model);
        Ok(())
    }

    pub(super) fn new(path: PathBuf) -> Self {
        Self {
            path,
            model: OnceLock::new(),
            sounds: OnceLock::new(),
        }
    }

    // A tap-only suggestion needs a real spelling hint. Use the best
    // reading of each character if a complete dictionary entry is missing.
    pub(super) fn hint(&self, trie: &Trie, text: &str, nine: bool) -> Option<String> {
        let ids = self.sounds.get_or_init(|| {
            let mut best = vec![f32::NEG_INFINITY; 0xa000 - 0x4e00];
            let mut ids = vec![u16::MAX; best.len()];
            for (node, id) in trie.children(0) {
                for (word, value) in trie.words(node) {
                    let Some(ch) = word.chars().next() else {
                        continue;
                    };
                    if word.len() != 3 || !('一'..='鿿').contains(&ch) {
                        continue;
                    }
                    let i = ch as usize - 0x4e00;
                    if value > best[i] {
                        best[i] = value;
                        ids[i] = id;
                    }
                }
            }
            ids
        });
        let table = if nine { &trie.digits } else { &trie.syllables };
        let mut hint = String::new();
        for ch in text.chars() {
            let i = (ch as usize).checked_sub(0x4e00)?;
            let id = *ids.get(i)?;
            hint.push_str(table.get(id as usize)?);
        }
        Some(hint)
    }

    pub(super) fn next(&self, text: &str) -> Vec<(&str, f32)> {
        let len = text
            .chars()
            .rev()
            .take(WINDOW)
            .take_while(|c| ('一'..='鿿').contains(c))
            .count();
        if len < 2
            || !crate::review::eligible(&text[text.len() - len * 3..])
            || crate::review::sensitive(text)
        {
            return Vec::new();
        }
        self.model
            .get_or_init(|| Continuations::load(&self.path).ok())
            .as_ref()
            .map(|m| m.predict(&text[text.len() - len * 3..]))
            .unwrap_or_default()
    }
}

struct Continuations {
    words: Vec<String>,
    ids: Vec<u16>,
    emb: Quantized,
    input: Projection,
    recurrent: Projection,
    output: Projection,
    norm: Vec<f32>,
    shift: Vec<f32>,
    bias: Vec<f32>,
}

fn take<'a>(r: &mut &'a [u8], n: usize) -> io::Result<&'a [u8]> {
    let (first, rest) = r.split_at_checked(n).ok_or_else(|| invalid("short PDC1"))?;
    *r = rest;
    Ok(first)
}
fn number(r: &mut &[u8]) -> io::Result<u32> {
    Ok(u32::from_be_bytes(take(r, 4)?.try_into().unwrap()))
}
fn vector(r: &mut &[u8], n: usize) -> io::Result<Vec<f32>> {
    let values: Vec<_> = take(r, n * 4)?
        .as_chunks::<4>()
        .0
        .iter()
        .map(|&v| f32::from_be_bytes(v))
        .collect();
    if !values.iter().all(|v| v.abs() < 64.) {
        return Err(invalid("bad PLG1 vector"));
    }
    Ok(values)
}
fn matrix(r: &mut &[u8], rows: usize, cols: usize) -> io::Result<Quantized> {
    let scales = vector(r, rows)?;
    if !scales.iter().all(|v| *v > 0. && *v < 0.25) {
        return Err(invalid("bad PLG1 scales"));
    }
    Ok(Quantized::from_bytes(take(r, rows * cols)?, scales))
}

impl Continuations {
    fn load(path: &Path) -> io::Result<Self> {
        let data = read_blob(path, 2 << 20)?;
        let r = &mut data.as_slice();
        if take(r, 4)? != b"PDC1" || number(r)? != crc32(r) {
            return Err(invalid("bad PDC1 header"));
        }
        let size = number(r)? as usize;
        if !((SIZE - 2) * 4..=(SIZE - 2) * 13).contains(&size) {
            return Err(invalid("bad PDC1 label size"));
        }
        let labels = std::str::from_utf8(take(r, size)?).map_err(|_| invalid("bad PDC1 labels"))?;
        let mut words = Vec::with_capacity(SIZE - 2);
        let mut ids = vec![1u16; 0xa000 - 0x4e00];
        let mut known = HashSet::new();
        for (i, w) in labels.split_terminator('\n').enumerate() {
            if i >= SIZE - 2
                || w.is_empty()
                || w.len() > 12
                || !w.chars().all(|c| ('一'..='鿿').contains(&c))
                || w.len() > 3 && !crate::review::eligible(w)
                || !known.insert(w)
            {
                return Err(invalid("invalid PDC1 label"));
            }
            if w.len() == 3 {
                ids[w.chars().next().unwrap() as usize - 0x4e00] = (i + 2) as u16;
            }
            words.push(w.to_owned());
        }
        if words.len() != SIZE - 2 || !labels.ends_with('\n') || take(r, 4)? != b"PLG1" {
            return Err(invalid("missing PLG1"));
        }
        for dim in [SIZE, DIM, STATE, WINDOW, 0] {
            if number(r)? as usize != dim {
                return Err(invalid("bad PLG1 dimensions"));
            }
        }
        let emb = matrix(r, SIZE, DIM)?;
        let input = matrix(r, GATES, DIM)?;
        let recurrent = matrix(r, GATES, STATE)?;
        let input = Projection::from_weights(input, vector(r, GATES)?, false);
        let recurrent = Projection::from_weights(recurrent, vector(r, GATES)?, false);
        let output = Projection::from_weights(matrix(r, DIM, STATE)?, vector(r, DIM)?, false);
        let norm = vector(r, DIM)?;
        let shift = vector(r, DIM)?;
        let bias = vector(r, SIZE - 2)?;
        if !r.is_empty() {
            return Err(invalid("extra PLG1 bytes"));
        }
        Ok(Self {
            words,
            ids,
            emb,
            input,
            recurrent,
            output,
            norm,
            shift,
            bias,
        })
    }

    fn predict(&self, text: &str) -> Vec<(&str, f32)> {
        let mut x = Vec::with_capacity(DIM * (WINDOW + 1));
        let ids = text.chars().map(|c| self.ids[c as usize - 0x4e00] as usize);
        if ids.clone().next_back() == Some(1) {
            return Vec::new();
        }
        for id in std::iter::once(0).chain(ids) {
            let mut e = [0.; DIM];
            self.emb.row(id, &mut e);
            x.extend(e);
        }
        let mut pre = vec![0.; x.len() / DIM * GATES];
        self.input.run(&x, &mut pre);
        let mut h = [0.; STATE];
        let mut r = [0.; GATES];
        for row in pre.as_chunks::<GATES>().0 {
            self.recurrent.run(&h, &mut r);
            for i in 0..STATE {
                let j = i + STATE;
                let k = j + STATE;
                let reset = 1. / (1. + (-row[i] - r[i]).exp());
                let update = 1. / (1. + (-row[j] - r[j]).exp());
                let new = (row[k] + reset * r[k]).tanh();
                h[i] = new + update * (h[i] - new);
            }
        }
        let mut y = [0.; DIM];
        self.output.run(&h, &mut y);
        let mean = y.iter().sum::<f32>() / DIM as f32;
        let variance = y.iter().map(|&v| (v - mean) * (v - mean)).sum::<f32>() / DIM as f32;
        let inv = (variance + 1e-5).sqrt().recip();
        for (i, v) in y.iter_mut().enumerate() {
            *v = (*v - mean) * inv * self.norm[i] + self.shift[i];
        }
        let logit = self.emb.logits(&y, 2, &self.bias);
        let mut scores: Vec<_> = (0..SIZE - 2).map(|id| (id, logit(id))).collect();
        let peak = scores
            .iter()
            .map(|&(_, v)| v)
            .fold(f32::NEG_INFINITY, f32::max);
        let z = scores.iter().map(|&(_, v)| (v - peak).exp()).sum::<f32>();
        if !z.is_finite() || z == 0. {
            return Vec::new();
        }
        let order = |a: &(usize, f32), b: &(usize, f32)| b.1.total_cmp(&a.1).then(a.0.cmp(&b.0));
        scores.select_nth_unstable_by(16, order);
        scores.truncate(16);
        scores.sort_unstable_by(order);
        scores
            .into_iter()
            .map(|(id, v)| (self.words[id].as_str(), (v - peak).exp() / z))
            .collect()
    }
}
