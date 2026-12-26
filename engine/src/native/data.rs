//! Portable, read-only indexes. The OS input method owns one copy, shared by
//! all its clients. No paths in a client process are searched for user data.
use super::initials::{Initials, NineSource};
use super::model::Model;
use super::spelling::Spelling;
use super::words::Words;
use std::{
    fs,
    io::{self, Read},
    path::Path,
    sync::{Arc, OnceLock},
};

pub(super) fn invalid(s: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, s)
}

pub(super) fn read_blob(path: &Path, limit: usize) -> io::Result<Vec<u8>> {
    let file = fs::File::open(path)?;
    let size = file.metadata()?.len();
    if size > limit as u64 {
        return Err(invalid("large resource"));
    }
    let mut data = Vec::with_capacity(size as usize);
    file.take(limit as u64 + 1).read_to_end(&mut data)?;
    if data.len() > limit {
        return Err(invalid("large resource"));
    }
    Ok(data)
}

#[derive(Clone, Copy)]
pub(super) struct Node {
    pub syllable: u16,
    first: u32,
    offset: u32,
}

pub(super) struct Trie {
    pub syllables: Vec<String>,
    pub digits: Vec<String>,
    nodes: Vec<Node>,
    pool: Vec<u8>,
    layered: bool,
    // The dominant reading is loaded lazily for alphabetic input.
    primary: OnceLock<Vec<(f32, u32)>>,
    // Reverse lookup for the desktop learner. Static readings only, no client
    // or history data in the shared dictionary.
    by_letter: OnceLock<Vec<(char, u16, f32)>>,
}

pub(super) fn t9(s: &str) -> String {
    s.bytes()
        .map(|c| b"22233344455566677778889999"[(c - b'a') as usize] as char)
        .collect()
}

fn u32at(buf: &[u8]) -> u32 {
    u32::from_le_bytes(buf[..4].try_into().unwrap())
}

impl Trie {
    fn parse(mut data: Vec<u8>) -> io::Result<Self> {
        let layered = data.starts_with(b"PYP2");
        if data.len() < 12 || (!layered && &data[..4] != b"PYP1") {
            return Err(invalid("bad pinyin header"));
        }
        let len = u32at(&data[4..]) as usize;
        let count = u32at(&data[8..]) as usize;
        if !(1..=32768).contains(&len)
            || !(2..=1_000_000).contains(&count)
            || data.len() < 12 + len + (count + 1) * 10
        {
            return Err(invalid("invalid pinyin size"));
        }
        let syllables: Vec<String> = std::str::from_utf8(&data[12..12 + len])
            .map_err(|_| invalid("invalid syllables"))?
            .split(' ')
            .map(str::to_owned)
            .collect();
        if !syllables.windows(2).all(|pair| pair[0] < pair[1])
            || syllables
                .iter()
                .any(|s| s.is_empty() || s.len() > 8 || !s.bytes().all(|c| c.is_ascii_lowercase()))
        {
            return Err(invalid("invalid syllables"));
        }
        let digits = syllables.iter().map(|s| t9(s)).collect();
        let pool_start = 12 + len + (count + 1) * 10;
        let nodes: Vec<_> = data[12 + len..pool_start]
            .as_chunks::<10>()
            .0
            .iter()
            .map(|n| Node {
                syllable: u16::from_le_bytes([n[0], n[1]]),
                first: u32at(&n[2..]),
                offset: u32at(&n[6..]),
            })
            .collect();
        data.drain(..pool_start);
        data.shrink_to_fit();
        let mut end = 0;
        for (i, pair) in nodes.windows(2).enumerate() {
            let (n, next) = (pair[0], pair[1]);
            if n.syllable as usize >= syllables.len()
                || n.first as usize <= i
                || n.first > next.first
                || next.first as usize > count
                || n.offset as usize != end
                || next.offset as usize > data.len()
            {
                return Err(invalid("bad trie offset"));
            }
            while end < next.offset as usize {
                let row = &data[end..next.offset as usize];
                if row.len() < 6 || layered && row[4] & 0xc0 == 0xc0 {
                    return Err(invalid("bad word flag"));
                }
                let size = if layered { row[4] & 63 } else { row[4] } as usize;
                if size == 0
                    || row.len() < 5 + size
                    || !(-100.0..=0.0).contains(&f32::from_bits(u32at(row)))
                {
                    return Err(invalid("bad word record"));
                }
                let text = &row[5..5 + size];
                if text.contains(&0) || std::str::from_utf8(text).is_err() {
                    return Err(invalid("invalid word"));
                }
                end += text.len() + 5;
            }
        }
        if nodes[0].first != 1
            || nodes[count].first as usize != count
            || end != data.len()
            || data.is_empty()
        {
            return Err(invalid("trailing pinyin data"));
        }
        Ok(Self {
            syllables,
            digits,
            nodes,
            pool: data,
            layered,
            primary: OnceLock::new(),
            by_letter: OnceLock::new(),
        })
    }

