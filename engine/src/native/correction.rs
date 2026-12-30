//! Bounded correction indexes. Look up a final dictionary word directly,
//! or cover the composition with complete syllables and a single edit.
//! Neither route reruns the sentence decoder on spelling variants.
use super::data::Trie;
pub(super) const LIMIT: usize = 12;

type Index = Vec<(u64, usize)>;
const HORIZONTAL_SLIP: u8 = 18;

#[derive(Default)]
pub(super) struct Repairs {
    general: Index,
    chat: Index,
    // Packed raw keys, syllable ID and edit cost in tenths. Zero is literal.
    syllables: Vec<(u64, u16, u8)>,
    roots: Vec<usize>,
}

fn pack(bytes: &[u8], prefix: u64) -> u64 {
    bytes
        .iter()
        .fold(prefix, |code, &c| (code << 5) | (c - b'a' + 1) as u64)
}

// Same stagger as Android's Engine.keyDistance. Distances <= 1.2 keys.
const NEAR: [&[u8]; 26] = [
    b"qws", b"hvn", b"fxv", b"ersfx", b"wrsd", b"rtdgc", b"tyfhv", b"yugjb", b"uojk", b"uihkn",
    b"iojlm", b"opk", b"kn", b"jbm", b"ipkl", b"ol", b"wa", b"etdf", b"weadz", b"ryfg", b"yihj",
    b"gcb", b"qeas", b"dzc", b"tugh", b"sx",
];

/// Verify a previously offered correction after its *literal* prefix
/// was chosen. Never consume an unrelated last initial as an extra key.
pub(super) fn one_edit(typed: &[u8], full: &[u8]) -> bool {
    if typed.len() < 4 || typed.len().abs_diff(full.len()) > 1 {
        return false;
    }
    let i = typed.iter().zip(full).take_while(|(a, b)| a == b).count();
    let (a, b) = (&typed[i..], &full[i..]);
    if a.len() == b.len() {
        (a.len() >= 2 && a[0] == b[1] && a[1] == b[0] && a[2..] == b[2..])
            || (i > 0
                && !a.is_empty()
                && a[0].is_ascii_lowercase()
                && NEAR[(a[0] - b'a') as usize].contains(&b[0])
                && a[1..] == b[1..])
    } else if a.len() < b.len() {
        i > 0 && !a.is_empty() && a == &b[1..]
    } else {
        i > 0 && a[0] == typed[i - 1] && &a[1..] == b
    }
}

impl Repairs {
    pub(super) fn new(trie: &Trie) -> Self {
        let mut index = Self::default();
        index.roots.resize(trie.syllables.len(), 0);
        for (node, id) in trie.children(0) {
            index.roots[id as usize] = node;
            index.index_syllable(id, trie.syllables[id as usize].as_bytes());
        }
        index.syllables.sort_unstable();
        index.syllables.dedup_by_key(|e| (e.0, e.1));
        index.collect(trie, 0, 0, 0);
        index.general.sort_unstable();
        index.chat.sort_unstable();
        index
    }

    fn collect(&mut self, trie: &Trie, parent: usize, prefix: u64, length: usize) {
        for (node, id) in trie.children(parent) {
            let syllable = trie.syllables[id as usize].as_bytes();
            let len = length + syllable.len();
            if len > LIMIT {
                continue;
            }
            let code = pack(syllable, prefix);
            // Only common multi-character words are safe to auto-correct.
            if parent != 0 {
                let common = |chat| {
                    trie.readings(node, chat)
                        .next()
                        .is_some_and(|(_, p)| p > -13.5)
                };
                if common(false) {
                    self.general.push((code, node));
                }
                if common(true)
                    && !trie
                        .readings(node, false)
                        .take(3)
                        .eq(trie.words(node).take(3))
                {
                    self.chat.push((code, node));
                }
            }
            self.collect(trie, node, code, len);
        }
    }

    pub(super) fn contains(&self, raw: &[u8]) -> bool {
        raw.len() <= LIMIT
            && self
                .general
                .binary_search_by_key(&pack(raw, 0), |e| e.0)
                .is_ok()
    }

    pub(super) fn spells(&self, raw: &[u8], node: usize) -> bool {
        raw.len() <= LIMIT && self.general.binary_search(&(pack(raw, 0), node)).is_ok()
    }

