//! Typed indexes for the Android PreludeInterest1 and PreludeInterest2 files.
//! A language never contributes to a different locale's input method.
use crate::{
    catalog::{digest, invalid},
    scripts,
};
use shurufa_engine::native::{Choice, Mode};
use std::{collections::BTreeMap, io};

/// A borrowed glossary row, only available after validating the whole dictionary.
pub(crate) struct Term<'a> {
    pub kind: &'a str,
    pub text: &'a str,
    pub reading: &'a str,
    pub note: &'a str,
}

impl Term<'_> {
    pub fn write(&self, out: &mut String) {
        use std::fmt::Write;
        let _ = writeln!(
            out,
            "{}\t{}\t{}\t{}",
            self.kind, self.text, self.reading, self.note
        );
    }
}

#[derive(Default)]
pub struct Interests {
    personal: bool,
    entries: BTreeMap<String, Vec<(u32, String)>>,
    pairs: BTreeMap<String, Vec<(u32, String)>>,
}
fn clean(s: &str) -> bool {
    !s.is_empty() && s.len() <= 320 && !s.chars().any(char::is_control)
}
fn number(s: &str) -> io::Result<u32> {
    s.parse().map_err(|_| invalid("invalid dictionary number"))
}
fn add(
    map: &mut BTreeMap<String, Vec<(u32, String)>>,
    code: &str,
    key: &str,
    word: &str,
    score: u32,
) {
    let values = map.entry(format!("{code}:{key}")).or_default();
    if let Some(old) = values.iter_mut().find(|(_, s)| *s == word) {
        old.0 = old.0.max(score);
    } else {
        values.push((score, word.into()));
    }
    values.sort_by_key(|v| std::cmp::Reverse(v.0));
    values.truncate(12);
}
struct Word<'a> {
    text: &'a str,
    reading: &'a str,
    weight: u32,
    note: &'a str,
}
struct Dictionary<'a> {
    words: Vec<Word<'a>>,
    pairs: Vec<(&'a str, &'a str, u32)>,
    literals: Vec<(&'a str, &'a str, &'a str)>,
}

fn note(value: &str) -> io::Result<&str> {
    if value.encode_utf16().count() > 512
        || value.chars().any(|c| {
            c.is_control() || matches!(c,'\u{2028}'..='\u{202e}'|'\u{2066}'..='\u{2069}'|'\u{feff}')
        })
    {
        return Err(invalid("dictionary note"));
    }
    Ok(if value == "-" { "" } else { value })
}