    // Index by the same CJK range as the character model. Each entry stores
    // the highest log frequency and the syllable node it belongs to.
    fn primary_readings(&self) -> Vec<(f32, u32)> {
        let mut primary = vec![(f32::NEG_INFINITY, 0); 0xa000 - 0x4e00];
        for (node, _) in self.children(0) {
            for (word, prior) in self.readings(node, false) {
                if let Some(slot) = Self::single(word).and_then(|c| primary.get_mut(Self::index(c)))
                {
                    if prior > slot.0 {
                        *slot = (prior, node as u32);
                    }
                }
            }
        }
        primary
    }

    fn index(c: char) -> usize {
        (c as usize).wrapping_sub(0x4e00)
    }

    fn single(word: &str) -> Option<char> {
        let ch = word.chars().next()?;
        (ch.len_utf8() == word.len()).then_some(ch)
    }

    /// How much of the character-only score should yield to the actual
    /// pronunciation? Leave ordinary variants and aliases within 10x alone.
    /// At 1000x (e.g. 不/fou) use the reading frequency on its own.
    pub(super) fn reading_discount(
        &self,
        word: &str,
        prior: f32,
        keys: &str,
        previous: Option<char>,
    ) -> f32 {
        let primary = self.primary.get_or_init(|| self.primary_readings());
        let Some((best, _)) = Self::single(word).and_then(|c| primary.get(Self::index(c))) else {
            return 0.;
        };
        let discount = ((best - prior) / std::f32::consts::LN_10 - 1.) * 0.5;
        if discount <= 0. {
            return 0.;
        }
        // A word spanning the cursor can confirm a less common pronunciation,
        // e.g. 首 + du should still give 都 while 我 + di should not give 的.
        if let Some(prev) = previous {
            let node = primary.get(Self::index(prev)).map_or(0, |&(_, id)| id);
            let prefix = keys.trim_end_matches('\'');
            if node != 0
                && self.children(node as usize).any(|(child, id)| {
                    self.syllables[id as usize].starts_with(prefix)
                        && self
                            .readings(child, false)
                            .any(|(w, _)| w.strip_prefix(prev) == Some(word))
                })
            {
                return 0.;
            }
        }
        discount.min(1.)
    }

    pub fn children(&self, id: usize) -> impl Iterator<Item = (usize, u16)> + '_ {
        (self.nodes[id].first as usize..self.nodes[id + 1].first as usize)
            .map(move |i| (i, self.nodes[i].syllable))
    }

    pub fn words(&self, id: usize) -> impl Iterator<Item = (&str, f32)> {
        self.readings(id, true)
    }

    pub fn readings(&self, id: usize, chat: bool) -> impl Iterator<Item = (&str, f32)> {
        let mut rows =
            &self.pool[self.nodes[id].offset as usize..self.nodes[id + 1].offset as usize];
        let skip = if !self.layered {
            0
        } else if chat {
            64
        } else {
            128
        };
        let mask = if self.layered { 63 } else { 255 };
        std::iter::from_fn(move || loop {
            if rows.is_empty() {
                return None;
            }
            let end = (rows[4] & mask) as usize + 5;
            let (row, next) = rows.split_at(end);
            rows = next;
            if row[4] & skip == 0 {
                return Some((
                    std::str::from_utf8(&row[5..]).unwrap(),
                    f32::from_bits(u32at(row)),
                ));
            }
        })
    }
}

/// Sorted (key, word, weight) rows. Keep only byte offsets, including for
/// replacement Wubi tables, instead of allocating a String per column.
pub(super) struct Table {
    text: String,
    starts: Vec<u32>,
}

