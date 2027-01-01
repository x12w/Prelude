//! Scoring over verified whole-word results. Searches, contextual ranking,
//! and scoring compound joins all use the same PXT metadata and priors.
use super::{ExactWords, Features, Hit, FEATURES, FIELD_LIMIT};

pub(super) fn initial_base(
    weight: u8,
    supported: bool,
    nominal: bool,
    topic: bool,
    known_three: bool,
) -> u8 {
    weight.min(80)
        + 12 * supported as u8
        + 7 * nominal as u8
        + 9 * topic as u8
        + 4 * known_three as u8
}

pub(super) fn initial_priority(base: u8, references: u8, familiar: u8, traffic: u8) -> u8 {
    let field = if references == 0 {
        0
    } else {
        (14 + 9 * references) * (4 - traffic) / 4
    };
    let chat = if familiar == 0 { 0 } else { 11 + 7 * familiar };
    base + field + chat
}

impl Hit {
    // A syllable, a specialist label and a word absent from the main
    // dictionary are each worth one doubling of frequency. When another
    // opening scores about as well, avoid repeating the leading sentence.
    pub fn prefix_score(&self, margin: u8, head: &str) -> i32 {
        let units = self.starts.count_ones() as i32 + self.topic as i32 + (!self.known) as i32
            - head.starts_with(&self.text) as i32;
        i32::from(self.weight) + 8 * units + i32::from(margin.min(12))
    }

    pub fn base_score(&self) -> u8 {
        initial_base(
            self.weight,
            self.supported,
            self.nominal,
            self.topic,
            self.known && self.text.len() == 9,
        )
    }

    pub fn term_score(&self) -> u8 {
        initial_priority(self.base_score(), self.references, 0, 0)
    }

    pub fn initial_score(&self) -> u8 {
        initial_priority(
            self.base_score(),
            self.references,
            self.familiar,
            self.traffic,
        )
    }

    pub(super) fn prior(&self) -> i32 {
        i32::from(self.weight.min(84)) / 3
            + 8 * self.supported as i32
            + 5 * self.nominal as i32
            + 13 * self.topic as i32
    }
}

impl ExactWords {
    // Reuse the PXT2 coordinates on the final shortlist, normalizing each
    // character first. The editor projection lives only on this stack.
    fn direction(&self, text: &str) -> [f32; FEATURES] {
        let mut out = [0.0f32; FEATURES];
        for ch in text.chars().rev().take(32) {
            let Some(row) = self.association.get((ch as usize).wrapping_sub(0x4e00)) else {
                continue;
            };
            let norm = row[..FEATURES]
                .iter()
                .map(|&x| i32::from(x).pow(2))
                .sum::<i32>();
            if norm == 0 {
                continue;
            }
            let scale = (norm as f32).sqrt().recip();
            for (a, &x) in out.iter_mut().zip(row) {
                *a += scale * f32::from(x);
            }
        }
        let norm = out.iter().map(|x| x * x).sum::<f32>().sqrt();
        if norm > 0. {
            for x in &mut out {
                *x *= norm.recip();
            }
        }
        out
    }

    pub(super) fn register_score(&self, text: &str) -> i32 {
        text.chars()
            .filter_map(|c| self.register.get((c as usize).wrapping_sub(0x4e00)))
            .map(|&v| i32::from(v))
            .sum()
    }

    pub fn specialist(&self, text: &str) -> bool {
        self.register_score(text) >= 16 * text.chars().count() as i32
    }

    // Use the same per-character register as contextual scoring, but
    // require evidence on both sides of a proposed homophone substitution.
    pub fn technical_pair(&self, head: &str, other: &str, embedded: bool) -> bool {
        let n = head.chars().count() as i32;
        if self.register.is_empty()
            || n < (if embedded { 5 } else { 4 })
            || n != other.chars().count() as i32
        {
            return false;
        }
        let original = self.register_score(head);
        if original < n * 12 {
            return false;
        }
        let proposed = self.register_score(other);
        proposed >= n * 24 && (!embedded || proposed >= original + n * 6)
    }

    pub fn field_context(&self, text: &str) -> bool {
        if self.register.is_empty() || text.len() < 18 {
            return false;
        }
        let mut count = 0;
        let mut grade = 0;
        for ch in text.chars().rev().take(32) {
            if let Some(&weight) = self.register.get((ch as usize).wrapping_sub(0x4e00)) {
                count += 1;
                grade += i32::from(weight);
            }
        }
        count >= 6 && grade >= 14 * count.max(12)
    }

    pub fn contextualize(
        &self,
        hits: &mut Vec<Hit>,
        text: &str,
        initials: bool,
        short_digits: bool,
    ) -> bool {
        self.rank_hits(hits, text, initials, short_digits, 0)
    }

