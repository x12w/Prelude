//! Optional PCL1 idioms and indexed lines. A lookup needs actual keys:
//! the previous line can disambiguate a reading, never trigger an idle popup.
use super::data::{digit, invalid, read_blob, t9};
use std::{io, path::Path};

const IDIOM: u8 = 0;
const LINE: u8 = 1;
const TITLE: u8 = 2;
const HEADER: usize = 7;
const MAX_STEPS: usize = 16;
const NONE: u32 = u32::MAX;

pub(super) struct Classics {
    bytes: Vec<u8>,
    readings: Vec<[String; 2]>,
    offsets: Vec<u32>,
    // Share a numeric lookup table between layouts. A bucket alone is
    // never a match: compare the actual letters or digits of every syllable.
    keys: Vec<(u32, u32)>,
    previous: Vec<(u32, u32)>,
}

pub(super) struct Hit {
    pub text: String,
    pub starts: u64,
    pub linked: bool,
    pub complete: bool,
    pub priority: u8,
}

fn extend(key: u32, n: u8) -> u32 {
    key.wrapping_mul(11).wrapping_add(n as u32)
}

fn lookup(rows: &[(u32, u32)], key: u32) -> impl Iterator<Item = u32> + '_ {
    let at = rows.partition_point(|r| r.0 < key);
    rows[at..]
        .iter()
        .take_while(move |r| r.0 == key)
        .take(256)
        .map(|r| r.1)
}

fn number(b: &[u8]) -> u32 {
    u32::from_be_bytes(b[..4].try_into().unwrap())
}

fn pairs(cells: &[u8]) -> impl DoubleEndedIterator<Item = (u16, usize)> + '_ {
    cells.as_chunks::<4>().0.iter().map(|p| {
        (
            u16::from_be_bytes([p[0], p[1]]),
            u16::from_be_bytes([p[2], p[3]]) as usize,
        )
    })
}

impl Classics {
    pub(super) fn load(path: &Path) -> io::Result<Self> {
        Self::parse(read_blob(path, 3 << 20)?)
    }

    fn parse(bytes: Vec<u8>) -> io::Result<Self> {
        let bad = || invalid("invalid PCL1 index");
        if bytes.len() < 10 || &bytes[..4] != b"PCL1" {
            return Err(bad());
        }
        let count = number(&bytes[4..]) as usize;
        let vocab = u16::from_be_bytes([bytes[8], bytes[9]]) as usize;
        if !(1..=100_000).contains(&count) || !(1..=512).contains(&vocab) {
            return Err(bad());
        }
        let mut p = 10;
        let mut readings = Vec::with_capacity(vocab);
        for _ in 0..vocab {
            let n = *bytes.get(p).ok_or_else(bad)? as usize;
            p += 1;
            let token = bytes.get(p..p + n).ok_or_else(bad)?;
            if !(1..=6).contains(&n) || !token.iter().all(u8::is_ascii_lowercase) {
                return Err(bad());
            }
            let text = std::str::from_utf8(token).map_err(|_| bad())?;
            readings.push([text.to_owned(), t9(text)]);
            p += n;
        }
        let mut offsets = Vec::with_capacity(count);
        let mut keys = Vec::with_capacity(count * 2);
        let mut previous = Vec::new();
        for id in 0..count as u32 {
            let meta = bytes.get(p..p + HEADER).ok_or_else(bad)?;
            let (kind, priority, length) = (meta[0], meta[1], meta[2] as usize);
            let next = number(&meta[3..]);
            if kind > TITLE
                || !(1..=100).contains(&priority)
                || !(2..=MAX_STEPS).contains(&length)
                || (kind == IDIOM && (length != 4 || next != NONE))
                || next == id
                || (next != NONE && next as usize >= count)
            {
                return Err(bad());
            }
            offsets.push(p as u32);
            p += HEADER;
            let cells = bytes.get(p..p + length * 4).ok_or_else(bad)?;
            let (mut full, mut brief, mut last) = (1, 1, 0u32);
            for (ch, syllable) in pairs(cells) {
                if !(0x4e00..=0x9fff).contains(&ch) || syllable >= vocab {
                    return Err(bad());
                }
                let digits = &readings[syllable][1];
                full = digits.bytes().fold(full, extend);
                brief = extend(brief, digits.as_bytes()[0]);
                last = last << 16 | ch as u32;
            }
            if length >= 4 {
                keys.push((full, id));
                // Long-tail dictionary idioms are useful when spelled out;
                // many thousands share initials with everyday phrases.
                if priority >= 45 && kind != TITLE && brief != full {
                    keys.push((brief, id));
                }
            }
            if next != NONE {
                previous.push((last, id));
            }
            p += cells.len();
        }
        if p != bytes.len()
            || previous.iter().any(|&(_, i)| {
                let next = number(&bytes[offsets[i as usize] as usize + 3..]);
                bytes[offsets[next as usize] as usize] != LINE
            })
        {
            return Err(bad());
        }
        keys.sort_unstable();
        previous.sort_unstable();
        Ok(Self {
            bytes,
            readings,
            offsets,
            keys,
            previous,
        })
    }

