//! Align learned pronunciations and dictionary words to physical keystrokes.
//! A partial selection must never consume the start of the next syllable.
use std::borrow::Cow;

// Compare phonetic spellings without changing the learned key, its training
// approval or the number of bytes consumed. Never conflate lu/lv or nu/nv.
pub fn reading_code(raw: &str) -> Cow<'_, str> {
    if !raw.contains('v') {
        return Cow::Borrowed(raw);
    }
    let mut bytes = raw.as_bytes().to_vec();
    for i in 1..bytes.len() {
        if bytes[i] == b'v' && matches!(bytes[i - 1], b'j' | b'q' | b'x' | b'y') {
            bytes[i] = b'u';
        }
    }
    Cow::Owned(String::from_utf8(bytes).expect("ASCII substitution preserves UTF-8"))
}

// A spelling can be complete, an initial (including zh/ch/sh), or a final
// syllable that is still being typed. An apostrophe always closes a syllable.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Part {
    Full,
    Initial,
    Tail,
}

// A personal profile may contain either normalized spelling. Dictionary
// readings are canonical and only accept the common one-way alias.
pub(crate) fn spelled(raw: &str, sound: &str, personal: bool) -> bool {
    raw.starts_with(sound)
        || matches!(
            (sound, raw.get(..3)),
            ("nve", Some("nue")) | ("lve", Some("lue"))
        )
        || personal
            && matches!(
                (sound, raw.get(..3)),
                ("nue", Some("nve")) | ("lue", Some("lve"))
            )
}

#[derive(Clone, Copy)]
enum Policy {
    Personal,
    Dictionary {
        nine: bool,
        vowel: bool,
        prefix: bool,
        tail: bool,
    },
}

fn steps(raw: &str, syllable: &str, policy: Policy, mut visit: impl FnMut(usize, Part)) {
    if raw.is_empty() || syllable.is_empty() || !syllable.is_ascii() {
        return;
    }
    let n = syllable.len();
    let (nine, initial, prefix, tail) = match policy {
        Policy::Personal => (false, true, false, true),
        Policy::Dictionary {
            nine,
            vowel,
            prefix,
            tail,
        } => {
            let c = syllable.as_bytes()[0];
            (
                nine,
                b"bpmfdtnlgkhjqxzcsrwy".contains(&c) || vowel && b"aoe".contains(&c),
                prefix,
                tail,
            )
        }
    };
    let digits;
    let sound = if nine && raw.as_bytes()[0].is_ascii_digit() {
        digits = crate::keys::t9(syllable);
        &digits
    } else if prefix && !nine && raw.as_bytes().get(1) == Some(&b'u') {
        match syllable {
            "lve" => "lue",
            "nve" => "nue",
            _ => syllable,
        }
    } else {
        syllable
    };
    if raw.as_bytes()[0] != sound.as_bytes()[0] {
        return;
    }
    let mut emit = |len: usize, part| {
        let end = raw.as_bytes().get(len);
        visit(
            len + usize::from(end == Some(&b'\'') || nine && end == Some(&b'1')),
            part,
        );
    };
    if spelled(raw, sound, matches!(policy, Policy::Personal)) {
        emit(n, Part::Full);
    } else if tail && raw.len() > 1 && sound.starts_with(raw) {
        emit(raw.len(), Part::Tail);
    }
    if initial && n > 1 {
        emit(1, Part::Initial);
        if n > 2 && matches!(&syllable[..2], "zh" | "ch" | "sh") && raw.starts_with(&sound[..2]) {
            emit(2, Part::Initial);
        }
    }
}

/// Find a minimum-omission spelling for a dictionary entry. When requested,
/// also recover the actual cuts of a mixed/locked composition. Tap-only
/// continuations may terminate on an earlier syllable. Real selections may not.
pub fn dictionary_path(
    raw: &str,
    reading: &[&str],
    nine: bool,
    allow_tail: bool,
    prefix: bool,
    ends: Option<&mut [i32]>,
) -> Option<usize> {
    const MAX: usize = 160;
    let n = raw.len();
    let count = reading.len();
    if !raw.is_ascii()
        || n == 0
        || n > MAX
        || count == 0
        || count > MAX
        || !prefix && n < count
        || n > 7 * count
        || ends.as_ref().is_some_and(|v| v.len() != count || prefix)
    {
        return None;
    }
    let vowel = prefix || ends.is_some();
    // Zero is unreachable, positive values are omissions plus one. Descend
    // by position so a new path cannot visit the current syllable twice.
    let mut reach = [0u8; MAX + 1];
    let mut back = ends.as_ref().map(|_| vec![0u8; count * (n + 1)]);
    reach[0] = 1;
    let mut hi = 0;
    for (k, &syllable) in reading.iter().enumerate() {
        if syllable.is_empty() || syllable.len() > 6 {
            return None;
        }
        let mut next = 0;
        let policy = Policy::Dictionary {
            nine,
            vowel,
            prefix,
            tail: allow_tail && (prefix || k + 1 == count),
        };
        for pos in (k..=hi).rev() {
            let base = std::mem::take(&mut reach[pos]);
            if base == 0 || pos == n {
                continue;
            }
            steps(&raw[pos..], syllable, policy, |len, kind| {
                let end = pos + len;
                let cost = base + u8::from(kind != Part::Full);
                if reach[end] == 0 || cost < reach[end] {
                    reach[end] = cost;
                    if let Some(path) = &mut back {
                        path[k * (n + 1) + end] = len as u8;
                    }
                }
                next = next.max(end);
            });
            if prefix && reach[n] > 0 {
                return Some(usize::from(reach[n]) - 1);
            }
        }
        if next == 0 {
            return None;
        }
        hi = next;
    }
    if reach[n] == 0 {
        return None;
    }
    if let (Some(ends), Some(back)) = (ends, back) {
        let mut end = n;
        for k in (0..count).rev() {
            ends[k] = end as i32;
            end -= usize::from(back[k * (n + 1) + end]);
        }
    }
    Some(usize::from(reach[n]) - 1)
}

