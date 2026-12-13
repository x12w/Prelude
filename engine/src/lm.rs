//! 系统 n-gram 语言模型（词级 bigram，插值平滑）。
//!
//! log P(b|a) = log( λ_a · c(a,b)/c(a) + (1-λ_a) · P_uni(b) ),  λ_a = c(a)/(c(a)+K)
//! 原型用 bigram；正式版可换成 KenLM 风格的剪枝 trigram（二进制 mmap 格式）。

use std::collections::HashMap;
use std::fs::File;
use std::io::{BufRead, BufReader};
use std::path::Path;

use crate::lexicon::Lexicon;

#[derive(Default)]
pub struct NgramLm {
    /// 平滑强度：越大越信 unigram（语料小时应调大）
    pub k: f64,
    bigram: HashMap<String, HashMap<String, u32>>,
    left_total: HashMap<String, u32>,
    /// 后继词表（按次数降序），用于"联想"
    followers: HashMap<String, Vec<(String, u32)>>,
}

impl NgramLm {
    pub fn load(path: &Path) -> std::io::Result<Self> {
        let mut lm = NgramLm {
            k: 100.0,
            ..Default::default()
        };
        for line in BufReader::new(File::open(path)?).lines() {
            let line = line?;
            let mut it = line.split('\t');
            let (Some(a), Some(b), Some(c)) = (it.next(), it.next(), it.next()) else {
                continue;
            };
            let c: u32 = c.parse().unwrap_or(0);
            lm.bigram.entry(a.into()).or_default().insert(b.into(), c);
            *lm.left_total.entry(a.into()).or_default() += c;
            lm.followers
                .entry(a.into())
                .or_default()
                .push((b.into(), c));
        }
        for v in lm.followers.values_mut() {
            v.sort_by_key(|entry| std::cmp::Reverse(entry.1));
            v.truncate(64);
        }
        Ok(lm)
    }

    pub fn unigram(&self, lex: &Lexicon, w: &str) -> f64 {
        let f = *lex.word_freq.get(w).unwrap_or(&1) as f64;
        (f / lex.total_freq.max(1) as f64).ln()
    }

    pub fn logp(&self, lex: &Lexicon, prev: Option<&str>, w: &str) -> f64 {
        let pu = self.unigram(lex, w).exp();
        let Some(a) = prev else { return pu.ln() };
        let ca = *self.left_total.get(a).unwrap_or(&0) as f64;
        if ca == 0.0 {
            return pu.ln();
        }
        let cab = self
            .bigram
            .get(a)
            .and_then(|m| m.get(w))
            .copied()
            .unwrap_or(0) as f64;
        let lam = ca / (ca + self.k);
        (lam * cab / ca + (1.0 - lam) * pu).ln()
    }

    pub fn followers(&self, a: &str) -> &[(String, u32)] {
        self.followers.get(a).map(|v| v.as_slice()).unwrap_or(&[])
    }
}
