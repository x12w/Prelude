//! PLP1 reader, physical-key decoding and ranking. A fresh context is always
//! scored from scratch. Only unconditional predictions live beyond one request.
use crate::{
    catalog::{invalid, ARCHIVE},
    multilingual::Model,
    scripts,
};
use flate2::bufread::GzDecoder;
use shurufa_engine::native::Choice;
use std::{
    collections::{HashMap, HashSet},
    io::{self, Read},
};

struct Entry {
    word: String,
    key: String,
    initials: String,
    count: f32,
}
pub struct Language {
    code: String,
    alphabet: Vec<char>,
    words: Vec<Entry>,
    keys: Vec<usize>,
    initials: Vec<usize>,
    by_word: HashMap<String, usize>,
    pairs: HashMap<usize, Vec<(usize, f32)>>,
    hints: HashMap<usize, Vec<(usize, f32)>>,
    emoji: HashMap<String, Vec<String>>,
    candidates: Model,
    keyboard: Model,
    start: Vec<f32>,
}
fn text(data: &[u8]) -> io::Result<&str> {
    std::str::from_utf8(data)
        .ok()
        .filter(|s| !s.contains(['\0', '\r']))
        .ok_or_else(|| invalid("language text"))
}
fn token(s: &str) -> bool {
    !s.is_empty() && s.chars().count() <= 32 && !s.chars().any(char::is_control)
}
fn int(s: &str) -> io::Result<usize> {
    s.parse().map_err(|_| invalid("expected integer"))
}
fn cols(row: &str) -> io::Result<(&str, &str, usize)> {
    let mut fields = row.split('\t');
    let a = fields.next().unwrap_or("");
    let b = fields.next().unwrap_or("");
    let c = int(fields.next().unwrap_or(""))?;
    if c == 0 || fields.next().is_some() {
        return Err(invalid("language row"));
    }
    Ok((a, b, c))
}
fn section<'a>(src: &mut &'a [u8], max: usize) -> io::Result<&'a [u8]> {
    let (b, bytes) = src
        .split_at_checked(4)
        .ok_or_else(|| invalid("missing PLP1 section"))?;
    let n = u32::from_be_bytes(b.try_into().unwrap()) as usize;
    if n == 0 || n > max || n > bytes.len() {
        return Err(invalid("PLP1 section size"));
    }
    *src = &bytes[n..];
    Ok(&bytes[..n])
}
fn item(text: String, n: usize) -> Choice {
    Choice {
        text,
        consumed: n,
        hint: String::new(),
    }
}
impl Language {
    pub fn parse(code: &str, version: u32, data: &[u8]) -> io::Result<Self> {
        if data.len() > ARCHIVE || code.len() != 2 {
            return Err(invalid("language archive"));
        }
        let mut decoder = GzDecoder::new(data);
        let mut buf = Vec::new();
        decoder.by_ref().take((8 << 20) + 1).read_to_end(&mut buf)?;
        if buf.len() > 8 << 20
            || !decoder.into_inner().is_empty()
            || buf.len() < 11
            || &buf[..4] != b"PLP1"
            || buf[4..8] != version.to_be_bytes()
            || buf[8] != 2
            || &buf[9..11] != code.as_bytes()
        {
            return Err(invalid("PLP1 header"));
        }
        let mut s = &buf[11..];
        let layout = text(section(&mut s, 4096)?)?;
        if !layout.starts_with(&format!("{code}\t")) {
            return Err(invalid("language layout"));
        }
        let alphabet = text(section(&mut s, 256)?)?.chars().collect::<Vec<_>>();
        if alphabet.iter().copied().collect::<HashSet<_>>().len() != alphabet.len() {
            return Err(invalid("keyboard alphabet"));
        }
        let mut words = vec![];
        let mut by_word = HashMap::new();
        let mut prev = usize::MAX;
        for row in text(section(&mut s, 3 << 20)?)?.lines() {
            let (word, spelling, count) = cols(row)?;
            if words.len() >= 60000 || count > prev || !token(word) || !token(spelling) {
                return Err(invalid("language word"));
            }
            prev = count;
            let key = scripts::fold(code, spelling);
            if key.is_empty() {
                return Err(invalid("empty spelling"));
            }
            let initials = if code == "ko" {
                scripts::initials(word)
            } else {
                String::new()
            };
            by_word
                .entry(word.to_lowercase())
                .or_insert(words.len() + 2);
            words.push(Entry {
                word: word.into(),
                key,
                initials,
                count: count as f32,
            });
        }
        let mut keys = (0..words.len()).collect::<Vec<_>>();
        keys.sort_unstable_by(|&a, &b| words[a].key.cmp(&words[b].key).then(a.cmp(&b)));
        let mut initials = vec![];
        if code == "ko" {
            initials = keys.clone();
            initials.sort_unstable_by(|&a, &b| {
                words[a].initials.cmp(&words[b].initials).then(a.cmp(&b))
            });
        }
        let (mut pairs, mut hints) = (HashMap::new(), HashMap::new());
        for (i, line) in text(section(&mut s, 2 << 20)?)?.lines().enumerate() {
            let (x, y, n) = cols(line)?;
            let prior = x.starts_with('@');
            let (a, b) = (int(x.strip_prefix('@').unwrap_or(x))?, int(y)?);
            if i >= 130000
                || a == 1
                || (!prior && a < 2)
                || a >= words.len() + 2
                || b < 2
                || b >= words.len() + 2
                || n > 10000000
            {
                return Err(invalid("invalid pair"));
            }
            let map = if prior { &mut hints } else { &mut pairs };
            let row = map.entry(a).or_insert_with(Vec::new);
            if row.len() >= if prior { 4 } else { 20 } {
                return Err(invalid("pair limit"));
            }
            row.push((b - 2, n as f32));
        }
        let mut emoji = HashMap::new();
        for row in text(section(&mut s, 768 << 10)?)?.lines() {
            let (reading, icon) = row.split_once('\t').ok_or_else(|| invalid("emoji row"))?;
            if !token(reading) || !token(icon) || emoji.len() > 40000 {
                return Err(invalid("emoji value"));
            }
            let group = emoji
                .entry(scripts::fold(code, reading))
                .or_insert_with(Vec::new);
            if group.len() < 48 {
                group.push(icon.to_owned());
            }
        }
        let candidates = Model::parse(section(&mut s, 1 << 20)?, words.len(), false)?;
        let keyboard = Model::parse(section(&mut s, 64 << 10)?, alphabet.len(), true)?;
        text(section(&mut s, 192 << 10)?)?;
        if !s.is_empty() {
            return Err(invalid("PLP1 trailing data"));
        }
        let start = candidates.next(&[]);
        Ok(Self {
            code: code.into(),
            alphabet,
            words,
            keys,
            initials,
            by_word,
            pairs,
            hints,
            emoji,
            candidates,
            keyboard,
            start,
        })
    }

