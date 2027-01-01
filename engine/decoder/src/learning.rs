//! Stateless learning rules. Callers own consent, durable records and undo.
//! No query changes a count or joins unrelated entries in the history.
use crate::review;

pub use crate::learning_rules::{HALF_LIFE_DAYS, MAX_REVIEW_CHARS, NUMERALS, REVIEW_LIMIT};
pub const MONTH_SECONDS: u64 = HALF_LIFE_DAYS as u64 * 86_400;

pub fn decayed(count: f64, age: u64, half_life: f64) -> f64 {
    count * 0.5f64.powf(age as f64 / half_life)
}

/// Smooth a confirmed aggregate for the portable desktop profile. Reserve
/// zero for approved records which have not been trained yet.
pub fn selection_weight(count: u32, age_seconds: u64) -> u16 {
    let units = (1.0 + f64::from(count)).log2() * 256.0;
    decayed(units, age_seconds, MONTH_SECONDS as f64)
        .round()
        .clamp(1., 8192.) as u16
}

/// Interpolate the user, preceding word and scene distributions with the
/// sentence score. The host can cap this gain for corrections and partial keys.
pub fn gain(lm: f64, evidence: [(f64, f64); 3], weights: [f64; 3], half: f64) -> f64 {
    let mut mixed = 0.0;
    let mut rest = 1.0;
    for ((p, n), weight) in evidence.into_iter().zip(weights) {
        let lambda = weight * n / (n + half);
        mixed += lambda * p;
        rest -= lambda;
    }
    (rest * lm.exp() + mixed).ln() - lm
}

/// Evidence inside an ambiguous keypad path is weaker than an explicit
/// conversion. Never discount a transition the user actually selected.
#[derive(Clone, Copy, Debug)]
pub struct Selection {
    pub cap_per_use: f64,
    pub ambiguous_digit: bool,
    pub unresolved_tail: bool,
}

impl Selection {
    pub fn gain(self, lm: f64, evidence: [(f64, f64); 3], weights: [f64; 3], half: f64) -> f64 {
        let isolated = evidence[1].0 == 0.;
        let mut used = evidence[0].0 * evidence[0].1;
        // Only discount the first isolated use, not repeated selections.
        if self.ambiguous_digit && !self.unresolved_tail && isolated {
            used -= 0.7 * used.min(1.);
        }
        let value = gain(lm, evidence, weights, half).min(self.cap_per_use * used);
        if self.unresolved_tail && isolated && value > 0. {
            (0.12 * value).min(0.32)
        } else {
            value
        }
    }
}

pub fn valid_reading(text: &str, reading: &str) -> bool {
    use std::{collections::HashSet, sync::OnceLock};
    static SYLLABLES: OnceLock<HashSet<&str>> = OnceLock::new();
    let syllables = SYLLABLES.get_or_init(|| {
        crate::learning_rules::SYLLABLES
            .split_ascii_whitespace()
            .collect()
    });
    let parts = reading.split([' ', '/']);
    parts.clone().count() == text.chars().count()
        && parts.into_iter().all(|s| syllables.contains(s))
}

/// End positions are measured in Han characters. A space separates syllables
/// within a word, a slash separates two selections. Without a known reading
/// only offer short continuations, never a made-up phonetic entry.
pub fn boundaries(reading: &str) -> impl Iterator<Item = (usize, usize, &str)> {
    reading
        .split('/')
        .filter(|s| !s.is_empty())
        .scan(0, |at, chunk| {
            let start = *at;
            *at += chunk.split(' ').count();
            Some((start, *at, chunk))
        })
}

pub fn continuations<'a>(
    text: &'a str,
    reading: &'a str,
) -> impl Iterator<Item = (&'a str, &'a str)> {
    // Callers have already checked review::eligible, so each scalar has
    // exactly three UTF-8 bytes. Never span a chosen word boundary.
    let valid = text.chars().all(|c| ('一'..='鿿').contains(&c));
    let mut words = boundaries(reading).peekable();
    (1..if valid { text.len() / 3 } else { 0 }).map(move |pos| {
        while words.peek().is_some_and(|&(_, end, _)| end <= pos) {
            words.next();
        }
        let end = words
            .peek()
            .map_or(pos + 2, |&(_, end, _)| end)
            .min(text.len() / 3);
        (&text[..pos * 3], &text[pos * 3..end * 3])
    })
}

#[derive(Debug, PartialEq)]
pub enum Example<'a> {
    Phrase(&'a str, &'a str, u16),
    Next(&'a str, &'a str, u16),
}

fn units(now: u64, approved: u64) -> u16 {
    if approved == 0 {
        return 0;
    }
    decayed(
        64.,
        now.saturating_sub(approved),
        (MONTH_SECONDS * 1000) as f64,
    )
    .round() as u16
}

