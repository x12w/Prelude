//! Independent whole-word decoder for hosts that keep their own sentence
//! lattice. The index owns only validated PXT data, never the editor context,
//! personal data, or a mutable selection. A new snapshot can replace it while
//! other sessions finish using the previous one.
use super::{
    digit_refs, opening_range, short_range, ExactWords, Hit, Records, ADDRESS, FIELD_WINDOW,
};
use std::io;

pub struct TermIndex {
    words: ExactWords,
    // Resident hosts need readings as well as text. Keep record references
    // instead of the file-backed keyboard's predecoded opening characters.
    openings: Vec<u32>,
}

pub enum Query<'a> {
    Spelling,
    Initials { first: usize },
    FieldInitials,
    VowelInitials,
    // Bit w at position i means the host lexicon recognizes the w-letter
    // syllable starting there. The shared decoder owns traversal and top-k.
    Mixed(&'a [u8]),
    Picked(&'a str),
    Openings { limit: usize },
    ShortTerms,
}

#[derive(Debug)]
pub struct Term {
    pub text: String,
    pub reading: String,
    pub weight: i32,
    /// PXT flags, followed by reference, familiarity and traffic fields.
    /// Bit 14 marks a technical compound. Zero id means a synthesized join.
    pub flags: u16,
    pub id: u32,
    pub omitted: u8,
    pub base_score: u8,
    pub term_score: u8,
    pub initial_score: u8,
}

pub struct Ranking {
    pub lead: bool,
    /// Original list index and context fit. Entries beyond the scoring
    /// window are untouched, except the explicitly truncated digit list.
    pub order: Vec<(usize, i16)>,
}

impl Term {
    fn compound(c: super::Compound, reading: String, retain: bool) -> Self {
        let mut flags = if retain {
            u16::from(c.references) << 8
        } else {
            0
        };
        if c.confirmed {
            flags |= u16::from(super::SUPPORTED);
        }
        if c.topical {
            flags |= u16::from(super::TOPIC);
        }
        if c.technical {
            flags |= 1 << 14;
        }
        Term {
            text: c.text,
            reading,
            weight: c.score,
            flags,
            id: 0,
            omitted: 0,
            base_score: 0,
            term_score: 0,
            initial_score: 0,
        }
    }
}

impl TermIndex {
    // The smallest valid PXT record has two Han characters and a header.
    pub const MAX_HITS: usize = super::BLOCK / 6;
    pub fn parse(bytes: Vec<u8>) -> io::Result<Self> {
        let mut words = ExactWords::parse(bytes, None)?;
        let Records::Resident(bytes) = &words.records else {
            unreachable!()
        };
        let (openings, fields) = digit_refs(
            bytes,
            words.offsets[0] as usize,
            &words.sounds,
            &words.pairs,
            words.pair_mask,
        );
        words.field_openings = fields;
        Ok(Self { words, openings })
    }

    fn bytes(&self) -> &[u8] {
        let Records::Resident(bytes) = &self.words.records else {
            unreachable!()
        };
        bytes
    }

    fn reading(&self, id: u32) -> String {
        let at = id as usize;
        let bytes = self.bytes();
        let n = (bytes[at] & 15) as usize;
        let mut reading = String::with_capacity(n * 5);
        for pair in bytes[at + 2..at + 2 + n * 2].as_chunks::<2>().0 {
            let (_, sound) = self.words.pairs[super::short(pair) & self.words.pair_mask];
            if !reading.is_empty() {
                reading.push(' ');
            }
            reading.push_str(&self.words.sounds[sound as usize][0]);
        }
        reading
    }

    fn term(&self, hit: Hit, omitted: u8) -> Term {
        let id = hit.record;
        Term {
            id,
            omitted,
            flags: u16::from(self.bytes()[id as usize] & 0xf0)
                | u16::from(hit.references) << 8
                | u16::from(hit.familiar) << 10
                | u16::from(hit.traffic) << 12,
            reading: self.reading(id),
            weight: i32::from(hit.weight),
            base_score: hit.base_score(),
            term_score: hit.term_score(),
            initial_score: hit.initial_score(),
            text: hit.text,
        }
    }

    fn digit_hits(&self, code: &str, short: bool, limit: usize) -> Vec<Hit> {
        let n = code.len();
        if !(2..=4).contains(&n)
            || short && n == 2
            || !code.bytes().all(|b| (b'2'..=b'9').contains(&b))
        {
            return vec![];
        }
        let index = code.bytes().fold(0, |k, b| k * 8 + (b - b'2') as usize);
        let range = if short {
            short_range(n, index)
        } else {
            opening_range(n, index)
        };
        let mut last = 0;
        self.openings[range]
            .iter()
            .take_while(|&&x| x != 0)
            .filter_map(|&item| {
                let id = item & ADDRESS;
                if last == id {
                    return None;
                }
                last = id;
                let at = id as usize;
                Some(
                    self.words
                        .materialize(&self.bytes()[at..at + 2 + n * 2], id, (1 << n) - 1),
                )
            })
            .take(limit)
            .collect()
    }

    pub fn search(&self, input: &str, nine: bool, query: Query<'_>) -> Vec<Term> {
        let (hits, initials) = match query {
            Query::Spelling => (self.words.lookup_keys(input, nine, true), false),
            Query::Initials { first } => (self.words.initials(input, nine, first), true),
            Query::FieldInitials => (self.words.field_initials(input), true),
            Query::VowelInitials => (self.words.vowel_initials(input), true),
            Query::Mixed(widths) => (
                self.words.mixed_with(input, |i, s| {
                    widths.get(i).is_some_and(|bits| bits & (1 << s.len()) != 0)
                }),
                true,
            ),
            Query::Picked(prefix) => (self.words.picked_terms(prefix, input, nine), true),
            Query::Openings { limit } => (self.digit_hits(input, false, limit), false),
            Query::ShortTerms => (self.digit_hits(input, true, 2), false),
        };
        hits.into_iter()
            .map(|h| {
                let omitted = if initials {
                    let ends = (h.starts | (1 << input.len())) >> 1;
                    (h.starts & ends).count_ones() as u8
                } else {
                    0
                };
                self.term(h, omitted)
            })
            .collect()
    }

    pub fn compounds(
        &self,
        input: &str,
        nine: bool,
        starts: u64,
        head: &str,
        excluded: impl Fn(&str) -> bool,
    ) -> Vec<Term> {
        let (hits, retain_evidence) = self.words.join(input, nine, starts, head, true, excluded);
        hits.into_iter()
            .enumerate()
            .map(|(i, c)| {
                let reading = format!(
                    "{}/{}",
                    self.reading(c.records[0]),
                    self.reading(c.records[1])
                );
                Term::compound(c, reading, i > 0 || retain_evidence)
            })
            .collect()
    }

    pub fn embedded<E>(
        &self,
        head: &str,
        code: &str,
        starts: u64,
        edges: &[u8],
        score_change: impl FnMut(&str, usize, usize) -> Result<f64, E>,
    ) -> Result<Option<Term>, E> {
        let Some((c, split)) = self
            .words
            .embedded(head, code, starts, edges, score_change)?
        else {
            return Ok(None);
        };
        let mut reading = String::with_capacity(code.len() + edges.len());
        let mut syllable = 0;
        for (i, key) in code.bytes().enumerate() {
            if i > 0 && starts & (1 << i) != 0 {
                syllable += 1;
                reading.push(if syllable == split { '/' } else { ' ' });
            }
            reading.push(char::from(key));
        }
        Ok(Some(Term::compound(c, reading, false)))
    }

    // Never trust a foreign address, even if it originally came from this
    // decoder. Require an actual record boundary in the validated bucket.
    fn record(&self, id: u32) -> Option<Hit> {
        let next = self.words.offsets.partition_point(|&start| start <= id);
        let end = *self.words.offsets.get(next)? as usize;
        let mut at = self.words.offsets[next.checked_sub(1)?] as usize;
        let bytes = self.bytes();
        while at < end && at <= id as usize {
            let n = bytes[at] & 15;
            let after = at + 2 + 2 * n as usize;
            if at == id as usize {
                return Some(self.words.materialize(&bytes[at..after], id, (1 << n) - 1));
            }
            at = after;
        }
        None
    }

    /// The host can reorder records for the current query only. Retrieve all
    /// ranking evidence from the validated index, never caller-provided flags.
    pub fn prefer_term(&self, ids: &[u32], head: super::Head<'_>) -> bool {
        if ids.len() > Self::MAX_HITS {
            return false;
        }
        let Some(hits) = ids
            .iter()
            .map(|&id| self.record(id))
            .collect::<Option<Vec<_>>>()
        else {
            return false;
        };
        self.words.prefer_term(&hits, head)
    }

    /// Only the two leading records contribute to the margin. Invalid
    /// record boundaries must not supply a new first choice.
    pub fn initial_order(
        &self,
        first: u32,
        second: Option<u32>,
        head: super::initial::InitialHead<'_>,
    ) -> Option<super::initial::InitialOrder> {
        let best = self.record(first)?;
        let margin = match second {
            Some(id) => best.initial_margin(Some(&self.record(id)?)),
            None => best.initial_margin(None),
        };
        Some(best.initial_order(margin, head))
    }

    pub fn rank(
        &self,
        ids: &[u32],
        context: &str,
        initials: bool,
        short_digits: bool,
    ) -> Option<Ranking> {
        if ids.is_empty() || ids.len() > FIELD_WINDOW || !self.field_context(context) {
            return None;
        }
        let mut hits = ids
            .iter()
            .map(|&id| self.record(id))
            .collect::<Option<Vec<_>>>()?;
        let lead = self
            .words
            .rank_hits(&mut hits, context, initials, short_digits, i16::MIN);
        let order = hits
            .iter()
            .map(|hit| {
                ids.iter()
                    .position(|&id| id == hit.record)
                    .map(|i| (i, hit.context_fit))
            })
            .collect::<Option<Vec<_>>>()?;
        Some(Ranking { lead, order })
    }

    pub fn specialist(&self, text: &str) -> bool {
        self.words.specialist(text)
    }
    pub fn technical_pair(&self, head: &str, alternative: &str, embedded: bool) -> bool {
        self.words.technical_pair(head, alternative, embedded)
    }
    pub fn field_context(&self, text: &str) -> bool {
        self.words.field_context(text)
    }
}
