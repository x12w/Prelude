//! One versioned preference file for all desktop hosts. Readers never take
//! the writer lock and never create a directory just by loading the IME.
use crate::{catalog::invalid, composition, file};
use serde_json::{json, Value};
use shurufa_engine::native::{
    desktop::{Settings, Skip},
    Mode,
};
use std::{
    fs::File,
    io::{self, Read},
    path::Path,
};

pub const NAME: &str = "desktop-v1.json";
const OPTIONS: &[(&str, i32, i32, i32)] = &[
    // Id, lower/upper bounds, default. Boolean defaults deliberately opt out
    // of personalization and of reading data outside the active editor.
    ("private", 0, 1, 0),
    ("emoji", 0, 1, 1),
    ("symbols", 0, 1, 1),
    ("tools", 0, 1, 1),
    ("clock", 0, 1, 1),
    ("english", 0, 1, 0),
    ("readings", 0, 1, 1),
    ("phrases", 0, 1, 1),
    ("learn", 0, 1, 0),
    ("adaptive", 0, 1, 1),
    ("reviewOnly", 0, 1, 0),
    ("trainDays", 0, 30, 0),
    ("chat", 0, 1, 1),
    ("punctuation", 0, 1, 1),
    ("panelPreedit", 0, 1, cfg!(windows) as i32),
    ("pageSize", 3, 9, 9),
    ("clipboard", 0, 1, 0),
    ("otp", 0, 1, 0),
    ("look", 0, 91, 0),
    ("accent", 0, 16, 0),
    ("rememberAccent", 0, 1, 0),
    ("theme", 0, 2, 0),
    ("fontSize", 10, 22, 13),
    ("vertical", 0, 1, 0),
    ("quiet", 0, 1, 0),
    ("opaque", 0, 1, 0),
    ("context", 0, 1, 1),
    ("interests", 0, 1, 1),
    ("wordPack", 0, 1, 1),
    ("suggestHours", 0, 168, 24),
    ("beta", 0, 1, 0),
    ("announce", 0, 1, 1),
    ("seen", 0, 999999, 0),
    ("uiLanguage", 0, 9, 0),
];

const LIMITS: &[&str] = &[
    "context",
    "learn",
    "phrases",
    "interests",
    "wordPack",
    "emoji",
    "symbols",
];

