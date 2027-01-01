//! Word vocabulary (PXT1 and PXT2) with a secondary index for short input. No word, prefix or user entry is
//! added to the search lattice. Only a matching bucket is materialized.
use crate::{
    binary::{crc32, invalid, read_file},
    keys::{digit, t9},
};
use std::{fs::File, io, path::Path};
#[cfg(not(unix))]
use std::{
    io::{Read, Seek, SeekFrom},
    sync::Mutex,
};

#[path = "embedded.rs"]
mod embedded;
#[path = "initial.rs"]
pub mod initial;
#[path = "preference.rs"]
mod preference;
pub use preference::{Fluency, Head};
#[path = "ranking.rs"]
mod ranking;
use ranking::{initial_base, initial_priority};
#[path = "terms.rs"]
pub mod terms;

const BUCKETS: usize = 65536;
// Each reference points into the same validated record pool. The
// upper byte is a quick letter check to avoid extra reads on iOS.
const PAIR_BASE: usize = 1 << 15;
const PAIR_BUCKETS: usize = 1 << 12;
const SHORT_BUCKETS: usize = PAIR_BASE + PAIR_BUCKETS;
const ADDRESS: u32 = 0x00ff_ffff;
const BLOCK: usize = 4096;
const MAX_BYTES: usize = (12 << 20) - 12;
// PXT2 stores twelve shared association coordinates and two positional
// biases per character. The old vocabulary has no vectors.
const FEATURES: usize = 12;
type Features = [i16; FEATURES + 2];
const COMPONENTS: usize = 10;
const KNOWN: u8 = 16;
const SUPPORTED: u8 = 32;
const NOMINAL: u8 = 64;
const TOPIC: u8 = 128;

pub struct ExactWords {
    association: Vec<[i8; FEATURES + 2]>,
    register: Vec<i8>,
    sounds: Vec<[String; 2]>,
    pairs: Vec<(char, u16)>,
    pair_mask: usize,
    continuations: Vec<u32>,
    offsets: Vec<u32>,
    records: Records,
    initial_offsets: Vec<u32>,
    initials: Vec<u32>,
    openings: Vec<[u16; 4]>,
    field_openings: Vec<u32>,
}

// The phone holds one file handle instead of retaining the record pool.
// A read error or a changed bucket only disables that one lookup.
enum Records {
    Resident(Vec<u8>),
    Compact {
        #[cfg(unix)]
        file: File,
        #[cfg(not(unix))]
        file: Mutex<File>,
        checksums: Vec<u32>,
    },
}

#[derive(Debug, PartialEq)]
pub struct Hit {
    pub text: String,
    pub starts: u64,
    // Preserve the reading, including homographs. No extra strings are
    // allocated in the search loop or in the compact file-backed decoder.
    record: u32,
    pub weight: u8,
    pub references: u8,
    pub familiar: u8,
    pub traffic: u8,
    // Computed on fresh lookup results, never stored in the shared index.
    pub context_fit: i16,
    pub known: bool,
    pub supported: bool,
    pub nominal: bool,
    pub topic: bool,
}

pub struct Compound {
    pub text: String,
    pub starts: u64,
    pub records: [u32; 2],
    pub confirmed: bool,
    pub technical: bool,
    pub topical: bool,
    pub references: u8,
    pub score: i32,
}

fn short(b: &[u8]) -> usize {
    u16::from_be_bytes([b[0], b[1]]) as usize
}

fn number(b: &[u8]) -> u32 {
    u32::from_be_bytes(b[..4].try_into().unwrap())
}

// Letter codes are much more selective than digits. For three or
// four initials index only letters. For longer words share the bucket
// with T9, but still verify every syllable of the requested layout.
fn initial_hash(keys: impl Iterator<Item = u8>, long: bool) -> u32 {
    let (mut letters, mut digits) = (0u32, 1u32);
    for ch in keys {
        letters = letters.wrapping_mul(31).wrapping_add(ch as u32);
        if long {
            let digit = if ch.is_ascii_digit() { ch } else { digit(ch) };
            digits = (digits << 3) + (digit - b'2') as u32;
        }
    }
    let h = letters.wrapping_mul(0x9e3779b9);
    let index = if long {
        0x4000 | digits.wrapping_mul(0x9e3779b9) >> 18
    } else {
        h >> 18
    };
    index | ((h << 14) & !ADDRESS)
}

// Use the full first syllable plus one initial (e.g. gui + p).
// Separate buckets keep the scan budget for every other layout intact.
fn pair_hash(keys: impl Iterator<Item = u8>) -> u32 {
    let h = initial_hash(keys, false);
    PAIR_BASE as u32 | (h & ((PAIR_BUCKETS - 1) as u32 | !ADDRESS))
}

// Short digit prefixes are very ambiguous. Scanning a full bucket on
// each key would require thousands of random record reads on iOS.
// Keep only a fixed number of references per 2/3/4-digit prefix.
fn opening_range(len: usize, code: usize) -> std::ops::Range<usize> {
    let (base, count) = match len {
        2 => (0, 32),
        3 => (64 * 32, 40),
        4 => (64 * 32 + 512 * 40, 14),
        _ => return 0..0,
    };
    let at = base + code * count;
    at..at + count
}

