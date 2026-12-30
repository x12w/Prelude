//! Reviewed short replies shared with Android. The index only narrows the
//! search. Each syllable and the entire remaining input must still align.
use super::{
    data::{invalid, read_blob, Trie},
    Choice,
};
use std::{io, path::Path};

const ALPHA: usize = 26 * 26 * 26;
const MAX: usize = 12;

/// A fully spelled beam assembled from several words is weaker evidence
/// than a known whole word. Only the former can yield the first position.
#[derive(Clone, Copy, PartialEq)]
pub(super) enum Reading {
    Unconfirmed,
    Exact,
    Assembled,
    Guessed,
}

struct Sound {
    spelling: usize,
    retro: bool,
    alternate: Option<u8>,
}

struct Row {
    text: Box<str>,
    symbols: [u16; MAX],
    meta: [u8; 12],
}

pub(super) struct Dialogue {
    fields: bool,
    sounds: Vec<Sound>,
    rows: Vec<Row>,
    buckets: Vec<Vec<u16>>,
}

fn key(first: u8, second: u8, last: u8, nine: bool) -> usize {
    let (start, base, width) = if nine {
        (ALPHA, b'2', 8)
    } else {
        (0, b'a', 26)
    };
    start
        + ((first - base) as usize * width + (second - base) as usize) * width
        + (last - base) as usize
}

pub(super) fn crc32(payload: &[u8]) -> u32 {
    static TABLE: std::sync::OnceLock<[u32; 256]> = std::sync::OnceLock::new();
    let table = TABLE.get_or_init(|| {
        let mut table = [0u32; 256];
        for (i, entry) in table.iter_mut().enumerate() {
            let mut x = i as u32;
            for _ in 0..8 {
                x = (x >> 1) ^ if x & 1 == 0 { 0 } else { 0xedb88320 };
            }
            *entry = x;
        }
        table
    });
    !payload
        .iter()
        .fold(!0u32, |x, &b| (x >> 8) ^ table[(x as u8 ^ b) as usize])
}

fn take<const N: usize>(raw: &mut &[u8]) -> io::Result<[u8; N]> {
    let (part, rest) = raw
        .split_first_chunk::<N>()
        .ok_or_else(|| invalid("truncated PDL1"))?;
    *raw = rest;
    Ok(*part)
}