impl<'a> Dictionary<'a> {
    fn parse(
        id: &str,
        locale: &str,
        version: u32,
        count: u32,
        bytes: &'a [u8],
    ) -> io::Result<Self> {
        let s = std::str::from_utf8(bytes).map_err(|_| invalid("dictionary encoding"))?;
        if count == 0 || count > 100000 || !s.ends_with('\n') || s.contains(['\0', '\r']) {
            return Err(invalid("dictionary length or line endings"));
        }
        let mut literals = Vec::new();
        let body = if let Some((part, extra)) = s.split_once("\nPreludeShortcuts1\t") {
            let mut rows = extra.lines();
            let n = number(rows.next().unwrap_or(""))?;
            if n > 256 {
                return Err(invalid("too many dictionary shortcuts"));
            }
            let mut seen = std::collections::HashSet::new();
            for _ in 0..n {
                let row: Vec<_> = rows.next().unwrap_or("").split('\t').collect();
                if row.len() != 3
                    || !(row[0] == "form" || row[0] == "phrase" && row[1].contains(' '))
                    || !clean(row[1])
                    || row[1].trim() != row[1]
                    || row[1].encode_utf16().count() > 80
                    || !seen.insert(row[1])
                    || note(row[1]).is_err()
                {
                    return Err(invalid("dictionary shortcut"));
                }
                literals.push((row[0], row[1], note(row[2])?));
            }
            if rows.next().is_some() {
                return Err(invalid("trailing shortcut data"));
            }
            &s[..part.len() + 1]
        } else {
            s
        };
        let (head, rest) = body
            .split_once('\n')
            .ok_or_else(|| invalid("dictionary header"))?;
        let h: Vec<_> = head.split('\t').collect();
        let code = locale.split('-').next().unwrap_or("");
        if h.get(1).copied() != Some(id) {
            return Err(invalid("wrong dictionary"));
        }
        let (words, nlinks, glossary) = if code == "zh" {
            if h.len() != 3 || h[0] != "PreludeInterest1" {
                return Err(invalid("Chinese dictionary format"));
            }
            let pack = rest
                .get(..number(h[2])? as usize)
                .ok_or_else(|| invalid("truncated dictionary"))?;
            let (spec, words) = pack
                .split_once('\n')
                .ok_or_else(|| invalid("word pack header"))?;
            let meta: Vec<_> = spec.split('\t').collect();
            if meta.len() != 4
                || meta[0] != "PreludeWords1"
                || number(meta[1])? != version
                || number(meta[2])? != count
                || meta[3] != digest(words.as_bytes())
            {
                return Err(invalid("word pack checksum or version"));
            }
            (words, 0, &rest[pack.len()..])
        } else {
            if h.len() != 6
                || h[0] != "PreludeInterest2"
                || h[2] != locale
                || number(h[3])? != version
                || number(h[4])? != count
                || !Mode::from_code(code).is_some_and(|m| m.foreign() || m == Mode::EnglishPredict)
            {
                return Err(invalid("foreign dictionary format"));
            }
            (rest, number(h[5])?, "")
        };
        let mut rows = words.lines();
        let mut terms = Vec::new();
        let mut indices = BTreeMap::new();
        for _ in 0..count {
            let row: Vec<_> = rows.next().unwrap_or("").split('\t').collect();
            if row.len() != if code == "zh" { 3 } else { 4 } || !clean(row[0]) || !clean(row[1]) {
                return Err(invalid("invalid term"));
            }
            let (text, reading, weight) = (row[0], row[1], number(row[2])?);
            if weight == 0 || weight > 10000 || code != "zh" && weight > 3 {
                return Err(invalid("invalid term weight"));
            }
            if code == "zh"
                && reading
                    .split(' ')
                    .any(|s| s.is_empty() || !s.bytes().all(|b| b.is_ascii_lowercase()))
            {
                return Err(invalid("bad pronunciation"));
            }
            if indices.insert(text, terms.len()).is_some() && code != "ja" {
                return Err(invalid("duplicate term"));
            }
            terms.push(Word {
                text,
                reading,
                weight,
                note: note(row.get(3).copied().unwrap_or(""))?,
            });
        }
        for line in glossary.lines() {
            let (word, meaning) = line
                .split_once('\t')
                .ok_or_else(|| invalid("invalid glossary entry"))?;
            let i = indices
                .remove(word)
                .ok_or_else(|| invalid("unknown or repeated glossary word"))?;
            terms[i].note = note(meaning)?;
        }
        if nlinks > 1024 {
            return Err(invalid("too many related words"));
        }
        let mut pairs = Vec::new();
        for _ in 0..nlinks {
            let cols: Vec<_> = rows.next().unwrap_or("").split('\t').collect();
            if cols.len() != 3 || !clean(cols[0]) || !clean(cols[1]) {
                return Err(invalid("bad pair"));
            }
            let weight = number(cols[2])?;
            if !(1..=3).contains(&weight) {
                return Err(invalid("pair weight"));
            }
            pairs.push((cols[0], cols[1], weight));
        }
        if rows.next().is_some() {
            return Err(invalid("trailing dictionary data"));
        }
        Ok(Self {
            words: terms,
            pairs,
            literals,
        })
    }
}

impl Interests {
    pub fn validate(
        id: &str,
        locale: &str,
        version: u32,
        count: u32,
        bytes: &[u8],
    ) -> io::Result<()> {
        Dictionary::parse(id, locale, version, count, bytes).map(drop)
    }