// Keep a conversational and a specialist interpretation for each short
// sequence. They share the same packed references as the deeper prefix list.
fn short_range(len: usize, code: usize) -> std::ops::Range<usize> {
    let at = opening_range(4, 4095).end + 2 * (if len == 4 { 512 + code } else { code });
    at..at + 2
}

// Keep twelve ordinary readings. A technical context can score up to
// 32 before truncation. A confirmed prefix can use the whole bucket.
const FIELD_LIMIT: usize = 12;
const FIELD_WINDOW: usize = 32;
fn field_range(len: usize, key: usize) -> std::ops::Range<usize> {
    let (base, width) = match len {
        2 => (0, 1024),
        3 => (64 * 1024, 192),
        4 => (64 * 1024 + 512 * 192, 32),
        _ => return 0..0,
    };
    let start = base + key * width;
    start..start + width
}

fn insert_scored(row: &mut [u32], at: usize, score: u32) {
    if row[row.len() - 1] >> 24 < score {
        let index = row.partition_point(|&v| v >> 24 >= score);
        row[index..].rotate_right(1);
        row[index] = (score << 24) | at as u32;
    }
}

fn digit_refs(
    bytes: &[u8],
    pool: usize,
    sounds: &[[String; 2]],
    pairs: &[(char, u16)],
    pair_mask: usize,
) -> (Vec<u32>, Vec<u32>) {
    let digits = pairs
        .iter()
        .map(|&(_, py)| sounds[py as usize][1].as_bytes()[0] - b'2')
        .collect::<Vec<_>>();
    let mut refs = vec![0u32; short_range(4, 4095).end];
    let mut fields = if pair_mask == 0x3fff {
        vec![0; field_range(4, 4095).end]
    } else {
        Vec::new()
    };
    let mut pos = pool;
    while pos < bytes.len() {
        let at = pos;
        let tag = bytes[at];
        let n = (tag & 15) as usize;
        pos = at + 2 + n * 2;
        if n > 4 {
            continue;
        }
        let opening = tag & (SUPPORTED | NOMINAL) != 0;
        if !opening && (fields.is_empty() || n > 2 && (bytes[at + 2] | bytes[at + 4]) & 0xc0 == 0) {
            continue;
        }
        let code = bytes[at + 2..pos]
            .as_chunks::<2>()
            .0
            .iter()
            .fold(0, |c, b| (c << 3) | digits[short(b) & pair_mask] as usize);
        if !fields.is_empty() {
            let base = initial_base(
                bytes[at + 1],
                tag & SUPPORTED != 0,
                tag & NOMINAL != 0,
                tag & TOPIC != 0,
                n == 3 && tag & KNOWN != 0,
            );
            let refs_count = bytes[at + 2] >> 6;
            let field_score = initial_priority(base, refs_count, 0, 0);
            insert_scored(&mut fields[field_range(n, code)], at, field_score.into());
            if n >= 3 {
                let scores = [
                    initial_priority(base, refs_count, bytes[at + 4] >> 6, bytes[at + 6] >> 6),
                    field_score,
                ];
                for (slot, score) in refs[short_range(n, code)].iter_mut().zip(scores) {
                    if score >= 60 && u32::from(score) > *slot >> 24 {
                        *slot = (u32::from(score) << 24) | at as u32;
                    }
                }
            }
        }
        if !opening {
            continue;
        }
        let row = &mut refs[opening_range(n, code)];
        let score = u32::from(bytes[at + 1].min(96))
            + 16 * (tag & SUPPORTED != 0) as u32
            + 9 * (tag & NOMINAL != 0) as u32
            + 30 * (tag & TOPIC != 0) as u32;
        insert_scored(row, at, score);
    }
    // Replace the ranking byte with a first-character filter. Check
    // the actual text and keys on disk only for matching fingerprints.
    for item in &mut fields {
        if *item != 0 {
            let at = (*item & ADDRESS) as usize;
            let head = pairs[short(&bytes[at + 2..]) & pair_mask].0;
            *item = (*item & ADDRESS) | u32::from(head as u8) << 24;
        }
    }
    (refs, fields)
}

fn opening_text(
    bytes: &[u8],
    refs: Vec<u32>,
    pairs: &[(char, u16)],
    pair_mask: usize,
) -> Vec<[u16; 4]> {
    // Retain just the selected Han scalars. Otherwise every prefix
    // would cost dozens of unrelated reads from the file-backed pool.
    refs.into_iter()
        .map(|value| {
            let mut text = [0; 4];
            if value != 0 {
                let at = (value & ADDRESS) as usize;
                let n = (bytes[at] & 15) as usize;
                for (i, ch) in text[..n].iter_mut().enumerate() {
                    *ch = pairs[short(&bytes[at + 2 + i * 2..]) & pair_mask].0 as u16;
                }
            }
            text
        })
        .collect()
}

