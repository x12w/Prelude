//! Cold T9 priors for reply generation (P9C1/P9C2) and full paths (P9G1).
//! Only the reply index refers to the active word-model vocabulary.
use super::{
    data::{invalid, read_blob, Trie},
    dialogue::crc32,
    words::Words,
};
use std::{io, path::Path};

const STRIDE: usize = 19;
const LIMIT: usize = 130_000;
// round(16 * log(1 + 6)), the minimum weight of a standalone
// clause that may influence the leading candidates.
const ESTABLISHED: u8 = 31;
type Record = [u8; STRIDE];

pub(super) struct Phrases {
    data: Vec<u8>,
    masks: Vec<u8>,
}

pub(super) struct Reply {
    pub text: String,
    pub weight: i32,
    pub joined: bool,
}

fn number(data: &[u8]) -> u32 {
    u32::from_be_bytes(data[..4].try_into().unwrap())
}

fn key(keys: &str) -> u32 {
    keys.bytes().fold(1, |h, d| (h << 3) + u32::from(d - b'2'))
}

fn tokens(row: &Record) -> impl Iterator<Item = usize> + '_ {
    row[7..]
        .as_chunks::<2>()
        .0
        .iter()
        .map(|v| u16::from_be_bytes(*v) as usize)
}

// Expand once on load. Queries retain direct indexed access, with
// identical ordering and padding checks for both versions.
fn decode(mut bytes: Vec<u8>, tag: u32) -> Option<Vec<u8>> {
    if bytes.len() < 16 {
        return None;
    }
    let count = number(&bytes[4..]) as usize;
    if !(1..=LIMIT).contains(&count) {
        return None;
    }
    let offset = match &bytes[..4] {
        b"P9C1" if bytes.len() == 16 + count * STRIDE => 12,
        b"P9C2"
            if bytes.len() >= 20 + count * 9
                && bytes.len() <= 20 + count * STRIDE
                && number(&bytes[12..]) as usize == bytes.len() - 16 =>
        {
            16
        }
        _ => return None,
    };
    if number(&bytes[offset..]) != tag || number(&bytes[8..]) != crc32(&bytes[offset..]) {
        return None;
    }
    if offset == 16 {
        let mut src = &bytes[20..];
        let mut data = vec![0; count * STRIDE];
        for row in data.as_chunks_mut::<STRIDE>().0 {
            row[..7].copy_from_slice(src.get(..7)?);
            src = &src[7..];
            let mut end = false;
            for token in row[7..].as_chunks_mut::<2>().0 {
                token.copy_from_slice(src.get(..2)?);
                src = &src[2..];
                end = token[0] & 0x80 != 0;
                token[0] &= 0x7f;
                if *token == [0, 0] {
                    return None;
                }
                if end {
                    break;
                }
            }
            if !end {
                return None;
            }
        }
        if !src.is_empty() {
            return None;
        }
        bytes = data;
    } else {
        bytes.drain(..16);
    }
    valid_rows(&bytes).then_some(bytes)
}

fn valid_rows(bytes: &[u8]) -> bool {
    let (rows, rest) = bytes.as_chunks::<STRIDE>();
    rest.is_empty()
        && rows.iter().enumerate().all(|(i, row)| {
            let code = number(row);
            let mut padding = false;
            matches!(
                code.checked_ilog2(),
                Some(6 | 9 | 12 | 15 | 18 | 21 | 24 | 27 | 30)
            ) && (row[4] | row[5] | row[6]) != 0
                && (code >= (1 << 9) || row[4] == 0)
                && (i == 0
                    || number(&rows[i - 1]) < code
                    || number(&rows[i - 1]) == code && rows[i - 1][4] >= row[4])
                && (i < 13 || number(&rows[i - 13]) != code)
                && tokens(row).enumerate().all(|(j, id)| {
                    if j > 0 && id == 0 {
                        padding = true;
                        true
                    } else {
                        !padding && (2..16384).contains(&id)
                    }
                })
        })
}

