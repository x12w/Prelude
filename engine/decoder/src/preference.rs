//! Decide whether a verified spelling can displace the current sentence.
//! Each host supplies its own model score and independent dictionary evidence.
//! No lattice, context, profile or display objects cross this boundary.
use super::{ExactWords, Hit};

/// Keep comparisons in the scoring model's precision. In particular an
/// f32 score exactly at -4.8 must not cross the threshold on widening.
#[derive(Clone, Copy, Debug)]
pub enum Fluency {
    Compact(f32),
    Full(f64),
}

impl Fluency {
    pub(super) fn is_nan(self) -> bool {
        match self {
            Self::Compact(value) => value.is_nan(),
            Self::Full(value) => value.is_nan(),
        }
    }

    pub(super) fn above(self, threshold: f64) -> bool {
        match self {
            Self::Compact(value) => value > threshold as f32,
            Self::Full(value) => value > threshold,
        }
    }

    pub(super) fn below(self, threshold: f64) -> bool {
        match self {
            Self::Compact(value) => value < threshold as f32,
            Self::Full(value) => value < threshold,
        }
    }
}

/// Facts about the current winner, independent of the proposed PXT word.
pub struct Head<'a> {
    pub text: &'a str,
    pub keys: usize,
    pub nine: bool,
    pub aligned: bool,
    pub fluency: Fluency,
    /// A single trusted lexicon entry must not be treated as a guess.
    pub assembled: bool,
    pub known_compound: bool,
    /// A separately attested term or conversational reply vetoes the
    /// specialist shortcut. Hosts also disable it with nonempty context.
    pub allow_specialist: bool,
    /// A host can reserve ambiguous keypad realignment for unknown heads.
    pub allow_realign: bool,
}

impl ExactWords {
    pub fn prefer_term(&self, hits: &[Hit], head: Head<'_>) -> bool {
        let Some(best) = hits.first() else {
            return false;
        };
        if best.text == head.text || head.keys < 5 {
            return false;
        }
        let length = best.starts.count_ones();
        let weak = head.fluency.below(-4.8);
        let strong = best.known || best.supported;
        let specialist = head.allow_specialist
            && head.assembled
            && length >= 4
            && head.text.chars().count() >= 4
            && weak
            && best.weight >= 12
            && !head.known_compound
            && self.specialist(&best.text);
        let second = hits.get(1);
        for rival in hits.iter().skip(1).filter(|h| h.text == head.text) {
            // A weak title reference does not give an assembly a veto
            // against a well-attested keypad reading.
            let corroborated = best.known && best.supported && best.weight >= 44;
            if specialist
                && best.references > rival.references
                && !rival.known
                && !rival.supported
                && rival.familiar == 0
            {
                return true;
            }
            if head.nine && corroborated && rival.topic && !rival.known && rival.weight <= 8 {
                continue;
            }
            if !head.aligned || !corroborated || rival.supported {
                return false;
            }
            // Nine keys mix more readings and require a wider margin.
            let lead = best.weight.saturating_sub(hits[1].weight);
            let gap = best.weight.saturating_sub(rival.weight);
            return weak && !head.nine && gap >= 14
                || lead >= (if head.nine { 10 } else { 6 }) && (weak || gap >= 16);
        }
        if specialist {
            return true;
        }
        if !head.assembled {
            return false;
        }

        let unlikely = head.fluency.below(-4.2);
        if length >= 3
            && head.keys >= 7
            && unlikely
            && second.is_none_or(|h| {
                (strong || best.nominal) && best.weight >= h.weight.saturating_add(3)
            })
            && !head.known_compound
        {
            return true;
        }
        if second.is_some_and(|h| best.weight < h.weight.saturating_add(10)) {
            return false;
        }
        if length == 2 {
            return head.aligned
                && strong
                && best.weight >= 30
                && head.fluency.below(-5.8)
                && (!head.nine || head.keys >= 7);
        }
        if head.nine
            && length >= 3
            && head.keys >= 8
            && second.is_none()
            && (strong || best.nominal)
            && head.allow_realign
            && (unlikely || strong && length >= 4)
        {
            return true;
        }
        (head.aligned || strong && head.keys >= 8) && (weak || strong && length >= 4)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn comparisons_preserve_model_precision() {
        for threshold in [-4.2, -4.8, -5.8] {
            assert!(!Fluency::Compact(threshold as f32).below(threshold));
            assert!(!Fluency::Full(threshold).below(threshold));
            assert!(Fluency::Compact(threshold as f32 - 0.00001).below(threshold));
            assert!(Fluency::Full(threshold - 0.00000001).below(threshold));
        }
    }
}
