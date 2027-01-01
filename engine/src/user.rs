//! 用户模型：本地学习用户的用词习惯，全部数据只存在设备上。
//!
//! - 词频 / 词对（bigram）计数，带时间衰减（半衰期默认 30 天），新习惯能盖过旧习惯
//! - 场景维度：同一个词在"聊天""邮件""代码"等场景可有不同权重（场景由前端传入，如 App 包名）
//! - 即时调频和分段造词仅在启用 Config::instant_learning 后生效
//! - 历史默认为待确认。授权的词组可参与本机预测，可逐条撤销或清空
//!
//! 隐私模式下引擎不会调用本模块的任何学习接口。

use std::collections::HashMap;
use std::fs::File;
use std::io::{BufRead, BufReader, BufWriter, Write};
use std::path::Path;

#[derive(Clone, Copy, Debug, Default)]
pub struct Stat {
    pub count: f64,
    pub last: u64, // unix 秒
}

impl Stat {
    fn effective(&self, now: u64, half_life: f64) -> f64 {
        crate::learning::decayed(self.count, now.saturating_sub(self.last), half_life)
    }
    fn bump(&mut self, now: u64, half_life: f64) {
        self.count = self.effective(now, half_life) + 1.0;
        self.last = now;
    }
}

pub struct UserModel {
    pub half_life_secs: f64,
    uni: HashMap<String, Stat>,
    bi: HashMap<(String, String), Stat>,
    scene: HashMap<(String, String), Stat>,
    total: Stat,
    left_total: HashMap<String, Stat>,
    scene_total: HashMap<String, Stat>,
    /// 用户造词：词 -> 音节
    pub phrases: HashMap<String, Vec<String>>,
    pub history: crate::review::History,
    pub max_history: usize,
}

impl Default for UserModel {
    fn default() -> Self {
        UserModel {
            half_life_secs: crate::learning::MONTH_SECONDS as f64,
            uni: HashMap::new(),
            bi: HashMap::new(),
            scene: HashMap::new(),
            total: Stat::default(),
            left_total: HashMap::new(),
            scene_total: HashMap::new(),
            phrases: HashMap::new(),
            history: crate::review::History::default(),
            max_history: 20000,
        }
    }
}

/// 合并两个衰减计数：先各自衰减到较新的时刻再相加，较早的观察不会被当成新观察
fn merge(a: Stat, b: Stat, half_life: f64) -> Stat {
    let at = a.last.max(b.last);
    Stat {
        count: a.effective(at, half_life) + b.effective(at, half_life),
        last: at,
    }
}

pub fn now_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Keep state and consent-filtered exports out of shared temporary files.
/// A failed save leaves the previous snapshot intact.
pub(crate) fn private_write(
    path: &Path,
    build: impl FnOnce(&mut BufWriter<File>) -> std::io::Result<()>,
) -> std::io::Result<()> {
    use std::fs::{self, OpenOptions};
    use std::sync::atomic::{AtomicUsize, Ordering};
    static SEQ: AtomicUsize = AtomicUsize::new(0);
    let name = format!(
        ".prelude-{}-{}-{}.tmp",
        std::process::id(),
        now_secs(),
        SEQ.fetch_add(1, Ordering::Relaxed)
    );
    let tmp = path.with_file_name(name);
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let file = options.open(&tmp)?;
    let result = (|| {
        let mut output = BufWriter::new(file);
        build(&mut output)?;
        output.flush()?;
        output.get_ref().sync_all()?;
        drop(output);
        fs::rename(&tmp, path)
    })();
    if result.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    result
}

impl UserModel {
    pub fn learn_word(&mut self, prev: Option<&str>, w: &str, scene: &str, now: u64) {
        let hl = self.half_life_secs;
        self.uni.entry(w.into()).or_default().bump(now, hl);
        self.total.bump(now, hl);
        if let Some(p) = prev {
            self.bi
                .entry((p.into(), w.into()))
                .or_default()
                .bump(now, hl);
            self.left_total.entry(p.into()).or_default().bump(now, hl);
        }
        if !scene.is_empty() {
            self.scene
                .entry((scene.into(), w.into()))
                .or_default()
                .bump(now, hl);
            self.scene_total
                .entry(scene.into())
                .or_default()
                .bump(now, hl);
        }
    }

