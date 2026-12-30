//! Optional desktop preferences and user dictionaries. No files, network,
//! clipboard, or OS-specific focus handling in the core. A touch client never
//! invokes these hooks and a secure client never sends text to them.
use super::{calendar, data, number, Choice, Mode};
pub use calendar::Clock;
use std::{
    collections::{BTreeMap, HashMap},
    path::Path,
};

/// Per-method restrictions can narrow a global setting, never grant a
/// permission. English passthrough has no user-configurable profile.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Skip {
    pub context: bool,
    pub learn: bool,
    pub phrases: bool,
    pub interests: bool,
    pub word_pack: bool,
    pub emoji: bool,
    pub symbols: bool,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Settings {
    pub skip: [Skip; Mode::ALL.len()],
    // Candidate source changes invalidate clicks, while appearance changes do not.
    pub sources: u64,
    pub enabled: Vec<Mode>,
    /// Enabled methods included in the quick switch list, in menu order.
    pub cycle: Vec<Mode>,
    pub default: Mode,
    pub private: bool,
    pub emoji: bool,
    pub symbols: bool,
    pub tools: bool,
    pub clock: bool,
    pub english: bool,
    pub readings: bool,
    pub phrases: bool,
    pub learn: bool,
    /// Extend matching beyond the original code. Never enables recording.
    pub adaptive: bool,
    pub chat: bool,
    pub punctuation: bool,
    pub panel_preedit: bool,
    pub page_size: usize,
    pub context: bool,
    pub clipboard: bool,
    pub otp: bool,
}

impl Default for Settings {
    fn default() -> Self {
        let enabled = vec![Mode::Pinyin, Mode::EnglishPredict, Mode::Wubi];
        Self {
            skip: Default::default(),
            sources: 0,
            cycle: enabled.clone(),
            enabled,
            default: Mode::Pinyin,
            private: false,
            emoji: true,
            symbols: true,
            tools: true,
            clock: true,
            english: false,
            readings: true,
            phrases: true,
            learn: false,
            adaptive: true,
            chat: true,
            punctuation: true,
            // TSF historically kept the entire draft in the candidate window.
            panel_preedit: cfg!(windows),
            page_size: super::PAGE,
            context: true,
            clipboard: false,
            otp: false,
        }
    }
}

/// Visual preferences are separate from input state. Changing a color must
/// never cancel an active composition or invalidate a click.
#[repr(C)]
#[derive(Clone, Copy)]
pub struct Appearance {
    pub look: i32,
    pub accent: i32,
    pub theme: i32,
    pub font_size: i32,
    pub vertical: i32,
    pub quiet: i32,
    pub opaque: i32,
}
impl Default for Appearance {
    fn default() -> Self {
        Self {
            look: 0,
            accent: 0,
            theme: 0,
            font_size: 13,
            vertical: 0,
            quiet: 0,
            opaque: 0,
        }
    }
}
/// Short-lived view for local ranking on the editor thread. The only text
/// eligible for storage is sent separately after a successful commit.
pub struct Ranking<'a> {
    pub data: &'a super::Resources,
    pub mode: Mode,
    pub raw: &'a str,
    pub context: &'a str,
    pub remainder: bool,
    pub append_only: bool,
}

/// One conversion explicitly selected in the current editor. Never includes
/// text read from the application, an application ID or abandoned segments.
pub struct Selection {
    pub mode: Mode,
    pub raw: String,
    pub text: String,
    pub segmented: bool,
    /// An explicit choice other than the first suggested conversion.
    pub corrected: bool,
}

pub trait Desktop: Send + Sync {
    fn ui_language(&self) -> i32 {
        0
    }
    fn appearance(&self) -> Appearance {
        Appearance::default()
    }
    fn options(&self) -> Settings;
    fn now(&self) -> Option<Clock> {
        None
    }
    fn display(&self, _mode: Mode, raw: &str) -> String {
        raw.into()
    }
    /// All returned choices must be complete, nonempty UTF-8 strings.
    fn candidates(&self, _mode: Mode, _raw: &str, _context: &str, _private: bool) -> Vec<Choice> {
        Vec::new()
    }
    fn expressions(&self, _mode: Mode, _query: &str) -> Vec<String> {
        Vec::new()
    }
    fn promote(&self, _mode: Mode, _raw: &str, _context: &str, _items: &mut Vec<Choice>) {}
    fn picked(&self, _mode: Mode, _raw: &str, _text: &str) {}
    fn rank(&self, input: Ranking<'_>, items: &mut Vec<Choice>) {
        if !input.remainder && !input.append_only {
            self.promote(input.mode, input.raw, input.context, items);
        }
    }
    fn confirmed(&self, pick: &Selection, _previous: Option<&Selection>) -> bool {
        if pick.segmented {
            return false;
        }
        self.picked(pick.mode, &pick.raw, &pick.text);
        true
    }
}

