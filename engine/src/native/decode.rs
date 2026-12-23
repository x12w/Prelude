//! Bounded search for system keyboards. Words and hypotheses borrow the
//! read-only trie. Only the short list survives a keystroke.
use super::{
    data::Trie,
    dialogue::Reading,
    model::{History, Model},
    Resources,
};
use crate::pinyin::INITIALS;

pub const LIMIT: usize = 64;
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

    pub(super) fn new(text: &str, consumed: usize) -> Self {
        Self {
            text: text.into(),
            consumed,
            hint: String::new(),
        }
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
    fn word_confidence(&self, start: usize, n: usize) -> f32 {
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
        self.frequency_confidence() * local * scale
    }
}

struct Search<'a> {
    input: &'a str,
    trie: &'a Trie,
    t9: bool,
    chat: bool,
    initials_only: bool,
    allow_tail: bool,
    edges: Vec<Edge<'a>>,
    completions: Vec<(&'a str, f32, &'a str)>,
    start: usize,
}

impl<'a> Search<'a> {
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
                for (word, lexical) in self.trie.readings(child, self.chat).take(take) {
                    self.edges.push(Edge {
                        end,
                        word,
                        lexical,
                        penalty,
                        starts,
                    });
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

pub(super) enum Source<'a> {
    Lexicon,
    Dialogue,
    Remainder(&'a Remainder),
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

impl<'a> Search<'a> {
    fn openings(&self, partial: &[(Edge<'a>, f32)], cuts: &[usize], starts: u64) -> Openings<'a> {
        let mut out = Openings::default();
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
            out.offer(edge.word, edge.end, size, edge.lexical + 0.35 * lift);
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
    // Match exactly one initial per syllable using the general (non-chat)
    // dictionary. This path also covers vowel initials (安 in 安全) and
    // ambiguous digraphs (zh in 之后) without changing normal segmentation.
    fn initial_words(&self, input: &str) -> Vec<(&str, f32)> {
        let mut nodes = vec![0];
        for first in input.bytes() {
            nodes = nodes
                .into_iter()
                .flat_map(|node| self.children(node))
                .filter(|&(_, id)| self.syllables[id as usize].as_bytes()[0] == first)
                .map(|(node, _)| node)
                .take(EXACT_LIMIT)
                .collect();
            if nodes.is_empty() {
                return Vec::new();
            }
        }
        let mut words: Vec<_> = nodes
            .into_iter()
            .flat_map(|node| self.readings(node, false).take(32))
            .take(4096)
            .filter(|(word, _)| word.chars().count() == input.len())
            .collect();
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
        let words = self.initial_words(input);
        let Some(&(_, best)) = words.first() else {
            return words;
        };
        let vowel_initial = input.starts_with(['a', 'e', 'o'])
            && !self.syllables.iter().any(|sy| sy.starts_with(&input[..2]));
        // Only let a dominant direct match replace a generated sentence
        // when neither a full spelling nor context supports that sentence.
        let dominant = plain_initials
            && best >= COMMON_WORD
            && words.get(1).is_none_or(|p| best - p.1 >= 5f32.ln());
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
            if score >= floor {
                promote(choices, word, n, first + 3 * i);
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
    fn supplement(&self, choices: &mut Vec<Choice>, input: &str) {
        let Some(table) = &self.rare else { return };
        let mut required = 0u64;
        let mut position = 0;
        let code = input.strip_suffix('\'').unwrap_or(input);
        let joined;
        let key = if code.contains('\'') {
            for c in code.bytes() {
                if c == b'\'' {
                    required |= 1 << position;
                } else {
                    position += 1;
                }
            }
            joined = code.replace('\'', "");
            &joined
        } else {
            code
        };
        let words: Vec<_> = table
            .lookup(key, false)
            .filter(|&(_, _, mask)| mask & required == required)
            .take(EXACT_LIMIT)
            .map(|(_, word, _)| word)
            .collect();
        append_exact(choices, input.len(), words.iter().copied());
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
            &self.next_words(context),
            Source::Dialogue,
        )
        .0
    }

    pub(super) fn decode(
        &self,
        input: &str,
        context: &str,
        keyboard: Keyboard,
        width: usize,
        predicted: &[(String, f32)],
        source: Source<'_>,
    ) -> (Vec<Choice>, Option<Spelling>) {
        let t9 = keyboard == Keyboard::Nine;
        let desktop = keyboard == Keyboard::Desktop;
        let n = input.len();
        let dialogue = matches!(source, Source::Dialogue)
            && (self.dialogue.is_some() || self.fields.is_some())
            && !crate::review::sensitive(context);
        if n == 0
            || n > LIMIT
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
        // PIN1 supplies an independent beam and reranks up to four paths
        // from this one. Spend less work on the competing character LM
        // only for unambiguous long abbreviations with the model present.
        let aligned = initials_only && self.initials.is_some() && super::initials::accepts(input);
        let width = if aligned {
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
            trie: &self.trie,
            edges: vec![],
            completions: vec![],
            start: 0,
        };
        let mut beams = vec![Vec::new(); n + 1];
        beams[0].push(Path {
            history: hist,
            exact: true,
            ..Path::default()
        });
        let mut partial = Vec::new();
        let mut whole_readings = Vec::new();
        let mut whole_words = Vec::new();
        for start in 0..n {
            if beams[start].is_empty() {
                continue;
            }
            search.start = start;
            search.edges.clear();
            search.visit(0, start, 0, 0.);
            // A word can also be assembled from individual syllables. Keep
            // its lexical evidence before beam pruning removes that path.
            if start == 0 && n >= 3 && dialogue && self.fields.is_some() {
                whole_readings.extend(search.edges.iter().filter(|e| e.end == n).map(|e| e.word));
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
            let cap = if start == 0 { 120 } else { 12 + width };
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
                    let whole_word = desktop && start == 0 && edge.end == n && syllables >= 2;
                    let abbreviated = whole_word && consonants && syllables == n;
                    if whole_word && (edge.penalty == 0. || abbreviated) {
                        whole_words.push(edge.word);
                    }
                    let confidence = if trust > 0. {
                        trust * edge.word_confidence(start, n)
                    } else {
                        0.
                    };
                    let discount = if desktop && syllables == 1 {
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
                    let lexical_weight = weight + (1. - weight) * discount;
                    let mut lexical = lexical_weight * edge.lexical - edge.penalty;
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
                    for (rank, path) in left[start].iter().enumerate() {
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
                        if abbreviated {
                            score += edge.abbreviation_bonus(&self.model, lm, context.is_empty());
                        }
                        let mut deferred_prior = path.deferred_prior;
                        if confidence > 0. {
                            // Limit the LM discount, without amplifying any
                            // personalization, completion or spelling bonuses.
                            let prior =
                                confidence * (0.68 * (edge.lexical - lm - 0.35).max(0.) + 0.25);
                            if defer_prior {
                                deferred_prior += prior;
                            } else {
                                score += prior;
                            }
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
        let mut choices = Vec::new();

        // Decide whether and how strongly to repair the spelling on the
        // untouched beam. A common prefix alone cannot rule out a typo.
        let compare =
            allow_tail && n >= 4 && !beams[n].first().is_some_and(|p| p.prev == 0 && p.exact);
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
            if let (Some(model), Some(spelling)) = (&self.initials, &self.spelling) {
                let prefixes = if desktop && short && !context.is_empty() {
                    predicted
                } else {
                    &[]
                };
                let sentences =
                    model.predict(spelling, &self.model, context, input, &choices, prefixes);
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
        if t9 && context.is_empty() {
            if let Some((keep, sentences)) =
                self.nine
                    .predict(&self.trie, &self.model, input, choices.first())
            {
                let mut pos = keep.min(choices.len());
                for word in sentences {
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
                choices.truncate(RANKED);
            }
        }
        let mut encoded = None;
        if let Some(phrases) = self.dialogue.as_ref().filter(|_| dialogue) {
            let exact = beams[n].first().is_some_and(|p| p.exact);
            encoded = self
                .keys
                .supplement(self, input, context, t9, exact, &mut choices);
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
                if let Some((_, words)) =
                    self.nine
                        .predict(&self.trie, &self.model, &input[..cut], None)
                {
                    for word in words.into_iter().take(2) {
                        add(&mut choices, &word, cut);
                    }
                    break;
                }
            }
        }
        // A cold-start numeric sentence can have no independent lexical
        // path for the remaining digits. Keep the original suffix selectable
        // alongside alternatives derived from the new context.
        let following = match source {
            Source::Remainder(part) if !part.fallback || choices.is_empty() => Some(&part.spelling),
            _ => None,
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
        let alternate = if desktop {
            self.trie.include_initials(
                input,
                &mut choices,
                beams[n].first().is_some_and(|p| p.exact),
                cold,
            )
        } else {
            Vec::new()
        };
        if pair && cold && alternate.is_empty() {
            // For ambiguous pairs reserve at most one early slot for a
            // high-frequency alternative the character model ranked lower.
            for word in whole_words.iter().take(4) {
                if promote(&mut choices, word, n, 4) {
                    break;
                }
            }
        }
        let spelling = mix_prefixes(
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
        self.supplement(&mut choices, input);
        (choices, spelling)
    }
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
