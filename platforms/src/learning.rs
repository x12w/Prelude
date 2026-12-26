//! Desktop personalization. Derive pronunciations from the local dictionary
//! and confirmed (code, word) pairs. No second profile, log or training corpus.
use super::{now, Pick, Table};
use crate::scripts;
use shurufa_engine::native::{desktop::Ranking, Choice, Mode, Resources, PAGE};
use std::{
    cmp::Reverse,
    sync::{Arc, Weak},
};

const DAY: u64 = 86400;
const MAX_PERSONAL: usize = 4;

/// Only explicit, adjacent conversions in one editor may create a link.
/// References are weak so an evicted or removed choice cannot be recalled.
#[derive(Clone)]
pub(super) struct Links {
    text: Arc<str>,
    before: Vec<(Weak<str>, u64)>,
}

impl Links {
    pub(super) fn new(text: &str) -> Self {
        Self {
            text: text.into(),
            before: vec![],
        }
    }
    pub(super) fn weak(&self) -> Weak<str> {
        Arc::downgrade(&self.text)
    }
    pub(super) fn observe(&mut self, previous: Weak<str>, now: u64) {
        self.before
            .retain(|(w, _)| w.strong_count() != 0 && !w.ptr_eq(&previous));
        self.before.insert(0, (previous, now));
        self.before.truncate(3);
    }
    fn follows(&self, context: &str, now: u64, window: u64) -> bool {
        let context = context.trim_end_matches(' ');
        self.before.iter().any(|(previous, time)| {
            if now.saturating_sub(*time) >= window {
                return false;
            }
            let Some(word) = previous.upgrade() else {
                return false;
            };
            let Some(before) = context.strip_suffix(&*word) else {
                return false;
            };
            // E.g. a previous selection of "he" must not match "the".
            !word.starts_with(|c: char| c.is_ascii_alphabetic())
                || !before.ends_with(|c: char| c.is_ascii_alphabetic())
        })
    }
}

// A spelling can be complete, an initial (including zh/ch/sh), or a final
// syllable that is still being typed. An apostrophe always closes a syllable.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Part {
    Full,
    Initial,
    Tail,
}

fn steps(raw: &str, syllable: &str, mut visit: impl FnMut(usize, Part)) {
    let letters = raw.split_once('\'').map_or(raw, |p| p.0);
    if letters.is_empty() || letters.as_bytes()[0] != syllable.as_bytes()[0] {
        return;
    }
    let n = syllable.len();
    let mut emit = |size, part| {
        visit(
            size + usize::from(raw.as_bytes().get(size) == Some(&b'\'')),
            part,
        )
    };
    if letters.starts_with(syllable)
        || matches!(
            (syllable, letters.get(..3)),
            ("nve", Some("nue"))
                | ("nue", Some("nve"))
                | ("lve", Some("lue"))
                | ("lue", Some("lve"))
        )
    {
        emit(n, Part::Full);
    } else if letters.len() > 1 && letters.len() == raw.len() && syllable.starts_with(letters) {
        emit(letters.len(), Part::Tail);
    }
    if n > 1 {
        emit(1, Part::Initial);
        if n > 2
            && matches!(&syllable[..2], "zh" | "ch" | "sh")
            && letters.starts_with(&syllable[..2])
        {
            emit(2, Part::Initial);
        }
    }
}