    pub(super) fn visit(&self, raw: &[u8], mut found: impl FnMut(usize, f32, bool)) {
        let mut probe = |code, cost, chat| {
            let index = if chat { &self.chat } else { &self.general };
            let at = index.partition_point(|&(key, _)| key < code);
            for &(key, node) in &index[at..] {
                if key != code {
                    break;
                }
                found(node, cost, chat);
            }
        };
        let code = pack(raw, 0);
        // Preserve the onset apart from transpositions. A final consonant
        // may start the next word (nihaom), so don't delete it speculatively.
        for i in 1..raw.len() {
            let shift = 5 * (raw.len() - 1 - i);
            let end = code & ((1 << shift) - 1);
            let prefix = code >> (shift + 5);
            let letter = raw[i];
            let repeated = letter == raw[i - 1];
            if repeated {
                // Deleting either of two identical keys restores the same
                // reading. Let colloquial words compete here, without
                // overriding a common complete spelling or other repairs.
                let single = (prefix << shift) | end;
                probe(single, 3.5, false);
                probe(single, 4.5, true);
            } else if shift > 0 {
                probe((prefix << shift) | end, 6.0, false);
            }
            for &near in NEAR[(letter - b'a') as usize] {
                probe((pack(&[near], prefix) << shift) | end, 6., false);
            }
            if !repeated {
                let pair = pack(&[letter, raw[i - 1]], prefix >> 5);
                probe((pair << shift) | end, 3.0, false);
            }
            if raw.len() < LIMIT {
                let tail = code & ((1 << (shift + 5)) - 1);
                for missing in b'a'..=b'z' {
                    let cost = if missing == raw[i - 1] { 4.5 } else { 5.5 };
                    probe(
                        (pack(&[missing], prefix) << (shift + 5)) | tail,
                        cost,
                        false,
                    );
                }
            }
        }
    }
}

// A syllable has at most six letters, plus one accidental repeat.
const MAX_TYPED: usize = 7;

#[derive(Clone, Copy)]
struct Match {
    id: u16,
    end: usize,
    cost: u8,
}

pub(super) struct Lattice<'a> {
    roots: &'a [usize],
    trie: &'a Trie,
    rows: Vec<Vec<Match>>,
    // Bit 0 permits a literal suffix, bit 1 requires one correction.
    suffix: Vec<u8>,
    budget: usize,
}

impl Repairs {
    fn index_syllable(&mut self, id: u16, py: &[u8]) {
        if py.len() >= MAX_TYPED || !py.iter().any(|c| b"aeiouv".contains(c)) {
            // A stand-alone n/m is also an initial. Never spend the one
            // correction on a sentence made up of those abbreviations.
            return;
        }
        let mut add = |keys: &[u8], cost| self.syllables.push((pack(keys, 0), id, cost));
        add(py, 0);
        if py.len() == 1 {
            return;
        }
        let mut v = py.to_vec();
        for (i, &key) in py.iter().enumerate() {
            v.insert(i, key);
            add(&v, 16);
            v.remove(i);
            if i == 0 {
                continue;
            }
            if key != py[i - 1] {
                v.swap(i - 1, i);
                add(&v, 14);
                v.swap(i - 1, i);
            }
            v.remove(i);
            add(
                &v,
                if key == b'h' {
                    // z/zh, c/ch and s/sh commonly collapse in speech.
                    6
                } else if v.len() == 1 {
                    32
                } else {
                    24
                },
            );
            v.insert(i, key);
            for &near in NEAR[(key - b'a') as usize] {
                v[i] = near;
                // Horizontal slips are closer than the diagonals on a
                // staggered keyboard. Do not discard the latter.
                let horizontal = b"qwertyuiop asdfghjkl zxcvbnm"
                    .windows(2)
                    .any(|pair| pair == [key, near] || pair == [near, key]);
                add(&v, if horizontal { HORIZONTAL_SLIP } else { 28 });
            }
            v[i] = key;
        }
    }