    pub fn contains(&self, text: &str) -> bool {
        self.by_word.contains_key(&text.to_lowercase())
    }

    fn ids(&self, ctx: &str) -> Vec<usize> {
        let mut ids = vec![];
        for token in ctx
            .split(|c: char| !c.is_alphabetic() && c != '\'' && c != '-')
            .filter(|s| !s.is_empty())
        {
            let mut text = token.to_lowercase();
            if self.code == "ja" {
                // Greedy longest word segmentation for scripts without spaces.
                while !text.is_empty() {
                    let end = text
                        .char_indices()
                        .map(|(i, _)| i)
                        .skip(1)
                        .chain([text.len()])
                        .take(16)
                        .filter(|&i| self.by_word.contains_key(&text[..i]))
                        .last();
                    if let Some(i) = end {
                        ids.push(self.by_word[&text[..i]]);
                        text.drain(..i);
                    } else {
                        ids.push(1);
                        text.remove(0);
                    }
                }
            } else {
                ids.push(*self.by_word.get(&text).unwrap_or(&1));
            }
        }
        ids
    }
    fn prefix<'a>(&'a self, query: &'a str, ko: bool) -> impl Iterator<Item = usize> + 'a {
        let index = if ko { &self.initials } else { &self.keys };
        let value = move |i: usize| {
            if ko {
                self.words[i].initials.as_str()
            } else {
                self.words[i].key.as_str()
            }
        };
        let start = index.partition_point(|&id| value(id) < query);
        index[start..]
            .iter()
            .copied()
            .take_while(move |&i| value(i).starts_with(query))
    }
    fn keyboard(&self, typed: &str) -> Vec<f32> {
        let seq = typed
            .chars()
            .map(|c| {
                self.alphabet
                    .iter()
                    .position(|&a| a == c.to_ascii_lowercase())
                    .map_or(1, |i| i + 2)
            })
            .collect::<Vec<_>>();
        self.keyboard.next(&seq)
    }

    pub fn expressions(&self, key: &str) -> Vec<String> {
        self.emoji.get(key).cloned().unwrap_or_default()
    }