    pub fn learn_sentence(&mut self, s: &str) {
        self.history.add(s, "", self.max_history);
    }

    /// 缓存语言模型（cache LM）式的用户分布。返回三组 (概率, 证据量)：
    /// 用户 unigram P(w)、用户 bigram P(w|prev)、场景 unigram P(w|scene)。
    /// 引擎按证据量决定与系统模型的插值权重，数据越多越信用户。
    pub fn probs(&self, prev: Option<&str>, w: &str, scene: &str, now: u64) -> [(f64, f64); 3] {
        let hl = self.half_life_secs;
        let eff = |s: Option<&Stat>| s.map(|s| s.effective(now, hl)).unwrap_or(0.0);
        let ratio = |a: f64, b: f64| if b > 0.0 { a / b } else { 0.0 };
        let tu = self.total.effective(now, hl);
        let pu = ratio(eff(self.uni.get(w)), tu);
        let (pb, tb) = match prev {
            Some(p) => {
                let t = eff(self.left_total.get(p));
                (
                    ratio(eff(self.bi.get(&(p.to_string(), w.to_string()))), t),
                    t,
                )
            }
            None => (0.0, 0.0),
        };
        let ts = eff(self.scene_total.get(scene));
        let ps = ratio(eff(self.scene.get(&(scene.to_string(), w.to_string()))), ts);
        [(pu, tu), (pb, tb), (ps, ts)]
    }

    /// 用户习惯的后继词（联想用）
    pub fn followers(&self, prev: &str, now: u64) -> Vec<(String, f64)> {
        let mut v: Vec<(String, f64)> = self
            .bi
            .iter()
            .filter(|((p, _), _)| p == prev)
            .map(|((_, w), s)| (w.clone(), s.effective(now, self.half_life_secs)))
            .collect();
        v.sort_by(|a, b| b.1.partial_cmp(&a.1).unwrap());
        v.truncate(16);
        v
    }

    pub fn clear(&mut self) {
        *self = UserModel {
            half_life_secs: self.half_life_secs,
            max_history: self.max_history,
            ..Default::default()
        };
    }

    /// 简单 TSV 持久化。正式版应加密存储（平台 Keystore/Keychain 派生密钥）。
    pub fn save(&self, path: &Path) -> std::io::Result<()> {
        private_write(path, |f| {
            for (w, s) in &self.uni {
                writeln!(f, "U\t{w}\t{}\t{}", s.count, s.last)?;
            }
            for ((a, b), s) in &self.bi {
                writeln!(f, "B\t{a}\t{b}\t{}\t{}", s.count, s.last)?;
            }
            for ((sc, w), s) in &self.scene {
                writeln!(f, "S\t{sc}\t{w}\t{}\t{}", s.count, s.last)?;
            }
            for (w, sy) in &self.phrases {
                writeln!(f, "P\t{w}\t{}", sy.join(" "))?;
            }
            self.history.save(f)
        })
    }

