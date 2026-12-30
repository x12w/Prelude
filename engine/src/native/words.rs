//! Word predictions from the Mandarin PLQ3 model in prediction/daily-zh.bin.
use super::data::{invalid, read_blob};
use super::network::{Branch, Distribution, Transformer, DIM, WINDOW};
use std::collections::HashMap;
use std::io;
use std::path::Path;
use std::sync::{Arc, OnceLock};

const VOCAB: usize = 16384;
const MAX_PATH: usize = 18;
/// Distinct prefixes scored for one keystroke, on a computer and on a phone.
const MAX_NODES: [usize; 2] = [56, 36];
/// A character outside the vocabulary, about exp(-14).
const UNSEEN: f64 = 8.3e-7;

// Context tokens need KV state but no output distribution.
type Row = (Branch, Option<Arc<Distribution<DIM>>>);
type Rows = HashMap<Vec<usize>, Row>;

/// The lexical and initials passes can both run on every key. Keep the last
/// two trees of this composition so they don't evict one another. A key is
/// the entire token ancestry, including the visible context. The maps are
/// immutable once published, also when a pending request is superseded.
#[derive(Clone, Default)]
pub(super) struct Prefixes {
    newest: Arc<Rows>,
    previous: Arc<Rows>,
}

impl Prefixes {
    fn lookup(&self, key: &[usize], output: bool) -> Option<Row> {
        let eligible = |row: &&Row| !output || row.1.is_some();
        self.newest
            .get(key)
            .filter(eligible)
            .or_else(|| self.previous.get(key).filter(eligible))
            .cloned()
    }
}

/// A single process may host multiple clients. All scratch storage and input
/// IDs live on the caller's side of this immutable model.
pub(super) struct Words {
    ids: HashMap<String, usize>,
    labels: Vec<String>,
    pub(super) vocabulary_tag: u32,
    pub(super) spans: Option<super::phrases::Spans>,
    codes: Vec<String>,
    compact: bool,
    network: Transformer,
    // Only the context-free start token is identical across clients. All
    // character paths, including their first letter, stay session-local.
    beginning: OnceLock<Row>,
}

impl Words {
    pub(super) fn load(path: &Path, compact: bool) -> io::Result<Self> {
        let bytes = read_blob(path, 6_000_000)?;
        if !bytes.starts_with(b"PWW1") || bytes.len() < 8 {
            return Err(invalid("bad word model header"));
        }
        let n = u32::from_le_bytes(bytes[4..8].try_into().unwrap()) as usize;
        let (vocab, r) = bytes[8..]
            .split_at_checked(n)
            .ok_or_else(|| invalid("short word labels"))?;
        let mut labels = vec![String::new(); 2];
        let mut codes = vec![String::new(); 2];
        let mut ids = HashMap::with_capacity(VOCAB);
        for row in std::str::from_utf8(vocab)
            .map_err(|_| invalid("word labels"))?
            .lines()
        {
            let (label, code) = row
                .split_once('\t')
                .ok_or_else(|| invalid("word spelling"))?;
            if label.is_empty()
                || label.len() > 15
                || code.is_empty()
                || code.len() > 40
                || !code.bytes().all(|b| b.is_ascii_lowercase())
                || !label.chars().all(|c| ('一'..='鿿').contains(&c))
                || ids.insert(label.into(), labels.len()).is_some()
            {
                return Err(invalid("bad word labels"));
            }
            labels.push(label.into());
            codes.push(code.into());
        }
        if labels.len() != VOCAB {
            return Err(invalid("word label count"));
        }
        let network = Transformer::read_tiled(r, VOCAB, VOCAB - 2, 6, compact)?;
        // Same order-sensitive tag as PLW1's newline-delimited vocabulary.
        let vocabulary_tag = labels[2..]
            .iter()
            .flat_map(|s| s.encode_utf16().chain([10]))
            .fold(0u32, |h, c| h.wrapping_mul(31).wrapping_add(c as u32));
        Ok(Self {
            vocabulary_tag,
            spans: None,
            ids,
            labels,
            codes,
            compact,
            network,
            beginning: OnceLock::new(),
        })
    }

    pub(super) fn label(&self, id: usize) -> &str {
        &self.labels[id]
    }

    pub(super) fn spelling(&self, text: &str) -> &str {
        self.ids.get(text).map_or("", |&id| &self.codes[id])
    }