    fn row(&self, id: u32) -> &[u8] {
        let b = &self.bytes[self.offsets[id as usize] as usize..];
        &b[..HEADER + 4 * b[2] as usize]
    }

    fn align(&self, r: &[u8], input: &[u8], nine: bool, linked: bool) -> Option<(u64, bool)> {
        let size = r[2] as usize;
        if input.len() < size || size < 3 {
            return None;
        }
        let short = input.len() == size;
        // Direct matches use either all initials or full syllables. For a
        // verified predecessor allow one initial or a full reading at each
        // position. Keep the consumed offsets for selecting a prefix.
        let mut states = [0u64; super::decode::LIMIT + 1];
        let mut reachable = 1u128;
        let mut full = 0;
        for (_, id) in pairs(&r[HEADER..]) {
            let py = self.readings[id][nine as usize].as_bytes();
            full += py.len();
            let mut next = 0u128;
            // Write to greater offsets only. Walk backwards so this
            // syllable cannot reuse a path created in the same pass.
            while reachable != 0 {
                let at = 127 - reachable.leading_zeros() as usize;
                reachable ^= 1u128 << at;
                if at >= input.len() || input[at] != py[0] {
                    continue;
                }
                let path = states[at] | (1u64 << at);
                if short || linked {
                    states[at + 1] = path;
                    next |= 1u128 << (at + 1);
                }
                if !short && input[at..].starts_with(py) {
                    states[at + py.len()] = path;
                    next |= 1u128 << (at + py.len());
                }
            }
            if next == 0 {
                return None;
            }
            reachable = next;
        }
        (reachable & (1u128 << input.len()) != 0)
            .then_some((states[input.len()], input.len() == full))
    }

