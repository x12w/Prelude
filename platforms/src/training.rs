//! Small, opt-in personal model. The interchangeable TSV stays at five
//! columns. Approval and fitted evidence belong only to this local profile.
use super::{now, Pick, Table, RECENT};
use crate::{
    catalog::{digest, invalid, valid_hash},
    file,
    preferences::Preferences,
};
use std::{
    collections::BTreeMap,
    fs::{self, File},
    io::{self, Read, Write},
    path::Path,
};

pub const MODEL: &str = "selection-model-v1.tsv";
const DAY: u64 = 86400;
const MAX_BYTES: usize = 64 + RECENT * 72;
const HEADER: &str = "PreludePersonal1";

// Identify an aggregate, never a row number that can move on the next commit.
// The digest avoids a second copy of the words. It is not encryption.
fn id((mode, code, word): &(&'static str, String, String)) -> String {
    digest(format!("{mode}\t{code}\t{word}").as_bytes())
}

pub(super) fn clear(dir: &Path) -> io::Result<()> {
    match fs::remove_file(dir.join(MODEL)) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
    }
}

fn allowed(prefs: &Preferences, mode: &str) -> bool {
    prefs.flag("learn")
        && !prefs.flag("private")
        && matches!(prefs.get(&format!("skip.{mode}.learn")), Ok(0))
}

// Log frequency caps the influence of very frequent (or imported) entries.
// Evidence halves every 30 days. Zero is reserved for pending review.
fn fit(p: &Pick, time: u64) -> u16 {
    shurufa_engine::learning::selection_weight(p.count, time.saturating_sub(p.last))
}

impl Table {
    pub fn with_model(dir: &Path) -> io::Result<Self> {
        let mut t = Self::read(dir, true)?;
        let file = match File::open(dir.join(MODEL)) {
            Ok(f) => f,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(t),
            Err(e) => return Err(e),
        };
        let mut bytes = String::new();
        file.take(MAX_BYTES as u64 + 1).read_to_string(&mut bytes)?;
        if bytes.len() > MAX_BYTES {
            return Err(invalid("personal model too large"));
        }
        let mut lines = bytes.lines();
        t.trained_at = lines
            .next()
            .and_then(|l| l.split_once('\t'))
            .filter(|(v, _)| *v == HEADER)
            .and_then(|(_, time)| time.parse().ok())
            .filter(|&time| time <= now() + DAY)
            .ok_or_else(|| invalid("invalid personal model header"))?;
        let mut weights = BTreeMap::new();
        for line in lines {
            let (hash, value) = line
                .split_once('\t')
                .ok_or_else(|| invalid("invalid personal row"))?;
            let weight = value
                .parse::<u16>()
                .ok()
                .filter(|&w| w <= 8192 && (w == 0 || t.trained_at != 0))
                .ok_or_else(|| invalid("invalid personal weight"))?;
            if !valid_hash(hash) || weights.insert(hash, weight).is_some() || weights.len() > RECENT
            {
                return Err(invalid("invalid personal model index"));
            }
        }
        // A model by itself can never supply a candidate. Rejoin against the
        // validated live history for every external change to either file.
        for (k, p) in &mut t.rows {
            p.weight = weights.get(id(k).as_str()).copied();
        }
        Ok(t)
    }

    pub(super) fn approved(&self) -> usize {
        self.rows.values().filter(|p| p.weight.is_some()).count()
    }
    pub(crate) fn training_counts(&self) -> (usize, usize) {
        (
            self.approved(),
            self.rows.values().filter(|p| p.trained()).count(),
        )
    }
    pub(super) fn status(&self) -> String {
        let (approved, trained) = self.training_counts();
        format!("{approved}\t{trained}\t{}", self.trained_at)
    }

    pub(super) fn save_model(&self, dir: &Path, durable: bool) -> io::Result<()> {
        if self.approved() == 0 {
            return clear(dir);
        }
        let mut bytes = Vec::new();
        writeln!(bytes, "{HEADER}\t{}", self.trained_at)?;
        for (k, p) in &self.rows {
            if let Some(w) = p.weight {
                writeln!(bytes, "{}\t{w}", id(k))?;
            }
        }
        file::atomic(&dir.join(MODEL), durable, |f| f.write_all(&bytes))
    }

    // Run only at an acknowledged commit, never on a keystroke or on a timer
    // that could outlive the IME host. No service or network access required.
    pub(super) fn due(&self, prefs: &Preferences, time: u64) -> bool {
        let days = prefs.get("trainDays").unwrap_or_default() as u64;
        days > 0 && time.saturating_sub(self.trained_at) >= days * DAY
    }

    pub(super) fn train(&mut self, prefs: &Preferences, time: u64) -> usize {
        let mut count = 0;
        let mut active = BTreeMap::new();
        for ((lang, _, _), p) in &mut self.rows {
            if p.weight.is_some() && *active.entry(*lang).or_insert_with(|| allowed(prefs, lang)) {
                p.weight = Some(fit(p, time));
                count += 1;
            }
        }
        if count > 0 {
            self.newest.take();
            self.trained_at = time;
        }
        count
    }

