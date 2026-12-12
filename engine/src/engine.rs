//! 预测引擎主流程：
//!
//! 输入码 ──切分──▶ 音节格 ──查词典──▶ 词边 ──┬─▶ 整句解码（beam Viterbi，n-gram + 用户模型）
//!                                          └─▶ 首词候选（附"后缀最优代价"，与整句同一尺度）
//!            ──合并去重──▶ 前 K 个 ──小型 Transformer 重排（与 n-gram 插值）──▶ 候选栏
//!
//! 打分（对数域）：
//!   base   = Σ[ lm(w|prev) + wu·ln(1+用户词频) + wb·ln(1+用户词对) + ws·ln(1+场景词频) − 简拼罚分 ] + 后缀代价
//!   final  = base − α·lm_part + α·nn(候选 | 上文)
//! 即在候选覆盖的部分用 α 把 n-gram 和神经模型插值，用户特征始终叠加。

use std::collections::HashMap;
use std::path::Path;

use crate::cloud::{CloudPredictor, CloudRequest, NoCloud};
use crate::lexicon::Lexicon;
use crate::lm::NgramLm;
use crate::neural::ContextScorer;
use crate::pinyin::{normalize, Seg, Syllabifier};
use crate::user::{now_secs, UserModel};

#[derive(Clone, Debug)]
pub struct Config {
    /// 神经模型插值系数，0 = 只用 n-gram
    pub alpha: f64,
    /// 用户 unigram / bigram / 场景分布与系统模型的最大插值权重
    pub w_user_uni: f64,
    pub w_user_bi: f64,
    pub w_scene: f64,
    /// 证据量达到多少时权重到一半（越小适应越快）
    pub user_evidence_half: f64,
    /// 输入中间的简拼（声母）罚分
    pub abbrev_penalty: f64,
    /// 输入末尾未打完音节的罚分
    pub tail_penalty: f64,
    /// 只覆盖部分输入的首词候选罚分
    pub partial_penalty: f64,
    pub beam: usize,
    /// 整句候选个数（N-best）
    pub nbest: usize,
    pub max_word_syllables: usize,
    /// 送入神经重排的候选数
    pub rerank_top: usize,
    /// 神经重排使用的上文字数（越长越准、越慢）
    pub nn_context_chars: usize,
    pub max_candidates: usize,
    /// 隐私模式：不学习、不记历史、不联网
    pub privacy: bool,
    pub cloud_enabled: bool,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            alpha: 0.3,
            w_user_uni: 0.15,
            w_user_bi: 0.35,
            w_scene: 0.1,
            user_evidence_half: 20.0,
            abbrev_penalty: 4.0,
            tail_penalty: 1.0,
            partial_penalty: 0.5,
            beam: 6,
            nbest: 6,
            max_word_syllables: 6,
            rerank_top: 16,
            nn_context_chars: 10,
            max_candidates: 30,
            privacy: false,
            cloud_enabled: false,
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub enum Source {
    Sentence,
    Word,
    Predict,
    Cloud,
}

#[derive(Clone, Debug)]
pub struct Candidate {
    pub text: String,
    /// 消耗的输入码字节数（部分上屏时用）
    pub consumed: usize,
    pub score: f64,
    pub source: Source,
    /// 神经重排时实际打分的文本（首词候选用其最佳整句）
    eval_text: String,
    entries: Vec<u32>,
    lm_part: f64,
}

#[derive(Clone, Copy)]
struct Edge {
    end: usize,
    entry: u32,
    n_abbrev: u8,
    tail: bool,
}

pub struct SelectResult {
    /// 整段输入完成时上屏的文本
    pub commit: Option<String>,
    /// 剩余未转换的输入码
    pub remaining: String,
}

pub struct Engine {
    pub config: Config,
    syl: Syllabifier,
    pub lex: Lexicon,
    lm: NgramLm,
    pub user: UserModel,
    neural: Option<Box<dyn ContextScorer>>,
    cloud: Box<dyn CloudPredictor>,
    context: String,
    last_word: Option<String>,
    scene: String,
    pending: Vec<u32>,
    pending_selections: usize,
}

impl Engine {
    /// data_dir 需包含 lexicon.tsv、bigram.tsv；若有 lm/model.onnx 则启用神经重排
    pub fn open(data_dir: &Path) -> std::io::Result<Self> {
        let lex = Lexicon::load(&data_dir.join("lexicon.tsv"))?;
        let lm = NgramLm::load(&data_dir.join("bigram.tsv"))?;
        let syl = Syllabifier::new(lex.syllables());
        #[allow(unused_mut)]
        let mut eng = Engine {
            config: Config::default(),
            syl,
            lex,
            lm,
            user: UserModel::default(),
            neural: None,
            cloud: Box::new(NoCloud),
            context: String::new(),
            last_word: None,
            scene: String::new(),
            pending: Vec::new(),
            pending_selections: 0,
        };
        #[cfg(feature = "neural")]
        {
            let dir = data_dir.join("lm");
            if dir.join("model.onnx").exists() {
                match crate::neural::TinyLmScorer::load(&dir, 32, eng.config.rerank_top) {
                    Ok(s) => eng.neural = Some(Box::new(s)),
                    Err(e) => eprintln!("神经模型加载失败，退回纯 n-gram: {e}"),
                }
            }
        }
        Ok(eng)
    }