    fn history(&self, context: &str, limit: usize) -> Vec<usize> {
        let mut ids = Vec::with_capacity(limit + 1);
        for c in context.trim_end().chars().rev().take(limit) {
            match c {
                '一'..='鿿' => ids.push(
                    self.ids
                        .get(c.encode_utf8(&mut [0; 4]))
                        .copied()
                        .unwrap_or(1),
                ),
                '，' | ',' | '、' | '：' | ':' => ids.push(1),
                ' ' | '\t' | '“' | '”' | '‘' | '’' | '「' | '」' | '『' | '』' | '《' | '》' =>
                    {}
                _ => break,
            }
        }
        if !ids.iter().any(|&id| id > 1) {
            ids.clear();
        }
        ids.push(0); // beginning of sequence
        ids.reverse();
        ids
    }

    fn input(&self, context: &str) -> Vec<f32> {
        let ids = self.history(context, WINDOW);
        if ids.len() == 1 {
            return Vec::new();
        }
        let mut x = Vec::with_capacity(ids.len() * DIM);
        let mut suffix = String::new();
        for &id in &ids {
            let mut term = id;
            if id < 2 {
                suffix.clear();
            } else {
                // All words in this vocabulary use 3-byte Han scalars.
                if suffix.len() == 15 {
                    suffix.drain(..3);
                }
                suffix.push_str(&self.labels[id]);
                for i in (0..suffix.len()).step_by(3) {
                    if let Some(&v) = self.ids.get(&suffix[i..]) {
                        term = v;
                        break;
                    }
                }
            }
            self.embed(id, term, &mut x);
        }
        x
    }

    fn embed(&self, id: usize, term: usize, x: &mut Vec<f32>) {
        let mut ch = [0.; DIM];
        let mut word = [0.; DIM];
        self.network.embedding(id, &mut ch);
        self.network.embedding(term, &mut word);
        for j in 0..DIM {
            x.push((ch[j] + 0.35 * (word[j] - ch[j])) * (DIM as f32).sqrt());
        }
    }

    // When a longer nine-key sentence has several competing splits,
    // 36 nodes can leave only two scored paths. Allow the larger tree
    // only for fully spelled, empty-context numeric phrases.
    pub(super) fn numeric_sentences(&self, texts: &[&str], cache: &mut Prefixes) -> Vec<f32> {
        self.path_scores(
            "",
            texts,
            16,
            cache,
            if self.compact { 64 } else { MAX_NODES[0] },
            0,
        )
        .0
    }

    // Long mixed spellings that differ at the start share very few
    // prefixes. Only on desktop, allow up to 16 extra states if the
    // normal budget would score fewer than seven competing paths.
    pub(super) fn mixed_sentences(&self, texts: &[&str], cache: &mut Prefixes) -> Vec<f32> {
        let floor = if self.compact { 0 } else { 7 };
        self.path_scores(
            "",
            texts,
            16,
            cache,
            MAX_NODES[self.compact as usize],
            floor,
        )
        .0
    }

    /// Log-probability of each text after the context, summed over every way
    /// to divide it into words. Texts share the states of common prefixes.
    /// Later texts have no score once the states exceed the budget.
    pub(super) fn paths(
        &self,
        context: &str,
        texts: &[&str],
        span: usize,
        cache: &mut Prefixes,
    ) -> Vec<f32> {
        self.path_scores(
            context,
            texts,
            span,
            cache,
            MAX_NODES[self.compact as usize],
            0,
        )
        .0
    }

    // The caller can admit more aligned alternatives without running
    // the network twice. Return the number of paths that fit the usual
    // prefix budget so that close calls still favor the primary paths.
    pub(super) fn digit_initials(&self, texts: &[&str], cache: &mut Prefixes) -> (Vec<f32>, usize) {
        self.path_scores(
            "",
            texts,
            16,
            cache,
            MAX_NODES[self.compact as usize].max(48),
            0,
        )
    }