    pub fn predict(
        &self,
        raw: &str,
        context: &str,
        emoji: bool,
        symbol: Option<&str>,
    ) -> Vec<Choice> {
        let code = self.code.as_str();
        let typed = scripts::compose(code, raw);
        let key = scripts::key(code, raw);
        let ids = self.ids(context);
        let last = ids.last().copied().unwrap_or(0);
        let predicted;
        let p = if ids.is_empty() {
            &self.start
        } else {
            predicted = self.candidates.next(&ids);
            &predicted
        };
        let taps = if key.is_empty() {
            vec![]
        } else {
            self.keyboard(if code == "ru" { &typed } else { raw })
        };
        let mut mix = HashMap::new();
        for weights in [self.pairs.get(&last), self.hints.get(&last)]
            .into_iter()
            .flatten()
        {
            let mass = weights.iter().map(|r| r.1).sum::<f32>();
            for &(id, n) in weights {
                *mix.entry(id).or_insert(0.) += (1. + 120. * n / (mass + 4.)).ln();
            }
        }
        let mut scores = vec![];
        let mut score = |i: usize, initials: bool, repair: bool| {
            let e = &self.words[i];
            let q = if initials { &e.initials } else { &e.key };
            let exact = !key.is_empty() && *q == key;
            let freq = e.count.ln_1p();
            let context = p.get(i).copied().unwrap_or(0.);
            let mut rank = 0.76 * freq
                + (1. + context * 16000.).ln() * if ids.is_empty() { 0.42 } else { 1.22 }
                + mix.get(&i).unwrap_or(&0.);
            if !key.is_empty() {
                if exact {
                    rank += if initials { 4. } else { 15. };
                } else if repair {
                    rank -= 4.;
                } else if let Some(rest) = q.strip_prefix(&key) {
                    rank -= rest.chars().count() as f32 * 0.26;
                    if let Some(j) = rest.chars().next().and_then(|x| {
                        self.alphabet
                            .iter()
                            .position(|c| *c == x.to_ascii_lowercase())
                    }) {
                        rank += (1. + 50. * taps[j]).ln() * 0.66;
                    }
                }
                if initials {
                    rank -= 1.5;
                }
            }
            scores.push((rank, i));
        };
        if key.is_empty() {
            for i in 0..p.len() {
                score(i, false, false);
            }
            for &i in mix.keys().filter(|&&id| id >= p.len()) {
                score(i, false, false);
            }
        } else {
            let mut found = false;
            for i in self.prefix(&key, false) {
                score(i, false, false);
                found = true;
            }
            if code == "ko" && key.len() >= 2 {
                for i in self.prefix(&key, true) {
                    score(i, true, false);
                    found = true;
                }
            }
            // Bound fallback work to a single mistyped key in a real spelling.
            if !found && (3..=24).contains(&key.len()) && key.is_ascii() {
                let mut seen = HashSet::new();
                for (pos, c) in key.char_indices() {
                    for next in self
                        .alphabet
                        .iter()
                        .copied()
                        .filter(|a| a.is_ascii() && *a != c)
                        .chain(['\0'])
                    {
                        let mut alternate = key.clone();
                        if next == '\0' {
                            alternate.remove(pos);
                        } else {
                            alternate.replace_range(pos..pos + 1, &next.to_string());
                        }
                        for i in self.prefix(&alternate, false).take(6) {
                            if self.words[i].key == alternate && seen.insert(i) {
                                score(i, false, true);
                            }
                        }
                    }
                    if pos + 1 < key.len() {
                        let mut swap = key.as_bytes().to_vec();
                        swap.swap(pos, pos + 1);
                        let query = std::str::from_utf8(&swap).unwrap();
                        for i in self.prefix(query, false).take(3) {
                            if self.words[i].key == query && seen.insert(i) {
                                score(i, false, true);
                            }
                        }
                    }
                }
            }
        }
        let order = |a: &(f32, usize), b: &(f32, usize)| b.0.total_cmp(&a.0).then(a.1.cmp(&b.1));
        if scores.len() > 100 {
            scores.select_nth_unstable_by(100, order);
            scores.truncate(100);
        }
        scores.sort_unstable_by(order);
        let mut out = Vec::new();
        let mut seen = HashSet::new();
        for (_, i) in scores {
            let word = scripts::case(code, raw, &self.words[i].word);
            if seen.insert(word.clone()) {
                out.push(item(word, raw.len()));
            }
        }
        if !raw.is_empty() {
            if !seen.contains(&typed) {
                let exact = out
                    .first()
                    .is_some_and(|c| scripts::fold(code, &c.text) == key);
                let idx = if exact || code == "ja" || code == "ko" {
                    2
                } else {
                    1
                };
                out.insert(idx.min(out.len()), item(typed, raw.len()));
            }
            let mut extra = vec![];
            if let Some(symbol) = symbol {
                extra.push(symbol.to_owned());
            }
            if emoji {
                if let Some(group) = self.emoji.get(&key) {
                    extra.extend(group.iter().take(2).cloned());
                }
            }
            for (i, icon) in extra.into_iter().enumerate() {
                let at = 2 + i * 4;
                if i > 0 && at > out.len() {
                    break;
                }
                if !out.iter().any(|v| v.text == icon) {
                    out.insert(at.min(out.len()), item(icon, raw.len()));
                }
            }
        }
        out
    }
}