    pub fn has_neural(&self) -> bool {
        self.neural.is_some()
    }
    pub fn set_neural(&mut self, n: Option<Box<dyn ContextScorer>>) {
        self.neural = n;
    }
    pub fn set_cloud(&mut self, c: Box<dyn CloudPredictor>) {
        self.cloud = c;
    }

    /// 场景标签，如 App 包名或 "chat" / "email" / "code"
    pub fn set_scene(&mut self, scene: &str) {
        self.scene = scene.to_string();
    }

    /// 前端提供光标前文本（前缀文本）。用最长词典词匹配末尾，得到 bigram 的前词。
    pub fn set_context(&mut self, text: &str) {
        let chars: Vec<char> = text.chars().collect();
        self.context = chars[chars.len().saturating_sub(64)..].iter().collect();
        self.last_word = None;
        for k in (1..=4.min(chars.len())).rev() {
            let w: String = chars[chars.len() - k..].iter().collect();
            if self.lex.word_freq.contains_key(&w) {
                self.last_word = Some(w);
                break;
            }
        }
        self.pending.clear();
        self.pending_selections = 0;
    }

    pub fn context(&self) -> &str {
        &self.context
    }

    fn prev_word(&self) -> Option<String> {
        match self.pending.last() {
            Some(&id) => Some(self.lex.entries[id as usize].word.clone()),
            None => self.last_word.clone(),
        }
    }

    fn full_context(&self) -> String {
        let mut c = self.context.clone();
        for &id in &self.pending {
            c.push_str(&self.lex.entries[id as usize].word);
        }
        c
    }

    /// 用户自适应增益 = log P_mix − log P_sys，
    /// P_mix = (1−Σλ)·P_sys + λu·P_user(w) + λb·P_user(w|prev) + λs·P_scene(w)，λ 随证据量增长。
    /// 单独记账，这样神经插值只替换系统部分，用户适应始终保留。
    fn user_gain(&self, prev: Option<&str>, w: &str, lm: f64, now: u64) -> f64 {
        if self.config.privacy {
            return 0.0;
        }
        let h = self.config.user_evidence_half;
        let ws = [
            self.config.w_user_uni,
            self.config.w_user_bi,
            self.config.w_scene,
        ];
        let p_sys = lm.exp();
        let mut mix = 0.0;
        let mut rest = 1.0;
        for ((p, n), w_max) in self
            .user
            .probs(prev, w, &self.scene, now)
            .into_iter()
            .zip(ws)
        {
            let lam = w_max * n / (n + h);
            mix += lam * p;
            rest -= lam;
        }
        (rest * p_sys + mix).ln() - lm
    }

    fn word_score(&self, prev: Option<&str>, e: &Edge, now: u64) -> (f64, f64) {
        let ent = &self.lex.entries[e.entry as usize];
        let w = &ent.word;
        let lm = self.lm.logp(&self.lex, prev, w);
        // 读音先验 log P(拼音 | 词)：多音字的少见读音降权（不参与神经插值，始终保留）
        let reading = (ent.freq as f64 / *self.lex.word_freq.get(w).unwrap_or(&1) as f64).ln();
        let mut s = lm + reading - self.config.abbrev_penalty * e.n_abbrev as f64;
        if e.tail {
            s -= self.config.tail_penalty;
        }
        s += self.user_gain(prev, w, lm, now);
        (s, lm)
    }

    fn edges(&self, input: &str) -> Vec<Vec<Edge>> {
        let lat = self.syl.lattice(input);
        let n = input.len();
        let mut out = vec![Vec::new(); n + 1];
        let mut segs: Vec<(usize, &Seg)> = Vec::new();
        for start in 0..n {
            if input.as_bytes()[start] == b'\'' {
                continue;
            }
            self.dfs(&lat, start, n, &mut segs, &mut out[start]);
        }
        out
    }