/// Keep one best reading per key position. This bounds even a string of
/// polyphones. An unrelated shortcut or typo stays usable at its exact code
/// but must not produce invented abbreviations or guessed syllable cuts.
fn align(data: &Resources, raw: &str, word: &str) -> Option<Vec<String>> {
    if !word.chars().all(|c| ('一'..='鿿').contains(&c)) || raw.len() < word.len() / 3 {
        return None;
    }
    let mut previous = vec![(0, 0f32)];
    let mut layers = Vec::new();
    for ch in word.chars() {
        let mut next = vec![None; raw.len() + 1];
        for (syllable, prior) in data.pronunciations(ch) {
            for &(pos, start) in &previous {
                steps(&raw[pos..], syllable, |len, part| {
                    let score = start + prior
                        - match part {
                            Part::Full => 0.,
                            Part::Initial => 3.,
                            Part::Tail => 4.,
                        };
                    let cell = &mut next[pos + len];
                    if cell.is_none_or(|(_, _, old)| score > old) {
                        *cell = Some((pos, syllable, score));
                    }
                });
            }
        }
        previous.clear();
        for (i, state) in next.iter().enumerate() {
            if let Some((_, _, score)) = state {
                previous.push((i, *score));
            }
        }
        if previous.is_empty() {
            return None;
        }
        layers.push(next);
    }
    let mut end = raw.len();
    let mut reading = Vec::with_capacity(layers.len());
    for layer in layers.iter().rev() {
        let (previous, syllable, _) = layer[end]?;
        reading.push(syllable.to_owned());
        end = previous;
    }
    reading.reverse();
    Some(reading)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Hit {
    Full,       // every syllable fully spelled
    Mixed,      // at least one initial, every character represented
    Tail,       // final syllable incomplete
    Complete,   // offer completion, still missing some characters
    Cut(usize), // a leading word, never consume the rest
}

fn match_keys(reading: &[String], raw: &str) -> Option<Hit> {
    // Each bit represents one reachable byte boundary, including a possible
    // separator. A desktop composition is at most 64 ASCII keys.
    if raw.is_empty() || raw.len() > 64 {
        return None;
    }
    let bit = 1u128 << raw.len();
    let mut exact = 1u128;
    let mut active = 1u128;
    let mut completion = false;
    let mut tail = false;
    for (i, syllable) in reading.iter().enumerate() {
        let mut next = 0u128;
        let mut full = 0u128;
        while active != 0 {
            let pos = active.trailing_zeros() as usize;
            active &= active - 1;
            steps(&raw[pos..], syllable, |n, part| {
                let end = pos + n;
                if end == raw.len() && i + 1 < reading.len() {
                    // Require at least two explicit syllables. Don't suggest a
                    // whole sentence solely because its first letter matches.
                    completion |= i >= 1 && i + 5 >= reading.len();
                }
                if part == Part::Tail {
                    tail |= i + 1 == reading.len();
                } else {
                    next |= 1u128 << end;
                    if part == Part::Full && exact & (1u128 << pos) != 0 {
                        full |= 1u128 << end;
                    }
                }
            });
        }
        active = next;
        exact = full;
        if active == 0 {
            break;
        }
    }
    if exact & bit != 0 {
        return Some(Hit::Full);
    }
    if active & bit != 0 {
        return Some(Hit::Mixed);
    }
    if tail {
        return Some(Hit::Tail);
    }
    if completion {
        return Some(Hit::Complete);
    }
    // For a partial pick the entire spelling must end at the reported cut.
    // Never eat the first letter of the next syllable to fake a full hit.
    if active != 0 && reading.len() >= 2 {
        let cut = 127 - active.leading_zeros() as usize;
        if exact != 0
            || raw[..cut].ends_with('\'')
            || !raw[cut..].starts_with(['a', 'o', 'e', 'i', 'u', 'v'])
        {
            return Some(Hit::Cut(cut));
        }
    }
    None
}

#[derive(Clone)]
struct Suggestion {
    text: String,
    span: usize,
    slot: usize,
    priority: (u8, u16, u64, usize, u64, u64),
}

struct Results<'a> {
    context: &'a str,
    best: Vec<Suggestion>,
    now: u64,
    recent: u64,
    newest: (u64, usize),
}