impl Dialogue {
    pub(super) fn load(path: &Path, trie: &Trie, fields: bool) -> io::Result<Self> {
        let bytes = read_blob(path, 2 << 20)?;
        let data = &mut bytes.as_slice();
        let magic = take::<4>(data)?;
        let base = u32::from_be_bytes(take(data)?);
        let alphabet = u32::from_be_bytes(take(data)?) as usize;
        let n = u32::from_be_bytes(take(data)?) as usize;
        let checksum = u32::from_be_bytes(take(data)?);
        let expected = if fields { b"PFL1" } else { b"PDL1" };
        if &magic != expected
            || !(1..=1_000_000).contains(&base)
            || !(1..=8192).contains(&alphabet)
            || !(1..=65535).contains(&n)
            || crc32(data) != checksum
        {
            return Err(invalid("bad dialogue header"));
        }
        let mut han = Vec::with_capacity(alphabet);
        let mut sounds = Vec::with_capacity(alphabet);
        // The mobile trie has a different word order. Check the actual
        // single-character reading instead of treating a base ID as a trie ID.
        let known = |ch: char, py: &[u8]| {
            let (node, id) = trie
                .children(0)
                .find(|&(_, id)| trie.syllables[id as usize].as_bytes() == py)?;
            trie.words(node)
                .any(|(word, _)| word.len() == 3 && word.starts_with(ch))
                .then_some(id as usize)
        };
        for _ in 0..alphabet {
            let id = u32::from_be_bytes(take(data)?);
            let c = u16::from_be_bytes(take(data)?);
            let [len] = take(data)?;
            if id >= base || !(0x4e00..0xa000).contains(&c) || !(1..=6).contains(&len) {
                return Err(invalid("invalid dialogue symbol"));
            }
            let py = data
                .split_off(..len as usize)
                .ok_or_else(|| invalid("short PDL1 spelling"))?;
            let ch = char::from_u32(c as u32).unwrap();
            let spelling = known(ch, py).ok_or_else(|| invalid("unknown PDL1 reading"))?;
            let retro = py.len() > 2 && matches!(&py[..2], b"zh" | b"ch" | b"sh");
            let alternate = match py {
                b"nu" | b"lu" if known(ch, &[py[0], b'v']).is_some() => Some(b'v'),
                b"nve" | b"lve" => Some(b'u'),
                _ => None,
            };
            sounds.push(Sound {
                spelling,
                retro,
                alternate,
            });
            han.push(ch);
        }
        let mut rows: Vec<Row> = Vec::with_capacity(n);
        let mut buckets = vec![Vec::new(); ALPHA + 512];
        for i in 0..n {
            let mut meta = [0; 12];
            meta[..8].copy_from_slice(&take::<8>(data)?);
            if fields {
                meta[8..].copy_from_slice(&take::<4>(data)?);
            }
            let len = (meta[0] & 15) as usize;
            let lengths = if fields { 3..=MAX } else { 2..=10 };
            if !lengths.contains(&len)
                || meta[0] >> 4 > 5
                || meta[1] == 0
                || meta[3] > meta[2]
                || fields && meta[4] != 0 && (len < 4 || !matches!(meta[0] >> 4, 1 | 2))
                || (1..=8)
                    .any(|size| meta[3 + size] != 0 && !(2..=8).contains(&len.saturating_sub(size)))
            {
                return Err(invalid("invalid PDL1 row"));
            }
            let mut symbols = [0; MAX];
            let mut text = String::with_capacity(3 * len);
            for id in &mut symbols[..len] {
                *id = u16::from_be_bytes(take(data)?);
                text.push(
                    *han.get(*id as usize)
                        .ok_or_else(|| invalid("invalid PDL1 index"))?,
                );
            }
            if !crate::review::eligible(&text)
                || rows
                    .last()
                    .is_some_and(|r| r.text.as_ref() >= text.as_str())
            {
                return Err(invalid("invalid dialogue phrase"));
            }
            // Context-only backoff and learned endings have no cold-input
            // posting. Suffix lookup uses the sorted array.
            for nine in [false, true] {
                if fields && matches!(meta[0] >> 4, 0 | 5) {
                    break;
                }
                let table = if nine { &trie.digits } else { &trie.syllables };
                let spelling = |at: usize| table[sounds[symbols[at] as usize].spelling].as_bytes();
                let first = spelling(0);
                let last = spelling(len - 1);
                let mut seconds = [spelling(1)[0], first.get(1).copied().unwrap_or(0), 0];
                let mut ends = [last[0], *last.last().unwrap(), 0, 0];
                let tail = &sounds[symbols[len - 1] as usize];
                if tail.retro {
                    ends[2] = last[1];
                }
                if !nine && tail.alternate == Some(b'v') {
                    ends[3] = b'v';
                }
                if !nine {
                    seconds[2] = sounds[symbols[0] as usize].alternate.unwrap_or(0);
                }
                for b in seconds.into_iter().filter(|&b| b != 0) {
                    for c in ends.into_iter().filter(|&c| c != 0) {
                        let bucket = &mut buckets[key(first[0], b, c, nine)];
                        if bucket.last() != Some(&(i as u16)) {
                            bucket.push(i as u16);
                        }
                    }
                }
            }
            rows.push(Row {
                text: text.into_boxed_str(),
                symbols,
                meta,
            });
        }
        if !data.is_empty() {
            return Err(invalid("trailing PDL1 data"));
        }
        Ok(Self {
            fields,
            sounds,
            rows,
            buckets,
        })
    }

    fn omissions(&self, trie: &Trie, ids: &[u16], input: &[u8], nine: bool) -> u8 {
        if input.len() < ids.len() || input.len() > 6 * ids.len() {
            return 99;
        }
        let Some((&id, rest)) = ids.split_first() else {
            return 0;
        };
        let sound = &self.sounds[id as usize];
        let table = if nine { &trie.digits } else { &trie.syllables };
        let py = table[sound.spelling].as_bytes();
        if input[0] != py[0] {
            return 99;
        }
        let mut best = 99;
        if input.starts_with(py)
            || !nine
                && sound
                    .alternate
                    .is_some_and(|c| input.get(1) == Some(&c) && input[2..].starts_with(&py[2..]))
        {
            best = self.omissions(trie, rest, &input[py.len()..], nine);
        }
        if best > 0 && py.len() > 1 {
            best = best.min(1 + self.omissions(trie, rest, &input[1..], nine));
            if sound.retro && input.starts_with(&py[..2]) {
                best = best.min(1 + self.omissions(trie, rest, &input[2..], nine));
            }
        }
        best
    }

