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
    read_file(&fs::File::open(path)?, limit)
}

pub(super) fn read_file(file: &fs::File, limit: usize) -> io::Result<Vec<u8>> {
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
    // Offsets of compound entries and short particle collocations.
    // Sorted by text, with no copy of the words or session data.
    compounds: Vec<u32>,
    // Loaded lazily. Shared by all keyboards for lexical evidence only.
    primary: OnceLock<Vec<(f32, u32)>>,
    // Reverse lookup for the desktop learner. Static readings only, no client
    // or history data in the shared dictionary.
    by_letter: OnceLock<Vec<(char, u16, f32)>>,
}

pub(super) fn digit(c: u8) -> u8 {
    b"22233344455566677778889999"[(c - b'a') as usize]
}
pub(super) fn t9(s: &str) -> String {
    s.bytes().map(|c| digit(c) as char).collect()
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
        let mut compounds = Vec::new();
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
                let compound = matches!(size, 12 | 15 | 18)
                    || (size == 9 && text.ends_with("地".as_bytes()))
                    || (size == 6
                        && (text.starts_with("得".as_bytes()) || text.ends_with("得".as_bytes())));
                if compound && (!layered || row[4] & 128 == 0) {
                    compounds.push(end as u32);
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
        compounds.sort_unstable_by_key(|&offset| Self::compound(&data, offset));
        Ok(Self {
            compounds,
            syllables,
            digits,
            nodes,
            pool: data,
            layered,
            primary: OnceLock::new(),
            by_letter: OnceLock::new(),
        })
    }

    fn compound(pool: &[u8], offset: u32) -> &[u8] {
        let row = &pool[offset as usize..];
        &row[5..5 + (row[4] & 63) as usize]
    }

    pub(super) fn has_compound(&self, word: &str) -> bool {
        self.compounds
            .binary_search_by(|&offset| Self::compound(&self.pool, offset).cmp(word.as_bytes()))
            .is_ok()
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

    pub(super) fn dominant(&self, ch: char) -> Option<(f32, usize)> {
        let &(prior, node) = self
            .primary
            .get_or_init(|| self.primary_readings())
            .get(Self::index(ch))?;
        (node != 0).then_some((prior, node as usize))
    }

    pub(super) fn sound(&self, ch: char) -> Option<u16> {
        Some(self.nodes[self.dominant(ch)?.1].syllable)
    }

    // A rare pair can be much more characteristic than two frequent
    // characters that happen to share the same initials. Compare its
    // frequency to the geometric mean of the individual frequencies.
    // This only affects the supplementary words behind the sentence beam.
    pub(super) fn cohesion(&self, word: &str, prior: f32) -> f32 {
        let mut sum = 0.;
        let mut count = 0;
        for ch in word.chars() {
            let Some((p, _)) = self.dominant(ch) else {
                return 0.;
            };
            sum += p;
            count += 1;
        }
        (prior - sum / count as f32).clamp(-4., 3.)
    }

    /// Locate a recently selected word in the trie. A continuation
    /// still has to spell this exact text, not just a homophone.
    pub(super) fn selected_node(&self, word: &str) -> Option<usize> {
        let mut chars = word.chars();
        let mut node = self.dominant(chars.next()?)?.1;
        for ch in chars {
            let id = self.sound(ch)?;
            node = self.children(node).find(|&(_, i)| i == id)?.0;
        }
        Some(node)
    }

    // Use the word's own frequency at the dominant reading. Other words
    // at this node are homophones, not evidence for this spelling.
    pub(super) fn frequent_word(&self, text: &str, floor: f32) -> bool {
        self.selected_node(text).is_some_and(|node| {
            self.words(node)
                .any(|(word, prior)| word == text && prior >= floor)
        })
    }

    // The particle/compound table is intentionally sparse for short
    // entries. Verify the text in the base trie before displacing a
    // two- or three-character word with a guessed abbreviation.
    pub(super) fn known_word(&self, text: &str) -> bool {
        self.has_compound(text)
            || matches!(text.len(), 6 | 9) && self.selected_node(text)
                .is_some_and(|node| self.words(node).any(|(word, _)| word == text))
    }

    // A T9 word such as 西安 supports xi among the many readings of 94.
    // Only use an intact pronunciation, excluding initials and repairs.
    pub(super) fn leading_reading(&self, word: &str, mut digits: &str) -> Option<u16> {
        let mut first = None;
        for ch in word.chars() {
            let id = self.sound(ch)?;
            first.get_or_insert(id);
            digits = digits.strip_prefix(self.digits[id as usize].as_str())?;
            digits = digits.strip_prefix('\'').unwrap_or(digits);
        }
        first.filter(|_| digits.is_empty())
    }

    fn index(c: char) -> usize {
        (c as usize).wrapping_sub(0x4e00)
    }

    fn single(word: &str) -> Option<char> {
        let ch = word.chars().next()?;
        (ch.len_utf8() == word.len()).then_some(ch)
    }

    /// Prove both halves of an offered alternative still fit the raw
    /// letters. Only the dominant dictionary reading is used for this
    /// fallback. No inserted letters or arbitrary last-syllable completions.
    pub(super) fn aligns(&self, word: &str, keys: &str, repair: bool) -> bool {
        if word.is_empty()
            || keys.is_empty()
            || keys.len() >= 64
            || !keys.bytes().all(|b| b.is_ascii_lowercase())
        {
            return false;
        }
        // Bit i means that the previous character can end at byte i.
        let mut positions = 1u64;
        let mut full = String::with_capacity(if repair { keys.len() + 1 } else { 0 });
        for ch in word.chars() {
            let Some((_, node)) = self.dominant(ch) else {
                return false;
            };
            let syllable = &self.syllables[self.nodes[node].syllable as usize];
            if repair {
                full.push_str(syllable);
            }
            let mut next = 0u64;
            while positions != 0 {
                let i = positions.trailing_zeros() as usize;
                positions &= positions - 1;
                let rest = &keys[i..];
                if !rest.is_empty() && rest.as_bytes()[0] == syllable.as_bytes()[0] {
                    next |= 1 << (i + 1);
                    if rest.starts_with(syllable) {
                        next |= 1 << (i + syllable.len());
                    }
                    if matches!(syllable.get(..2), Some("zh" | "ch" | "sh"))
                        && rest.as_bytes().get(1) == Some(&b'h')
                    {
                        next |= 1 << (i + 2);
                    }
                }
            }
            if next == 0 && !repair {
                return false;
            }
            positions = next;
        }
        positions & (1 << keys.len()) != 0
            || repair && super::correction::one_edit(keys.as_bytes(), full.as_bytes())
    }

    /// A one-key syllable (e.g. 啊 on 2) is not evidence of a switch
    /// to initials. At least one character must need an omitted final.
    pub(super) fn digit_cut(&self, word: &str, keys: &str) -> bool {
        word.chars().count() == keys.len()
            && word.chars().zip(keys.bytes()).any(|(ch, digit)| {
                !self.children(0).any(|(node, id)| {
                    self.digits[id as usize].as_bytes() == [digit]
                        && self
                            .words(node)
                            .any(|(text, _)| Trie::single(text) == Some(ch))
                })
            })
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

    pub fn lookup<'a: 'k, 'k>(
        &'a self,
        key: &'k str,
        prefix: bool,
    ) -> impl Iterator<Item = (&'a str, &'a str, u64)> + 'k {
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
    pub(super) exact: Option<super::exact::ExactWords>,
    pub(super) fields: Option<super::dialogue::Dialogue>,
    pub(super) classics: Option<super::classics::Classics>,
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
        // Validate the optional index before allocating the rest of the
        // keyboard. Compact bundles release its record pool immediately.
        let exact = super::exact::ExactWords::load(&dir.join("exact-zh.bin"), compact).ok();
        let words = dir.join("words.bin");
        let words = if model.order() == 5 && words.try_exists()? {
            let mut model = Words::load(&words, compact)?;
            if compact {
                model.spans = super::phrases::Spans::load(&dir.join("nine-spans.bin")).ok();
            }
            Some(model)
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
            exact,
            fields: super::dialogue::Dialogue::load(&dir.join("fields-zh.bin"), &trie, true).ok(),
            classics: super::classics::Classics::load(&dir.join("classics.bin")).ok(),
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