    // Native sessions treat negative evidence as a tie. A display shortlist
    // can request signed scores to order the tail of a short numeric code.
    pub(super) fn rank_hits(
        &self,
        hits: &mut Vec<Hit>,
        text: &str,
        initials: bool,
        short_digits: bool,
        floor: i16,
    ) -> bool {
        if hits.is_empty() || !self.field_context(text) {
            return false;
        }
        let context = self.direction(text);
        let recent = if initials {
            text.char_indices()
                .rev()
                .nth(31)
                .map_or(text, |(i, _)| &text[i..])
        } else {
            ""
        };
        let (mut stem, mut other_stem, mut repeated) = (-999, -999, 0);
        let (mut best, mut runner, mut top) = (-999, -999, 0);
        let limit = if short_digits {
            hits.len()
        } else {
            hits.len().min(16)
        };
        for i in 0..limit {
            let candidate = &hits[i];
            let right = self.direction(&candidate.text);
            let sim = context.iter().zip(right).map(|(a, b)| a * b).sum::<f32>();
            let score = i32::from(candidate.term_score())
                + (sim * if initials { 96. } else { 48. } + 0.5).floor() as i32;
            if short_digits {
                // An adjacent pair is stronger evidence than scattered
                // matches, especially for frequent fragments ending in 的.
                let mut fit = score;
                let mut prev = None;
                for ch in candidate.text.chars() {
                    if let Some(at) = recent.rfind(ch) {
                        fit += 6;
                        if prev.is_some_and(|c: char| recent[..at].ends_with(c)) {
                            fit += 32;
                        }
                    }
                    prev = Some(ch);
                }
                if candidate.text.ends_with('的') {
                    fit -= 32;
                }
                hits[i].context_fit = (fit as i16).max(floor);
                continue;
            }
            // An abbreviation may repeat the beginning of a nearby
            // technical term. Track this independently so a tie cannot
            // invalidate an already confident semantic match.
            let same = initials
                && candidate.text.len() >= 9
                && candidate.text.get(..6).is_some_and(|s| recent.contains(s));
            if same && candidate.references > 0 {
                if score > stem {
                    other_stem = stem;
                    stem = score;
                    repeated = i;
                } else if hits[repeated].text != candidate.text {
                    other_stem = other_stem.max(score);
                }
            }
            if score > best {
                runner = best;
                best = score;
                top = i;
            } else if hits[top].text != candidate.text {
                runner = runner.max(score);
            }
            if initials && score >= 42 {
                hits[i].context_fit = score as i16 + if same { 32 } else { 0 };
            }
        }
        if short_digits {
            // Keep a well-attested common interpretation within reach.
            let common = (hits[0].references >= 2
                && hits[0].initial_score() >= 100
                && !hits[0].text.ends_with('的'))
            .then(|| hits[0].text.clone());
            hits.sort_by_key(|h| std::cmp::Reverse(h.context_fit));
            let fit = hits[0].context_fit;
            let lead = fit >= 42 && hits.get(1).is_none_or(|h| fit >= h.context_fit + 5);
            if let Some(i) = common
                .and_then(|text| hits.iter().position(|h| h.text == text))
                .filter(|&i| i > 1)
            {
                hits[1..=i].rotate_right(1);
            }
            hits.truncate(FIELD_LIMIT);
            return lead;
        }
        // For more specific codes the prefix only breaks a semantic tie.
        if best - runner < 5
            && stem >= 42
            && stem - other_stem >= 5
            && stem + 32 >= (if repeated == top { runner } else { best }) + 5
        {
            top = repeated;
        } else if best < (if initials { 42 } else { 32 })
            || best - runner < (if initials { 5 } else { 4 })
        {
            return false;
        }
        hits[..=top].rotate_right(1);
        true
    }

    // All hits in this stage are validated PXT readings. Project each
    // component once, then reuse it across the Cartesian product. The
    // factors are 1024 / sqrt(length), rounded to integers as on Android.
    pub(super) fn project(&self, word: &str) -> Features {
        const LENGTH_SCALE: [i32; 9] = [0, 0, 724, 591, 512, 458, 418, 387, 362];
        let mut sum = [0i16; FEATURES + 2];
        if self.association.is_empty() {
            return sum;
        }
        let scale = LENGTH_SCALE[word.len() / 3];
        for ch in word.chars() {
            let row = &self.association[ch as usize - 0x4e00];
            for (x, v) in sum.iter_mut().zip(row) {
                *x += i16::from(*v);
            }
        }
        sum.map(|v| ((i32::from(v) * scale + 512) >> 10) as i16)
    }

    pub(super) fn affinity(a: &Features, b: &Features) -> i32 {
        let mut score = 24 * i32::from(a[FEATURES] + b[FEATURES + 1]);
        for k in 0..FEATURES {
            score += i32::from(a[k]) * i32::from(b[k]);
        }
        // Both vectors have scale 24. Convert log odds to eight ranking
        // points per unit. Limit the effect of a single rare character.
        ((score + 36).div_euclid(72)).clamp(-32, 56)
    }
}