    // Prefixes are anchored to the actual first conversion. Only a tap on
    // the additional item may insert the untyped syllables in its hint.
    fn completion(&self, trie: &Trie, input: &[u8], nine: bool, out: &mut Vec<Choice>) {
        let Some(head) = out.first() else { return };
        let prefix = head.text.as_str();
        let size = prefix.chars().count();
        if head.consumed != input.len()
            || !head.hint.is_empty()
            || !(3..=8).contains(&size)
            || input.len() < 4
        {
            return;
        }
        let first = self.rows.partition_point(|row| row.text.as_ref() < prefix);
        let mut best = None;
        for row in self.rows[first..]
            .iter()
            .take_while(|row| row.text.starts_with(prefix))
        {
            let len = (row.meta[0] & 15) as usize;
            let kind = row.meta[0] >> 4;
            let tail = len - size;
            if !(1..=3).contains(&tail)
                || row.meta[3 + tail] < if tail == 1 { 125 } else { 75 }
                || kind < 3 && row.meta[1] < 48
                || self.omissions(trie, &row.symbols[..size], input, nine) > MAX as u8
            {
                continue;
            }
            let score = row.meta[3 + tail] as i32 + i32::from(row.meta[1]) / 2
                - if tail == 1 { 48 } else { 0 }
                + if kind >= 3 {
                    32
                } else if kind == 0 {
                    -12
                } else {
                    0
                };
            if best.as_ref().is_none_or(|(s, _)| score > *s) {
                best = Some((score, row));
            }
        }
        let Some((_, row)) = best else { return };
        let at = out.len().min(4);
        if let Some(i) = out.iter().position(|c| c.text == row.text.as_ref()) {
            if i > at && !out[i].hint.is_empty() {
                let c = out.remove(i);
                out.insert(at, c);
            }
            return;
        }
        let table = if nine { &trie.digits } else { &trie.syllables };
        let mut choice = Choice::new(&row.text, input.len());
        for id in &row.symbols[size..(row.meta[0] & 15) as usize] {
            choice
                .hint
                .push_str(&table[self.sounds[*id as usize].spelling]);
        }
        out.insert(at, choice);
    }

    // Kind 3 has a starting mass of 25 (frequency byte 56). Require
    // corpus evidence and a confident reading of the letter initials.
    pub(super) fn daily_reply(&self, word: &str) -> bool {
        self.rows
            .binary_search_by(|row| row.text.as_ref().cmp(word))
            .is_ok_and(|i| {
                let m = self.rows[i].meta;
                m[0] >> 4 == 3 && m[1] > 56 && m[2] >= 64 && m[3] >= 4
            })
    }

    pub(super) fn contains(&self, word: &str) -> bool {
        self.rows
            .binary_search_by(|row| row.text.as_ref().cmp(word))
            .is_ok()
    }

    // The ordinary lookup filters out weak abbreviations. Keep a
    // small shortlist for the expanded panel, verifying every key.
    pub(super) fn field_initials(&self, trie: &Trie, input: &str, nine: bool) -> Vec<(u16, &str)> {
        let mut hits: Vec<(u16, &str)> = Vec::new();
        let raw = input.as_bytes();
        let n = raw.len();
        if !self.fields
            || !(3..=MAX).contains(&n)
            || raw.iter().all(|&b| b == raw[0])
            || !raw.iter().all(|&b| {
                if nine {
                    (b'2'..=b'9').contains(&b)
                } else {
                    b.is_ascii_lowercase() && !b"aeiouv".contains(&b)
                }
            })
        {
            return hits;
        }
        for &id in &self.buckets[key(raw[0], raw[1], raw[n - 1], nine)] {
            let row = &self.rows[id as usize];
            if row.meta[0] >> 4 != 1
                || row.text.len() != n * 3
                || self.omissions(trie, &row.symbols[..n], raw, nine) > MAX as u8
                || !crate::review::safe_han(&row.text, MAX)
            {
                continue;
            }
            let score = u16::from(row.meta[1]) + u16::from(row.meta[if nine { 3 } else { 2 }]) / 3;
            let i = hits.partition_point(|&(s, _)| s >= score);
            if i < 4 {
                hits.insert(i, (score, &row.text));
                hits.truncate(4);
            }
        }
        hits
    }

