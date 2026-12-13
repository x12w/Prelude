//! 与安卓共用离线词表与后缀计数。静态表只读，个人信号单独计算。
use crate::lexicon::Lexicon;
use crate::review::History;
use std::collections::HashMap;
use std::sync::OnceLock;

#[derive(Default)]
struct Bucket {
    items: Vec<(&'static str, u32)>,
    total: u32,
}

type Links = HashMap<&'static str, Bucket>;
pub(crate) type Hints = HashMap<String, f64>;

pub(crate) struct Prediction {
    links: &'static Links,
    prefixes: HashMap<String, Vec<u32>>,
}

fn boost(scores: &mut Hints, key: &str, p: f64) {
    if p > 0.0 {
        let weight = scores.entry(key.to_string()).or_default();
        *weight = weight.max(p);
    }
}

pub(crate) fn at_start(ctx: &str) -> bool {
    for c in ctx.chars().rev() {
        if "。！？!?；;…\r\n".contains(c) {
            return true;
        }
        if !c.is_whitespace() && !"”’」』".contains(c) {
            return false;
        }
    }
    true
}

impl Prediction {
    pub fn install(lex: &mut Lexicon) -> Self {
        static TABLE: OnceLock<Links> = OnceLock::new();
        let links = TABLE.get_or_init(|| {
            let mut map = Links::new();
            for line in include_str!("../../prediction/context.tsv").lines() {
                let mut row = line.split('\t');
                let b = map.entry(row.next().unwrap()).or_default();
                let word = row.next().unwrap();
                let count: u32 = row.next().unwrap().parse().unwrap();
                b.items.push((word, count));
                b.total += count;
            }
            map
        });
        let mass = lex.total_freq as f64;
        let mut prefixes: HashMap<String, Vec<u32>> = HashMap::new();
        for line in include_str!("../../prediction/words.tsv").lines().skip(1) {
            let mut fields = line.split('\t');
            let word = fields.next().unwrap();
            let sy: Vec<_> = fields
                .next()
                .unwrap()
                .split(' ')
                .map(str::to_owned)
                .collect();
            let weight: f64 = fields.next().unwrap().parse().unwrap();
            let prior = (-10.0 - 1.75 * (sy.len() as f64 - 2.0)).exp();
            let freq = (mass * prior * weight / 30.0).round().max(1.0) as u64;
            lex.add(word, sy, freq, false);
        }
        for (id, entry) in lex.entries.iter().enumerate() {
            let sy = &entry.syllables;
            if sy.len() < 2 {
                continue;
            }
            let mut key = String::new();
            for syl in sy.iter().take(sy.len() - 1) {
                key.push_str(syl);
                if key.len() >= 2 {
                    prefixes.entry(key.clone()).or_default().push(id as u32);
                }
            }
        }
        for ids in prefixes.values_mut() {
            ids.sort_by_key(|&id| std::cmp::Reverse(lex.entries[id as usize].freq));
            ids.truncate(80);
            ids.shrink_to_fit();
        }
        Self { links, prefixes }
    }

    pub fn complete(&self, input: &str) -> &[u32] {
        self.prefixes
            .get(input)
            .map(Vec::as_slice)
            .unwrap_or_default()
    }

    pub fn transition(&self, prev: &str, word: &str, lm: f64) -> f64 {
        let Some(b) = self.links.get(prev) else {
            return 0.0;
        };
        let Some((_, n)) = b.items.iter().find(|(term, _)| *term == word) else {
            return 0.0;
        };
        (0.32 * (*n as f64 / (b.total as f64 + 100.0) / lm.exp().max(0.00001)).ln_1p()).min(1.8)
    }

    pub fn hints(&self, context: &str, next: bool, history: Option<&History>, now: u64) -> Hints {
        let text = context.trim();
        let mut scores = Hints::new();
        let start = at_start(context);
        if start {
            if let Some(b) = self.links.get("*") {
                for &(w, n) in &b.items {
                    boost(&mut scores, w, n as f64 / b.total as f64);
                }
            }
        } else {
            if next {
                let clause = text
                    .rsplit(|c: char| "，。！？：；、,.!?:; \n".contains(c))
                    .next()
                    .unwrap_or("");
                if let Some(b) = self.links.get(format!("!{clause}").as_str()) {
                    for &(w, n) in &b.items {
                        boost(&mut scores, w, 0.0038 * n as f64);
                    }
                }
            }
            for (k, (pos, _)) in text.char_indices().rev().take(6).enumerate() {
                let Some(b) = self.links.get(&text[pos..]) else {
                    continue;
                };
                let ratio = if next {
                    [0.025, 0.30, 1.0]
                } else {
                    [0.29, 0.95, 1.75]
                };
                for &(w, n) in &b.items {
                    boost(
                        &mut scores,
                        w,
                        ratio[k.min(2)] * n as f64 / (b.total as f64 + 54.0),
                    );
                }
            }
        }
        if let Some(h) = history {
            h.hints(text, start, next, now, &mut scores);
        }
        scores
    }
}