impl Table {
    fn load(path: &Path) -> io::Result<Self> {
        let text = String::from_utf8(read_blob(path, 16 << 20)?)
            .map_err(|_| invalid("invalid text table encoding"))?;
        if text.is_empty() || text.contains('\0') {
            return Err(invalid("invalid text table"));
        }
        let mut starts = Vec::new();
        let mut offset = 0;
        let mut prev = "";
        for row in text.split_inclusive('\n') {
            let mut fields = row.trim_end().split('\t');
            let key = fields.next().unwrap_or("");
            let word = fields.next().unwrap_or("");
            if key < prev
                || key.is_empty()
                || word.is_empty()
                || word.len() > 256
                || fields.next().and_then(|s| s.parse::<u64>().ok()).is_none()
                || fields.next().is_some()
            {
                return Err(invalid("bad table row"));
            }
            prev = key;
            starts.push(offset);
            offset += row.len() as u32;
        }
        starts.push(offset);
        Ok(Self { text, starts })
    }

    fn row(&self, i: usize) -> &str {
        self.text[self.starts[i] as usize..self.starts[i + 1] as usize].trim_end()
    }

    pub fn lookup<'a>(
        &'a self,
        key: &'a str,
        prefix: bool,
    ) -> impl Iterator<Item = (&'a str, &'a str, u64)> {
        let n = self.starts.len() - 1;
        let i = self.starts[..n]
            .partition_point(|&pos| self.text[pos as usize..].split_once('\t').unwrap().0 < key);
        (i..n).map_while(move |i| {
            let (k, rest) = self.row(i).split_once('\t')?;
            if k != key && !(prefix && k.starts_with(key)) {
                return None;
            }
            let (word, w) = rest.split_once('\t')?;
            Some((k, word, w.parse().ok()?))
        })
    }
}

impl Table {
    /// Single characters filed under exactly this key.
    pub fn lookup_single<'a>(&'a self, key: &'a str) -> impl Iterator<Item = &'a str> {
        self.lookup(key, false)
            .map(|(_, w, _)| w)
            .filter(|w| w.chars().count() == 1)
    }
}

type Shortcuts = std::collections::HashMap<String, String>;

/// Models are immutable. The optional, explicitly supplied phrase table is
/// shared between sessions and replaced atomically on settings changes.
pub struct Resources {
    pub(super) desktop: std::sync::OnceLock<Box<dyn super::desktop::Desktop>>,
    pub(super) assist: super::desktop::Assist,
    shortcuts: std::sync::OnceLock<std::sync::RwLock<Shortcuts>>,
    pub(super) english: super::english::EnglishSource,
    pub(super) exits: std::sync::OnceLock<Box<dyn Fn(bool) -> super::ExitAction + Send + Sync>>,
    pub(super) undo_pick: std::sync::OnceLock<Box<dyn Fn() -> bool + Send + Sync>>,
    pub(super) trie: Trie,
    pub(super) repairs: super::correction::Repairs,
    pub(super) model: Model,
    pub(super) links: Table,
    pub(super) wubi: Table,
    pub(super) rare: Option<Table>,
    pub(super) words: Option<Words>,
    pub(super) spelling: Option<Spelling>,
    pub(super) initials: Option<Initials>,
    pub(super) nine: NineSource,
    pub(super) keys: super::segments::KeySource,
    pub(super) continuations: super::continuations::Source,
    pub(super) dialogue: Option<super::dialogue::Dialogue>,
    pub(super) fields: Option<super::dialogue::Dialogue>,
}

impl Resources {
    /// Alternatives for a particular character, with their dictionary priors.
    /// Built only when an opted-in desktop has an actual record to align.
    pub fn pronunciations(&self, ch: char) -> impl Iterator<Item = (&str, f32)> {
        let trie = &self.trie;
        let rows = trie.by_letter.get_or_init(|| {
            let mut rows = Vec::new();
            for (node, id) in trie.children(0) {
                for (word, prior) in trie.readings(node, false) {
                    if let Some(letter) = Trie::single(word) {
                        rows.push((letter, id, prior));
                    }
                }
            }
            rows.sort_unstable_by_key(|&(letter, id, _)| (letter, id));
            rows
        });
        let start = rows.partition_point(|r| r.0 < ch);
        rows[start..]
            .iter()
            .take_while(move |r| r.0 == ch)
            .map(|&(_, id, prior)| (trie.syllables[id as usize].as_str(), prior))
    }