fn option(key: &str) -> io::Result<(i32, i32, i32)> {
    if let Some((code, feature)) = key.strip_prefix("skip.").and_then(|s| s.split_once('.')) {
        let m = mode(code)?;
        if LIMITS.contains(&feature) && (feature != "wordPack" || m == Mode::Pinyin) {
            return Ok((0, 1, 0));
        }
    }
    OPTIONS
        .iter()
        .find(|(k, ..)| *k == key)
        .map(|&(_, lo, hi, default)| (lo, hi, default))
        .ok_or_else(|| invalid("unknown option"))
}
fn methods() -> impl Iterator<Item = Mode> {
    Mode::ALL
        .into_iter()
        .filter(|m| !matches!(m, Mode::English | Mode::T9))
}
fn mode(code: &str) -> io::Result<Mode> {
    methods()
        .find(|m| m.code() == code)
        .ok_or_else(|| invalid("unknown input method"))
}
fn installed(dir: &Path, m: Mode) -> bool {
    !m.foreign() || crate::bundles::installed(dir, m.code())
}
#[derive(Clone)]
pub struct Preferences(Value);
impl Default for Preferences {
    fn default() -> Self {
        Self(json!({"version":1,"modes":["pinyin","en","wubi"],"default":"pinyin"}))
    }
}
impl Preferences {
    pub fn read(dir: &Path) -> io::Result<Self> {
        let input = match File::open(dir.join(NAME)) {
            Ok(f) => f,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Self::default()),
            Err(e) => return Err(e),
        };
        let mut data = Vec::new();
        input.take(16385).read_to_end(&mut data)?;
        if data.len() > 16384 {
            return Err(invalid("settings too large"));
        }
        let mut doc: Value = serde_json::from_slice(&data)?;
        if doc["version"] != 1 {
            return Err(invalid("unknown settings format"));
        }
        // Desktop v1 advertised the touch keypad. Migrate on read, persisting
        // only with the next settings write. Leave personal data untouched.
        let fields = doc
            .as_object_mut()
            .ok_or_else(|| invalid("invalid settings"))?;
        // Ignore retired idle prediction flags without losing other settings.
        fields.retain(|k, _| {
            k != "cycle.t9"
                && !k.starts_with("skip.t9.")
                && k != "next"
                && !(k.starts_with("skip.") && k.ends_with(".next"))
        });
        let modes = doc["modes"]
            .as_array_mut()
            .ok_or_else(|| invalid("mode list"))?;
        let had_keypad = modes.iter().any(|s| s == "t9");
        if had_keypad {
            modes.retain(|s| s != "t9");
            if !modes
                .iter()
                .filter_map(|s| mode(s.as_str()?).ok())
                .any(|m| installed(dir, m))
            {
                modes.push(json!("pinyin"));
            }
        }
        for (name, value) in doc.as_object().ok_or_else(|| invalid("invalid settings"))? {
            if name.starts_with("skip.") {
                option(name)?;
                if !matches!(value.as_i64(), Some(0 | 1)) {
                    return Err(invalid("invalid method restriction"));
                }
            }
        }
        let mut prefs = Self(doc);
        let list = prefs.modes()?;
        for m in methods() {
            prefs.in_cycle(m)?;
        }
        if had_keypad {
            let available = prefs.settings(|m| installed(dir, m));
            if prefs.0["default"] == "t9" {
                prefs.0["default"] = json!(available.default.code());
            }
            if !available
                .enabled
                .iter()
                .any(|&m| prefs.in_cycle(m).unwrap_or(false))
            {
                prefs.0[format!("cycle.{}", available.default.code())] = json!(true);
            }
        }
        if !list.contains(&prefs.start()?) {
            return Err(invalid("disabled default"));
        }
        for &(key, lo, hi, _) in OPTIONS {
            if prefs.0.get(key).is_some()
                && !prefs.0[key].as_i64().is_some_and(|v| {
                    (lo as i64..=hi as i64).contains(&v)
                        && (key != "trainDays" || matches!(v, 0 | 1 | 7 | 30))
                })
            {
                return Err(invalid("invalid option"));
            }
        }
        Ok(prefs)
    }
    fn modes(&self) -> io::Result<Vec<Mode>> {
        let mut result = Vec::new();
        for value in self.0["modes"]
            .as_array()
            .ok_or_else(|| invalid("mode list"))?
        {
            let m = mode(value.as_str().unwrap_or(""))?;
            if result.contains(&m) {
                return Err(invalid("duplicate mode"));
            }
            result.push(m);
        }
        if result.is_empty() {
            return Err(invalid("enable at least one input method"));
        }
        Ok(result)
    }
    fn start(&self) -> io::Result<Mode> {
        mode(self.0["default"].as_str().unwrap_or(""))
    }
    fn in_cycle(&self, m: Mode) -> io::Result<bool> {
        self.0
            .get(format!("cycle.{}", m.code()))
            .map_or(Ok(true), |flag| {
                flag.as_bool().ok_or_else(|| invalid("invalid switch list"))
            })
    }
    pub fn get(&self, key: &str) -> io::Result<i32> {
        if let Some(code) = key.strip_prefix("cycle.") {
            return Ok(self.in_cycle(mode(code)?)? as i32);
        }
        if key == "managed" {
            return Ok((self.0[key] == true) as i32);
        }
        if key == "default" {
            return Ok(self.start()? as i32);
        }
        if let Some(code) = key.strip_prefix("enable.") {
            return Ok(self.modes()?.contains(&mode(code)?) as i32);
        }
        let (_, _, fallback) = option(key)?;
        Ok(self.0[key].as_i64().map(|i| i as i32).unwrap_or(fallback))
    }
    pub fn flag(&self, key: &str) -> bool {
        matches!(self.get(key), Ok(1))
    }
    pub fn settings(&self, available: impl Fn(Mode) -> bool) -> Settings {
        let mut enabled = self.modes().unwrap_or_default();
        enabled.retain(|&m| !m.foreign() || available(m));
        if enabled.is_empty() {
            enabled.push(Mode::Pinyin);
        }
        let default = self
            .start()
            .ok()
            .filter(|m| enabled.contains(m))
            .unwrap_or(enabled[0]);
        let mut cycle: Vec<_> = enabled
            .iter()
            .copied()
            .filter(|&m| self.in_cycle(m).unwrap_or(true))
            .collect();
        if cycle.is_empty() {
            cycle.push(default);
        }
        Settings {
            skip: Mode::ALL.map(|m| {
                let skip = |feature| self.flag(&format!("skip.{}.{feature}", m.code()));
                Skip {
                    context: skip("context"),
                    learn: skip("learn"),
                    phrases: skip("phrases"),
                    interests: skip("interests"),
                    word_pack: skip("wordPack"),
                    emoji: skip("emoji"),
                    symbols: skip("symbols"),
                }
            }),
            sources: 0,
            enabled,
            cycle,
            default,
            private: self.flag("private"),
            emoji: self.flag("emoji"),
            symbols: self.flag("symbols"),
            tools: self.flag("tools"),
            clock: self.flag("clock"),
            english: self.flag("english"),
            readings: self.flag("readings"),
            phrases: self.flag("phrases"),
            learn: self.flag("learn"),
            adaptive: self.flag("adaptive"),
            chat: self.flag("chat"),
            punctuation: self.flag("punctuation"),
            panel_preedit: self.flag("panelPreedit"),
            page_size: self.get("pageSize").unwrap_or(9) as usize,
            context: self.flag("context"),
            clipboard: self.flag("clipboard"),
            otp: self.flag("otp"),
        }
    }

    fn assign(&mut self, dir: &Path, key: &str, value: i32) -> io::Result<()> {
        if let Some(code) = key.strip_prefix("inherit.") {
            if value != 1 {
                return Err(invalid("invalid reset"));
            }
            let prefix = format!("skip.{}.", mode(code)?.code());
            self.0
                .as_object_mut()
                .ok_or_else(|| invalid("invalid settings"))?
                .retain(|k, _| !k.starts_with(&prefix));
            return Ok(());
        }
        if key == "default" || key.starts_with("enable.") {
            self.0["managed"] = json!(true);
        }
        if key == "default" {
            let m = *Mode::ALL
                .get(value as usize)
                .ok_or_else(|| invalid("unknown mode"))?;
            if !self.modes()?.contains(&m) || !installed(dir, m) {
                return Err(invalid("enable this mode first"));
            }
            self.0[key] = json!(m.code());
        } else if let Some(code) = key.strip_prefix("cycle.") {
            let method = mode(code)?;
            let list = self.modes()?;
            if !(0..=1).contains(&value) || !list.contains(&method) || !installed(dir, method) {
                return Err(invalid("enable this method first"));
            }
            self.0[key] = json!(value == 1);
            if !list
                .iter()
                .any(|&m| self.in_cycle(m).unwrap_or(false) && installed(dir, m))
            {
                return Err(invalid("keep at least one method in the switch list"));
            }
        } else if let Some(code) = key.strip_prefix("enable.") {
            let m = mode(code)?;
            let mut list = self.modes()?;
            match value {
                0 => list.retain(|&old| old != m),
                1 if installed(dir, m) => {
                    if !list.contains(&m) {
                        list.push(m);
                    }
                }
                _ => return Err(invalid("install this language first")),
            }
            let first = list
                .iter()
                .find(|&&m| installed(dir, m))
                .ok_or_else(|| invalid("keep at least one working input method"))?;
            if !list.contains(&self.start()?) || !installed(dir, self.start()?) {
                self.0["default"] = json!(first.code());
            }
            if !list
                .iter()
                .any(|&m| self.in_cycle(m).unwrap_or(false) && installed(dir, m))
            {
                self.0[format!("cycle.{}", first.code())] = json!(true);
            }
            self.0["modes"] = json!(list.into_iter().map(Mode::code).collect::<Vec<_>>());
        } else {
            let (lo, hi, _) = option(key)?;
            if !(lo..=hi).contains(&value)
                || (key == "trainDays" && !matches!(value, 0 | 1 | 7 | 30))
            {
                return Err(invalid("option out of range"));
            }
            crate::colors::change(&mut self.0, "look", key, value);
        }
        Ok(())
    }
    pub fn summary(&self, dir: &Path) -> io::Result<String> {
        let mut rows = String::new();
        for key in OPTIONS
            .iter()
            .map(|v| v.0)
            .chain(["default", "managed", "onSwitch", "onClose", "undoPick"])
        {
            rows += &format!("{key}\t{}\n", self.value(dir, key)?);
        }
        let list = self.modes()?;
        for mode in methods() {
            let code = mode.code();
            for feature in LIMITS {
                let key = format!("skip.{code}.{feature}");
                if let Ok(v) = self.get(&key) {
                    rows += &format!("{key}\t{v}\n");
                }
            }
            rows += &format!("cycle.{code}\t{}\n", self.in_cycle(mode)? as i32);
            rows += &format!(
                "enable.{code}\t{}\ninstalled.{code}\t{}\norder.{code}\t{}\n",
                list.contains(&mode) as i32,
                installed(dir, mode) as i32,
                list.iter()
                    .position(|&m| m == mode)
                    .map(|i| i + 1)
                    .unwrap_or_default()
            );
        }
        Ok(rows)
    }
    fn value(&self, dir: &Path, key: &str) -> io::Result<i32> {
        match key {
            "onSwitch" | "onClose" => Ok(composition::read(dir, key == "onClose") as i32),
            "undoPick" => Ok(composition::undo_pick(dir) as i32),
            _ => self.get(key),
        }
    }
    fn save(&self, dir: &Path) -> io::Result<()> {
        use std::io::Write;
        let data = serde_json::to_vec_pretty(&self.0)?;
        if data.len() > 16384 {
            return Err(invalid("settings too large"));
        }
        file::replace(&dir.join(NAME), |out| out.write_all(&data))
    }
}