    /// Only the settings application requests unmodified literals and notes.
    /// They must not become synthetic pronunciations or prediction labels.
    pub(crate) fn glossary(
        id: &str,
        locale: &str,
        version: u32,
        count: u32,
        bytes: &[u8],
        mut visit: impl FnMut(Term<'_>),
    ) -> io::Result<()> {
        let d = Dictionary::parse(id, locale, version, count, bytes)?;
        for w in d.words {
            visit(Term {
                kind: "word",
                text: w.text,
                reading: w.reading,
                note: w.note,
            });
        }
        for (kind, text, note) in d.literals {
            visit(Term {
                kind,
                text,
                reading: "",
                note,
            });
        }
        Ok(())
    }

    pub fn personal() -> Self {
        Self {
            personal: true,
            ..Self::default()
        }
    }
    pub fn add_zh(&mut self, word: &str, reading: &str, weight: u32) {
        let full = reading.replace(' ', "");
        let short: String = reading
            .split_whitespace()
            .filter_map(|s| s.chars().next())
            .collect();
        for (q, score) in [(&full, weight + 10000), (&short, weight)] {
            if q.len() < 2 && score == weight {
                continue;
            }
            add(&mut self.entries, "pinyin", q, word, score);
        }
        // ü may be typed as u after n/l in üe. Apply only at syllable
        // boundaries.
        if reading.split(' ').any(|s| matches!(s, "nve" | "lve")) {
            let alt: String = reading
                .split(' ')
                .map(|s| match s {
                    "nve" => "nue",
                    "lve" => "lue",
                    _ => s,
                })
                .collect();
            add(&mut self.entries, "pinyin", &alt, word, weight + 10000);
        }
    }
    pub fn load(
        &mut self,
        id: &str,
        locale: &str,
        version: u32,
        count: u32,
        bytes: &[u8],
    ) -> io::Result<()> {
        let code = locale.split('-').next().unwrap_or("");
        // Parse completely before modifying a live index.
        let d = Dictionary::parse(id, locale, version, count, bytes)?;
        for Word {
            text: word,
            reading,
            weight,
            ..
        } in d.words
        {
            if code == "zh" {
                self.add_zh(word, reading, weight);
            } else {
                add(
                    &mut self.entries,
                    code,
                    &scripts::fold(code, reading),
                    word,
                    weight + 10000,
                );
                if code == "ko" {
                    add(
                        &mut self.entries,
                        code,
                        &scripts::initials(word),
                        word,
                        weight,
                    );
                }
            }
        }
        for (left, right, weight) in d.pairs {
            add(&mut self.pairs, code, &left.to_lowercase(), right, weight);
        }
        Ok(())
    }
    pub fn promote(&self, m: Mode, raw: &str, context: &str, items: &mut Vec<Choice>) {
        if self.entries.is_empty() {
            return;
        }
        let code = m.code();
        let q = if m == Mode::Pinyin {
            raw.replace('\'', "")
        } else {
            scripts::key(code, raw)
        };
        let start = format!("{code}:{q}");
        let mut top = Vec::new();
        if q.is_empty() {
            if let Some(last) = context.split_whitespace().next_back() {
                if let Some(pairs) = self.pairs.get(&format!("{code}:{}", last.to_lowercase())) {
                    top.extend(pairs.iter().take(3).map(|(w, t)| (*w, t.as_str(), false)));
                }
            }
        } else {
            if let Some(exact) = self.entries.get(&start) {
                top.extend(exact.iter().take(3).map(|(w, t)| (*w, t.as_str(), true)));
            }
            if top.is_empty() && q.len() >= 3 && m != Mode::Pinyin {
                for (_, hits) in self
                    .entries
                    .range(start.clone()..)
                    .take_while(|(k, _)| k.starts_with(&start))
                    .take(32)
                {
                    top.extend(hits.iter().take(1).map(|(w, t)| (*w, t.as_str(), false)));
                }
            }
        }
        top.sort_by_key(|(weight, _, _)| std::cmp::Reverse(*weight));
        for (i, (weight, word, exact)) in top.into_iter().take(3).enumerate() {
            let word = scripts::case(code, raw, word);
            // A strongly weighted, fully entered desktop personal term may
            // outrank an assembled phrase. Keep ambiguous initials
            // and downloaded interests behind the original first choice.
            let rank = if !exact {
                3
            } else if weight < 10000 || q.len() <= 2 {
                2
            } else if self.personal
                && m == Mode::Pinyin
                && weight >= 10080
                && word.chars().count() >= 3
            {
                0
            } else {
                1
            } + i * 2;
            if let Some(at) = items.iter().position(|v| v.text == word) {
                if at <= rank {
                    continue;
                }
                items.remove(at);
            }
            items.insert(
                rank.min(items.len()),
                Choice {
                    text: word,
                    consumed: raw.len(),
                    hint: String::new(),
                },
            );
        }
    }
}