impl Phrases {
    pub fn load(path: &Path, trie: &Trie, words: &Words) -> io::Result<Self> {
        let data = decode(read_blob(path, 20 + LIMIT * STRIDE)?, words.vocabulary_tag)
            .ok_or_else(|| invalid("bad T9 clause priors"))?;
        let mut masks = vec![0u8; 0xa000 - 0x4e00];
        for (child, sy) in trie.children(0) {
            let bit = 1 << (trie.digits[sy as usize].as_bytes()[0] - b'2');
            for (word, _) in trie.words(child) {
                let mut chars = word.chars();
                if let (Some(ch), None) = (chars.next(), chars.next()) {
                    if let Some(m) = masks.get_mut((ch as usize).wrapping_sub(0x4e00)) {
                        *m |= bit;
                    }
                }
            }
        }
        Ok(Self { data, masks })
    }

    fn records(&self, input: &str) -> &[Record] {
        if !(2..=10).contains(&input.len()) {
            return &[];
        }
        let code = key(input);
        let rows = self.data.as_chunks::<STRIDE>().0;
        let start = rows.partition_point(|row| number(row) < code);
        let n = rows[start..]
            .iter()
            .take_while(|row| number(*row) == code)
            .count();
        &rows[start..start + n]
    }

    fn text(&self, row: &Record, words: &Words) -> String {
        tokens(row)
            .take_while(|&id| id != 0)
            .map(|id| words.label(id))
            .collect()
    }

    fn accepts(&self, text: &str, keys: &str) -> bool {
        text.len() == 3 * keys.len()
            && crate::review::eligible(text)
            && text
                .chars()
                .zip(keys.bytes())
                .all(|(ch, d)| self.masks[ch as usize - 0x4e00] & (1 << (d - b'2')) != 0)
    }

    // Counts use 16 * log(1 + count). Require independent evidence at
    // both ends, a strong ending and a gap of at least 1.5 natural logs.
    pub(super) fn common_ending(&self, keys: &str, words: &Words, old: &str, new: &str) -> bool {
        let mut prior = 0;
        let mut ending = 0;
        for row in self.records(keys) {
            let matches = |text: &str| {
                let mut rest = text;
                for id in tokens(row).take_while(|&id| id != 0) {
                    let Some(suffix) = rest.strip_prefix(words.label(id)) else {
                        return false;
                    };
                    rest = suffix;
                }
                rest.is_empty()
            };
            if row[5] > 0 && row[6] >= 96 && matches(new) {
                ending = row[6];
            } else if matches(old) {
                prior = row[5].max(row[6]);
                if row[4] >= ESTABLISHED {
                    prior = prior.max(row[4]);
                }
            }
        }
        ending >= prior.saturating_add(24)
    }

    pub(super) fn fallback(&self, keys: &str, words: &Words) -> Option<String> {
        let row = self
            .records(keys)
            .first()
            .filter(|r| (1..ESTABLISHED).contains(&r[4]))?;
        let text = self.text(row, words);
        self.accepts(&text, keys).then_some(text)
    }