impl Results<'_> {
    fn add(&mut self, p: &Pick, text: &str, span: usize, slot: usize, confidence: u8) {
        let age = self.now.saturating_sub(p.last);
        let recent = age < self.recent;
        // Keep the user's time-window preference. Outside that window discount
        // counts by age, then demote isolated choices instead of permanently
        // converting an accidental pick into an override.
        let strength = u64::from(p.count) * 30 / (1 + age / DAY);
        let slot = if !recent && strength == 0 && !p.trusted() {
            slot.max(3)
        } else {
            slot
        };
        let related = confidence >= 3
            && !self.context.is_empty()
            && p.links.as_deref().is_some_and(|links| {
                &*links.text == text && links.follows(self.context, self.now, self.recent)
            });
        let (slot, confidence) = if related { (0, 7) } else { (slot, confidence) };
        let priority = (
            confidence,
            p.boost(age, self.recent, self.newest),
            if recent { p.last } else { 0 },
            if recent { p.order } else { 0 },
            strength,
            p.last,
        );
        let key = (slot, Reverse(priority));
        if let Some(i) = self.best.iter().position(|s| s.text == text) {
            if key >= (self.best[i].slot, Reverse(self.best[i].priority)) {
                return;
            }
            self.best.remove(i);
        }
        let index = self
            .best
            .partition_point(|s| (s.slot, Reverse(s.priority)) <= key);
        if index < MAX_PERSONAL {
            self.best.insert(
                index,
                Suggestion {
                    text: text.into(),
                    span,
                    slot,
                    priority,
                },
            );
            self.best.truncate(MAX_PERSONAL);
        }
    }

    fn apply(self, out: &mut Vec<Choice>) {
        let mut next = 0;
        for s in self.best {
            let rank = s.slot.max(next);
            // Preserve dictionary hints, the best display position, and the
            // full key span. A prefix offer must never shorten a conversion.
            let choice = if let Some(i) = out.iter().position(|v| v.text == s.text) {
                if out[i].consumed > s.span {
                    continue;
                }
                out[i].consumed = s.span;
                if i <= rank {
                    next = next.max(i + 1);
                    continue;
                }
                out.remove(i)
            } else {
                Choice {
                    text: s.text,
                    consumed: s.span,
                    hint: String::new(),
                }
            };
            let at = rank.min(out.len());
            out.insert(at, choice);
            next = at + 1;
        }
    }
}

// An approved full spelling is evidence for the word, not every short
// alias. A confirmed non-first choice carries more information than
// accepting the default. Repetition, an immediate correction and a direct
// selection of the abbreviation all bypass this guard.
fn protect_winner(data: &Resources, top: &Choice, word: &str, keys: usize, pick: &Pick) -> bool {
    let short = word.len() == 6;
    if short && !pick.trusted() {
        return true;
    }
    if top.text == word || top.consumed != keys {
        return false;
    }
    if keys == word.len() / 3
        && top.text.len() == word.len()
        && top.text.starts_with(&word[..word.len() - 3])
    {
        return true;
    }
    if !short || !top.text.chars().all(|c| ('一'..='鿿').contains(&c)) {
        return false;
    }
    if top.text.len() != word.len() {
        return top.text.len() > word.len();
    }
    let prior = data.text_prior(&top.text);
    // Preserve very common defaults. With explicit corrective evidence,
    // allow up to two orders of magnitude of personal preference.
    prior >= -10.0
        && (!pick.corrected || prior - data.text_prior(word) >= 2.0 * std::f32::consts::LN_10)
}