/// Keep one best reading per key position. This bounds even a string of
/// polyphones. An unrelated shortcut or typo stays usable at its exact code
/// but must not produce invented abbreviations or guessed syllable cuts.
pub fn align<'a, I>(
    raw: &str,
    word: &str,
    pronunciations: impl Fn(char) -> I,
) -> Option<Vec<String>>
where
    I: IntoIterator<Item = (&'a str, f32)>,
{
    if raw.len() > 64
        || !raw.is_ascii()
        || !word.chars().all(|c| ('一'..='鿿').contains(&c))
        || raw.len() < word.len() / 3
    {
        return None;
    }
    let raw = reading_code(raw);
    let mut previous = vec![(0, 0f32)];
    let mut layers = Vec::new();
    for ch in word.chars() {
        let mut next = vec![None; raw.len() + 1];
        for (syllable, prior) in pronunciations(ch) {
            for &(pos, start) in &previous {
                steps(&raw[pos..], syllable, Policy::Personal, |len, part| {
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
pub enum Hit {
    Full,       // every syllable fully spelled
    Mixed,      // at least one initial, every character represented
    Tail,       // final syllable incomplete
    Complete,   // offer completion, still missing some characters
    Cut(usize), // a leading word, never consume the rest
}

pub fn match_keys(reading: &[String], raw: &str) -> Option<Hit> {
    // Each bit represents one reachable byte boundary, including a possible
    // separator. A desktop composition is at most 64 ASCII keys.
    if raw.is_empty() || raw.len() > 64 || !raw.is_ascii() {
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
            steps(&raw[pos..], syllable, Policy::Personal, |n, part| {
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

// Reviewed phrases supply continuations even when the editor only exposes
// part of the phrase. Match the longest suffix of two to five characters,
// prefer an exact prefix, and never cross an arbitrary word boundary on a
// single-character coincidence. Offsets are validated Han byte boundaries.
pub fn context_cut(word: &str, context: &str, trained: bool) -> Option<usize> {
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dictionary_paths_preserve_manual_cuts_and_locked_digits() {
        let mut ends = [0; 2];
        for (code, nine, expected, first) in [
            ("lu'ci", false, 0, 3),
            ("lu'24", true, 0, 3),
            ("58124", true, 0, 3),
            ("l'ci", false, 1, 2),
            ("58'2", true, 1, 3),
        ] {
            assert_eq!(
                dictionary_path(code, &["lu", "ci"], nine, true, false, Some(&mut ends)),
                Some(expected)
            );
            assert_eq!(ends, [first, code.len() as i32]);
        }
        for code in ["lvci", "lu''ci", "l'uci", "582'4", "飞", ""] {
            assert!(
                dictionary_path(code, &["lu", "ci"], true, true, false, Some(&mut ends)).is_none(),
                "{code}"
            );
        }
        assert_eq!(
            dictionary_path("nue", &["nve"], false, false, false, None),
            Some(0)
        );
        assert_eq!(
            dictionary_path("nve", &["nue"], false, false, false, None),
            None
        );
        assert_eq!(
            dictionary_path("lu", &["lve", "wei"], false, true, true, None),
            Some(1)
        );
        assert_eq!(
            dictionary_path("nu'e", &["nve"], false, false, false, None),
            None
        );
        assert_eq!(
            dictionary_path("za", &["zhang", "an"], false, true, false, None),
            None
        );
        assert_eq!(
            dictionary_path("za", &["zhang", "an"], false, true, false, Some(&mut ends)),
            Some(2)
        );
        assert_eq!(
            dictionary_path(
                "zhang",
                &["zhang", "hang"],
                false,
                true,
                false,
                Some(&mut ends)
            ),
            Some(1)
        );
        assert_eq!(ends, [1, 5]);
    }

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
    fn umlaut_keys_follow_the_phonetic_decoder_without_moving_the_cut() {
        for (standard, variant) in [
            ("juli", "jvli"),
            ("quxiao", "qvxiao"),
            ("xuexi", "xvexi"),
            ("yuqi", "yvqi"),
            ("jun", "jvn"),
            ("quan", "qvan"),
            ("qu'lvyou", "qv'lvyou"),
            ("juanxuyu", "jvanxvyv"),
        ] {
            assert_eq!(reading_code(variant), standard);
            assert_eq!(reading_code(standard), standard);
        }
        for literal in ["lv", "lu", "nv", "nu", "nver", "nu'er", "j'v", "v", "vli"] {
            assert_eq!(reading_code(literal), literal);
        }
        assert_eq!(reading_code("qvv"), "quv");
        let parts = ["ju".to_owned(), "li".to_owned()];
        for (raw, expected) in [
            ("jv'li", Hit::Full),
            ("jvl", Hit::Mixed),
            ("jl", Hit::Mixed),
            ("jvlizi", Hit::Cut(4)),
            ("jv'li'zi", Hit::Cut(6)),
        ] {
            assert_eq!(
                match_keys(&parts, &reading_code(raw)),
                Some(expected),
                "{raw}"
            );
        }
        let parts = ["quan".to_owned(), "xue".to_owned()];
        assert_eq!(match_keys(&parts, &reading_code("qvanxv")), Some(Hit::Tail));
        assert_eq!(match_keys(&parts, &reading_code("q'vanxv")), None);
        assert_eq!(match_keys(&["lv".into()], &reading_code("lu")), None);
        assert_eq!(match_keys(&["nu".into()], &reading_code("nv")), None);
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
}
