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
use crate::native::exact::ExactWords;
use crate::neural::ContextScorer;
use crate::pinyin::{normalize, Seg, Syllabifier, UE_ALIASES};
use crate::prediction::{at_start, Hints, Prediction};
use crate::review::Record;
use crate::user::{now_secs, UserModel};
use std::sync::Arc;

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
    /// 保留旧版的立即调频选项。默认只使用已确认的历史。
    pub instant_learning: bool,
    pub record_history: bool,
    pub offer_starters: bool,
    pub offer_next: bool,
    pub offer_completions: bool,
    pub cloud_enabled: bool,
    /// 纠错：输错一个键时仍给出候选
    pub correction: bool,
    pub edit_penalty: f64,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            alpha: 0.3,
            w_user_uni: 0.15,
            w_user_bi: 0.35,
            w_scene: 0.1,
            user_evidence_half: 20.0,
            abbrev_penalty: 2.0, // 简拼罚分（与安卓 Java 版一致；声母权重更高）
            tail_penalty: 1.0,
            partial_penalty: 0.5,
            beam: 6,
            nbest: 6,
            max_word_syllables: 6,
            rerank_top: 16,
            nn_context_chars: 10,
            max_candidates: 30,
            privacy: false,
            instant_learning: false,
            record_history: true,
            offer_starters: true,
            offer_next: true,
            offer_completions: true,
            cloud_enabled: false,
            correction: true,
            edit_penalty: 3.5,
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub enum Source {
    Sentence,
    Word,
    Predict,
    Completion,
    Cloud,
}

#[derive(Clone, Debug)]
pub struct Candidate {
    pub text: String,
    /// 消耗的输入码字节数（部分上屏时用）
    pub consumed: usize,
    pub score: f64,
    pub source: Source,
    /// 来自纠错变体
    pub corrected: bool,
    /// 神经重排时实际打分的文本（首词候选用其最佳整句）
    eval_text: String,
    revision: u64,
    entries: Vec<u32>,
    lm_part: f64,
}

#[derive(Clone, Copy)]
struct Edge {
    end: usize,
    entry: u32,
    n_abbrev: u8,
    tail: bool,
    // 前四个音节的实际结束位置（含其间的分隔符），仅用于分段选词。
    cuts: u32,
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
    prediction: Prediction,
    exact: Option<ExactWords>,
    pub user: UserModel,
    neural: Option<Box<dyn ContextScorer>>,
    cloud: Box<dyn CloudPredictor>,
    context: String,
    last_word: Option<String>,
    scene: String,
    revision: u64,
    pending: Vec<u32>,
    pending_selections: usize,
    syl_prefix_freq: HashMap<String, f64>,
}