    // Caller holds the history lock. A stale settings window may revoke an
    // existing grant, but cannot invent a row, set counts or inject scores.
    pub(super) fn review(
        &mut self,
        dir: &Path,
        action: &str,
        mode: &str,
        code: &str,
        word: &str,
    ) -> io::Result<String> {
        if action == "train" {
            if self.train(&Preferences::read(dir)?, now()) == 0 {
                return Err(invalid("no approved entries in enabled learning methods"));
            }
        } else {
            let mode = shurufa_engine::native::Mode::from_code(mode)
                .ok_or_else(|| invalid("invalid mode"))?
                .code();
            let row = self
                .rows
                .get_mut(&(mode, code.into(), word.into()))
                .ok_or_else(|| invalid("entry no longer exists"))?;
            if action == "revoke" {
                row.weight = None;
            } else if allowed(&Preferences::read(dir)?, mode) {
                row.weight.get_or_insert(0);
            } else {
                return Err(invalid("learning disabled"));
            }
        }
        if self.approved() == 0 {
            self.trained_at = 0;
        }
        self.newest.take();
        self.save_model(dir, true)?;
        Ok(self.status())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::preferences::preference;
    use shurufa_engine::native::{desktop::Selection, Mode};

    #[test]
    fn bounded_frequency_and_immediate_corrections() {
        let mut p = Pick {
            last: DAY,
            count: 1,
            order: 8,
            ..Default::default()
        };
        assert_eq!(fit(&p, DAY), 256);
        assert_eq!(fit(&p, 31 * DAY), 128);
        p.count = 3;
        assert_eq!(fit(&p, DAY), 512);
        p.count = u32::MAX;
        assert_eq!(fit(&p, DAY), 8192);
        p.weight = Some(256);
        assert!(p.boost(15, 3600, (DAY, 8)) > 8192);
        for (age, window, order) in [(900, 3600, 8), (15, 0, 8), (15, 3600, 9)] {
            assert_eq!(p.boost(age, window, (DAY, order)), 256);
        }
    }

    #[test]
    fn schedule_is_idempotent_restricted_and_bounded() {
        let dir =
            std::env::temp_dir().join(format!("prelude-review-{}-{}", std::process::id(), now()));
        fs::create_dir(&dir).unwrap();
        let mut table = Table::default();
        let t = now();
        table.parse(&format!("pinyin\tjiagou\t加购\t3\t{t}\nen\tapp\tapple\t3\t{t}\npinyin\tjiagou\t架构\t5\t{t}\n"),true).unwrap();
        for ((_, _, word), p) in &mut table.rows {
            if word != "架构" {
                p.weight = Some(0);
            }
        }
        let prefs = || Preferences::read(&dir).unwrap();
        assert!(!table.due(&prefs(), t));
        assert_eq!(table.train(&prefs(), t), 0);
        preference(&dir, "learn", 1).unwrap();
        preference(&dir, "trainDays", 7).unwrap();
        preference(&dir, "skip.en.learn", 1).unwrap();
        assert!(table.due(&prefs(), t));
        for _ in 0..2 {
            assert_eq!(table.train(&prefs(), t), 1);
            assert_eq!(table.status(), format!("2\t1\t{t}"));
        }
        assert!(!table.due(&prefs(), t + 7 * DAY - 1));
        assert!(table.due(&prefs(), t + 7 * DAY));
        table.save(&dir.join(super::super::HISTORY), true).unwrap();
        table.save_model(&dir, true).unwrap();
        let text = fs::read_to_string(dir.join(MODEL)).unwrap();
        assert!(!text.contains("加购") && !text.contains("app"));
        let loaded = Table::with_model(&dir).unwrap();
        assert_eq!(loaded.status(), table.status());
        for ((_, _, word), p) in &loaded.rows {
            assert_eq!(
                p.weight,
                match word.as_str() {
                    "加购" => Some(512),
                    "apple" => Some(0),
                    _ => None,
                }
            );
        }
        fs::write(
            dir.join(MODEL),
            format!("{text}{}\n", text.lines().last().unwrap()),
        )
        .unwrap();
        assert!(Table::with_model(&dir).is_err());
        // The portable history remains exportable if the model is corrupt.
        assert_eq!(Table::read(&dir, true).unwrap().lines(), table.lines());
        clear(&dir).unwrap();
        assert_eq!(Table::with_model(&dir).unwrap().approved(), 0);

        // Evicting the oldest reviewed record must remove the grant as well.
        let mut full = Table::default();
        for i in 0..RECENT {
            let code = format!(
                "a{}{}{}",
                (b'a' + (i / 676) as u8) as char,
                (b'a' + (i / 26 % 26) as u8) as char,
                (b'a' + (i % 26) as u8) as char
            );
            full.rows.insert(
                ("pinyin", code, "示例".to_owned()),
                Pick {
                    count: 1,
                    last: t - 1,
                    order: i,
                    weight: (i == 0).then_some(256),
                    ..Default::default()
                },
            );
        }
        full.trained_at = t;
        full.save_model(&dir, true).unwrap();
        assert!(dir.join(MODEL).exists());
        let pick = Selection {
            mode: Mode::Pinyin,
            raw: "xin".to_owned(),
            text: "新".to_owned(),
            segmented: false,
            corrected: false,
        };
        assert!(full.record(&dir, &pick, None, &prefs()).unwrap());
        assert!(!dir.join(MODEL).exists());
        assert_eq!(Table::with_model(&dir).unwrap().rows.len(), RECENT);
        fs::remove_dir_all(dir).unwrap();
    }
}