    pub fn replies(&self, keys: &str, words: &Words, join: bool) -> Vec<Reply> {
        let mut out = Vec::new();
        for row in self
            .records(keys)
            .iter()
            .take_while(|r| r[4] >= ESTABLISHED)
            .take(5)
        {
            let text = self.text(row, words);
            if self.accepts(&text, keys) {
                out.push(Reply {
                    text,
                    weight: row[4].into(),
                    joined: false,
                });
            }
        }
        if !join || !(7..=16).contains(&keys.len()) || out.len() >= 3 {
            return out;
        }
        // Combine only phrases that actually agree on 1..3 Han characters,
        // never just on the same numeric key. Both sides add at least two.
        let from = out.len();
        for left in 3..=9.min(keys.len() - 2) {
            let starts = self.records(&keys[..left]);
            if !starts.iter().any(|r| r[5] != 0) {
                continue;
            }
            for overlap in 1..=3.min(left - 2) {
                let right = left - overlap;
                let ends = self.records(&keys[right..]);
                if !ends.iter().any(|r| r[6] != 0) {
                    continue;
                }
                for a in starts.iter().filter(|r| r[5] != 0) {
                    let prefix = self.text(a, words);
                    if prefix.len() != 3 * left {
                        continue;
                    }
                    for b in ends.iter().filter(|r| r[6] != 0) {
                        let suffix = self.text(b, words);
                        let Some(rest) = suffix.strip_prefix(&prefix[3 * right..]) else {
                            continue;
                        };
                        let text = format!("{prefix}{rest}");
                        if !self.accepts(&text, keys) || out[..from].iter().any(|x| x.text == text)
                        {
                            continue;
                        }
                        let weight = i32::from(a[5]) + i32::from(b[6]) + 30 * overlap as i32;
                        if let Some(x) = out[from..].iter_mut().find(|x| x.text == text) {
                            x.weight = x.weight.max(weight);
                        } else {
                            out.push(Reply {
                                text,
                                weight,
                                joined: true,
                            });
                        }
                    }
                }
            }
        }
        out[from..].sort_by_key(|x| std::cmp::Reverse(x.weight));
        out.truncate(from + 2);
        out
    }
}

// Four-character evidence for ambiguous, fully spelled T9 paths. Unlike the
// reply index, this only compares texts that are already on the lexical beam.
pub(super) struct Spans(Vec<u8>);

impl Spans {
    pub(super) fn load(path: &Path) -> io::Result<Self> {
        Self::parse(read_blob(path, 12 + 8192 * 8)?)
    }

    fn parse(bytes: Vec<u8>) -> io::Result<Self> {
        if bytes.len() < 20 || !bytes.starts_with(b"P9G1") {
            return Err(invalid("bad T9 span header"));
        }
        let (rows, tail) = bytes[12..].as_chunks::<8>();
        if !tail.is_empty()
            || rows.len() > 8192
            || number(&bytes[4..]) as usize != rows.len()
            || number(&bytes[8..]) != crc32(&bytes[12..])
            || rows.iter().any(|v| v[7] == 0)
            || rows.windows(2).any(|pair| pair[0][..7] >= pair[1][..7])
        {
            return Err(invalid("bad T9 span data"));
        }
        Ok(Self(bytes))
    }