    // A user-confirmed prefix can disambiguate a short or repeated
    // suffix. Only domain records qualify. The first few keys route
    // the search, but every selected and remaining key must match.
    pub(super) fn picked_terms(
        &self,
        trie: &Trie,
        head: &str,
        keys: &str,
        input: &str,
        nine: bool,
        hits: &mut Vec<(usize, String)>,
    ) {
        let cut = keys.len();
        let n = cut + input.len();
        if !self.fields
            || cut == 0
            || head.len() != 3 * cut
            || !(1..=8).contains(&input.len())
            || n > MAX
        {
            return;
        }
        let first = self.rows.partition_point(|r| r.text.as_ref() < head);
        let table = if nine { &trie.digits } else { &trie.syllables };
        for row in self.rows[first..]
            .iter()
            .take_while(|r| r.text.starts_with(head))
        {
            if row.text.len() != 3 * n || row.meta[0] >> 4 != 1 {
                continue;
            }
            let initials = row.symbols[..n]
                .iter()
                .map(|&i| table[self.sounds[i as usize].spelling].as_bytes()[0]);
            if initials.eq(keys.bytes().chain(input.bytes()))
                && crate::review::safe_han(&row.text, MAX)
            {
                let score = 192 + 32 * (cut - 1) + row.meta[1] as usize;
                hits.push((score, row.text[head.len()..].to_owned()));
            }
        }
    }

    // PFL1 also contains partial conversation starters. For four
    // characters require an approved one-character ending (meta[4]).
    pub(super) fn spelled_digit_term(&self, trie: &Trie, word: &str, code: &str) -> Option<u64> {
        if !self.fields || !matches!(word.len(), 9 | 12) {
            return None;
        }
        let index = self
            .rows
            .binary_search_by(|r| r.text.as_ref().cmp(word))
            .ok()?;
        let row = &self.rows[index];
        let len = usize::from(row.meta[0] & 15);
        if row.meta[0] >> 4 != 1 || !(3..=4).contains(&len) || len == 4 && row.meta[4] == 0 {
            return None;
        }
        let mut rest = code;
        let mut starts = 0u64;
        for &id in &row.symbols[..len] {
            starts |= 1 << (code.len() - rest.len());
            rest = rest.strip_prefix(trie.digits[self.sounds[id as usize].spelling].as_str())?;
        }
        rest.is_empty().then_some(starts)
    }

    // PFL1 also holds chat replies and context-only suffixes. Only its
    // domain class supplies independent evidence for an abbreviated term.
    pub(super) fn domain_term(&self, word: &str) -> Option<&str> {
        if !self.fields {
            return None;
        }
        let i = self
            .rows
            .binary_search_by(|row| row.text.as_ref().cmp(word))
            .ok()?;
        let row = &self.rows[i];
        (row.meta[0] >> 4 == 1).then_some(&row.text)
    }

    pub(super) fn curated(&self, word: &str) -> bool {
        self.rows
            .binary_search_by(|row| row.text.as_ref().cmp(word))
            .is_ok_and(|i| self.rows[i].meta[0] >> 4 >= 3)
    }

    fn recent(&self, word: &str) -> bool {
        self.rows
            .binary_search_by(|row| row.text.as_ref().cmp(word))
            .is_ok_and(|i| self.rows[i].meta[0] >> 4 == 5)
    }