impl Settings {
    pub fn skip(&self, mode: Mode) -> Skip {
        self.skip[mode as usize]
    }
    pub fn next(&self, mode: Mode) -> Mode {
        let list = if self.cycle.is_empty() {
            &self.enabled
        } else {
            &self.cycle
        };
        if let Some(index) = list.iter().position(|&m| m == mode) {
            list[(index + 1) % list.len()]
        } else {
            list.first().copied().unwrap_or(self.default)
        }
    }
}

pub(super) fn item(s: &str, n: usize) -> Choice {
    Choice {
        text: s.into(),
        consumed: n,
        hint: String::new(),
    }
}

pub(super) fn insert(list: &mut Vec<Choice>, at: usize, text: &str, n: usize) {
    if !text.is_empty() && !list.iter().any(|v| v.text == text) {
        list.insert(at.min(list.len()), item(text, n));
    }
}

pub(super) fn token(text: &str) -> bool {
    // English only adds a space after a real word. A keycap or ZWJ sequence
    // is one literal selection regardless of its number of Unicode scalars.
    text.bytes().any(|b| b.is_ascii_alphabetic())
        && text
            .chars()
            .all(|c| c.is_ascii_alphabetic() || matches!(c, '\'' | '’' | '-'))
}

/// Long tables stay packed and share their backing memory across clients.
/// Optional tables are independent; losing a table never disables Pinyin.
#[derive(Default)]
struct Rows {
    text: String,
    entries: Vec<u32>,
}
impl Rows {
    fn load(path: &Path) -> Option<Self> {
        let text = String::from_utf8(data::read_blob(path, 8 << 20).ok()?).ok()?;
        if text.contains(['\0', '\r']) {
            return None;
        }
        let mut offset = 0;
        let mut entries = Vec::new();
        let mut last = "";
        for row in text.split_inclusive('\n') {
            let (key, values) = row.trim_end_matches('\n').split_once('\t')?;
            if key.is_empty() || values.is_empty() || key <= last || row.len() > 4096 {
                return None;
            }
            entries.push(offset as u32);
            last = key;
            offset += row.len();
        }
        Some(Self { text, entries })
    }
    fn row(&self, i: usize) -> (&str, &str) {
        let start = self.entries[i] as usize;
        let end = self
            .entries
            .get(i + 1)
            .map_or(self.text.len(), |p| *p as usize);
        self.text[start..end]
            .trim_end_matches('\n')
            .split_once('\t')
            .unwrap()
    }
    fn get(&self, key: &str) -> Option<&str> {
        let i = self.entries.partition_point(|&start| {
            self.text[start as usize..].split_once('\t').unwrap().0 < key
        });
        if i == self.entries.len() {
            return None;
        }
        let (found, value) = self.row(i);
        (found == key).then_some(value)
    }
}

#[derive(Default)]
pub(super) struct Assist {
    names: HashMap<String, BTreeMap<String, Vec<String>>>,
    shapes: Rows,
    readings: Rows,
    ink: super::ink::Handwriting,
}

impl Assist {
    pub fn load(dir: &Path) -> Self {
        let mut result = Self {
            ink: super::ink::Handwriting::new(dir),
            shapes: Rows::load(&dir.join("shapes.tsv")).unwrap_or_default(),
            readings: Rows::load(&dir.join("hand-readings.tsv")).unwrap_or_default(),
            ..Self::default()
        };
        if let Some(text) = data::read_blob(&dir.join("assist.tsv"), 5 << 20)
            .ok()
            .and_then(|d| String::from_utf8(d).ok())
        {
            if let Some(rows) = text.strip_prefix("PreludeAssist1\n") {
                for row in rows.lines().take(80000) {
                    let mut values = row.split('\t');
                    if let (Some(group), Some(key)) = (values.next(), values.next()) {
                        if group.len() > 16 || key.len() > 256 || key.is_empty() {
                            continue;
                        }
                        let fields: Vec<_> = values
                            .take(4096)
                            .filter(|s| {
                                !s.is_empty() && s.len() <= 256 && !s.chars().any(char::is_control)
                            })
                            .map(String::from)
                            .collect();
                        if !fields.is_empty() {
                            result
                                .names
                                .entry(group.to_string())
                                .or_default()
                                .insert(key.to_string(), fields);
                        }
                    }
                }
            }
        }
        result
    }