fn initial_refs(
    bytes: &[u8],
    pool: usize,
    sounds: &[[String; 2]],
    pairs: &[(char, u16)],
    pair_mask: usize,
) -> (Vec<u32>, Vec<u32>) {
    let first: Vec<_> = pairs
        .iter()
        .map(|&(_, id)| sounds[id as usize][0].as_bytes()[0])
        .collect();
    let mut offsets = vec![0u32; SHORT_BUCKETS + 1];
    let each = |push: &mut dyn FnMut(usize, u32)| {
        let mut at = pool;
        while at < bytes.len() {
            let tag = bytes[at];
            let len = (tag & 15) as usize;
            let next = at + 2 + 2 * len;
            if len == 2
                && pair_mask == 0x3fff
                && (bytes[at + 2] >> 6 != 0 || tag & (KNOWN | NOMINAL | SUPPORTED) != 0)
            {
                let py = pairs[short(&bytes[at + 2..]) & pair_mask].1 as usize;
                let next_key = first[short(&bytes[at + 4..]) & pair_mask];
                let h = pair_hash(sounds[py][0].bytes().chain([next_key]));
                push((h & ADDRESS) as usize, (h & !ADDRESS) | at as u32);
            } else if len >= 4
                || len == 3
                    && (tag & TOPIC != 0
                        || tag & (NOMINAL | SUPPORTED) == NOMINAL | SUPPORTED
                        || pair_mask == 0x3fff
                            && (bytes[at + 2] >> 6 != 0 || bytes[at + 4] >> 7 != 0))
            {
                let keys = bytes[at + 2..next]
                    .as_chunks::<2>()
                    .0
                    .iter()
                    .map(|id| first[short(id) & pair_mask]);
                let h = initial_hash(keys, len >= 5);
                push((h & ADDRESS) as usize, (h & !ADDRESS) | at as u32);
            }
            at = next;
        }
    };
    each(&mut |k, _| offsets[k + 1] += 1);
    for k in 1..=SHORT_BUCKETS {
        offsets[k] += offsets[k - 1];
    }
    let mut refs = vec![0; offsets[SHORT_BUCKETS] as usize];
    let mut next = offsets.clone();
    each(&mut |k, word| {
        refs[next[k] as usize] = word;
        next[k] += 1;
    });
    (offsets, refs)
}

impl ExactWords {
    pub fn load(path: &Path, compact: bool) -> io::Result<Self> {
        let file = File::open(path)?;
        let bytes = read_file(&file, MAX_BYTES + 12)?;
        Self::parse(bytes, compact.then_some(file))
    }

