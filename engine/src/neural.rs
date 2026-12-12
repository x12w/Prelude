//! 神经重排接口 + 基于 tract（纯 Rust ONNX 推理）的字级小型 Transformer 实现。
//!
//! 接口刻意做得很窄：给定上文和候选，返回 log P(候选 | 上文)。
//! 这样后端可以替换成 ONNX Runtime Mobile / Core ML / NNAPI / llama.cpp，引擎不需改动。

pub trait ContextScorer: Send {
    /// 返回 Σ log P(cand_i | context, cand_<i)
    fn score(&self, context: &str, cand: &str) -> f32 {
        self.score_batch(context, &[cand])[0]
    }
    /// 批量打分（一次前向），默认逐个调用
    fn score_batch(&self, context: &str, cands: &[&str]) -> Vec<f32>;
}

#[cfg(feature = "neural")]
pub use tract_impl::TinyLmScorer;

#[cfg(feature = "neural")]
mod tract_impl {
    use super::ContextScorer;
    use std::collections::HashMap;
    use std::path::Path;
    use tract_onnx::prelude::*;

    const PAD: i64 = 0;
    const UNK: i64 = 1;
    const BOS: i64 = 2;

    type Model = Arc<TypedRunnableModel>;

    pub struct TinyLmScorer {
        /// 多个序列长度档位的预编译模型，按本批最长序列选最短可用档
        plans: Vec<(usize, Model)>,
        stoi: HashMap<char, i64>,
        ctx: usize,
        batch: usize,
    }

    /// 词表外字符：用 <unk> 的概率再除以一个"生僻字数量"因子，避免生僻字被抬高
    const UNK_PENALTY: f32 = 8.0;

    impl TinyLmScorer {
        /// dir 下需有 model.onnx、vocab.txt（由 training/tiny_lm.py 导出）；batch 为一次前向的候选数
        pub fn load(dir: &Path, ctx: usize, batch: usize) -> TractResult<Self> {
            let mut plans = Vec::new();
            for len in [12, 20, ctx] {
                let len = len.min(ctx);
                if plans.iter().any(|(l, _)| *l == len) {
                    continue;
                }
                let m = tract_onnx::onnx()
                    .model_for_path(dir.join("model.onnx"))?
                    .with_input_fact(0, i64::fact([batch, len]).into())?
                    .into_optimized()?
                    .into_runnable()?;
                plans.push((len, m));
            }
            let vocab = std::fs::read_to_string(dir.join("vocab.txt"))?;
            let stoi = vocab
                .split('\n')
                .enumerate()
                .filter_map(|(i, s)| {
                    let mut cs = s.chars();
                    match (cs.next(), cs.next()) {
                        (Some(c), None) => Some((c, i as i64)),
                        _ => None, // 特殊符号
                    }
                })
                .collect();
            Ok(TinyLmScorer {
                plans,
                stoi,
                ctx,
                batch,
            })
        }

        fn ids(&self, s: &str) -> Vec<i64> {
            s.chars()
                .filter(|c| !c.is_whitespace())
                .map(|c| *self.stoi.get(&c).unwrap_or(&UNK))
                .collect()
        }
    }

    impl ContextScorer for TinyLmScorer {
        fn score_batch(&self, context: &str, cands: &[&str]) -> Vec<f32> {
            let ctx_all = self.ids(context);
            let mut out = Vec::with_capacity(cands.len());
            for chunk in cands.chunks(self.batch) {
                // 先算本批最长序列，挑最短的可用档位
                let need = chunk
                    .iter()
                    .map(|c| 1 + (c.chars().count() + ctx_all.len()).min(self.ctx - 1))
                    .max()
                    .unwrap_or(1);
                let (len, model) = self
                    .plans
                    .iter()
                    .find(|(l, _)| *l >= need)
                    .unwrap_or(self.plans.last().unwrap());
                let len = *len;
                let mut rows = vec![PAD; self.batch * len];
                let mut spans = Vec::new();
                for (r, cand) in chunk.iter().enumerate() {
                    let c = self.ids(cand);
                    let c = &c[..c.len().min(len - 1)];
                    let room = len - 1 - c.len();
                    let cx = &ctx_all[ctx_all.len().saturating_sub(room)..];
                    let row = &mut rows[r * len..(r + 1) * len];
                    row[0] = BOS;
                    row[1..1 + cx.len()].copy_from_slice(cx);
                    row[1 + cx.len()..1 + cx.len() + c.len()].copy_from_slice(c);
                    spans.push((1 + cx.len(), 1 + cx.len() + c.len()));
                }
                let input =
                    tract_ndarray::Array2::from_shape_vec((self.batch, len), rows.clone()).unwrap();
                let res = model.run(tvec!(Tensor::from(input).into()));
                let Ok(res) = res else {
                    out.extend(std::iter::repeat(0.0).take(chunk.len()));
                    continue;
                };
                let Ok(lp) = res[0].to_plain_array_view::<f32>() else {
                    out.extend(std::iter::repeat(0.0).take(chunk.len()));
                    continue;
                };
                for (r, (a, b)) in spans.into_iter().enumerate() {
                    let row = &rows[r * len..];
                    let s: f32 = (a..b)
                        .map(|p| {
                            let t = row[p];
                            lp[[r, p - 1, t as usize]] - if t == UNK { UNK_PENALTY } else { 0.0 }
                        })
                        .sum();
                    out.push(s);
                }
            }
            out
        }
    }
}