pub fn preference(dir: &Path, key: &str, value: i32) -> io::Result<i32> {
    if value == -1 {
        return Preferences::read(dir)?.value(dir, key);
    }
    match key {
        "onSwitch" | "onClose" => composition::set(dir, key == "onClose", value)?,
        "undoPick" if (0..=1).contains(&value) => composition::set_undo_pick(dir, value == 1)?,
        _ => {
            let _guard = file::lock(&dir.join(NAME))?;
            let mut prefs = Preferences::read(dir)?;
            prefs.assign(dir, key, value)?;
            prefs.save(dir)?;
        }
    }
    Ok(value)
}

pub fn reorder(dir: &Path, code: &str, direction: &str) -> io::Result<String> {
    let _guard = file::lock(&dir.join(NAME))?;
    let mut prefs = Preferences::read(dir)?;
    let mut list = prefs.modes()?;
    let i = list
        .iter()
        .position(|m| m.code() == code)
        .ok_or_else(|| invalid("disabled input method"))?;
    let j = match direction {
        "up" if i > 0 => i - 1,
        "down" if i + 1 < list.len() => i + 1,
        _ => return Err(invalid("end of list")),
    };
    list.swap(i, j);
    prefs.0["modes"] = json!(list.into_iter().map(Mode::code).collect::<Vec<_>>());
    prefs.save(dir)?;
    prefs.summary(dir)
}
