//! 历史只保存在本地。授权使用不可变记录的身份，列表滚动不会误选同一行号的新记录。
use crate::prediction::Hints;
use std::io::{self, Write};
use std::sync::Arc;

#[derive(Debug)]
pub struct Record {
    text: String,
    reading: String,
    approved_at: u64,
}

pub fn eligible(text: &str) -> bool {
    safe_han(text, 16)
}

// Longer generated predictions still use the same exclusions. The history
// size limit is deliberately independent of the prediction window.
pub(crate) fn safe_han(text: &str, max_len: usize) -> bool {
    // Each character in this range occupies exactly three UTF-8 bytes.
    if !(2..=max_len).contains(&(text.len() / 3))
        || !text.chars().all(|c| ('一'..='鿿').contains(&c))
    {
        return false;
    }
    !sensitive(text)
}

// Context can include punctuation and ASCII, while a stored phrase cannot.
// Both paths use the same exclusions.
pub fn sensitive(text: &str) -> bool {
    if text.is_empty() {
        return false;
    }
    // A desktop profile may validate thousands of saved choices at once.
    // Test only exclusions starting at the current character. Keep the same
    // literal substring semantics, including overlapping terms.
    type Exclusions = std::collections::BTreeMap<char, Vec<&'static str>>;
    static EXCLUSIONS: std::sync::OnceLock<Exclusions> = std::sync::OnceLock::new();
    let words = EXCLUSIONS.get_or_init(|| {
        let mut map = Exclusions::new();
        for word in include_str!("../../prediction/exclusions.txt")
            .trim()
            .split('|')
        {
            if let Some(first) = word.chars().next() {
                map.entry(first).or_default().push(word);
            }
        }
        map
    });
    let numerals = "零〇一二三四五六七八九两兩幺壹贰叁肆伍陆柒捌玖";
    let (mut prev, mut repeated, mut digits) = ('\0', 0, 0);
    for (at, c) in text.char_indices() {
        if words
            .get(&c)
            .is_some_and(|terms| terms.iter().any(|w| text[at..].starts_with(w)))
        {
            return true;
        }
        repeated = if c == prev { repeated + 1 } else { 1 };
        digits = if numerals.contains(c) { digits + 1 } else { 0 };
        if repeated >= 3 || digits >= 3 {
            return true;
        }
        prev = c;
    }
    false
}

impl Record {
    pub fn text(&self) -> &str {
        &self.text
    }
    pub fn approved(&self) -> bool {
        self.approved_at != 0
    }
    pub(crate) fn syllables(&self) -> Vec<String> {
        self.reading.split([' ', '/']).map(str::to_owned).collect()
    }
    pub(crate) fn phrase(&self) -> bool {
        self.approved() && !self.reading.is_empty() && self.text.chars().count() <= 8
    }
}

#[derive(Default)]
pub struct History {
    rows: Vec<Arc<Record>>,
    selected: Vec<Arc<Record>>,
}

impl History {
    pub fn len(&self) -> usize {
        self.rows.len()
    }
    pub fn is_empty(&self) -> bool {
        self.rows.is_empty()
    }
    pub fn reviewable(&self) -> impl Iterator<Item = &Arc<Record>> {
        self.rows.iter().rev().filter(|r| eligible(&r.text))
    }
    pub(crate) fn approved(&self) -> &[Arc<Record>] {
        &self.selected
    }

    pub(crate) fn add(&mut self, text: &str, reading: &str, limit: usize) {
        if text.chars().count() < 2 || text.contains(['\r', '\n', '\t']) {
            return;
        }
        self.rows.push(Arc::new(Record {
            text: text.into(),
            reading: reading.into(),
            approved_at: 0,
        }));
        if self.rows.len() > limit {
            for old in self.rows.drain(..self.rows.len() - limit) {
                if old.approved() {
                    self.selected.retain(|r| !Arc::ptr_eq(r, &old));
                }
            }
        }
    }

