//! Bidirectional desktop keystroke model. Each letter can either begin a Han
//! character or continue the previous syllable. The trie still enforces the
//! actual readings and all user-supplied boundaries.
use super::data::{invalid, read_blob, Trie};
use super::model::{History, Model};
use super::network::{Transformer, DIM, WINDOW};
use std::{io, path::Path};

pub(super) const VOCAB: usize = 4096;
pub(super) struct Spelling {
    ids: Vec<u16>,
    prior: Vec<f32>,
    pub(super) compact: bool,
    network: Transformer,
    pub(super) initials: [Vec<usize>; 26],
}
pub(super) struct Scores<'a> {
    model: &'a Spelling,
    positions: Vec<f32>,
}

impl Spelling {
    pub(super) fn load(path: &Path, trie: &Trie, lm: &Model, compact: bool) -> io::Result<Self> {
        let bytes = read_blob(path, 2_400_000)?;
        if !bytes.starts_with(b"PSP1") || bytes.len() < 4 + (VOCAB - 1) * 2 {
            return Err(invalid("bad spelling model header"));
        }
        let (labels, r) = bytes[4..].split_at((VOCAB - 1) * 2);
        let mut ids = vec![0u16; 0xa000 - 0x4e00];
        let mut prior = vec![0.; VOCAB];
        for (i, word) in labels.as_chunks::<2>().0.iter().enumerate() {
            let c = u16::from_le_bytes(*word) as usize;
            if !(0x4e00..0xa000).contains(&c) || ids[c - 0x4e00] != 0 {
                return Err(invalid("bad spelling label"));
            }
            ids[c - 0x4e00] = i as u16 + 1;
            // The language model already includes character frequency.
            // Remove most of the same prior from the keystroke evidence,
            // centered near the typical character cost of seven nats.
            let ch = char::from_u32(c as u32).unwrap();
            let (_, logp) = lm.score(History::default(), ch.encode_utf8(&mut [0; 4]));
            prior[i + 1] = 0.72 * (-logp - 7.);
        }
        let mut initials: [Vec<usize>; 26] = std::array::from_fn(|_| Vec::new());
        for (child, sy) in trie.children(0) {
            let first = trie.syllables[sy as usize].as_bytes()[0] - b'a';
            for (word, _) in trie.words(child) {
                let ch = word.chars().next().unwrap() as usize;
                if let Some(&id) = ids.get(ch.wrapping_sub(0x4e00)).filter(|&&id| id != 0) {
                    initials[first as usize].push(id as usize);
                }
            }
        }
        for list in &mut initials {
            list.sort_unstable();
            list.dedup();
        }
        Ok(Self {
            ids,
            prior,
            initials,
            compact,
            network: Transformer::read_tiled(r, VOCAB + 26, VOCAB, 4, compact)?,
        })
    }

    pub(super) fn id(&self, ch: char) -> usize {
        self.ids
            .get((ch as usize).wrapping_sub(0x4e00))
            .copied()
            .unwrap_or(0) as usize
    }

    pub(super) fn scores(&self, context: &str, keys: &str) -> Scores<'_> {
        let mut ids = context
            .trim_end()
            .chars()
            .rev()
            .take(8.min(WINDOW - keys.len()))
            .map(|ch| self.id(ch))
            .take_while(|&id| id != 0)
            .collect::<Vec<_>>();
        ids.reverse();
        let start = ids.len();
        ids.extend(keys.bytes().map(|c| VOCAB + (c - b'a') as usize));
        let mut x = Vec::with_capacity(ids.len() * DIM);
        for id in ids {
            let mut vector = [0.; DIM];
            self.network.embedding(id, &mut vector);
            x.extend(vector.map(|v| v * (DIM as f32).sqrt()));
        }
        let states = self.network.run(x, false, start);
        let mut positions = vec![f32::NEG_INFINITY; keys.len() * VOCAB];
        for ((state, row), letter) in states
            .as_chunks::<DIM>()
            .0
            .iter()
            .zip(positions.chunks_mut(VOCAB))
            .zip(keys.bytes())
        {
            // The next Han character must have a reading starting with this
            // key. Project just those rows plus the continuation label.
            let candidates = &self.initials[(letter - b'a') as usize];
            let logit = self.network.logits(state, 0);
            let blank = logit(0);
            let mut peak = blank;
            for &id in candidates {
                row[id] = logit(id);
                peak = peak.max(row[id]);
            }
            // The score of an all-continuation path is common to every
            // interpretation of these keys. Bound the bonus for a boundary.
            let reference = blank.max(peak - 8.);
            for &id in candidates {
                row[id] = (row[id] - reference).max(-12.) + self.prior[id];
            }
            row[0] = peak - reference - 6.;
        }
        Scores {
            model: self,
            positions,
        }
    }
}

impl Scores<'_> {
    pub(super) fn score(&self, mut starts: u64, word: &str) -> f32 {
        let mut score = 0.;
        for ch in word.chars() {
            if starts == 0 {
                break;
            }
            let pos = starts.trailing_zeros() as usize;
            let v = self.positions[pos * VOCAB + self.model.id(ch)];
            score += if v.is_finite() {
                v
            } else {
                self.positions[pos * VOCAB]
            };
            starts &= starts - 1;
        }
        score
    }
}