    fn parse(bytes: Vec<u8>, source: Option<File>) -> io::Result<Self> {
        let bad = || invalid("bad word index");
        if !(16..=MAX_BYTES + 12).contains(&bytes.len())
            || !matches!(&bytes[..4], b"PXT1" | b"PXT2")
            || number(&bytes[4..]) as usize != bytes.len() - 12
            || number(&bytes[8..]) != crc32(&bytes[12..])
        {
            return Err(bad());
        }
        let ns = short(&bytes[12..]);
        let np = short(&bytes[14..]);
        // For 3+ syllables PXT2 reserves the two high bits in each of
        // the first three IDs. PXT1 retains the original 16-bit IDs.
        let pair_mask = if &bytes[..4] == b"PXT2" {
            0x3fff
        } else {
            0xffff
        };
        if !(1..=512).contains(&ns) || np == 0 || np > pair_mask + 1 {
            return Err(bad());
        }
        let mut at = 16;
        let mut association = Vec::new();
        if &bytes[..4] == b"PXT2" {
            let count = short(bytes.get(at..at + 2).ok_or_else(bad)?);
            at += 2;
            if !(1..=0x5200).contains(&count) || at + count * (FEATURES + 4) > bytes.len() {
                return Err(bad());
            }
            association.resize(0x5200, [0i8; FEATURES + 2]);
            let mut prev = 0x4dff;
            for _ in 0..count {
                let ch = short(&bytes[at..]);
                if ch <= prev || ch > 0x9fff {
                    return Err(bad());
                }
                prev = ch;
                for (i, value) in association[ch - 0x4e00].iter_mut().enumerate() {
                    *value = bytes[at + 2 + i] as i8;
                }
                at += FEATURES + 4;
            }
        }
        let mut sounds = Vec::with_capacity(ns);
        for _ in 0..ns {
            let len = *bytes.get(at).ok_or_else(bad)? as usize;
            at += 1;
            let letters = bytes.get(at..at + len).ok_or_else(bad)?;
            if !(1..=6).contains(&len) || !letters.iter().all(u8::is_ascii_lowercase) {
                return Err(bad());
            }
            let s = std::str::from_utf8(letters).unwrap();
            sounds.push([s.into(), t9(s)]);
            at += len;
        }
        let pool = at + np * 4 + (BUCKETS + 1) * 4;
        if pool > bytes.len() {
            return Err(bad());
        }
        let mut pairs = Vec::with_capacity(np);
        for _ in 0..np {
            let ch = short(&bytes[at..]);
            let id = short(&bytes[at + 2..]);
            if !(0x4e00..=0x9fff).contains(&ch) || id >= ns {
                return Err(bad());
            }
            pairs.push((char::from_u32(ch as u32).unwrap(), id as u16));
            at += 4;
        }
        let mut offsets = Vec::with_capacity(BUCKETS + 1);
        let mut begin = pool;
        // Preserve opening characters supported by a verified pair or
        // at least two continuations with the same next initial. One
        // transient bitset and one resident bitset, one bit per letter.
        let mut continuations = vec![0u32; association.len()];
        let mut single = vec![0u32; association.len()];
        let mut evidence = vec![(0u32, 0u32); association.len()];
        for i in 0..=BUCKETS {
            let relative = number(&bytes[at..]) as usize;
            at += 4;
            if relative > bytes.len() - pool || i == 0 && relative != 0 {
                return Err(bad());
            }
            let end = pool + relative;
            if end < begin || end - begin > BLOCK {
                return Err(bad());
            }
            let mut previous = u8::MAX;
            while begin < end {
                let tag = bytes[begin];
                let len = (tag & 15) as usize;
                let next = begin + 2 + len * 2;
                if !(2..=8).contains(&len)
                    || tag & (NOMINAL | TOPIC) == TOPIC
                    || next > end
                    || !(1..=previous).contains(&bytes[begin + 1])
                    || bytes[begin + 2..next]
                        .as_chunks::<2>()
                        .0
                        .iter()
                        .enumerate()
                        .any(|(j, b)| {
                            (short(b)
                                & if j == 0 || j < 3 && len > 2 {
                                    pair_mask
                                } else {
                                    0xffff
                                })
                                >= np
                        })
                {
                    return Err(bad());
                }
                previous = bytes[begin + 1];
                if !evidence.is_empty() {
                    let head = pairs[short(&bytes[begin + 2..]) & pair_mask].0 as usize - 0x4e00;
                    let syllable = pairs[short(&bytes[begin + 4..]) & pair_mask].1 as usize;
                    let next_key = sounds[syllable][0].as_bytes()[0] - b'a';
                    let mask = 1 << next_key;
                    continuations[head] |= mask & single[head];
                    single[head] |= mask;
                    if len == 2 && tag & SUPPORTED != 0 {
                        continuations[head] |= mask;
                    }
                    // This pool is capped at 12 MiB. Even with 255 weight
                    // units per pair the accumulated frequency fits in u32.
                    let refs = u32::from(tag & TOPIC != 0) + u32::from(bytes[begin + 2] >> 6);
                    for key in bytes[begin + 2..next].as_chunks::<2>().0 {
                        let ch = pairs[short(key) & pair_mask].0;
                        let item = &mut evidence[ch as usize - 0x4e00];
                        item.0 += refs;
                        item.1 += u32::from(previous);
                    }
                }
                begin = next;
            }
            offsets.push(end as u32);
        }
        if begin != bytes.len() {
            return Err(bad());
        }
        let (initial_offsets, initials) = initial_refs(&bytes, pool, &sounds, &pairs, pair_mask);
        let (openings, field_openings) = if source.is_some() {
            let (refs, fields) = digit_refs(&bytes, pool, &sounds, &pairs, pair_mask);
            (opening_text(&bytes, refs, &pairs, pair_mask), fields)
        } else {
            (Vec::new(), Vec::new())
        };
        let records = if let Some(file) = source {
            let checksums = offsets
                .windows(2)
                .map(|w| crc32(&bytes[w[0] as usize..w[1] as usize]))
                .collect();
            Records::Compact {
                #[cfg(unix)]
                file,
                #[cfg(not(unix))]
                file: Mutex::new(file),
                checksums,
            }
        } else {
            Records::Resident(bytes)
        };
        // Specialist usage relative to general lexical frequency. As on
        // Android, use signed sixteenth-bits with add-three smoothing.
        let register = evidence
            .into_iter()
            .map(|(refs, weight)| {
                if weight == 0 {
                    return 0;
                }
                let ratio = (f64::from(refs) + 3.) / (f64::from(weight) + 32.);
                (16. * (7.5 + ratio.log2()) + 0.5).floor().clamp(-64., 64.) as i8
            })
            .collect();
        Ok(Self {
            association,
            register,
            sounds,
            pairs,
            pair_mask,
            continuations,
            offsets,
            records,
            initial_offsets,
            initials,
            openings,
            field_openings,
        })
    }

    fn bucket<'a>(&'a self, bucket: usize, buffer: &'a mut [u8; BLOCK]) -> Option<&'a [u8]> {
        let start = self.offsets[bucket] as usize;
        let end = self.offsets[bucket + 1] as usize;
        let bytes = match &self.records {
            Records::Resident(bytes) => &bytes[start..end],
            Records::Compact { file, checksums } => {
                let data = &mut buffer[..end - start];
                // The compact iOS index is shared. A positional read avoids
                // both a separate seek and serialising unrelated lookups.
                #[cfg(unix)]
                {
                    use std::os::unix::fs::FileExt;
                    if file.read_exact_at(data, start as u64).is_err() {
                        return None;
                    }
                }
                #[cfg(not(unix))]
                {
                    let Ok(mut handle) = file.lock() else {
                        return None;
                    };
                    if handle.seek(SeekFrom::Start(start as u64)).is_err()
                        || handle.read_exact(data).is_err()
                    {
                        return None;
                    }
                }
                if crc32(data) != checksums[bucket] {
                    return None;
                }
                &*data
            }
        };
        Some(bytes)
    }