    pub(crate) fn decide(&mut self, row: &Arc<Record>, approve: bool, now: u64) -> bool {
        if now == 0
            || row.approved() == approve
            || !eligible(&row.text)
            || (approve && self.selected.len() >= 512)
        {
            return false;
        }
        let Some(slot) = self.rows.iter_mut().find(|r| Arc::ptr_eq(r, row)) else {
            return false;
        };
        *slot = Arc::new(Record {
            text: row.text.clone(),
            reading: row.reading.clone(),
            approved_at: if approve { now } else { 0 },
        });
        if approve {
            self.selected.push(slot.clone());
        } else {
            self.selected.retain(|r| !Arc::ptr_eq(r, row));
        }
        true
    }

    // 文件中的 R 紧随对应的 H。旧 H 没有授权，缺失或不合法的拼音不进入词典。
    pub(crate) fn metadata(&mut self, timestamp_ms: &str, reading: &str) {
        let Some(row) = self.rows.last_mut() else {
            return;
        };
        let syllables = include_str!("../../prediction/syllables.txt");
        let valid = reading.split([' ', '/']).count() == row.text.chars().count()
            && reading
                .split([' ', '/'])
                .all(|s| syllables.split_whitespace().any(|py| py == s));
        let at = timestamp_ms.parse::<u64>().unwrap_or(0) / 1000;
        let allowed = at != 0 && self.selected.len() < 512 && eligible(&row.text);
        *row = Arc::new(Record {
            text: row.text.clone(),
            reading: if valid { reading.into() } else { String::new() },
            approved_at: if allowed { at } else { 0 },
        });
        if allowed {
            self.selected.push(row.clone());
        }
    }

    pub(crate) fn save(&self, f: &mut impl Write) -> io::Result<()> {
        for row in &self.rows {
            writeln!(f, "H\t{}", row.text)?;
            if row.approved() || !row.reading.is_empty() {
                writeln!(
                    f,
                    "R\t{}\t{}",
                    row.approved_at.saturating_mul(1000),
                    row.reading
                )?;
            }
        }
        Ok(())
    }

    pub(crate) fn hints(&self, text: &str, start: bool, next: bool, now: u64, scores: &mut Hints) {
        let mut evidence = Hints::new();
        for row in &self.selected {
            // 按过去的整周衰减。查询不会写回计数，也不会扩大授权范围。
            let days = (now.saturating_sub(row.approved_at) / 604800) as f64 * 7.0;
            let n = 0.5f64.powf(days / 30.0);
            if n < 1.0 / 128.0 {
                continue;
            }
            if !next && row.phrase() {
                *evidence.entry(row.text.clone()).or_default() += 0.07 * n;
            }
            let first = row
                .reading
                .split('/')
                .next()
                .unwrap_or_default()
                .split(' ')
                .count();
            if start && next && !row.reading.is_empty() && first <= 4 {
                let word = row.text.chars().take(first).collect::<String>();
                *evidence.entry(word).or_default() += 0.22 * n;
            } else if !start {
                // 只取授权行内部的转移，绝不拼接任意两条记录。
                for (pos, _) in row.text.char_indices().skip(1) {
                    let k = row.text[..pos]
                        .chars()
                        .rev()
                        .zip(text.chars().rev())
                        .take_while(|(a, b)| a == b)
                        .count();
                    if k == 0 {
                        continue;
                    }
                    let used = row.text[..pos].chars().count();
                    let end = row
                        .reading
                        .split('/')
                        .scan(0, |a, b| {
                            *a += b.split(' ').count();
                            Some(*a)
                        })
                        .find(|&end| end > used)
                        .unwrap_or(used + 2);
                    let word = row.text[pos..].chars().take((end - used).min(8)).collect();
                    *evidence.entry(word).or_default() += (if k == 1 { 0.11 } else { 0.7 }) * n;
                }
            }
        }
        for (key, val) in evidence {
            let v = scores.entry(key).or_default();
            *v = v.max(val.min(0.9));
        }
    }
}

#[cfg(test)]
mod exclusion_tests {
    #[test]
    fn indexed_exclusions_still_match_substrings_at_character_boundaries() {
        for word in include_str!("../../prediction/exclusions.txt")
            .trim()
            .split('|')
        {
            assert!(!word.is_empty());
            for s in [word.to_owned(), format!("开始{word}"), format!("a{word}🙂")] {
                assert!(super::sensitive(&s), "{s}");
            }
        }
        assert!(super::sensitive("壹二三"));
        assert!(super::sensitive("哈哈哈"));
        assert!(!super::sensitive("哈哈今天几点见"));
    }
}