    pub fn get(&self, group: &str, key: &str) -> &[String] {
        self.names
            .get(group)
            .and_then(|index| index.get(key))
            .map_or(&[], |v| v.as_slice())
    }

    pub fn reading(&self, word: &str) -> Option<&str> {
        self.readings.get(word)?.split('\t').next()
    }

    pub fn handwritten(&self, strokes: &[f32]) -> Option<Vec<char>> {
        self.ink.recognize(strokes, || {
            self.readings
                .entries
                .iter()
                .enumerate()
                .filter_map(|(i, _)| {
                    let (letter, value) = self.readings.row(i);
                    Some((
                        value.split_once('\t')?.1.to_string(),
                        letter.chars().next()?,
                    ))
                })
                .collect()
        })
    }

    fn components(&self, key: &str, out: &mut Vec<String>) {
        let key = key.replace('\'', "");
        if key.is_empty() || key.len() > 40 {
            return;
        }
        let mut add = |code: String| {
            if let Some(found) = self.shapes.get(&code) {
                for ch in found.chars().filter(|c| matches!(c, '一'..='鿿')).take(16) {
                    let word = ch.to_string();
                    if !out.contains(&word) {
                        out.push(word);
                    }
                }
            }
        };
        add(format!("c{key}"));
        let strokes: String = key
            .chars()
            .map(|c| match c {
                '1' => 'h',
                '2' => 's',
                '3' => 'p',
                '4' | 'd' => 'n',
                '5' => 'z',
                _ => c,
            })
            .collect();
        if strokes.chars().all(|c| "hspnz".contains(c)) {
            add(format!("s{strokes}"));
            add(format!("p{strokes}"));
        }
        let code = key
            .strip_prefix('＋')
            .or_else(|| key.strip_prefix('+'))
            .or_else(|| key.strip_prefix("0x"))
            .unwrap_or(&key);
        if (4..=6).contains(&code.len())
            && (key != code || code.bytes().any(|b| b.is_ascii_digit()))
            && code.bytes().all(|c| c.is_ascii_hexdigit())
        {
            if let Ok(value) = u32::from_str_radix(code, 16) {
                if let Some(ch) =
                    char::from_u32(value).filter(|c| !c.is_control() && !c.is_whitespace())
                {
                    if !matches!(value,0xad|0x61c|0x180e|0x200b..=0x200f|0x202a..=0x202e|0x2060..=0x206f|
                      0xe000..=0xf8ff|0xfdd0..=0xfdef|0xfe00..=0xfe0f|0xfeff|0xfff9..=0xfffb|0xe0000..)
                        && value & 0xffff < 0xfffe
                    {
                        out.push(ch.to_string());
                    }
                }
            }
        }
    }

    pub fn symbol_names(&self, code: &str) -> impl Iterator<Item = (&str, &str)> {
        self.names
            .get(&format!("sym-{code}"))
            .into_iter()
            .flatten()
            .filter_map(|(name, v)| Some((name.as_str(), v.first()?.as_str())))
    }

    pub fn lookup(&self, code: &str) -> Vec<String> {
        let mut values = vec![];
        let mut seen = std::collections::HashSet::new();
        let key = match code {
            "" | "emoji" | "bq" | "biaoqing" | "face" => "emoji1",
            "kaomoji" | "yanwenzi" => "ywz",
            "fuhao" => "fh",
            _ => code,
        };
        let groups = [
            "menu", "py", "en", "zh", "sym-zh", "sym-en", "sym-ja", "sym-ko", "sym-ru", "sym-es",
            "sym-fr", "sym-de", "sym-pt",
        ];
        for group in groups {
            for value in self.get(group, key) {
                if seen.insert(value) {
                    values.push(value.clone());
                }
                if values.len() >= 4096 {
                    return values;
                }
            }
        }
        if !values.is_empty() || key.chars().count() < 2 {
            return values;
        }
        // Prefix lookup is for the explicit expression panel only. Ordinary
        // conversions still require an exact match and never flood the list.
        let mut partial = Vec::new();
        for group in groups.into_iter().skip(1) {
            let Some(names) = self.names.get(group) else {
                continue;
            };
            for (name, list) in names
                .range(key.to_owned()..)
                .take_while(|(name, _)| name.starts_with(key))
                .take(48)
            {
                partial.push((name.chars().count(), list));
            }
        }
        partial.sort_by_key(|item| item.0);
        for (_, list) in partial {
            for value in list.iter().take(4) {
                if seen.insert(value) {
                    values.push(value.clone());
                }
                if values.len() >= 48 {
                    return values;
                }
            }
        }
        values
    }

