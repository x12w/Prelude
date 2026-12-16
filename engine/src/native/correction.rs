//! Look up a single mistyped dictionary word at the end of a composition.
//! Twelve base-32 letters fit in one u64. Probe the sorted table directly
//! instead of running sentence decoding or a neural model on each variant.
use super::data::Trie;
pub(super) const LIMIT: usize = 12;

type Index = Vec<(u64, usize)>;

#[derive(Default)]
pub(super) struct Repairs {
    general: Index,
    chat: Index,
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

impl Repairs {
    pub(super) fn new(trie: &Trie) -> Self {
        let mut index = Self::default();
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
