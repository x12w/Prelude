//! Decide whether an abbreviated reading has enough evidence to compete
//! with the current sentence. A host can veto a choice before this step.
//! Only the host knows which readings its own models already attest.
use super::{Fluency, Hit};

#[derive(Clone, Copy)]
pub enum InitialMode {
    Letters { ranked_reply: bool },
    Digits { shorter: bool },
    Mixed { all_initials: bool },
}

pub struct InitialHead<'a> {
    pub text: &'a str,
    pub keys: usize,
    pub cost: Fluency,
    pub mode: InitialMode,
    pub corrected: bool,
    pub on_page: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum InitialOrder {
    Keep,
    Lead,
    /// The host must rule out an attested homophone or a common reply.
    CheckDigits,
    /// A weaker spelling needs an independent check of both readings.
    CheckMixed,
}

impl Hit {
    pub fn initial_margin(&self, second: Option<&Self>) -> u8 {
        second.map_or(u8::MAX, |other| {
            self.initial_score().saturating_sub(other.initial_score())
        })
    }

    pub fn initial_order(&self, margin: u8, head: InitialHead<'_>) -> InitialOrder {
        use InitialOrder::*;
        let InitialHead {
            text,
            keys,
            cost,
            mode,
            corrected,
            on_page,
        } = head;
        if keys < 3 || text.is_empty() || text == self.text || cost.is_nan() {
            return Keep;
        }
        let above = |limit| cost.above(limit);
        let promote = |ok| if ok { Lead } else { Keep };
        let ranked_reply = match mode {
            InitialMode::Digits { shorter } => {
                if keys >= 6 && self.topic && self.weight >= 22 && margin >= 14 && above(5.5) {
                    return Lead;
                }
                if keys >= 5
                    && !corrected
                    && !cost.below(3.4)
                    && (self.references > 0 || self.supported && self.nominal)
                    && margin >= if shorter || keys >= 7 { 12 } else { 24 }
                    && self.initial_score() >= 52
                    && (margin >= 48 || !colloquial(text))
                {
                    return CheckDigits;
                }
                return Keep;
            }
            InitialMode::Mixed { all_initials } => {
                if corrected {
                    return Keep;
                }
                if margin >= 6 && above(if on_page { 3.8 } else { 4.65 }) {
                    return Lead;
                }
                let reliable = self.topic || self.references > 0;
                if margin >= 3
                    && self.initial_score() >= 28
                    && (reliable || self.supported || self.known || self.weight >= 24)
                    && (all_initials && (margin >= 10 || reliable)
                        || reliable && above(3.35)
                        || margin >= 6 && above(3.8))
                {
                    return CheckMixed;
                }
                return Keep;
            }
            InitialMode::Letters { ranked_reply } => ranked_reply,
        };
        if keys == 3 {
            return promote(
                !corrected
                    && self.references >= 2
                    && self.familiar >= 2
                    && self.known
                    && margin >= 12
                    && above(4.2),
            );
        }
        let technical = self.references > 0 && self.traffic < 2;
        let supported = self.supported && (self.nominal || self.topic);
        if keys >= 5 {
            if technical || self.traffic == 0 && !corrected {
                return promote(margin >= 4 && above(3.1));
            }
            let established =
                self.known || self.supported || self.nominal && (keys >= 6 || self.weight >= 24);
            return promote(
                margin >= if supported { 6 } else { 10 }
                    && above(if established { 3.35 } else { 4.0 }),
            );
        }

        // Four initials often describe both a conversational phrase and a
        // specialist term. A common phrase outside the shortlist needs a
        // stronger reason to move than an unattested assembly already on it.
        let spoken = self.familiar > 0;
        let reply = conversational(text);
        let common =
            reply || text.starts_with(['这', '那', '哪', '想', '要', '就', '不', '没', '真', '有']);
        let attested = self.known
            || self.supported
            || self.topic
            || self.references > 0
            || self.weight >= 25
            || self.familiar >= 2;
        if !spoken
            && !on_page
            && self.references < 2
            && (common || self.traffic != 0 && ranked_reply)
        {
            if !above(if common { 4.8 } else { 4.0 }) {
                return Keep;
            }
        } else if attested
            && !common
            && !corrected
            && (spoken || self.traffic < 2)
            && margin >= if spoken { 4 } else { 6 }
            && above(if self.traffic == 0 { 3.6 } else { 4.0 })
        {
            return Lead;
        }
        if !(technical
            || self.topic && self.weight >= 13
            || self.weight >= 30 && (self.supported || self.nominal))
        {
            return Keep;
        }
        let floor = if reply && !on_page {
            4.8
        } else if technical {
            3.5
        } else if on_page {
            3.75
        } else if self.supported && (self.known || self.topic) {
            3.95
        } else {
            4.8
        };
        let required = if technical {
            4
        } else if supported && on_page {
            6
        } else if supported {
            8
        } else {
            10
        };
        promote(margin >= required && above(floor))
    }
}

pub fn conversational(s: &str) -> bool {
    s.starts_with(['我', '你', '他', '她', '它', '咱', '谁', '您', '嗯'])
        || s.ends_with(['吧', '啊', '呢', '吗', '呀', '哦', '嘛', '啦', '么', '了'])
}