    pub fn special(
        &self,
        raw: &str,
        prefs: &Settings,
        adapter: Option<&dyn Desktop>,
    ) -> Vec<Choice> {
        // A trailing '=' ends numeric entry so the next digit can select.
        // Consume it with the query, but keep Return's original spelling.
        let query = raw.strip_suffix('=').unwrap_or(raw);
        let code = &query[1..];
        let mut values = vec![];
        if raw.starts_with('u') {
            self.components(code, &mut values);
        } else if let Some(search) = code.strip_prefix('v') {
            values = self.lookup(search);
        } else if !calendar::numeric(code, &mut values) {
            if prefs.clock && (code.is_empty() || calendar::named(code, false).is_some()) {
                if let Some(now) = adapter.and_then(|d| d.now()) {
                    calendar::named_values(code, now, &mut values);
                }
            }
            if let Some((answer, approx)) = number::evaluate(code) {
                let display = if approx {
                    format!("≈{answer}")
                } else {
                    answer.clone()
                };
                values.push(display);
                values.push(format!(
                    "{}{}{answer}",
                    code.trim_end_matches('='),
                    if approx { "≈" } else { "=" }
                ));
                number::numerals(&answer, &mut values);
            } else {
                number::numerals(code, &mut values);
            }
        }
        if !code.is_empty() && (!values.is_empty() || !code.as_bytes()[0].is_ascii_alphabetic()) {
            values.push(code.into());
        }
        values.push(query.into());
        let mut seen = std::collections::HashSet::new();
        values
            .into_iter()
            .filter(|v| seen.insert(v.clone()))
            .map(|v| {
                let mut choice = item(&v, raw.len());
                if raw.starts_with('u') && prefs.readings {
                    if let Some(hint) = self.reading(&v) {
                        choice.hint = hint.to_owned();
                    }
                }
                choice
            })
            .collect()
    }

    pub fn enrich(&self, mode: Mode, raw: &str, opts: &Settings, out: &mut Vec<Choice>) {
        let skip = opts.skip(mode);
        let use_symbols = opts.symbols && !skip.symbols;
        let use_emoji = opts.emoji && !skip.emoji;
        if raw.is_empty() || !use_symbols && !use_emoji {
            return;
        }
        let key = raw.replace('\'', "").to_lowercase();
        let mut suggestions = Vec::new();
        let mut symbol = None;
        if mode == Mode::Pinyin {
            if use_symbols {
                for rule in self.get("symbol", &key) {
                    if let Some((reading, text)) = rule.split_once('|') {
                        let mut offset = 0;
                        if reading.split(' ').all(|part| {
                            if offset > 0 && raw.as_bytes().get(offset) == Some(&b'\'') {
                                offset += 1;
                            }
                            if !raw[offset..].starts_with(part) {
                                return false;
                            }
                            offset += part.len();
                            true
                        }) && offset == raw.len()
                        {
                            symbol = Some((if reading.contains(' ') { 1 } else { 2 }, text));
                            break;
                        }
                    }
                }
            }
            if use_emoji {
                suggestions.extend(self.get("py", &key).iter().take(12));
            }
        } else if mode == Mode::EnglishPredict {
            if use_emoji {
                suggestions.extend(self.get("en", &key).iter().take(12));
            }
            if use_symbols {
                symbol = self.get("sym-en", &key).first().map(|s| (1, s.as_str()));
            }
        }
        // An initial can stand for hundreds of characters. A distant reading
        // such as 饭 for "f" is not enough evidence to suggest a rice bowl.
        // Explicit pinyin names (e.g. zhu) retain both spaced emoji slots.
        let inferred = mode == Mode::Pinyin && suggestions.is_empty();
        if mode != Mode::EnglishPredict && (!inferred || key.len() > 1) {
            for c in out
                .iter()
                .take(if inferred { 3 } else { 18 })
                .filter(|v| v.consumed == raw.len() && v.hint.is_empty())
            {
                if use_emoji {
                    suggestions.extend(self.get("zh", &c.text).iter().take(3));
                }
                if use_symbols && mode == Mode::Wubi && symbol.is_none() {
                    symbol = self.get("sym-zh", &c.text).first().map(|v| (2, v.as_str()));
                }
            }
        }
        // Never turn an implicit space or boundary into a symbol selection.
        if out.is_empty() && (!suggestions.is_empty() || symbol.is_some()) {
            out.push(item(raw, raw.len()));
        }
        // Keep the first four conversion shortcuts stable (including partial
        // syllable picks such as ni'hao -> 4 你). English uses Tab/click.
        let mut position = if mode == Mode::EnglishPredict {
            2
        } else if inferred {
            7
        } else {
            4
        };
        if let Some((where_, text)) = symbol {
            insert(out, where_, text, raw.len());
            position = where_ + 3;
        }
        let max_icons = if inferred { 1 } else { 2 };
        let mut count = 0;
        for icon in suggestions {
            if out.iter().any(|s| s.text == *icon) {
                continue;
            }
            if count >= max_icons
                || count > 0 && position > out.len()
                || symbol.is_some() && out.len() < position
            {
                break;
            }
            // Don't hide the only whole phrase behind an icon on a
            // page of single characters and tap-only completions.
            let page = opts.page_size.clamp(3, super::PAGE);
            if mode == Mode::Pinyin
                && position < page
                && symbol.is_none()
                && count == 0
                && out.get(page - 1).is_some_and(|c| {
                    c.consumed == raw.len() && c.hint.is_empty() && c.text.chars().count() > 1
                })
                && !self.get("zh", &out[0].text).contains(icon)
                && out[..page - 1].iter().all(|c| {
                    c.consumed == raw.len() && (!c.hint.is_empty() || c.text.chars().count() == 1)
                })
            {
                position = page;
            }
            insert(out, position, icon, raw.len());
            count += 1;
            position += 4;
        }
    }
}

