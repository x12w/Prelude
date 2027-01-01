//! A user-authored phrase list and a separate, optional aggregate of
//! acknowledged choices. No surrounding text, editor names or clip contents.
use crate::{catalog::invalid, file, preferences::Preferences};
#[path = "learning.rs"]
mod learning;
#[path = "training.rs"]
mod training;
use shurufa_engine::{
    native::{desktop::Selection, Choice, Mode},
    review,
};
use std::{
    cmp::Reverse,
    collections::BTreeMap,
    fs::File,
    io::{self, Read, Write},
    path::Path,
    sync::OnceLock,
    time::{SystemTime, UNIX_EPOCH},
};
pub use training::MODEL;
pub const HISTORY: &str = "selections-v1.tsv";
pub const PHRASES: &str = "phrases-v1.tsv";
pub const LIMIT: usize = 8 << 20;
const RECENT: usize = 2048;
const MAX_PHRASES: usize = 20000;
const MAX_CODE: usize = 64;

// Older versions already skip TSV comments. Keep one local bit for a
// single explicit correction. No extra column in backups, no copy of
// the rejected candidate, and no implicit permission to train it.
const CORRECTED: &str = "# prelude: non-first";
#[derive(PartialEq, Eq)]
enum Format {
    Portable,
    Local,
    Review,
}

pub fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn valid(mode: Mode, code: &str, text: &str, learn: bool) -> bool {
    if code.is_empty()
        || code.len() > MAX_CODE
        || text.trim().is_empty()
        || text.len() > 256
        || text.chars().any(|c| {
            c.is_control() || matches!(c,'\u{2028}'..='\u{202e}'|'\u{2066}'..='\u{2069}'|'\u{feff}')
        })
    {
        return false;
    }
    if mode == Mode::English
        || code.starts_with(['\'', '-'])
        || code.contains("''")
        || !code.bytes().all(|b| match mode {
            Mode::T9 => matches!(b, b'2'..=b'9' | b'\''),
            Mode::Pinyin => b.is_ascii_lowercase() || b == b'\'',
            Mode::Wubi => code.len() <= 4 && b.is_ascii_lowercase(),
            _ => b.is_ascii_alphabetic() || matches!(b, b'\'' | b'-'),
        })
    {
        return false;
    }
    // History never holds URLs, numbers, emails, clipboard content or arbitrary
    // phrases. Explicit user-authored shortcuts have their own validation.
    !learn
        || (code.len() <= 40
            && text.chars().count() <= 24
            && (text != code || mode == Mode::EnglishPredict || mode.foreign())
            && !review::sensitive(text)
            && (!text.chars().any(char::is_uppercase) || !review::sensitive(&text.to_lowercase()))
            && text
                .chars()
                .all(|c| c.is_alphabetic() || matches!(c, '-' | '\'' | '’')))
}

// Only the desktop editor accepts pasted padding and uppercase Chinese
// codes. Keep Shift significant for Korean and other methods. File imports
// and the existing add command require canonical codes.
fn phrase_code(mode: Mode, raw: &str, text: &str, manual: bool) -> io::Result<String> {
    let raw = if manual { raw.trim() } else { raw };
    if raw.len() > MAX_CODE || mode == Mode::T9 {
        return Err(invalid("invalid phrase code"));
    }
    let mut code = raw.to_owned();
    if manual && matches!(mode, Mode::Pinyin | Mode::Wubi) {
        code.make_ascii_lowercase();
    }
    if !valid(mode, &code, text, false) {
        return Err(invalid("invalid code or word"));
    }
    Ok(code)
}

#[derive(Clone, Default)]
struct Pick {
    count: u32,
    last: u64,
    // The portable timestamp has second precision. Preserve selection order
    // within a second using the existing newest-first TSV row order.
    order: usize,
    corrected: bool,
    /// Derived only in memory. Removing the row also forgets every variant.
    reading: OnceLock<Option<Vec<String>>>,
    folded: OnceLock<String>,
    // Transient associations are never serialized or exported.
    links: Option<Box<learning::Links>>,
    // None = unreviewed, zero = approved but not trained yet.
    weight: Option<u16>,
}
impl Pick {
    fn trained(&self) -> bool {
        self.weight.unwrap_or(0) > 0
    }
    fn trusted(&self) -> bool {
        self.weight.unwrap_or(0) >= 128
    }
    // Preserve an immediate correction even when the previous spelling has
    // established personal evidence. A frequency-only profile opts out.
    fn boost(&self, age: u64, window: u64, newest: (u64, usize)) -> u16 {
        if age < window.min(900) && newest == (self.last, self.order) {
            u16::MAX
        } else {
            self.weight.unwrap_or(0)
        }
    }
}
// A user can define several phrases for the same code, in several methods.
// All three fields are validated and exclude tabs. The key is for restoring
// a selection, never for parsing a row or granting a write.
pub(crate) fn record_key(mode: &str, code: &str, text: &str) -> String {
    format!("{mode}\t{code}\t{text}")
}