    pub(super) fn find(&self, input: &str, context: &str, nine: bool) -> Option<Hit> {
        if !(4..=super::decode::LIMIT).contains(&input.len())
            || !input.bytes().all(|c| {
                if nine {
                    (b'2'..=b'9').contains(&c)
                } else {
                    c.is_ascii_lowercase()
                }
            })
        {
            return None;
        }
        let context = context.trim_end_matches(|c: char| {
            c.is_whitespace() || "，。！？；：、,.!?;:」』”’》".contains(c)
        });
        let mut chars = context.chars().rev();
        let mut best = None;
        if let (Some(b), Some(a)) = (chars.next(), chars.next()) {
            for i in lookup(&self.previous, (a as u32) << 16 | b as u32) {
                let src = self.row(i);
                // A very short title or clause can be the last two
                // characters of an unrelated word. Require a boundary.
                if src[2] == 2 && chars.clone().next().is_some_and(|c| c.is_alphanumeric())
                    || !context
                        .chars()
                        .rev()
                        .take(src[2] as usize)
                        .map(u32::from)
                        .eq(pairs(&src[HEADER..]).rev().map(|(ch, _)| u32::from(ch)))
                {
                    continue;
                }
                let id = number(&src[3..]);
                let r = self.row(id);
                if let Some((starts, full)) = self.align(r, input.as_bytes(), nine, true) {
                    best = Some((id, starts, full));
                    break;
                }
            }
        }
        let linked = best.is_some();
        if !linked {
            let key = input
                .bytes()
                .map(|c| if nine { c } else { digit(c) })
                .fold(1, extend);
            for id in lookup(&self.keys, key) {
                let r = self.row(id);
                if let Some((starts, full)) = self.align(r, input.as_bytes(), nine, false) {
                    if !full && (r[1] < 45 || r[0] == TITLE || nine && r[1] < 85) {
                        continue;
                    }
                    // The index is in descending priority. A complete
                    // spelling wins over a same-code abbreviation.
                    if best.is_none() || full {
                        best = Some((id, starts, full))
                    }
                    if full {
                        break;
                    }
                }
            }
        }
        let (id, starts, complete) = best?;
        let r = self.row(id);
        // Apply the same exclusion rules as other generated phrases.
        // Every code point was validated against the BMP Han range at load.
        let text: String = pairs(&r[HEADER..])
            .map(|(ch, _)| char::from_u32(ch as u32).unwrap())
            .collect();
        crate::review::eligible(&text).then_some(Hit {
            text,
            starts,
            linked,
            complete,
            priority: r[1],
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample() -> Vec<u8> {
        let mut b = b"PCL1\0\0\0\x02\0\x05\x02ju\x03tou\x04wang\x04ming\x03yue".to_vec();
        for (text, next) in [("疑是地上霜", 1u32), ("举头望明月", NONE)] {
            b.extend([LINE, 64, 5]);
            b.extend(next.to_be_bytes());
            for (syllable, c) in text.chars().enumerate() {
                b.extend((c as u16).to_be_bytes());
                b.extend((syllable as u16).to_be_bytes());
            }
        }
        b
    }

    #[test]
    fn validates_the_entire_optional_index() {
        let good = sample();
        for end in 0..good.len() {
            assert!(Classics::parse(good[..end].to_vec()).is_err());
        }
        let mut extra = good.clone();
        extra.push(0);
        assert!(Classics::parse(extra).is_err());
        let at = good.len() - 54;
        for (pos, byte) in [
            (0, 0),
            (10, 0),
            (11, b'1'),
            (at, IDIOM),
            (at + 1, 0),
            (at + 2, 17),
            (at + 6, 2),
            (at + 6, 0),
            (at + 7, 0),
            (at + 10, 5),
            (at + 27, TITLE),
        ] {
            let mut bad = good.clone();
            bad[pos] = byte;
            assert!(Classics::parse(bad).is_err(), "{pos}");
        }
    }

    #[test]
    fn validates_the_previous_clause_and_every_syllable() {
        let mut good = sample();
        // Only the second clause has this reading.
        let at = good.len() - 54;
        good[at + 10] = 4;
        let index = Classics::parse(good).unwrap();
        let left = "床前明月光，疑是地上霜。\n";
        for (code, starts) in [
            ("jtwmy", 31),
            ("jutouwmy", 1 | 4 | 32 | 64 | 128),
            ("jutouwangmingyue", 1 | 4 | 32 | 512 | 8192),
        ] {
            for (k, nine) in [(code.to_owned(), false), (t9(code), true)] {
                let hit = index.find(&k, left, nine).unwrap();
                assert!(hit.linked);
                assert_eq!(hit.text, "举头望明月");
                assert_eq!(hit.starts, starts);
                assert_eq!(hit.complete, code.len() == 16);
            }
        }
        assert!(!index.find("jtwmy", "只是地上霜。", false).unwrap().linked);
        assert!(!index.find("jtwmy", "上霜", false).unwrap().linked);
        assert!(index.find("jutouwmy", "", false).is_none());
        // Same T9 digits are not a valid match on a QWERTY keyboard.
        assert_eq!(t9("jtwmy"), t9("ktwmy"));
        for code in [
            "ktwmy", "jtwmyy", "jtwm", "jtw'y", "jttwmy", "Jtwmy", "举头", "",
        ] {
            assert!(index.find(code, left, false).is_none(), "{code}");
        }
    }

    #[test]
    fn keeps_the_last_key_of_a_maximum_length_match() {
        let mut b = b"PCL1\0\0\0\x01\0\x01\x04ming".to_vec();
        b.extend([LINE, 64, 16]);
        b.extend(NONE.to_be_bytes());
        for _ in 0..16 {
            b.extend([0x66, 0x0e, 0, 0]);
        }
        let repeated = Classics::parse(b.clone()).unwrap();
        assert!(repeated.find(&"ming".repeat(16), "", false).is_none());
        let start = b.len() - 64;
        for (cell, ch) in b[start..]
            .as_chunks_mut::<4>()
            .0
            .iter_mut()
            .zip("明铭鸣名".repeat(4).chars())
        {
            cell[..2].copy_from_slice(&(ch as u16).to_be_bytes());
        }
        let index = Classics::parse(b).unwrap();
        let hit = index.find(&"ming".repeat(16), "", false).unwrap();
        assert!(hit.complete);
        assert_eq!(hit.starts, 0x1111_1111_1111_1111);
        assert!(index.find(&"ming".repeat(17), "", false).is_none());
    }
}
