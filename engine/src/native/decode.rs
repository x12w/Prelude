//! Bounded search for system keyboards. Words and hypotheses borrow the
//! read-only trie. Only the short list survives a keystroke.
use super::{
    data::Trie,
    dialogue::Reading,
    model::{History, Model},
    segments::Input,
    Resources,
};
use crate::pinyin::INITIALS;

/// Context-dependent values belong to the session, including while a
/// background request is in flight. Superseded requests cannot publish them.
#[derive(Clone)]
pub(super) struct Predictions {
    next: std::sync::Arc<Vec<(String, f32)>>,
    rows: super::words::Prefixes,
    pub(super) digits: Option<std::sync::Arc<super::initials::DigitFrame>>,
}

impl Predictions {
    pub(super) fn new(data: &Resources, context: &str) -> Self {
        Self {
            next: std::sync::Arc::new(data.next_words(context)),
            rows: Default::default(),
            digits: None,
        }
    }
}

// A decoded alignment uses one bit per key. Keep additional raw keys in
// the editor until the user chooses a prefix, without growing that search.
pub const LIMIT: usize = 64;
pub(super) const COMPOSE_LIMIT: usize = 4 * LIMIT;
const RANKED: usize = 45;
// Base log-frequency range for a two-character dictionary entry.
const WORD_FLOOR: f32 = -14.4;
const WORD_RANGE: f32 = 1.7;
const COMMON_WORD: f32 = WORD_FLOOR + WORD_RANGE;
// Preserve exact single characters even when the sentence beam is full.
// The largest T9 syllable group in the pinned dictionary has 419 readings.
const EXACT_LIMIT: usize = 512;

#[derive(Debug, Clone)]
pub struct Choice {
    pub text: String,
    pub consumed: usize,
    pub hint: String,
}

impl Choice {
    /// Do not drop a full-span single character from the first five to
    /// display a longer guess for the same short code.
    pub(super) fn protect_single(out: &[Self], n: usize) -> bool {
        n > 0
            && out.get(4).is_some_and(|c| {
                c.consumed == n && c.hint.is_empty() && c.text.chars().count() == 1
            })
    }

    // Reserve the earlier completion. A second suggestion with an
    // untyped ending can yield to a literal whole word or a common reply.
    pub(super) fn spare_completion(row: &[Self]) -> Option<usize> {
        let first = row.iter().take(9).position(|c| !c.hint.is_empty())?;
        ((first + 1).max(4)..row.len().min(9))
            .rev()
            .find(|&i| !row[i].hint.is_empty())
    }

    pub(super) fn new(text: &str, consumed: usize) -> Self {
        Self {
            text: text.into(),
            consumed,
            hint: String::new(),
        }
    }

    pub(super) fn covered_pair(&self, row: &[Choice]) -> bool {
        self.text.chars().count() == 2
            && row.iter().any(|p| {
                p.consumed == 1 && p.text.chars().count() == 1 && self.text.starts_with(&p.text)
            })
    }

    // An explicit alternative cut, such as 是 · s' beside 是 from sh,
    // represents keys already typed. It is not a suggested completion.
    pub(super) fn is_opening(&self, keys: &str) -> bool {
        self.consumed < keys.len()
            && (self.hint.is_empty()
                || self.hint.strip_suffix('\'')
                    == Some(keys[..self.consumed].trim_end_matches('\'')))
    }
}

#[derive(Clone, Copy)]
struct Edge<'a> {
    end: usize,
    word: &'a str,
    lexical: f32,
    penalty: f32,
    starts: u64,
}

fn colloquial(s: &str) -> bool {
    s.starts_with(['我', '你', '咱', '您', '谁', '哎', '哦', '嗯'])
        || s.ends_with(['吧', '吗', '呢', '呀', '啊', '哦', '啦', '么', '嘛'])
}

/// The compact trie omits some legitimate homophones. A known reading
/// assembled by the model must not lose first place merely because only
/// its rival survived dictionary pruning. Never emit text from this set.
fn known_homophone(text: &str) -> bool {
    static TERMS: std::sync::OnceLock<Vec<&str>> = std::sync::OnceLock::new();
    TERMS
        .get_or_init(|| {
            include_str!("../../../prediction/homophones.txt")
                .lines()
                .collect()
        })
        .binary_search(&text)
        .is_ok()
}

impl Edge<'_> {
    fn frequency_confidence(&self) -> f32 {
        let threshold = WORD_FLOOR - 1.1 * (self.starts.count_ones() as f32 - 2.);
        ((self.lexical - threshold) / WORD_RANGE).clamp(0., 1.)
    }

    // A pair of common characters (e.g. 方的) is not necessarily as likely
    // as an attested word (反对) for the same initials. The shorter the
    // input, the less reliable the character model is on its own.
    fn abbreviation_bonus(&self, model: &Model, lm: f32, cold: bool) -> f32 {
        let confidence = self.frequency_confidence();
        if confidence == 0. || self.end > 6 {
            return 0.;
        }
        // Do not subtract a positive contribution from the preceding text.
        let (prior, scale) = if cold {
            (lm, 1.)
        } else {
            (lm.min(model.score(History::default(), self.word).1), 0.8)
        };
        let (bonus, weight) = if self.end == 2 {
            (1.8, 0.56)
        } else {
            (1.3, 0.52)
        };
        // At four or more keys a conversational clause often has the
        // same initials as a fixed expression. Keep its model score.
        let scale = if self.end >= 4 { scale * 0.25 } else { scale };
        scale * confidence * (bonus + weight * (self.lexical - prior))
    }

    // A character LM may strongly prefer a sequence of individually common
    // characters to a much more frequent word with the same spelling.
    // Interpolate towards the word prior only for well-attested, fully
    // spelled words. Longer entries have naturally lower corpus frequencies.
    fn word_confidence(&self, start: usize, n: usize, complete: bool) -> f32 {
        let syllables = self.starts.count_ones();
        if syllables < 2 || self.penalty != 0. {
            return 0.;
        }
        // The more surrounding keys we have, the more informative the
        // sentence model becomes. Avoid accumulating a bonus at every
        // interior word boundary in long sentences.
        let other = start + (n - self.end);
        let local = (18usize.saturating_sub(other) as f32 / 11.).min(1.);
        let scale = if start > 0 && self.end < n { 0.5 } else { 1. };
        let independent = if !complete {
            0.
        } else if syllables >= 3 {
            0.9
        } else {
            0.6
        };
        self.frequency_confidence() * (local * scale).max(independent)
    }
}

struct Search<'a> {
    input: &'a str,
    trie: &'a Trie,
    t9: bool,
    chat: bool,
    initials_only: bool,
    allow_tail: bool,
    mixed: bool,
    edges: Vec<Edge<'a>>,
    completions: Vec<(&'a str, f32, &'a str)>,
    // Independently ranked dictionary entries which may miss the beam.
    independent: Vec<Edge<'a>>,
    start: usize,
}

/// Two digits are far more often one syllable than a word. Only a likely word
/// in this context should come first.
const NUMERIC_INITIALS: f32 = 5.;

impl<'a> Search<'a> {
    // An intact rival the length of the leading syllable (e.g. 西安
    // beside 先 on 9426) is strong evidence for another pronunciation.
    // Overlapping words only support a cut, not a particular homophone.
    fn opening_support(
        &self,
        choices: &[Choice],
        partial: &[(Edge<'_>, f32)],
        first: usize,
        tails: u128,
        clean: bool,
        digit_prefix: bool,
    ) -> (Option<u16>, Option<usize>) {
        let (input, n) = (self.input, self.input.len());
        if !self.t9 {
            // Require agreement between several mixed-spelling paths.
            if !clean && !self.initials_only && first == 1 && choices.len() >= 3 {
                let supported = choices[0]
                    .text
                    .chars()
                    .next()
                    .filter(|&ch| {
                        choices[..3]
                            .iter()
                            .all(|c| c.consumed == n && c.text.starts_with(ch))
                    })
                    .and_then(|ch| self.trie.sound(ch));
                return (supported, None);
            }
            return (None, None);
        }
        if !clean || digit_prefix {
            return (None, None);
        }
        let mut strong = None;
        if self.trie.digits.iter().any(|k| k == input) {
            strong = choices
                .iter()
                .take(18)
                .filter(|c| c.consumed == n && c.hint.is_empty() && c.text.chars().count() > 1)
                .find_map(|c| self.trie.leading_reading(&c.text, input));
        }
        let words = partial
            .iter()
            .map(|(e, _)| e)
            .filter(|e| {
                e.penalty == 0.
                    && e.lexical >= COMMON_WORD
                    && e.starts.count_ones() >= 2
                    && tails >> e.end & 1 != 0
            })
            .map(|e| (e, (e.starts & (e.starts - 1)).trailing_zeros() as usize));
        let alternatives = words.clone().filter(|(_, end)| *end != first);
        let strong = strong.or_else(|| {
            alternatives
                .clone()
                .filter(|(e, _)| e.end == first)
                .max_by(|a, b| a.0.lexical.total_cmp(&b.0.lexical))
                .and_then(|(e, _)| self.trie.leading_reading(e.word, &input[..e.end]))
        });
        let backed = strong
            .map(|id| {
                let len = self.trie.digits[id as usize].len();
                len + usize::from(input.as_bytes().get(len) == Some(&b'\''))
            })
            .or_else(|| {
                alternatives
                    .filter(|(e, _)| e.starts.count_ones() == 2)
                    .max_by(|a, b| a.0.lexical.total_cmp(&b.0.lexical))
                    .map(|(_, end)| end)
            });
        // When a wider beam promotes 西安 over 先, the xi cut becomes
        // first. Keep the evidence for xi among the homophones of 94 in
        // either order. A mere prefix match cannot establish a reading.
        let preferred = strong.or_else(|| {
            let head = choices
                .first()
                .filter(|c| c.consumed == n && c.hint.is_empty())?;
            words
                .filter(|(e, end)| {
                    *end == first
                        && e.end <= 6
                        && e.starts.count_ones() == 2
                        && head.text.starts_with(e.word)
                        && self.trie.digits.iter().any(|k| k == &input[..e.end])
                })
                .max_by(|a, b| a.0.lexical.total_cmp(&b.0.lexical))
                .and_then(|(e, _)| self.trie.leading_reading(e.word, &input[..e.end]))
        });
        (preferred, backed)
    }

    /// A mixed word can lose to a correction which folds two initials
    /// into a single syllable. Require two fully typed syllables and an
    /// unambiguous reading. A half-typed final is not a full syllable.
    fn mixed_word(&self) -> Option<Edge<'a>> {
        let mut matches = self.edges.iter().filter(|edge| {
            let size = edge.starts.count_ones() as usize;
            if edge.end != self.input.len() || size < 4 || edge.word.chars().count() != size {
                return false;
            }
            let mut bits = edge.starts;
            let mut full = 0;
            while bits != 0 {
                let from = bits.trailing_zeros() as usize;
                bits &= bits - 1;
                let to = (bits.trailing_zeros() as usize).min(edge.end);
                let part = &self.input[from..to];
                if INITIALS.contains(&part) {
                    continue;
                }
                if self
                    .trie
                    .syllables
                    .binary_search_by(|s| s.as_str().cmp(part))
                    .is_err()
                {
                    return false;
                }
                full += 1;
            }
            full >= 2 && size - full >= 2
        });
        let term = *matches.next()?;
        matches.all(|edge| edge.word == term.word).then_some(term)
    }

    /// Everyday words with one digit per syllable, e.g. 76 for 什么.
    fn numeric_initials(&mut self, node: usize, pos: usize, starts: u64) {
        let keys = self.input.as_bytes();
        let starts = starts | (1 << pos);
        for (child, id) in self.trie.children(node) {
            if self.trie.digits[id as usize].as_bytes()[0] != keys[pos] {
                continue;
            }
            if pos + 1 < keys.len() {
                self.numeric_initials(child, pos + 1, starts);
                continue;
            }
            for (word, lexical) in self.trie.readings(child, self.chat).take(12) {
                self.edges.push(Edge {
                    end: keys.len(),
                    word,
                    lexical,
                    penalty: NUMERIC_INITIALS,
                    starts,
                });
            }
        }
    }

    // Match complete syllables, initials and unfinished tails in the same
    // traversal. E.g. "n" can be BOTH a syllable (嗯) and an initial (你).
    fn visit(&mut self, node: usize, pos: usize, starts: u64, penalty: f32) {
        if starts.count_ones() >= 16 || self.edges.len() >= 8192 {
            return;
        }
        let starts = starts | (1 << pos);
        let input = self.input;
        let rest = &input[pos..];
        let codes = if self.t9 {
            &self.trie.digits
        } else {
            &self.trie.syllables
        };
        let part = rest.split_once('\'').map_or(rest, |r| r.0);
        for (child, id) in self.trie.children(node) {
            let code = codes[id as usize].as_str();
            if code.as_bytes()[0] != rest.as_bytes()[0] {
                continue;
            }
            let mut routes = [(0usize, 0f32); 3];
            if part.starts_with(code) {
                routes[0] = (code.len(), 0.);
            } else if code.starts_with(part)
                && !part.is_empty()
                && (rest.len() == part.len() || (!self.t9 && INITIALS.contains(&part)))
            {
                let penalty = if part.len() == 1 {
                    2.1
                } else if !self.t9
                    && self
                        .trie
                        .syllables
                        .binary_search_by(|s| s.as_str().cmp(part))
                        .is_ok()
                {
                    // niha can finish 你好, but meiti must keep 媒体
                    // ahead of 每天 when a complete word is available.
                    if self.allow_tail && self.start == 0 && node != 0 && part.len() == 2 {
                        2.5
                    } else {
                        4.25
                    }
                } else {
                    1.15
                };
                routes[0] = (part.len(), penalty);
            }
            if !self.t9 && code.len() > 1 && part.len() > 1 && INITIALS.contains(&&code[..1]) {
                routes[1] = (1, 3.15);
                if code.len() > 2
                    && part.len() > 2
                    && code.as_bytes()[1] == b'h'
                    && code.as_bytes()[0] != b'h'
                    && part.starts_with(&code[..2])
                {
                    routes[2] = (2, 2.1);
                }
            }
            // In mixed input an, er and ou can be reduced to a/e/o,
            // even when that key is also a syllable on its own.
            if self.mixed && code.len() > 1 && part.len() > 1 && code.starts_with(['a', 'e', 'o']) {
                routes[1] = (1, 2.1);
            }
            for (size, cost) in routes {
                if size == 0 {
                    continue;
                }
                let mut end = pos + size;
                if input.as_bytes().get(end) == Some(&b'\'') {
                    end += 1;
                }
                // In an unbroken run of initials, treating zh/ch/sh or hm
                // as one syllable should not automatically beat two words.
                let penalty = penalty
                    + if self.initials_only && size == 1 && cost > 0. {
                        -1.5
                    } else {
                        cost
                    };
                let take = if self.start == 0 { 90 } else { 24 };
                // A mixed remainder (e.g. z + ming) may have a real
                // dictionary word outside the sentence beam. Keep its
                // reading, but never reinterpret an unfinished final.
                let independent = self.start == 0
                    && node != 0
                    && if self.t9 {
                        penalty == 0. && starts.count_ones() == 2
                    } else {
                        penalty != 0.
                            && (size == code.len()
                                || size == 1
                                || INITIALS.contains(&&code[..size]))
                    };
                for (word, lexical) in self.trie.readings(child, self.chat).take(take) {
                    let edge = Edge {
                        end,
                        word,
                        lexical,
                        penalty,
                        starts,
                    };
                    if independent {
                        self.independent.push(edge);
                    }
                    self.edges.push(edge);
                }
                if end < input.len() {
                    self.visit(child, end, starts, penalty);
                } else if self.start == 0 && penalty == 0. && input.len() >= 2 {
                    for (next, id) in self.trie.children(child) {
                        let hint = codes[id as usize].as_str();
                        self.completions.extend(
                            self.trie
                                .readings(next, self.chat)
                                .take(2)
                                .map(|(word, score)| (word, score, hint)),
                        );
                    }
                }
            }
        }
    }
}

struct RepairReference {
    natural: f32,
    exact: bool,
    // A dictionary repair which won the initial ranking.
    word: Option<String>,
}

#[derive(Clone, Copy, Default)]
struct Path<'a> {
    history: History,
    score: f32,
    adjustment: f32,
    deferred_prior: f32,
    exact: bool,
    prev: usize,
    rank: usize,
    word: &'a str,
    first: &'a str,
    first_end: usize,
    // Absolute raw-key offsets. Includes syllables inside a single word.
    starts: u64,
    hash: u64,
}

impl<'a> Path<'a> {
    // A doubled full syllable is easy to misread as a different word on
    // T9. Require both the character and its entire key span to agree at
    // the join of two distinct two-syllable words, not just the initial.
    fn repeats_boundary(self, input: &str, edge: Edge, start: usize) -> bool {
        if self.prev != 0
            || !self.exact
            || self.starts.count_ones() != 2
            || edge.starts.count_ones() != 2
            || edge.lexical < WORD_FLOOR
            || self.word == edge.word
        {
            return false;
        }
        let last = (self.starts & (self.starts - 1)).trailing_zeros() as usize;
        let next = (edge.starts & (edge.starts - 1)).trailing_zeros() as usize;
        start >= last + 3
            && input[last..start] == input[start..next]
            && self.word.chars().next_back() == edge.word.chars().next()
    }

    fn text(self, beams: &[Vec<Self>]) -> String {
        let mut pieces = Vec::new();
        let mut step = self;
        while !step.word.is_empty() {
            pieces.push(step.word);
            step = beams[step.prev][step.rank];
        }
        pieces.reverse();
        pieces.concat()
    }
}

fn retain<'a>(beam: &mut Vec<Path<'a>>, limit: usize, path: Path<'a>) {
    if beam.len() == limit && beam[limit - 1].score >= path.score {
        return;
    }
    // The same text may come from a phrase, single characters, or two
    // different syllable boundaries. Don't let it occupy the whole beam.
    if let Some(i) = beam.iter().position(|p| p.hash == path.hash) {
        if beam[i].score >= path.score {
            return;
        }
        beam.remove(i);
    }
    let i = beam.partition_point(|p| p.score >= path.score);
    beam.insert(i, path);
    beam.truncate(limit);
}

fn add(choices: &mut Vec<Choice>, text: &str, end: usize) {
    if choices.len() < RANKED && !choices.iter().any(|item| item.text == text) {
        choices.push(Choice::new(text, end));
    }
}

fn text_hash(seed: u64, word: &str) -> u64 {
    word.bytes()
        .fold(seed, |h, b| h.wrapping_mul(257).wrapping_add(b as u64))
}

// Only the matched text and its syllable boundaries survive a keystroke.
// Do not retain a search beam, a user's context, or a second prediction.
pub(super) struct Spelling {
    text: String,
    starts: u64,
}

pub(super) struct Remainder {
    pub(super) keys: String,
    spelling: Spelling,
    fallback: bool,
}

impl Spelling {
    // Offer at most eight verified characters together. Use the actual
    // next syllable's start, including when initials take one or two keys.
    fn leading_phrase(&self) -> Option<Choice> {
        let cut = (1..LIMIT)
            .filter(|&i| self.starts & (1 << i) != 0)
            .take(8)
            .last()?;
        let count = (self.starts & ((1 << cut) - 1)).count_ones() as usize;
        let (end, _) = self.text.char_indices().nth(count)?;
        (count >= 2).then(|| Choice::new(&self.text[..end], cut))
    }

    pub(super) fn after(&self, word: &str, cut: usize, rest: &str) -> Option<Remainder> {
        let starts = self.starts.checked_shr(cut as u32)?;
        if starts & 1 == 0 {
            return None;
        }
        // One numeric syllable can replace two initials (93 = ye or w d).
        // Locate the suffix by the original key boundary. When the chosen
        // word differs, prefer a fresh decoding with that word as context.
        let consumed = self.starts.count_ones() - starts.count_ones();
        let (boundary, _) = self.text.char_indices().nth(consumed as usize)?;
        Some(Remainder {
            keys: rest.into(),
            spelling: Self {
                text: self.text[boundary..].into(),
                starts,
            },
            fallback: &self.text[..boundary] != word,
        })
    }
}

#[derive(PartialEq)]
enum DigitOpening {
    Ordinary,
    AfterPick,
    ColdSentence,
}

pub(super) enum Source<'a> {
    Lexicon,
    Dialogue,
    Partial {
        suffix: Option<&'a Remainder>,
        digits: Option<&'a str>,
        selected: &'a str,
        spelled_prefix: bool,
    },
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum Keyboard {
    Desktop,
    Touch,
    Nine,
}