pub fn colloquial(s: &str) -> bool {
    s.starts_with(['我', '你', '咱', '您', '谁', '哎', '哦', '嗯'])
        || s.ends_with(['吧', '吗', '呢', '呀', '啊', '哦', '啦', '么', '嘛'])
}

#[derive(Debug, PartialEq, Eq)]
pub enum Reply {
    None,
    Quantity,
    CheckStem,
    CheckModifier,
}

/// Resolve an empty-context tie without access to the host's phrase model.
/// The second reading must already be known to consume the same four keys.
pub fn short_reply(text: &str, other: Option<&str>) -> Reply {
    let mut left = text.chars();
    let (Some(first), Some(a), Some(modifier), Some(_)) =
        (left.next(), left.next(), left.next(), left.next())
    else {
        return Reply::None;
    };
    if left.next().is_some() {
        return if text.ends_with(['吧', '吗', '呢', '呀', '啊', '哦', '啦', '嘛']) {
            Reply::CheckStem
        } else {
            Reply::None
        };
    }
    let mut right = other.unwrap_or_default().chars();
    if right.next() != Some(first) {
        return Reply::None;
    }
    let Some(b) = right.next() else {
        return Reply::None;
    };
    if a != b {
        let numerals = "一二两三四五六七八九十几";
        if numerals.contains(a)
            && numerals.contains(b)
            && !numerals.contains(first)
            && "天年次个件本份杯周点块种张只".contains(modifier)
            && text.chars().skip(2).eq(right)
        {
            return Reply::Quantity;
        }
    } else if "还很太挺".contains(modifier)
        && right.next() != Some(modifier)
        && !text.ends_with(['是', '了', '的', '没', '在', '有'])
    {
        return Reply::CheckModifier;
    }
    Reply::None
}

#[cfg(test)]
mod tests {
    use super::*;

    fn example() -> Hit {
        Hit {
            text: "胰岛素受体".into(),
            starts: 31,
            record: 1,
            weight: 40,
            references: 2,
            familiar: 2,
            traffic: 0,
            context_fit: 0,
            known: true,
            supported: true,
            nominal: true,
            topic: true,
        }
    }

    fn head(mode: InitialMode, cost: Fluency) -> InitialHead<'static> {
        InitialHead {
            text: "其它读音",
            keys: 5,
            cost,
            mode,
            on_page: false,
            corrected: false,
        }
    }

    #[test]
    fn initials_keep_the_precision_of_the_sentence_model() {
        use InitialOrder::*;
        let best = example();
        let letters = InitialMode::Letters { ranked_reply: true };
        for value in [Fluency::Compact(3.1), Fluency::Full(3.1)] {
            assert_eq!(best.initial_order(4, head(letters, value)), Keep);
        }
        for value in [
            Fluency::Compact(3.1f32.next_up()),
            Fluency::Full(3.1f64.next_up()),
        ] {
            assert_eq!(best.initial_order(4, head(letters, value)), Lead);
            assert_eq!(best.initial_order(3, head(letters, value)), Keep);
        }
        let mut h = head(letters, Fluency::Compact(4.2));
        h.keys = 3;
        assert_eq!(best.initial_order(12, h), Keep);
        let mut h = head(letters, Fluency::Full(4.2f64.next_up()));
        h.keys = 3;
        h.corrected = true;
        assert_eq!(best.initial_order(12, h), Keep);
        assert_eq!(best.initial_margin(Some(&best)), 0);
        assert_eq!(best.initial_margin(None), u8::MAX);
    }

    #[test]
    fn host_checks_are_required_for_ambiguous_abbreviations() {
        use InitialOrder::*;
        let best = example();
        let digits = InitialMode::Digits { shorter: false };
        assert_eq!(
            best.initial_order(24, head(digits, Fluency::Compact(3.4))),
            CheckDigits
        );
        assert_eq!(
            best.initial_order(23, head(digits, Fluency::Full(5.9))),
            Keep
        );
        assert_eq!(
            best.initial_order(24, head(digits, Fluency::Full(f64::NAN))),
            Keep
        );
        let mut h = head(digits, Fluency::Full(6.0));
        h.keys = 6;
        assert_eq!(best.initial_order(14, h), Lead);
        let mixed = InitialMode::Mixed {
            all_initials: false,
        };
        assert_eq!(
            best.initial_order(6, head(mixed, Fluency::Compact(4.65))),
            CheckMixed
        );
        assert_eq!(best.initial_order(6, head(mixed, Fluency::Full(4.7))), Lead);
        assert_eq!(best.initial_order(2, head(mixed, Fluency::Full(4.7))), Keep);
        let mut h = head(mixed, Fluency::Full(3.9));
        h.on_page = true;
        assert_eq!(best.initial_order(6, h), Lead);
    }

    #[test]
    fn reply_shapes_do_not_claim_dictionary_membership() {
        assert_eq!(short_reply("有两个人", Some("有三个人")), Reply::Quantity);
        assert_eq!(short_reply("有两个人", Some("有三个字")), Reply::None);
        assert_eq!(
            short_reply("今天很好", Some("今天真好")),
            Reply::CheckModifier
        );
        assert_eq!(short_reply("今天很好", Some("今天很冷")), Reply::None);
        assert_eq!(short_reply("好好休息吧", None), Reply::CheckStem);
        assert_eq!(short_reply("好好休息", None), Reply::None);
    }
}
