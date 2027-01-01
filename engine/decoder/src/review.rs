//! Privacy gates shared by personal profiles, prediction and reviewed training.
use crate::learning_rules as rules;

pub fn eligible(text: &str) -> bool {
    safe_han(text, rules::MAX_REVIEW_CHARS)
}

// Longer generated predictions still use the same exclusions. The history
// size limit is deliberately independent of the prediction window.
pub fn safe_han(text: &str, max_len: usize) -> bool {
    // Each character in this range occupies exactly three UTF-8 bytes.
    if !(2..=max_len).contains(&(text.len() / 3))
        || !text.chars().all(|c| ('一'..='鿿').contains(&c))
    {
        return false;
    }
    !sensitive(text)
}

// Context can include punctuation and ASCII, while a stored phrase cannot.
// Both paths use the same exclusions.
pub fn sensitive(text: &str) -> bool {
    if text.is_empty() {
        return false;
    }
    // A desktop profile may validate thousands of saved choices at once.
    // Test only exclusions starting at the current character. Keep the same
    // literal substring semantics, including overlapping terms.
    type Exclusions = std::collections::BTreeMap<char, Vec<&'static str>>;
    static EXCLUSIONS: std::sync::OnceLock<Exclusions> = std::sync::OnceLock::new();
    let words = EXCLUSIONS.get_or_init(|| {
        let mut map = Exclusions::new();
        let blocked = rules::EXCLUSIONS.trim();
        for word in blocked.split('|') {
            if let Some(first) = word.chars().next() {
                map.entry(first).or_default().push(word);
            }
        }
        map
    });
    let numerals = rules::NUMERALS;
    let (mut prev, mut repeated, mut digits) = ('\0', 0, 0);
    for (at, c) in text.char_indices() {
        if words
            .get(&c)
            .is_some_and(|terms| terms.iter().any(|w| text[at..].starts_with(w)))
        {
            return true;
        }
        repeated = if c == prev { repeated + 1 } else { 1 };
        digits = if numerals.contains(c) { digits + 1 } else { 0 };
        if repeated >= 3 || digits >= 3 {
            return true;
        }
        prev = c;
    }
    false
}

#[cfg(test)]
mod exclusion_tests {
    #[test]
    fn indexed_exclusions_still_match_substrings_at_character_boundaries() {
        for word in super::rules::EXCLUSIONS.trim().split('|') {
            assert!(!word.is_empty());
            for s in [word.to_owned(), format!("开始{word}"), format!("a{word}🙂")] {
                assert!(super::sensitive(&s), "{s}");
            }
        }
        assert!(super::sensitive("壹二三"));
        assert!(super::sensitive("哈哈哈"));
        assert!(!super::sensitive("哈哈今天几点见"));
    }
}