// Compare real words over the same leading syllables independently of the
// sentence suffix. Only borrowed, bounded shortlists live during decoding.
#[derive(Default)]
struct Openings<'a> {
    singles: Vec<(&'a str, usize, f32)>,
    words: Vec<(&'a str, usize, f32)>,
}

struct OpeningTerms<'a> {
    words: Vec<(&'a str, usize, f32)>,
    specific: Vec<(&'a str, usize, f32)>,
}

#[derive(Clone, Copy)]
struct Cut {
    end: usize,
    full: bool,
    // A full second syllable is stronger evidence than merely being able
    // to continue with initials, e.g. xi + an rather than xia + n.
    exact_tail: bool,
}

// De-duplicate by both glyph and consumed keys. The bit for each
// length is sufficient even for the editor's maximum-size input.
struct OpeningQueue<'a> {
    seen: std::collections::HashMap<&'a str, u64>,
    choices: Vec<Choice>,
    aliases: u64,
    input: &'a str,
}
impl<'a> OpeningQueue<'a> {
    fn take<'b: 'a>(&mut self, from: &mut impl Iterator<Item = (&'b str, usize)>, count: usize) {
        let end = self.choices.len().saturating_add(count);
        for (word, cut) in from {
            let span = 1u64 << (cut - 1);
            let mask = self.seen.entry(word).or_default();
            let alias = *mask != 0;
            if alias
                && (*mask & span != 0
                    || self.aliases & span == 0
                    || word.chars().count() != 1
                    || cut == self.input.len())
            {
                continue;
            }
            *mask |= span;
            let mut choice = Choice::new(word, cut);
            if alias {
                choice.hint = format!("{}'", self.input[..cut].trim_end_matches('\''));
            }
            self.choices.push(choice);
            if self.choices.len() == end {
                break;
            }
        }
    }
}

impl<'a> Openings<'a> {
    const KEEP: usize = 6;

    fn offer(&mut self, word: &'a str, end: usize, syllables: usize, score: f32) {
        // Offset some of the frequency drop for each extra syllable.
        let score = score + 0.8 * (syllables - 1) as f32;
        let bucket = if syllables == 1 {
            &mut self.singles
        } else {
            &mut self.words
        };
        if score < -13.
            || (bucket.len() == Self::KEEP && score <= bucket[Self::KEEP - 1].2)
            || word.chars().count() != syllables
        {
            return;
        }
        if let Some(i) = bucket.iter().position(|c| c.0 == word) {
            if bucket[i].2 >= score {
                return;
            }
            bucket.remove(i);
        }
        let at = bucket.partition_point(|c| c.2 >= score);
        bucket.insert(at, (word, end, score));
        bucket.truncate(Self::KEEP);
    }
}

// Keep complete readings and hints in place in the first 20 positions.
// A duplicate may have a different syllable boundary (e.g. T9 9 vs 96).
// Never replace that path or change how many keys it consumes.
fn rank_openings(
    choices: &mut Vec<Choice>,
    n: usize,
    mut slot: usize,
    picks: impl IntoIterator<Item = Choice>,
) {
    slot = slot.min(choices.len());
    for c in picks {
        let pos = match choices.iter().position(|v| v.text == c.text) {
            Some(i) if i < slot || choices[i].consumed != c.consumed => continue,
            Some(i) => i,
            None => {
                let i = slot.max(20).min(choices.len());
                choices.insert(i, c);
                i
            }
        };
        while slot < pos && choices[slot].consumed == n {
            slot += 1;
        }
        if slot < pos {
            choices.swap(slot, pos);
        }
        slot += 1;
    }
    choices.truncate(RANKED);
}

// Extra dictionary readings can push the only single-character cut
// past the first page. Prefer replacing a redundant prefix slot. Keep
// the first five and at least one multi-character opening in place.
fn keep_opening(choices: &mut [Choice], n: usize, end: usize, restore: bool) {
    if end == 0 || end >= n {
        return;
    }
    let Some(at) = choices
        .iter()
        .take(RANKED)
        .position(|c| c.consumed == end && c.text.chars().count() == 1)
    else {
        return;
    };
    if at < 9 {
        return;
    }
    let mut words = (0..9).filter(|&i| {
        let c = &choices[i];
        c.consumed < n && c.hint.is_empty() && c.text.chars().count() > 1
    });
    words.next();
    if let Some(slot) = words.next_back().filter(|&i| i >= 5) {
        choices.swap(slot, at);
    } else if restore {
        if let Some(slot) = (5..9)
            .rev()
            .find(|&i| choices[i].consumed == n && choices[i].hint.is_empty())
        {
            choices[slot..=at].rotate_right(1);
        }
    }
}

// The digit model proposes only fully aligned Chinese strings. Once the
// first word/character is tapped, the continuation can come from another
// hypothesis in the visible portion of the original list.
fn refine_initial_page(choices: &mut [Choice], n: usize) {
    let aligned = |c: &Choice| c.consumed == n && c.hint.is_empty() && c.text.len() == 3 * n;
    if choices.len() <= 9 || !aligned(&choices[0]) {
        return;
    }
    let first = choices[0].text.as_bytes()[..6].to_owned();
    let mut slot = 18;
    for i in 18..choices.len().min(RANKED) {
        if aligned(&choices[i]) && choices[i].text.as_bytes().starts_with(&first) {
            if i > slot {
                choices[slot..=i].rotate_right(1);
            }
            slot += 3;
            if slot >= 36 {
                break;
            }
        }
    }
    if n < 6 {
        return;
    }
    // A single syllable and a real word remain one tap away. Spend only
    // redundant cuts on further interpretations of the *entire* code.
    // Preserve both the opening word and the longest aligned cut of
    // the leading sentence. Either can be a useful correction boundary.
    let longest = choices[..9]
        .iter()
        .filter(|c| {
            c.consumed < n
                && c.hint.is_empty()
                && c.text.len() == c.consumed * 3
                && choices[0].text.starts_with(&c.text)
        })
        .map(|c| c.consumed)
        .max();
    let mut single = false;
    let mut word = false;
    for i in 0..9 {
        let c = &choices[i];
        if c.consumed >= n || !c.hint.is_empty() {
            continue;
        }
        let covered = if c.consumed == 1 {
            &mut single
        } else {
            &mut word
        };
        if !*covered
            || i < 6
            || n == 6 && i < 7
            || Some(c.consumed) == longest && choices[0].text.starts_with(&c.text)
        {
            *covered = true;
            continue;
        }
        let Some(j) = choices
            .iter()
            .enumerate()
            .take(if n >= 7 { 36 } else { 18 })
            .skip(9)
            .find(|(_, v)| aligned(v))
            .map(|(i, _)| i)
        else {
            break;
        };
        choices.swap(i, j);
    }
}

// The first page borrows complete alternatives from the next six
// positions. Fill those from the already ranked paths first.
const DIGIT_WINDOW: usize = 15;

// On a complete numeric sentence, retain a single, a word and the
// longest usable cut. Let other complete readings precede repeated
// alternative cuts or a speculative continuation beyond the input.
fn full_digit_page(choices: &mut [Choice], n: usize) {
    if choices.len() <= 9
        || n < 8
        || choices[0].consumed != n
        || !choices[0].hint.is_empty()
        || choices[0].text.chars().count() < 3
    {
        return;
    }
    let complete = |c: &Choice| c.consumed == n && c.hint.is_empty() && c.text.len() >= 9;
    let longest = choices[..9]
        .iter()
        .enumerate()
        .filter(|(_, c)| {
            c.consumed < n && c.hint.is_empty() && choices[0].text.starts_with(&c.text)
        })
        .max_by_key(|(_, c)| c.consumed)
        .map(|(i, _)| i);
    let mut single = false;
    let mut word = false;
    let mut wanted = 9;
    let mut swaps = 0;
    for i in 0..9 {
        let c = &choices[i];
        if c.consumed == n {
            if i < 4 || c.hint.is_empty() || !c.text.starts_with(&choices[0].text) {
                continue;
            }
        } else {
            let seen = if c.text.chars().count() == 1 {
                &mut single
            } else {
                &mut word
            };
            if !std::mem::replace(seen, true) || Some(i) == longest || i < 5 {
                continue;
            }
        }
        while wanted < choices.len().min(DIGIT_WINDOW) && !complete(&choices[wanted]) {
            wanted += 1;
        }
        if wanted >= choices.len().min(DIGIT_WINDOW) {
            break;
        }
        choices.swap(i, wanted);
        wanted += 1;
        swaps += 1;
        if swaps == 2 {
            break;
        }
    }
}

// Share four prefix slots with any short choices the decoder already put
// among the protected readings. For one-initial-per-digit input, bring the
// winning sentence's own cuts forward within existing prefix slots only.
fn prefix_slots(choices: &mut [Choice], first: usize, n: usize, aligned: bool) -> usize {
    let early = choices[..first].iter().filter(|c| c.consumed < n).count();
    let room = 4usize.saturating_sub(early);
    if aligned && room > 0 {
        let mut slot = first;
        for i in first..choices.len().min(20) {
            let c = &choices[i];
            if c.consumed >= n
                || c.consumed != c.text.chars().count()
                || !choices[0].text.starts_with(&c.text)
            {
                continue;
            }
            while slot < i && choices[slot].consumed >= n {
                slot += 1;
            }
            choices.swap(slot, i);
            slot += 1;
        }
    }
    room
}

impl<'a> Search<'a> {
    fn openings(&self, partial: &[(Edge<'a>, f32)], cuts: &[usize], starts: u64) -> Openings<'a> {
        let mut out = Openings::default();
        let mut exact = None;
        for &(edge, score) in partial {
            let size = edge.starts.count_ones() as usize;
            if size > 3
                || cuts.get(size) != Some(&edge.end)
                || edge.starts != starts & ((1 << edge.end) - 1)
            {
                continue;
            }
            // Use the actual reading prior, not the frequency of the same
            // character under another pronunciation. Restore the omission
            // penalty shared by competing words over the same key span.
            let lift = (score + edge.penalty - edge.lexical).clamp(-3., 3.);
            let prior = edge.lexical + 0.35 * lift;
            out.offer(edge.word, edge.end, size, prior);
            // If no frequent word survived, keep one intact two-syllable
            // prefix ahead of rare single characters. Only use a literal
            // reading at the same boundary, not a correction or initials.
            if !self.t9
                && size == 2
                && edge.penalty == 0.
                && edge.lexical >= WORD_FLOOR - 2.
                && edge.word.chars().count() == size
                && exact.is_none_or(|(_, _, other)| prior > other)
            {
                exact = Some((edge.word, edge.end, prior));
            }
        }
        if out.words.is_empty() {
            out.words.extend(exact);
        }
        // The numeric sentence model also accepts one digit per syllable.
        // Those paths may be absent from the full-spelling lattice.
        if self.t9 && cuts.get(1) == Some(&1) {
            let keys = self.input.as_bytes();
            for (node, id) in self.trie.children(0) {
                if self.trie.digits[id as usize].as_bytes()[0] != keys[0] {
                    continue;
                }
                for (word, prior) in self.trie.readings(node, self.chat).take(Openings::KEEP) {
                    out.offer(word, 1, 1, prior);
                }
                if cuts.get(2) == Some(&2) {
                    for (child, id) in self.trie.children(node) {
                        if self.trie.digits[id as usize].as_bytes()[0] == keys[1] {
                            for (word, prior) in
                                self.trie.readings(child, self.chat).take(Openings::KEEP)
                            {
                                out.offer(word, 2, 2, prior);
                            }
                        }
                    }
                }
            }
        }
        out
    }
}

// Surface independently decoded prefixes as well as complete sentences.
// A final beam can contain only variants of one long phrase. Its first edge
// alone then offers no way to select a shorter word and fix the rest.
fn mix_prefixes(
    choices: &mut Vec<Choice>,
    search: &Search<'_>,
    partial: &[(Edge<'_>, f32)],
    beams: &[Vec<Path<'_>>],
    encoded: Option<(String, u64)>,
    following: bool,
) -> Option<Spelling> {
    let input = search.input;
    let n = input.len();
    let first_choice = choices.first()?;
    if n < 2 || !following && (n < 3 || Choice::protect_single(choices, n)) {
        return None;
    }
    let end = beams.iter().rposition(|b| !b.is_empty())?;
    let linear = |c: &Choice| {
        c.consumed >= 3
            && c.hint.is_empty()
            && !input.contains('\'')
            && c.text.chars().count() == c.consumed
    };
    let model_starts = |c: &Choice| {
        encoded
            .as_ref()
            .filter(|(text, _)| c.text == *text && c.consumed == n && c.hint.is_empty())
            .map(|(_, starts)| *starts)
    };
    // On an incomplete numeric lattice the first lexical item itself
    // can be a short prefix, followed by the aligned sentence.
    let top = if first_choice.consumed < n {
        choices
            .iter()
            .find(|c| model_starts(c).is_some() || linear(c))
            .unwrap_or(first_choice)
    } else {
        first_choice
    };
    let hash = text_hash(0, &top.text);
    let best = beams[end]
        .iter()
        .find(|p| p.hash == hash)
        .unwrap_or(&beams[end][0]);
    // The aligned initials and numeric models may supersede the lexical
    // beam. In a one-key-per-character result the offsets are unambiguous.
    let from_model = model_starts(top);
    let aligned = linear(top) || from_model.is_some();
    let starts = from_model.unwrap_or_else(|| {
        if aligned {
            u64::MAX >> (LIMIT - top.consumed)
        } else {
            best.starts
        }
    });
    // The numeric encoder can supply a complete, aligned sentence when
    // the full-spelling lattice stops at the very first digit. In that
    // case none of the lattice's word breaks belong to this sentence.
    let model_only = aligned && (end != top.consumed || best.starts != starts);
    let count = starts.count_ones() as usize;
    if count < 2 || !following && count == 2 && top.consumed < n {
        // With no sentence or complete T9 path, the original fallback may
        // contain only readings of the first digit. Also offer short words.
        if search.t9
            && end < n
            && n > 3
            && !input.contains('\'')
            && choices.iter().all(|c| c.consumed < n)
        {
            let hits = search.openings(&[], &[0, 1, 2], 0b11);
            rank_openings(
                choices,
                n,
                5,
                hits.words
                    .into_iter()
                    .map(|(word, end, _)| Choice::new(word, end)),
            );
        }
        return None;
    }
    let mut cuts = [0usize; LIMIT];
    let mut bits = starts;
    for cut in &mut cuts[..count] {
        *cut = bits.trailing_zeros() as usize;
        bits &= bits - 1;
    }
    let text = if aligned {
        top.text.clone()
    } else {
        best.text(beams)
    };
    let verified = top.consumed == n
        && top.hint.is_empty()
        && top.text == text
        && (aligned || end == n)
        && text.chars().count() == count;
    if count == 2 && !following {
        // Useful after a page of homophones (e.g. shijian). Do not
        // reinterpret a single syllable or an uncertain correction.
        if !verified
            || choices
                .iter()
                .any(|c| c.consumed == n && c.text.chars().count() == 1)
        {
            return None;
        }
        let hits = search.openings(partial, &cuts[..count], starts);
        rank_openings(
            choices,
            n,
            9,
            hits.singles
                .into_iter()
                .map(|(word, end, _)| Choice::new(word, end)),
        );
        return Some(Spelling { text, starts });
    }
    let mut breaks = 0u64;
    let mut step = best;
    while !model_only && step.prev > 0 {
        breaks |= 1u64 << step.prev;
        step = &beams[step.prev][step.rank];
    }
    let mut primary = Vec::new();
    let mut variants = Vec::new();
    let mut fragment = false;
    // Prefer the leading word boundary, a different two/three/four-syllable
    // cut and a single character. A longer natural break is useful too.
    let word = cuts[..count]
        .iter()
        .position(|&i| !model_only && i == best.first_end)
        .filter(|&i| (2..=5).contains(&i))
        .unwrap_or(2);
    let middle = if count >= 6 { 4 } else { 3 };
    let last = cuts[..count]
        .iter()
        .position(|&i| !model_only && i == best.prev)
        .unwrap_or(0);
    for size in [word, 2, middle, 1, 3, last] {
        if size == 0 || size >= count {
            continue;
        }
        let cut = cuts[size];
        if cut == 0
            || (!aligned && cut >= end)
            || primary.iter().any(|c: &Choice| c.consumed == cut)
        {
            continue;
        }
        // A boundary may span an apostrophe or lie inside a multi-character
        // dictionary entry. Never estimate key counts from the display text.
        let mask = 1u64 << cut;
        let prefix = starts & (mask - 1);
        let Some((i, _)) = text.char_indices().nth(size) else {
            continue;
        };
        let mut head = &text[..i];
        // A contextual model may choose a different homophone from the
        // lexical beam. Accept that prefix only at a verified boundary.
        if top.text != text {
            if let Some((j, _)) = top.text.char_indices().nth(size) {
                let key = text_hash(0, &top.text[..j]);
                if beams[cut]
                    .iter()
                    .any(|p| p.starts == prefix && p.hash == key)
                {
                    head = &top.text[..j];
                }
            }
        }
        let key = text_hash(0, head);
        let independent = beams[cut].iter().filter(|p| p.starts == prefix);
        let meaningful = independent
            .clone()
            .any(|p| p.hash == key && (p.prev == 0 || p.word.chars().count() > 1));
        // A long word may occupy one trie edge, leaving no internal word
        // boundary at all (e.g. 宫保鸡丁). Keep its verified two-character
        // opening in addition to the single character.
        let opening = size == 2 && (count == 3 || best.prev == 0);
        if size > 1 && !model_only && breaks & mask == 0 && !meaningful && !opening {
            continue;
        }
        // A frequent short word (支付 in 支付宝) can fall out of the
        // sentence beam for ambiguous initials. Check its own reading
        // before treating it like an incomplete fragment (为什).
        if size == 2
            && count == 3
            && breaks & mask == 0
            && !meaningful
            && !partial
                .iter()
                .any(|(e, _)| e.end == cut && e.starts == prefix && e.word == head)
        {
            fragment = true;
        }
        add(&mut primary, head, cut);
        // Don't promote a second assembly of unrelated one-character
        // homophones just because it has a different first character.
        if let Some(p) = independent.take(2).find(|p| p.prev == 0 && p.hash != key) {
            add(&mut variants, &p.text(beams), cut);
        }
        if primary.len() == 4 {
            break;
        }
    }
    // Preserve the leading results (including hints and corrections) and
    // reclaim slots occupied by multiple weak variants of the same cut.
    let first = (3..choices.len().min(5))
        .find(|&i| choices[i].consumed < n)
        .unwrap_or(5);
    // A lexical prefix may already be visible, with the same spelling
    // but a different boundary. Align it to the chosen sentence without
    // moving it, and never shorten an exact full-span reading.
    // An incomplete final syllable might be the first of two remaining
    // initials. Exact readings are protected by append_homophones below.
    let leading = if following { choices.len() } else { 3 };
    for c in choices
        .iter_mut()
        .take(leading)
        .filter(|c| c.consumed < n || following && c.hint.is_empty())
    {
        if let Some(matched) = primary.iter().find(|p| p.text == c.text) {
            c.consumed = matched.consumed;
        }
    }
    let mut later = Vec::new();
    let mut alternate = Vec::new();
    for i in (3..choices.len()).rev() {
        if choices[i].consumed < n {
            let c = choices.remove(i);
            // Retain competing first words from the original shortlist
            // (e.g. 他 / 她), but only at a compatible syllable boundary.
            if i < 10
                && cuts[..count].contains(&c.consumed)
                && !primary.iter().any(|v| v.text == c.text)
            {
                alternate.push(c);
            } else {
                later.push(c);
            }
        }
    }
    let hits = search.openings(partial, &cuts[..count], starts);
    let mut picks = Vec::new();
    let short = primary
        .iter()
        .find(|p| p.consumed == cuts[2])
        .or_else(|| primary.first());
    // Compare overlapping words by their reading scores (我觉得 vs 我觉).
    if let Some(&(word, end, _)) = hits
        .words
        .iter()
        .find(|(word, _, _)| text.starts_with(word))
    {
        add(&mut picks, word, end);
    } else if let Some(c) = short.filter(|c| c.consumed != cuts[1] && !fragment) {
        add(&mut picks, &c.text, c.consumed);
    } else if let Some(&(word, end, _)) = hits.words.first() {
        add(&mut picks, word, end);
    }
    if let Some(&(word, end, _)) = hits.singles.first() {
        add(&mut picks, word, end);
    }
    if let Some(&(word, end, _)) = hits.words.first() {
        add(&mut picks, word, end);
    }
    // A second full hypothesis can support a different common first
    // word, including a competing segmentation of the same T9 digits.
    if let Some(c) = alternate.iter().rev().find(|c| {
        partial
            .iter()
            .any(|(e, _)| e.end == c.consumed && e.word == c.text && e.lexical >= WORD_FLOOR)
    }) {
        add(&mut picks, &c.text, c.consumed);
    }
    // A different opening shared by a whole reading and the shortlist
    // has both lexical and contextual support. Keep its own key span.
    if let Some(&(word, end, _)) = choices
        .iter()
        .take(5)
        .filter(|c| c.consumed == n && c.hint.is_empty())
        .find_map(|c| {
            hits.words
                .iter()
                .find(|(w, _, _)| !text.starts_with(w) && c.text.starts_with(w))
        })
    {
        add(&mut picks, word, end);
    }
    // Retain shorter cuts of the verified phrase even when they do not
    // exist as standalone dictionary entries (e.g. 宫保 in 宫保鸡丁).
    for c in primary
        .iter()
        .filter(|p| p.consumed == cuts[1])
        .chain(&primary)
    {
        add(&mut picks, &c.text, c.consumed);
    }
    for i in 1..hits.words.len().max(hits.singles.len()) {
        for &(word, end, _) in hits.words.get(i).into_iter().chain(hits.singles.get(i)) {
            add(&mut picks, word, end);
        }
    }
    let mut heads = primary.into_iter();
    let leading = [
        heads.next(),
        heads.next(),
        heads.next(),
        alternate.pop(),
        alternate.pop(),
    ];
    for (slot, pick) in [first, 6, 7, 8, 9].into_iter().zip(leading) {
        if let Some(c) = pick {
            if !choices.iter().any(|v| v.text == c.text) {
                choices.insert(slot.min(choices.len()), c);
            }
        }
    }
    let mut slot = 11;
    for c in heads.chain(variants).chain(alternate.into_iter().rev()) {
        if choices.iter().any(|v| v.text == c.text) {
            continue;
        }
        choices.insert(slot.min(choices.len()), c);
        slot += 2;
    }
    for c in later.into_iter().rev() {
        add(choices, &c.text, c.consumed);
    }
    rank_openings(choices, n, 5, picks);
    verified.then_some(Spelling { text, starts })
}

// A partial pick can also be the exact reading of a polyphone.
// Selecting 劲 after jing must not leave the g from jin unconsumed.
fn append_exact<'a>(
    choices: &mut Vec<Choice>,
    end: usize,
    words: impl Iterator<Item = &'a str> + Clone,
) {
    let mut pending: std::collections::HashSet<_> = words.clone().collect();
    if pending.is_empty() {
        return;
    }
    for c in choices.iter_mut() {
        if pending.remove(c.text.as_str()) {
            c.consumed = end;
        }
    }
    for word in words {
        if pending.remove(word) {
            choices.push(Choice::new(word, end));
        }
    }
}

// The supplemental dictionary indexes joined syllables. Bits are offsets
// in that joined key, not offsets in the editor's original spelling.
fn joined_key(input: &str) -> (std::borrow::Cow<'_, str>, u64) {
    let code = input.strip_suffix('\'').unwrap_or(input);
    if !code.contains('\'') {
        return (code.into(), 0);
    }
    let mut key = String::with_capacity(code.len());
    let mut required = 0;
    for c in code.bytes() {
        if c == b'\'' {
            required |= 1 << key.len();
        } else {
            key.push(c as char);
        }
    }
    (key.into(), required)
}

// Ensure a direct reading is available by this position without displacing
// a better-ranked copy, or presenting two shortcuts for the same word.
fn promote(choices: &mut Vec<Choice>, word: &str, end: usize, position: usize) -> bool {
    if choices.iter().take(position + 1).any(|c| c.text == word) {
        return false;
    }
    choices.retain(|c| c.text != word);
    choices.insert(position.min(choices.len()), Choice::new(word, end));
    true
}

impl Trie {
    // Most instances of de are written 的. Allow the frequency discount
    // for 地 or 得 only where the dictionary supports the construction.
    // A different prefix or suffix is a different reading, not a particle.
    fn supported_particle(&self, head: &str, other: &str) -> bool {
        if head.len() != other.len() {
            return false;
        }
        head.match_indices('的').any(|(i, de)| {
            let end = i + de.len();
            if i < 3
                || end == head.len()
                || !other.starts_with(&head[..i])
                || !other.ends_with(&head[end..])
            {
                return false;
            }
            match &other[i..end] {
                "地" => i >= 6 && other.get(i - 6..end).is_some_and(|w| self.has_compound(w)),
                "得" => {
                    other.get(i - 3..end).is_some_and(|w| self.has_compound(w))
                        && other.get(i..end + 3).is_some_and(|w| self.has_compound(w))
                }
                _ => false,
            }
        })
    }

    // Among otherwise valid readings prefer a word attested *together*
    // with a nearby noun. A direct continuation beats more distant and
    // reversed pairs. No cross-clause matches and no learned associations.
    fn related(&self, word: &str, left: &str) -> u8 {
        if !(2..=4).contains(&word.chars().count())
            || !word.chars().all(|c| ('一'..='鿿').contains(&c))
        {
            return 0;
        }
        let mut score = 0;
        let mut matches = 0;
        let mut pair = String::with_capacity(18);
        for end in (6..=left.len()).rev().step_by(3) {
            for len in [6, 9] {
                if len > end || len + word.len() > 18 {
                    continue;
                }
                let part = &left[end - len..end];
                if part == word {
                    continue;
                }
                pair.clear();
                pair.push_str(part);
                pair.push_str(word);
                if self.has_compound(&pair) {
                    if end == left.len() {
                        return 6;
                    }
                } else {
                    pair.clear();
                    pair.push_str(word);
                    pair.push_str(part);
                    if !self.has_compound(&pair) {
                        continue;
                    }
                }
                score = score.max(if pair.len() >= 15 { 4 } else { 2 });
                matches += 1;
            }
        }
        if word.len() >= 9 && left.contains(&word[..6]) {
            score = score.max(3);
        }
        score + u8::from(matches > 1)
    }

    // Match exactly one initial per syllable using the general (non-chat)
    // dictionary. This path also covers vowel initials (安 in 安全) and
    // ambiguous digraphs (zh in 之后) without changing normal segmentation.
    fn initial_entries(&self, input: &str, t9: bool, limit: usize) -> Vec<(&str, f32)> {
        let mut nodes = vec![0];
        for first in input.bytes() {
            nodes = nodes
                .into_iter()
                .flat_map(|node| self.children(node))
                .filter(|&(_, id)| self.codes(t9)[id as usize].as_bytes()[0] == first)
                .map(|(node, _)| node)
                .take(limit)
                .collect();
            if nodes.is_empty() {
                return Vec::new();
            }
        }
        nodes
            .into_iter()
            .flat_map(|node| self.readings(node, false).take(32))
            .take(4096)
            .filter(|(word, _)| word.chars().count() == input.len())
            .collect()
    }

    // Two-digit groups can contain more than 512 syllable pairs.
    // A smaller cap in trie order would discard later consonants before
    // their frequencies or a previously chosen character are compared.
    fn digit_entries(&self, input: &str) -> Vec<(&str, f32)> {
        let limit = if input.len() == 2 { 4096 } else { EXACT_LIMIT };
        self.initial_entries(input, true, limit)
    }

    fn initial_words(&self, input: &str, t9: bool) -> Vec<(&str, f32)> {
        let mut words = self.initial_entries(input, t9, EXACT_LIMIT);
        words.sort_by(|a, b| b.1.total_cmp(&a.1).then_with(|| a.0.cmp(b.0)));
        words.truncate(EXACT_LIMIT);
        words
    }

    fn include_initials(
        &self,
        input: &str,
        choices: &mut Vec<Choice>,
        exact: bool,
        cold: bool,
        model: &Model,
    ) -> Vec<(&str, f32)> {
        let n = input.len();
        if !(2..=6).contains(&n) || input.contains(['i', 'u', 'v', '\'']) {
            return Vec::new();
        }
        let digraph = matches!(input, "zh" | "ch" | "sh");
        let plain_initials = !digraph && !input.contains(['a', 'e', 'o']);
        // Ordinary consonant pairs already have a dedicated lexical pass.
        if n == 2 && plain_initials {
            return Vec::new();
        }
        let words = self.initial_words(input, false);
        let Some(&(_, best)) = words.first() else {
            return words;
        };
        let vowel_initial = input.starts_with(['a', 'e', 'o'])
            && !self.syllables.iter().any(|sy| sy.starts_with(&input[..2]));
        // Only let a dominant direct match replace a generated sentence
        // when neither a full spelling nor context supports that sentence.
        let distinct = plain_initials && words.get(1).is_none_or(|p| best - p.1 >= 5f32.ln());
        // For longer abbreviations a rare dictionary compound can beat
        // a generated reply on both the initials and the character model.
        let supported = distinct
            && cold
            && !exact
            && n >= 4
            && best >= WORD_FLOOR - 3.
            && choices.first().is_some_and(|c| {
                c.consumed == n
                    && c.text.chars().count() == n
                    && model.score(History::default(), words[0].0).1
                        > model.score(History::default(), &c.text).1 + 1.
            });
        let dominant = distinct && (best >= COMMON_WORD || supported);
        let first = if cold && !exact && (vowel_initial || dominant) {
            0
        } else if cold && !exact && plain_initials {
            1
        } else if digraph || !exact && n >= 3 {
            3
        } else {
            6
        };
        let floor = if plain_initials {
            WORD_FLOOR
        } else {
            COMMON_WORD
        };
        for (i, &(word, score)) in words.iter().take(2).enumerate() {
            if score >= floor || i == 0 && supported {
                promote(choices, word, n, first + 3 * i);
            } else if i == 0 && plain_initials && !exact && n >= 4 && score >= floor - 3. {
                // A direct four-character reading can be rarer than any
                // of the short pieces. Keep one behind familiar replies.
                promote(choices, word, n, 3);
            }
        }
        words
    }

    fn append_homophones(&self, choices: &mut Vec<Choice>, input: &str, t9: bool) {
        let key = input.strip_suffix('\'').unwrap_or(input);
        if key.len() > 8 || key.contains('\'') {
            return;
        }
        let codes = if t9 { &self.digits } else { &self.syllables };
        let mut matches: Vec<_> = self
            .children(0)
            .filter(|&(_, id)| codes[id as usize] == key)
            .flat_map(|(node, _)| self.words(node))
            .take(EXACT_LIMIT)
            .collect();
        if matches.is_empty() {
            return;
        }
        if t9 {
            matches.sort_by(|a, b| b.1.total_cmp(&a.1));
        }
        append_exact(choices, input.len(), matches.iter().map(|e| e.0));
    }
}

impl Resources {
    // Compare existing literal paths, keeping the very same syllable
    // boundaries. Never synthesize a spelling or replace a whole word.
    fn particle_reading(
        &self,
        beams: &[Vec<Path>],
        input: &str,
        numeric: bool,
        lead: &Choice,
    ) -> Option<(String, u64)> {
        let row = &beams[input.len()];
        let top = row.first()?;
        if !top.exact
            || top.prev == 0
            || lead.consumed != input.len()
            || !lead.hint.is_empty()
            || !lead.text.contains('的')
            || !input.contains(if numeric { "33" } else { "de" })
            || input.contains('\'')
            || lead.text != top.text(beams)
        {
            return None;
        }
        let prior = self.model.frequency_overlap(&lead.text);
        row.iter().take(16).skip(1).find_map(|path| {
            if !path.exact || path.starts != top.starts || path.score < top.score - 4. {
                return None;
            }
            let text = path.text(beams);
            (self.trie.supported_particle(&lead.text, &text)
                && path.score + 0.85 * (prior - self.model.frequency_overlap(&text)) >= top.score)
                .then_some((text, top.starts))
        })
    }

    fn supplement(&self, choices: &mut Vec<Choice>, input: &str, assembled: Option<u64>) {
        let Some(table) = &self.rare else { return };
        let (key, required) = joined_key(input);
        let words: Vec<_> = table
            .lookup(&key, false)
            .filter(|&(_, _, mask)| mask & required == required)
            .take(EXACT_LIMIT)
            .collect();
        append_exact(choices, input.len(), words.iter().map(|row| row.1));
        // The supplementary table has boundaries, not frequencies. A
        // unique exact term with the same syllables can join the first
        // page, but cannot take over the default from the sentence model.
        if let [(_, word, mask)] = words.as_slice() {
            if assembled == Some(*mask | 1)
                && word.chars().count() == mask.count_ones() as usize + 1
            {
                promote(choices, word, input.len(), 2);
            }
        }
    }

    pub fn next_words(&self, context: &str) -> Vec<(String, f32)> {
        self.words
            .as_ref()
            .map(|w| {
                w.next(context)
                    .into_iter()
                    .map(|(word, p)| (word.to_owned(), p))
                    .collect()
            })
            .unwrap_or_default()
    }

    fn hints<'a>(&'a self, context: &'a str) -> Vec<(&'a str, f32)> {
        let mut items = Vec::new();
        for (k, (pos, _)) in context.char_indices().rev().take(6).enumerate() {
            for (_, w, n) in self.links.lookup(&context[pos..], false) {
                let boost = (1. + n as f32).ln() * [0.18, 0.6, 0.85][k.min(2)];
                items.push((w, boost));
            }
        }
        items
    }

    pub fn predict(&self, context: &str) -> Vec<Choice> {
        self.predict_with_chat(context, true)
    }

    pub(super) fn predict_with_chat(&self, context: &str, chat: bool) -> Vec<Choice> {
        let ctx = super::session::tail(context).trim_end();
        let mut choices = self.base_predictions(ctx);
        if chat && !crate::review::sensitive(ctx) {
            for table in [&self.dialogue, &self.fields].into_iter().flatten() {
                table.suggest(
                    &self.trie,
                    "",
                    ctx,
                    false,
                    Reading::Unconfirmed,
                    &mut choices,
                );
                choices.truncate(18);
            }
        }
        choices
    }

    fn complete_phrase(&self, input: &str, nine: bool, choices: &mut Vec<Choice>) {
        let head = &choices[0].text;
        let short = !nine
            && (4..=6).contains(&input.len())
            && head.chars().count() == input.len()
            && super::initials::short(input);
        if !short && input.len() < 6
            || !(3..=8).contains(&head.chars().count())
            || choices[0].consumed != input.len()
            || choices
                .iter()
                .take(5)
                .any(|c| !c.hint.is_empty() && c.text.starts_with(head))
        {
            return;
        }
        let scores = self.continuations.next(head);
        let Some(&(tail, p)) = scores.first() else {
            return;
        };
        if p < if short { 0.24 } else { 0.13 } {
            return;
        }
        let text = format!("{head}{tail}");
        if !crate::review::eligible(&text) || choices.iter().any(|c| c.text == text) {
            return;
        }
        let spelling = self.words.as_ref().map_or("", |words| words.spelling(tail));
        let hint = if spelling.is_empty() {
            let Some(hint) = self.continuations.hint(&self.trie, tail, nine) else {
                return;
            };
            hint
        } else if nine {
            super::data::t9(spelling)
        } else {
            spelling.to_owned()
        };
        choices.insert(
            4.min(choices.len()),
            Choice {
                text,
                hint,
                consumed: input.len(),
            },
        );
    }

    fn base_predictions(&self, ctx: &str) -> Vec<Choice> {
        let mut neural = self.next_words(ctx);
        let extra = self.continuations.next(ctx);
        if !extra.is_empty() {
            let short = ctx.chars().take(5).count() <= 4;
            let preserve = short && !neural.is_empty();
            let scale = if neural.is_empty() {
                // The small mobile profile otherwise predicts mainly single
                // characters. Retain the most likely character alternatives.
                let history = self.model.history(ctx);
                for (c, logp) in self.model.followers(history, 12) {
                    neural.push((c.to_string(), 0.28 * logp.exp()));
                }
                // Keep curated multi-character context links such as 人工
                // → 智能. The character model cannot propose these by itself.
                if (2..=6).contains(&ctx.chars().count()) {
                    for (_, word, n) in self.links.lookup(&format!("!{ctx}"), false) {
                        let weight = (n.min(100) as f32 / 100.).powi(3) * 0.36;
                        if let Some((_, p)) = neural.iter_mut().find(|(w, _)| w == word) {
                            *p += weight;
                        } else {
                            neural.push((word.to_owned(), weight));
                        }
                    }
                }
                1.
            } else {
                0.22
            };
            for (text, p) in extra {
                let boost = scale * p * if preserve && text.len() > 3 { 1.75 } else { 1. };
                if let Some((_, value)) = neural.iter_mut().find(|(w, _)| w == text) {
                    *value += boost;
                } else {
                    neural.push((text.to_owned(), boost));
                }
            }
            // A short input is highly ambiguous. Keep the desktop lead.
            neural[usize::from(preserve)..].sort_by(|a, b| b.1.total_cmp(&a.1));
        }
        if !neural.is_empty() {
            return neural
                .into_iter()
                .take(18)
                .map(|(w, _)| Choice::new(&w, 0))
                .collect();
        }
        if crate::prediction::at_start(ctx) {
            return self
                .links
                .lookup("*", false)
                .map(|(_, w, _)| Choice::new(w, 0))
                .collect();
        }
        let hist = self.model.history(ctx);
        let mut scores: Vec<(String, f32)> = self
            .model
            .followers(hist, 20)
            .into_iter()
            .map(|(ch, s)| (ch.to_string(), s))
            .collect();
        for (word, bonus) in self.hints(ctx) {
            let (_, score) = self.model.score(hist, word);
            let n = word.chars().count() as f32;
            scores.push((word.into(), score / n.sqrt() + bonus + 0.8 * (n - 1.)));
        }
        scores.sort_by(|a, b| b.1.total_cmp(&a.1));
        let mut choices = Vec::new();
        for (text, _) in scores {
            add(&mut choices, &text, 0);
        }
        choices.truncate(18);
        choices
    }

    pub fn wubi(&self, code: &str) -> Vec<Choice> {
        if code.is_empty() {
            return Vec::new();
        }
        let mut items: Vec<_> = self.wubi.lookup(code, true).collect();
        let compare = |a: &(&str, &str, u64), b: &(&str, &str, u64)| {
            (a.0 != code)
                .cmp(&(b.0 != code))
                .then(b.2.cmp(&a.2))
                .then(a.1.cmp(b.1))
        };
        // Four-key Wubi codes have no longer completions. The symbol
        // groups in particular can contain more than five pages.
        let cap = if code.len() == 4 { EXACT_LIMIT } else { RANKED };
        if items.len() > cap * 2 {
            items.select_nth_unstable_by(cap * 2, compare);
            items.truncate(cap * 2);
        }
        items.sort_by(compare);
        let mut seen = std::collections::HashSet::new();
        items
            .into_iter()
            .filter(|(_, w, _)| seen.insert(*w))
            .take(cap)
            .map(|(key, word, _)| Choice {
                text: word.into(),
                consumed: code.len(),
                hint: key[code.len()..].into(),
            })
            .collect()
    }

    pub fn query(&self, input: &str, context: &str, t9: bool, width: usize) -> Vec<Choice> {
        let context = super::session::tail(context);
        self.decode(
            input,
            context,
            if t9 {
                Keyboard::Nine
            } else {
                Keyboard::Desktop
            },
            width,
            &mut Predictions::new(self, context),
            Source::Dialogue,
        )
        .0
    }

    /// Score a single edit anywhere in the composition. The two beam
    /// layers share a trie walk and keep their own backpointers. A weak
    /// literal prefix therefore cannot evict a strong repaired sentence
    /// before the unmodified suffix supplies the evidence for it.
    fn recover_sentence(
        &self,
        input: &str,
        context: &str,
        keys: Option<&super::spelling::Scores<'_>>,
        reference: RepairReference,
        rows: &mut super::words::Prefixes,
        choices: &mut Vec<Choice>,
    ) -> Option<(String, u64)> {
        let n = input.len();
        let hist = self.model.history(context);
        let RepairReference {
            natural,
            exact,
            word,
        } = reference;
        let mut lattice = self.repairs.lattice(&self.trie, input.as_bytes())?;
        let stride = n + 1;
        let mut paths = vec![Vec::new(); 2 * stride];
        paths[0].push(Path {
            history: hist,
            ..Path::default()
        });
        for start in 0..n {
            for layer in [0, stride] {
                let prev = start + layer;
                if paths[prev].is_empty() {
                    continue;
                }
                lattice.visit(start, layer != 0, |node, end, starts, cost| {
                    let dest = if cost > 0. { end + stride } else { end + layer };
                    let (left, right) = paths.split_at_mut(dest);
                    let count = starts.count_ones();
                    for (word, lexical) in self.trie.readings(node, false).take(12) {
                        if word.chars().count() != count as usize {
                            continue;
                        }
                        // Reuse the original network rows across the beam.
                        let hint = keys.map_or(0., |s| 0.14 * s.score(starts, word));
                        for (rank, p) in left[prev].iter().enumerate() {
                            let (history, lm) = self.model.score(p.history, word);
                            let score = p.score + 0.6 * lexical + 0.4 * lm - cost + hint;
                            retain(
                                &mut right[0],
                                6,
                                Path {
                                    history,
                                    score,
                                    adjustment: p.adjustment + hint,
                                    prev,
                                    rank,
                                    word,
                                    starts: p.starts | starts,
                                    hash: text_hash(p.hash, word),
                                    ..Path::default()
                                },
                            );
                        }
                    }
                });
            }
        }
        let repaired = &paths[stride + n];
        let best = repaired.first()?;
        let literal = paths[n].first();
        let complete = exact || literal.is_some();
        // Compare on the character model's original scale. A common
        // near-homophone must not crowd out valid full-spelling choices.
        let reference = literal.map_or(natural, |p| natural.max(p.score - p.adjustment));
        let gain = best.score - best.adjustment - reference;
        if gain < (if complete { 1.5 } else { -6. }) || best.starts.count_ones() < 2 {
            return None;
        }
        // The word model can break a tie between competing repairs.
        // Keep the edit scores and the order of the other paths intact.
        let cutoff = best.score - 4.;
        if !complete && gain > 0. && best.starts.count_ones() >= 4 {
            if let Some(words) = self.words.as_ref() {
                let end = n + stride;
                let scores = path_scores(
                    words,
                    &paths,
                    context,
                    end,
                    rows,
                    &self.model,
                    PathMode::Repair,
                );
                if let Some(winner) =
                    (0..scores.len()).min_by(|&a, &b| scores[b].total_cmp(&scores[a]))
                {
                    paths[end][..=winner].rotate_right(1);
                }
            }
        }
        let repaired = &paths[stride + n];
        let best = &repaired[0];
        let shorter = choices.first().is_some_and(|c| {
            c.consumed == n && c.text.chars().count() > best.starts.count_ones() as usize
        });
        let lead = if complete {
            // Prefer the literal text unless its interpretation involved
            // a spurious split or there is very strong evidence otherwise.
            let interior = best.prev >= stride;
            let mut edit = *best;
            while edit.prev >= stride {
                edit = paths[edit.prev][edit.rank];
            }
            let supported = edit.word.chars().count() >= 2
                && choices.first().is_some_and(|head| {
                    self.model.score(hist, &best.text(&paths)).1
                        > self.model.score(hist, &head.text).1 + 2.
                });
            gain > if supported {
                5.25
            } else if !interior {
                9.
            } else if shorter {
                6.5
            } else {
                7.5
            }
        } else if shorter {
            let head = &choices[0].text;
            // Two shortened initials are often intentional (e.g. the
            // final consonants of a mixed spelling). Keep that reading.
            let ends_in_initials = !input.ends_with("ng")
                && !input.as_bytes()[n - 2..]
                    .iter()
                    .any(|c| b"aeiouv".contains(c));
            gain > if ends_in_initials { 6. } else { 1. }
                && self.model.score(hist, &best.text(&paths)).1
                    > self.model.score(hist, head).1 + 3.0
        } else {
            gain > 0.
        };
        let mut spelling = None;
        let mut offset = 0;
        for (i, path) in repaired
            .iter()
            .take(if complete { 1 } else { 4 })
            .enumerate()
        {
            if path.score < cutoff {
                break;
            }
            let text = path.text(&paths);
            // The lattice edits one syllable at a time. A swap across the
            // boundary (shemne -> shenme) can only be found by the word
            // index. Leave that winner first, with the other repairs next.
            if i == 0 && lead && word.as_ref().is_some_and(|w| *w != text) {
                offset = 1;
            }
            let pos = if lead {
                i + offset
            } else if complete && gain < 4. {
                10
            } else {
                2 + i
            };
            promote(choices, &text, n, pos);
            if i == 0
                && choices[0].text == text
                && choices[0].consumed == n
                && choices[0].hint.is_empty()
            {
                spelling = Some((text, path.starts));
            }
        }
        choices.truncate(RANKED);
        spelling
    }

    pub(super) fn decode(
        &self,
        input: &str,
        context: &str,
        keyboard: Keyboard,
        width: usize,
        forecast: &mut Predictions,
        source: Source<'_>,
    ) -> (Vec<Choice>, Option<Spelling>) {
        let t9 = keyboard == Keyboard::Nine;
        if input.is_empty()
            || input.len() > COMPOSE_LIMIT
            || input.starts_with('\'')
            || input.contains("''")
            || !input.bytes().all(|b| {
                b == b'\''
                    || if t9 {
                        (b'2'..=b'9').contains(&b)
                    } else {
                        b.is_ascii_lowercase()
                    }
            })
        {
            return (Vec::new(), None);
        }
        if input.len() <= LIMIT {
            return self.decode_window(input, context, keyboard, width, forecast, source);
        }
        // An explicit syllable boundary can end a complete phrase. In its
        // absence the last syllable may continue outside the search window.
        // Never offer a guess that silently consumes that clipped syllable.
        let boundary = input[..=LIMIT].rfind('\'').filter(|&i| i >= LIMIT / 2);
        let end = boundary.unwrap_or_else(|| self.trie.complete_window(input, t9));
        let window = &input[..end];
        let (mut row, spelling) =
            self.decode_window(window, context, keyboard, width, forecast, source);
        if boundary.is_none() {
            row.retain(|c| c.consumed > 0 && c.is_opening(window));
            if let Some(head) = spelling.and_then(|s| s.leading_phrase()) {
                row.retain(|c| c.text != head.text || c.consumed != head.consumed);
                row.insert(0, head);
            }
        }
        // A spelling describes a complete path. The hidden tail was not
        // scored and must be decoded from its own keys after selection.
        (row, None)
    }

    fn decode_window(
        &self,
        input: &str,
        context: &str,
        keyboard: Keyboard,
        width: usize,
        forecast: &mut Predictions,
        source: Source<'_>,
    ) -> (Vec<Choice>, Option<Spelling>) {
        let predicted = forecast.next.as_slice();
        let t9 = keyboard == Keyboard::Nine;
        let desktop = keyboard == Keyboard::Desktop;
        let n = input.len();
        let dialogue = matches!(source, Source::Dialogue)
            && (self.dialogue.is_some() || self.fields.is_some())
            && !crate::review::sensitive(context);
        debug_assert!(n > 0 && n <= LIMIT);
        // v represents ü. After j/q/x/y it is written as u. Normalize
        // the decoder's view only, never the composition or undo keys.
        let mut folded = [0u8; LIMIT];
        let input = if !t9 && input.contains('v') {
            folded[..n].copy_from_slice(input.as_bytes());
            for i in 1..n {
                if folded[i] == b'v' && matches!(folded[i - 1], b'j' | b'q' | b'x' | b'y') {
                    folded[i] = b'u';
                }
            }
            std::str::from_utf8(&folded[..n]).expect("validated ASCII keys")
        } else {
            input
        };
        let width = width.clamp(2, 64);
        // Short numeric strings benefit from intact words. Once there is
        // enough text, let the five-gram history disambiguate the reading.
        // The three-gram model has less context, so keep its long path.
        let long = n.saturating_sub(16).min(8) as f32 / 8.;
        let short = 16usize.saturating_sub(n).min(8) as f32 / 8.;
        let (weight, word_bias, context_bias) = if !t9 {
            (0.30, 0., 0.)
        } else if self.order() >= 5 {
            (0.32 + 0.08 * short - 0.06 * long, 1., 1.)
        } else {
            (0.30 + 0.10 * short, 1. - long, short)
        };
        let consonants = !t9 && !input.contains(['a', 'e', 'i', 'o', 'u', 'v', '\'']);
        let initials_only = n >= 3 && consonants;
        let pair = desktop && n == 2 && consonants;
        let omissions = if n >= 8 && !initials_only {
            self.trie.min_omissions(input, t9)
        } else {
            None
        };
        let mut complete = omissions == Some(0);
        // A fully spelled sentence rarely starts another syllable
        // between z/c/s and h. Preserve an alternate abbreviated path
        // for genuine mixed input and explicit separators.
        let mut digraphs = 0u64;
        if !t9 && complete {
            for (i, pair) in input.as_bytes().windows(2).enumerate() {
                if matches!(pair, b"zh" | b"ch" | b"sh") {
                    digraphs |= 1 << (i + 1);
                }
            }
        }
        // A single unresolved syllable can be an unfinished tail or a typo.
        // Leave those and vowel-initial abbreviations to their own models.
        let mixed = omissions.is_some_and(|count| count >= 2) && !super::initials::accepts(input);
        // The narrower mobile beam must retain competing readings when
        // context is unavailable. It can still match abbreviated vowels.
        let mixed_prior = if !mixed {
            0.
        } else if desktop {
            1.
        } else if context.is_empty() {
            0.
        } else {
            0.6
        };
        // PIN1 supplies an independent beam and reranks up to four paths
        // from this one. Spend less work on the competing character LM
        // only for unambiguous long abbreviations with the model present.
        let aligned = initials_only && self.initials.is_some() && super::initials::accepts(input);
        // Three or more complete syllables can already admit several
        // plausible digit splits per span. Keep those readings until the
        // word model can compare the complete phrase. Respect explicit
        // narrower search limits, typed boundaries and the ordinary beam
        // for short, mixed or contextual input.
        let numeric_phrase = t9
            && n >= 12
            && complete
            && width == 6
            && context.is_empty()
            && self.words.is_some()
            && input.bytes().all(|b| (b'2'..=b'9').contains(&b));
        let width = if numeric_phrase {
            16
        } else if aligned {
            width.min(if context.is_empty() { 6 } else { 10 })
        } else {
            width
        };
        // Short and pure-initial codes are particularly sensitive to a rare
        // phrase being displaced by much more frequent single characters.
        let spelling = self
            .spelling
            .as_ref()
            .filter(|_| !t9 && n >= 8 && !initials_only && !input.contains('\''))
            .map(|m| m.scores(context, input));
        let hist = self.model.history(context);
        let previous = context.chars().next_back();
        let hints = self.hints(context);
        let plain = !t9 && !initials_only && !input.contains('\'');
        let allow_tail = plain && !self.repairs.contains(input.as_bytes());
        // A matching context may already have disambiguated mixed initials
        // from a shorter, fully spelled homophone. Keep that search intact.
        let defer_prior = allow_tail || !context.is_empty();
        let mut search = Search {
            input,
            t9,
            // With only a trigram of history the chat prior can displace
            // a good continuation. Keep the general readings in that case.
            chat: (pair && dialogue && !context.is_empty())
                || (initials_only && (context.is_empty() || self.order() >= 5))
                || (t9 && word_bias > 0.),
            initials_only,
            allow_tail,
            mixed,
            trie: &self.trie,
            edges: vec![],
            completions: vec![],
            independent: vec![],
            start: 0,
        };
        let mut whole = f32::NEG_INFINITY;
        let mut beams = vec![Vec::new(); n + 1];
        beams[0].push(Path {
            history: hist,
            exact: true,
            ..Path::default()
        });
        let mut partial = Vec::new();
        let mut whole_readings = Vec::new();
        let mut whole_words = Vec::new();
        let mut digit_terms = Vec::new();
        let nearby = if dialogue && (3..=24).contains(&n) && !input.contains('\'') {
            context
                .char_indices()
                .rev()
                .take(12)
                .take_while(|(_, c)| ('一'..='鿿').contains(c))
                .last()
                .map_or("", |(i, _)| &context[i..])
        } else {
            ""
        };
        let mut contextual = Vec::new();
        let mut literal: Option<Edge<'_>> = None;
        let mut mixed_term = None;
        let mut has_literal = false;
        let mut unique_literal = true;
        let mut dominant_literal = false;
        for start in 0..n {
            if beams[start].is_empty() {
                continue;
            }
            search.start = start;
            search.edges.clear();
            search.visit(0, start, 0, 0.);
            if start == 0 && t9 && self.words.is_some() && (2..=6).contains(&n) {
                // Keep dictionary evidence independently of beam pruning.
                // A fluent short reply can share all its digits with a
                // name or technical term absent from the dialogue model.
                if n > 4 {
                    // Longer initials have a dedicated scorer. Limit the
                    // number of dictionary prefixes visited at each step.
                    digit_terms = self.trie.initial_words(input, true);
                } else {
                    let before = search.edges.len();
                    search.numeric_initials(0, 0, 0);
                    if n >= 3 {
                        digit_terms
                            .extend(search.edges[before..].iter().map(|e| (e.word, e.lexical)));
                    }
                }
            }
            if start == 0 && nearby.len() >= 6 {
                contextual.extend(
                    search
                        .edges
                        .iter()
                        .filter(|e| {
                            e.end == n
                                && e.penalty == 0.
                                && (2..=4).contains(&e.starts.count_ones())
                        })
                        .copied(),
                );
            }
            // A word can also be assembled from individual syllables. Keep
            // its lexical evidence before beam pruning removes that path.
            if start == 0 && n >= 3 && dialogue && self.fields.is_some() {
                whole_readings.extend(search.edges.iter().filter(|e| e.end == n).map(|e| e.word));
            }
            if start == 0 && plain {
                // Compare complete readings before beam pruning. A rare
                // homophone is not a strong rival for a word attested
                // at least twenty times as often with the same syllables.
                let readings = search
                    .edges
                    .iter()
                    .filter(|e| e.end == n && e.penalty == 0.);
                if let Some(first) = readings
                    .clone()
                    .max_by(|a, b| a.lexical.total_cmp(&b.lexical))
                {
                    has_literal = true;
                    let mut others = readings.filter(|e| e.word != first.word).peekable();
                    unique_literal = others.peek().is_none();
                    dominant_literal = !unique_literal
                        && first.lexical >= CERTAIN_WORD
                        && others.all(|other| {
                            other.starts == first.starts
                                && first.lexical - other.lexical >= 20f32.ln()
                        });
                    // One surviving whole entry does not imply a unique
                    // homophone. Keep the calibrated sentence score here
                    // and compare the literal with its assembled rival below.
                    if context.is_empty() && unique_literal && first.starts.count_ones() >= 3 {
                        complete = false;
                    }
                }
            }
            if start == 0 && mixed && !has_literal {
                mixed_term = search.mixed_word();
            }
            // Keep the context model influential after a preceding word.
            // Numeric and abbreviated paths have separate calibrated priors.
            let trust = if t9 || initials_only {
                0.
            } else if start == 0 && context.is_empty() {
                1.
            } else {
                0.85
            };
            // Prune each spelling separately. A common short spelling must
            // not evict every longer one, especially for initials and T9.
            let cap = if start == 0 {
                120
            } else if numeric_phrase {
                48
            } else {
                12 + width
            };
            let order = |a: &Edge, b: &Edge| {
                (b.lexical - b.penalty)
                    .total_cmp(&(a.lexical - a.penalty))
                    .then_with(|| a.word.cmp(b.word))
            };
            // Long initials often yield hundreds of edges for the same
            // span. Partition by end, then sort only the prefix the beam
            // will actually consume. Keep the original cap and tie-break.
            let prune = aligned && search.edges.len() > cap * 2;
            if prune {
                search.edges.sort_unstable_by_key(|edge| edge.end);
            } else {
                search
                    .edges
                    .sort_unstable_by(|a, b| a.end.cmp(&b.end).then_with(|| order(a, b)));
            }
            for group in search.edges.chunk_by_mut(|a, b| a.end == b.end) {
                let keep = group.len().min(cap);
                if prune {
                    if group.len() > cap {
                        group.select_nth_unstable_by(cap, order);
                    }
                    group[..keep].sort_unstable_by(order);
                }
                for &edge in &group[..keep] {
                    let syllables = edge.starts.count_ones() as usize;
                    // One attested multi-syllable term can lose all 45 beam
                    // slots to combinations of more frequent single characters.
                    if !t9
                        && start == 0
                        && edge.end == n
                        && syllables >= 3
                        && edge.penalty == 0.
                        && edge.frequency_confidence() > 0.
                        && literal.is_none_or(|best| edge.lexical > best.lexical)
                    {
                        literal = Some(edge);
                    }
                    let whole_word = desktop && start == 0 && edge.end == n && syllables >= 2;
                    let abbreviated = whole_word && consonants && syllables == n;
                    if whole_word && (edge.penalty == 0. || abbreviated) {
                        whole_words.push(edge.word);
                    }
                    let confidence = if trust > 0. {
                        trust * edge.word_confidence(start, n, complete)
                    } else {
                        0.
                    };
                    // On a touch QWERTY keyboard the same polyphone can
                    // dominate a short code (e.g. 不/fou for f). Apply the
                    // pronunciation prior to isolated readings there too.
                    let isolated =
                        !t9 && start == 0 && edge.end == n && (n == 1 || edge.penalty == 0.);
                    let discount = if syllables == 1 && (desktop || isolated) {
                        let penalty = self.trie.reading_discount(
                            edge.word,
                            edge.lexical,
                            &input[start..edge.end],
                            if start == 0 { previous } else { None },
                        );
                        // A completed syllable inside a phrase has more
                        // evidence to come. Leave room for the next words
                        // to disambiguate it, except for the rarest aliases.
                        if edge.penalty == 0. && edge.end < n && penalty < 1. {
                            penalty * 0.5
                        } else {
                            penalty
                        }
                    } else {
                        0.
                    };
                    let base_weight = if complete {
                        if syllables == 1 {
                            0.43
                        } else if t9 {
                            0.62
                        } else {
                            0.72
                        }
                    } else if mixed_prior > 0. && syllables > 1 {
                        weight + 0.20 * mixed_prior
                    } else {
                        weight
                    };
                    let lexical_weight = base_weight + (1. - base_weight) * discount;
                    let mut lexical = lexical_weight * edge.lexical - edge.penalty;
                    if edge.starts & digraphs != 0 {
                        lexical -= 2.;
                    }
                    if mixed_prior > 0. {
                        // More initials means more possible segmentations.
                        // Prefer multi-character readings over isolated guesses.
                        lexical += 0.17 * edge.penalty * mixed_prior;
                        if syllables == 1 {
                            lexical -= 0.50 * mixed_prior;
                        }
                    } else if syllables == 1 && complete {
                        lexical -= 0.65;
                    }
                    if word_bias > 0. {
                        let chars = edge.word.chars().count() as f32;
                        // Avoid splitting a common word into isolated
                        // characters. Do not penalize an unfinished tail.
                        if chars == 1. {
                            lexical -= 0.55 * word_bias;
                        }
                        lexical += 0.25 * chars * context_bias;
                        if start == 0 {
                            lexical += 0.5 * (chars - 1.).min(3.) * context_bias;
                        }
                    }
                    let adjustment = spelling.as_ref().map_or(0., |s| {
                        // The network sees the unsegmented spelling, so halve
                        // the fixed penalty for omitted finals on this path.
                        0.25 * s.score(edge.starts, edge.word) + 0.5 * edge.penalty
                    });
                    if start == 0 {
                        let before_context = lexical;
                        if let Some((_, p)) = predicted.iter().find(|(w, _)| w == edge.word) {
                            lexical += if pair && syllables == 2 {
                                // A word predicted from context already matches
                                // both keys. Give it more weight than a matching
                                // first character with an unrelated continuation.
                                (1. + 6000. * p).ln() * 1.4
                            } else {
                                (1. + 200. * p).ln()
                            };
                        }
                        lexical += hints
                            .iter()
                            .filter(|(word, _)| *word == edge.word)
                            .map(|(_, score)| *score)
                            .fold(0f32, f32::max);
                        if edge.word.len() >= 6 && context.contains(edge.word) {
                            lexical += 1.;
                        }
                        if context_bias > 0. {
                            lexical += (lexical - before_context) * 0.35 * context_bias;
                        }
                        // Context predictions have no pronunciation labels either.
                        lexical -= (lexical - before_context) * discount;
                    }
                    let (left, right) = beams.split_at_mut(edge.end);
                    let limit = if edge.end == n { RANKED } else { width };
                    // These paths have no immediate bonus depending on the
                    // history. The LM can only subtract from their score.
                    // Once even a zero cost cannot enter the destination
                    // beam, the rest of this ordered source cannot either.
                    let bounded = start > 0
                        && (confidence == 0. || defer_prior)
                        && (!complete || edge.penalty != 0.);
                    // Even a perfect contextual match can recover at most
                    // this much of the lexical cost on a mixed edge.
                    let recovery = if mixed_prior > 0. {
                        (base_weight - weight) * (1. - discount) * (-edge.lexical).max(0.)
                    } else {
                        0.
                    };
                    for (rank, path) in left[start].iter().enumerate() {
                        if bounded
                            && right[0].len() == limit
                            && path.score + lexical + adjustment + recovery
                                <= right[0][limit - 1].score
                        {
                            break;
                        }
                        let (history, mut lm) = self.model.score(path.history, edge.word);
                        if desktop
                            && start == 0
                            && edge.end == n
                            && syllables == 1
                            && edge.penalty == 0.
                        {
                            // An unseen transition must not bury a well-supported
                            // complete reading under a rare homophone.
                            lm = lm.max(edge.lexical - 1.5);
                        }
                        let mut score =
                            path.score + lexical + (1. - lexical_weight) * lm + adjustment;
                        if start > 0 && ((complete && edge.penalty == 0.) || recovery > 0.) {
                            // Keep a strong prediction from the preceding
                            // characters, even when the bare homophone is
                            // less frequent in the general dictionary.
                            if t9
                                && edge.end == n
                                && context.is_empty()
                                && path.repeats_boundary(input, edge, start)
                            {
                                score += 1.8;
                            }
                            let confidence = ((lm / syllables as f32 + 5.) * 0.5).clamp(0., 1.);
                            score += confidence
                                * (base_weight - weight)
                                * (1. - discount)
                                * (lm - edge.lexical).max(0.);
                        }
                        if abbreviated {
                            score += edge.abbreviation_bonus(&self.model, lm, context.is_empty());
                        }
                        let mut deferred_prior = path.deferred_prior;
                        if confidence > 0. {
                            // Limit the LM discount, without amplifying any
                            // personalization, completion or spelling bonuses.
                            let prior = confidence
                                * (if complete { 1. - lexical_weight } else { 0.68 }
                                    * (edge.lexical - lm - 0.35).max(0.)
                                    + 0.25);
                            if defer_prior {
                                deferred_prior += prior;
                            } else {
                                score += prior;
                            }
                        }
                        if start == 0 && edge.end == n && edge.penalty == 0. {
                            whole = whole.max(edge.lexical);
                        }
                        let hash = text_hash(path.hash, edge.word);
                        let next = Path {
                            history,
                            score,
                            deferred_prior,
                            adjustment: path.adjustment + adjustment,
                            exact: path.exact && edge.penalty == 0.,
                            prev: start,
                            rank,
                            word: edge.word,
                            starts: path.starts | edge.starts,
                            hash,
                            first: if start == 0 { edge.word } else { path.first },
                            first_end: if start == 0 { edge.end } else { path.first_end },
                        };
                        retain(&mut right[0], limit, next);
                        if start == 0 && edge.end < n {
                            partial.push((edge, score));
                        }
                    }
                }
            }
        }
        // Preserve a strong literal entry at a cold start. A daily word
        // model may prefer a familiar homophone over a rarer complete
        // compound that was typed in full.
        let settled = context.is_empty()
            && complete
            && beams[n].first().is_some_and(|p| {
                p.exact && p.prev == 0 && p.starts.count_ones() >= 3 && whole >= WORD_FLOOR
            });
        let reading = self.words.as_ref().and_then(|words| {
            if settled {
                // Only a close alternative with the same boundaries and
                // independent phrase support can challenge a rare entry.
                return if t9 && whole < COMMON_WORD {
                    familiar_phrase(words.spans.as_ref()?, &beams, n)
                } else {
                    None
                };
            }
            rank_paths(
                words,
                &mut beams,
                context,
                n,
                &mut forecast.rows,
                &self.model,
                if t9 && context.is_empty() && complete {
                    PathMode::FullDigits
                } else if desktop && mixed && n >= 16 && context.is_empty() {
                    PathMode::MixedSentence
                } else {
                    PathMode::Regular
                },
            )
        });
        let mut choices = Vec::new();

        // Decide whether and how strongly to repair the spelling on the
        // untouched beam. A common prefix alone cannot rule out a typo.
        // Nor can an infrequent word which happens to share the spelling.
        let compare = allow_tail
            && n >= 4
            && !beams[n]
                .first()
                .is_some_and(|p| p.prev == 0 && p.exact && whole >= CERTAIN_WORD);
        let natural = compare.then(|| {
            beams[n]
                .iter()
                .map(|p| p.score - p.adjustment)
                .fold(f32::NEG_INFINITY, f32::max)
        });
        if defer_prior
            && beams[n].first().is_some_and(|p| p.exact)
            && beams[n].iter().any(|p| p.exact && p.deferred_prior > 0.)
        {
            // Preserve a reading which is substantially more likely with
            // this context than on its own (e.g. a familiar collocation).
            let contextual = !context.is_empty() && {
                let best = beams[n][0].text(&beams);
                self.model.score(hist, &best).1 - self.model.score(History::default(), &best).1
                    > 1.5
            };
            if !contextual {
                // Keep the best complete interpretation and promote genuine
                // dictionary entries. Repeating the same suffix bonus on
                // every near-identical assembly crowds out typo alternatives.
                let mut winner = 0;
                let mut best = f32::NEG_INFINITY;
                for (i, path) in beams[n].iter_mut().enumerate() {
                    if path.exact {
                        let adjusted = path.score + path.deferred_prior;
                        if adjusted > best {
                            best = adjusted;
                            winner = i;
                        }
                        if path.prev == 0 {
                            path.score = adjusted;
                        }
                    }
                }
                beams[n][winner].score = best;
                beams[n].sort_by(|a, b| b.score.total_cmp(&a.score));
            }
        }
        let mut word_repair = None;
        let mut common_repairs = Vec::new();
        if let Some(natural) = natural {
            let mut guesses = Vec::new();
            for (start, paths) in beams[..=n - 4]
                .iter()
                .enumerate()
                .skip(n.saturating_sub(super::correction::LIMIT))
            {
                let Some(prefix) = paths.iter().find(|p| p.exact) else {
                    continue;
                };
                self.repairs
                    .visit(&input.as_bytes()[start..], |node, penalty, chat| {
                        if start == 0 && dialogue && context.is_empty() && !chat && n >= 5 {
                            common_repairs.push(node);
                        }
                        for (w, prior) in self.trie.readings(node, chat).take(3) {
                            let score = prefix.score - prefix.adjustment - penalty
                                + weight * prior
                                + (1. - weight) * self.model.score(prefix.history, w).1;
                            if score > natural - 2. {
                                guesses.push((score, *prefix, w));
                            }
                        }
                    });
            }
            guesses.sort_by(|a, b| b.0.total_cmp(&a.0));
            if let Some(&(best, prefix, word)) = guesses.first() {
                let text = prefix.text(&beams) + word;
                // Give a clean full spelling priority even if a nearby
                // high-frequency phrase looks more likely in this context.
                if best <= natural
                    || (beams[n].first().is_some_and(|p| p.exact)
                        && (n > super::correction::LIMIT || best < natural + 3.5))
                {
                    for path in beams[n].iter().take(2) {
                        add(&mut choices, &path.text(&beams), n);
                    }
                }
                add(&mut choices, &text, n);
                // A long compound can exceed the word index's key limit
                // even though its last word fits. Require a dictionary
                // match for the entire compound before protecting it.
                if prefix.word.is_empty()
                    || prefix.prev == 0
                        && prefix.exact
                        && text.chars().count() >= 4
                        && self.trie.has_compound(&text)
                {
                    word_repair = Some(text);
                }
                // Keep the original interpretation directly selectable.
                // One further correction can help when a key is missing.
                if let Some(path) = beams[n].first() {
                    add(&mut choices, &path.text(&beams), n);
                }
                for &(score, prefix, word) in guesses.iter().skip(1) {
                    if choices.len() >= 3 || score < best - 3. {
                        break;
                    }
                    add(&mut choices, &(prefix.text(&beams) + word), n);
                }
            }
        }
        for (i, path) in beams[n].iter().enumerate() {
            add(&mut choices, &path.text(&beams), n);
            // Keep whole-sentence choices accessible and make the matching
            // first word selectable without confirming the entire sentence.
            if !pair && (i == 2 || i == 5 || i == 8) {
                for route in beams[n].iter().take(i + 1) {
                    if route.first_end < n {
                        add(&mut choices, route.first, route.first_end);
                    }
                }
            }
            if i == 2 {
                search.completions.sort_by(|a, b| b.1.total_cmp(&a.1));
                for &(word, _, hint) in search.completions.iter().take(2) {
                    let position = choices.len();
                    add(&mut choices, word, n);
                    if let Some(c) = choices.get_mut(position) {
                        c.hint = hint.into();
                    }
                }
            }
            if i == 9 {
                break;
            }
        }
        // Prefer the earliest syllable of the best segmentation over a
        // fragment that only happens to have a high standalone frequency.
        let first_end = beams[n].first().map(|p| p.first_end);
        partial.sort_by(|(a, x), (b, y)| {
            (Some(b.end) == first_end)
                .cmp(&(Some(a.end) == first_end))
                .then_with(|| (y / b.end as f32).total_cmp(&(x / a.end as f32)))
        });
        for (edge, _) in partial.iter().take(12) {
            add(&mut choices, edge.word, edge.end);
        }
        for path in &beams[n] {
            add(&mut choices, &path.text(&beams), n);
        }
        // Keep the best conversion in position one. A highly likely next
        // word can remain visible as a completion as the user starts typing.
        if let Some(words) = self.words.as_ref() {
            let mut pos = 1;
            for (word, p) in predicted {
                if *p < 0.008 || pos >= 3 || pos > choices.len() {
                    break;
                }
                if word.len() < 6 || choices[..pos].iter().any(|c| &c.text == word) {
                    continue;
                }
                let spelling = words.spelling(word);
                let digits;
                let code = if t9 {
                    digits = super::data::t9(spelling);
                    &digits
                } else {
                    spelling
                };
                let Some(rest) = code.strip_prefix(input).filter(|rest| !rest.is_empty()) else {
                    continue;
                };
                choices.retain(|c| &c.text != word);
                choices.insert(
                    pos,
                    Choice {
                        text: word.clone(),
                        consumed: n,
                        hint: rest.to_owned(),
                    },
                );
                pos += 1;
            }
            choices.truncate(RANKED);
        }
        // An 'a', 'e' or 'o' amongst consonants can be an initial or a vowel.
        // A compact full-span reading, including a one-edit repair, should
        // not be displaced by a sentence one character per key.
        let short = dialogue && super::initials::short(input);
        if !t9
            && (super::initials::accepts(input) || short)
            && !beams[n].first().is_some_and(|p| p.exact)
            && (initials_only
                || !choices
                    .first()
                    .is_some_and(|c| c.consumed == n && c.text.chars().count() * 2 <= n))
        {
            if let Some(model) = &self.initials {
                let prefixes = if desktop && short && !context.is_empty() {
                    predicted
                } else {
                    &[]
                };
                let sentences =
                    model.predict(self, context, input, &choices, prefixes, &mut forecast.rows);
                let mut pos = usize::from(
                    short
                        && (n == 3 || beams[n].first().is_some_and(|p| p.prev == 0))
                        && !choices.is_empty(),
                );
                if desktop && short && beams[n].first().is_some_and(|p| p.prev == 0) {
                    // Keep a second attested reading ahead of generated alternatives.
                    if choices
                        .get(1)
                        .is_some_and(|c| whole_words.contains(&c.text.as_str()))
                    {
                        pos = 2;
                    }
                }
                for text in sentences {
                    if choices.iter().take(pos).any(|c| c.text == text) {
                        continue;
                    }
                    choices.retain(|c| c.text != text);
                    choices.insert(pos, Choice::new(&text, n));
                    pos += 1;
                }
                choices.truncate(RANKED);
            }
        }
        let mut decoded_digits = false;
        forecast.digits = None;
        if t9 {
            if let Some(result) = self.nine.predict(
                self,
                context,
                input,
                choices.first(),
                self.words.as_ref().map(|w| (w, &mut forecast.rows)),
            ) {
                if dialogue && result.frame.is_some() {
                    forecast.digits = result.frame.map(std::sync::Arc::new);
                }
                let leading = if choices.is_empty() { 5 } else { 4 };
                let mut pos = result.keep.min(choices.len());
                for (rank, word) in result.sentences.into_iter().enumerate() {
                    // A duplicate in the leading group may already occupy
                    // a slot. Don't fill that slot twice at the expense of
                    // a regular reading on the first page.
                    if rank == leading {
                        pos = 5.min(choices.len());
                    }
                    if choices.iter().take(pos).any(|c| c.text == word) {
                        continue;
                    }
                    choices.retain(|c| c.text != word);
                    choices.insert(pos, Choice::new(&word, n));
                    pos += 1;
                    if pos == 1 && choices.len() > 1 {
                        pos += 1;
                    }
                }
                decoded_digits = true;
                choices.truncate(RANKED);
            }
        }
        let mut encoded = None;
        if let Some(phrases) = self.dialogue.as_ref().filter(|_| dialogue) {
            let exact = beams[n].first().is_some_and(|p| p.exact);
            let layout = if decoded_digits {
                Input::RankedDigits
            } else if t9 {
                Input::Digits
            } else {
                Input::Letters
            };
            encoded = self
                .keys
                .supplement(self, input, context, layout, exact, &mut choices);
            let reading = if exact {
                Reading::Exact
            } else {
                Reading::Unconfirmed
            };
            phrases.suggest(&self.trie, input, context, t9, reading, &mut choices);
            // Inside a clause only use attested phrase extensions, never
            // splice a speculative ending onto a partially committed word.
            let aligned_initials = !t9
                && short
                && n >= 4
                && choices.first().is_some_and(|c| c.text.chars().count() == n);
            let spelled = exact
                && n >= 6
                && choices
                    .first()
                    .is_some_and(|c| c.text == beams[n][0].text(&beams));
            if (spelled || aligned_initials)
                && crate::prediction::at_start(context)
                && !input.contains('\'')
            {
                self.complete_phrase(input, t9, &mut choices);
            }
            choices.truncate(RANKED);
        }
        if let Some(fields) = self.fields.as_ref().filter(|_| dialogue) {
            let attested = |c: &Choice| {
                c.consumed == n
                    && (!c.hint.is_empty()
                        || whole_readings.contains(&c.text.as_str())
                        || self
                            .words
                            .as_ref()
                            .is_some_and(|w| !w.spelling(&c.text).is_empty()))
            };
            let reading = match beams[n].first() {
                Some(p)
                    if p.prev > 0
                        && n >= 4
                        && choices.first().is_some_and(|head| {
                            head.consumed == n && !attested(head) && head.text == p.text(&beams)
                        }) =>
                {
                    if p.exact {
                        Reading::Assembled
                    } else {
                        Reading::Guessed
                    }
                }
                Some(p) if p.exact => Reading::Exact,
                _ => Reading::Unconfirmed,
            };
            // Retain a fifth lexical choice if a generated alternative can move down.
            let fifth = choices
                .get(4)
                .filter(|c| attested(c))
                .map(|c| c.text.clone());
            fields.suggest(&self.trie, input, context, t9, reading, &mut choices);
            if let (Some(text), Some(sixth)) = (fifth, choices.get(5)) {
                if sixth.text == text {
                    if let Some(drop) = (3..5).rev().find(|&i| !attested(&choices[i])) {
                        choices[drop..=5].rotate_left(1);
                    }
                }
            }
            choices.truncate(RANKED);
        }
        // Lexical dialogue suggestions also occupy early slots. Recover a
        // recurring combination only after those tables have been merged.
        if let Some(words) = self.words.as_ref().filter(|_| t9 && context.is_empty()) {
            if decoded_digits && n <= 8 {
                self.nine.add_opening(input, words, &mut choices);
            }
            if decoded_digits && matches!(source, Source::Dialogue) {
                self.nine
                    .add_replies(input, self, words, true, &mut choices);
            }
            choices.truncate(RANKED);
        }
        // A long run of ambiguous digits may be neither a complete
        // spelling nor a confident sentence. Try one short aligned opening
        // only if neither decoder provided a usable full path.
        if t9
            && n > 6
            && context.is_empty()
            && !input.contains('\'')
            && beams[n].is_empty()
            && !choices.iter().any(|c| c.consumed == n)
        {
            for cut in (3..=6).rev() {
                if let Some(decoded) = self.nine.predict(self, "", &input[..cut], None, None) {
                    for word in decoded.sentences.into_iter().take(2) {
                        add(&mut choices, &word, cut);
                    }
                    break;
                }
            }
        }
        // A cold-start numeric sentence can have no independent lexical
        // path for the remaining digits. Keep the original suffix selectable
        // alongside alternatives derived from the new context.
        let (following, digit_prefix, selected, spelled_prefix) = match source {
            Source::Partial {
                suffix,
                digits,
                selected,
                spelled_prefix,
            } => (
                suffix
                    .filter(|p| {
                        !p.fallback
                            || choices.is_empty()
                            // Two initials can also denote one complete
                            // syllable. Keep the old boundary if the new
                            // context independently confirms the same tail
                            // among the leading five digit readings and
                            // there is still no complete lexical path.
                            || t9 && decoded_digits && beams[n].is_empty()
                                && p.spelling.starts.count_ones() as usize == n
                                && choices.iter().take(5).any(|c| c.consumed == n && c.text == p.spelling.text)
                    })
                    .map(|p| &p.spelling),
                digits.filter(|_| t9 && !input.contains('\'')),
                selected,
                spelled_prefix,
            ),
            _ => (None, None, "", false),
        };
        if let Some(s) = following {
            choices.retain(|c| c.text != s.text);
            choices.insert(0, Choice::new(&s.text, n));
            choices.truncate(RANKED);
            encoded = Some((s.text.clone(), s.starts));
        }
        // An alternate T9 word can end inside the previous reading. If the
        // remaining digits form no lexical path, let the user resolve the
        // first initial by hand instead of leaving an empty candidate bar.
        if t9 && n > 1 && choices.is_empty() {
            let first = &input[..1];
            let mut singles: Vec<_> = self
                .trie
                .children(0)
                .filter(|&(_, id)| self.trie.digits[id as usize].starts_with(first))
                .flat_map(|(node, _)| self.trie.readings(node, false).take(6))
                .map(|(word, prior)| {
                    (
                        word,
                        weight * prior + (1. - weight) * self.model.score(hist, word).1,
                    )
                })
                .collect();
            singles.sort_by(|a, b| b.1.total_cmp(&a.1));
            for (word, _) in singles {
                add(&mut choices, word, 1);
                if choices.len() == RANKED {
                    break;
                }
            }
        }
        let cold = context.is_empty() && following.is_none();
        if cold && dialogue && complete {
            if let Some((text, starts)) = choices
                .first()
                .and_then(|c| self.particle_reading(&beams, input, t9, c))
            {
                if promote(&mut choices, &text, n, 0) {
                    encoded = Some((text, starts));
                }
            }
        }
        let alternate = if desktop || (initials_only && dialogue) {
            self.trie.include_initials(
                input,
                &mut choices,
                beams[n].first().is_some_and(|p| p.exact),
                cold,
                &self.model,
            )
        } else {
            Vec::new()
        };
        // A frequent term plus a final interrogative particle can be
        // missing from the short-initial encoder. Only challenge a close
        // generated combination, never a literal or a learned reply.
        if cold
            && dialogue
            && initials_only
            && (4..=6).contains(&n)
            && beams[n].first().is_some_and(|p| {
                p.prev > 0
                    && p.first_end < n - 1
                    && choices.first().is_some_and(|c| c.text == p.text(&beams))
            })
        {
            let top = beams[n][0];
            if let Some(q) = beams[n].iter().take(5).find(|p| {
                p.prev == n - 1
                    && p.first_end == p.prev
                    && p.score >= top.score - 3.
                    && matches!(p.word, "吗" | "呢" | "么")
                    && p.starts.count_ones() == n as u32
                    && partial.iter().any(|(e, _)| {
                        e.end == p.prev && e.word == p.first && e.lexical >= WORD_FLOOR
                    })
            }) {
                let text = q.text(&beams);
                if promote(&mut choices, &text, n, 0) {
                    encoded = Some((text, q.starts));
                }
            }
        }
        if pair && cold && alternate.is_empty() {
            // For ambiguous pairs reserve at most one early slot for a
            // high-frequency alternative the character model ranked lower.
            for word in whole_words.iter().take(4) {
                if promote(&mut choices, word, n, 4) {
                    break;
                }
            }
        }
        if n >= 6 && following.is_none() {
            if let Some(natural) = natural {
                let exact = beams[n].first().is_some_and(|p| p.exact);
                if let Some(recovered) = self.recover_sentence(
                    input,
                    context,
                    spelling.as_ref(),
                    RepairReference {
                        natural,
                        exact,
                        word: word_repair.filter(|word| {
                            choices
                                .first()
                                .is_some_and(|c| c.consumed == n && c.text == *word)
                        }),
                    },
                    &mut forecast.rows,
                    &mut choices,
                ) {
                    encoded = Some(recovered);
                }
            }
        }
        if let Some(term) = mixed_term {
            let shorter = cold
                && choices.first().is_some_and(|c| {
                    c.consumed == n
                        && c.hint.is_empty()
                        && c.text.chars().count() < term.starts.count_ones() as usize
                });
            if promote(&mut choices, term.word, n, if shorter { 0 } else { 2 }) && shorter {
                encoded = Some((term.word.to_owned(), term.starts));
            }
        }
        if nearby.len() >= 6
            && choices
                .first()
                .is_some_and(|c| c.consumed == n && c.hint.is_empty())
        {
            if (3..=4).contains(&n) && (initials_only || t9 && !beams[n].iter().any(|p| p.exact)) {
                let terms = if t9 { &digit_terms } else { &alternate };
                contextual.extend(terms.iter().filter(|(w, _)| w.chars().count() == n).map(
                    |&(word, lexical)| Edge {
                        word,
                        lexical,
                        end: n,
                        starts: (1u64 << n) - 1,
                        penalty: 0.,
                    },
                ));
            }
            contextual.sort_unstable_by(|a, b| {
                b.lexical
                    .total_cmp(&a.lexical)
                    .then_with(|| a.word.cmp(b.word))
            });
            let mut high = 2;
            let mut best = None;
            for edge in contextual.iter().take(24) {
                let score = self.trie.related(edge.word, nearby);
                if score > high {
                    high = score;
                    best = Some(edge);
                }
            }
            if let Some(edge) = best {
                if promote(&mut choices, edge.word, n, 0) {
                    encoded = Some((edge.word.to_owned(), edge.starts));
                }
            }
        }
        // A complete phonetic match in the optional PCL1 index. Preserve
        // the user's spelling boundaries and never replace a chosen cut.
        let classic = if dialogue {
            self.classics
                .as_ref()
                .and_then(|index| index.find(input, context, t9))
        } else {
            None
        };
        let mut alternate_classic = None;
        let mut classic_head = false;
        if let Some(hit) = classic {
            let direct = hit.complete && hit.priority >= 45 && n >= 8;
            let spelled_out = beams[n].first().is_some_and(|p| p.exact);
            let likely = !t9
                && !spelled_out
                && (hit.priority >= 85 || hit.starts.count_ones() >= 5 && hit.priority >= 50);
            // Many ordinary phrases share all four initials with a well
            // known idiom. Let an abbreviated quote win a close call,
            // but do not overrule a stronger conversational reading.
            let protected = choices.first().is_some_and(|head| {
                head.text != hit.text
                    && head.consumed == n
                    && (self.trie.has_compound(&head.text)
                        || (!hit.complete
                            && head.text.chars().count() == n
                            && self.model.score(hist, &head.text).1
                                > self.model.score(hist, &hit.text).1 + 1.5))
            });
            if hit.linked
                || (!protected && (direct || likely) && !Choice::protect_single(&choices, n))
            {
                if promote(&mut choices, &hit.text, n, 0)
                    || choices[0].consumed == n && choices[0].hint.is_empty()
                {
                    classic_head = true;
                    encoded = Some((hit.text, hit.starts));
                }
            } else {
                alternate_classic = Some(hit);
            }
        }
        let mut spelling = mix_prefixes(
            &mut choices,
            &search,
            &partial,
            &beams,
            encoded,
            following.is_some(),
        );
        self.trie.append_homophones(&mut choices, input, t9);
        // The sentence beam can fill up before a less likely dictionary
        // word is reached. It should still be selectable on later pages.
        append_exact(
            &mut choices,
            n,
            alternate
                .iter()
                .map(|p| p.0)
                .chain(whole_words.iter().copied()),
        );
        let assembled = beams[n]
            .first()
            .filter(|p| {
                plain && !has_literal && p.exact && p.prev > 0 && p.starts.count_ones() >= 3
            })
            .map(|p| p.starts);
        self.supplement(&mut choices, input, assembled);
        // Prefer the boundary of the sentence on display. A reading with one
        // character per key has no path in the numeric lattice.
        let first = choices.first().map_or(0, |c| {
            if let Some(s) = &spelling {
                (s.starts & s.starts.wrapping_sub(1)).trailing_zeros() as usize
            } else if c.consumed == n && c.text.chars().count() == n {
                1
            } else {
                let end = beams.iter().rposition(|b| !b.is_empty()).unwrap_or(0);
                let starts = beams[end].first().map_or(0, |p| p.starts);
                (starts & starts.wrapping_sub(1)).trailing_zeros() as usize
            }
        });
        // A clean spelling needs no words with omitted finals below it.
        let spelled = beams[n].first().is_some_and(|p| p.exact);
        if spelled {
            partial.retain(|(e, _)| e.penalty == 0.);
        }
        // Once the user has actually selected one character per digit,
        // do not exhaust hundreds of longer readings before the next initial.
        let first = if digit_prefix.is_some() && n > 1 {
            1
        } else {
            first
        };
        self.spell_out(
            &mut choices,
            &search,
            first,
            (!context.is_empty()).then_some(hist),
            &partial,
            if digit_prefix.is_some() {
                DigitOpening::AfterPick
            } else if decoded_digits && n >= 5 && !spelled && dialogue && context.is_empty() {
                DigitOpening::ColdSentence
            } else {
                DigitOpening::Ordinary
            },
        );
        self.lift_pieces(&mut choices, n, hist, spelling.as_ref(), t9, spelled);
        // An aligned, reusable suffix already has its own selectable
        // openings. Never displace those with a speculative dictionary join.
        if let Some(prefix) = digit_prefix.filter(|_| following.is_none()) {
            self.offer_digit_endings(&mut choices, input, prefix, context, hist);
        } else if !selected.is_empty() && following.is_none() {
            self.offer_endings(&mut choices, &mut search, selected, hist);
        }
        if !digit_terms.is_empty() && (digit_prefix.is_some() || !beams[n].iter().any(|p| p.exact))
        {
            digit_terms.sort_by(|a, b| b.1.total_cmp(&a.1).then_with(|| a.0.cmp(b.0)));
            let mut slot = if digit_prefix.is_some() { 7 } else { 8 };
            for (term, _) in digit_terms.into_iter().take(20) {
                if term.chars().count() == n && promote(&mut choices, term, n, slot) {
                    slot += if slot < 18 { 3 } else { 2 };
                }
            }
        }
        if let Some(edge) = literal {
            // An exact dictionary word can be more plausible than a pile of
            // individually frequent fragments. Keep contextual and
            // repaired readings, and preserve competing segmentations.
            let prefer = context.is_empty()
                && plain
                && spelled
                && (dominant_literal || unique_literal && beams[n][0].prev > 0)
                && beams[n][0].starts == edge.starts
                && choices.first().is_some_and(|top| {
                    top.consumed == n
                        && top.hint.is_empty()
                        && top.text == beams[n][0].text(&beams)
                        && (edge.lexical >= CERTAIN_WORD
                            || self.model.score(hist, &top.text).1
                                < -5. * edge.starts.count_ones() as f32)
                        && !known_homophone(&top.text)
                });
            promote(&mut choices, edge.word, n, if prefer { 0 } else { 5 });
        }
        let opening = choices
            .iter()
            .take(9)
            .filter(|c| c.consumed < n && c.text.chars().count() == 1)
            .min_by_key(|c| c.consumed != first)
            .map(|c| c.consumed);
        let exact_hits = self.rank_exact(
            &mut choices,
            input,
            t9,
            ((context.is_empty() || dialogue && !classic_head && selected.is_empty())
                && following.is_none()
                && digit_prefix.is_none())
            .then_some(context),
            &mut spelling,
            &beams,
        );
        if !t9 {
            let aligned = spelling.as_ref().map_or(0, |s| s.starts);
            self.check_openings(&mut choices, input, aligned);
        }
        // Beam pruning can hide a valid full reading. Only the syllable
        // lattice can rule one out, even for a two-syllable word.
        let abbreviated_digits = t9
            && n >= 2
            && dialogue
            && !spelled
            && (if n >= 8 {
                omissions
            } else {
                self.trie.min_omissions(input, true)
            }) != Some(0);
        let mut preferred = None;
        if (3..=if t9 { 8 } else { 24 }).contains(&n)
            && (initials_only
                || !spelled
                    && if t9 {
                        abbreviated_digits
                            && (n >= 5
                                || self
                                    .exact
                                    .as_ref()
                                    .is_some_and(|w| w.field_context(context)))
                    } else {
                        (n >= 4 || input.contains(['a', 'e', 'o']))
                            && !input.contains('\'')
                            && !complete
                    })
            && dialogue
            && following.is_none()
            && digit_prefix.is_none()
            && selected.is_empty()
            && !input.as_bytes().iter().all(|b| *b == input.as_bytes()[0])
        {
            preferred = self.offer_initial_terms(
                &mut choices,
                input,
                t9,
                classic_head,
                context,
                &mut spelling,
            );
        }
        if let Some(hit) = alternate_classic {
            // Four digits can already express several frequent replies.
            // Keep ambiguous abbreviated quotations off that first page.
            let place = if t9 && !hit.complete {
                9
            } else if hit.priority < 45 {
                12
            } else if hit.complete || hit.priority >= 85 {
                3
            } else {
                7
            };
            promote(&mut choices, &hit.text, n, place);
        }
        if let Some(path) = spelling
            .as_ref()
            .filter(|_| digit_prefix.is_none() && following.is_none())
        {
            self.offer_spelled_prefix(&mut choices, input, t9, path);
        }
        let restore = opening.is_some() || digit_prefix.is_some();
        if restore
            || spelling
                .as_ref()
                .is_some_and(|s| s.starts.count_ones() >= 3)
        {
            keep_opening(&mut choices, n, opening.unwrap_or(first), restore);
        }
        if t9 && context.is_empty() && matches!(source, Source::Dialogue) {
            if decoded_digits && n >= 4 {
                refine_initial_page(&mut choices, n);
            } else if let Some(words) = self.words.as_ref().filter(|_| !decoded_digits) {
                // Mixed and full readings acquire most of their alternatives
                // during spell_out. Reserve those before ambiguous replies.
                self.nine
                    .add_replies(input, self, words, false, &mut choices);
            }
        }
        if t9
            && n >= 2
            && !input.contains('\'')
            && !input.as_bytes().iter().all(|b| *b == input.as_bytes()[0])
            && (digit_prefix.is_some() || abbreviated_digits || n <= 4 && dialogue && !spelled)
        {
            self.offer_digit_terms(&mut choices, input, digit_prefix.is_some());
        }
        if !t9
            && !spelled
            && dialogue
            && context.is_empty()
            && selected.is_empty()
            && following.is_none()
            && choices.len() > 9
        {
            if !common_repairs.is_empty() && !classic_head && exact_hits.is_empty() {
                self.prefer_word_repair(input, &mut choices, &common_repairs);
            }
            self.keep_repair_reading(input, &mut choices);
            if !classic_head
                && exact_hits.is_empty()
                && !(choices[0].consumed == n && choices[0].text.len() <= 3)
            {
                self.mixed_pairs(input, &mut choices, &whole_readings, &mut spelling);
            }
        }
        if t9 && dialogue && context.is_empty() {
            if spelled && following.is_none() && digit_prefix.is_none() && selected.is_empty() {
                full_digit_page(&mut choices, n);
            }
            if following.is_none() && digit_prefix.is_none() && selected.is_empty() && !classic_head
            {
                let replies = super::initials::DigitReplies::new(input);
                self.nine.alternate_replies(
                    &replies,
                    self,
                    &mut choices,
                    abbreviated_digits,
                    &exact_hits,
                    decoded_digits,
                );
                self.nine
                    .short_terms(&replies, self, &mut choices, &exact_hits);
                self.nine
                    .reserve_short_reply(&replies, self, &mut choices, &exact_hits);
                self.prefer_spelled_pair(input, &mut choices, &exact_hits);
                if let Some(term) = self.spelled_term(input, &choices, &exact_hits) {
                    choices.swap(0, 1);
                    spelling = Some(term);
                }
                self.nine
                    .replace_digit_guesses(&replies, self, &mut choices, &exact_hits);
                if let Some(frame) = forecast.digits.as_ref().filter(|_| abbreviated_digits) {
                    self.nine.first_digits(frame, self, input, &mut choices);
                }
                if abbreviated_digits && decoded_digits {
                    self.nine
                        .offer_clause_fallback(&replies, self, &mut choices);
                }
                // Rank within the finished page. Using this term earlier
                // could exclude a reply or a prefix before it was scored.
                if let Some((head, term)) = preferred {
                    if choices
                        .first()
                        .is_some_and(|c| c.text == head && c.consumed == n)
                    {
                        if let Some(i) = choices
                            .iter()
                            .take(9)
                            .position(|c| c.consumed == n && c.text == term && c.hint.is_empty())
                        {
                            choices[..=i].rotate_right(1);
                        }
                    }
                }
            }
        }
        if dialogue {
            if let Some(fields) = self.fields.as_ref() {
                self.offer_field_initials(&mut choices, fields, input, t9, &exact_hits);
            }
        }
        // Let corrections, user selections and field vocabulary settle
        // first. A literal reading may only pass its original competitor
        // within this page, leaving the set of offered cuts intact.
        if following.is_none() && digit_prefix.is_none() && selected.is_empty() && !classic_head {
            if let Some((guess, literal)) = reading {
                let complete = |c: &Choice| c.consumed == n && c.hint.is_empty();
                if choices
                    .first()
                    .is_some_and(|c| complete(c) && c.text == guess)
                {
                    if let Some(at) = choices
                        .iter()
                        .take(super::PAGE)
                        .position(|c| complete(c) && c.text == literal.text)
                    {
                        choices[..=at].rotate_right(1);
                        spelling = Some(literal);
                    }
                }
            }
        }
        // Two final consonants may be an adjacent-key slip (pa -> ps)
        // after a spelled prefix. In an all-initial sequence keep both
        // syllables separate so the extra repairs do not crowd out cuts.
        if plain && n >= 2 && !selected.is_empty() && (!consonants || n == 2 && spelled_prefix) {
            self.alternate_repair_cuts(input, &mut choices);
        }
        if plain
            && n > 4
            && context.is_empty()
            && selected.is_empty()
            && !classic_head
            && following.is_none()
            && exact_hits.len() > 6
            && !self.whole_syllable(input, false)
        {
            self.share_homophones(&mut choices, input, &exact_hits);
        }
        (choices, spelling)
    }

    // The seventh exact spelling normally starts on page five. With
    // comparable priors and only weak specialist evidence for the sixth,
    // exchange the seventh for an unlisted assembly. Never move a cut.
    fn share_homophones(&self, row: &mut [Choice], input: &str, hits: &[super::exact::Hit]) {
        let (a, b) = (&hits[5], &hits[6]);
        if a.starts.count_ones() != 2
            || a.starts != b.starts
            || a.weight > b.weight.saturating_add(8)
            || !a.topic
            || a.known
            || a.supported
            || a.references != 0
            || b.topic && !b.known && !b.supported && b.references == 0
        {
            return;
        }
        let complete = |c: &Choice| c.consumed == input.len() && c.hint.is_empty();
        let Some(old) = row.iter().position(|c| c.text == b.text) else {
            return;
        };
        if old < 18 || !complete(&row[old]) {
            return;
        }
        // Only replace a repeated opening with a new one. Preserve
        // every original page-one choice on one of the first two pages.
        let competing = row[..9].iter().any(|c| c.text == a.text);
        let new_start = !row[..9]
            .iter()
            .any(|c| c.text.as_bytes().get(..3) == b.text.as_bytes().get(..3));
        let (mut first, mut spare) = (None, None);
        for i in 5..18 {
            let c = &row[i];
            if c.text.len() != 6
                || !complete(c)
                || !row[..i].iter().any(|other| {
                    other.consumed == input.len()
                        && other.text.len() == 6
                        && other.text.as_bytes()[..3] == c.text.as_bytes()[..3]
                })
            {
                continue;
            }
            if i < 9 && c.text == a.text {
                first.get_or_insert(i);
            } else if !hits.iter().any(|h| c.text == h.text)
                && !self.trie.has_compound(&c.text)
                && !known_homophone(&c.text)
                && !self.dialogue.as_ref().is_some_and(|d| d.contains(&c.text))
                && !self.fields.as_ref().is_some_and(|d| d.contains(&c.text))
                && self.trie.aligns(&c.text, input, false)
            {
                if i < 9 {
                    first = Some(i);
                } else {
                    spare = Some(i);
                }
            }
        }
        if let Some(spare) = spare {
            row.swap(old, spare);
            if let Some(i) = first.filter(|_| competing && new_start) {
                row.swap(i, spare);
            }
        }
    }

    // A domain word and a sequence of unrelated words may be fully
    // spelled with the same keys. Protect known words and fluent replies.
    // Use the actual boundaries of the winner for subsequent prefix picks.
    fn spelled_term(
        &self,
        input: &str,
        row: &[Choice],
        hits: &[super::exact::Hit],
    ) -> Option<Spelling> {
        let n = input.len();
        if !(8..=24).contains(&n) || row.len() < 2 {
            return None;
        }
        let (head, next) = (&row[0], &row[1]);
        if head.consumed != n
            || !head.hint.is_empty()
            || next.consumed != n
            || !next.hint.is_empty()
            || head.text.len() < next.text.len()
        {
            return None;
        }
        let fields = self.fields.as_ref()?;
        let starts = fields.spelled_digit_term(&self.trie, &next.text, input)?;
        let w = &head.text;
        if colloquial(w)
            || self.trie.known_word(w)
            || self.trie.has_compound(w)
            || known_homophone(w)
            || hits.iter().any(|h| h.text == *w)
            || fields.contains(w)
            || self.dialogue.as_ref().is_some_and(|d| d.contains(w))
        {
            return None;
        }
        let cutoff = if next.text.len() == 9 {
            -6.0
        } else if w.get(..6) == next.text.get(..6) {
            -5.6
        } else {
            -4.8
        };
        (self.model.score(History::default(), w).1 < cutoff * w.chars().count() as f32).then(|| {
            Spelling {
                text: next.text.clone(),
                starts,
            }
        })
    }

    // Reserve page one for a fluent four-syllable reading when a
    // weaker noun pair would displace it. The join stays selectable.
    fn keep_chat_reading(&self, row: &[Choice], n: usize, pair: &super::exact::Compound) -> bool {
        if pair.technical
            || pair.text.len() != 12
            || row.len() < 9
            || pair.confirmed && pair.score >= 120
        {
            return false;
        }
        let head = &row[0].text;
        if head.len() != 12 || row[0].consumed != n {
            return false;
        }
        // Several strong paths can agree on the conversational opening
        // even if an unfamiliar ending has a low sentence score.
        if !pair.confirmed
            && head.starts_with(['我', '你', '他', '她', '它', '咱', '您', '谁'])
            && head.as_bytes()[..3] != pair.text.as_bytes()[..3]
            && row[..5]
                .iter()
                .filter(|c| {
                    c.consumed == n
                        && c.text.len() == 12
                        && c.text.as_bytes()[..6] == head.as_bytes()[..6]
                })
                .count()
                >= 3
        {
            return true;
        }
        let chat = colloquial(head)
            || head.starts_with(['他', '她', '它'])
            || head.ends_with('也')
            || head.contains('的');
        if !chat {
            if pair.confirmed || pair.score >= 116 {
                return false;
            }
            // Require independent support for the first word as well
            // as a competing conversational or repeated ending.
            let mut first = false;
            let mut spoken = false;
            let mut same = 0;
            for c in &row[..9] {
                if c.consumed != n || c.text.len() != 12 {
                    continue;
                }
                first |= c.text.as_bytes()[..6] == pair.text.as_bytes()[..6];
                if c.text.as_bytes()[6..] == head.as_bytes()[6..] {
                    same += 1;
                }
                spoken |= colloquial(&c.text);
            }
            if !first || !spoken && (same < 3 || head.as_bytes()[6..] == pair.text.as_bytes()[6..])
            {
                return false;
            }
        }
        self.model.score(History::default(), head).1 >= if chat { -23. } else { -26. }
    }

    // A second extension of two *already complete* syllables can hide
    // a frequent homophone just beyond the page boundary. Trade places
    // across that boundary without disturbing cuts or unfinished finals.
    fn prefer_spelled_pair(&self, keys: &str, row: &mut [Choice], hits: &[super::exact::Hit]) {
        let n = keys.len();
        if !(4..=8).contains(&n)
            || hits.is_empty()
            || row.len() <= 9
            || row[0].consumed != n
            || row[0].text.len() != 6
            || !row[0].hint.is_empty()
        {
            return;
        }
        let mut extensions = row.iter().take(18).enumerate().filter_map(|(i, c)| {
            (c.consumed == n
                && c.text.len() >= 9
                && !c.hint.is_empty()
                && c.hint.bytes().all(|b| b.is_ascii_digit()))
            .then_some(i)
        });
        let Some(i) = extensions.nth(1).filter(|&i| i >= 4) else {
            return;
        };
        if row[i]
            .text
            .get(..6)
            .and_then(|w| self.trie.leading_reading(w, keys))
            .is_none()
        {
            return;
        }
        let next = if i < 9 { 9 } else { 18 };
        // Keep the first heavily attested word. If there isn't one,
        // recover an ordinary homophone just beyond the first page.
        // Use its base dictionary prior to separate close alternatives.
        let mut best = None;
        let mut priority = 0;
        for (j, c) in row.iter().enumerate().take(36).skip(next) {
            if c.consumed != n || c.text.len() != 6 || !c.hint.is_empty() {
                continue;
            }
            let Some(hit) = hits.iter().find(|h| h.text == c.text) else {
                continue;
            };
            if hit.weight >= 80 {
                best = Some(j);
                break;
            }
            if j < 14 && hit.weight >= 40 {
                let score =
                    hit.weight + 20 * u8::from(self.trie.frequent_word(&c.text, COMMON_WORD));
                if score > priority {
                    best = Some(j);
                    priority = score;
                }
            }
        }
        if let Some(j) = best {
            row.swap(i, j);
        }
    }

    // Only offer another typo cut after a manual pick, for a character that
    // the user can already select as an initial. Keep that original cut
    // and require the remaining spelling to be fully readable.
    fn alternate_repair_cuts(&self, input: &str, row: &mut Vec<Choice>) {
        const VISIBLE: usize = 3 * RANKED;
        if !row
            .iter()
            .take(VISIBLE)
            .any(|c| c.consumed == 1 && c.text.len() == 3)
        {
            return;
        }
        let tails = self.trie.suffixes(input, false).0;
        let mut slot = RANKED;
        self.repairs.adjacent(input.as_bytes(), |node, end| {
            if tails >> end & 1 == 0 {
                return;
            }
            for (word, _) in self.trie.readings(node, false).take(6) {
                if slot >= RANKED + 6 {
                    return;
                }
                if word.len() != 3 {
                    continue;
                }
                let Some(index) = row
                    .iter()
                    .take(VISIBLE)
                    .position(|c| c.consumed == 1 && c.hint.is_empty() && c.text == word)
                else {
                    continue;
                };
                if row.iter().any(|c| c.consumed == end && c.text == word) {
                    continue;
                }
                let mut choice = Choice::new(word, end);
                if end < input.len() {
                    choice.hint = format!("{}'", &input[..end]);
                } else {
                    row[index].hint = format!("{}'", &input[..1]);
                }
                row.insert(slot.min(row.len()), choice);
                slot += 1;
            }
        });
    }

    // Use the actual reading from the repair index. Looking the word
    // up again by each character's dominant pronunciation loses e.g.
    // "di" in 地方. Reorder only complete choices visible on page one.
    fn prefer_word_repair(&self, input: &str, row: &mut [Choice], repairs: &[usize]) {
        let n = input.len();
        let lead = &row[0];
        if n < 5
            || lead.consumed != n
            || !lead.hint.is_empty()
            || !matches!(lead.text.len(), 6 | 9 | 12)
            || self
                .dialogue
                .as_ref()
                .is_some_and(|d| d.curated(&lead.text))
            || known_homophone(&lead.text)
        {
            return;
        }
        let trie = &self.trie;
        let at_node = |id, text: &str| {
            trie.words(id)
                .find(|(w, _)| *w == text)
                .map(|(_, p)| (id, p))
        };
        let current = trie
            .selected_node(&lead.text)
            .and_then(|id| at_node(id, &lead.text))
            .or_else(|| repairs.iter().find_map(|&id| at_node(id, &lead.text)));
        if current.is_some_and(|(_, p)| p >= -11.5) {
            return;
        }
        for (i, c) in row.iter().enumerate().take(4).skip(1) {
            if c.consumed != n || !c.hint.is_empty() {
                break;
            }
            if c.text.len() > lead.text.len() {
                continue;
            }
            let word = c.text.as_str();
            let Some((node, prior)) = repairs.iter().find_map(|&id| {
                trie.words(id)
                    .take(3)
                    .find(|&(w, p)| w == word && p >= -11.3)
                    .map(|(_, p)| (id, p))
            }) else {
                continue;
            };
            if current.is_some_and(|(_, p)| prior - p < 3.) || trie.aligns(word, input, false) {
                continue;
            }
            let duplicate = input.as_bytes()[0] == input.as_bytes()[1]
                && lead.text.len() == word.len() + 3
                && lead.text.ends_with(word)
                && self.repairs.spells(&input.as_bytes()[1..], node);
            let same =
                current.is_some_and(|(id, _)| id == node) && !trie.aligns(&lead.text, input, false);
            if duplicate
                || same
                || current.is_none()
                    && !trie.has_compound(&lead.text)
                    && (word.len() < lead.text.len()
                        || self.text_prior(&lead.text) < self.text_prior(word) - 3.)
            {
                row[..=i].rotate_right(1);
                break;
            }
        }
    }

    // A complete first syllable and a single final initial can spell a
    // word missing from the beam. Use the actual readings before pruning:
    // a polyphonic character need not have its most common pronunciation.
    fn mixed_pairs(
        &self,
        input: &str,
        row: &mut Vec<Choice>,
        readings: &[&str],
        spelling: &mut Option<Spelling>,
    ) {
        let n = input.len();
        if !(3..=7).contains(&n)
            || !input.is_ascii()
            || self.is_syllable(input)
            || !self.is_syllable(&input[..n - 1])
            || self.trie.min_omissions(input, false) == Some(0)
        {
            return;
        }
        let Some(table) = self.exact.as_ref() else {
            return;
        };
        let hits = table.initials(input, false, n - 1);
        // A repeated reading can occupy almost the entire page. Retain
        // the best non-repeated assembly and use other slots for new terms.
        let repeat =
            |c: &Choice| c.text.len() == 6 && c.text.as_bytes()[..3] == c.text.as_bytes()[3..];
        let mut slot = if row.iter().take(5).all(repeat) { 6 } else { 5 };
        let mut late = 18;
        let limit = row.len().min(36);
        for h in &hits {
            if h.initial_score() < 27 {
                break;
            }
            if !crate::review::safe_han(&h.text, 2) {
                continue;
            }
            let old = row.iter().position(|c| c.text == h.text);
            if old.is_some_and(|i| i < 9 || row[i].consumed != n || !row[i].hint.is_empty()) {
                continue;
            }
            let Some(pos) = (slot..limit).find(|&i| {
                let c = &row[i];
                c.text.len() == 6
                    && c.consumed == n
                    && c.hint.is_empty()
                    && !readings.contains(&c.text.as_str())
                    && !self.trie.known_word(&c.text)
                    && !hits.iter().any(|t| t.text == c.text)
            }) else {
                // If both pages contain only genuine readings, reserve
                // the next few slots for missing terms.
                slot = limit;
                if old.is_none() && late <= row.len() && late < 22 && h.initial_score() >= 45 {
                    row.insert(late, Choice::new(&h.text, n));
                    late += 1;
                }
                continue;
            };
            if old.is_some_and(|i| i <= pos) {
                continue;
            }
            let index = old.unwrap_or_else(|| {
                let i = row.len().min(36);
                row.insert(i, Choice::new(&h.text, n));
                i
            });
            row.swap(index, pos);
            slot = pos + 1;
        }
        // Require lexical and glossary evidence before changing the lead.
        // A technical word with no support in ordinary text stays an option.
        let Some(h) = hits
            .iter()
            .filter(|h| {
                h.known && h.supported && h.references > 0 && (h.references >= 2 || h.weight >= 72)
            })
            .max_by_key(|h| h.weight)
            .filter(|h| h.weight >= 64)
        else {
            return;
        };
        let head = &row[0];
        if head.consumed != n
            || head.text.len() != 6
            || !head.hint.is_empty()
            || h.text == head.text
            || self
                .dialogue
                .as_ref()
                .is_some_and(|d| d.curated(&head.text))
            || known_homophone(&head.text)
        {
            return;
        }
        let Some(i) = row
            .iter()
            .take(9)
            .position(|c| c.text == h.text && c.consumed == n && c.hint.is_empty())
        else {
            return;
        };
        let prior = self.text_prior(&head.text);
        if let Some(old) = hits.iter().find(|t| t.text == head.text) {
            if old.weight > 45 || h.weight < old.weight.saturating_add(26) || old.supported {
                return;
            }
        } else if readings.contains(&head.text.as_str())
            || self.trie.known_word(&head.text)
            || prior > -11.25
        {
            return;
        }
        if prior <= -10.5 && self.text_prior(&h.text) >= prior - 6.0 {
            row[..=i].rotate_right(1);
            *spelling = Some(Spelling {
                text: h.text.clone(),
                starts: h.starts,
            });
        }
    }

    // A swap or missing key may have one convincing corrected reading
    // but several common spellings in Hanzi. Keep a second word for the
    // same repaired reading ahead of more speculative mixed assemblies.
    fn keep_repair_reading(&self, input: &str, row: &mut [Choice]) {
        let n = input.len();
        let lead = &row[0];
        if lead.consumed != n
            || !lead.hint.is_empty()
            || !matches!(lead.text.len(), 6 | 9)
            || self.trie.aligns(&lead.text, input, false)
            || !self.trie.aligns(&lead.text, input, true)
            || !self.trie.known_word(&lead.text)
        {
            return;
        }
        let Some(node) = self.trie.selected_node(&lead.text) else {
            return;
        };
        let Some(index) = (1..row.len().min(18))
            .find(|&k| {
                let c = &row[k];
                c.consumed == n
                    && c.hint.is_empty()
                    && c.text.len() == lead.text.len()
                    && self.trie.selected_node(&c.text) == Some(node)
                    && self.trie.known_word(&c.text)
            })
            .filter(|&k| k >= 9)
        else {
            return;
        };
        if let Some(slot) = (4..9).rev().find(|&k| {
            let c = &row[k];
            c.consumed == n
                && c.hint.is_empty()
                && c.text.len() > lead.text.len()
                && !self.trie.known_word(&c.text)
        }) {
            row[slot..=index].rotate_right(1);
        }
    }

    // Protect existing cuts and all literal readings. A single
    // unsupported assembly may yield on page two. Keep displaced
    // guesses available at the end without shifting other positions.
    fn offer_field_initials(
        &self,
        row: &mut Vec<Choice>,
        fields: &super::dialogue::Dialogue,
        input: &str,
        nine: bool,
        exact: &[super::exact::Hit],
    ) {
        if row.is_empty() {
            return;
        }
        let n = input.len();
        let mut slot = 9;
        let terms = std::cell::OnceCell::new();
        for (_, word) in fields.field_initials(&self.trie, input, nine) {
            let old = row.iter().position(|c| c.text == word);
            if old
                .is_some_and(|i| i < 4 * RANKED || row[i].consumed != n || !row[i].hint.is_empty())
            {
                continue;
            }
            let at = (slot..row.len().min(4 * RANKED))
                .find(|&i| {
                    let c = &row[i];
                    let same = c.text.len() == n * 3;
                    c.consumed == n
                        && c.hint.is_empty()
                        && (6..=3 * n).contains(&c.text.len())
                        && (!same || i >= 27)
                        && !c
                            .text
                            .ends_with(['吧', '吗', '呢', '呀', '啊', '哦', '啦', '么', '嘛', '了'])
                        && !self.trie.known_word(&c.text)
                        && !exact.iter().any(|h| h.text == c.text)
                        && !fields.contains(&c.text)
                        && !self.dialogue.as_ref().is_some_and(|f| f.contains(&c.text))
                        && (!nine || self.nine.unattested(&c.text))
                        && (c.text.len() <= 9
                            || !self.trie.frequent_word(&c.text, f32::NEG_INFINITY))
                        && (!same
                            || !self.exact.as_ref().is_some_and(|d| {
                                nine && d.indexed_opening(input, &c.text)
                                    || terms
                                        .get_or_init(|| d.initials(input, nine, 1))
                                        .iter()
                                        .any(|h| h.text == c.text)
                            }))
                })
                .unwrap_or(row.len());
            if at >= 4 * RANKED {
                break;
            }
            if let Some(i) = old {
                row.swap(at, i);
            } else {
                row.push(Choice::new(word, n));
                let last = row.len() - 1;
                row.swap(at, last);
            }
            slot = 18.max(at + 1);
        }
    }

    // Reuse confirmed, uncommitted initials to complete an overlapping
    // term. A replacement must consume exactly the remaining syllables.
    pub(super) fn offer_picked_terms(
        &self,
        row: &mut Vec<Choice>,
        left: &str,
        prefix: &str,
        input: &str,
        nine: bool,
    ) {
        let mut hits = Vec::new();
        let start = if nine { 1 } else { input.len() };
        for (k, (pos, _)) in left
            .char_indices()
            .rev()
            .take(prefix.len().min(3))
            .enumerate()
        {
            let head = &left[pos..];
            let selected = &prefix[prefix.len() - k - 1..];
            if let Some(fields) = self.fields.as_ref() {
                fields.picked_terms(&self.trie, head, selected, input, nine, &mut hits);
            }
            let Some(words) = self.exact.as_ref() else {
                continue;
            };
            for n in start..=input.len().min(3 - k) {
                let keys = format!("{}{}", selected, &input[..n]);
                for h in words.picked_terms(head, &keys, nine) {
                    if !crate::review::safe_han(&h.text, 4) {
                        continue;
                    }
                    hits.push((
                        h.term_score() as usize + 32 * k,
                        h.text[head.len()..].to_owned(),
                    ));
                }
            }
        }
        hits.sort_by_key(|(score, _)| std::cmp::Reverse(*score));
        let mut slot = 9;
        for (_, text) in hits.into_iter().take(12) {
            let end = text.chars().count();
            // A leading term of an already reachable whole candidate
            // should not make the user type its ending a second time.
            if end > 1
                && end < input.len()
                && row.iter().take(RANKED).any(|c| {
                    c.consumed == input.len()
                        && c.hint.is_empty()
                        && c.text.starts_with(&text)
                        && c.text.chars().count() == input.len()
                })
            {
                continue;
            }
            let old = row.iter().position(|c| c.text == text);
            if old.is_some_and(|i| i <= slot || row[i].consumed != end || !row[i].hint.is_empty()) {
                continue;
            }
            if let Some(i) = old.filter(|&i| i < 4 * RANKED) {
                row[slot..=i].rotate_right(1);
            } else if row.len() < 4 * RANKED {
                row.insert(slot.min(row.len()), Choice::new(&text, end));
            } else {
                // Defer a multi-key guess if that still leaves its opening selectable.
                let Some(pos) = (slot..4 * RANKED).find(|&i| {
                    let c = &row[i];
                    c.hint.is_empty()
                        && (c.consumed > c.text.chars().count()
                            || i >= 27 && c.covered_pair(&row[..2 * RANKED]))
                }) else {
                    continue;
                };
                if let Some(i) = old {
                    row.swap(i, pos);
                } else {
                    let before = std::mem::replace(&mut row[pos], Choice::new(&text, end));
                    row.push(before);
                }
                row[slot..=pos].rotate_right(1);
            }
            slot += 1;
        }
    }

    fn offer_digit_terms(&self, choices: &mut Vec<Choice>, input: &str, continuing: bool) {
        let Some(table) = self.exact.as_ref() else {
            return;
        };
        if choices.len() < 18 {
            return;
        }
        let n = input.len();
        let start = if n <= 4 && !continuing {
            if n == 2 {
                54
            } else {
                18
            }
        } else {
            36
        };
        let mut slot = start;
        let mut displaced = Vec::new();
        for len in (2..=4.min(n)).rev() {
            let limit = if len == n {
                if n == 4 {
                    12
                } else {
                    36
                }
            } else if len == 4 {
                5
            } else {
                10
            };
            for text in table.digit_openings(&input[..len]).take(limit) {
                let old = choices.iter().position(|c| c.text == text);
                if old.is_some_and(|at| at <= slot || choices[at].consumed != len) {
                    continue;
                }
                let Some(at) = (slot..choices.len().min(RANKED * 5)).find(|&i| {
                    let c = &choices[i];
                    c.hint.is_empty() && c.consumed > c.text.chars().count()
                }) else {
                    break;
                };
                if let Some(pos) = old {
                    if at >= pos {
                        continue;
                    }
                    choices.swap(at, pos);
                } else {
                    displaced.push(std::mem::replace(
                        &mut choices[at],
                        Choice {
                            text,
                            consumed: len,
                            hint: String::new(),
                        },
                    ));
                }
                slot = at + 1;
            }
            if slot >= RANKED * 5 {
                break;
            }
        }
        let end = (RANKED * 5).min(choices.len());
        if n >= 5 && slot == start && end > RANKED {
            self.backup_openings(choices, input, continuing, table, &mut displaced);
        }
        choices.splice(end..end, displaced);
    }

    // A long string of initials can fill every slot with aligned words
    // and singles. Keep a way to choose a noun whose first character is
    // buried, e.g. 聚乙烯 at the start of 聚乙烯保鲜膜.
    fn backup_openings(
        &self,
        row: &mut [Choice],
        input: &str,
        continuing: bool,
        table: &super::exact::ExactWords,
        displaced: &mut Vec<Choice>,
    ) {
        let end = row.len().min(4 * RANKED);
        let mut slots = 27..end;
        // A three-character word that also begins a longer indexed term
        // has independent support. Check the reading for both cuts.
        let nested = table
            .digit_openings(&input[..4])
            .take(5)
            .filter_map(|mut word| {
                word.pop()?;
                table
                    .indexed_opening(&input[..3], &word)
                    .then_some((word, true))
            });
        let terms = table
            .short_terms(&input[..4])
            .chain(table.short_terms(&input[..3]));
        let mut first = None;
        for (text, backed) in nested.chain(terms.map(|w| (w, false))) {
            let initial = text.chars().next();
            if first == initial || row.iter().take(72).any(|c| text.starts_with(&c.text)) {
                continue;
            }
            let consumed = text.chars().count();
            let old = row.iter().position(|c| c.text == text);
            if old
                .is_some_and(|i| i < end || row[i].consumed != consumed || !row[i].hint.is_empty())
            {
                continue;
            }
            // Only defer a low-frequency pair with a verified pronunciation
            // and its own selectable first character. Keep topic terms when
            // no other evidence points to a different cut.
            let Some(slot) = slots.find(|&i| {
                let c = &row[i];
                c.consumed == 2
                    && c.hint.is_empty()
                    && c.covered_pair(&row[..end])
                    && (continuing || backed || !table.specialist(&c.text))
                    && self.trie.selected_node(&c.text).is_some_and(|node| {
                        self.trie
                            .words(node)
                            .any(|(word, prior)| word == c.text && prior < COMMON_WORD)
                    })
            }) else {
                break;
            };
            if let Some(i) = old {
                row.swap(slot, i);
            } else {
                let item = Choice {
                    text,
                    consumed,
                    hint: String::new(),
                };
                displaced.push(std::mem::replace(&mut row[slot], item));
            }
            if first.is_some() {
                break;
            }
            first = initial;
        }
    }

    // Reserve at most one position on the first page for an attested
    // reading of the first few syllables. Never consume an initial or
    // move a same-text candidate with a different cut.
    fn offer_spelled_prefix(
        &self,
        choices: &mut Vec<Choice>,
        input: &str,
        nine: bool,
        path: &Spelling,
    ) {
        let Some(table) = &self.exact else { return };
        let mut cuts = path.starts;
        if input.len() < 7 || cuts.count_ones() < 3 {
            return;
        }
        cuts &= cuts - 1;
        let mut best = None;
        for _ in 2..=4 {
            cuts &= cuts - 1;
            if cuts == 0 {
                break;
            }
            let end = cuts.trailing_zeros() as usize;
            if end < 4 || end + 2 > input.len() {
                continue;
            }
            let starts = path.starts & ((1 << end) - 1);
            let hits = table.lookup(&input[..end], nine);
            // An uncommon noun may only exist in the full dictionary.
            // Do not make the user find its characters one at a time in
            // unrelated homophones. Keep the first two pages intact.
            if nine && end >= 5 && starts.count_ones() == 2 && choices.len() >= 18 {
                let mut slot = 18;
                for hit in hits
                    .iter()
                    .filter(|h| {
                        h.starts == starts && !h.known && (h.nominal || h.topic) && h.weight >= 16
                    })
                    .take(3)
                {
                    if Self::literal_prefix(choices, &hit.text, end, slot) {
                        slot += 1;
                    }
                }
            }
            let mut aligned = hits.iter().filter(|h| h.starts == starts);
            let Some(hit) = aligned.next() else { continue };
            // A correct beginning of a sentence is only useful as a cut
            // when it can be selected independently of the remaining text.
            if hit.weight < 24
                || !(hit.known || hit.supported)
                || choices.iter().take(11).any(|c| c.text == hit.text)
            {
                continue;
            }
            let margin = aligned
                .next()
                .map_or(hit.weight, |h| hit.weight.saturating_sub(h.weight));
            let score = hit.prefix_score(margin, &path.text);
            if best.as_ref().is_none_or(|(value, _, _, _)| score > *value) {
                best = Some((
                    score,
                    hit.text.clone(),
                    end,
                    hit.supported && margin >= if nine { 8 } else { 4 },
                ));
            }
        }
        let Some((_, word, end, strong)) = best else {
            return;
        };
        let slot = if strong
            && (nine
                || !choices
                    .iter()
                    .take(9)
                    .any(|c| c.consumed == end && path.text.starts_with(&c.text)))
            && choices.get(8).is_some_and(|c| {
                c.consumed == input.len()
                    && c.hint.is_empty()
                    && (nine
                        || self.trie.aligns(&c.text, input, false)
                            && !self.trie.has_compound(&c.text))
            }) {
            8
        } else {
            10
        };
        Self::literal_prefix(choices, &word, end, slot);
    }

    fn literal_prefix(choices: &mut Vec<Choice>, word: &str, end: usize, slot: usize) -> bool {
        if let Some(i) = choices.iter().position(|c| c.text == word) {
            if i <= slot || choices[i].consumed != end {
                return false;
            }
            choices[slot..=i].rotate_right(1);
        } else {
            choices.insert(slot.min(choices.len()), Choice::new(word, end));
        }
        true
    }

    // Before promoting a term, look for independent evidence that the
    // existing reading is a reply. A particle can attach to a known word.
    // On short codes require agreement between the two strongest paths.
    fn short_utterance(&self, row: &[Choice], rival: &str, context: &str, cost: f32) -> bool {
        let text = &row[0].text;
        if !context.is_empty() {
            let Some((end, _)) = text.char_indices().nth_back(1) else {
                return false;
            };
            let start = context.char_indices().nth_back(31).map_or(0, |(p, _)| p);
            return !rival.ends_with(&text[end..]) && context[start..].contains(&text[end..]);
        }
        if row[0].consumed > 4 {
            return cost <= 4.
                && text
                    .strip_suffix(['吧', '吗', '呢', '呀', '啊', '哦', '啦', '嘛'])
                    .is_some_and(|stem| self.trie.known_word(stem));
        }
        let Some(other) = row.get(1).filter(|c| c.consumed == 4 && c.hint.is_empty()) else {
            return false;
        };
        let mut left = text.chars();
        let mut right = other.text.chars();
        let Some(first) = left.next() else {
            return false;
        };
        if right.next() != Some(first) {
            return false;
        }
        let (Some(a), Some(b), Some(modifier)) = (left.next(), right.next(), left.next()) else {
            return false;
        };
        if a != b {
            let numerals = "一二两三四五六七八九十几";
            return numerals.contains(a)
                && numerals.contains(b)
                && !numerals.contains(first)
                && "天年次个件本份杯周点块种张只".contains(modifier)
                && right.next() == Some(modifier)
                && left.as_str() == right.as_str();
        }
        "还很太挺".contains(modifier)
            && right.next() != Some(modifier)
            && !text.ends_with(['是', '了', '的', '没', '在', '有'])
            && text.get(..6).is_some_and(|s| self.trie.known_word(s))
            && text
                .get(6..)
                .is_some_and(|s| self.dialogue.as_ref().is_some_and(|d| d.contains(s)))
    }

    // A term spelled by one initial per character need not be a
    // high-probability conversational sentence. Keep the two readings
    // separate and do not let the term index override a full spelling.
    fn offer_initial_terms(
        &self,
        choices: &mut Vec<Choice>,
        input: &str,
        nine: bool,
        classic: bool,
        context: &str,
        spelling: &mut Option<Spelling>,
    ) -> Option<(String, String)> {
        let words = self.exact.as_ref()?;
        let n = input.len();
        let mut mixed = !nine && input.contains(['a', 'e', 'i', 'o', 'u', 'v']);
        let mut varied = false;
        let mut repair = false;
        let mut hits = if mixed {
            // A two-character correction need not rule out a mixed term.
            // Still protect complete readings and a single missing final.
            let omissions = self.trie.min_omissions(input, false);
            if omissions == Some(0) {
                return None;
            }
            repair = choices
                .iter()
                .take(9)
                .any(|c| c.consumed == n && c.text.len() == 6 && self.trie.known_word(&c.text));
            if repair && omissions.is_none_or(|v| v < 2) {
                return None;
            }
            let last = input.rfind(['a', 'e', 'i', 'o', 'u', 'v'])?;
            let cut = ((last + 1).max(2)..=n.min(6))
                .rev()
                .find(|&cut| self.is_syllable(&input[..cut]));
            if let Some(first) = cut.filter(|&at| n - at >= 2) {
                if matches!(&input[first..], "zh" | "ch" | "sh") {
                    return None;
                }
                // The final n or g of the longest syllable might
                // itself be the initial of the following word.
                let mut found = words.initials(input, false, first);
                if found.is_empty()
                    && first >= 3
                    && matches!(input.as_bytes()[first - 1], b'n' | b'g')
                    && self.is_syllable(&input[..first - 1])
                {
                    found = words.initials(input, false, first - 1);
                }
                found
            } else {
                varied = true;
                words.mixed(input, &self.trie.syllables)
            }
        } else if nine && n <= 4 {
            words.field_initials(input)
        } else {
            words.initials(input, nine, 1)
        };
        let mut vowels = if mixed {
            words.vowel_initials(input)
        } else {
            Vec::new()
        };
        let vowel_only = hits.is_empty() && !vowels.is_empty();
        if vowel_only {
            hits = std::mem::take(&mut vowels);
            varied = false;
            mixed = false;
        }
        let short_digits = nine && n <= 4;
        let field = !mixed && words.contextualize(&mut hits, context, true, short_digits);
        // A strong tie can supply alternatives, but never a new lead.
        if short_digits && !field && hits.first()?.context_fit < 84 {
            return None;
        }
        let best = hits.first()?;
        // A grammatical fragment alone is too weak to justify moving
        // a two-character word when the original reading is ambiguous.
        if repair && !best.topic && best.text.ends_with(['个', '话', '的', '了', '是']) {
            return None;
        }
        let on_page = choices
            .iter()
            .take(9)
            .any(|c| c.consumed == n && c.text == best.text);
        let technical = !nine && !mixed && n >= 4 && best.references != 0 && best.traffic < 2;
        let short = !nine && !mixed && n <= 4;
        let conversational = short
            && choices.first().is_some_and(|c| {
                c.text
                    .starts_with(['我', '你', '他', '她', '它', '咱', '谁', '您', '嗯'])
                    || c.text
                        .ends_with(['吧', '啊', '呢', '吗', '呀', '哦', '嘛', '啦', '么', '了'])
            });
        // Competing readings share an input. Use a larger required margin
        // for short, ambiguous codes than for a well-attested longer term.
        let margin = hits.get(1).map_or(u8::MAX, |other| {
            best.initial_score().saturating_sub(other.initial_score())
        });
        // Remember the spelling already confirmed by the field model.
        // Borrow its label from the immutable dictionary, so reordering the
        // page needs neither a cloned choice nor a second model query.
        let covered = if short && !classic {
            self.fields.as_ref().and_then(|fields| {
                choices
                    .iter()
                    .take(5)
                    .filter(|c| c.consumed == n && c.hint.is_empty() && c.text.len() == 3 * n)
                    .find_map(|c| fields.domain_term(&c.text))
            })
        } else {
            None
        };
        let mut preferred = None;
        let mut opening_cost = None;
        let mut keep_reading = false;
        let lead = !classic
            && !repair
            && choices.first().is_some_and(|c| {
                if !c.hint.is_empty() || c.text == best.text || c.text.is_empty() {
                    return false;
                }
                let cost = if c.consumed < n {
                    f32::INFINITY
                } else {
                    -self.model.score(History::default(), &c.text).1 / c.text.chars().count() as f32
                };
                if !nine
                    && !field
                    && n >= 4
                    && c.consumed == n
                    && cost <= 4.8
                    && c.text.chars().count() == n
                    && self.short_utterance(choices, &best.text, context, cost)
                {
                    keep_reading = true;
                    return false;
                }
                if vowel_only
                    && (n == 3
                        || c.text
                            .chars()
                            .zip(best.text.chars())
                            .take_while(|(a, b)| a == b)
                            .count()
                            >= 2
                        || n == 4
                            && c.text.chars().count() == n
                            && (c.text.chars().next_back() == best.text.chars().next_back()
                                || cost <= 3.4))
                {
                    return false;
                }
                if nine && field && c.consumed == n && c.text.len() == 3 * n {
                    if short_digits
                        && c.text.get(..6).is_some_and(|stem| {
                            context
                                .char_indices()
                                .rev()
                                .nth(31)
                                .map_or(context, |(i, _)| &context[i..])
                                .contains(stem)
                        })
                    {
                        return false;
                    }
                    if short_digits
                        && !colloquial(&c.text)
                        && !(best.supported && best.references >= 2 && best.familiar < 2)
                    {
                        return false;
                    }
                    if hits.iter().any(|h| {
                        h.text == c.text && (h.references >= 2 || h.known && h.supported && h.topic)
                    }) {
                        return false;
                    }
                }
                if field && cost > (if n == 3 { 4.4 } else { 3.8 }) {
                    return !hits
                        .iter()
                        .any(|h| h.text == c.text && h.weight >= 48 && h.familiar > 0);
                }
                if self.trie.known_word(&c.text) || known_homophone(&c.text) {
                    return false;
                }
                if nine {
                    if n >= 6 && best.topic && best.weight >= 22 && margin >= 14 && cost > 5.5 {
                        return true;
                    }
                    if n >= 5
                        && context.is_empty()
                        && c.consumed == n
                        && cost >= 3.4
                        && (best.references > 0 || best.supported && best.nominal)
                        && margin
                            >= (if c.text.len() < 3 * n || n >= 7 {
                                12
                            } else {
                                24
                            })
                        && best.initial_score() >= 52
                        && (!colloquial(&c.text) || margin >= 48)
                        && self.nine.unattested(&c.text)
                        && !self.dialogue.as_ref().is_some_and(|d| d.curated(&c.text))
                        && !hits.iter().any(|h| h.text == c.text)
                    {
                        preferred = Some((c.text.clone(), best.text.clone()));
                    }
                    return false;
                }
                if mixed {
                    // Do not let a weakly supported domain homophone
                    // override two established words on the same keys.
                    if varied
                        && c.consumed == n
                        && best.references < 2
                        && !best.known
                        && best.familiar < 2
                        && (best.initial_score() < 30
                            || (12..=24).contains(&c.text.len())
                                && (6..=c.text.len() - 6).step_by(3).any(|p| {
                                    c.text.is_char_boundary(p)
                                        && self.trie.known_word(&c.text[..p])
                                        && self.trie.known_word(&c.text[p..])
                                }))
                    {
                        return false;
                    }
                    // Carry this score to the page comparison. Reordering
                    // here would change which other alternatives survive.
                    if !varied && context.is_empty() && c.consumed == n {
                        opening_cost = Some(cost);
                    }
                    if margin >= 6 && cost > (if on_page { 3.8 } else { 4.65 }) {
                        return true;
                    }
                    // Several readings can match a whole first syllable
                    // followed by initials. Ease the margin only for an
                    // attested term competing with a weak assembly.
                    if best.text.len() < 9
                        || best.text.len() == 9 && (!best.topic || best.references < 2)
                        || best.initial_score() < 28
                        || colloquial(&c.text)
                        || c.text.ends_with(['个', '话', '的', '了', '是'])
                        || c.text.get(..6) == best.text.get(..6) && c.text.len() >= 6
                        || varied
                            && best.references < 2
                            && best.familiar < 1
                            && best.initial_score() < 42
                        || !(best.supported
                            || best.known
                            || best.topic
                            || best.references > 0
                            || best.weight >= 24)
                        || hits.iter().any(|h| h.text == c.text)
                    {
                        return false;
                    }
                    return if best.topic || best.references > 0 {
                        margin >= 3 && cost > 3.35
                    } else {
                        margin >= 6 && cost > 3.8
                    };
                }
                if n == 3 {
                    return best.references >= 2
                        && best.familiar >= 2
                        && best.known
                        && margin >= 12
                        && cost > 4.2;
                }
                if n >= 5 {
                    if best.traffic == 0 || technical {
                        return margin >= 4 && cost > 3.1;
                    }
                    let established = best.known
                        || best.supported
                        || best.nominal && (n >= 6 || best.weight >= 24);
                    return margin
                        >= (if best.supported && (best.nominal || best.topic) {
                            6
                        } else {
                            10
                        })
                        && cost > (if established { 3.35 } else { 4. });
                }
                let spoken = best.familiar > 0;
                let common = conversational
                    || c.text
                        .starts_with(['这', '那', '哪', '想', '要', '就', '不', '没', '真', '有']);
                let attested = best.known
                    || best.supported
                    || best.topic
                    || best.references > 0
                    || best.weight >= 25
                    || best.familiar >= 2;
                if !spoken && !on_page && best.references < 2 && (common || best.traffic != 0) {
                    if cost <= (if common { 4.8 } else { 4. }) {
                        return false;
                    }
                } else if attested
                    && !common
                    && (spoken || best.traffic < 2)
                    && margin >= (if spoken { 4 } else { 6 })
                    && cost > (if best.traffic == 0 { 3.6 } else { 4. })
                {
                    return true;
                }
                if !(technical
                    || best.topic && best.weight >= 13
                    || best.weight >= 30 && (best.supported || best.nominal))
                {
                    return false;
                }
                let floor = if conversational && !on_page {
                    4.8
                } else if technical {
                    3.5
                } else if on_page {
                    3.75
                } else if best.supported && (best.known || best.topic) {
                    3.95
                } else {
                    4.8
                };
                let required = if technical {
                    4
                } else if best.supported && (best.topic || best.nominal) {
                    if on_page {
                        6
                    } else {
                        8
                    }
                } else {
                    10
                };
                margin >= required && cost > floor
            });
        let mut added = 0;
        let mut place = if nine {
            if field {
                3
            } else if short_digits {
                4
            } else if n >= 6 && best.topic {
                5
            } else {
                7
            }
        } else if n == 3 {
            4
        } else {
            3
        };
        // Keep the mixed input's lead and its margin. Only then let one
        // fully aligned reading compete for a secondary slot.
        let vowel_alt = n >= 5
            && vowels
                .first()
                .is_some_and(|h| h.topic || h.supported || h.references > 0);
        if vowel_alt {
            hits.insert(1, vowels.swap_remove(0));
        }
        // Keep an independently attested term visible on an ambiguous
        // short code, without changing the conversational first choice.
        if short && hits.len() > 2 {
            let top = (0..hits.len())
                .max_by_key(|&i| (hits[i].term_score(), std::cmp::Reverse(i)))
                .unwrap();
            if top > 1 && hits[top].references > 0 {
                hits[1..=top].rotate_right(1);
            }
            let common = (0..hits.len())
                .max_by_key(|&i| (hits[i].base_score(), std::cmp::Reverse(i)))
                .unwrap();
            if common > 1 && hits[common].supported {
                hits[1..=common].rotate_right(1);
            }
        }
        for (i, hit) in hits.iter().enumerate() {
            // Space out contextual readings on the first two pages.
            if short_digits && added >= 6 {
                break;
            }
            let mut slot = if i == 0 && lead {
                0
            } else if i == 0 && keep_reading {
                1
            } else {
                place
            };
            if vowel_alt && i == 1 {
                slot = slot.min(6);
            }
            // Offer one alternative in the last third of the page only
            // when it does not displace another exact or two-word path.
            let second = mixed
                && i == 1
                && added < 2
                && (hit.text.len() >= 12 || !varied && hit.text.len() == 9)
                && hit.text.len() < 3 * n
                && (hit.references > 0
                    || hit.supported
                    || hit.topic
                    || hit.known
                    || hit.weight >= 22)
                && slot >= 9
                && hit.initial_score().saturating_add(36) >= hits[0].initial_score()
                && !choices.iter().take(9).any(|c| c.text == hit.text);
            if second {
                slot = 6;
            }
            // Prefer a redundant cut over removing a full-length
            // alternative. Keep at least one word and one single-character cut.
            let mut move_from = None;
            if slot < 9 && choices.len() >= 9 && !choices[..9].iter().any(|c| c.text == hit.text) {
                let mut worst = u8::MAX;
                move_from = (slot.max(if short || short_digits { 4 } else { 5 })..9)
                    .rev()
                    .filter(|&i| {
                        let c = &choices[i];
                        // Respect a domain reading already on this page
                        // unless a more familiar word is competing for it.
                        if !nine
                            && !mixed
                            && hit.familiar < 2
                            && c.consumed == n
                            && c.text.len() == 3 * n
                            && self
                                .fields
                                .as_ref()
                                .and_then(|f| f.domain_term(&c.text))
                                .is_some()
                        {
                            return false;
                        }
                        if (second || repair)
                            && c.consumed == n
                            && (repair && c.text.len() == 6 && self.trie.known_word(&c.text)
                                || self.fields.as_ref().is_some_and(|f| f.contains(&c.text)))
                        {
                            return false;
                        }
                        if (second || repair)
                            && (varied && c.text.len() == hit.text.len() && c.consumed == n
                                || hits.iter().any(|h| h.text == c.text)
                                || c.text.len() == 12
                                    && c.text.is_char_boundary(6)
                                    && self.trie.known_word(&c.text[..6])
                                    && self.trie.known_word(&c.text[6..]))
                        {
                            return false;
                        }
                        c.hint.is_empty()
                            && !(short_digits
                                && c.consumed == n
                                && c.text.len() != 3 * n
                                && self.trie.known_word(&c.text))
                            && (c.consumed == n
                                || choices[..i].iter().any(|other| {
                                    other.consumed < n
                                        && other.hint.is_empty()
                                        && (other.text.chars().count() == 1)
                                            == (c.text.chars().count() == 1)
                                }))
                    })
                    .min_by_key(|&i| {
                        let c = &choices[i];
                        let score = if varied
                            && c.consumed == n
                            && (self.trie.known_word(&c.text)
                                || hits.iter().any(|h| h.text == c.text))
                        {
                            7
                        } else if short_digits && c.consumed == n && c.text.len() == 3 * n {
                            if colloquial(&c.text) {
                                1
                            } else if self.trie.known_word(&c.text)
                                || hits.iter().take(3).any(|h| h.text == c.text)
                            {
                                6
                            } else {
                                4
                            }
                        } else if !short || c.consumed < n {
                            2 * (c.consumed == n) as u8 + (c.text.len() == hit.text.len()) as u8
                        } else if self.trie.known_word(&c.text)
                            || hits.iter().take(3).any(|h| h.text == c.text)
                        {
                            6
                        } else if c.text.len() >= 9
                            && choices[..i].iter().any(|a| {
                                a.consumed == n
                                    && a.text.len() >= 9
                                    && a.text.as_bytes()[..6] == c.text.as_bytes()[..6]
                            })
                        {
                            2
                        } else if self.model.score(History::default(), &c.text).1
                            < -5.2 * c.text.chars().count() as f32
                        {
                            3
                        } else {
                            4
                        };
                        worst = worst.min(score);
                        score
                    });
                let strong = hit.references != 0
                    || hit.supported && hit.familiar > 0
                    || n == 4 && !conversational && (hit.topic || hit.supported);
                if short
                    && slot > 0
                    && (worst >= 6
                        || worst >= 4
                            && (added > 0 && !strong
                                || n == 3 && !hit.topic && hit.familiar == 0 && !strong))
                {
                    move_from = None;
                }
                if short_digits
                    && worst >= 6
                    && added > 0
                    && !(worst == 6 && added == 1 && hit.context_fit >= 112 && hit.references > 0)
                    || varied && worst >= 7
                {
                    move_from = None;
                }
                if move_from.is_none() && (short_digits || slot > 0) {
                    slot = 9;
                }
            }
            let keep_cut = nine
                && slot < 18
                && choices.get(17).is_some_and(|c| c.consumed == 1)
                && !choices.iter().take(18).any(|c| c.text == hit.text);
            let before = choices.len();
            if promote(choices, &hit.text, n, slot) {
                if short_digits {
                    added += 1;
                    // Preserve the later single-character and word cuts.
                    // Defer a weak assembly per new term, keeping it selectable.
                    if choices.len() > before && before >= 36 {
                        if let Some(i) = (19..=36).rev().find(|&i| {
                            let c = &choices[i];
                            c.consumed == n
                                && c.hint.is_empty()
                                && (6..3 * n).contains(&c.text.len())
                                && !self.trie.known_word(&c.text)
                                && self.trie.leading_reading(&c.text, input).is_none()
                        }) {
                            choices[i..].rotate_left(1);
                        }
                    }
                }
                if let Some(i) = move_from.filter(|_| choices.len() > 9) {
                    choices[i + 1..10].rotate_left(1);
                }
                // Preserve access to a one-key cut on page two when
                // inserting a new interpretation of the whole code.
                if keep_cut && choices.len() > 18 && choices[18].consumed == 1 {
                    if let Some(i) = (9..18).rev().find(|&i| {
                        let c = &choices[i];
                        c.consumed == n
                            && c.hint.is_empty()
                            && (6..3 * n).contains(&c.text.len())
                            && !self.trie.known_word(&c.text)
                            && self.trie.leading_reading(&c.text, input).is_none()
                    }) {
                        choices[i..19].rotate_left(1);
                    }
                }
                if slot == 0 {
                    *spelling = Some(Spelling {
                        text: hit.text.clone(),
                        starts: hit.starts,
                    });
                } else {
                    place = slot
                        + if short && slot == 4 {
                            1
                        } else if !short_digits && (nine || slot >= 7) {
                            3
                        } else {
                            2
                        };
                }
                if second {
                    place = place.max(9);
                }
                if !nine && move_from.is_some() {
                    added += 1;
                    if short && added >= (if technical { 3 } else { 2 }) || mixed {
                        place = place.max(9);
                    }
                }
            }
        }
        if mixed && !lead && !keep_reading && context.is_empty() && !classic {
            self.prefer_mixed_reading(choices, input, &hits, margin, spelling, opening_cost);
        }
        // One more domain reading may share the page with a short
        // sentence. Without context it must have independent support.
        // Preserve the first five, literal cuts and earlier field words.
        if short && choices.len() > 9 && (!context.is_empty() || n >= 3 && !classic) {
            let aligned = |c: &Choice| {
                c.consumed == n
                    && c.hint.is_empty()
                    && c.text.len() == 3 * n
                    && c.text.chars().count() == n
            };
            let mut from = None;
            let mut score = 0;
            for h in &hits {
                let priority = if context.is_empty() {
                    h.term_score() as u16
                } else {
                    h.context_fit
                };
                if priority <= score
                    || context.is_empty() && (priority < 40 || h.references == 0 && !h.topic)
                {
                    continue;
                }
                if let Some(i) = (9..choices.len().min(18))
                    .find(|&i| aligned(&choices[i]) && h.text == choices[i].text)
                {
                    score = priority;
                    from = Some(i);
                }
            }
            if let Some(from) = from {
                if let Some(slot) = (5..9).rev().find(|&i| {
                    let c = &choices[i];
                    aligned(c)
                        && !self.trie.known_word(&c.text)
                        && !hits.iter().any(|h| h.text == c.text)
                        && (!context.is_empty()
                            || !colloquial(&c.text)
                                && !self.fields.as_ref().is_some_and(|d| d.contains(&c.text))
                                && !self.dialogue.as_ref().is_some_and(|d| d.contains(&c.text))
                                && self.model.score(History::default(), &c.text).1
                                    < -4.25 * n as f32)
                }) {
                    choices.swap(slot, from);
                }
            }
        }
        if let Some(word) = covered {
            self.restore_short_term(choices, n, word, &hits);
        }
        preferred
    }

    // Several new expansions can move an established domain term
    // past the first five. Exchange it only with an unconfirmed guess
    // on the same page. Keep the two leaders and all prefix cuts.
    fn restore_short_term(
        &self,
        row: &mut [Choice],
        n: usize,
        word: &str,
        hits: &[super::exact::Hit],
    ) {
        let Some(at) = (5..row.len().min(9))
            .find(|&i| row[i].text == word && row[i].consumed == n && row[i].hint.is_empty())
        else {
            return;
        };
        if let Some(slot) = (2..5).rev().find(|&i| {
            let c = &row[i];
            c.consumed == n
                && c.hint.is_empty()
                && c.text.len() == 3 * n
                && !c.text.starts_with(['就', '这', '那', '我', '你'])
                && !self.trie.known_word(&c.text)
                && !hits.iter().any(|h| h.text == c.text)
                && !self.fields.as_ref().is_some_and(|f| f.contains(&c.text))
                && !self.dialogue.as_ref().is_some_and(|d| d.contains(&c.text))
        }) {
            row.swap(slot, at);
        }
    }

    // Rank only verified readings already on page one. Keep the old
    // leader accessible, as well as the cuts and the original spelling.
    fn prefer_mixed_reading(
        &self,
        choices: &mut [Choice],
        input: &str,
        hits: &[super::exact::Hit],
        margin: u8,
        spelling: &mut Option<Spelling>,
        opening_cost: Option<f32>,
    ) {
        let best = &hits[0];
        let n = input.len();
        let size = best.starts.count_ones() as usize;
        // Consecutive starts (including the end sentinel) mark initials.
        let abbreviated = (((best.starts | (1 << n)) >> 1) & best.starts).count_ones();
        let score = best.initial_score();
        let Some(head) = choices.first() else {
            return;
        };
        if size < 3
            || size >= n
            || abbreviated < 2
            || !head.hint.is_empty()
            || head.text.is_empty()
            || hits.iter().any(|h| h.text == head.text)
            || head.text.len() == 3 * n
                && head.consumed == n
                && self
                    .dialogue
                    .as_ref()
                    .is_some_and(|d| d.contains(&head.text))
        {
            return;
        }
        let Some(i) = choices
            .iter()
            .take(9)
            .position(|c| c.text == best.text && c.consumed == n && c.hint.is_empty())
        else {
            return;
        };
        // A fully spelled first syllable can split into several
        // unrelated initials. Use the word's own reading as evidence.
        let spelled = opening_cost.is_some_and(|cost| {
            let split = head.text.len() == 3 * n && size >= 4 && best.weight >= 16;
            let backed = if size >= 4 {
                margin >= 4 && best.weight >= 16 && score >= 28
            } else {
                n >= 5 && margin >= 6 && score >= 72
            };
            cost > 3.25
                && (split || backed && cost > 3.5 && !colloquial(&head.text))
                && (head.text.len() != best.text.len() || head.text.get(..6) != best.text.get(..6))
                && !self
                    .dialogue
                    .as_ref()
                    .is_some_and(|d| d.curated(&head.text))
        });
        let established = score >= 24
            && margin >= (if size > 3 { 4 } else { 8 })
            && (best.topic
                || best.known
                || best.supported
                || best.references > 0
                || best.weight >= 24);
        if !spelled && !established {
            return;
        }
        if !spelled && self.trie.aligns(&head.text, input, true) {
            // The original path is itself a reading or a one-key repair.
            // Require a split syllable or independent dictionary evidence.
            let split = size >= 4 && head.text.len() > best.text.len();
            let technical = best.traffic <= 1
                && best.references > 0
                && best.nominal
                && score >= 55
                && margin >= 16
                || best.topic && score >= 58 && margin >= 10;
            if !(split || technical)
                || self.trie.known_word(&head.text)
                || head.text.get(..6) == best.text.get(..6)
                || head.text.len() == 12
                    && head.text.is_char_boundary(6)
                    && self.trie.known_word(&head.text[..6])
                    && self.trie.known_word(&head.text[6..])
            {
                return;
            }
        }
        choices[..=i].rotate_right(1);
        *spelling = Some(Spelling {
            text: best.text.clone(),
            starts: best.starts,
        });
    }

    // An input may allow a complete homophone, a repair and an unfinished
    // last syllable. Keep the latter two on the first page by moving a
    // weaker assembly to page two if a new dictionary word joins the row.
    fn offer_homophone(
        &self,
        choices: &mut Vec<Choice>,
        input: &str,
        nine: bool,
        word: &str,
        position: usize,
        hits: &[super::exact::Hit],
    ) -> bool {
        let n = input.len();
        let protected = |c: &Choice| {
            !c.hint.is_empty()
                || !nine && c.consumed == n && !self.trie.aligns(&c.text, input, false)
        };
        let mut swap = None;
        if position < 9
            && choices.get(8).is_some_and(protected)
            && !choices[..9].iter().any(|c| c.text == word)
        {
            swap = (position.max(3)..8).rev().find(|&i| {
                let c = &choices[i];
                if c.consumed < n {
                    return c.hint.is_empty()
                        && choices[..i].iter().any(|earlier| {
                            earlier.consumed == c.consumed
                                && earlier.hint.is_empty()
                                && (earlier.text.chars().count() == 1)
                                    == (c.text.chars().count() == 1)
                        });
                }
                !protected(c)
                    && !self.trie.has_compound(&c.text)
                    && !hits.iter().take(4).any(|h| h.text == c.text)
            });
        }
        // Only displace a late homophone for a real one-edit repair.
        // A predictive suffix or an alternate pronunciation is not a typo.
        if !nine
            && position > 0
            && position < 9
            && swap.is_none()
            && choices.get(8).is_some_and(|c| {
                c.hint.is_empty()
                    && c.text.len() >= 9
                    && protected(c)
                    && self.trie.aligns(&c.text, input, true)
            })
            && !choices[..9].iter().any(|c| c.text == word)
        {
            return promote(choices, word, n, 9);
        }
        if !promote(choices, word, n, position) {
            return false;
        }
        if let Some(i) = swap {
            choices[i + 1..10].rotate_left(1);
        }
        true
    }

    // Complete one term inside an otherwise intact sentence. Inspect the
    // verified path only, never other beam states or a partly typed word.
    fn embedded_term(
        &self,
        table: &super::exact::ExactWords,
        input: &str,
        nine: bool,
        path: &Spelling,
        beams: &[Vec<Path<'_>>],
    ) -> Option<super::exact::Compound> {
        let word = &path.text;
        let len = path.starts.count_ones() as usize;
        if !(4..=14).contains(&len)
            || !(8..=48).contains(&input.len())
            || input.contains('\'')
            || !input.is_ascii()
            || path.starts >> input.len() != 0
            || path.starts & 1 == 0
            || word.len() != 3 * len
            || !crate::review::safe_han(word, 14)
        {
            return None;
        }
        let hash = text_hash(0, word);
        let mut step = beams[input.len()]
            .iter()
            .find(|s| s.exact && s.starts == path.starts && s.hash == hash)?;
        if step.prev == 0 {
            return None;
        }
        let baseline = self.model.score(History::default(), word).1;
        if baseline >= -3.6 * len as f32 {
            return None;
        }
        let mut edges = [0; 15];
        let mut prefix = word.as_str();
        edges[len] = 1;
        while !step.word.is_empty() {
            prefix = prefix.strip_suffix(step.word)?;
            edges[prefix.len() / 3] = step.word.len() / 3;
            step = &beams[step.prev][step.rank];
        }
        if !prefix.is_empty() {
            return None;
        }
        // For a numeric spelling also verify the letters. Ambiguous
        // polyphones whose primary sound disagrees keep their old order.
        let mut letters = String::new();
        let mut offsets = [0usize; 15];
        let mut mask = path.starts;
        for (i, ch) in word.chars().enumerate() {
            offsets[i] = mask.trailing_zeros() as usize;
            mask &= mask - 1;
            if nine {
                let id = self.trie.sound(ch)? as usize;
                if offsets[i] != letters.len()
                    || !input[offsets[i]..].starts_with(&self.trie.digits[id])
                {
                    return None;
                }
                letters.push_str(&self.trie.syllables[id]);
            }
        }
        if nine && letters.len() != input.len() {
            return None;
        }
        offsets[len] = input.len();
        let code = if nine { &letters } else { input };
        let mut high = 0;
        let mut runner = 0;
        let mut best = String::new();
        let mut budget = 24;
        'spans: for width in 3..len.min(7) {
            for i in 0..=len - width {
                let j = i + width;
                if edges[i] == 0 || edges[j] == 0 || edges[i] >= width {
                    continue;
                }
                if budget == 0 {
                    break 'spans;
                }
                budget -= 1;
                let hits = table.lookup(&code[offsets[i]..offsets[j]], false);
                let before = &word[3 * i..3 * j];
                if hits.is_empty()
                    || self.trie.known_word(before)
                    || hits.iter().any(|h| h.text == before)
                {
                    continue;
                }
                let singles = edges[i..j].iter().filter(|&&k| k == 1).count().min(2);
                let longest = edges[i..j].iter().copied().max()?;
                let common = 20
                    + 12 * (width as i32 - 3)
                    + 4 * singles as i32
                    + 12 * (width - longest >= 2) as i32
                    + 5 * (i == 0 || j == len) as i32;
                let aligned = (path.starts & ((1u64 << offsets[j]) - 1)) >> offsets[i];
                for (z, h) in hits.iter().take(3).enumerate() {
                    if h.starts != aligned
                        || h.weight < 12 && !h.supported && h.references == 0
                        || width == 3
                            && h.text
                                .ends_with(['的', '了', '着', '过', '吧', '啊', '呢', '吗', '呀'])
                    {
                        continue;
                    }
                    let mut score = common
                        + i32::from(h.weight.min(80)) / 3
                        + 12 * h.supported as i32
                        + 8 * h.nominal as i32
                        + 14 * h.topic as i32
                        + 7 * i32::from(h.references)
                        - 10 * z as i32;
                    if score < 17 {
                        continue;
                    }
                    let joined = [&word[..3 * i], &h.text, &word[3 * j..]].concat();
                    if !crate::review::safe_han(&joined, len) {
                        continue;
                    }
                    let delta = self.model.score(History::default(), &joined).1 - baseline;
                    // Don't spend a slot changing just a final function
                    // word to a less likely homophone of the same reading.
                    if delta < 0.
                        && width == 3
                        && j == len
                        && h.text.starts_with(&before[..6])
                        && before
                            .ends_with(['是', '的', '了', '着', '过', '吧', '啊', '呢', '吗', '呀'])
                    {
                        continue;
                    }
                    score += (2. * delta.clamp(-15., 4.)) as i32;
                    if score > high {
                        if joined != best {
                            runner = high;
                        }
                        best = joined;
                        high = score;
                    } else if joined != best {
                        runner = runner.max(score);
                    }
                }
            }
        }
        (high >= 25).then_some(super::exact::Compound {
            technical: (62..94).contains(&high)
                && high - runner >= 12
                && table.technical_pair(word, &best, true),
            text: best,
            starts: path.starts,
            confirmed: high >= 94 && high - runner >= 18,
            topical: high >= 40,
            references: 0,
            score: high,
        })
    }

    fn whole_syllable(&self, input: &str, nine: bool) -> bool {
        (2..=6).contains(&input.len())
            && if nine {
                self.trie.digits.iter().any(|code| code == input)
            } else {
                self.is_syllable(input)
            }
    }

    // Reserve a small share of the shortlist for whole spellings. These
    // entries do not spawn paths for abbreviated or partially typed words.
    // T9 can produce several speculative noun pairs with exactly the
    // same two-character stem or ending. Keep a strong literal reading
    // available as well. Only exchange candidates, never create a path
    // or spend one of the user's prefix slots.
    fn share_digit_pair(
        &self,
        row: &mut [Choice],
        n: usize,
        at: usize,
        pair: &super::exact::Compound,
        beams: &[Vec<Path<'_>>],
    ) {
        if row.len() <= 9
            || row[at].text != pair.text
            || pair.score >= 128
            || pair.technical
            || pair.starts.count_ones() != 4
            || pair.text.len() != 12
        {
            return;
        }
        let score = |word: &str| self.model.score(History::default(), word).1;
        let join = score(&pair.text);
        if join > -26. || (!colloquial(&row[0].text) && score(&row[0].text) < -23.) {
            return;
        }
        let mut best = f32::NEG_INFINITY;
        let mut found = None;
        // Compare the last visible slot with the next few readings.
        // If the best one is already visible no exchange is necessary.
        for (i, c) in row.iter().enumerate().take(14).skip(8) {
            if c.consumed != n || !c.hint.is_empty() || c.text.len() != 12 {
                continue;
            }
            let chat = colloquial(&c.text);
            // Only a natural continuation of the same stem may displace
            // the first pair. Preserve combinations with domain support.
            if at == 4
                && (!chat || pair.confirmed || c.text.as_bytes()[..6] != pair.text.as_bytes()[..6])
                || !chat && (pair.confirmed || pair.references > 1 && join >= -32.)
            {
                continue;
            }
            let hash = text_hash(0, &c.text);
            if !beams[n].iter().any(|p| {
                p.hash == hash && p.exact && p.starts.count_ones() == 4 && p.text(beams) == c.text
            }) {
                continue;
            }
            let lm = score(&c.text);
            let value = lm + if chat { 2. } else { 0. };
            if lm >= (if chat { -21. } else { -20. }) && lm >= join + 8. && value > best {
                found = Some(i);
                best = value;
            }
        }
        if let Some(i) = found.filter(|&i| i >= 9) {
            row.swap(i, at);
        }
    }

    // A speculative join can lead only on a weak assembly. Preserve
    // established words, conversational replies and personal readings.
    fn prefer_compound(
        &self,
        path: &Spelling,
        c: &super::exact::Compound,
        context_empty: bool,
    ) -> bool {
        if !c.confirmed
            && (!c.technical
                || !context_empty
                || self.trie.known_word(&path.text)
                || self.fields.as_ref().is_some_and(|f| f.contains(&path.text))
                || self
                    .dialogue
                    .as_ref()
                    .is_some_and(|d| d.contains(&path.text)))
        {
            return false;
        }
        if self.trie.has_compound(&path.text) || known_homophone(&path.text) {
            return false;
        }
        // A pair with only marginal support must clear a higher
        // bar. Otherwise a plausible chat fragment can turn into
        // two unrelated nouns with matching readings.
        let cutoff = if c.technical {
            -5.8
        } else if c.score < 108 && c.starts == path.starts {
            -6.25
        } else if c.starts.count_ones() == 4
            && path.starts.count_ones() == 4
            && c.score + 8 * i32::from(c.references) < 152
        {
            // Two short nouns need independent evidence before
            // they can override a fluent four-character path.
            -6.0
        } else if c.score < 116 {
            -5.25
        } else {
            -4.9
        };
        let score = self.model.score(History::default(), &path.text).1;
        if score >= cutoff * path.starts.count_ones() as f32 {
            return false;
        }
        // A technical association can be strong for a rare modifier.
        // If changing just one character costs more than a typical
        // character on its own, keep the original expression first.
        !c.technical
            || c.starts != path.starts
            || self.model.score(History::default(), &c.text).1 >= score - 8.
            || path
                .text
                .chars()
                .zip(c.text.chars())
                .filter(|(a, b)| a != b)
                .nth(1)
                .is_some()
    }

    fn rank_exact(
        &self,
        choices: &mut Vec<Choice>,
        input: &str,
        t9: bool,
        context: Option<&str>,
        spelling: &mut Option<Spelling>,
        beams: &[Vec<Path<'_>>],
    ) -> Vec<super::exact::Hit> {
        let Some(table) = &self.exact else {
            return Vec::new();
        };
        let n = input.len();
        let mut hits = table.lookup(input, t9);
        let field = n >= 4
            && !input.contains('\'')
            && context.is_some_and(|s| table.contextualize(&mut hits, s, false, false));
        // A rare title reading must not suppress a well-formed pair
        // from two independently attested words with the same keys.
        let fallback = hits.len() == 1
            && hits[0].topic
            && !hits[0].known
            && hits[0].weight <= 8
            && hits[0].starts.count_ones() >= 4;
        if hits.is_empty() || fallback {
            if let Some(path) = spelling.as_ref().filter(|s| {
                context.is_some()
                    && choices
                        .first()
                        .is_some_and(|c| c.hint.is_empty() && c.consumed == n && c.text == s.text)
            }) {
                let mut pairs = table.compounds(input, t9, path.starts, &path.text);
                if pairs.is_empty() && hits.is_empty() && context == Some("") {
                    if let Some(term) = self.embedded_term(table, input, t9, path, beams) {
                        pairs.push(term);
                    }
                }
                let prefer = !fallback
                    && pairs
                        .first()
                        .is_some_and(|c| self.prefer_compound(path, c, context == Some("")));
                // Give preference to the first proposed combination. If
                // only one would be on page one, use a stricter test.
                let shared = match pairs.as_slice() {
                    [a, b, ..]
                        if t9
                            && context == Some("")
                            && !prefer
                            && !fallback
                            && choices.len() >= 9
                            && path.starts.count_ones() == 4
                            && path.text.len() == 12
                            && a.text.len() == 12
                            && b.text.len() == 12
                            && (a.text.as_bytes()[..6] == b.text.as_bytes()[..6]
                                || a.text.as_bytes()[6..] == b.text.as_bytes()[6..]) =>
                    {
                        Some(if b.topical { 7 } else { 4 })
                    }
                    _ => None,
                };
                let mut slot = 4;
                for (i, pair) in pairs.into_iter().enumerate() {
                    if fallback && (!pair.topical || pair.text == hits[0].text) {
                        continue;
                    }
                    let at = if i == 0 && prefer {
                        0
                    } else if pair.topical
                        && (slot >= 9
                            || t9
                            || context != Some("")
                            || !self.keep_chat_reading(choices, n, &pair))
                    {
                        slot
                    } else {
                        slot.max(9)
                    };
                    if self.offer_homophone(choices, input, t9, &pair.text, at, &[]) {
                        if Some(at) == shared && pair.topical {
                            self.share_digit_pair(choices, n, at, &pair, beams);
                        }
                        if at == 0 {
                            *spelling = Some(Spelling {
                                text: pair.text,
                                starts: pair.starts,
                            });
                        } else {
                            slot = at + 3;
                        }
                    }
                }
            }
        }
        let Some(best) = hits.first() else {
            return hits;
        };
        let length = best.starts.count_ones();
        let take_lead = context.is_some()
            && (n >= 5 || field)
            && !input.contains('\'')
            && choices.first().is_some_and(|head| {
                let size = head.text.chars().count() as u32;
                if head.consumed != n
                    || !head.hint.is_empty()
                    || size < 2
                    || size >= n as u32
                    || head.text == best.text
                    || !field && known_homophone(&head.text)
                {
                    return false;
                }
                if field {
                    return true;
                }
                let aligned = spelling.as_ref().is_some_and(|s| s.starts == best.starts);
                let score = self.model.score(History::default(), &head.text).1 / size as f32;
                let strong = best.known || best.supported;
                // Several similar dictionary readings can all be better
                // than the current assembly. Defer to an existing field
                // term or conversation entry when it backs the head.
                let specialist = context == Some("")
                    && length >= 4
                    && size >= 4
                    && score < -4.8
                    && best.weight >= 12
                    && !self.trie.has_compound(&head.text)
                    && table.specialist(&best.text)
                    && !self.fields.as_ref().is_some_and(|f| f.contains(&head.text))
                    && !self
                        .dialogue
                        .as_ref()
                        .is_some_and(|d| d.contains(&head.text));
                let corroborated = t9 && best.known && best.supported && best.weight >= 44;
                if let Some(rival) = hits.iter().find(|h| {
                    h.text == head.text && !(corroborated && h.topic && !h.known && h.weight <= 8)
                }) {
                    if specialist
                        && best.references > rival.references
                        && !rival.known
                        && !rival.supported
                        && rival.familiar == 0
                    {
                        return true;
                    }
                    // Prefer corroborated written usage to a chat fragment only
                    // with a clear margin. Nine keys mix more readings.
                    if !aligned
                        || !best.known
                        || !best.supported
                        || rival.supported
                        || best.weight < 44
                    {
                        return false;
                    }
                    let lead = best.weight.saturating_sub(hits[1].weight);
                    let gap = best.weight.saturating_sub(rival.weight);
                    return score < -4.8 && !t9 && gap >= 14
                        || lead >= (if t9 { 10 } else { 6 }) && (score < -4.8 || gap >= 16);
                }
                if specialist {
                    return true;
                }
                // All available regular choices are assembled fragments.
                // Compare whole-reading evidence even across boundaries,
                // without disturbing fluent conversations or a known word.
                if length >= 3
                    && n >= 7
                    && score < -4.2
                    && hits.get(1).is_none_or(|other| {
                        (strong || best.nominal) && best.weight >= other.weight.saturating_add(3)
                    })
                    && !self.trie.has_compound(&head.text)
                {
                    return true;
                }
                if hits
                    .get(1)
                    .is_some_and(|other| best.weight < other.weight.saturating_add(10))
                {
                    return false;
                }
                if length == 2 {
                    return aligned
                        && strong
                        && best.weight >= 30
                        && score < -5.8
                        && (!t9 || n >= 7);
                }
                // A known compound can realign a weak assembly. Without
                // corroboration keep the boundaries shown by the sentence.
                if t9
                    && length >= 3
                    && n >= 8
                    && hits.len() == 1
                    && (strong || best.nominal)
                    && !self.trie.has_compound(&head.text)
                    && (score < -4.2 || strong && length >= 4)
                {
                    return true;
                }
                (aligned || strong && n >= 8) && (score < -4.8 || strong && length >= 4)
            });
        let short = n <= 4 || t9 && n < 7;
        let single = context == Some("") && self.whole_syllable(input, t9);
        let mut slot = if short { 5 } else { 2 };
        for (i, hit) in hits.iter().take(6).enumerate() {
            let mut rank = if i == 0 && take_lead { 0 } else { slot };
            if single && rank > 0 {
                // These keys can be one syllable. Do not evict a
                // common single character for an alternate split.
                if rank < 9
                    && hit.weight >= 48
                    && choices.len() >= 9
                    && !choices[..9].iter().any(|c| c.text == hit.text)
                {
                    if let Some(at) = Choice::spare_completion(choices) {
                        // For a single typed syllable keep a common
                        // completion before a rare alternate split. A
                        // weight of 64 denotes about 255 observations.
                        let common = !t9
                            && hit.weight < 64
                            && self.trie.frequent_word(&choices[at].text, -10.3);
                        promote(choices, &hit.text, n, 9);
                        if !common {
                            choices[at..10].rotate_left(1);
                        }
                        slot = 9;
                        continue;
                    }
                }
                rank = rank.max(9);
                // A log prior of -14.3 is about 64 base dictionary
                // occurrences. Keep the second page for such characters.
                if hit.weight < 40
                    || choices.get(17).is_some_and(|c| {
                        c.text.len() == 3
                            && c.text
                                .chars()
                                .next()
                                .and_then(|ch| self.trie.dominant(ch))
                                .is_some_and(|(p, _)| p >= -14.3)
                    })
                {
                    rank = rank.max(18);
                }
            }
            if self.offer_homophone(choices, input, t9, &hit.text, rank, &hits) {
                // A second, rare exact reading (weight below 40, about
                // 31 occurrences) should not push a frequent one-key
                // repair beyond the first five. Keep both on page one.
                if rank == 4
                    && !t9
                    && (5..=12).contains(&n)
                    && context == Some("")
                    && hit.weight < 40
                    && hit.references < 2
                    && !hit.topic
                    && choices.get(5).is_some_and(|c| {
                        c.consumed == n
                            && c.hint.is_empty()
                            && matches!(c.text.len(), 6 | 9)
                            && self.trie.frequent_word(&c.text, -12.0)
                            && !self.trie.aligns(&c.text, input, false)
                            && self.trie.aligns(&c.text, input, true)
                    })
                {
                    choices.swap(4, 5);
                }
                if rank == 0 {
                    *spelling = Some(Spelling {
                        text: hit.text.clone(),
                        starts: hit.starts,
                    });
                } else {
                    slot = rank + if rank < 5 { 2 } else { 3 };
                }
            }
        }
        // The remaining matches must not trail thousands of alternate
        // first characters. Interleave them beyond the opening pages.
        for (i, hit) in hits.iter().skip(6).enumerate() {
            promote(choices, &hit.text, n, 36 + i * 3);
        }
        append_exact(choices, n, hits.iter().map(|hit| hit.text.as_str()));
        hits
    }

    // A short prefix may stop inside a complete syllable, e.g. the l in
    // liang. An uncommitted selection cannot continue from iang. Keep
    // explicit cuts, an actual spelling supplied by the beam and genuine
    // transpositions at the start of the next syllable.
    fn check_openings(&self, choices: &mut Vec<Choice>, input: &str, aligned: u64) {
        let mut allowed = [None; LIMIT];
        let mut readable = |c: &Choice| {
            let end = c.consumed;
            if !matches!(input.as_bytes().get(end), Some(b'i' | b'u' | b'v')) {
                return true;
            }
            *allowed[end].get_or_insert_with(|| {
                aligned >> end & 1 != 0
                    || input[..end].ends_with('\'')
                    || self.swapped_start(&input[end..])
            })
        };
        let viable = choices.iter().any(&mut readable);
        if viable {
            choices.retain(readable);
            // After picking 我 from woixan a dictionary repair offers 西安.
            // Also keep the repaired single syllable 先 in reach.
            if !input.starts_with(['i', 'u', 'v']) || !self.swapped_start(input) {
                return;
            }
        }
        if input.len() < 2 || input.contains('\'') {
            return;
        }
        // An accidental repeat or swap can leave no ordinary cut. Try
        // one syllable before suppressing the last unusable cut.
        if let Some((node, end)) = self.repairs.opening(&self.trie, input.as_bytes()) {
            if !viable {
                choices.clear();
            } else if end != input.len() {
                return;
            }
            for (word, _) in self.trie.readings(node, false).take(24) {
                add(choices, word, end);
            }
        } else if !viable {
            // Do not leave the user with a single key that has no
            // reading at all. Enter can still submit the raw text.
            choices.retain(|c| c.consumed + 1 < input.len());
        }
    }

    fn swapped_start(&self, tail: &str) -> bool {
        let n = tail.len();
        if n < 4 || tail.contains('\'') {
            return false;
        }
        let mut swapped = [0u8; LIMIT];
        swapped[..n].copy_from_slice(tail.as_bytes());
        swapped.swap(0, 1);
        let keys = &swapped[..n];
        self.repairs.contains(keys)
            || n >= 6
                && self
                    .trie
                    .min_omissions(std::str::from_utf8(keys).expect("ASCII keys"), false)
                    == Some(0)
    }

    // After selecting 箜 on its own, a following h can mean 篌 even
    // when the fresh sentence beam did not include that character.
    // Reuse the spelling traversal and only lift fully verified cuts
    // that are already selectable. Never inspect committed text here.
    fn offer_endings(
        &self,
        choices: &mut [Choice],
        search: &mut Search<'_>,
        selected: &str,
        hist: History,
    ) {
        let mut hits = Vec::new();
        // This traversal is inside a word. Its edges must not be added
        // to the candidate list as whole words or completions.
        search.start = search.input.len();
        search.chat = false;
        for (depth, (at, _)) in selected.char_indices().rev().take(3).enumerate() {
            let left = &selected[at..];
            let Some(node) = self.trie.selected_node(left) else {
                continue;
            };
            search.edges.clear();
            search.visit(node, 0, 0, 0.);
            for edge in &search.edges {
                let Some(tail) = edge.word.strip_prefix(left) else {
                    continue;
                };
                let size = edge.starts.count_ones();
                if tail.chars().count() != size as usize {
                    continue;
                }
                let score = edge.lexical + 1.5 * depth as f32 + size as f32
                    - 0.5 * edge.penalty.max(0.)
                    + 0.25 * self.model.score(hist, tail).1;
                hits.push((score, tail, edge.end));
            }
        }
        hits.sort_by(|a, b| b.0.total_cmp(&a.0));
        let mut slot = 5;
        for (_, word, end) in hits.into_iter().take(16) {
            if let Some(at) = choices.iter().position(|c| {
                c.text == word
                    && c.consumed == end
                    && (c.hint.is_empty() || c.is_opening(search.input))
            }) {
                if at > slot {
                    choices[slot..=at].rotate_right(1);
                    slot += 3;
                }
            }
            if slot >= 27 {
                break;
            }
        }
    }

    // Only the previous, still-uncommitted pick supplies these keys.
    // Matching the actual compound across the cut is stronger evidence
    // than either the suffix frequency or the last typed character alone.
    fn offer_digit_endings(
        &self,
        choices: &mut Vec<Choice>,
        input: &str,
        prefix: &str,
        context: &str,
        hist: History,
    ) {
        let mut hits = Vec::new();
        for (k, (pos, _)) in context
            .char_indices()
            .rev()
            .take(prefix.len().min(3))
            .enumerate()
        {
            let left = &context[pos..];
            for size in 1..=input.len().min(3) {
                let keys = format!("{}{}", &prefix[prefix.len() - k - 1..], &input[..size]);
                // Match the selected text before pruning. A rare pair
                // need not be among the top 512 unrelated homophones.
                for (term, prior) in self.trie.digit_entries(&keys) {
                    if let Some(tail) = term.strip_prefix(left) {
                        let score = prior
                            + 1.5 * k as f32
                            + size as f32
                            + 0.25 * self.model.score(hist, tail).1;
                        hits.push((score, tail, size));
                    }
                }
            }
        }
        hits.sort_by(|a, b| b.0.total_cmp(&a.0));
        let mut slot = 2;
        for (_, text, size) in hits {
            // Keep both spans available, but do not spend two first-page
            // slots on the same glyph (e.g. 好 on both 42 and 4).
            if choices
                .iter()
                .take(9)
                .any(|c| c.text == text && c.consumed != size)
            {
                continue;
            }
            if let Some(at) = choices.iter().position(|c| {
                c.text == text && c.consumed == size && (c.hint.is_empty() || c.is_opening(input))
            }) {
                if at <= slot {
                    continue;
                }
                choices[slot..=at].rotate_right(1);
                slot += 1;
            } else if !choices.iter().any(|c| c.text == text) {
                choices.insert(slot.min(choices.len()), Choice::new(text, size));
                slot += 1;
            }
            if slot >= 6 {
                break;
            }
        }
    }

    // Compare terms independently of the sentence suffix. A genuine
    // compound containing initials should still beat less informative
    // two-letter fragments sharing its first few keys.
    fn opening_terms<'a>(
        &'a self,
        search: &Search<'a>,
        partial: &[(Edge<'a>, f32)],
        cuts: &[Cut],
        tails: u128,
        numeric: bool,
        mut readable: impl FnMut(usize) -> bool,
    ) -> OpeningTerms<'a> {
        let (input, t9, n) = (search.input, search.t9, search.input.len());
        let clean = cuts.iter().any(|c| c.full && c.exact_tail);
        // When the first character occurs almost exclusively as part of
        // this pair, the word is a better way to find it than a long
        // list of frequent characters sharing one digit.
        let mut specific = Vec::new();
        let mut pair = |word: &'a str, end: usize, prior: f32| {
            if let Some((p, _)) = word.chars().next().and_then(|c| self.trie.dominant(c)) {
                if p < WORD_FLOOR && prior > p + 1. {
                    specific.push((word, end, 1.4 * prior - p));
                }
            }
        };
        let mut words: Vec<_> = partial
            .iter()
            .filter(|(e, _)| {
                (clean || e.penalty == 0.) && !(t9 && e.penalty == 0. && e.starts.count_ones() == 2)
            })
            .map(|&(e, _)| e)
            .chain(search.independent.iter().copied().filter(|_| t9 || !clean))
            .filter(|e| {
                e.starts.count_ones() > 1
                    && e.word.chars().count() == e.starts.count_ones() as usize
                    && readable(e.end)
            })
            .map(|e| {
                let more = (e.starts.count_ones() - 1) as f32;
                let score = if e.penalty == 0. {
                    if t9 && more == 1. && tails >> e.end & 1 != 0 {
                        pair(e.word, e.end, e.lexical);
                    }
                    e.lexical + 0.8 * more
                } else {
                    // A typed final disambiguates many possible initials.
                    let finals = e.end.saturating_sub(e.starts.count_ones() as usize).min(3);
                    e.lexical
                        + self.trie.cohesion(e.word, e.lexical)
                        + 1.5 * more
                        + 1.8 * finals as f32
                };
                (e.word, e.end, score)
            })
            .collect();
        if numeric {
            for len in 2..=n.min(4) {
                words.extend(self.trie.digit_entries(&input[..len]).into_iter().map(
                    |(w, prior)| {
                        if len == 2 {
                            pair(w, len, prior);
                        }
                        (
                            w,
                            len,
                            prior + self.trie.cohesion(w, prior) + 1.6 * (len - 1) as f32,
                        )
                    },
                ));
            }
        }
        specific.sort_by(|a, b| b.2.total_cmp(&a.2));
        // Validate each actual boundary in the auxiliary dictionary.
        // A separator after the word is consumed with it and is not an
        // instruction to split the word at every earlier offset.
        if let Some(table) = self.rare.as_ref().filter(|_| !t9) {
            let mut firsts = 0u64;
            let roots = cuts
                .iter()
                .filter_map(|c| {
                    let code = input[..c.end].trim_end_matches('\'');
                    if !c.full && !self.is_syllable(code) {
                        return None;
                    }
                    firsts |= 1 << code.len();
                    Some(c.end)
                })
                .collect();
            for end in self
                .trie
                .syllable_ends(input, roots)
                .into_iter()
                .filter(|&end| readable(end))
            {
                let (key, required) = joined_key(&input[..end]);
                words.extend(
                    table
                        .lookup(&key, false)
                        .filter(|(_, w, mask)| {
                            let size = w.chars().count();
                            size > 1
                                && size == mask.count_ones() as usize + 1
                                && (mask & mask.wrapping_neg()) & firsts != 0
                                && mask & required == required
                        })
                        .map(|(_, w, _)| (w, end, RARE_WORD)),
                );
            }
        }
        words.sort_by(|a, b| b.2.total_cmp(&a.2));
        OpeningTerms { words, specific }
    }

    /// Any text can contain a name or a rare term which no model predicts.
    /// After the ranked choices, interleave words and the common characters
    /// of each viable cut before exhausting any one group of homophones.
    fn spell_out(
        &self,
        choices: &mut Vec<Choice>,
        search: &Search<'_>,
        first: usize,
        hist: Option<History>,
        partial: &[(Edge<'_>, f32)],
        digits: DigitOpening,
    ) {
        let digit_prefix = digits == DigitOpening::AfterPick;
        let (input, t9) = (search.input, search.t9);
        let n = input.len();
        let (tails, count) = self.trie.suffixes(input, t9);
        let mut cuts = self
            .trie
            .opening_cuts(input, t9, first, tails, self.rare.as_ref());
        // Avoid filling a page with candidates that would strand an
        // i/u/v. Keep explicit, aligned and repairable spellings.
        let mut repairs = [None; LIMIT];
        let mut readable = |end| {
            t9 || end == first
                || !matches!(input.as_bytes().get(end), Some(b'i' | b'u' | b'v'))
                || input[..end].ends_with('\'')
                || *repairs[end].get_or_insert_with(|| self.swapped_start(&input[end..]))
        };
        cuts.retain(|c| readable(c.end));
        let clean = cuts.iter().any(|c| c.full && c.exact_tail);
        // An abbreviated sentence can beat a complete spelling by
        // splitting an initial (s + hui instead of shui). Use the literal
        // opening where the rest of the sentence also fits.
        let abbreviated_head = !t9
            && first <= 2
            && cuts.first().is_some_and(|c| c.end == first && !c.full)
            && INITIALS.contains(&&input[..first])
            && !input.contains('\'');
        if abbreviated_head {
            if let Some(i) = cuts.iter().position(|c| c.full && c.exact_tail) {
                cuts.swap(0, i);
            }
        }
        let Some(&main) = cuts.first() else {
            return;
        };
        let separated = input.contains('\'');
        let numeric = t9 && !separated && n > 1 && (!clean || first == 1 || digit_prefix || n <= 3);
        let digraph = !t9
            && !separated
            && !clean
            && matches!(input.get(..2), Some("zh" | "ch" | "sh"))
            && !matches!(input.as_bytes().get(2), Some(b'i' | b'u' | b'v'));

        let OpeningTerms {
            mut words,
            specific,
        } = self.opening_terms(search, partial, &cuts, tails, numeric, readable);
        let (preferred, backed) =
            search.opening_support(choices, partial, first, tails, clean, digit_prefix);
        if let Some(end) = backed {
            cuts.sort_by_key(|c| (c.end != first, c.end != end));
        }
        let mut groups: Vec<_> = cuts
            .iter()
            .map(|cut| {
                self.opening_characters(input, t9, *cut, hist, preferred)
                    .into_iter()
            })
            .collect();
        if abbreviated_head && main.full {
            let singles = groups[0].as_slice();
            for c in choices.iter_mut().filter(|c| c.consumed == first) {
                if singles.iter().any(|&(word, _)| c.text == word) {
                    c.consumed = main.end;
                }
            }
            let picks = singles
                .iter()
                .take(3)
                .map(|&(word, end)| Choice::new(word, end));
            rank_openings(choices, n, 5, picks);
        }

        // Whole sentences beyond the first few differ by one homophone.
        // Keep them reachable, but below the pieces which can replace it.
        let mut spare = Vec::new();
        // A fully spelled nine-key opening needs room for characters from
        // several syllables. A single syllable can also look like a sequence
        // of shorter ones, so keep its complete readings in place.
        let numeric_reading =
            t9 && n >= 5 && count >= 2 && !numeric && main.full && main.exact_tail;
        if count >= 4 || numeric_reading {
            let mut whole = 0;
            let mut i = 0;
            while i < choices.len() {
                let full = choices[i].consumed == n && choices[i].hint.is_empty();
                whole += usize::from(full);
                let defer = count >= 4 && whole > 6
                    || whole > 9 && !self.trie.has_compound(&choices[i].text);
                if i >= 9 && full && defer && choices[i].text.chars().nth(1).is_some() {
                    spare.push(choices.remove(i));
                } else {
                    i += 1;
                }
            }
        }
        // An unusual first character can be strongly supported by a
        // compound even if it hardly ever occurs in isolation.
        let mut supported = Vec::new();
        if t9 && main.full && !numeric {
            for &(word, end, _) in specific.iter().take(5) {
                if let Some(id) = self.trie.leading_reading(word, &input[..end]) {
                    let span = self.trie.digits[id as usize].len();
                    let cut = span + usize::from(input.as_bytes().get(span) == Some(&b'\''));
                    if let Some(ch) = word.chars().next() {
                        supported.push((&word[..ch.len_utf8()], cut));
                    }
                }
            }
        }
        if (!main.full || numeric) && (!t9 || n > 3) {
            if let Some(i) = cuts.iter().position(|c| c.end == 1) {
                for &(word, _, _) in specific.iter().chain(&words).take(RANKED) {
                    let Some(ch) = word.chars().next() else {
                        continue;
                    };
                    if self.trie.dominant(ch).is_some_and(|(p, _)| p < WORD_FLOOR) {
                        let head = &word[..ch.len_utf8()];
                        let leading = self.trie.sound(ch).is_some_and(|id| {
                            self.trie.codes(t9)[id as usize].as_bytes()[0] == input.as_bytes()[0]
                        });
                        if leading || groups[i].as_slice().iter().any(|r| r.0 == head) {
                            supported.push((head, 1));
                        }
                    }
                }
            }
        }
        // Keep the first page intact. Promote the most characteristic
        // direct terms from the later lexical list, leaving its order
        // otherwise undisturbed.
        let mut complete = Vec::new();
        words.retain(|&(word, end, _)| {
            if end == n {
                complete.push((word, end));
            }
            end != n
        });
        let front: std::collections::HashSet<_> = complete
            .iter()
            .map(|w| w.0)
            .take(36)
            .chain(specific.iter().take(15).filter(|w| w.1 == n).map(|w| w.0))
            .collect();
        // A complete syllable can also be several initials. Keep the
        // ranked single characters ahead of those extra alternatives.
        // On a keypad some cuts are still useful after the first two pages.
        let protected = if n <= 1 || clean && !numeric {
            RANKED
        } else if !digit_prefix
            && self.whole_syllable(input, t9)
            && choices
                .iter()
                .take(9)
                .any(|c| c.consumed == n && c.text.len() == 3)
        {
            if t9 {
                18
            } else {
                RANKED
            }
        } else {
            12
        };
        let mut later = choices.split_off(choices.len().min(protected));
        let mut rank = protected;
        later.retain(|c| {
            rank += 1;
            rank <= RANKED || !front.contains(c.text.as_str())
        });
        let seen: std::collections::HashMap<&str, u64> = choices
            .iter()
            .chain(&later)
            .map(|c| (c.text.as_str(), 1 << (c.consumed - 1)))
            .collect();
        // A polyphone may have several valid cuts. So can an initial on
        // sh + xin vs s + h + xin. Show the alternate span explicitly.
        let alternate_initial = n > 1
            && !separated
            && (!t9 && !clean || numeric || t9 && n == 4)
            && self
                .trie
                .codes(t9)
                .iter()
                .any(|s| s.as_bytes()[0] == input.as_bytes()[1]);
        let mut aliases = 0u64;
        for c in &cuts {
            if c.full || alternate_initial {
                aliases |= 1 << (c.end - 1);
            }
        }
        let mut queue = OpeningQueue {
            seen,
            choices: Vec::new(),
            aliases,
            input,
        };
        let mut words = words.into_iter().map(|w| (w.0, w.1));
        let mut complete = complete.into_iter();
        if alternate_initial && (t9 || digraph) {
            if let Some(i) = cuts.iter().position(|c| c.end == 1) {
                queue.take(&mut groups[i], 5);
            }
        }
        queue.take(&mut complete, 9);
        let early = queue.choices.len().clamp(4, 9);
        let mut specific = specific.into_iter().map(|(w, end, _)| (w, end));
        // On two keys which spell a single syllable there can already
        // be hundreds of characters. Preserve alternative words too.
        let short_syllable =
            t9 && n == 2 && !digit_prefix && self.trie.digits.iter().any(|k| k == input);
        let more_terms = if !t9 {
            4
        } else if !numeric || short_syllable {
            9
        } else {
            3
        };
        // Rotate between words and viable cuts for the first few pages.
        // Strong boundaries get a larger share. Afterwards every group
        // is drained, even those that supplied no highly ranked words.
        for round in 0..3 {
            let quota = match (numeric_reading, round) {
                (true, 0) => 6,
                (true, _) => 4,
                (false, 0) => 9,
                _ if t9 && !numeric => 9,
                _ => 5,
            };
            queue.take(&mut words, quota);
            if numeric || round == 0 {
                queue.take(&mut specific, if numeric { 5 } else { 3 });
            }
            if round == 0 {
                queue.take(&mut supported.drain(..), 5);
            }
            for (i, (group, cut)) in groups.iter_mut().zip(&cuts).enumerate() {
                let count = if !cut.full && cut.end == 1 && numeric {
                    if short_syllable {
                        18
                    } else if digit_prefix || !clean {
                        36
                    } else {
                        12
                    }
                } else if i == 0 && !numeric || !cut.full && cut.end == 1 && digraph {
                    RANKED
                } else if cut.full && cut.exact_tail && backed == Some(cut.end) {
                    if preferred.is_some() {
                        RANKED
                    } else if round == 0 {
                        36
                    } else {
                        27
                    }
                } else if i == 0 {
                    if digit_prefix {
                        27
                    } else {
                        20
                    }
                } else if cut.full && cut.exact_tail && !digit_prefix {
                    // A third digit makes an alternate spelling much
                    // more informative than a two-key fragment.
                    if round == 0 {
                        if t9 && cut.end >= 3 {
                            36
                        } else {
                            24
                        }
                    } else {
                        18
                    }
                } else if cut.full && (round == 0 || !clean && !digit_prefix) {
                    8
                } else {
                    continue;
                };
                queue.take(group, count);
            }
            queue.take(&mut complete, more_terms);
            // The digits can spell whole syllables and still be initials.
            // Keep the complete readings ahead, then allow a few common
            // one-key alternatives (我 on 9 as well as 96). Do not add a
            // second copy of the entire homophone list.
            if round == 0 && t9 && !separated && !numeric && n > 4 {
                if let Some(i) = cuts.iter().position(|c| c.end == 1) {
                    // Duplicate a displayed character only if one of
                    // the leading paths uses fewer than two keys per
                    // character. Leave ordinary full spellings unique.
                    if choices.iter().chain(&later).take(18).any(|c| {
                        c.consumed == n && c.hint.is_empty() && 2 * c.text.chars().count() > n
                    }) {
                        queue.aliases |= 1;
                    }
                    queue.take(&mut groups[i], 5);
                    queue.aliases = aliases;
                }
            }
            if round == 1 && !numeric && clean {
                break;
            }
        }
        for (group, cut) in groups.iter_mut().zip(&cuts) {
            queue.take(group, if cut.full { EXACT_LIMIT } else { 160 });
        }
        queue.take(&mut complete, EXACT_LIMIT);
        queue.take(&mut words, EXACT_LIMIT);
        for group in &mut groups {
            queue.take(group, usize::MAX);
        }
        let OpeningQueue {
            choices: extra,
            seen,
            ..
        } = queue;
        spare.retain(|c| !seen.contains_key(c.text.as_str()));
        let mut extra = extra.into_iter();
        let mut later = later.into_iter();
        if protected < RANKED {
            choices.extend(extra.by_ref().take(early));
            choices.extend(later.by_ref().take(RANKED - protected));
        }
        // A long digit sequence can produce thousands of partial readings.
        // Keep four *already scored* whole replies within the first two
        // pages, alternating with cuts. Do this before appending the bulk
        // of the homophones so no long vector has to be shifted.
        if digits == DigitOpening::ColdSentence
            && choices
                .first()
                .is_some_and(|c| c.consumed == n && c.hint.is_empty() && c.text.len() == n * 3)
        {
            let mut slot = 10;
            let mut i = 0;
            while slot < 18 && i < spare.len() {
                if spare[i].text.len() == 3 * n {
                    choices.insert(slot.min(choices.len()), spare.remove(i));
                    slot += 2;
                } else {
                    i += 1;
                }
            }
        }
        // A T9 sentence can have several complete spellings. The
        // seventh one used to fall behind thousands of single-character
        // picks. Share page two only after the complete paths already
        // eligible for the first page, before appending the long tail.
        let long_reading = numeric_reading
            && count >= 4
            && n >= 8
            && hist.is_none()
            && digits == DigitOpening::Ordinary;
        if long_reading && !spare.is_empty() {
            let at = choices
                .iter()
                .take(DIGIT_WINDOW)
                .rposition(|c| c.consumed == n)
                .map_or(10, |i| (i + 1).max(10))
                .min(choices.len());
            choices.splice(at..at, spare.drain(..spare.len().min(3)));
        }
        let batch = if digit_prefix {
            45
        } else if t9 && n <= 3 {
            9
        } else {
            27
        };
        while extra.len() > 0 && later.len() > 0 {
            choices.extend(extra.by_ref().take(batch));
            choices.extend(later.by_ref().take(18));
        }
        choices.extend(later);
        if numeric_reading && (count < 4 || long_reading) && !spare.is_empty() {
            // Interleave one full path every four pages. Leave the large
            // homophone list in its original buffer until it is consumed.
            choices.reserve(extra.len() + spare.len());
            choices.extend(extra.by_ref().take(RANKED.saturating_sub(choices.len())));
            let mut tail = choices
                .split_off(choices.len().min(RANKED))
                .into_iter()
                .chain(extra);
            for item in spare {
                choices.push(item);
                choices.extend(tail.by_ref().take(35));
            }
            choices.extend(tail);
        } else {
            choices.extend(extra);
            choices.append(&mut spare);
        }
        if !t9
            && n == 2
            && !clean
            && hist.is_none()
            && input
                .bytes()
                .all(|k| k.is_ascii_lowercase() && !b"aeiouv".contains(&k))
            && !matches!(input, "ch" | "sh" | "zh")
        {
            self.share_initial_pairs(choices, input.as_bytes()[1]);
        }
    }

    // Two initials can have hundreds of readings. Preserve the first
    // ten pages, every word, and any cut with a likely continuation.
    // Use up to two later pages' worth of *unsupported* cuts to expose
    // additional whole words. Never reuse a slot for the same head.
    fn share_initial_pairs(&self, row: &mut [Choice], last: u8) {
        const START: usize = 2 * RANKED;
        const END: usize = 4 * RANKED + 18;
        if row.len() <= END {
            return;
        }
        let Some(table) = &self.exact else {
            return;
        };
        let word = |c: &Choice| c.consumed == 2 && c.hint.is_empty() && c.text.len() == 6;
        let cut = |c: &Choice| c.consumed == 1 && c.hint.is_empty() && c.text.len() == 3;
        let first = |c: &Choice| c.text.chars().next().unwrap_or_default();
        let mut slots: Vec<_> = (START..END)
            .filter(|&i| cut(&row[i]) && !table.can_follow(first(&row[i]), last))
            .collect();
        if slots.is_empty() {
            return;
        }
        let backed: std::collections::HashSet<_> =
            row.iter().filter(|c| word(c)).map(first).collect();
        slots.retain(|&i| !backed.contains(&first(&row[i])));
        if slots.is_empty() {
            return;
        }
        let mut visible: std::collections::HashSet<_> =
            row[..END].iter().filter(|c| cut(c)).map(first).collect();
        let mut later: Vec<_> = row
            .iter()
            .enumerate()
            .skip(END)
            .take(5 * RANKED)
            .filter(|(_, c)| word(c) && !visible.contains(&first(c)))
            .map(|(i, c)| {
                (
                    i,
                    self.model.score(Default::default(), &c.text).1 - 0.04 * (i - END) as f32,
                )
            })
            .collect();
        later.sort_unstable_by(|a, b| b.1.total_cmp(&a.1).then(a.0.cmp(&b.0)));
        let mut slots = slots.into_iter().take(18);
        for (j, _) in later {
            if !visible.insert(first(&row[j])) {
                continue;
            }
            let Some(i) = slots.next() else {
                break;
            };
            row.swap(i, j);
        }
    }

    /// How soon should pieces of the sentence compete with its variants?
    /// The character model gives a doubtful sentence away: below about -3.6
    /// per character the fourth and fifth reading are right in 2% of cases,
    /// while a first word or character from the same row usually is.
    fn lift_pieces(
        &self,
        choices: &mut Vec<Choice>,
        n: usize,
        hist: History,
        spelling: Option<&Spelling>,
        t9: bool,
        spelled: bool,
    ) {
        let Some(top) = choices.first().filter(|c| c.consumed == n) else {
            return;
        };
        let count = top.text.chars().count();
        if count < 4 {
            return;
        }
        let mut state = hist;
        let mut total = 0.;
        let mut weak = [None; 2];
        for (i, (at, ch)) in top.text.char_indices().enumerate() {
            let (next, lm) = self.model.score(state, &top.text[at..at + ch.len_utf8()]);
            state = next;
            total += lm;
            for (slot, floor) in weak.iter_mut().zip([-6., -8.5]) {
                if i > 0 && lm < floor && slot.is_none() {
                    *slot = Some((i, at));
                }
            }
        }
        let mean = total / count as f32;
        let whole = if mean >= -3.6 {
            5
        } else if mean >= -4.4 {
            3
        } else {
            2
        };
        // Everything up to the first character which does not follow from
        // its context can be confirmed at once, e.g. before a name.
        let mut pieces = Vec::new();
        if let Some(s) = spelling.filter(|s| s.text == top.text) {
            for (size, at) in weak.into_iter().flatten() {
                if size < 2 || pieces.iter().any(|c: &Choice| c.text.len() == at) {
                    continue;
                }
                let mut starts = s.starts;
                for _ in 0..size {
                    starts &= starts.wrapping_sub(1);
                }
                if starts != 0 {
                    pieces.push(Choice::new(
                        &top.text[..at],
                        starts.trailing_zeros() as usize,
                    ));
                }
            }
        }
        let first = (0..choices.len().min(whole))
            .find(|&i| choices[i].consumed < n)
            .unwrap_or(whole.min(choices.len()));
        // Keep the top five readings of fully spelled and initials-only
        // sentences. For other inputs protect explicit continuations. Up to
        // four cuts still fit on the first page alongside these choices.
        let complete = spelled || count == n;
        let first = choices[..choices.len().min(5)]
            .iter()
            .rposition(|c| c.consumed == n && (complete || !c.hint.is_empty()))
            .map_or(first, |i| first.max(i + 1));
        // A numeric initial can stand for hundreds of characters. The
        // prefix of the winning sentence may follow several more frequent
        // but unrelated readings of the same digits. Keep its actual cuts
        // on page one so a partial selection can resume that sentence.
        let aligned = t9 && count == n && spelling.is_some_and(|s| s.text == top.text);
        let room = prefix_slots(choices, first, n, aligned);
        let rest: Vec<_> = (first..choices.len().min(10))
            .filter(|&i| choices[i].consumed < n)
            .map(|i| choices[i].clone())
            .collect();
        // One word and one character stay ahead of a longer second guess.
        let second = (pieces.len() > 1).then(|| pieces.pop()).flatten();
        pieces.extend(rest);
        if let Some(c) = second {
            pieces.insert(3.min(pieces.len()), c);
        }
        let mut at = first;
        for c in pieces {
            if at == first + room {
                break;
            }
            match choices.iter().position(|v| v.text == c.text) {
                Some(i) if i < at || choices[i].consumed != c.consumed => continue,
                Some(i) => {
                    choices.remove(i);
                }
                None => {}
            }
            choices.insert(at, c);
            at += 1;
        }
    }

    fn opening_characters<'a>(
        &'a self,
        input: &'a str,
        t9: bool,
        cut: Cut,
        hist: Option<History>,
        preferred: Option<u16>,
    ) -> Vec<(&'a str, usize)> {
        let Cut { end, full, .. } = cut;
        let part = input[..end].trim_end_matches('\'');
        let codes = self.trie.codes(t9);
        let mut group: Vec<_> = self
            .trie
            .children(0)
            .filter(|&(_, id)| {
                let code = codes[id as usize].as_str();
                code == part || !full && code.starts_with(part)
            })
            .flat_map(|(node, id)| {
                let exact = codes[id as usize] == part;
                self.trie
                    .readings(node, false)
                    .filter(|(w, _)| w.chars().count() == 1)
                    .map(move |(w, prior)| (w, prior, exact, id))
            })
            .map(|(w, prior, exact, id)| {
                // An initial can stand for hundreds of characters. Keep
                // their lexical frequencies when there is no context;
                // an actual preceding word can supply much stronger evidence.
                let base = if full && hist.is_none() {
                    0.
                } else {
                    self.model.score(History::default(), w).1
                };
                let gain = hist.map_or(0., |h| (self.model.score(h, w).1 - base).clamp(-1., 6.));
                let agreement = if preferred == Some(id) { 4. } else { 0. };
                let score = if full {
                    prior + 0.4 * gain + agreement
                } else {
                    0.8 * prior + 0.2 * base + 0.65 * gain + 0.5 * agreement
                        - if exact { 0. } else { 1. }
                };
                (w, score)
            })
            .collect();
        group.sort_by(|a, b| b.1.total_cmp(&a.1));
        if let Some(table) = self.rare.as_ref() {
            group.extend(table.lookup_single(part).map(|w| (w, RARE_WORD)));
        }
        group.into_iter().map(|(w, _)| (w, end)).collect()
    }
}

/// Log-prior from which one exactly spelled word rules out a typo.
const CERTAIN_WORD: f32 = -13.5;
// Below every counted dictionary entry.
const RARE_WORD: f32 = -20.;

#[derive(PartialEq, Eq, Clone, Copy)]
enum PathMode {
    Regular,
    Repair,
    FullDigits,
    MixedSentence,
}

// For an exact T9 sentence, estimate how much the parts predict one
// another. Subtract their isolated likelihood: a frequent word by
// itself is not evidence for the join. Rounded coefficients come from
// ranking alternatives of training clauses, with no editor history.
fn numeric_parts<'a>(
    beams: &[Vec<Path<'a>>],
    mut path: Path<'a>,
    model: &Model,
) -> (f32, f32, f32) {
    let mut isolated = 0.;
    let mut singles = 0.;
    let mut words = 0.;
    loop {
        isolated += model.score(History::default(), path.word).1;
        if path.word.chars().count() == 1 {
            singles += 1.;
        } else {
            words += 1.;
        }
        if path.prev == 0 {
            break;
        }
        path = beams[path.prev][path.rank];
    }
    (isolated, singles, words)
}

// Beyond this margin we trust the original ranking.
const PATH_GAP: f32 = 3.;

fn familiar_phrase(
    spans: &super::phrases::Spans,
    beams: &[Vec<Path>],
    n: usize,
) -> Option<(String, Spelling)> {
    let lead = beams[n][0];
    if lead.starts.count_ones() < 4 {
        return None;
    }
    let threshold = spans.evidence(lead.word) + 3.;
    for path in beams[n]
        .iter()
        .skip(1)
        .take(6)
        .take_while(|p| p.score > lead.score - 1.)
    {
        if path.exact && path.prev > 0 && path.starts == lead.starts {
            let text = path.text(beams);
            if spans.evidence(&text) >= threshold {
                return Some((
                    lead.word.to_owned(),
                    Spelling {
                        text,
                        starts: path.starts,
                    },
                ));
            }
        }
    }
    None
}

// The word model can elevate a completion above a fully spelled
// sentence on the same digits. Keep the best literal reading if the
// two scores are close. Ties follow the stable order used by rank_paths.
fn numeric_reading(
    spans: Option<&super::phrases::Spans>,
    beams: &[Vec<Path>],
    n: usize,
    scores: &[f32],
) -> Option<(String, Spelling)> {
    let paths = &beams[n];
    let mut best = 0;
    let mut literal = 0; // The leading path was complete before rescoring.
    for i in 1..scores.len() {
        if scores[i] > scores[best] {
            best = i;
        }
        if paths[i].exact && scores[i] > scores[literal] {
            literal = i;
        }
    }
    let guess = paths[best];
    let word = paths[literal];
    if guess.exact || scores[best] - scores[literal] >= PATH_GAP {
        return None;
    }
    // One final key often means the user is still typing the last
    // syllable. Require a clear initial lead and, for a shared opening,
    // independent evidence that the literal expression is in use.
    let tail = guess.starts & (1 << (n - 1)) != 0;
    if tail && word.score - guess.score < 2. {
        return None;
    }
    let text = word.text(beams);
    let current = guess.text(beams);
    if tail && text.chars().take(2).eq(current.chars().take(2)) && spans?.evidence(&text) < 2. {
        return None;
    }
    Some((
        current,
        Spelling {
            text,
            starts: word.starts,
        },
    ))
}

/// Compare the leading sentences as sequences of words. The character model
/// only sees a few characters and has no notion of a plausible phrase.
fn path_scores(
    words: &super::words::Words,
    beams: &[Vec<Path>],
    context: &str,
    n: usize,
    rows: &mut super::words::Prefixes,
    model: &Model,
    pass: PathMode,
) -> Vec<f32> {
    const PATHS: usize = 16;
    let Some(&head) = beams[n].first() else {
        return Vec::new();
    };
    let close = beams[n].iter().take(PATHS);
    let k = close
        .take_while(|p| p.score > head.score - PATH_GAP)
        .count();
    if k < 2 {
        return Vec::new();
    }
    let texts: Vec<_> = beams[n][..k].iter().map(|p| p.text(beams)).collect();
    // The dictionary settles a word that is spelled in full. Short and
    // unfinished, a cold start gives the words nothing to go by.
    let shortest = match (head.exact, context.is_empty()) {
        (true, _) => 3,
        (false, true) => 4,
        (false, false) => 2,
    };
    if texts[0].chars().count() < shortest {
        return Vec::new();
    }
    let refs: Vec<&str> = texts.iter().map(String::as_str).collect();
    let mut scores = if pass == PathMode::FullDigits && n >= 20 && head.exact {
        words.numeric_sentences(&refs, rows)
    } else if pass == PathMode::MixedSentence && !head.exact && head.starts.count_ones() >= 8 {
        words.mixed_sentences(&refs, rows)
    } else {
        words.paths(context, &refs, 16, rows)
    };
    let k = scores.len();
    if k < 2 {
        return Vec::new();
    }
    // Offset the cost of each further character, so that readings with a
    // different number of syllables remain comparable.
    let weight = if context.is_empty() { 0.8 } else { 1.05 };
    let syllables = head.starts.count_ones();
    let leading = (pass != PathMode::Repair && head.exact && syllables >= 3)
        .then(|| model.score(History::default(), &texts[0]).1);
    let overlap = leading.map(|_| model.frequency_overlap(&texts[0]));
    // Discount a duplicated frequency penalty only for a weak reading
    // built from less frequent characters. A familiar phrase or a
    // confident character path needs no extra push towards rare words.
    let baseline = overlap
        .filter(|&prior| prior < 0. && leading.is_some_and(|lm| lm < -4. * syllables as f32));
    // Leave isolated dictionary entries, uncommon terms and ambiguous
    // mixed spellings on their own lexical scale.
    let conversational = pass == PathMode::FullDigits
        && head.prev > 0
        // In longer sequences, require agreement from the marginal
        // character frequencies before favoring common spoken endings.
        && (syllables <= 5 || overlap.is_some_and(|freq| freq >= -2.))
        && leading.is_some_and(|lm| lm >= (if syllables <= 8 { -5.25 } else { -4.2 }) * syllables as f32);
    // On longer, non-conversational paths, the same marginal frequency
    // is counted by the beam and both sequence models. Interpolate the
    // correction only when there are at least three words to compare.
    let sentence = pass == PathMode::FullDigits
        && !conversational
        && head.exact
        && syllables >= 6
        && head.prev > 0
        && beams[head.prev][head.rank].prev > 0;
    let mut shift = None;
    for ((path, text), score) in beams[n].iter().zip(&texts).zip(&mut scores) {
        let phrase = *score + 4. * text.chars().count() as f32;
        // Discount the character prior counted in both models. On the
        // ordinary beam compare only intact words with the same boundaries,
        // so abbreviations and unfinished spellings retain their own scale.
        *score = path.score
            + if pass == PathMode::Repair {
                0.65 * (phrase - model.frequency_overlap(text))
            } else if let Some(prior) =
                baseline.filter(|_| path.exact && path.starts == head.starts)
            {
                weight * phrase + 0.55 * (prior - model.frequency_overlap(text))
            } else {
                weight * phrase
            };
        if conversational && path.exact && (syllables >= 4 || path.starts.count_ones() == syllables)
        {
            let lm = if shift.is_none() {
                leading.unwrap()
            } else {
                model.score(History::default(), text).1
            };
            let (isolated, singles, compounds) = numeric_parts(beams, *path, model);
            let value = if syllables >= 4 {
                // Identical digits may encode a different number of syllables.
                // The length bonus inside 'phrase' alone favors splitting one
                // extra syllable. Compare all complete readings, centering the
                // correction on the head to leave partial paths on their scale.
                path.score + 0.8 * phrase + 0.5 * lm
                    - 0.4 * isolated
                    - 0.8 * compounds
                    - 0.5 * path.first.chars().count() as f32
                    - 3. * path.starts.count_ones() as f32
            } else {
                path.score + phrase + (0.8 * lm - 0.6 * isolated + 0.3 * singles)
            };
            *score = value + *shift.get_or_insert(*score - value);
        } else if pass == PathMode::FullDigits
            && head.exact
            && path.exact
            && syllables >= 4
            && head.first.chars().count() == 1
            && path.first.chars().count() >= 2
            && path.starts.count_ones() == syllables
            && path.score >= head.score - 1.
        {
            // Retain the original compound preference on rare readings.
            *score += 2.;
        }
        if sentence && path.exact && path.starts.count_ones() == syllables {
            let (isolated, _, compounds) = numeric_parts(beams, *path, model);
            let other = path.score + 0.8 * phrase - 0.1 * model.frequency_overlap(text)
                + (-0.6 * isolated - 1.4 * compounds);
            let relative = other - *score;
            *score += 0.5 * (relative - *shift.get_or_insert(relative));
        }
    }
    // A short everyday expression may occur inside a longer sentence.
    // Compare only complete multi-word readings of equal length. Center
    // the bounded correction so it cannot penalize a clipped spelling.
    if pass == PathMode::FullDigits && head.exact && syllables >= 4 && head.prev > 0 {
        if let Some(spans) = &words.spans {
            let top = spans.evidence(&texts[0]);
            for ((path, text), score) in beams[n].iter().zip(&texts).zip(&mut scores).skip(1) {
                if path.exact && path.starts.count_ones() == syllables && path.prev > 0 {
                    *score += (spans.evidence(text) - top).clamp(-4., 4.);
                }
            }
        }
    }
    scores
}

fn rank_paths(
    words: &super::words::Words,
    beams: &mut [Vec<Path>],
    context: &str,
    n: usize,
    rows: &mut super::words::Prefixes,
    model: &Model,
    pass: PathMode,
) -> Option<(String, Spelling)> {
    let scores = path_scores(words, beams, context, n, rows, model, pass);
    let k = scores.len();
    if k == 0 {
        return None;
    }
    let head = beams[n][0];
    let reading = if pass == PathMode::FullDigits && head.exact && head.starts.count_ones() >= 3 {
        numeric_reading(words.spans.as_ref(), beams, n, &scores)
    } else {
        None
    };
    let ending = pass == PathMode::FullDigits
        && head.exact
        && head.word.chars().count() >= 4
        && head.score >= beams[n][1].score + 1.;
    for (path, score) in beams[n].iter_mut().zip(scores) {
        path.score = score;
    }
    beams[n][..k].sort_by(|a, b| b.score.total_cmp(&a.score));
    // Preserve a confident ending on a full numeric reading. The model
    // can still choose a better interpretation of the preceding digits.
    if ending {
        if let Some(i) = beams[n][..k]
            .iter()
            .position(|p| p.exact && p.prev == head.prev && p.word == head.word)
        {
            beams[n][i].score = beams[n][0].score;
            beams[n][..=i].rotate_right(1);
        }
    }
    // Later steps compare the head with repairs on the original scale.
    // Keep this shortlist ahead of paths that were never rescored.
    let change = head.score - beams[n][0].score;
    let floor = beams[n]
        .get(k)
        .filter(|_| head.exact && head.starts.count_ones() >= 3)
        .map_or(f32::NEG_INFINITY, |p| p.score);
    for path in &mut beams[n][..k] {
        path.score = (path.score + change).max(floor);
    }
    reading
}

impl Trie {
    fn codes(&self, t9: bool) -> &[String] {
        if t9 {
            &self.digits
        } else {
            &self.syllables
        }
    }

    // Syllables are sorted by spelling, their digit mappings are not.
    fn full_ends<'a>(
        &'a self,
        input: &'a str,
        i: usize,
        nine: bool,
    ) -> impl Iterator<Item = usize> + 'a {
        let rest = &input[i..];
        let codes = self.codes(nine);
        let start = if nine {
            0
        } else {
            codes.partition_point(|s| s.as_str() < &rest[..1])
        };
        codes
            .iter()
            .enumerate()
            .skip(start)
            .take_while(move |(_, s)| nine || s.as_bytes()[0] == rest.as_bytes()[0])
            .filter_map(move |(id, code)| {
                (rest.starts_with(code)
                    && self.syllables[id].bytes().any(|c| b"aeiouv".contains(&c)))
                .then_some(i + code.len())
            })
    }

    // A hard window can split a syllable. That makes a fully spelled
    // sentence appear abbreviated all the way back to the opening.
    // Shorten only if a reachable syllable actually crosses the cut.
    fn complete_window(&self, input: &str, nine: bool) -> usize {
        let mut reached = 1u64;
        let mut last = LIMIT;
        while reached != 0 {
            let i = reached.trailing_zeros() as usize;
            reached &= reached - 1;
            for end in self.full_ends(input, i, nine) {
                match end.cmp(&LIMIT) {
                    std::cmp::Ordering::Less => reached |= 1 << end,
                    std::cmp::Ordering::Equal => return LIMIT,
                    std::cmp::Ordering::Greater => last = i,
                }
            }
        }
        last
    }

    /// Smallest number of omitted finals over all segmentations. A zero
    /// still requires every syllable to contain a vowel. Numeric input
    /// only tests for a full spelling; its initials use a separate model.
    fn min_omissions(&self, input: &str, t9: bool) -> Option<u8> {
        let mut best = [u8::MAX; LIMIT + 1];
        best[0] = 0;
        for i in 0..input.len() {
            let before = best[i];
            if before == u8::MAX {
                continue;
            }
            let rest = &input[i..];
            if !t9 && INITIALS.contains(&&rest[..1]) {
                best[i + 1] = best[i + 1].min(before + 1);
                if rest.len() >= 2 && INITIALS.contains(&&rest[..2]) {
                    best[i + 2] = best[i + 2].min(before + 1);
                }
            }
            for end in self.full_ends(input, i, t9) {
                best[end] = best[end].min(before);
            }
        }
        let count = best[input.len()];
        (count != u8::MAX).then_some(count)
    }

    /// The shortest reading can end in an unfinished syllable. Separately
    /// track offsets from which all syllables are fully spelled.
    fn suffixes(&self, input: &str, t9: bool) -> (u128, u8) {
        let n = input.len();
        let bytes = input.as_bytes();
        let codes = self.codes(t9);
        let mut ok = 1u128 << n;
        let mut best = [0u8; LIMIT + 1];
        for i in (0..n).rev() {
            if bytes[i] == b'\'' {
                ok |= (ok >> 1) & (1 << i);
                best[i] = best[i + 1];
                continue;
            }
            let rest = &input[i..];
            best[i] = best[i + 1] + 1;
            let start = if t9 {
                0
            } else {
                codes.partition_point(|s| s.as_str() < &rest[..1])
            };
            for (id, code) in codes.iter().enumerate().skip(start) {
                if !t9 && code.as_bytes()[0] != bytes[i] {
                    break;
                }
                if rest.starts_with(code) {
                    let to = i + code.len();
                    best[i] = best[i].min(best[to] + 1);
                    if ok >> to & 1 != 0
                        && self.syllables[id].bytes().any(|c| b"aeiouv".contains(&c))
                    {
                        ok |= 1 << i;
                    }
                } else if code.starts_with(rest) {
                    best[i] = 1;
                }
            }
        }
        (ok, best[0])
    }

    /// Every digit can start a new initial, even if no fully spelled
    /// interpretation exists for the remaining numeric keys.
    fn opening_cuts(
        &self,
        input: &str,
        t9: bool,
        first: usize,
        ok: u128,
        rare: Option<&super::data::Table>,
    ) -> Vec<Cut> {
        let n = input.len();
        let limit = input.find('\'').unwrap_or(n);
        // One complete syllable (lv) is not an initial and a stray letter.
        let whole = n > 1 && !t9 && self.codes(t9).iter().any(|c| c == input);
        let mut cuts = Vec::new();
        for i in (1..=limit.min(8)).rev() {
            let end = i + usize::from(input.as_bytes().get(i) == Some(&b'\''));
            if end >= n {
                continue;
            }
            // One letter always stands for longer syllables as well.
            // Some syllables (e.g. fiao) exist only in the auxiliary table.
            let prefix = &input[..i];
            let full = i > 1
                && (self.codes(t9).iter().any(|c| c == prefix)
                    || rare.is_some_and(|t| t.lookup_single(prefix).next().is_some()));
            let initial = i == 1 || !t9 && INITIALS.contains(&&input[..i]);
            if full || initial && (!whole || end == first || ok >> end & 1 != 0) {
                cuts.push(Cut {
                    end,
                    full,
                    exact_tail: ok >> end & 1 != 0,
                });
            }
        }
        if cuts.is_empty() {
            if whole {
                return cuts;
            }
            let end = 1 + usize::from(input.as_bytes().get(1) == Some(&b'\''));
            cuts.push(Cut {
                end,
                full: false,
                exact_tail: false,
            });
        }
        // An explicit syllable is stronger evidence than a guessed initial.
        cuts.sort_by_key(|c| (c.end != first, !c.full, !c.exact_tail));
        cuts
    }

    fn syllable_ends(&self, input: &str, mut nodes: Vec<usize>) -> Vec<usize> {
        let mut ends = Vec::new();
        for _ in 0..3 {
            let mut next = Vec::new();
            for at in nodes {
                let rest = &input[at..];
                let part = rest.split_once('\'').map_or(rest, |r| r.0);
                let Some(first) = part.get(..1) else { continue };
                let start = self.syllables.partition_point(|c| c.as_str() < first);
                for code in &self.syllables[start..] {
                    if !code.starts_with(first) {
                        break;
                    }
                    if part.starts_with(code.as_str()) {
                        let mut end = at + code.len();
                        end += usize::from(input.as_bytes().get(end) == Some(&b'\''));
                        if end < input.len() && !next.contains(&end) {
                            next.push(end);
                        }
                    }
                }
            }
            for end in &next {
                if !ends.contains(end) {
                    ends.push(*end);
                }
            }
            nodes = next;
        }
        ends
    }
}

#[test]
fn only_a_later_completion_can_yield_a_place_on_the_first_page() {
    let mut row = vec![Choice::new("节", 3); 10];
    row[3].hint = "guo".into();
    row[9].hint = "gou".into();
    assert_eq!(Choice::spare_completion(&row), None);
    row[6].hint = "shao".into();
    assert_eq!(Choice::spare_completion(&row), Some(6));
    assert_eq!(Choice::spare_completion(&row[..6]), None);
}

#[test]
fn an_unfinished_window_is_shortened_only_for_a_fully_typed_path() {
    let resources = super::tests::fixture();
    let trie = &resources.trie;
    // The fixture knows ni and hao. At key 64 only ha is visible.
    for (pair, nine) in [("nihao", false), ("64426", true)] {
        let keys = pair.repeat(20);
        assert_eq!(trie.complete_window(&keys, nine), 62);
        let exact = pair[..2].repeat(LIMIT / 2 + 1);
        assert_eq!(trie.complete_window(&exact, nine), LIMIT);
        let incomplete = format!("{}{}", &keys[..60], pair[..1].repeat(8));
        assert_eq!(trie.complete_window(&incomplete, nine), LIMIT);
    }
}

#[test]
fn keep_a_single_opening_without_evicting_the_only_word() {
    let mut row: Vec<_> = (0..24)
        .map(|i| Choice::new(&format!("whole{i}"), 8))
        .collect();
    row[6] = Choice::new("拼音", 4);
    row[10] = Choice::new("品", 3);
    row[16] = Choice::new("拼", 2);
    keep_opening(&mut row, 8, 2, false);
    assert_eq!(row[16].text, "拼");
    keep_opening(&mut row, 8, 2, true);
    assert_eq!(row[6].text, "拼音");
    assert_eq!(row[8].text, "拼");
    assert_eq!(row[9].text, "whole8");
    row[8] = Choice::new("拼音词", 6);
    keep_opening(&mut row, 8, 3, false);
    assert_eq!(row[6].text, "拼音");
    assert_eq!(row[8].text, "品");
    assert_eq!(row[11].text, "拼音词");
    for (i, c) in row.iter().take(5).enumerate() {
        assert_eq!(c.text, format!("whole{i}"));
    }
}

#[test]
fn early_and_numeric_prefixes_share_slots_without_displacing_full_words() {
    let mut choices: Vec<_> = (0..21).map(|i| Choice::new(&i.to_string(), 7)).collect();
    choices[0] = Choice::new("你什么时候回来", 7);
    choices[3] = Choice::new("明", 1);
    choices[5] = Choice::new("谁", 1);
    choices[7] = Choice::new("前年", 2);
    choices[10] = Choice::new("你什", 3); // text matches, key boundary does not
    choices[12] = Choice::new("你", 1);
    choices[14] = Choice::new("你什么时候", 5);
    assert_eq!(prefix_slots(&mut choices, 5, 7, false), 3);
    assert_eq!(choices[5].text, "谁");
    assert_eq!(prefix_slots(&mut choices, 5, 7, true), 3);
    assert_eq!(choices[3].text, "明");
    assert_eq!(choices[5].text, "你");
    assert_eq!(choices[7].text, "你什么时候");
    assert_eq!(choices[10].text, "你什");
    for (i, c) in choices.iter().enumerate().skip(1) {
        if ![3, 5, 7, 10, 12, 14].contains(&i) {
            assert_eq!(c.text, i.to_string());
        }
    }
    for c in &mut choices[1..5] {
        c.consumed = 1;
    }
    assert_eq!(prefix_slots(&mut choices, 5, 7, true), 0);
}

#[test]
fn opening_order_preserves_complete_readings_and_exact_key_spans() {
    let mut choices: Vec<_> = (0..20).map(|i| Choice::new(&i.to_string(), 6)).collect();
    choices[5] = Choice::new("硪", 2);
    choices[7] = Choice::new("我", 2);
    choices[10].hint = "shi".into();
    let mut hits = Openings::default();
    hits.offer("硪", 2, 1, -16.);
    hits.offer("我", 1, 1, -4.);
    hits.offer("有", 1, 1, -7.);
    hits.offer("在", 1, 1, -6.);
    hits.offer("在", 1, 1, -8.);
    assert_eq!(hits.singles.len(), 3);
    rank_openings(
        &mut choices,
        6,
        5,
        hits.singles
            .into_iter()
            .map(|(word, end, _)| Choice::new(word, end)),
    );
    assert_eq!(choices[5].text, "在");
    assert_eq!(choices[7].text, "有");
    let existing: Vec<_> = choices.iter().filter(|c| c.text == "我").collect();
    assert_eq!(existing.len(), 1);
    assert_eq!(existing[0].consumed, 2);
    for (i, c) in choices.iter().take(20).enumerate() {
        if i != 5 && i != 7 {
            assert_eq!(c.text, i.to_string());
        }
    }
    assert_eq!(choices[10].hint, "shi");
}
