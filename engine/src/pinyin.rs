//! 拼音切分：把连续字母串切成音节格（lattice）。
//!
//! 每个起点 i 给出若干条边 (j, Seg)：
//!   - `Seg::Full(s)`   完整音节，如 "hao"
//!   - `Seg::Prefix(p)` 不完整音节：声母简拼（"zh"/"b"）或输入末尾的半个音节（"zho"）
//!
//! 显式分隔符 `'` 强制断开。九键、双拼等方案只需替换本模块的切分规则，
//! 下游（词典匹配、打分）不变。

use std::collections::HashSet;

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub enum Seg {
    Full(String),
    Prefix(String),
}

impl Seg {
    pub fn text(&self) -> &str {
        match self {
            Seg::Full(s) | Seg::Prefix(s) => s,
        }
    }
    /// 该切分片段能否匹配词典里的某个音节
    pub fn matches(&self, syllable: &str) -> bool {
        match self {
            Seg::Full(s) => s == syllable,
            Seg::Prefix(p) => syllable.starts_with(p.as_str()),
        }
    }
}

pub struct Syllabifier {
    full: HashSet<String>,
    prefixes: HashSet<String>,
    max_len: usize,
}

pub(crate) const INITIALS: &[&str] = &[
    "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h", "j", "q", "x", "zh", "ch", "sh", "r",
    "z", "c", "s", "y", "w",
];

pub(crate) const UE_ALIASES: [(&str, &str); 2] = [("nue", "nve"), ("lue", "lve")];

impl Syllabifier {
    pub fn new<I: IntoIterator<Item = String>>(syllables: I) -> Self {
        let full: HashSet<String> = syllables.into_iter().collect();
        let mut prefixes = HashSet::new();
        for s in &full {
            for k in 1..s.len() {
                prefixes.insert(s[..k].to_string());
            }
        }
        for (typed, reading) in UE_ALIASES {
            if full.contains(reading) {
                prefixes.insert(typed[..2].to_string());
            }
        }
        let max_len = full.iter().map(|s| s.len()).max().unwrap_or(6);
        Syllabifier {
            full,
            prefixes,
            max_len,
        }
    }

    pub fn is_prefix(&self, s: &str) -> bool {
        self.prefixes.contains(s)
    }

    pub fn is_syllable(&self, s: &str) -> bool {
        self.reading(s).is_some()
    }

    // 只在匹配一个完整音节时接受 u 代替 ü，保留 nu + er 等其他切分。
    fn reading(&self, s: &str) -> Option<&String> {
        self.full.get(s).or_else(|| {
            let (_, reading) = UE_ALIASES.iter().find(|(typed, _)| *typed == s)?;
            self.full.get(*reading)
        })
    }

    /// 返回 lattice[i] = [(j, seg)]，j 为结束位置（不含）。
    pub fn lattice(&self, input: &str) -> Vec<Vec<(usize, Seg)>> {
        let b = input.as_bytes();
        let n = b.len();
        let mut lat = vec![Vec::new(); n + 1];
        for i in 0..n {
            if b[i] == b'\'' {
                lat[i].push((i + 1, Seg::Prefix(String::new()))); // 分隔符：空跳边
                continue;
            }
            for j in (i + 1)..=(i + self.max_len).min(n) {
                let piece = &input[i..j];
                if piece.contains('\'') {
                    break;
                }
                let at_end = j == n || b[j] == b'\'';
                if let Some(reading) = self.reading(piece) {
                    lat[i].push((j, Seg::Full(reading.clone())));
                } else if INITIALS.contains(&piece) || (at_end && self.prefixes.contains(piece)) {
                    lat[i].push((j, Seg::Prefix(piece.to_string())));
                }
            }
        }
        lat
    }
}

/// 只保留小写字母和分隔符
pub fn normalize(input: &str) -> String {
    input
        .chars()
        .filter_map(|c| match c {
            'a'..='z' | '\'' => Some(c),
            'A'..='Z' => Some(c.to_ascii_lowercase()),
            'ü' | 'Ü' => Some('v'),
            _ => None,
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn syl() -> Syllabifier {
        Syllabifier::new(
            ["ni", "hao", "xi", "an", "xian", "zhong", "guo", "ma"]
                .iter()
                .map(|s| s.to_string()),
        )
    }

    #[test]
    fn full_and_prefix() {
        let s = syl();
        let lat = s.lattice("nihao");
        assert!(lat[0].contains(&(2, Seg::Full("ni".into()))));
        assert!(lat[2].contains(&(5, Seg::Full("hao".into()))));
        // 声母简拼
        assert!(lat[2].contains(&(3, Seg::Prefix("h".into()))));
    }

    #[test]
    fn ambiguous_xian() {
        let lat = syl().lattice("xian");
        assert!(lat[0].contains(&(4, Seg::Full("xian".into()))));
        assert!(lat[0].contains(&(2, Seg::Full("xi".into()))));
        assert!(lat[2].contains(&(4, Seg::Full("an".into()))));
    }

    #[test]
    fn umlaut_e_variants_keep_other_paths() {
        let s = Syllabifier::new(["nve", "lve", "nu", "lu", "er", "e"].map(String::from));
        for (typed, reading) in [("nue", "nve"), ("lue", "lve")] {
            assert!(s.is_syllable(typed));
            assert!(s.is_prefix(&typed[..2]));
            assert!(s.lattice(typed)[0].contains(&(3, Seg::Full(reading.into()))));
        }
        assert_eq!(normalize("NÜElüe"), "nvelve");
        let lat = s.lattice("nuer");
        assert!(lat[0].contains(&(2, Seg::Full("nu".into()))));
        assert!(lat[2].contains(&(4, Seg::Full("er".into()))));
        assert!(s.lattice("lu'e")[0].iter().all(|(end, _)| *end <= 2));
    }

    #[test]
    fn separator_and_tail_prefix() {
        let lat = syl().lattice("xi'an");
        assert!(!lat[0].iter().any(|(j, _)| *j == 5));
        let lat = syl().lattice("zhon");
        assert!(lat[0].contains(&(4, Seg::Prefix("zhon".into()))));
    }
}
