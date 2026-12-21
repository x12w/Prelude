//! A user-authored phrase list and a separate, optional aggregate of
//! acknowledged choices. No surrounding text, editor names or clip contents.
use crate::{catalog::invalid, file, preferences::Preferences};
use shurufa_engine::{
    native::{Choice, Mode},
    review,
};
use std::{
    cmp::Reverse,
    collections::BTreeMap,
    fs::File,
    io::{self, Read, Write},
    path::Path,
    time::{SystemTime, UNIX_EPOCH},
};
pub const HISTORY: &str = "selections-v1.tsv";
pub const PHRASES: &str = "phrases-v1.tsv";
pub const LIMIT: usize = 8 << 20;
const RECENT: usize = 2048;
const MAX_PHRASES: usize = 20000;

pub fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn valid(mode: Mode, code: &str, text: &str, learn: bool) -> bool {
    if code.is_empty()
        || code.len() > 64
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
            && text != code
            && !review::sensitive(text)
            && !review::sensitive(&text.to_lowercase())
            && text
                .chars()
                .all(|c| c.is_alphabetic() || matches!(c, '-' | '\'' | '’')))
}

#[derive(Clone, Default)]
struct Pick {
    count: u32,
    last: u64,
    // The portable timestamp has second precision. Preserve selection order
    // within a second using the existing newest-first TSV row order.
    order: usize,
}
#[derive(Default)]
pub struct Table {
    rows: BTreeMap<(&'static str, String, String), Pick>,
}

impl Table {
    fn parse(&mut self, text: &str, history: bool) -> io::Result<()> {
        if text.len() > LIMIT {
            return Err(invalid("import exceeds 8 MiB"));
        }
        for (index, line) in text
            .trim_start_matches('\u{feff}')
            .lines()
            .filter(|s| !s.is_empty())
            .enumerate()
        {
            if line.starts_with('#') {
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
                    .filter(|v| *v <= now() + 86400)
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
            old.count = old.count.max(count);
            if last > old.last || old.order == 0 {
                old.last = last;
                old.order = usize::MAX - 1 - index;
            }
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
                table.parse(&text, history)?;
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => (),
            Err(e) => return Err(e),
        }
        Ok(table)
    }
    fn lines(&self) -> String {
        use std::fmt::Write;
        let mut out = String::new();
        let mut rows = self.rows.iter().collect::<Vec<_>>();
        if rows.first().is_some_and(|p| p.1.count > 0) {
            rows.sort_by_key(|(_, p)| Reverse((p.last, p.order, p.count)));
        }
        for ((lang, code, text), p) in rows {
            let _ = write!(out, "{lang}\t{code}\t{text}");
            if p.count != 0 {
                let _ = write!(out, "\t{}\t{}", p.count, p.last);
            }
            out.push('\n');
        }
        out
    }
    fn save(&self, path: &Path, durable: bool) -> io::Result<()> {
        let bytes = self.lines();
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
            matches.push((score, word));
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

pub fn record(dir: &Path, mode: Mode, raw: &str, word: &str) -> io::Result<()> {
    if !valid(mode, raw, word, true) {
        return Ok(());
    }
    let path = dir.join(HISTORY);
    let _guard = file::try_lock(&path)?;
    let prefs = Preferences::read(dir)?;
    if !prefs.flag("learn")
        || prefs.flag("private")
        || prefs.flag(&format!("skip.{}.learn", mode.code()))
    {
        return Ok(());
    }
    let mut table = Table::read(dir, true)?;
    let p = table
        .rows
        .entry((mode.code(), raw.into(), word.into()))
        .or_default();
    p.count = p.count.saturating_add(1);
    p.last = now();
    p.order = usize::MAX;
    if table.rows.len() > RECENT {
        if let Some((k, _)) = table
            .rows
            .iter()
            .min_by_key(|(_, p)| (p.last, p.order, p.count))
        {
            table.rows.remove(&k.clone());
        }
    }
    table.save(&path, false)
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
    let _guard = file::lock(&path)?;
    if action == "clear" {
        match std::fs::remove_file(&path) {
            Ok(()) => (),
            Err(e) if e.kind() == io::ErrorKind::NotFound => (),
            Err(e) => return Err(e),
        }
        return Ok(String::new());
    }
    let mut t = Table::read(dir, history)?;
    match action {
        "import" if !a.trim().is_empty() => t.parse(a, history)?,
        "add" if !history => {
            let mode = Mode::from_code(a).ok_or_else(|| invalid("invalid mode"))?;
            if mode == Mode::T9 || !valid(mode, b, c, false) {
                return Err(invalid("invalid code or word"));
            }
            t.rows
                .insert((mode.code(), b.into(), c.into()), Pick::default());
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
    t.save(&path, true)?;
    Ok(t.rows.len().to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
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