    // Both layouts hash the digits. Check the actual spelling as well as
    // every explicit boundary before returning a word, even for T9.
    pub fn lookup(&self, input: &str, nine: bool) -> Vec<Hit> {
        self.lookup_keys(input, nine, false)
    }

    // Some keyboards lock a complete syllable to letters while the rest
    // remains numeric. Never mix the two encodings inside a syllable.
    fn lookup_keys(&self, input: &str, nine: bool, locked: bool) -> Vec<Hit> {
        let mut hits = Vec::new();
        if !(2..=56).contains(&input.len()) {
            return hits;
        }
        let mut h = 0u32;
        for c in input.bytes() {
            let digit = match c {
                b'\'' => continue,
                b'a'..=b'z' if !nine || locked => digit(c),
                b'2'..=b'9' if nine => c,
                _ => return hits,
            };
            h = h.wrapping_mul(31).wrapping_add(digit as u32);
        }
        let bucket = (h.wrapping_mul(0x9e3779b9) >> 16) as usize;
        let mut buffer = [0; BLOCK];
        let Some(bytes) = self.bucket(bucket, &mut buffer) else {
            return hits;
        };
        let mut at = 0;
        'record: while at < bytes.len() {
            let tag = bytes[at];
            let end = at + 2 + 2 * (tag & 15) as usize;
            let Some(body) = bytes.get(at + 2..end) else {
                return Vec::new();
            };
            let rec = &bytes[at..end];
            let offset = self.offsets[bucket] + at as u32;
            let ids = body.as_chunks::<2>().0.iter();
            at = end;
            let mut pos = 0;
            let mut starts = 0;
            for pair in ids.clone() {
                let Some(&(_, id)) = self.pairs.get(short(pair) & self.pair_mask) else {
                    return Vec::new();
                };
                let keys = &input[pos..];
                let digits =
                    nine && (!locked || keys.as_bytes().first().is_some_and(u8::is_ascii_digit));
                let sound = &self.sounds[id as usize][digits as usize];
                if !crate::spelling::spelled(keys, sound, false) {
                    continue 'record;
                }
                starts |= 1 << pos;
                pos += sound.len();
                if input.as_bytes().get(pos) == Some(&b'\'') {
                    pos += 1;
                }
            }
            if pos == input.len() {
                hits.push(self.materialize(rec, offset, starts));
            }
        }
        hits
    }

    // All callers have checked the record bounds and pair IDs. Keep PXT1
    // and PXT2 flag extraction identical across full, mixed and short keys.
    fn materialize(&self, rec: &[u8], offset: u32, starts: u64) -> Hit {
        let tag = rec[0];
        let extended = self.pair_mask == 0x3fff;
        Hit {
            text: rec[2..]
                .as_chunks::<2>()
                .0
                .iter()
                .map(|p| self.pairs[short(p) & self.pair_mask].0)
                .collect(),
            starts,
            record: offset,
            weight: rec[1],
            references: if extended { rec[2] >> 6 } else { 0 },
            familiar: if extended && rec.len() >= 8 {
                rec[4] >> 6
            } else {
                0
            },
            traffic: if extended && rec.len() >= 8 {
                rec[6] >> 6
            } else {
                0
            },
            context_fit: 0,
            known: tag & KNOWN != 0,
            supported: tag & SUPPORTED != 0,
            nominal: tag & NOMINAL != 0,
            topic: tag & TOPIC != 0,
        }
    }

    pub fn digit_openings(&self, code: &str) -> impl Iterator<Item = String> + '_ {
        self.digit_bucket(code, false)
    }

    pub fn short_terms(&self, code: &str) -> impl Iterator<Item = String> + '_ {
        self.digit_bucket(code, true)
    }

    pub fn indexed_opening(&self, code: &str, text: &str) -> bool {
        self.digit_entries(code, false)
            .iter()
            .take_while(|row| row[0] != 0)
            .any(|row| text.encode_utf16().eq(row[..code.len()].iter().copied()))
    }

    fn digit_bucket(&self, code: &str, short: bool) -> impl Iterator<Item = String> + '_ {
        let n = code.len();
        self.digit_entries(code, short)
            .iter()
            .take_while(|row| row[0] != 0)
            .filter_map(move |row| String::from_utf16(&row[..n]).ok())
    }

    fn digit_entries(&self, code: &str, short: bool) -> &[[u16; 4]] {
        let n = code.len();
        if self.openings.is_empty()
            || !(2..=4).contains(&n)
            || short && n == 2
            || !code.bytes().all(|b| (b'2'..=b'9').contains(&b))
        {
            &[][..]
        } else {
            let index = code.bytes().fold(0, |k, b| k * 8 + (b - b'2') as usize);
            &self.openings[if short {
                short_range(n, index)
            } else {
                opening_range(n, index)
            }]
        }
    }

    pub fn can_follow(&self, ch: char, key: u8) -> bool {
        if !key.is_ascii_lowercase() {
            return false;
        }
        self.continuations
            .get((ch as usize).wrapping_sub(0x4e00))
            .is_none_or(|&mask| mask & (1 << (key - b'a')) != 0)
    }

    // One full syllable followed by initials uses the same bucket as
    // plain initials. Verify the entire opening before limiting the set:
    // otherwise unrelated homographs can crowd out the requested reading.
    pub fn initials(&self, input: &str, nine: bool, first: usize) -> Vec<Hit> {
        self.initials_window(input, nine, first, FIELD_LIMIT)
    }

    // Only after the technical-context gate. Avoid extra disk reads for
    // ordinary short codes, mixed spellings and user-selected prefixes.
    pub fn field_initials(&self, input: &str) -> Vec<Hit> {
        self.initials_window(input, true, 1, FIELD_WINDOW)
    }

    fn initials_window(&self, input: &str, nine: bool, first: usize, depth: usize) -> Vec<Hit> {
        let Some(tail) = input.get(first..) else {
            return Vec::new();
        };
        let n = 1 + tail.len();
        if !(1..=6).contains(&first)
            || !((if first == 1 { 3 } else { 2 })..=8).contains(&n)
            || nine && first != 1
            || !input.bytes().all(|c| {
                if nine {
                    (b'2'..=b'9').contains(&c)
                } else {
                    c.is_ascii_lowercase()
                }
            })
            || !nine
                && (if first == 1 { input } else { tail }).contains(['a', 'e', 'i', 'o', 'u', 'v'])
        {
            return Vec::new();
        }
        let starts = 1 | (((1 << tail.len()) - 1) << first);
        let mut best = Vec::new();
        self.scan_initials(input, nine, starts, "", &mut best, depth);
        best
    }

    // Mandarin syllables without an onset can be abbreviated with the
    // first letter of their final (e.g. an, er, ou). Only try this as an
    // alternative to an incomplete mixed reading. Still check every label.
    pub fn vowel_initials(&self, input: &str) -> Vec<Hit> {
        let n = input.len();
        if !(3..=8).contains(&n)
            || !input.bytes().all(|c| c.is_ascii_lowercase())
            || input.contains(['i', 'u', 'v'])
        {
            return Vec::new();
        }
        let vowels = input.bytes().filter(|c| b"aeo".contains(c)).count();
        let mut terms = Vec::new();
        if vowels > 0 && n - vowels >= (n - 1).min(3) {
            self.scan_initials(input, false, (1 << n) - 1, "", &mut terms, FIELD_LIMIT);
        }
        terms
    }

    // Spell out one or more syllables anywhere in a mixed abbreviation.
    // Visit long syllables first and keep both the depth and work bounded.
    // Every valid partition probes the existing index, never a second trie.
    pub fn mixed(&self, input: &str, syllables: &[String]) -> Vec<Hit> {
        self.mixed_with(input, |_, s| {
            syllables.binary_search_by(|x| x.as_str().cmp(s)).is_ok()
        })
    }

    fn mixed_with(&self, input: &str, valid: impl Fn(usize, &str) -> bool) -> Vec<Hit> {
        let len = input.len();
        if !(4..=24).contains(&len) || !input.bytes().all(|ch| ch.is_ascii_lowercase()) {
            return Vec::new();
        }
        let mut edges = [0u8; 25];
        edges[len] = 1;
        for i in (0..len).rev() {
            // An initial a, e or o can stand for a vowel-led syllable.
            // scan_initials verifies its actual reading before ranking.
            if !b"iuv".contains(&input.as_bytes()[i]) && edges[i + 1] != 0 {
                edges[i] = 1 << 1;
            }
            for j in i + 2..=len.min(i + 6) {
                if edges[j] != 0 && valid(i, &input[i..j]) {
                    edges[i] |= 1 << (j - i);
                }
            }
        }
        let mut best = Vec::new();
        let mut pending = vec![(0, 0u64, 0)];
        for _ in 0..=128 {
            let Some((from, starts, omitted)) = pending.pop() else {
                break;
            };
            let count = starts.count_ones();
            if from == len {
                if count >= 3 && omitted > 0 && omitted < count {
                    self.scan_initials(input, false, starts, "", &mut best, FIELD_LIMIT);
                }
            } else if count < 8 {
                let mut ways = edges[from];
                while ways != 0 {
                    let width = ways.trailing_zeros() as usize;
                    ways &= ways - 1;
                    pending.push((
                        from + width,
                        starts | 1 << from,
                        omitted + (width == 1) as u32,
                    ));
                }
            }
        }
        best
    }

    // A confirmed prefix narrows the dictionary before the shortlist is
    // truncated. No previous message is part of the search key.
    pub fn picked_terms(&self, prefix: &str, input: &str, nine: bool) -> Vec<Hit> {
        let n = input.len();
        let mut best = Vec::new();
        let min = if nine { 2 } else { 3 };
        if !prefix.is_empty()
            && (min..=4).contains(&n)
            && prefix.chars().count() < n
            && input.bytes().all(|b| {
                if nine {
                    (b'2'..=b'9').contains(&b)
                } else {
                    b.is_ascii_lowercase()
                }
            })
        {
            self.scan_initials(input, nine, (1 << n) - 1, prefix, &mut best, FIELD_LIMIT);
        }
        best
    }

    fn scan_initials(
        &self,
        input: &str,
        nine: bool,
        starts: u64,
        prefix: &str,
        best: &mut Vec<Hit>,
        depth: usize,
    ) {
        let n = starts.count_ones() as usize;
        let mut positions = [0; 9];
        let mut bits = starts;
        for index in &mut positions[..n] {
            *index = bits.trailing_zeros() as usize;
            bits &= bits - 1;
        }
        positions[n] = input.len();
        let keys = positions[..n].iter().map(|&i| input.as_bytes()[i]);
        let hash = if n == 2 && !nine {
            pair_hash(input.bytes())
        } else {
            initial_hash(keys, n >= 5)
        };
        let slot = (hash & ADDRESS) as usize;
        let start = self.initial_offsets[slot] as usize;
        let end = self.initial_offsets[slot + 1] as usize;
        let entries = if nine && n <= 4 {
            let code = input.bytes().fold(0, |k, b| k * 8 + (b - b'2') as usize);
            let entries = self
                .field_openings
                .get(field_range(n, code))
                .unwrap_or_default();
            if prefix.is_empty() {
                entries.get(..depth).unwrap_or_default()
            } else {
                entries
            }
        } else {
            &self.initials[start..end.min(start + 512)]
        };
        let fingerprint = prefix.chars().next().map(|c| c as u8);
        let mut buffer = [0; BLOCK];
        for &item in entries {
            if item == 0 {
                break;
            }
            if !nine && (item ^ hash) & !ADDRESS != 0
                || nine && fingerprint.is_some_and(|head| head != (item >> 24) as u8)
            {
                continue;
            }
            let offset = item & ADDRESS;
            let bucket = self.offsets.partition_point(|&start| start <= offset) - 1;
            let Some(bytes) = self.bucket(bucket, &mut buffer) else {
                continue;
            };
            let start = (offset - self.offsets[bucket]) as usize;
            let Some(rec) = bytes.get(start..start + 2 + n * 2) else {
                continue;
            };
            let tag = rec[0];
            if (tag & 15) as usize != n {
                continue;
            }
            let ids = rec[2..]
                .as_chunks::<2>()
                .0
                .iter()
                .map(|b| short(b) & self.pair_mask);
            if !prefix.is_empty()
                && !prefix
                    .chars()
                    .zip(ids.clone())
                    .all(|(ch, id)| self.pairs.get(id).is_some_and(|p| p.0 == ch))
            {
                continue;
            }
            if !ids.clone().enumerate().all(|(j, id)| {
                self.pairs.get(id).is_some_and(|&(_, py)| {
                    let sound = &self.sounds[py as usize][nine as usize];
                    let span = &input[positions[j]..positions[j + 1]];
                    if span.len() > 1 {
                        sound == span
                    } else {
                        sound.as_bytes()[0] == span.as_bytes()[0]
                    }
                })
            }) {
                continue;
            }
            let hit = self.materialize(rec, offset, starts);
            if best.iter().any(|h| h.text == hit.text) {
                continue;
            }
            let pos = best.partition_point(|h| h.initial_score() >= hit.initial_score());
            if pos < depth {
                best.insert(pos, hit);
                best.truncate(depth);
                // Once the prefix is known, prefer the field score used
                // to sort these references and bound positional reads.
                if nine && !prefix.is_empty() && best.len() == depth {
                    break;
                }
            }
        }
    }

    // A complete reading may describe two terms that were never seen
    // together. For T9, a stronger homophone can even hide their boundary.
    // Look up both halves, never recursively join a generated alternative.
    pub fn compounds(&self, input: &str, nine: bool, starts: u64, head: &str) -> Vec<Compound> {
        self.join(input, nine, starts, head, false, |_| false).0
    }

    fn join(
        &self,
        input: &str,
        nine: bool,
        starts: u64,
        head: &str,
        locked: bool,
        excluded: impl Fn(&str) -> bool,
    ) -> (Vec<Compound>, bool) {
        let mut best: Vec<Compound> = Vec::new();
        let mut retain_evidence = false;
        if !(4..=9).contains(&starts.count_ones())
            || !(8..=32).contains(&input.len())
            || input.contains('\'')
            || !input.is_ascii()
        {
            return (best, false);
        }
        let mut attested = None;
        let mut decisive = false;
        let mut specialist = false;
        let mut related = false;
        for cut in 4..=input.len() - 4 {
            if !nine && starts & (1 << cut) == 0 {
                continue;
            }
            let first = self.lookup_keys(&input[..cut], nine, locked);
            if first.is_empty() {
                continue;
            }
            let last = self.lookup_keys(&input[cut..], nine, locked);
            if last.is_empty() {
                continue;
            }
            let mut right = [[0i16; FEATURES + 2]; COMPONENTS];
            for (v, b) in right.iter_mut().zip(&last) {
                *v = self.project(&b.text);
            }
            for (i, a) in first.iter().take(COMPONENTS).enumerate() {
                if a.weight < 13 || excluded(&a.text) {
                    continue;
                }
                let left = self.project(&a.text);
                for (j, (b, other)) in last.iter().zip(&right).enumerate() {
                    if b.weight < 13
                        || excluded(&b.text)
                        || a.text == b.text
                        || b.text.ends_with(['的', '了', '呢', '吗', '啊', '吧'])
                    {
                        continue;
                    }
                    let mask = a.starts | b.starts << cut;
                    let same = mask == starts;
                    if (!same && !nine) || mask.count_ones() > 9 {
                        continue;
                    }
                    let topic = a.topic || b.topic;
                    let nouns = a.nominal && b.nominal;
                    let backed = a.supported && b.supported;
                    let base = a.prior()
                        + b.prior()
                        + 7 * nouns as i32
                        + 4 * backed as i32
                        + 7 * same as i32;
                    if head.strip_prefix(&a.text) == Some(b.text.as_str()) {
                        let prior = base + Self::affinity(&left, other);
                        attested = Some(prior.max(attested.unwrap_or(prior)));
                        continue;
                    }
                    let affinity = Self::affinity(&left, other);
                    if !(a.nominal || b.nominal)
                        || !(a.supported || b.supported || nouns)
                        || !same && !topic && !nouns
                        || !topic
                            && a.known
                            && b.known
                            && a.weight.min(b.weight) >= 48
                            && affinity < 23
                    {
                        continue;
                    }
                    let shared_left = head.starts_with(&a.text);
                    let shared_right = head.ends_with(&b.text);
                    let anchored = shared_left || shared_right;
                    let score = base
                        + affinity
                        + 10 * anchored as i32
                        + 6 * (i == 0 && j == 0) as i32
                        + 6 * (a.topic && b.topic) as i32;
                    if score < 40 || best.len() == 3 && score <= best[2].score {
                        continue;
                    }
                    let text = format!("{}{}", a.text, b.text);
                    if excluded(&text) {
                        continue;
                    }
                    if let Some(j) = best.iter().position(|c| c.text == text) {
                        if score <= best[j].score {
                            continue;
                        }
                        best.remove(j);
                    }
                    let pos = best.partition_point(|p| p.score >= score);
                    if pos == 0 {
                        // Avoid interpreting two ordinary dictionary words
                        // as a domain term solely on the basis of affinity.
                        related = same
                            && mask.count_ones() >= 5
                            && affinity >= 12
                            && (topic || !a.known || !b.known);
                        decisive = score >= 128
                            && same
                            && anchored
                            && topic
                            && (backed || nouns)
                            && affinity >= 24;
                        // Avoid attributing a long term's domain evidence
                        // to a speculative short modifier or ending.
                        let shared_majority = shared_left && a.text.len() > b.text.len()
                            || shared_right && b.text.len() > a.text.len();
                        specialist = !shared_majority && score >= 128
                            && same
                            && topic
                            && backed
                            && nouns
                            && a.references >= 2
                            && b.references >= 2
                            && affinity >= (if nine { 28 } else { 20 })
                            // One leading reading and one in the top five.
                            && (!nine || anchored && (i == 0 || j == 0) && i < 5 && j < 5);
                    }
                    best.insert(
                        pos,
                        Compound {
                            records: [a.record, b.record],
                            text,
                            starts: mask,
                            score,
                            references: (a.references + b.references).min(3),
                            // Two frequent nouns alone do not establish a term.
                            technical: false,
                            confirmed: (anchored || i == 0 || j == 0)
                                && (topic && backed && (same || nouns && a.topic && b.topic)
                                    || affinity >= 23
                                        && (backed || nouns)
                                        && (topic || same && anchored)),
                            topical: score >= 54
                                && (topic && (same || nouns)
                                    || same && nouns && (a.supported || b.supported)
                                    || affinity >= 21 && (backed || nouns)),
                        },
                    );
                    best.truncate(3);
                }
            }
        }
        let second = best.get(1).map_or(0, |c| c.score);
        if let Some(c) = best.first_mut() {
            // Usually keep an attested pair unless one half has a much
            // stronger reading. Two independently corroborated terms can
            // also compete on a weak, unfamiliar head. On digits insist
            // on a common half and a wider margin to limit collisions.
            let protected = attested.is_some_and(|prior| !decisive || c.score < prior + 72);
            let verified = protected
                && specialist
                && attested.is_some_and(|prior| c.score >= prior + if nine { 56 } else { 36 })
                && self.technical_pair(head, &c.text, false)
                && (!nine || self.register_score(&c.text) > self.register_score(head));
            // Repeated endings are common in names and conversation.
            // Avoid interpreting them as two unrelated field terms.
            let mut end = head.chars().rev();
            let repeated = end.next() == end.next();
            let eligible = !repeated
                && (!protected || verified)
                && c.score >= 72
                && c.score >= second + 6
                && !head.ends_with([
                    '的', '地', '了', '着', '过', '吧', '啊', '呢', '吗', '呀', '哦', '嘛', '啦',
                    '么', '很',
                ])
                && !head.starts_with(['我', '你', '他', '她', '它', '咱', '谁', '您', '嗯']);
            c.confirmed &= eligible && !verified;
            c.technical = eligible
                && (verified
                    || !c.confirmed
                        && related
                        && attested.is_none()
                        && self.technical_pair(head, &c.text, false));
            // A sentence decoder can still use the original references.
            // A display-only join inherits them only if it passed the gate.
            retain_evidence = eligible && !c.technical;
        }
        (best, retain_evidence)
    }
}