    fn dfs<'a>(
        &self,
        lat: &'a [Vec<(usize, Seg)>],
        pos: usize,
        n: usize,
        segs: &mut Vec<(usize, &'a Seg)>,
        out: &mut Vec<Edge>,
    ) {
        if segs.len() >= self.config.max_word_syllables {
            return;
        }
        for (j, seg) in &lat[pos] {
            if seg.text().is_empty() {
                // 分隔符只表示音节边界（xi'an → 西安），词可以跨过它
                if *j < n && !segs.is_empty() {
                    self.dfs(lat, *j, n, segs, out);
                }
                continue;
            }
            segs.push((*j, seg));
            let only: Vec<&Seg> = segs.iter().map(|(_, s)| *s).collect();
            let tail = *j == n && matches!(seg, Seg::Prefix(_));
            let n_abbrev = segs
                .iter()
                .filter(|(end, s)| matches!(s, Seg::Prefix(_)) && !(*end == n))
                .count() as u8;
            for (id, _) in self.lex.lookup(&only) {
                out.push(Edge {
                    end: *j,
                    entry: id,
                    n_abbrev,
                    tail,
                });
            }
            if *j < n {
                self.dfs(lat, *j, n, segs, out);
            }
            segs.pop();
        }
    }

    /// 主查询：返回排好序的候选
    pub fn query(&self, raw: &str) -> Vec<Candidate> {
        let input = normalize(raw);
        let n = input.len();
        if n == 0 {
            return Vec::new();
        }
        let now = now_secs();
        let edges = self.edges(&input);
        let is_sep = |i: usize| input.as_bytes()[i] == b'\'';

        // 后缀最优代价（unigram + 用户词频），用来把"首词候选"和整句放到同一尺度
        let mut suf = vec![f64::NEG_INFINITY; n + 1];
        suf[n] = 0.0;
        for i in (0..n).rev() {
            if is_sep(i) {
                suf[i] = suf[i + 1];
                continue;
            }
            for e in &edges[i] {
                if suf[e.end].is_finite() {
                    let (s, _) = self.word_score(None, e, now);
                    suf[i] = suf[i].max(s + suf[e.end]);
                }
            }
        }

        // 整句：beam Viterbi，状态 = 末词
        #[derive(Clone)]
        struct St {
            score: f64,
            lm: f64,
            back: Option<(usize, usize)>,
            entry: Option<u32>,
        }
        let prev0 = self.prev_word();
        let mut dp: Vec<Vec<St>> = vec![Vec::new(); n + 1];
        dp[0].push(St {
            score: 0.0,
            lm: 0.0,
            back: None,
            entry: None,
        });
        for i in 0..n {
            if dp[i].is_empty() {
                continue;
            }
            dp[i].sort_by(|a, b| b.score.partial_cmp(&a.score).unwrap());
            dp[i].truncate(self.config.beam);
            if is_sep(i) {
                let moved: Vec<St> = (0..dp[i].len())
                    .map(|k| St {
                        back: Some((i, k)),
                        entry: None,
                        ..dp[i][k].clone()
                    })
                    .collect();
                dp[i + 1].extend(moved);
                continue;
            }
            for e in &edges[i] {
                if !suf[e.end].is_finite() {
                    continue;
                }
                for k in 0..dp[i].len() {
                    let st = &dp[i][k];
                    // 沿回溯指针找到该状态的末词（跳过分隔符状态）
                    let (mut pi, mut pk, mut prev_id) = (i, k, None);
                    loop {
                        let s = &dp[pi][pk];
                        if let Some(id) = s.entry {
                            prev_id = Some(id);
                            break;
                        }
                        match s.back {
                            Some((a, b)) => (pi, pk) = (a, b),
                            None => break,
                        }
                    }
                    let prev = match prev_id {
                        Some(id) => Some(self.lex.entries[id as usize].word.clone()),
                        None => prev0.clone(),
                    };
                    let (s, lm) = self.word_score(prev.as_deref(), e, now);
                    let ns = St {
                        score: st.score + s,
                        lm: st.lm + lm,
                        back: Some((i, k)),
                        entry: Some(e.entry),
                    };
                    dp[e.end].push(ns);
                }
            }
        }
        dp[n].sort_by(|a, b| b.score.partial_cmp(&a.score).unwrap());

        // N-best 整句：回溯 dp[n] 中所有状态，按文本去重；同时记下每个首词的最佳整句
        let mut cands: Vec<Candidate> = Vec::new();
        let mut best_by_first: HashMap<u32, (f64, String, f64)> = HashMap::new();
        let mut seen_sent = std::collections::HashSet::new();
        for st in &dp[n] {
            let mut entries = Vec::new();
            let mut cur = st.clone();
            loop {
                if let Some(id) = cur.entry {
                    entries.push(id);
                }
                match cur.back {
                    Some((i, k)) => cur = dp[i][k].clone(),
                    None => break,
                }
            }
            entries.reverse();
            let Some(&first) = entries.first() else {
                continue;
            };
            let text: String = entries
                .iter()
                .map(|&id| self.lex.entries[id as usize].word.as_str())
                .collect();
            best_by_first
                .entry(first)
                .or_insert((st.score, text.clone(), st.lm));
            if entries.len() > 1
                && seen_sent.len() < self.config.nbest
                && seen_sent.insert(text.clone())
            {
                cands.push(Candidate {
                    eval_text: text.clone(),
                    text,
                    consumed: n,
                    score: st.score,
                    source: Source::Sentence,
                    entries,
                    lm_part: st.lm,
                });
            }
        }

        // 首词候选。unigram 后缀估计偏乐观，用最优整句分校准
        let gap = match dp[n].first() {
            Some(top) if suf[0].is_finite() => (suf[0] - top.score).max(0.0),
            _ => 0.0,
        };
        let first = (0..n).find(|&i| !is_sep(i)).unwrap_or(0);
        for e in &edges[first] {
            if !suf[e.end].is_finite() {
                continue;
            }
            let (s, lm) = self.word_score(prev0.as_deref(), e, now);
            // 只覆盖部分输入的词还需要再选一次，略降权；同分时整句优先
            let partial = if e.end < n {
                self.config.partial_penalty
            } else {
                0.0
            };
            // 有完整路径的用路径分；被 beam 剪掉的用 unigram 后缀估计，并扣掉估计偏差 gap
            // 神经重排时，有路径的首词按其整句打分（与整句候选同口径）
            let word = self.lex.entries[e.entry as usize].word.clone();
            let (est, eval_text, lm_part) = match best_by_first.get(&e.entry) {
                Some((p, t, l)) => (*p, t.clone(), *l),
                None => (s + suf[e.end] - gap, word.clone(), lm),
            };
            cands.push(Candidate {
                text: word,
                eval_text,
                consumed: e.end,
                score: est - partial,
                source: Source::Word,
                entries: vec![e.entry],
                lm_part,
            });
        }

        // 去重（同文本保留高分）并排序
        let mut best: HashMap<String, Candidate> = HashMap::new();
        for c in cands {
            match best.get(&c.text) {
                Some(o) if o.score >= c.score => {}
                _ => {
                    best.insert(c.text.clone(), c);
                }
            }
        }
        let mut cands: Vec<Candidate> = best.into_values().collect();
        cands.sort_by(|a, b| b.score.partial_cmp(&a.score).unwrap());
        self.rerank(&mut cands);
        cands.truncate(self.config.max_candidates);
        cands
    }