    pub(super) fn evidence(&self, text: &str) -> f32 {
        let rows = self.0[12..].as_chunks::<8>().0;
        // Word paths consist solely of three-byte Han characters. A new
        // four-character window is independent of the previous one.
        let mut total = 0u32;
        for i in (12..=text.len()).step_by(3) {
            let Some(part) = text.get(i - 12..i) else {
                return 0.;
            };
            let hash = part.chars().fold(0xcbf29ce484222325u64, |h, c| {
                (h ^ c as u64).wrapping_mul(0x100000001b3)
            });
            let key = hash.to_be_bytes();
            if let Ok(at) = rows.binary_search_by(|row| row[..7].cmp(&key[..7])) {
                total += u32::from(rows[at][7]);
            }
        }
        total as f32 / 16.
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn four_character_evidence_requires_intact_unique_rows() {
        let build = |records: &[u64]| {
            let payload: Vec<_> = records.iter().flat_map(|x| x.to_be_bytes()).collect();
            let mut bytes = b"P9G1".to_vec();
            bytes.extend((records.len() as u32).to_be_bytes());
            bytes.extend(crc32(&payload).to_be_bytes());
            bytes.extend(payload);
            bytes
        };
        // Two adjacent windows share three characters.
        let a = 0x0420_5639_73cf_e510;
        let b = 0x92f5_7b96_74ca_e318;
        let good = build(&[a, b]);
        let db = Spans::parse(good.clone()).unwrap();
        assert_eq!(db.evidence("附近有"), 0.);
        assert_eq!(db.evidence("附近有没"), 1.);
        assert_eq!(db.evidence("请问附近有没有"), 2.5);
        assert_eq!(db.evidence("附近有人"), 0.);
        for len in 0..good.len() {
            assert!(Spans::parse(good[..len].to_vec()).is_err());
        }
        for mut broken in [build(&[b, a]), build(&[a, a + 1]), build(&[a & !255])] {
            assert!(Spans::parse(broken.clone()).is_err());
            broken.extend([0]);
            assert!(Spans::parse(broken).is_err());
        }
        let mut changed = good;
        changed[13] ^= 1;
        assert!(Spans::parse(changed).is_err());
    }

    #[test]
    fn packed_clauses_restore_padding_and_require_a_final_token() {
        let build = |body: &[u8], count: u32| {
            let mut bytes = b"P9C2".to_vec();
            bytes.extend(count.to_be_bytes());
            bytes.extend(crc32(body).to_be_bytes());
            bytes.extend((body.len() as u32).to_be_bytes());
            bytes.extend(body);
            bytes
        };
        let mut row = [0; STRIDE];
        row[..4].copy_from_slice(&key("2234567").to_be_bytes());
        row[5] = 80;
        row[8] = 3;
        let mut body = 123u32.to_be_bytes().to_vec();
        body.extend(&row[..9]);
        body[11] |= 128;
        let mut full = row;
        full[9..].fill(7);
        body.extend(full);
        let last = body.len() - 2;
        body[last] |= 128;
        let ready = build(&body, 2);
        assert_eq!(decode(ready.clone(), 123).unwrap(), [row, full].concat());
        assert!(decode(ready, 456).is_none());
        for (pos, value) in [(11, 0), (11, 192), (12, 0), (last, 7), (last, 128)] {
            let mut bad = body.clone();
            bad[pos] = value;
            if pos == last && value == 128 {
                bad[pos + 1] = 0;
            }
            assert!(decode(build(&bad, 2), 123).is_none());
        }
        let mut bad = build(&body, 2);
        bad[8] ^= 1;
        assert!(decode(bad, 123).is_none());
        let mut bad = build(&body, 2);
        bad[15] ^= 1;
        assert!(decode(bad, 123).is_none());
        assert!(decode(build(&body[..last + 1], 2), 123).is_none());
        body.push(0);
        assert!(decode(build(&body, 2), 123).is_none());
        assert!(decode(build(&body, u32::MAX), 123).is_none());
    }

    #[test]
    fn clause_index_checks_vocabulary_order_weight_and_padding() {
        let valid = |bytes: &[u8], tag| decode(bytes.to_vec(), tag).is_some();
        let build = |rows: &[Record]| {
            let mut bytes = b"P9C1".to_vec();
            bytes.extend((rows.len() as u32).to_be_bytes());
            bytes.extend([0; 4]);
            bytes.extend(123u32.to_be_bytes());
            bytes.extend(rows.as_flattened());
            let sum = crc32(&bytes[12..]);
            bytes[8..12].copy_from_slice(&sum.to_be_bytes());
            bytes
        };
        let mut pair = [0; STRIDE];
        pair[..4].copy_from_slice(&key("29").to_be_bytes());
        pair[5] = 60;
        pair[8] = 2;
        let mut sentence = pair;
        sentence[..4].copy_from_slice(&key("297").to_be_bytes());
        sentence[4] = 32;
        sentence[10] = 3;
        let bytes = build(&[pair, sentence]);
        assert!(valid(&bytes, 123));
        assert!(!valid(&bytes, 124));
        assert!(!valid(&bytes[1..], 123));
        assert!(!valid(&build(&[sentence, pair]), 123));
        assert!(!valid(&build(&[sentence; 14]), 123));
        let mut bad = bytes;
        *bad.last_mut().unwrap() ^= 1;
        assert!(!valid(&bad, 123));
        pair[4] = 1; // A two-key prefix cannot be a standalone sentence.
        assert!(!valid(&build(&[pair]), 123));
        for (index, value) in [(7, 64), (8, 1), (8, 0), (14, 4)] {
            let mut bad = sentence;
            bad[index] = value;
            assert!(!valid(&build(&[bad]), 123));
        }
    }
}
