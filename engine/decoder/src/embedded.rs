//! Search for one homophone inside an otherwise unchanged sentence.
//! Only original lexical boundaries are eligible. The host supplies a score
//! delta or rejects a replacement, without exposing its lattice or model.
use super::{Compound, ExactWords};

/// Verify a complete syllable mask and a path of consecutive whole words.
/// Offsets are ASCII key indices. Edge widths count Han characters.
fn aligned_offsets(word: &str, code: &str, starts: u64, edges: &[u8]) -> Option<[usize; 15]> {
    let len = starts.count_ones() as usize;
    if !(4..=14).contains(&len)
        || !(8..=48).contains(&code.len())
        || !code.bytes().all(|b| b.is_ascii_lowercase())
        || starts >> code.len() != 0
        || starts & 1 == 0
        || word.len() != 3 * len
        || !word.chars().all(|c| ('一'..='鿿').contains(&c))
        || edges.len() != len + 1
        || edges[len] != 1
    {
        return None;
    }
    let mut at = 0;
    let mut offsets = [0; 15];
    let mut mask = starts;
    for i in 0..len {
        if i == at {
            if edges[i] == 0 {
                return None;
            }
            at += usize::from(edges[i]);
        } else if edges[i] != 0 {
            return None;
        }
        offsets[i] = mask.trailing_zeros() as usize;
        mask &= mask - 1;
    }
    offsets[len] = code.len();
    (at == len).then_some(offsets)
}

impl ExactWords {
    /// The result includes the syllable at which to split the reading.
    /// The callback receives the proposed text and the replaced [i, j) span.
    /// Non-finite deltas veto an offer. A model error aborts the whole query.
    pub fn embedded<E>(
        &self,
        word: &str,
        code: &str,
        starts: u64,
        edges: &[u8],
        mut score_change: impl FnMut(&str, usize, usize) -> Result<f64, E>,
    ) -> Result<Option<(Compound, usize)>, E> {
        let Some(offsets) = aligned_offsets(word, code, starts, edges) else {
            return Ok(None);
        };
        let len = starts.count_ones() as usize;
        let mut high = 0;
        let mut runner = 0;
        let mut best = String::new();
        let mut cut = 0;
        let mut budget = 24;
        'spans: for width in 3..len.min(7) {
            for i in 0..=len - width {
                let j = i + width;
                if edges[i] == 0 || edges[j] == 0 || usize::from(edges[i]) >= width {
                    continue;
                }
                if budget == 0 {
                    break 'spans;
                }
                budget -= 1;
                let hits = self.lookup(&code[offsets[i]..offsets[j]], false);
                let before = &word[3 * i..3 * j];
                if hits.is_empty() || hits.iter().any(|h| h.text == before) {
                    continue;
                }
                let singles = edges[i..j].iter().filter(|&&k| k == 1).count().min(2);
                let longest = usize::from(edges[i..j].iter().copied().max().unwrap_or(1));
                let common = 20
                    + 12 * (width as i32 - 3)
                    + 4 * singles as i32
                    + 12 * (width - longest >= 2) as i32
                    + 5 * (i == 0 || j == len) as i32;
                let aligned = (starts & ((1u64 << offsets[j]) - 1)) >> offsets[i];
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
                    let delta = score_change(&joined, i, j)?;
                    if !delta.is_finite() {
                        continue;
                    }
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
                        cut = if i == 0 { j } else { i };
                        high = score;
                    } else if joined != best {
                        runner = runner.max(score);
                    }
                }
            }
        }
        if high < 25 {
            return Ok(None);
        }
        Ok(Some((
            Compound {
                records: [0; 2],
                technical: (62..94).contains(&high)
                    && high - runner >= 12
                    && self.technical_pair(word, &best, true),
                text: best,
                starts,
                confirmed: high >= 94 && high - runner >= 18,
                topical: high >= 40,
                references: 0,
                score: high,
            },
            cut,
        )))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn reject_broken_lexical_paths_before_any_lookup() {
        let path = |code: &str, mask, edges: &[u8]| aligned_offsets("今天出门", code, mask, edges);
        let keys = "jintianchumen";
        let mask = 1 | (1 << 3) | (1 << 7) | (1 << 10);
        let edges = [2, 0, 2, 0, 1];
        assert_eq!(path(keys, mask, &edges).unwrap()[..5], [0, 3, 7, 10, 13]);
        assert!(path(keys, mask, &[2, 1, 2, 0, 1]).is_none());
        assert!(path(keys, mask, &[2, 0, 3, 0, 1]).is_none());
        assert!(path(keys, mask, &[]).is_none());
        assert!(path(keys, mask << 1, &edges).is_none());
        assert!(path(keys, mask | (1 << 16), &edges).is_none());
        assert!(path("jin'ianchumen", mask, &edges).is_none());
    }
}