    /// Log prior of a candidate on its own. Used only to disambiguate
    /// speculative personal abbreviations, never to rescore the full beam.
    pub fn text_prior(&self, text: &str) -> f32 {
        self.model.score(Default::default(), text).1
    }

    pub fn is_syllable(&self, keys: &str) -> bool {
        self.trie
            .syllables
            .binary_search_by(|s| s.as_str().cmp(keys))
            .is_ok()
    }

    pub fn load(dir: &Path) -> io::Result<Arc<Self>> {
        let model = Model::load(&dir.join("sentence.bin"))?;
        // A phone keyboard has far less memory. Its assets are recognizable by
        // the nine-key model, so keep every network quantized next to that.
        let compact = dir.join("nine-initials.bin").try_exists()?;
        let words = dir.join("words.bin");
        let words = if model.order() == 5 && words.try_exists()? {
            Some(Words::load(&words, compact)?)
        } else {
            None
        };
        let trie = Trie::parse(read_blob(&dir.join("pinyin.bin"), 32 << 20)?)?;
        let rare = dir.join("rare.tsv");
        let rare = if rare.try_exists()? {
            Some(Table::load(&rare)?)
        } else {
            None
        };
        let spelling = dir.join("spelling.bin");
        let spelling = if model.order() == 5 && spelling.try_exists()? {
            Some(Spelling::load(&spelling, &trie, &model, compact)?)
        } else {
            None
        };
        let initials = dir.join("initials.bin");
        let initials = match &spelling {
            Some(s) if initials.try_exists()? => Some(Initials::load(&initials, s)?),
            _ => None,
        };
        Ok(Arc::new(Self {
            shortcuts: std::sync::OnceLock::new(),
            desktop: std::sync::OnceLock::new(),
            assist: super::desktop::Assist::load(dir),
            english: super::english::EnglishSource::new(dir),
            exits: std::sync::OnceLock::new(),
            undo_pick: std::sync::OnceLock::new(),
            repairs: super::correction::Repairs::new(&trie),
            // A missing or invalid optional phrase table must not disable typing.
            keys: super::segments::KeySource::new(dir),
            continuations: super::continuations::Source::new(dir),
            dialogue: super::dialogue::Dialogue::load(&dir.join("dialogue-zh.bin"), &trie, false)
                .ok(),
            fields: super::dialogue::Dialogue::load(&dir.join("fields-zh.bin"), &trie, true).ok(),
            trie,
            model,
            words,
            spelling,
            initials,
            nine: NineSource::new(dir),
            rare,
            links: Table::load(&dir.join("links.tsv"))?,
            wubi: Table::load(&dir.join("wubi.tsv"))?,
        }))
    }

    pub fn order(&self) -> usize {
        self.model.order()
    }

    pub(super) fn shortcut(&self, keys: &str) -> Option<String> {
        self.shortcuts.get()?.read().ok()?.get(keys).cloned()
    }

    /// One exact lowercase key sequence and one short single-line phrase per
    /// row. Reject malformed updates without partially replacing the old table.
    pub fn set_shortcuts(&self, rows: &str) -> bool {
        if rows.len() > 256 * 1024 {
            return false;
        }
        let mut next = Shortcuts::new();
        for line in rows.lines() {
            let Some((key, word)) = line.split_once('\t') else {
                return false;
            };
            if key.is_empty()
                || key.len() > 32
                || !key.bytes().all(|b| b.is_ascii_lowercase())
                || word.trim().is_empty()
                || word.chars().count() > 64
                || word.chars().any(char::is_control)
                || next.len() >= 1000
                || next.insert(key.into(), word.into()).is_some()
            {
                return false;
            }
        }
        let Ok(mut current) = self.shortcuts.get_or_init(Default::default).write() else {
            return false;
        };
        *current = next;
        true
    }

    pub fn has_word_model(&self) -> bool {
        self.words.is_some()
    }

    pub fn has_spelling_model(&self) -> bool {
        self.spelling.is_some()
    }

    pub fn has_initials_model(&self) -> bool {
        self.initials.is_some()
    }
}