impl Table {
    pub(crate) fn predict(&self, q: &Ranking<'_>, hours: u64, out: &mut Vec<Choice>) {
        let raw = q.raw;
        if self.rows.is_empty() || raw.is_empty() || !raw.is_ascii() || raw.len() > 64 {
            return;
        }
        let mode = q.mode;
        let pinyin = mode == Mode::Pinyin;
        let mut hits = Results {
            context: q.context,
            best: Vec::new(),
            now: now(),
            recent: hours * 3600,
            newest: self.latest(mode),
        };
        let mut left = Vec::new();
        if pinyin && raw.len() >= 4 {
            // Join only an already decoded prefix with a verified personal
            // suffix. Avoid another Transformer pass or a second beam search.
            for c in out.iter().take(12) {
                if c.consumed > 0
                    && c.consumed + 2 <= raw.len()
                    && c.hint.is_empty()
                    && c.text.chars().all(|ch| ('一'..='鿿').contains(&ch))
                    && !left.iter().any(|&(end, _)| end == c.consumed)
                {
                    left.push((c.consumed, c.text.as_str()));
                    if left.len() == 3 {
                        break;
                    }
                }
            }
        }
        let mut single = None;
        let folded = if mode.foreign() {
            scripts::key(mode.code(), raw)
        } else {
            String::new()
        };
        let first = raw.as_bytes()[0];
        let start = (mode.code(), String::new(), String::new());
        for ((lang, key, word), p) in self.rows.range(start..) {
            if *lang != mode.code() {
                break;
            }
            if !self.permits(mode, word, p) || (pinyin && q.remainder && word.is_ascii()) {
                continue;
            }
            if key == raw {
                if (!q.append_only || word.len() > raw.len() && word.starts_with(raw))
                    && !(mode == Mode::Wubi
                        && raw.len() == 4
                        && !out.iter().any(|c| c.text == *word))
                {
                    hits.add(p, word, raw.len(), 0, 5);
                }
                continue;
            }
            if !pinyin {
                alternative(q, &folded, key, word, p, &mut hits);
                continue;
            }
            let same = key.as_bytes()[0] == first;
            let trusted = p.trusted();
            if word.len() < 6 {
                // A repeatedly confirmed or reviewed character can get a
                // shortcut. Never override an entire syllable or its winner.
                if same
                    && (trusted || p.count > 1)
                    && key.starts_with(raw)
                    && !q.data.is_syllable(raw)
                    && p.reading
                        .get_or_init(|| align(q.data, key, word))
                        .as_ref()
                        .is_some_and(|parts| parts.len() == 1 && parts[0].starts_with(raw))
                {
                    hits.add(p, word, raw.len(), 2, 2);
                }
                continue;
            }
            if raw.len() < 2 && q.context.is_empty() {
                continue;
            }
            let context = if !q.context.is_empty() {
                // Only match text that is already part of a confirmed record.
                // Never copy arbitrary editor context into a selection entry.
                context_cut(word, q.context, trusted)
            } else {
                None
            };
            if !same
                && context.is_none()
                && !left
                    .iter()
                    .any(|&(end, _)| raw.as_bytes()[end] == key.as_bytes()[0])
            {
                continue;
            }
            let Some(parts) = p.reading.get_or_init(|| align(q.data, key, word)) else {
                continue;
            };
            if parts.len() < 2 {
                continue;
            }
            // Two initials collide often. A single full-spelling correction
            // can win the *next* lookup, but after that require repetition.
            // Direct picks of this exact abbreviation are handled above.
            let reinforced = p.count > 1
                || ((p.last, p.order) == hits.newest
                    && hits.now.saturating_sub(p.last) < hits.recent.min(900));
            if same && raw.len() >= 2 {
                let guard = || q.data.is_syllable(raw) || matches!(raw, "zh" | "ch" | "sh");
                match match_keys(parts, raw) {
                    Some(Hit::Full) => hits.add(p, word, raw.len(), 0, 4),
                    Some(Hit::Mixed) => {
                        let ambiguous = *single.get_or_insert_with(guard);
                        let slot = if ambiguous {
                            2
                        } else if !reinforced
                            && out
                                .first()
                                .is_some_and(|top| protect_winner(q.data, top, word, raw.len(), p))
                        {
                            // One full spelling should not steal a highly
                            // ambiguous tail (e.g. 看不到 / 看不懂) forever.
                            1
                        } else {
                            0
                        };
                        hits.add(p, word, raw.len(), slot, 3);
                    }
                    Some(Hit::Tail) if raw.len() >= 3 => hits.add(p, word, raw.len(), 1, 2),
                    Some(Hit::Complete) if raw.len() >= 3 => {
                        let slot = if reinforced
                            || (key.starts_with(raw)
                                && parts
                                    .iter()
                                    .take(parts.len() - 1)
                                    .map(String::len)
                                    .sum::<usize>()
                                    == raw.len())
                        {
                            3
                        } else {
                            // A speculative completion of a one-off choice
                            // should not displace a full match on page one.
                            PAGE
                        };
                        hits.add(p, word, raw.len(), slot, 1)
                    }
                    Some(Hit::Cut(end)) if !*single.get_or_insert_with(guard) => {
                        let slot = if (end == parts.len() || end * 2 <= raw.len()) && !reinforced {
                            PAGE
                        } else {
                            2
                        };
                        hits.add(p, word, end, slot, 2)
                    }
                    _ => (),
                }
            }
            if let Some(at) = context {
                let tail = &parts[at / 3..];
                match match_keys(tail, raw) {
                    Some(Hit::Full | Hit::Mixed) if raw.len() >= 2 || at >= 6 => hits.add(
                        p,
                        &word[at..],
                        raw.len(),
                        if at >= 6 && raw.len() >= 2 { 0 } else { 1 },
                        6,
                    ),
                    Some(Hit::Tail) if raw.len() >= 2 => hits.add(p, &word[at..], raw.len(), 2, 2),
                    _ => (),
                }
            }
            for &(cut, prefix) in &left {
                if raw.as_bytes()[cut] != key.as_bytes()[0] {
                    continue;
                }
                // Joining two guessed abbreviations creates implausible
                // phrases. Only attach a verified or reinforced suffix.
                let suffix = &raw[cut..];
                let hit = match_keys(parts, suffix);
                if hit == Some(Hit::Full)
                    || (hit == Some(Hit::Mixed) && reinforced && suffix.len() > parts.len())
                {
                    let mut text = prefix.to_owned();
                    text.push_str(word);
                    hits.add(p, &text, raw.len(), 2, 1);
                    break;
                }
            }
        }
        hits.apply(out)
    }
}

