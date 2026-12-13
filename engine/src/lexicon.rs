//! 词典：词条 = 词 + 音节序列 + 词频。按"各音节首字母"建索引，
//! 同时支持全拼、简拼（bj→北京）和混合（beij→北京）。

use std::collections::HashMap;
use std::fs::File;
use std::io::{BufRead, BufReader};
use std::path::Path;

use crate::pinyin::Seg;

#[derive(Clone, Debug)]
pub struct Entry {
    pub word: String,
    pub syllables: Vec<String>,
    pub freq: u64,
    pub user: bool,
}

#[derive(Default)]
pub struct Lexicon {
    pub entries: Vec<Entry>,
    by_initials: HashMap<String, Vec<u32>>,
    /// 每个词的最大词频（多音字合并），用于 unigram
    pub word_freq: HashMap<String, u64>,
    pub total_freq: u64,
    index: HashMap<(String, String), u32>,
}

fn initials_key<'a, I: IntoIterator<Item = &'a str>>(sy: I) -> String {
    sy.into_iter().filter_map(|s| s.chars().next()).collect()
}

impl Lexicon {
    pub fn load(path: &Path) -> std::io::Result<Self> {
        let mut lex = Lexicon::default();
        for line in BufReader::new(File::open(path)?).lines() {
            let line = line?;
            let mut it = line.split('\t');
            let (Some(w), Some(py), Some(f)) = (it.next(), it.next(), it.next()) else {
                continue;
            };
            if !py.bytes().all(|b| b.is_ascii_lowercase() || b == b' ') {
                continue; // 注音异常的词条（如生僻字无拼音）
            }
            let syl: Vec<String> = py.split(' ').map(str::to_string).collect();
            lex.add(w, syl, f.parse().unwrap_or(1), false);
        }
        Ok(lex)
    }

    /// 新增或累加词条。user=true 为用户造词：系统已有的词条不改动（个人偏好由用户模型加权），
    /// 新词条标记为用户层，不计入系统总词频，忘词/清空/隐私模式时由引擎隐藏。
    pub fn add(&mut self, word: &str, syllables: Vec<String>, freq: u64, user: bool) {
        let key = (word.to_string(), syllables.join(" "));
        if let Some(&id) = self.index.get(&key) {
            if user {
                return;
            }
            let e = &mut self.entries[id as usize];
            e.freq += freq;
            let f = e.freq;
            self.bump_word(word, f);
        } else {
            let id = self.entries.len() as u32;
            self.by_initials
                .entry(initials_key(syllables.iter().map(String::as_str)))
                .or_default()
                .push(id);
            self.entries.push(Entry {
                word: word.to_string(),
                syllables,
                freq,
                user,
            });
            self.index.insert(key, id);
            // 用户词不可改变系统末词匹配，停用或撤销后连上下文查找也不能受其影响。
            if !user {
                self.bump_word(word, freq);
            }
        }
    }

    /// 用累加后的词条频次更新该词的最大频次，按差额更新总量（读音先验 freq/word_freq 不会超过 1）
    fn bump_word(&mut self, word: &str, f: u64) {
        let wf = self.word_freq.entry(word.to_string()).or_insert(0);
        if f > *wf {
            self.total_freq += f - *wf;
            *wf = f;
        }
    }

    /// 找出与切分片段序列完全对应的词条
    pub fn lookup<'a>(&'a self, segs: &[&Seg]) -> impl Iterator<Item = (u32, &'a Entry)> + 'a {
        let key = initials_key(segs.iter().map(|s| s.text()));
        let segs: Vec<Seg> = segs.iter().map(|s| (*s).clone()).collect();
        self.by_initials
            .get(&key)
            .map(|v| v.as_slice())
            .unwrap_or(&[])
            .iter()
            .map(move |&id| (id, &self.entries[id as usize]))
            .filter(move |(_, e)| {
                e.syllables.len() == segs.len()
                    && e.syllables.iter().zip(&segs).all(|(s, g)| g.matches(s))
            })
    }

    pub fn syllables(&self) -> impl Iterator<Item = String> + '_ {
        let mut set = std::collections::HashSet::new();
        for e in &self.entries {
            for s in &e.syllables {
                set.insert(s.clone());
            }
        }
        set.into_iter()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn repeated_add_keeps_word_freq_in_sync() {
        // 审计 A09：同一词条累加后，词频与总频同步，读音先验不超过 1
        let mut l = Lexicon::default();
        l.add("蓝", vec!["lan".into()], 1, false);
        l.add("蓝", vec!["lan".into()], 1, false);
        assert_eq!(
            (l.entries[0].freq, l.word_freq["蓝"], l.total_freq),
            (2, 2, 2)
        );
        l.add("蓝", vec!["la".into()], 1, false); // 异音
        assert_eq!((l.word_freq["蓝"], l.total_freq), (2, 2));
        for e in &l.entries {
            assert!(e.freq <= l.word_freq[&e.word]);
        }
    }

    #[test]
    fn user_entries_do_not_touch_system_counts() {
        let mut l = Lexicon::default();
        l.add("你好", vec!["ni".into(), "hao".into()], 10, false);
        l.add("你好", vec!["ni".into(), "hao".into()], 1, true); // 系统已有：不改动
        assert_eq!((l.entries[0].freq, l.total_freq), (10, 10));
        l.add(
            "小猫星球",
            vec!["xiao".into(), "mao".into(), "xing".into(), "qiu".into()],
            1,
            true,
        );
        assert_eq!(l.total_freq, 10);
        assert!(l.entries[1].user);
    }
}