    fn rerank(&self, cands: &mut [Candidate]) {
        let (Some(nn), a) = (&self.neural, self.config.alpha) else {
            return;
        };
        if a <= 0.0 {
            return;
        }
        let full = self.full_context();
        let chars: Vec<char> = full.chars().collect();
        let ctx: String = chars[chars.len().saturating_sub(self.config.nn_context_chars)..]
            .iter()
            .collect();
        let k = self.config.rerank_top.min(cands.len());
        let texts: Vec<&str> = cands[..k].iter().map(|c| c.eval_text.as_str()).collect();
        let scores = nn.score_batch(&ctx, &texts);
        for (c, s) in cands[..k].iter_mut().zip(scores) {
            c.score += a * (s as f64 - c.lm_part);
        }
        cands[..k].sort_by(|x, y| y.score.partial_cmp(&x.score).unwrap());
    }

    /// 用户选中候选。部分上屏时返回剩余输入码；整段完成时返回上屏文本并学习。
    pub fn select(&mut self, raw: &str, cand: &Candidate) -> SelectResult {
        let input = normalize(raw);
        self.pending.extend(&cand.entries);
        self.pending_selections += 1;
        let remaining = input[cand.consumed.min(input.len())..]
            .trim_start_matches('\'')
            .to_string();
        if !remaining.is_empty() {
            return SelectResult {
                commit: None,
                remaining,
            };
        }
        let entries = std::mem::take(&mut self.pending);
        let selections = std::mem::replace(&mut self.pending_selections, 0);
        let text: String = entries
            .iter()
            .map(|&id| self.lex.entries[id as usize].word.as_str())
            .collect();
        if !self.config.privacy {
            let now = now_secs();
            let mut prev = self.last_word.clone();
            for &id in &entries {
                let w = self.lex.entries[id as usize].word.clone();
                self.user.learn_word(prev.as_deref(), &w, &self.scene, now);
                prev = Some(w);
            }
            // 分多次选出的整句 → 学成新词（造词）
            if selections > 1 && entries.len() > 1 && text.chars().count() <= 8 {
                let syl: Vec<String> = entries
                    .iter()
                    .flat_map(|&id| self.lex.entries[id as usize].syllables.clone())
                    .collect();
                self.lex.add(&text, syl.clone(), 1, true);
                self.user.phrases.insert(text.clone(), syl);
                self.user
                    .learn_word(self.last_word.clone().as_deref(), &text, &self.scene, now);
            }
            self.user.learn_sentence(&text);
        }
        self.push_context(
            &text,
            entries
                .last()
                .map(|&id| self.lex.entries[id as usize].word.clone()),
        );
        SelectResult {
            commit: Some(text),
            remaining: String::new(),
        }
    }