    // Prefer the least expensive single edit. With repeated keys,
    // keep the longest repaired syllable that leaves a readable onset.
    pub(super) fn opening(&self, trie: &Trie, raw: &[u8]) -> Option<(usize, usize)> {
        let mut best = None;
        let mut code = 0;
        for end in 1..=raw.len().min(MAX_TYPED) {
            code = pack(&raw[end - 1..end], code);
            if end < 2 || matches!(raw.get(end), Some(b'i' | b'u' | b'v')) {
                continue;
            }
            let at = self.syllables.partition_point(|s| s.0 < code);
            for &(k, id, cost) in &self.syllables[at..] {
                if k != code {
                    break;
                }
                if cost > 0 && cost < 32 {
                    let node = self.roots[id as usize];
                    let Some((_, prior)) = trie.readings(node, false).next() else {
                        continue;
                    };
                    let key = (cost, std::cmp::Reverse(end), -prior, node);
                    if best.is_none_or(|b| key < b) {
                        best = Some(key);
                    }
                }
            }
        }
        best.map(|(_, end, _, node)| (node, end.0))
    }

    /// Build only suffixes that can actually reach the last *typed* key.
    /// In particular, several abbreviated syllables cannot each borrow
    /// a missing vowel. Rows and bit offsets are in the original spelling.
    // A first syllable with one adjacent-key error may still look like
    // an initial and a second syllable. Do not relax the full decoder.
    pub(super) fn adjacent(&self, raw: &[u8], mut visit: impl FnMut(usize, usize)) {
        let mut code = 0;
        for (i, &key) in raw.iter().take(MAX_TYPED).enumerate() {
            code = pack(&[key], code);
            if i == 0 {
                continue;
            }
            let at = self.syllables.partition_point(|s| s.0 < code);
            for &(k, id, cost) in &self.syllables[at..] {
                if k != code {
                    break;
                }
                if cost == HORIZONTAL_SLIP {
                    visit(self.roots[id as usize], i + 1);
                }
            }
        }
    }

    pub(super) fn lattice<'a>(&'a self, trie: &'a Trie, raw: &[u8]) -> Option<Lattice<'a>> {
        let n = raw.len();
        let mut rows = vec![Vec::new(); n];
        let mut suffix = vec![0u8; n + 1];
        suffix[n] = 1;
        for start in (0..n).rev() {
            let mut code = 0;
            for end in start + 1..=n.min(start + MAX_TYPED) {
                code = pack(&raw[end - 1..end], code);
                if suffix[end] == 0 {
                    continue;
                }
                let first = self.syllables.partition_point(|e| e.0 < code);
                for &(key, id, cost) in &self.syllables[first..] {
                    if key != code {
                        break;
                    }
                    if cost != 0 && suffix[end] & 1 == 0 {
                        continue;
                    }
                    suffix[start] |= if cost == 0 { suffix[end] } else { 2 };
                    rows[start].push(Match { id, end, cost });
                }
            }
        }
        (suffix[0] & 2 != 0).then_some(Lattice {
            roots: &self.roots,
            trie,
            rows,
            suffix,
            budget: 4096,
        })
    }
}

impl Lattice<'_> {
    /// Walk only dictionary prefixes, with at most one changed syllable
    /// per path. Feed all reachable word endings to the small repair beam.
    pub(super) fn visit(
        &mut self,
        pos: usize,
        used: bool,
        mut word: impl FnMut(usize, usize, u64, f32),
    ) {
        self.walk(0, pos, 0, 0, used, &mut word);
    }

    fn walk(
        &mut self,
        node: usize,
        pos: usize,
        starts: u64,
        cost: u8,
        used: bool,
        word: &mut impl FnMut(usize, usize, u64, f32),
    ) {
        if starts.count_ones() >= 16 {
            return;
        }
        let starts = starts | (1 << pos);
        for i in 0..self.rows[pos].len() {
            let m = self.rows[pos][i];
            if used && (m.cost != 0 || self.suffix[m.end] & 1 == 0) {
                continue;
            }
            if self.budget == 0 {
                return;
            }
            self.budget -= 1;
            let child = if node == 0 {
                self.roots[m.id as usize]
            } else if let Some((child, _)) = self.trie.children(node).find(|&(_, id)| id == m.id) {
                child
            } else {
                continue;
            };
            let next_cost = cost + m.cost;
            word(child, m.end, starts, next_cost as f32 * 0.1);
            if m.end < self.rows.len() {
                self.walk(child, m.end, starts, next_cost, used || m.cost != 0, word);
            }
        }
    }
}