/// A validated entry for settings and portable export. Never expose
/// transient learning links, correction flags or model weights to the UI.
pub(crate) struct Record<'a> {
    pub mode: &'static str,
    pub code: &'a str,
    pub text: &'a str,
    pub count: u32,
    pub last: u64,
    pub review: u8,
    corrected: bool,
}

#[derive(Default)]
pub struct Table {
    rows: BTreeMap<(&'static str, String, String), Pick>,
    // Only the derived pronunciations depend on the current dictionary.
    readings: Option<shurufa_engine::native::DictionaryId>,
    // Newest confirmed choice in each input method. A switch to another
    // language must not advance the short-lived correction in this one.
    newest: OnceLock<[(u64, usize); Mode::ALL.len()]>,
    order: usize,
    trained_at: u64,
    only_trained: bool,
    mixed_english: bool,
}

impl Table {
    pub fn configure(&mut self, only_trained: bool, mixed_english: bool) {
        if self.only_trained != only_trained || self.mixed_english != mixed_english {
            self.newest.take();
            self.only_trained = only_trained;
            self.mixed_english = mixed_english;
        }
    }

    // Disabled English suggestions and unreviewed rows must not steal
    // the correction bonus from the last eligible choice.
    fn latest(&self, mode: Mode) -> (u64, usize) {
        self.newest.get_or_init(|| {
            let mut latest = [(0, 0); Mode::ALL.len()];
            for ((lang, _, word), p) in &self.rows {
                if let Some(m) = Mode::from_code(lang) {
                    if p.count != 0 && self.permits(m, word, p) {
                        let slot = &mut latest[m as usize];
                        *slot = (*slot).max((p.last, p.order));
                    }
                }
            }
            latest
        })[mode as usize]
    }

    fn permits(&self, mode: Mode, word: &str, pick: &Pick) -> bool {
        // Phrases are explicitly user-authored and have no selection count.
        // Learned English completions in Pinyin follow the mixed-input
        // switch, even if they were approved or imported on another device.
        pick.count == 0
            || ((!self.only_trained || pick.trained())
                && (mode != Mode::Pinyin || self.mixed_english || !word.is_ascii()))
    }