/// Only called on an explicit paste-panel request. Reject ambiguous messages
/// and avoid extracting part of a phone number, URL or long order ID.
pub fn otp(text: &str) -> Option<&str> {
    if text.len() > 2048 {
        return None;
    }
    let lower = text.to_ascii_lowercase();
    let tags = [
        "验证码",
        "校验码",
        "驗證碼",
        "动态码",
        "动态密码",
        "一次性密码",
        "verification code",
        "security code",
        "login code",
        "one-time",
        "passcode",
        "otp",
        "認証コード",
        "인증번호",
        "código",
        "code de vérification",
        "bestätigungscode",
        "код подтверждения",
    ];
    let near = |start: usize, end: usize| {
        tags.iter().any(|tag| {
            lower
                .match_indices(tag)
                .any(|(at, _)| at <= end + 36 && at + tag.len() + 36 >= start)
        })
    };
    let mut offset = 0;
    let mut result = None;
    for word in text.split(|c: char| !c.is_ascii_digit()) {
        let end = offset + word.len();
        if (4..=8).contains(&word.len()) && near(offset, end) {
            if result.is_some_and(|old| old != word) {
                return None;
            }
            result = Some(word);
        }
        offset = end + text.get(end..)?.chars().next().map_or(0, char::len_utf8);
    }
    result
}

#[test]
fn keep_the_only_phrase_visible_alongside_single_characters() {
    let mut assist = Assist::default();
    assist
        .names
        .entry("py".into())
        .or_default()
        .insert("yue".into(), vec!["🈷️".into()]);
    let mut opts = Settings::default();
    let mut words: Vec<_> = ["月", "越", "约", "曰", "余额", "悦"]
        .into_iter()
        .map(|s| Choice::new(s, 3))
        .collect();
    opts.page_size = 5;
    let mut row = words.clone();
    assist.enrich(Mode::Pinyin, "yue", &opts, &mut row);
    assert_eq!(row[4].text, "余额");
    assert_eq!(row[5].text, "🈷️");
    assert_eq!(row[6].text, "悦");
    // An icon associated with the first choice has direct evidence.
    assist
        .names
        .entry("zh".into())
        .or_default()
        .insert("月".into(), vec!["🈷️".into()]);
    assist.enrich(Mode::Pinyin, "yue", &opts, &mut words);
    assert_eq!(words[4].text, "🈷️");
    assert_eq!(words[5].text, "余额");
    assert_eq!(words.len(), 7);
}