/// Additional aliases shared by older desktop versions. Prefer the current
/// mobile symbol table for spelling and punctuation conventions.
pub fn legacy_symbol(code: &str, key: &str) -> Option<&'static str> {
    let words = match code {
        "ja" => [
            "ぷらす",
            "まいなす",
            "いこーる",
            "ぱーせんと",
            "えん",
            "ほし",
            "はーと",
        ],
        "ko" => ["더하기", "빼기", "등호", "퍼센트", "원", "별", "하트"],
        "ru" => [
            "плюс",
            "минус",
            "равно",
            "процент",
            "рубль",
            "звезда",
            "сердце",
        ],
        "es" => [
            "mas",
            "menos",
            "igual",
            "porcentaje",
            "euro",
            "estrella",
            "corazon",
        ],
        "fr" => [
            "plus", "moins", "egal", "pourcent", "euro", "etoile", "coeur",
        ],
        "de" => [
            "plus", "minus", "gleich", "prozent", "euro", "stern", "herz",
        ],
        "pt" => [
            "mais",
            "menos",
            "igual",
            "porcentagem",
            "euro",
            "estrela",
            "coracao",
        ],
        _ => return None,
    };
    let i = words.iter().position(|w| scripts::fold(code, w) == key)?;
    Some(
        [
            "+",
            "−",
            "=",
            "%",
            match code {
                "ja" => "¥",
                "ko" => "₩",
                "ru" => "₽",
                _ => "€",
            },
            "★",
            "♥",
        ][i],
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn mobile_inference() {
        let Some(root) = std::env::var_os("PRELUDE_RELEASES") else {
            return;
        };
        let mut total = 0;
        let mut max_error = 0f32;
        for name in ["languages-stable-1", "languages-beta-6"] {
            let path = std::path::Path::new(&root).join(name);
            let raw = std::fs::read(path.join("manifest.json")).unwrap();
            let cat =
                crate::catalog::Catalog::verify(&raw, &crate::catalog::Trust::official(), None)
                    .unwrap();
            for (code, offer) in cat.languages {
                let file = format!("{}.plp", offer.sha);
                let data = std::fs::read(path.join(&file)).unwrap();
                assert_eq!(crate::catalog::digest(&data), offer.sha);
                let language = Language::parse(&code, offer.version, &data)
                    .unwrap_or_else(|e| panic!("{name} {code}: {e}"));
                let (query, want) = match code.as_str() {
                    "ja" => ("konnichiha", "こんにちは"),
                    "ko" => ("dkssudgktpdy", "안녕하세요"),
                    "fr" => ("bonjour", "bonjour"),
                    "de" => ("hallo", "hallo"),
                    "ru" => ("ghbdtn", "привет"),
                    "pt" => ("obrigado", "obrigado"),
                    "es" => ("hola", "hola"),
                    _ => unreachable!(),
                };
                let words = language.predict(query, "", true, None);
                assert!(
                    words.iter().take(5).any(|v| v.text.to_lowercase() == want),
                    "{name} {query}"
                );
                assert!(!language.predict("", "", true, None).is_empty());
                if let Some(refs) = std::env::var_os("PRELUDE_REFERENCE") {
                    let refbytes = std::fs::read(std::path::Path::new(&refs).join(&file)).unwrap();
                    let (words, tail) = refbytes.as_chunks::<4>();
                    assert!(tail.is_empty());
                    let mut expected = words.iter();
                    for model in [&language.candidates, &language.keyboard] {
                        for ids in [&[][..], &[2, 3, 5, 7, 11], &[4, 8, 0, 2, 1, 97891, 12]] {
                            let actual = model.next(ids);
                            assert!((actual.iter().sum::<f32>() - 1.).abs() < 1e-4);
                            for p in actual {
                                let gold = f32::from_be_bytes(*expected.next().unwrap());
                                max_error = max_error.max((p - gold).abs());
                                assert!((p - gold).abs() < 0.00002, "{name} {code}: {p} vs {gold}");
                                total += 1;
                            }
                        }
                    }
                    assert!(expected.next().is_none());
                }
            }
        }
        if total > 0 {
            eprintln!("Compared {total} probabilities, max absolute difference {max_error:e}");
        }
    }
}