    pub fn forget_links(&mut self, mode: Option<Mode>) {
        for ((lang, ..), p) in &mut self.rows {
            if mode.is_none_or(|m| m.code() == *lang) {
                p.links = None;
            }
        }
    }
    fn parse(&mut self, text: &str, history: bool) -> io::Result<()> {
        self.parse_rows(text, history, false)
    }
    fn parse_rows(&mut self, text: &str, history: bool, local: bool) -> io::Result<()> {
        if text.len() > LIMIT {
            return Err(invalid("import exceeds 8 MiB"));
        }
        self.newest.take();
        let latest = now() + 86400;
        let mut corrected = false;
        for (index, line) in text
            .trim_start_matches('\u{feff}')
            .lines()
            .filter(|s| !s.is_empty())
            .enumerate()
        {
            if line.starts_with('#') {
                corrected = local && history && line == CORRECTED;
                continue;
            }
            let mut fields = line.split('\t');
            let (lang, code, word) = (
                fields.next().unwrap(),
                fields.next().unwrap_or(""),
                fields.next(),
            );
            let (lang, code, word) = match word {
                Some(word) => (lang, code, word),
                None if !history => ("pinyin", lang, code),
                _ => return Err(invalid("missing column")),
            };
            let m =
                Mode::from_code(lang).ok_or_else(|| invalid("unsupported language or method"))?;
            if !valid(m, code, word, history) {
                return Err(invalid("invalid code or text"));
            }
            let (count, last) = if history {
                let count = fields
                    .next()
                    .and_then(|s| s.parse::<u32>().ok())
                    .filter(|v| *v > 0)
                    .ok_or_else(|| invalid("invalid selection count"))?;
                let last = fields
                    .next()
                    .and_then(|s| s.parse::<u64>().ok())
                    .filter(|v| *v <= latest)
                    .ok_or_else(|| invalid("invalid selection time"))?;
                (count, last)
            } else {
                (0, 0)
            };
            if fields.next().is_some() {
                return Err(invalid("unexpected column"));
            }
            let old = self
                .rows
                .entry((m.code(), code.into(), word.into()))
                .or_default();
            // Importing new counts must not grant permission to train them.
            if count > old.count || last > old.last {
                old.weight = None;
                old.corrected = corrected && count == 1 && m == Mode::Pinyin;
            }
            corrected = false;
            old.count = old.count.max(count);
            if last > old.last || old.order == 0 {
                old.last = last;
                old.order = usize::MAX / 2 - index;
            }
            self.order = self.order.max(old.order);
            if self.rows.len() > if history { RECENT } else { MAX_PHRASES } {
                return Err(invalid("too many entries"));
            }
        }
        Ok(())
    }
    pub fn read(dir: &Path, history: bool) -> io::Result<Self> {
        let path = dir.join(if history { HISTORY } else { PHRASES });
        let mut table = Self::default();
        match File::open(path) {
            Ok(f) => {
                let mut text = String::new();
                f.take(LIMIT as u64 + 1).read_to_string(&mut text)?;
                table.parse_rows(&text, history, true)?;
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => (),
            Err(e) => return Err(e),
        }
        Ok(table)
    }
    fn lines(&self) -> String {
        self.render(Format::Portable)
    }
    pub(crate) fn records(&self) -> impl Iterator<Item = Record<'_>> {
        let mut rows = self.rows.iter().collect::<Vec<_>>();
        if rows.first().is_some_and(|p| p.1.count > 0) {
            rows.sort_by_key(|(_, p)| Reverse((p.last, p.order, p.count)));
        }
        rows.into_iter().map(|((mode, code, text), p)| Record {
            mode,
            code,
            text,
            count: p.count,
            last: p.last,
            review: u8::from(p.weight.is_some()) + u8::from(p.trained()),
            corrected: p.corrected && p.count == 1,
        })
    }

    pub(crate) fn trained_at(&self) -> u64 {
        self.trained_at
    }

