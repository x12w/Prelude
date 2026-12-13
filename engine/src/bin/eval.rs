//! 离线评测：cargo run --release --bin eval -- ../data [每组句数]
//!
//! 测试集 data/test.tsv（来源\t上文\t目标\t拼音）按评论划分，短句可能重复。
//! 指标：整句首选命中率（top1）、前三命中率（top3）、单次查询延迟。
//! 三组对比：A 纯 n-gram；B n-gram + 小型 Transformer；C 在 B 基础上用同领域前一半句子
//! 模拟用户输入（逐段选词、触发造词/词频学习），在后一半上评测。

use std::path::{Path, PathBuf};
use std::time::Instant;

use shurufa_engine::{Candidate, Engine};

struct Item {
    src: String,
    ctx: String,
    target: String,
    py: String,
}

fn load(dir: &Path) -> Vec<Item> {
    std::fs::read_to_string(dir.join("test.tsv"))
        .unwrap()
        .lines()
        .filter_map(|l| {
            let p: Vec<&str> = l.split('\t').collect();
            (p.len() == 4 && (4..=12).contains(&p[2].chars().count())).then(|| Item {
                src: p[0].into(),
                ctx: p[1].into(),
                target: p[2].into(),
                py: p[3].into(),
            })
        })
        .collect()
}

#[derive(Default)]
struct Stats {
    n: usize,
    top1: usize,
    top3: usize,
    ms: Vec<f64>,
}

impl Stats {
    fn report(&mut self, name: &str) {
        self.ms.sort_by(|a, b| a.partial_cmp(b).unwrap());
        let avg = self.ms.iter().sum::<f64>() / self.ms.len().max(1) as f64;
        let p95 = self
            .ms
            .get(self.ms.len() * 95 / 100)
            .copied()
            .unwrap_or(0.0);
        println!(
            "{name:<34} n={:<5} top1={} ({:>5.1}%)  top3={} ({:>5.1}%)  延迟 avg={avg:.1}ms p95={p95:.1}ms",
            self.n,
            self.top1,
            100.0 * self.top1 as f64 / self.n.max(1) as f64,
            self.top3,
            100.0 * self.top3 as f64 / self.n.max(1) as f64
        );
    }
}

fn evaluate(eng: &mut Engine, items: &[&Item], st: &mut Stats) {
    for it in items {
        eng.set_context(&it.ctx);
        let t = Instant::now();
        let c = eng.query(&it.py);
        st.ms.push(t.elapsed().as_secs_f64() * 1000.0);
        let full = |c: &Candidate| c.text == it.target && c.consumed == it.py.len();
        st.n += 1;
        st.top1 += c.first().map_or(0, |c| full(c) as usize);
        st.top3 += c.iter().take(3).any(full) as usize;
        if std::env::var("SHOW").is_ok() && !c.first().is_some_and(full) && st.n < 60 {
            let top: Vec<String> = c
                .iter()
                .take(3)
                .map(|c| format!("{}({:.1})", c.text, c.score))
                .collect();
            println!("  ✗ [{}] {} → {}", it.ctx, it.target, top.join(" "));
        }
    }
}

/// 模拟用户把目标句打出来：首选正确就选；否则逐段选与目标前缀一致的最长候选。
fn simulate_typing(eng: &mut Engine, it: &Item) {
    eng.set_context(&it.ctx);
    let mut input = it.py.clone();
    let mut done = String::new();
    for _ in 0..12 {
        let cands = eng.query(&input);
        let rest = &it.target[done.len()..];
        let pick = cands
            .iter()
            .filter(|c| rest.starts_with(c.text.as_str()))
            .max_by_key(|c| c.text.len())
            .cloned();
        let Some(c) = pick else { return };
        done.push_str(&c.text);
        let r = eng.select(&input, &c);
        if r.commit.is_some() || r.remaining.is_empty() {
            return;
        }
        input = r.remaining;
    }
}

fn main() {
    let dir = PathBuf::from(std::env::args().nth(1).unwrap_or_else(|| "../data".into()));
    let per: usize = std::env::args()
        .nth(2)
        .and_then(|s| s.parse().ok())
        .unwrap_or(800);
    let items = load(&dir);
    let mut eng = Engine::open(&dir).unwrap();
    println!("测试句 {}，神经模型: {}", items.len(), eng.has_neural());

    let general: Vec<&Item> = items
        .iter()
        .step_by((items.len() / per).max(1))
        .take(per)
        .collect();

    let mut a = Stats::default();
    eng.config.alpha = 0.0;
    evaluate(&mut eng, &general, &mut a);
    a.report("A 纯 n-gram");

    // 按"目标整句是否出现在随附语料里"分组：见过的句子几乎都能命中，合在一起会高估效果
    let corpus: std::collections::HashSet<String> = std::fs::read_to_string(dir.join("corpus.txt"))
        .map(|t| t.lines().map(str::to_string).collect())
        .unwrap_or_default();
    if !corpus.is_empty() {
        let (seen, unseen): (Vec<&Item>, Vec<&Item>) = general
            .iter()
            .copied()
            .partition(|i| corpus.contains(&i.target));
        for (name, group) in [("语料里见过", &seen), ("语料里没见过", &unseen)] {
            for alpha in [0.0, 0.3] {
                if alpha > 0.0 && !eng.has_neural() {
                    continue;
                }
                let mut g = Stats::default();
                eng.config.alpha = alpha;
                evaluate(&mut eng, group, &mut g);
                g.report(&format!("  {name}（{} 句，α={alpha}）", group.len()));
            }
        }
        eng.config.alpha = 0.0;
    }

    if eng.has_neural() {
        for alpha in [0.3, 0.5, 0.7] {
            let mut b = Stats::default();
            eng.config.alpha = alpha;
            evaluate(&mut eng, &general, &mut b);
            b.report(&format!("B n-gram + Transformer (α={alpha})"));
        }
        eng.config.alpha = 0.3;
    }

    // 旧版即学即用基准单独显式启用，不把评测输入当成用户授权。
    eng.config.instant_learning = true;
    // 用户自适应：取酒店评论领域，前一半模拟输入，后一半评测
    let hotel: Vec<&Item> = items
        .iter()
        .filter(|i| i.src.starts_with("ChnSenti"))
        .collect();
    let half = hotel.len() / 2;
    let (learn, test) = hotel.split_at(half);
    let test: Vec<&Item> = test.iter().take(per).copied().collect();
    let mut before = Stats::default();
    evaluate(&mut eng, &test, &mut before);
    before.report("C0 酒店领域 学习前");
    let t = Instant::now();
    for it in learn {
        simulate_typing(&mut eng, it);
    }
    println!(
        "  模拟输入 {} 句用时 {:.1}s，学到造词 {} 个",
        learn.len(),
        t.elapsed().as_secs_f32(),
        eng.user.phrases.len()
    );
    let mut after = Stats::default();
    evaluate(&mut eng, &test, &mut after);
    after.report("C1 酒店领域 用户模型学习后");
    eng.config.privacy = true;
    let mut priv_ = Stats::default();
    evaluate(&mut eng, &test, &mut priv_);
    priv_.report("C2 同上但开隐私模式（不用用户数据）");
}