    /// 直接上屏一段文本（联想候选、标点、外部粘贴等）
    pub fn commit_text(&mut self, text: &str) {
        if !self.config.privacy {
            let now = now_secs();
            if self.lex.word_freq.contains_key(text) {
                self.user
                    .learn_word(self.last_word.clone().as_deref(), text, &self.scene, now);
            }
        }
        let ctx = format!("{}{}", self.context, text);
        self.set_context(&ctx);
    }

    fn push_context(&mut self, text: &str, last: Option<String>) {
        let ctx = format!("{}{}", self.context, text);
        let chars: Vec<char> = ctx.chars().collect();
        self.context = chars[chars.len().saturating_sub(64)..].iter().collect();
        self.last_word = last;
    }

    /// 联想：输入为空时根据上文预测下一个词
    pub fn predict_next(&self, k: usize) -> Vec<Candidate> {
        let Some(prev) = self.prev_word() else {
            return Vec::new();
        };
        let now = now_secs();
        let mut seen: HashMap<String, Candidate> = HashMap::new();
        let mut words: Vec<String> = self
            .lm
            .followers(&prev)
            .iter()
            .map(|(w, _)| w.clone())
            .collect();
        if !self.config.privacy {
            words.extend(self.user.followers(&prev, now).into_iter().map(|(w, _)| w));
        }
        for w in words {
            let lm = self.lm.logp(&self.lex, Some(&prev), &w);
            let s = lm + self.user_gain(Some(&prev), &w, lm, now);
            seen.insert(
                w.clone(),
                Candidate {
                    eval_text: w.clone(),
                    text: w,
                    consumed: 0,
                    score: s,
                    source: Source::Predict,
                    entries: vec![],
                    lm_part: lm,
                },
            );
        }
        let mut v: Vec<Candidate> = seen.into_values().collect();
        v.sort_by(|a, b| b.score.partial_cmp(&a.score).unwrap());
        v.truncate(self.config.rerank_top.max(k));
        self.rerank(&mut v);
        v.truncate(k);
        v
    }

    /// 联网候选（前端在后台线程调用，不阻塞主查询）
    pub fn cloud_query(&self, raw: &str) -> Vec<Candidate> {
        if self.config.privacy || !self.config.cloud_enabled {
            return Vec::new();
        }
        let ctx = self.full_context();
        let ctx_tail: String = {
            let c: Vec<char> = ctx.chars().collect();
            c[c.len().saturating_sub(32)..].iter().collect()
        };
        let req = CloudRequest {
            input: raw,
            context: &ctx_tail,
            scene: &self.scene,
        };
        self.cloud
            .predict(&req)
            .into_iter()
            .map(|t| Candidate {
                eval_text: t.clone(),
                text: t,
                consumed: normalize(raw).len(),
                score: 0.0,
                source: Source::Cloud,
                entries: vec![],
                lm_part: 0.0,
            })
            .collect()
    }

    pub fn save_user(&self, path: &Path) -> std::io::Result<()> {
        self.user.save(path)
    }

    pub fn load_user(&mut self, path: &Path) -> std::io::Result<()> {
        self.user.load(path)?;
        let phrases: Vec<(String, Vec<String>)> = self
            .user
            .phrases
            .iter()
            .map(|(a, b)| (a.clone(), b.clone()))
            .collect();
        for (w, sy) in phrases {
            self.lex.add(&w, sy, 1, true);
        }
        Ok(())
    }

    /// 导出本地历史句子，供定期微调小模型
    pub fn export_history(&self, path: &Path) -> std::io::Result<()> {
        std::fs::write(path, self.user.history.join("\n"))
    }
}