impl Engine {
    /// data_dir 需包含 lexicon.tsv、bigram.tsv；若有 lm/model.onnx 则启用神经重排
    pub fn open(data_dir: &Path) -> std::io::Result<Self> {
        let mut lex = Lexicon::load(&data_dir.join("lexicon.tsv"))?;
        // Standalone bundles may keep all tables together. In a repository
        // checkout the optional tables live alongside data/ in prediction/.
        let tables = if data_dir.file_name().is_some_and(|name| name == "data")
            && !data_dir.join("common.tsv").is_file()
            && data_dir.with_file_name("prediction").is_dir()
        {
            data_dir.with_file_name("prediction")
        } else {
            data_dir.to_owned()
        };
        lex.supplement(&tables)?;
        let prediction = Prediction::install(&mut lex);
        let lm = NgramLm::load(&data_dir.join("bigram.tsv"))?;
        let syl = Syllabifier::new(lex.syllables());
        #[allow(unused_mut)]
        let mut eng = Engine {
            config: Config::default(),
            syl,
            lex,
            lm,
            prediction,
            exact: ExactWords::load(&tables.join("exact-zh.bin"), false).ok(),
            user: UserModel::default(),
            neural: None,
            cloud: Box::new(NoCloud),
            context: String::new(),
            last_word: None,
            scene: String::new(),
            revision: 0,
            pending: Vec::new(),
            pending_selections: 0,
            syl_prefix_freq: HashMap::new(),
        };
        eng.build_syl_prefix_freq();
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

    fn build_syl_prefix_freq(&mut self) {
        let mut sf: HashMap<String, f64> = HashMap::new();
        for e in &self.lex.entries {
            // Display-only long-tail readings have no observed key mass.
            if e.syllables.len() == 1 && e.freq > 0 {
                *sf.entry(e.syllables[0].clone()).or_default() += e.freq as f64;
            }
        }
        for (s, f) in sf {
            for k in 1..=s.len() {
                *self.syl_prefix_freq.entry(s[..k].to_string()).or_default() += f + 1.0;
            }
        }
        for (typed, reading) in UE_ALIASES {
            if let Some(&freq) = self.syl_prefix_freq.get(reading) {
                self.syl_prefix_freq.entry(typed.into()).or_insert(freq);
            }
        }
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
        if self.scene != scene {
            self.scene = scene.replace(['\t', '\n', '\r'], " ");
            self.set_context("");
        }
    }

    pub fn set_privacy(&mut self, on: bool) {
        if self.config.privacy != on {
            self.config.privacy = on;
            self.set_context("");
        }
    }

    /// 前端提供光标前文本（前缀文本）。用最长词典词匹配末尾，得到 bigram 的前词。
    pub fn set_context(&mut self, text: &str) {
        self.revision = self.revision.wrapping_add(1);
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
        if self.config.privacy || !self.config.instant_learning {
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

    /// 用户造词：隐私模式下不可见；用户模型里已没有这个词（忘词/清空）时也不可见
    fn hidden(&self, ent: &crate::lexicon::Entry) -> bool {
        ent.user
            && (self.config.privacy
                || !(self.config.instant_learning
                    && self.user.phrases.get(&ent.word) == Some(&ent.syllables)
                    || self.user.history.approved().iter().any(|row| {
                        row.phrase() && row.text() == ent.word && row.syllables() == ent.syllables
                    })))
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
        if let Some(prev) = prev {
            s += 1.6 * self.prediction.transition(prev, w, lm);
        }
        (s, lm)
    }

    fn edges(&self, input: &str) -> Vec<Vec<Edge>> {
        let lat = self.syl.lattice(input);
        let n = input.len();
        let mut out = vec![Vec::new(); n + 1];
        let mut segs: Vec<(usize, &Seg)> = Vec::new();
        for (start, edges) in out.iter_mut().take(n).enumerate() {
            if input.as_bytes()[start] == b'\'' {
                continue;
            }
            self.dfs(&lat, start, n, &mut segs, edges);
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
            let cuts = segs.iter().take(4).fold(
                0,
                |mask, &(end, _)| {
                    if end < 32 {
                        mask | (1 << end)
                    } else {
                        mask
                    }
                },
            );
            for (id, ent) in self.lex.lookup(&only) {
                if self.hidden(ent) {
                    continue;
                }
                out.push(Edge {
                    end: *j,
                    entry: id,
                    n_abbrev,
                    tail,
                    cuts,
                });
            }
            if *j < n {
                self.dfs(lat, *j, n, segs, out);
            }
            segs.pop();
        }
    }

    /// 主查询：原输入 + 纠错变体，合并后神经重排
    pub fn query(&self, raw: &str) -> Vec<Candidate> {
        if raw.is_empty() {
            return self.predict_next(self.config.max_candidates.min(12));
        }
        let input = normalize(raw);
        let mut prefixes = Vec::new();
        let mut cands = self.query_core(&input, Some(&mut prefixes));
        if input.is_empty() {
            return cands;
        }
        if self.config.correction {
            let mut best: HashMap<String, Candidate> =
                cands.drain(..).map(|c| (c.text.clone(), c)).collect();
            for (var, cost) in self.correction_variants(&input) {
                for c in self
                    .query_core(&var, None)
                    .into_iter()
                    .filter(|c| c.consumed == var.len())
                    .take(4)
                {
                    let cc = Candidate {
                        consumed: input.len(),
                        score: c.score - self.config.edit_penalty * cost,
                        corrected: true,
                        ..c
                    };
                    match best.get(&cc.text) {
                        Some(o) if o.score >= cc.score => {}
                        _ => {
                            best.insert(cc.text.clone(), cc);
                        }
                    }
                }
            }
            cands = best.into_values().collect();
            cands.sort_by(by_score);
        }
        let context = self.full_context();
        let history = (!self.config.privacy).then_some(&self.user.history);
        let hints = self.prediction.hints(&context, false, history, now_secs());
        for c in &mut cands {
            c.score += self.bonus(&hints, &c.text);
        }
        cands.sort_by(by_score);
        self.rerank(&mut cands);
        if self.config.offer_completions && !self.config.privacy && !cands.is_empty() {
            self.complete(&input, &hints, &mut cands);
        }
        // 只改变展示位置，不让短路径的分数挤掉整句或纠错结果。
        let pair = cands.first().is_some_and(|c| {
            c.consumed == input.len() && !c.corrected && c.text.chars().count() == 2
        });
        let mut slot = if pair { 9 } else { 5 };
        for prefix in prefixes {
            if let Some(i) = cands.iter().position(|c| c.text == prefix.text) {
                if i < slot || cands[i].consumed == input.len() {
                    continue;
                }
                cands.remove(i);
            }
            cands.insert(slot.min(cands.len()), prefix);
            slot += 2;
        }
        self.exact_choices(&input, &mut cands);
        // Leave one first-page position for the leading character even
        // when many multi-word paths have higher estimated scores.
        if let Some(i) = cands
            .iter()
            .position(|c| c.consumed < input.len() && c.text.chars().count() == 1 && !c.corrected)
        {
            if i >= 9 {
                let first = cands.remove(i);
                cands.insert(8, first);
            }
        } else if cands.is_empty() {
            self.append_characters(&input, &mut cands, self.config.max_candidates);
        }
        cands.truncate(self.config.max_candidates);
        cands
    }

    // The prototype stores entry IDs for each pending selection. Resolve a
    // complete PXT1 reading to existing IDs, without registering spellings
    // or synthetic frequencies in the sentence decoder.
    fn exact_choices(&self, input: &str, out: &mut Vec<Candidate>) {
        let Some(table) = &self.exact else { return };
        let mut slot = if input.len() <= 4 { 5 } else { 2 };
        for hit in table.lookup(input, false).into_iter().take(6) {
            let n = input.len();
            let mut mask = hit.starts;
            let mut syllables = Vec::new();
            while mask != 0 {
                let at = mask.trailing_zeros() as usize;
                mask &= mask - 1;
                let end = if mask == 0 {
                    n
                } else {
                    mask.trailing_zeros() as usize
                };
                let py = input[at..end].trim_end_matches('\'');
                let reading = UE_ALIASES
                    .iter()
                    .find(|(typed, _)| *typed == py)
                    .map_or(py, |&(_, r)| r);
                syllables.push(reading);
            }
            let entries = if let Some(id) = self.lex.id(&hit.text, &syllables.join(" ")) {
                vec![id]
            } else {
                let ids: Option<Vec<_>> = hit
                    .text
                    .chars()
                    .zip(&syllables)
                    .map(|(ch, py)| self.lex.id(&ch.to_string(), py))
                    .collect();
                let Some(ids) = ids else { continue };
                ids
            };
            if entries
                .iter()
                .any(|&id| self.hidden(&self.lex.entries[id as usize]))
            {
                continue;
            }
            let candidate = if let Some(i) = out.iter().position(|c| c.text == hit.text) {
                if i <= slot
                    || out[i]
                        .entries
                        .iter()
                        .any(|&id| self.lex.entries[id as usize].user)
                {
                    continue;
                }
                let old = out.remove(i);
                if !old.corrected && old.consumed == n && old.source != Source::Completion {
                    old
                } else {
                    self.dictionary_pick(hit.text, n, entries)
                }
            } else {
                self.dictionary_pick(hit.text, n, entries)
            };
            out.insert(slot.min(out.len()), candidate);
            slot += if slot < 5 { 2 } else { 3 };
        }
    }

    fn dictionary_pick(&self, text: String, consumed: usize, entries: Vec<u32>) -> Candidate {
        Candidate {
            revision: self.revision,
            corrected: false,
            eval_text: text.clone(),
            text,
            consumed,
            score: 0.,
            source: Source::Word,
            entries,
            lm_part: 0.,
        }
    }

    /// 保留 query 的首屏和上限。显式展开时再追加按读音排列的首字，
    /// 同一汉字消耗的按键数不同时保留两个选项，避免吞掉下一音节。
    pub fn query_expanded(&self, raw: &str) -> Vec<Candidate> {
        let mut out = self.query(raw);
        let input = normalize(raw);
        if !input.is_empty() {
            self.append_characters(&input, &mut out, usize::MAX);
        }
        out
    }

    fn append_characters(&self, input: &str, out: &mut Vec<Candidate>, limit: usize) {
        let mut seen: std::collections::HashSet<_> =
            out.iter().map(|c| (c.text.clone(), c.consumed)).collect();
        let lattice = self.syl.lattice(input);
        for (end, seg) in lattice[0].iter().rev() {
            if seg.text().is_empty()
                || matches!(input.as_bytes().get(*end), Some(b'i' | b'u' | b'v'))
            {
                continue;
            }
            for id in self.lex.characters(seg) {
                if out.len() >= limit {
                    return;
                }
                let word = &self.lex.entries[id as usize].word;
                if seen.insert((word.clone(), *end)) {
                    out.push(self.dictionary_pick(word.clone(), *end, vec![id]));
                }
            }
        }
    }

    fn bonus(&self, hints: &Hints, word: &str) -> f64 {
        let Some(p) = hints.get(word) else {
            return 0.0;
        };
        let prior = self.lm.unigram(&self.lex, word).exp().max(0.00001);
        (0.68 * (p / prior).ln_1p()).min(5.0)
    }

    // 只在完整音节后补词，前三个位置优先保留已有直接候选。
    fn complete(&self, input: &str, hints: &Hints, out: &mut Vec<Candidate>) {
        let key = input.trim_end_matches('\'').replace('\'', "");
        let mut words = Vec::new();
        let prev = self.prev_word();
        let now = now_secs();
        for &id in self.prediction.complete(&key) {
            let entry = &self.lex.entries[id as usize];
            if input.contains('\'') {
                let mut pos = 0;
                let mut valid = true;
                for syl in &entry.syllables {
                    if pos == input.len() {
                        break;
                    }
                    if !input[pos..].starts_with(syl) {
                        valid = false;
                        break;
                    }
                    pos += syl.len();
                    if input.as_bytes().get(pos) == Some(&b'\'') {
                        pos += 1;
                    }
                }
                if !valid || pos != input.len() {
                    continue;
                }
            }
            let word = &entry.word;
            if out.iter().any(|c| &c.text == word) {
                continue;
            }
            let lm = self.lm.logp(&self.lex, prev.as_deref(), word);
            words.push(Candidate {
                revision: self.revision,
                text: word.clone(),
                eval_text: word.clone(),
                entries: vec![id],
                consumed: input.len(),
                corrected: false,
                source: Source::Completion,
                score: lm
                    + self.user_gain(prev.as_deref(), word, lm, now)
                    + self.bonus(hints, word),
                lm_part: lm,
            });
        }
        words.sort_by(by_score);
        let mut added = 0;
        for word in words {
            if added >= 3 {
                break;
            }
            if out.iter().any(|c| c.text == word.text) {
                continue;
            }
            out.insert([3, 4, 8][added].min(out.len()), word);
            added += 1;
        }
    }

    fn query_core(&self, input: &str, prefixes: Option<&mut Vec<Candidate>>) -> Vec<Candidate> {
        let input = input.to_string();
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
            cuts: u32,
        }
        let prev0 = self.prev_word();
        let mut dp: Vec<Vec<St>> = vec![Vec::new(); n + 1];
        dp[0].push(St {
            score: 0.0,
            lm: 0.0,
            back: None,
            entry: None,
            cuts: 0,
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
                        cuts: st.cuts | e.cuts,
                    };
                    dp[e.end].push(ns);
                }
            }
        }
        dp[n].sort_by(|a, b| b.score.partial_cmp(&a.score).unwrap());

        let recover = |st: &St| {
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
            let text: String = entries
                .iter()
                .map(|&id| self.lex.entries[id as usize].word.as_str())
                .collect();
            (entries, text)
        };
        // 在最佳切分的音节边界复用已有的前向解码，避免再次查询或截断汉字。
        if let (Some(out), Some(top)) = (prefixes, dp[n].first()) {
            let mut cuts = top.cuts;
            let mut ends = [0; 4];
            for end in &mut ends {
                if cuts == 0 {
                    break;
                }
                *end = cuts.trailing_zeros() as usize;
                cuts &= cuts - 1;
            }
            let mut alternatives = Vec::new();
            for i in [1, 0, 3, 2] {
                let end = ends[i];
                if end == 0 || ends[1] == 0 || input[end..].trim_start_matches('\'').is_empty() {
                    continue;
                }
                let mask = u32::MAX >> (31 - end);
                let mut aligned = dp[end].iter().filter(|s| s.cuts == top.cuts & mask);
                let Some(st) = aligned.next() else {
                    continue;
                };
                let candidate = |st: &St| {
                    let (entries, text) = recover(st);
                    Candidate {
                        revision: self.revision,
                        corrected: false,
                        eval_text: text.clone(),
                        text,
                        consumed: end,
                        score: st.score + suf[end] - self.config.partial_penalty,
                        source: if entries.len() > 1 {
                            Source::Sentence
                        } else {
                            Source::Word
                        },
                        entries,
                        lm_part: st.lm,
                    }
                };
                out.push(candidate(st));
                if i < 2 {
                    // 单字和短词使用独立的读音词频，避免把整句中同一组生僻字重复拆出。
                    let mut words: Vec<_> = aligned
                        .filter_map(|path| {
                            let entry = &self.lex.entries[path.entry? as usize];
                            if entry.syllables.len() != i + 1 {
                                return None;
                            }
                            let prior =
                                (entry.freq as f64 / self.lex.total_freq.max(1) as f64).ln();
                            Some((prior + 0.35 * (path.score - prior), path))
                        })
                        .collect();
                    words.sort_by(|a, b| b.0.total_cmp(&a.0));
                    alternatives.extend(words.into_iter().take(3).map(|(_, path)| candidate(path)));
                }
            }
            out.extend(alternatives);
        }

        // N-best 整句：回溯 dp[n] 中所有状态，按文本去重；同时记下每个首词的最佳整句
        let mut cands: Vec<Candidate> = Vec::new();
        let mut best_by_first: HashMap<u32, (f64, String, f64)> = HashMap::new();
        let mut seen_sent = std::collections::HashSet::new();
        for st in &dp[n] {
            let (entries, text) = recover(st);
            let Some(&first) = entries.first() else {
                continue;
            };
            best_by_first
                .entry(first)
                .or_insert((st.score, text.clone(), st.lm));
            if entries.len() > 1
                && seen_sent.len() < self.config.nbest
                && seen_sent.insert(text.clone())
            {
                cands.push(Candidate {
                    revision: self.revision,
                    corrected: false,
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
                revision: self.revision,
                corrected: false,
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
        cands.sort_by(by_score);
        cands
    }

    // ================= 纠错 =================

    /// 能否只用完整音节切完（allow_tail：末尾允许未打完的音节）
    pub fn full_parse(&self, input: &str, allow_tail: bool) -> bool {
        let b = input.as_bytes();
        let n = b.len();
        let mut reach = vec![false; n + 1];
        reach[0] = true;
        for i in 0..n {
            if !reach[i] {
                continue;
            }
            if b[i] == b'\'' {
                reach[i + 1] = true;
                continue;
            }
            for j in (i + 1)..=(i + 6).min(n) {
                let piece = &input[i..j];
                if self.syl.is_syllable(piece)
                    || (allow_tail && j == n && self.syl.is_prefix(piece))
                {
                    reach[j] = true;
                }
            }
        }
        reach[n]
    }

    /// 单步编辑的纠错变体：相邻键替换、连按/多按一个键、相邻颠倒。返回 (变体, 代价)，最多 4 个
    pub fn correction_variants(&self, input: &str) -> Vec<(String, f64)> {
        let b: Vec<u8> = input.bytes().collect();
        let n = b.len();
        let ok = self.full_parse(input, true);
        let from = if ok { n.saturating_sub(1) } else { 0 };
        let mut seen = std::collections::HashSet::new();
        let mut vs: Vec<(String, f64)> = Vec::new();
        let s = |v: &[u8]| String::from_utf8(v.to_vec()).unwrap();
        for i in from..n {
            let c = b[i];
            if c == b'\'' {
                continue;
            }
            for d in b'a'..=b'z' {
                if d == c {
                    continue;
                }
                let dist = key_distance(c as char, d as char);
                if dist > 1.2 {
                    continue;
                }
                let mut v = b.clone();
                v[i] = d;
                let v = s(&v);
                let cost = 0.6 + 0.4 * dist + 0.1 * (n - 1 - i) as f64 / n.max(1) as f64;
                if seen.insert(v.clone()) && self.full_parse(&v, false) {
                    vs.push((v, cost));
                }
            }
            if !ok {
                let mut del = b.clone();
                del.remove(i);
                let cost = if i > 0 && b[i - 1] == c { 0.7 } else { 1.2 };
                let del = s(&del);
                if !del.is_empty() && seen.insert(del.clone()) && self.full_parse(&del, false) {
                    vs.push((del, cost));
                }
                if i + 1 < n {
                    let mut tr = b.clone();
                    tr.swap(i, i + 1);
                    let tr = s(&tr);
                    if seen.insert(tr.clone()) && self.full_parse(&tr, false) {
                        vs.push((tr, 1.0));
                    }
                }
            }
        }
        vs.sort_by(|a, b| a.1.partial_cmp(&b.1).unwrap());
        vs.truncate(4);
        vs
    }

    /// P(下一个字母 | 当前拼音串)，26 维，供前端做触摸纠错
    pub fn next_letter_prior(&self, raw: &str) -> [f32; 26] {
        let input: String = normalize(raw).replace('\'', "");
        let n = input.len();
        let mut reach = vec![false; n + 1];
        reach[0] = true;
        for i in 0..n {
            if reach[i] {
                for j in (i + 1)..=(i + 6).min(n) {
                    if self.syl.is_syllable(&input[i..j]) {
                        reach[j] = true;
                    }
                }
            }
        }
        let mut w = [0f64; 26];
        let mut tails = std::collections::HashSet::new();
        for p in 0..=n {
            if reach[p] {
                tails.insert(input[p..].to_string());
            }
        }
        for t in tails {
            for (k, wk) in w.iter_mut().enumerate() {
                let key = format!("{t}{}", (b'a' + k as u8) as char);
                if let Some(f) = self.syl_prefix_freq.get(&key) {
                    *wk += f;
                }
            }
        }
        let tot: f64 = w.iter().sum();
        let mut out = [1.0 / 26.0; 26];
        if tot > 0.0 {
            for k in 0..26 {
                out[k] = (0.85 * w[k] / tot + 0.15 / 26.0) as f32;
            }
        }
        out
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
        cands[..k].sort_by(by_score);
    }

    /// 用户选中候选。部分上屏时返回剩余输入码；整段完成时返回上屏文本并学习。
    pub fn select(&mut self, raw: &str, cand: &Candidate) -> SelectResult {
        let input = normalize(raw);
        let rejected = || SelectResult {
            commit: None,
            remaining: input.clone(),
        };
        if cand.revision != self.revision {
            return rejected();
        }
        if cand.source == Source::Predict {
            if self.config.privacy
                || !raw.is_empty()
                || !self.pending.is_empty()
                || (at_start(&self.context) && !self.config.offer_starters)
                || (!at_start(&self.context) && !self.config.offer_next)
            {
                return rejected();
            }
            self.commit_text(&cand.text);
            if self.config.record_history {
                // Predicted text did not come with typed syllables. Preserve the
                // preferred system reading when available, never a hidden user entry.
                let reading = self
                    .lex
                    .entries
                    .iter()
                    .filter(|e| !e.user && e.word == cand.text)
                    .max_by_key(|e| e.freq)
                    .map(|e| e.syllables.join(" "))
                    .unwrap_or_default();
                self.user
                    .history
                    .add(&cand.text, &reading, self.user.max_history);
            }
            return SelectResult {
                commit: Some(cand.text.clone()),
                remaining: String::new(),
            };
        }
        if input.is_empty()
            || cand.entries.is_empty()
            || cand.consumed > input.len()
            || cand.entries.iter().chain(&self.pending).any(|&id| {
                self.lex
                    .entries
                    .get(id as usize)
                    .is_none_or(|e| self.hidden(e))
            })
        {
            return rejected();
        }
        self.revision = self.revision.wrapping_add(1);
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
        if self.config.instant_learning && !self.config.privacy {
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
        }
        if self.config.record_history && !self.config.privacy {
            let reading = entries
                .iter()
                .map(|&id| self.lex.entries[id as usize].syllables.join(" "))
                .collect::<Vec<_>>()
                .join("/");
            self.user
                .history
                .add(&text, &reading, self.user.max_history);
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
        if self.config.instant_learning && !self.config.privacy {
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

    /// 空输入时给出句首常用词或基于已有上下文的后续词。
    pub fn predict_next(&self, k: usize) -> Vec<Candidate> {
        let start = at_start(&self.context);
        if k == 0
            || !self.pending.is_empty()
            || self.config.privacy
            || (start && !self.config.offer_starters)
            || (!start && !self.config.offer_next)
        {
            return Vec::new();
        }
        let now = now_secs();
        let hints = self
            .prediction
            .hints(&self.context, true, Some(&self.user.history), now);
        let prev = self.last_word.as_deref();
        let mut words: std::collections::HashSet<_> = hints.keys().cloned().collect();
        if !start {
            words.extend(["的", "是", "了", "在", "有", "和", "我", "也"].map(str::to_owned));
            if let Some(p) = prev {
                words.extend(self.lm.followers(p).iter().map(|(w, _)| w.clone()));
                if self.config.instant_learning {
                    words.extend(self.user.followers(p, now).into_iter().map(|(w, _)| w));
                }
            }
        }
        let mut result = Vec::new();
        for w in words {
            let lm = self.lm.logp(&self.lex, prev, &w);
            let score = if start {
                hints[&w].ln()
            } else {
                lm + self.user_gain(prev, &w, lm, now)
            };
            result.push(Candidate {
                revision: self.revision,
                corrected: false,
                eval_text: w.clone(),
                text: w,
                consumed: 0,
                score,
                source: Source::Predict,
                entries: Vec::new(),
                lm_part: lm,
            });
        }
        result.sort_by(by_score);
        if !start {
            self.rerank(&mut result);
            for candidate in &mut result {
                let signal = hints.get(&candidate.text).copied().unwrap_or_default();
                let frequency = self.lm.unigram(&self.lex, &candidate.text).exp();
                candidate.score = (candidate.score.exp() + 0.24 * frequency + signal).ln();
            }
            result.sort_by(by_score);
        }
        result.truncate(k);
        result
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
                revision: self.revision,
                corrected: false,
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
        let mut next = UserModel::default();
        next.half_life_secs = self.user.half_life_secs;
        next.max_history = self.user.max_history;
        next.load(path)?;
        self.user = next;
        self.set_context("");
        self.restore_reviewed();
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

    /// 只接受前端刚展示过、内容和身份仍匹配的记录。
    pub fn review_history(&mut self, row: &Arc<Record>, approve: bool) -> bool {
        if self.config.privacy || !self.user.history.decide(row, approve, now_secs()) {
            return false;
        }
        self.restore_reviewed();
        self.revision = self.revision.wrapping_add(1);
        self.pending.clear();
        self.pending_selections = 0;
        true
    }

    fn restore_reviewed(&mut self) {
        for row in self.user.history.approved() {
            if row.phrase() {
                self.lex.add(row.text(), row.syllables(), 1, true);
            }
        }
    }

    /// 只导出明确授权的历史。已导出的文件不受后续撤销控制。
    pub fn export_history(&self, path: &Path) -> std::io::Result<()> {
        if self.config.privacy {
            return Err(std::io::Error::new(
                std::io::ErrorKind::PermissionDenied,
                "隐私模式不导出历史",
            ));
        }
        let selected = self
            .user
            .history
            .approved()
            .iter()
            .map(|r| r.text())
            .collect::<Vec<_>>();
        use std::io::Write;
        crate::user::private_write(path, |file| file.write_all(selected.join("\n").as_bytes()))
    }
}

fn by_score(a: &Candidate, b: &Candidate) -> std::cmp::Ordering {
    b.score
        .total_cmp(&a.score)
        .then_with(|| a.text.cmp(&b.text))
}

const KB_ROWS: [&str; 3] = ["qwertyuiop", "asdfghjkl", "zxcvbnm"];
const KB_OFFSET: [f64; 3] = [0.0, 0.5, 1.5];

/// 字母在 QWERTY 键盘上的位置（键宽为单位）
pub fn key_pos(c: char) -> Option<(f64, f64)> {
    KB_ROWS
        .iter()
        .enumerate()
        .find_map(|(r, row)| row.find(c).map(|i| (i as f64 + KB_OFFSET[r], r as f64)))
}

pub fn key_distance(a: char, b: char) -> f64 {
    match (key_pos(a), key_pos(b)) {
        (Some(p), Some(q)) => ((p.0 - q.0).powi(2) + (p.1 - q.1).powi(2)).sqrt(),
        _ => 9.0,
    }
}