    fn render(&self, format: Format) -> String {
        use std::fmt::Write;
        let mut out = String::new();
        for row in self.records() {
            if format == Format::Local && row.corrected {
                let _ = writeln!(out, "{CORRECTED}");
            }
            let _ = write!(out, "{}\t{}\t{}", row.mode, row.code, row.text);
            if row.count != 0 {
                let _ = write!(out, "\t{}\t{}", row.count, row.last);
            }
            if format == Format::Review {
                let _ = write!(out, "\t{}", row.review);
            }
            out.push('\n');
        }
        out
    }
    fn save(&self, path: &Path, durable: bool) -> io::Result<()> {
        let bytes = self.render(Format::Local);
        if bytes.len() > LIMIT {
            return Err(invalid("file too large"));
        }
        file::atomic(path, durable, |out| out.write_all(bytes.as_bytes()))
    }
    pub fn promote(&self, mode: Mode, raw: &str, hours: u64, out: &mut Vec<Choice>) {
        if raw.is_empty() || self.rows.is_empty() {
            return;
        }
        let start = (mode.code(), raw.to_string(), String::new());
        let mut matches = Vec::new();
        let time = now();
        for ((lang, key, word), p) in self.rows.range(start..) {
            if *lang != mode.code() || key != raw {
                break;
            }
            if !self.permits(mode, word, p) {
                continue;
            }
            let age = time.saturating_sub(p.last);
            // Within the chosen time range, react immediately to a new choice.
            // Otherwise favor frequency and allow obsolete suggestions to fade.
            let score = if hours > 0 && age < hours * 3600 {
                (true, p.last, p.order, p.count, p.last)
            } else {
                (
                    false,
                    (p.count as u64 * 30) / (1 + age / 86400),
                    0,
                    p.count,
                    p.last,
                )
            };
            let boost = if p.count == 0 {
                0
            } else {
                p.boost(age, hours * 3600, self.latest(mode))
            };
            matches.push(((boost, score), word));
        }
        matches.sort_by_key(|(s, _)| Reverse(*s));
        for (_, word) in matches.into_iter().take(5).rev() {
            out.retain(|v| v.text != *word);
            out.insert(
                0,
                Choice {
                    text: word.clone(),
                    consumed: raw.len(),
                    hint: String::new(),
                },
            );
        }
    }
}

impl Table {
    /// The caller holds the non-blocking writer lock and has refreshed the
    /// table under that lock. Retain cached alignments of unchanged records.
    pub fn record(
        &mut self,
        dir: &Path,
        pick: &Selection,
        previous: Option<&Selection>,
        prefs: &Preferences,
    ) -> io::Result<bool> {
        let (mode, raw, word) = (pick.mode, pick.raw.as_str(), pick.text.as_str());
        if !valid(mode, raw, word, true) {
            return Ok(false);
        }
        let time = now();
        let prior = previous
            .and_then(|s| {
                let row = self
                    .rows
                    .get(&(mode.code(), s.raw.clone(), s.text.clone()))?;
                // The previous record must still exist and have been selected
                // in this process. An import/clear cannot resurrect an old link.
                (time.saturating_sub(row.last) <= 300 && self.permits(mode, &s.text, row))
                    .then_some(&row.links)?
                    .as_deref()
            })
            .map(learning::Links::weak);
        self.order = self.order.saturating_add(1);
        self.newest.take();
        let p = self
            .rows
            .entry((mode.code(), raw.into(), word.into()))
            .or_default();
        p.count = p.count.saturating_add(1);
        p.corrected = p.count == 1
            && mode == Mode::Pinyin
            && word.len() >= 6
            && (pick.corrected || pick.segmented);
        p.last = time;
        p.order = self.order;
        let links = p
            .links
            .get_or_insert_with(|| Box::new(learning::Links::new(word)));
        if let Some(previous) = prior {
            links.observe(previous, time);
        }
        let mut pruned = false;
        if self.rows.len() > RECENT {
            if let Some((k, _)) = self
                .rows
                .iter()
                .min_by_key(|(_, p)| (p.last, p.order, p.count))
            {
                pruned = self
                    .rows
                    .remove(&k.clone())
                    .is_some_and(|p| p.weight.is_some());
            }
        }
        // Revoke evicted rows before writing the new history. The same
        // spelling chosen again later must start unreviewed.
        if pruned {
            self.save_model(dir, false)?;
        }
        self.save(&dir.join(HISTORY), false)?;
        if self.due(prefs, time) && self.train(prefs, time) > 0 {
            self.save_model(dir, false)?;
        }
        Ok(true)
    }
}

pub fn command(
    dir: &Path,
    history: bool,
    action: &str,
    a: &str,
    b: &str,
    c: &str,
) -> io::Result<String> {
    let path = dir.join(if history { HISTORY } else { PHRASES });
    if action == "list" {
        return Ok(Table::read(dir, history)?.lines());
    }
    if history && matches!(action, "review" | "status") {
        let table = Table::with_model(dir)?;
        return Ok(if action == "review" {
            table.render(Format::Review)
        } else {
            table.status()
        });
    }
    let _guard = file::lock(&path)?;
    if history && matches!(action, "clear" | "reset") {
        training::clear(dir)?;
        if action == "reset" {
            return Ok(String::new());
        }
    }
    if action == "clear" {
        match std::fs::remove_file(&path) {
            Ok(()) => (),
            Err(e) if e.kind() == io::ErrorKind::NotFound => (),
            Err(e) => return Err(e),
        }
        return Ok(String::new());
    }
    let mut t = if history {
        Table::with_model(dir)?
    } else {
        Table::read(dir, false)?
    };
    let approved = t.approved();
    let mut saved = None;
    match action {
        "approve" | "revoke" | "train" if history => return t.review(dir, action, a, b, c),
        "import" if !a.trim().is_empty() => t.parse(a, history)?,
        "add" | "save" if !history => {
            let mode = Mode::from_code(a).ok_or_else(|| invalid("invalid mode"))?;
            let code = phrase_code(mode, b, c, action == "save")?;
            if action == "save" {
                saved = Some(record_key(a, &code, c));
            }
            t.rows
                .insert((mode.code(), code, c.into()), Pick::default());
            if t.rows.len() > MAX_PHRASES {
                return Err(invalid("phrase limit"));
            }
        }
        "remove" => {
            let mode = Mode::from_code(a).ok_or_else(|| invalid("invalid mode"))?;
            if t.rows.remove(&(mode.code(), b.into(), c.into())).is_none() {
                return Err(invalid("entry no longer exists"));
            }
        }
        _ => return Err(invalid("unknown operation")),
    }
    if history && approved != t.approved() {
        t.save_model(dir, true)?;
    }
    t.save(&path, true)?;
    Ok(saved.unwrap_or_else(|| t.rows.len().to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn typed_shortcuts_normalize_only_case_insensitive_codes() {
        let typed = |m, s| phrase_code(m, s, "输入", true);
        assert_eq!(typed(Mode::Pinyin, " Xi'An  ").unwrap(), "xi'an");
        assert_eq!(typed(Mode::Wubi, " WQiY").unwrap(), "wqiy");
        for mode in [Mode::Korean, Mode::EnglishPredict, Mode::German] {
            assert_eq!(typed(mode, " Rk ").unwrap(), "Rk");
        }
        for (mode, code) in [
            (Mode::English, "hello"),
            (Mode::T9, "234"),
            (Mode::Pinyin, "a b"),
            (Mode::Pinyin, "K"),
            (Mode::Wubi, "ABCDE"),
        ] {
            assert!(typed(mode, code).is_err());
        }
        assert!(phrase_code(Mode::Pinyin, "WX", "输入", false).is_err());
        assert!(phrase_code(Mode::Pinyin, "wx", "换\t列", true).is_err());
        assert!(phrase_code(Mode::Pinyin, "wx", " ", true).is_err());
    }

    #[test]
    fn correction_is_local_and_never_grants_training_permission() {
        let first = "pinyin\tjilu\t纪录\t1\t10\n";
        let second = "pinyin\tbishi\t鄙视\t1\t9\n";
        let local = format!("{CORRECTED}\n{first}{second}");
        let mut t = Table::default();
        t.parse_rows(&local, true, true).unwrap();
        let corrected = ("pinyin", "jilu".into(), "纪录".into());
        let accepted = ("pinyin", "bishi".into(), "鄙视".into());
        assert!(t.rows[&corrected].corrected);
        assert!(!t.rows[&accepted].corrected);
        assert_eq!(t.render(Format::Local), local);
        assert_eq!(t.lines(), format!("{first}{second}"));
        assert!(!t.render(Format::Review).contains(CORRECTED));
        assert_eq!(t.approved(), 0);
        t.parse("pinyin\tjilu\t纪录\t2\t12\n", true).unwrap();
        assert!(!t.render(Format::Local).contains(CORRECTED));
        let mut imported = Table::default();
        imported.parse(&local, true).unwrap();
        assert!(!imported.rows[&corrected].corrected);
        assert_eq!(imported.approved(), 0);
    }

    #[test]
    fn newest_choice_ignores_inactive_records_even_when_options_change() {
        let mut t = Table::default();
        t.parse(
            "pinyin\two\t我\t1\t9\npinyin\tshu\t树\t1\t10\npinyin\thel\thelp\t1\t11\n",
            true,
        )
        .unwrap();
        t.rows
            .get_mut(&("pinyin", "wo".into(), "我".into()))
            .unwrap()
            .weight = Some(100);
        t.configure(false, true);
        assert_eq!(t.latest(Mode::Pinyin).0, 11);
        t.configure(false, false);
        assert_eq!(t.latest(Mode::Pinyin).0, 10);
        t.configure(true, true);
        assert_eq!(t.latest(Mode::Pinyin).0, 9);
        t.configure(true, false);
        assert_eq!(t.latest(Mode::EnglishPredict), (0, 0));
    }

    #[test]
    fn most_recent_choice_wins_ties_without_inventing_timestamps() {
        let t = now();
        let original = format!("pinyin\tshi\t诗\t1\t{t}\npinyin\tshi\t是\t120\t{t}\n");
        let mut entries = Table::default();
        entries.parse(&original, true).unwrap();
        let mut out = vec![];
        entries.promote(Mode::Pinyin, "shi", 24, &mut out);
        assert_eq!(out[0].text, "诗");
        entries.promote(Mode::Pinyin, "shi", 0, &mut out);
        assert_eq!(out[0].text, "是");
        // Simulate another pick with the same wall clock time.
        entries
            .rows
            .get_mut(&("pinyin", "shi".into(), "是".into()))
            .unwrap()
            .order = usize::MAX;
        let mut reloaded = Table::default();
        reloaded.parse(&entries.lines(), true).unwrap();
        reloaded.promote(Mode::Pinyin, "shi", 1, &mut out);
        assert_eq!(out[0].text, "是");
        let mut unrelated = vec![];
        reloaded.promote(Mode::EnglishPredict, "shi", 24, &mut unrelated);
        assert!(unrelated.is_empty());
        let mut stale = Table::default();
        stale
            .parse(
                &original.replace(&t.to_string(), &(t - 7200).to_string()),
                true,
            )
            .unwrap();
        stale.promote(Mode::Pinyin, "shi", 1, &mut out);
        assert_eq!(out[0].text, "是");
    }
}