    /// Empty input means next-word suggestions. In both cases a suffix of the
    /// visible context may supply the first two to eight characters of a reply.
    pub(super) fn suggest<'a>(
        &'a self,
        trie: &Trie,
        code: &str,
        left: &str,
        nine: bool,
        reading: Reading,
        out: &mut Vec<Choice>,
    ) {
        let input = code.as_bytes();
        let n = input.len();
        let exact = matches!(reading, Reading::Exact | Reading::Assembled);
        if n > 0
            && (!(2..=6 * MAX).contains(&n)
                || input.iter().all(|b| *b == input[0])
                || input.iter().any(|b| {
                    if nine {
                        !(b'2'..=b'9').contains(b)
                    } else {
                        !b.is_ascii_lowercase()
                    }
                }))
        {
            return;
        }
        // Keep the first three choices for ambiguous two-key inputs. A
        // letter code with an ordinary full reading is not a shortcut.
        let opening = crate::prediction::at_start(left);
        let brief = n == 2 && (nine || !exact && !matches!(code, "zh" | "ch" | "sh")) && opening;
        // Many numeric codes have several completely spelled readings.
        // Preserve a compact, unambiguous dictionary head above the replies.
        let compact = out.first().is_some_and(|c| {
            c.consumed == n
                && c.hint.is_empty()
                && c.text.chars().count() <= if nine { 3 } else { 2 }
        });
        let stem = compact && !nine && (4..=6).contains(&n);
        let context_len = left.chars().count();
        let mut best: Vec<(i32, &str, usize, bool)> = Vec::with_capacity(5);
        let mut consider = |r: &'a Row, skip: usize| {
            let len = (r.meta[0] & 15) as usize;
            let kind = r.meta[0] >> 4;
            let edited = kind >= 3 && (!self.fields || kind != 5);
            let freq = r.meta[1] as i32;
            let confidence = r.meta[if nine { 3 } else { 2 }] as i32;
            let tail = len - skip;
            let ending = if skip == 0 {
                0
            } else if !(1..=8).contains(&tail) || self.fields && r.meta[3 + tail] == 0 {
                return;
            } else {
                r.meta[3 + tail] as i32
            };
            // All accepted characters are in the three-byte Han range.
            let text = &r.text[skip * 3..];
            let (score, slot) = if self.fields {
                // PFL1 uses separate evidence for alphabetic and numeric
                // abbreviations. Weak suffixes need corroborating context.
                let extra = 24 * skip as i32 + if edited { 32 } else { 0 };
                if n == 0 {
                    if kind != 5 && skip < 4 && context_len != skip && (kind != 0 || ending < 120)
                        || kind == 0 && ending < 76
                    {
                        return;
                    }
                    let longer = context_len != skip;
                    if kind == 5 || kind == 0 && ending < 120 || longer && skip < 5 && tail > 1 {
                        let limit = if kind == 5 {
                            3
                        } else if longer {
                            1
                        } else {
                            2
                        };
                        if !out.iter().take(limit).any(|c| text.starts_with(&c.text)) {
                            return;
                        }
                    }
                    let slot = if tail == 1 {
                        2
                    } else if kind == 5 || longer {
                        3
                    } else if ending >= 120 && skip >= 3 {
                        1
                    } else if ending >= 90 {
                        2
                    } else {
                        3
                    };
                    (ending + freq / 4 + extra, slot)
                } else {
                    if kind == 5 {
                        return;
                    }
                    let missing = self.omissions(trie, &r.symbols[skip..len], input, nine) as i32;
                    if missing > MAX as i32 || !nine && exact && missing > 0 {
                        return;
                    }
                    let pure = missing > 0 && n == tail;
                    let slot = if missing == 0 {
                        let lead = reading == Reading::Assembled
                            && skip == 0
                            && len >= if nine { 5 } else { 4 }
                            && (!nine || n >= 13);
                        usize::from(!lead)
                    } else if skip > 0 {
                        if n >= 3 && ending >= 90 {
                            1
                        } else {
                            3
                        }
                    } else {
                        let threshold = match (nine, n) {
                            (true, 0..=4) => return,
                            (false, 3) => 96,
                            (true, 5) => 36,
                            (true, _) => 8,
                            (false, 4) => 32,
                            _ => 6,
                        };
                        if pure && confidence < threshold {
                            return;
                        }
                        if !nine
                            && opening
                            && reading == Reading::Guessed
                            && len >= 5
                            && confidence >= if pure { 150 } else { 96 }
                        {
                            0
                        } else if nine && pure || n == 3 {
                            4
                        } else {
                            3
                        }
                    };
                    let weight = if missing == 0 {
                        180
                    } else if pure {
                        confidence / 3
                    } else {
                        56 - 3 * missing
                    };
                    (freq + weight + ending / 2 + extra, slot)
                }
            } else if n == 0 {
                let left_len = context_len;
                let recent = kind >= 4 && tail >= 2 && self.recent(text);
                if skip == 2 && left_len > 2
                    || skip < 4 && left_len > skip + 2
                    || !recent && ending < if tail == 1 { 145 } else { 44 }
                    || skip == 2 && !edited && ending < 135
                    || kind == 0 && freq < 55
                {
                    return;
                }
                (
                    ending + freq / 2 + 18 * skip as i32 - if tail == 1 { 48 } else { 0 }
                        + if recent { 158 } else { 0 }
                        + if edited {
                            32
                        } else if kind == 0 {
                            -12
                        } else {
                            0
                        },
                    if recent {
                        4
                    } else if skip >= 3 && ending >= 100 {
                        1
                    } else {
                        3
                    },
                )
            } else {
                let missing = self.omissions(trie, &r.symbols[skip..len], input, nine);
                if missing > MAX as u8
                    || skip == 0 && missing > 0 && len < 3 && !brief
                    || brief && skip == 0 && (freq < 70 || confidence < if nine { 15 } else { 8 })
                    || skip > 0 && ending < 20 && !edited && freq < 56
                {
                    return;
                }
                let full = missing == 0;
                let pure = !full && tail == n;
                if !opening && nine && exact && !full && skip == 0 && n <= 3 {
                    return;
                }
                if !full
                    && skip == 0
                    && !edited
                    && (pure
                        && (if nine {
                            confidence < 16 && n > 3
                        } else {
                            confidence < 6
                        })
                        || nine && !pure && n < 7
                        || freq < 40 && confidence < 65)
                {
                    return;
                }
                if nine && !full && skip == 0 && n == 3 && confidence < 32 && kind < 4 && freq < 76
                {
                    return;
                }
                let weight = if full {
                    140
                } else if pure {
                    confidence / 4
                } else {
                    32 - 4 * missing as i32
                };
                // A reviewed reply that agrees with the visible prefix
                // can finish a stalled numeric lattice. Compete with other
                // replies on the same confidence scale. Never replace a
                // complete conversion or an explicit syllable boundary.
                let finishes = nine
                    && opening
                    && !exact
                    && pure
                    && edited
                    && skip == 0
                    && n >= 4
                    && confidence >= 32
                    && out.first().is_some_and(|c| {
                        c.consumed < n && c.hint.is_empty() && text.starts_with(&c.text)
                    });
                let strength = freq
                    + weight
                    + if finishes { confidence } else { 0 }
                    + if nine && pure && edited && n > 3 {
                        12
                    } else {
                        0
                    }
                    + if kind == 5 {
                        25
                    } else if edited {
                        14
                    } else {
                        0
                    }
                    + ending / 2
                    + 18 * skip as i32;
                let lead = if full {
                    !(compact && exact) && tail >= 3 && (edited || freq >= 70 || ending >= 100)
                } else if finishes {
                    true
                } else if exact || nine || stem {
                    false
                } else if pure {
                    n >= 4 && confidence >= 120 && (edited || freq >= 65)
                } else {
                    // A single missing final is usually a deliberate stem.
                    // Keep its established reading at the head of the list.
                    missing > 1 && tail >= 3 && (edited || freq >= 70 || ending >= 120)
                };
                let pos = if brief && skip == 0 {
                    if nine && exact {
                        4
                    } else {
                        3
                    }
                } else if lead {
                    0
                } else if full || skip > 0 {
                    1
                } else if nine || stem || pure && confidence < 50 {
                    3
                } else {
                    2
                };
                (strength, pos)
            };
            if let Some(i) = best.iter().position(|v| v.1 == text) {
                if best[i].0 >= score {
                    return;
                }
                best.remove(i);
            }
            let i = best.partition_point(|item| item.0 >= score);
            if i < 4 {
                best.insert(
                    i,
                    (
                        score,
                        text,
                        slot,
                        self.fields && n == 0 && edited && ending >= 100,
                    ),
                );
                best.truncate(4);
            }
        };
        if n >= 3 || !self.fields && brief {
            for &id in &self.buckets[key(input[0], input[1], input[n - 1], nine)] {
                consider(&self.rows[id as usize], 0);
            }
        }
        for (i, (start, _)) in left.char_indices().rev().take(8).enumerate().skip(1) {
            let prefix = &left[start..];
            let first = self.rows.partition_point(|row| row.text.as_ref() < prefix);
            for row in self.rows[first..]
                .iter()
                .take_while(|row| row.text.starts_with(prefix))
            {
                consider(row, i + 1);
            }
        }
        let mut next = 0;
        for (_, text, pos, more) in best {
            if self.fields && next != 0 && !more {
                continue;
            }
            let slot = pos.max(next);
            if slot >= 5 || Choice::protect_single(out, n) {
                break;
            }
            // At most one typed conversion or two explicit continuations.
            let stop = if self.fields {
                next > 0 || !more
            } else {
                n == 0
            };
            if let Some(i) = out.iter().position(|v| v.text == text) {
                if i <= slot && out[i].consumed == n && out[i].hint.is_empty() {
                    if stop {
                        break;
                    }
                    next = if self.fields {
                        slot + 1
                    } else {
                        next.max(i + 1)
                    };
                    continue;
                }
                out.remove(i);
            }
            out.insert(slot.min(out.len()), Choice::new(text, n));
            if stop {
                break;
            }
            next = slot + 1;
        }
        if !self.fields && n >= 4 {
            self.completion(trie, input, nine, out);
        }
    }
}
