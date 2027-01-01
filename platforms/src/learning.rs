//! Desktop personalization. Derive pronunciations from the local dictionary
//! and confirmed (code, word) pairs. No second profile, log or training corpus.
use super::{now, Pick, Table};
use crate::scripts;
use shurufa_engine::native::{desktop::Ranking, Choice, Mode, Resources, PAGE};
use shurufa_engine::spelling::{align, context_cut, match_keys, reading_code, Hit};
use std::{
    borrow::Cow,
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
    pub(crate) fn predict(&mut self, q: &Ranking<'_>, hours: u64, out: &mut Vec<Choice>) {
        let raw = q.raw;
        if self.rows.is_empty() || raw.is_empty() || !raw.is_ascii() || raw.len() > 64 {
            return;
        }
        let mode = q.mode;
        let pinyin = mode == Mode::Pinyin;
        if pinyin && self.readings.as_ref() != Some(q.data.dictionary_id()) {
            // Invalidate negative lookups too when a pack adds a word.
            for pick in self.rows.values_mut() {
                pick.reading.take();
            }
            self.readings = Some(q.data.dictionary_id().clone());
        }
        // Only the literal keys earn the exact-code bonus, even if both
        // spellings have separate records for different homophones.
        let spelling = if pinyin {
            reading_code(raw)
        } else {
            Cow::Borrowed(raw)
        };
        let raw = spelling.as_ref();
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
            if key == q.raw {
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
            let reading = || {
                p.reading
                    .get_or_init(|| align(key, word, |ch| q.data.pronunciations(ch)))
                    .as_deref()
            };
            let prefix = || key.get(..raw.len()).is_some_and(|s| reading_code(s) == raw);
            if word.len() < 6 {
                // A single character must be a confirmed complete reading on
                // both sides. A shortcut or a typo stays exact-key only.
                if same
                    && key.len() == raw.len()
                    && (key.contains('v') || q.raw.contains('v'))
                    && reading().is_some_and(|parts| {
                        parts.len() == 1
                            && match_keys(parts, raw) == Some(Hit::Full)
                            && match_keys(parts, &reading_code(key)) == Some(Hit::Full)
                    })
                {
                    hits.add(p, word, raw.len(), 0, 4);
                    continue;
                }
                // A repeatedly confirmed or reviewed character can get a
                // shortcut. Never override an entire syllable or its winner.
                if same
                    && (trusted || p.count > 1)
                    && prefix()
                    && !q.data.is_syllable(raw)
                    && reading().is_some_and(|parts| parts.len() == 1 && parts[0].starts_with(raw))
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
            let Some(parts) = reading() else {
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
                            || (prefix()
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
    fn existing_v_records_match_real_readings_without_rewriting_history() {
        let Some(dir) = std::env::var_os("PRELUDE_TEST_ASSETS") else {
            return;
        };
        let data = Resources::load(std::path::Path::new(&dir)).unwrap();
        let suggest = |table: &mut Table, raw| {
            let input = Ranking {
                data: &data,
                mode: Mode::Pinyin,
                raw,
                context: "",
                remainder: false,
                append_only: false,
            };
            let mut out = vec![];
            table.predict(&input, 24, &mut out);
            out.into_iter()
                .map(|c| (c.text, c.consumed))
                .collect::<Vec<_>>()
        };
        for (code, word, variants, reject) in [
            (
                "jvli",
                "举例",
                &["juli", "jv'li", "jli", "jl", "jvl"][..],
                "j'vli",
            ),
            ("quanli", "权力", &["qvanli", "qvanl", "ql"], "q'vanli"),
            ("xvyao", "须要", &["xuyao", "xuy", "xy"], "x'vyao"),
            ("yv", "鱼", &["yu"], "you"),
            ("lvyou", "驴友", &["lvyou"], "luyou"),
            ("nu", "怒", &["nu"], "nv"),
        ] {
            let mut table = Table::default();
            let row = format!("pinyin\t{code}\t{word}\t1\t{}\n", now());
            table.parse(&row, true).unwrap();
            for &keys in variants {
                assert_eq!(
                    suggest(&mut table, keys),
                    vec![(word.to_owned(), keys.len())],
                    "{keys}"
                );
            }
            assert!(suggest(&mut table, reject).is_empty(), "{reject}");
            assert_eq!(table.lines(), row);
            table.configure(true, false);
            assert!(suggest(&mut table, variants[0]).is_empty());
        }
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
