//! 历史只保存在本地。授权使用不可变记录的身份，列表滚动不会误选同一行号的新记录。
use crate::{learning, prediction::Hints};
use std::io::{self, Write};
use std::sync::Arc;

#[derive(Debug)]
pub struct Record {
    text: String,
    reading: String,
    approved_at: u64,
}

pub use shurufa_decoder::review::{eligible, safe_han, sensitive};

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
            || (approve && self.selected.len() >= learning::REVIEW_LIMIT)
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
        let valid = learning::valid_reading(&row.text, reading);
        let at = timestamp_ms.parse::<u64>().unwrap_or(0) / 1000;
        let allowed =
            at != 0 && self.selected.len() < learning::REVIEW_LIMIT && eligible(&row.text);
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
            let age = now.saturating_sub(row.approved_at) / 604800 * 604800;
            let n = learning::decayed(1., age, learning::MONTH_SECONDS as f64);
            if n < 1.0 / 128.0 {
                continue;
            }
            if !next && row.phrase() {
                *evidence.entry(row.text.clone()).or_default() += 0.07 * n;
            }
            let first = learning::boundaries(&row.reading)
                .next()
                .map_or(0, |(_, end, _)| end);
            if start && next && !row.reading.is_empty() && first <= 4 {
                let word = row.text.chars().take(first).collect::<String>();
                *evidence.entry(word).or_default() += 0.22 * n;
            } else if !start {
                // 只取授权行内部的转移，绝不拼接任意两条记录。
                for (before, after) in learning::continuations(&row.text, &row.reading) {
                    let k = before
                        .chars()
                        .rev()
                        .zip(text.chars().rev())
                        .take_while(|(a, b)| a == b)
                        .count();
                    if k == 0 {
                        continue;
                    }
                    let word = after.chars().take(8).collect();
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