// Reviewed phrases supply continuations even when the editor only exposes
// part of the phrase. Match the longest suffix of two to five characters,
// prefer an exact prefix, and never cross an arbitrary word boundary on a
// single-character coincidence. Offsets are validated Han byte boundaries.
fn context_cut(word: &str, context: &str, trained: bool) -> Option<usize> {
    let exact = word
        .char_indices()
        .rev()
        .find(|&(at, _)| at > 0 && context.ends_with(&word[..at]))
        .map(|(at, _)| at);
    if !trained || exact.is_some() || !word.chars().all(|c| ('一'..='鿿').contains(&c)) {
        return exact;
    }
    for n in (2..=5).rev() {
        let len = n * 3;
        if word.len() <= len || context.len() < len {
            continue;
        }
        for at in (len..word.len()).step_by(3).rev() {
            if context.ends_with(&word[at - len..at]) {
                return Some(at);
            }
        }
    }
    None
}

fn alternative(
    q: &Ranking<'_>,
    folded: &str,
    code: &str,
    word: &str,
    p: &Pick,
    hits: &mut Results<'_>,
) {
    let raw = q.raw;
    if raw.len() < 2 {
        return;
    }
    let matches = match q.mode {
        Mode::EnglishPredict => {
            word.len() > raw.len()
                && word.starts_with(raw)
                && word.is_ascii()
                && word
                    .bytes()
                    .all(|b| b.is_ascii_alphabetic() || b == b'\'' || b == b'-')
        }
        Mode::Wubi => raw.len() < 4 && code.starts_with(raw),
        Mode::Korean => {
            code.starts_with(raw)
                || p.folded
                    .get_or_init(|| scripts::initials(word))
                    .starts_with(raw)
        }
        m if m.foreign() => {
            if code.starts_with(raw) {
                true
            } else {
                // Preserve case boundaries, including accented proper names.
                !folded.is_empty()
                    && word.starts_with(char::is_uppercase) == raw.starts_with(char::is_uppercase)
                    && p.folded
                        .get_or_init(|| scripts::fold(m.code(), word))
                        .starts_with(folded)
            }
        }
        _ => false,
    };
    if matches {
        hits.add(
            p,
            word,
            raw.len(),
            if p.trusted() || p.count >= 2 || raw.len() >= 3 {
                1
            } else {
                2
            },
            3,
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn syllables_keep_boundaries_for_mixed_spelling_and_partial_picks() {
        let words = ["jia".to_owned(), "gou".to_owned()];
        for q in ["jiagou", "jia'gou", "jia'gou'"] {
            assert_eq!(match_keys(&words, q), Some(Hit::Full), "{q}");
        }
        for q in ["jg", "j'g", "jiag", "jgou", "j'gou"] {
            assert_eq!(match_keys(&words, q), Some(Hit::Mixed), "{q}");
        }
        assert_eq!(match_keys(&words, "jiago"), Some(Hit::Tail));
        assert_eq!(match_keys(&words, "jiagoudan"), Some(Hit::Cut(6)));
        assert_eq!(match_keys(&words, "jia'gou'dan"), Some(Hit::Cut(8)));
        assert_eq!(match_keys(&words, "jgd"), Some(Hit::Cut(2)));
        for q in [
            "", "j", "jia", "ji'agu", "jiagu", "jiagong", "jiago'u", "j'iagou",
        ] {
            assert_eq!(match_keys(&words, q), None, "{q}");
        }
        assert_eq!(match_keys(&words, &"j".repeat(65)), None);
        let sentence = ["jia".to_owned(), "gou".to_owned(), "dan".to_owned()];
        assert_eq!(match_keys(&sentence, "jiagou"), Some(Hit::Complete));
        assert_eq!(match_keys(&sentence, "jiagoud"), Some(Hit::Mixed));
        assert_eq!(match_keys(&sentence, "j"), None);
        let retroflex = ["zhong".into(), "chang".into(), "shi".into()];
        for q in ["zcs", "zhchsh", "zhongchsh", "zh'ch'shi"] {
            assert_eq!(match_keys(&retroflex, q), Some(Hit::Mixed), "{q}");
        }
        assert_eq!(
            match_keys(&["nve".into(), "lve".into()], "nuelue"),
            Some(Hit::Full)
        );
        assert_eq!(
            match_keys(&["nue".into(), "lue".into()], "nvelve"),
            Some(Hit::Full)
        );
    }

    #[test]
    fn reviewed_context_uses_only_boundaries_inside_the_confirmed_phrase() {
        let word = "我要加购单";
        assert_eq!(context_cut(word, "现在我要", false), Some(6));
        assert_eq!(context_cut(word, "看看加购", false), None);
        assert_eq!(context_cut(word, "看看加购", true), Some(12));
        assert_eq!(context_cut(word, "购", true), None);
        assert_eq!(context_cut(word, "购物", true), None);
        assert_eq!(context_cut("apple", "ap", true), Some(2));
    }

    #[test]
    fn context_requires_a_live_choice_and_an_unexpired_window() {
        let previous = Links::new("购物");
        let english = Links::new("he");
        let mut links = Links::new("加购");
        links.observe(previous.weak(), 10);
        links.observe(english.weak(), 12);
        assert!(links.follows("线上购物", 19, 10));
        assert!(!links.follows("线上购物", 20, 10));
        assert!(!links.follows("线上购物", 10, 0));
        assert!(!links.follows("购物了", 11, 10));
        assert!(links.follows("he ", 13, 10));
        assert!(!links.follows("the ", 13, 10));
        drop(previous);
        assert!(!links.follows("线上购物", 19, 10));
    }

    #[test]
    fn recency_frequency_and_deduplication_respect_the_base_span() {
        let pick = |count, age, order| Pick {
            count,
            last: 90 * DAY - age,
            order,
            ..Default::default()
        };
        let choice = |text: &str, consumed| Choice {
            text: text.into(),
            consumed,
            hint: "注音".into(),
        };
        for (window, top) in [(0, "甲"), (3600, "乙")] {
            let mut results = Results {
                best: vec![],
                now: 90 * DAY,
                recent: window,
                newest: (0, 0),
                context: "",
            };
            results.add(&pick(20, 8, 2), "甲", 5, 0, 5);
            results.add(&pick(1, 4, 3), "乙", 5, 0, 5);
            results.add(&pick(1, 0, 4), "乙", 2, 2, 2);
            results.add(&pick(1, 50 * DAY, 1), "丙", 5, 0, 5);
            let mut row = vec![
                choice("丁", 5),
                choice("乙", 2),
                choice("甲", 5),
                choice("戊", 5),
            ];
            results.apply(&mut row);
            assert_eq!(row[0].text, top);
            assert_eq!(row[2].text, "丁");
            assert_eq!(row[3].text, "丙");
            assert_eq!(row.iter().filter(|v| v.text == "乙").count(), 1);
            assert_eq!(row[0].consumed, 5);
            assert_eq!(row[0].hint, "注音");
            let mut partial = Results {
                best: vec![],
                now: 90 * DAY,
                recent: window,
                newest: (0, 0),
                context: "",
            };
            partial.add(&pick(2, 0, 5), "丁", 2, 0, 2);
            partial.apply(&mut row);
            assert_eq!(row[2].text, "丁");
            assert_eq!(row[2].consumed, 5);
        }
    }
}