    fn path_scores(
        &self,
        context: &str,
        texts: &[&str],
        span: usize,
        cache: &mut Prefixes,
        budget: usize,
        minimum: usize,
    ) -> (Vec<f32>, usize) {
        let mut tokens = self.history(context, span.min(WINDOW - MAX_PATH));
        let root = tokens.len() - 1;
        let mut tree: Vec<usize> = (0..=root).map(|i| i.saturating_sub(1)).collect();
        let mut nodes = HashMap::new();
        let mut routes = Vec::new();
        let mut primary = 0;
        for text in texts {
            let chars: Vec<char> = text.chars().collect();
            if chars.is_empty()
                || chars.len() > MAX_PATH
                || chars.iter().any(|ch| ch.len_utf8() != 3)
            {
                break;
            }
            let fresh = (1..chars.len())
                .filter(|&i| !nodes.contains_key(&text[..i * 3]))
                .count();
            let limit = if routes.len() < minimum {
                budget + 16
            } else {
                budget
            };
            if tokens.len() + fresh > root + limit {
                break;
            }
            let mut route = vec![root];
            for i in 1..chars.len() {
                let node = *nodes.entry(&text[..i * 3]).or_insert_with(|| {
                    let ch = &text[(i - 1) * 3..i * 3];
                    tokens.push(self.ids.get(ch).copied().unwrap_or(1));
                    tree.push(route[i - 1]);
                    tokens.len() - 1
                });
                route.push(node);
            }
            routes.push(route);
            if tokens.len() <= root + MAX_NODES[self.compact as usize] {
                primary = routes.len();
            }
        }
        // An identical token ancestry has identical positions, word
        // embeddings and attention masks. Only new nodes enter the network.
        let mut keys = Vec::with_capacity(tokens.len());
        let mut branches = Vec::with_capacity(tokens.len());
        let mut rows = Vec::with_capacity(tokens.len());
        let mut x = Vec::with_capacity(tokens.len() * DIM);
        let mut skip = 0;
        for (i, &id) in tokens.iter().enumerate() {
            let mut at = i;
            let mut key = Vec::new();
            while at != 0 {
                key.push(tokens[at]);
                at = tree[at];
            }
            let known = if i == 0 {
                self.beginning
                    .get()
                    .cloned()
                    .or_else(|| cache.lookup(&key, root == 0))
            } else {
                cache.lookup(&key, i >= root)
            };
            keys.push(key);
            if let Some((branch, row)) = known {
                branches.push(branch);
                rows.push(row);
                continue;
            }
            if i < root {
                skip += 1;
            }
            branches.push(Branch::default());
            rows.push(None);
            let mut term = id;
            let mut suffix = String::new();
            let mut at = i;
            // Longest known word that ends in this character.
            while tokens[at] > 1 && suffix.len() < 15 {
                suffix.insert_str(0, &self.labels[tokens[at]]);
                if let Some(&word) = self.ids.get(suffix.as_str()) {
                    term = word;
                }
                at = tree[at];
            }
            self.embed(id, term, &mut x);
        }
        if !x.is_empty() {
            let states = self.network.branches(x, &tree, skip, &mut branches);
            let fresh = self.network.normalized(&states, 2);
            for (slot, state) in rows[root..].iter_mut().filter(|v| v.is_none()).zip(fresh) {
                *slot = Some(Arc::new(state));
            }
        }
        if root == 0 && rows[0].is_some() && self.beginning.get().is_none() {
            let _ = self.beginning.set((branches[0].clone(), rows[0].clone()));
        }
        let newest = Arc::new(
            keys.into_iter()
                .zip(branches.into_iter().zip(rows.iter().cloned()))
                .collect(),
        );
        cache.previous = std::mem::replace(&mut cache.newest, newest);
        let scores = texts.iter().zip(&routes).map(|(text, route)| {
            let n = route.len();
            let mut mass = vec![0f64; n + 1];
            mass[0] = 1.;
            for (i, &node) in route.iter().enumerate() {
                let row = rows[node].as_ref().unwrap();
                for len in 1..=(n - i).min(5) {
                    let p = match self.ids.get(&text[i * 3..(i + len) * 3]) {
                        Some(&id) => (self.network.log_probability(row, id, 2) as f64).exp(),
                        None if len == 1 => UNSEEN,
                        None => continue,
                    };
                    mass[i + len] += mass[i] * p;
                }
            }
            mass[n].max(1e-100).ln() as f32
        });
        (scores.collect(), primary)
    }

    pub(super) fn next(&self, context: &str) -> Vec<(&str, f32)> {
        let x = self.input(context);
        if x.is_empty() {
            return vec![];
        }
        let start = x.len() / DIM - 1;
        let state = self.network.run(x, true, start);
        let logit = self.network.logits(state.as_slice().try_into().unwrap(), 2);
        let mut scores: Vec<_> = (2..VOCAB).map(|id| (id, logit(id - 2))).collect();
        let peak = scores
            .iter()
            .map(|&(_, s)| s)
            .fold(f32::NEG_INFINITY, f32::max);
        let z = scores.iter().map(|(_, s)| (s - peak).exp()).sum::<f32>();
        if !z.is_finite() || z == 0. {
            return vec![];
        }
        let order = |a: &(usize, f32), b: &(usize, f32)| b.1.total_cmp(&a.1).then(a.0.cmp(&b.0));
        scores.select_nth_unstable_by(32, order);
        scores.truncate(32);
        scores.sort_unstable_by(order);
        scores
            .into_iter()
            .map(|(id, s)| (self.labels[id].as_str(), (s - peak).exp() / z))
            .collect()
    }
}