/// Generate examples for one approved immutable row. A preceding row is
/// supplied only for an explicit adjacency which has survived edits and undo.
/// Timestamps are in milliseconds, as in the H/R profile file.
pub fn examples<'a>(
    text: &'a str,
    reading: &'a str,
    approved: u64,
    previous: Option<(&'a str, u64)>,
    now: u64,
    mut emit: impl FnMut(Example<'a>),
) {
    use Example::*;
    let count = units(now, approved);
    if count == 0 || !review::eligible(text) || now == 0 {
        return;
    }
    let reading = if valid_reading(text, reading) {
        reading
    } else {
        ""
    };
    let length = text.len() / 3;
    if length <= 8 && !reading.is_empty() {
        emit(Phrase(text, reading, count));
    }
    let mut link = |before: &'a str, after: &'a str, n: u16, all: bool| {
        if after.len() > 24 || n == 0 {
            return;
        }
        let max = (before.len() / 3).min(5);
        for len in (if all { 1 } else { max })..=max {
            emit(Next(&before[before.len() - len * 3..], after, n));
        }
    };
    if let Some((prev, at)) = previous.filter(|(s, _)| review::eligible(s)) {
        let end = boundaries(reading)
            .next()
            .map_or(length.min(4), |(_, end, _)| end);
        link(prev, &text[..end * 3], count.min(units(now, at)), true);
    }
    for (before, after) in continuations(text, reading) {
        link(before, after, count, !reading.is_empty());
    }
    for (start, end, chunk) in boundaries(reading) {
        let word = &text[start * 3..end * 3];
        if (2..=8).contains(&(end - start)) && end - start < length && count >= 8 {
            emit(Phrase(word, chunk, count / 8));
        }
        if start == 0 && end <= 4 {
            emit(Next("*", word, count));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use Example::*;

    #[test]
    fn evidence_does_not_promote_an_unconfirmed_digit_or_missing_tail() {
        let mut choice = Selection {
            cap_per_use: 1.,
            ambiguous_digit: false,
            unresolved_tail: false,
        };
        let mut counts = [(1., 1.), (0., 0.), (0., 0.)];
        let delta = |s: Selection, c| s.gain(-15., c, [0.15, 0.35, 0.1], 20.);
        assert_eq!(delta(choice, counts), 1.);
        choice.ambiguous_digit = true;
        assert!((delta(choice, counts) - 0.3).abs() < 1e-12);
        counts[0].1 = 2.;
        assert_eq!(delta(choice, counts), 1.3);
        choice.unresolved_tail = true;
        assert_eq!(delta(choice, counts), 0.24);
        counts[0].1 = 5.;
        assert_eq!(delta(choice, counts), 0.32);
        counts[1] = (1., 1.);
        assert_eq!(delta(choice, counts), 5.);
    }

    #[test]
    fn authorization_and_actual_boundaries_control_training() {
        let at = 1 + MONTH_SECONDS * 1000;
        let mut rows = vec![];
        examples(
            "今天开会",
            "jin tian/kai hui",
            at,
            Some(("明天", 1)),
            at,
            |e| rows.push(e),
        );
        assert!(rows.contains(&Phrase("今天开会", "jin tian/kai hui", 64)));
        assert!(rows.contains(&Phrase("开会", "kai hui", 8)));
        assert!(rows.contains(&Next("明天", "今天", 32)));
        assert!(rows.contains(&Next("今天", "开会", 64)));
        assert!(rows.contains(&Next("*", "今天", 64)));
        assert!(!rows.iter().any(|e| matches!(e, Next(_, "天开", _))));
        for (word, approved) in [
            ("今天", 0),
            ("我的密码", at),
            ("哈哈哈", at),
            ("订单123", at),
        ] {
            examples(word, "", approved, None, at, |_| panic!("unauthorized"));
        }
    }

    #[test]
    fn unknown_readings_and_expired_neighbors_do_not_create_phrases() {
        examples(
            "开始工作",
            "kai shi/bad",
            1,
            Some(("今天", 0)),
            1,
            |event| {
                assert!(matches!(event, Next("开" | "开始" | "开始工", _, 64)));
            },
        );
        assert_eq!(units(2, 3), 64);
        assert_eq!(units(1 + 8 * MONTH_SECONDS * 1000, 1), 0);
        assert_eq!(gain(-4., [(0., 0.); 3], [0.2; 3], 20.), 0.);
        assert_eq!(selection_weight(3, 0), 512);
        assert_eq!(selection_weight(3, MONTH_SECONDS), 256);
    }
}