    /// 载入快照：替换当前内容（不是增量合并），重复载入同一文件结果不变
    pub fn load(&mut self, path: &Path) -> std::io::Result<()> {
        let hl = self.half_life_secs;
        let max_history = self.max_history;
        *self = UserModel::default();
        self.half_life_secs = hl;
        self.max_history = max_history;
        let mut metadata_expected = false;
        for line in BufReader::new(File::open(path)?).lines() {
            let line = line?;
            let p: Vec<&str> = line.split('\t').collect();
            let st = |c: &str, l: &str| Stat {
                count: c.parse().unwrap_or(0.0),
                last: l.parse().unwrap_or(0),
            };
            match p.as_slice() {
                ["U", w, c, l] => {
                    let s = st(c, l);
                    self.total = merge(self.total, s, hl);
                    self.uni.insert(w.to_string(), s);
                }
                ["B", a, b, c, l] => {
                    let s = st(c, l);
                    let t = self.left_total.entry(a.to_string()).or_default();
                    *t = merge(*t, s, hl);
                    self.bi.insert((a.to_string(), b.to_string()), s);
                }
                ["S", sc, w, c, l] => {
                    let s = st(c, l);
                    let t = self.scene_total.entry(sc.to_string()).or_default();
                    *t = merge(*t, s, hl);
                    self.scene.insert((sc.to_string(), w.to_string()), s);
                }
                ["P", w, sy] => {
                    self.phrases
                        .insert(w.to_string(), sy.split(' ').map(str::to_string).collect());
                }
                ["H", h] => self.learn_sentence(h),
                ["R", at, sy] if metadata_expected => self.history.metadata(at, sy),
                _ => {}
            }
            metadata_expected = matches!(p.as_slice(), ["H", h] if h.chars().count() >= 2 && !h.contains('\r') && max_history > 0);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decay_halves_after_half_life() {
        let mut m = UserModel::default();
        m.learn_word(None, "雾凇", "", 0);
        let hl = m.half_life_secs as u64;
        let [(p, n), _, _] = m.probs(None, "雾凇", "", hl);
        assert!((p - 1.0).abs() < 1e-9);
        assert!((n - 0.5).abs() < 1e-9);
    }

    #[test]
    fn reload_keeps_decayed_weights() {
        // 审计 A08：先学甲、30 天后学乙；保存/载入后概率不变，重复载入不翻倍
        let mut m = UserModel::default();
        let hl = m.half_life_secs as u64;
        m.learn_word(Some("前"), "甲", "场景", 1000);
        m.learn_word(Some("前"), "乙", "场景", 1000 + hl);
        m.learn_sentence("合成样例");
        let before = m.probs(Some("前"), "乙", "场景", 1000 + hl);
        let path = std::env::temp_dir().join(format!("shurufa-a08-{}.tsv", std::process::id()));
        m.save(&path).unwrap();
        let mut c = UserModel::default();
        for _ in 0..2 {
            c.load(&path).unwrap();
            let after = c.probs(Some("前"), "乙", "场景", 1000 + hl);
            for k in 0..3 {
                assert!(
                    (before[k].0 - after[k].0).abs() < 1e-9
                        && (before[k].1 - after[k].1).abs() < 1e-9
                );
            }
            assert_eq!(c.history.len(), 1);
        }
        let _ = std::fs::remove_file(path);
    }

    #[test]
    fn bigram_and_scene() {
        let mut m = UserModel::default();
        m.learn_word(Some("你好"), "世界", "chat", 100);
        m.learn_word(Some("你好"), "朋友", "email", 100);
        let [_, (pb, tb), (ps, _)] = m.probs(Some("你好"), "世界", "chat", 100);
        assert!((pb - 0.5).abs() < 1e-9 && (tb - 2.0).abs() < 1e-9);
        assert!((ps - 1.0).abs() < 1e-9);
    }

    #[test]
    fn save_load_roundtrip() {
        let mut m = UserModel::default();
        m.learn_word(Some("a"), "b", "s", 10);
        m.phrases
            .insert("西安".into(), vec!["xi".into(), "an".into()]);
        m.learn_sentence("测试句子");
        let path = std::env::temp_dir().join("shurufa_user_test.tsv");
        m.save(&path).unwrap();
        let mut m2 = UserModel::default();
        m2.load(&path).unwrap();
        assert_eq!(m2.probs(Some("a"), "b", "s", 10)[1].0, 1.0);
        assert_eq!(m2.phrases.len(), 1);
        assert_eq!(m2.history.reviewable().next().unwrap().text(), "测试句子");
    }
}
