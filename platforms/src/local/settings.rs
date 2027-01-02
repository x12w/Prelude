//! One view of everything that the settings programs change: the shared
//! profile, and the Linux appearance file that the desktop window writes.
//! Each change reads the file again, so that two open programs never undo
//! each other. Unknown fields stay as they are.
use super::theme::{self, Theme};
use crate::{catalog::invalid, commands, file, interface, personal, preferences};
use serde_json::{json, Value};
use shurufa_engine::native::Mode;
use std::{
    collections::HashMap,
    env, io,
    path::{Path, PathBuf},
    time::SystemTime,
};

const LIMIT: usize = 512 * 1024;

pub struct Method {
    pub id: i32,
    pub code: &'static str,
    pub installed: bool,
}

pub struct Settings {
    dir: PathBuf,
    desktop: Option<PathBuf>,
}

/// Flags of the appearance file, and their defaults.
const FLAGS: [(&str, bool); 5] = [
    ("vertical", false),
    ("quiet", false),
    ("reduceTransparency", false),
    ("rememberAccent", false),
    ("nativePanel", true),
];

impl Settings {
    pub fn open() -> io::Result<Self> {
        let dir =
            crate::default_directory().ok_or_else(|| invalid("missing per-user directory"))?;
        let desktop = crate::profile::Legacy::path(&dir);
        Ok(Self { dir, desktop })
    }

    /// Every option by its name. Those of the appearance file start with
    /// `desk.`, and its style and accent are catalog positions.
    pub fn values(&self) -> io::Result<HashMap<String, i32>> {
        let prefs = preferences::Preferences::read(&self.dir)?;
        let mut all: HashMap<_, _> = prefs.snapshot(&self.dir)?.values.into_iter().collect();
        let doc = self.document()?;
        let theme = parsed(&doc)?;
        for (key, value) in [
            ("style", theme.look),
            ("accent", theme.accent),
            ("theme", theme.theme),
            ("fontSize", theme.font_size),
        ] {
            all.insert(format!("desk.{key}"), value);
        }
        for (key, default) in FLAGS {
            let value = doc[key].as_bool().unwrap_or(default);
            all.insert(format!("desk.{key}"), value.into());
        }
        if doc["rememberAccent"] == true {
            // Resolve once per settings change, never read the profile while drawing.
            for n in 0..Theme::base_count() as i32 {
                all.insert(
                    format!("desk.styleAccent.{n}"),
                    style_accent(&doc, theme, n)?,
                );
            }
        }
        if doc["privateMode"] == true {
            all.insert("private".into(), 1);
        }
        // Older releases keep this choice next to the appearance.
        if doc["wubi"] == true && all.get("managed") != Some(&1) {
            all.insert("default".into(), Mode::Wubi as i32);
        }
        all.insert(
            "tui.enabled".into(),
            super::tui::Profile::load().is_ok_and(|p| p.enabled).into(),
        );
        Ok(all)
    }

    /// The methods in the user's order, then those that are off.
    pub fn methods(&self) -> io::Result<Vec<Method>> {
        let shot = preferences::Preferences::read(&self.dir)?.snapshot(&self.dir)?;
        let installed = |code: &str| {
            let key = format!("installed.{code}");
            shot.values.iter().any(|(k, v)| *k == key && *v == 1)
        };
        Ok(shot
            .ordered
            .iter()
            .map(|&m| Method {
                id: m as i32,
                code: m.code(),
                installed: installed(m.code()),
            })
            .collect())
    }

    pub fn set(&self, key: &str, value: i32) -> io::Result<()> {
        if value < 0 {
            return Err(invalid("option out of range"));
        }
        if let Some(key) = key.strip_prefix("desk.") {
            return self.change(|doc| assign(doc, key, value));
        }
        if key == "tui.enabled" && value <= 1 {
            return super::tui::change("enabled", if value == 1 { "on" } else { "off" });
        }
        preferences::preference(&self.dir, key, value)?;
        // Either file keeps every client private. Only an explicit choice
        // clears both.
        if key == "private" && value == 0 && self.document()?["privateMode"] == true {
            self.change(|doc| {
                doc["privateMode"] = json!(false);
                Ok(())
            })?;
        }
        Ok(())
    }

    pub fn command(&self, op: &str, a: &str, b: &str, c: &str) -> io::Result<String> {
        commands::command(&self.dir, op, a, b, c)
    }

    /// A table to import, with the same bounds as in the desktop window, and
    /// what it holds if that replaces the present one.
    pub fn inspect(&self, table: &str, path: &Path) -> io::Result<(String, String)> {
        let limit = if table == "words" {
            512 << 10
        } else {
            personal::LIMIT
        };
        let text = String::from_utf8(file::read(path, limit)?)
            .map_err(|_| invalid("the file is not UTF-8"))?;
        if text.contains('\0') {
            return Err(invalid("the file is not text"));
        }
        let approval = if table == "words" {
            self.command("words.preview", &text, "", "")?
        } else {
            String::new()
        };
        Ok((text, approval))
    }

    /// Readable by the user only, as it holds what they typed.
    pub fn export(&self, table: &str, path: &Path) -> io::Result<()> {
        use std::{io::Write, os::unix::fs::OpenOptionsExt};
        let text = self.command(&format!("{table}.list"), "", "", "")?;
        // Never replace a file that is already there.
        let mut out = std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(path)?;
        out.write_all(text.as_bytes())
    }

    /// Changes whenever any of the files does.
    pub fn stamp(&self) -> Vec<Option<(SystemTime, u64, u64)>> {
        let names = [
            preferences::NAME,
            personal::PHRASES,
            personal::HISTORY,
            personal::MODEL,
            crate::word_pack::NAME,
            crate::bundles::STATE,
            "keyboard-style.v1",
        ];
        let mut all: Vec<_> = names
            .iter()
            .map(|n| file::stamp(&self.dir.join(n)))
            .collect();
        all.push(self.desktop.as_deref().and_then(file::stamp));
        all
    }

    /// The user's file, or the one of the system that the desktop starts from.
    fn document(&self) -> io::Result<Value> {
        let paths = env::var_os("XDG_CONFIG_DIRS")
            .filter(|p| !p.is_empty())
            .unwrap_or_else(|| "/etc/xdg".into());
        let system = env::split_paths(&paths)
            .filter(|p| p.is_absolute())
            .map(|p| p.join("prelude/desktop.json"));
        for path in self.desktop.iter().cloned().chain(system) {
            if let Some(doc) = read(&path)? {
                parsed(&doc)?;
                return Ok(doc);
            }
        }
        Ok(json!({}))
    }

    fn change(&self, edit: impl FnOnce(&mut Value) -> io::Result<()>) -> io::Result<()> {
        let path = self
            .desktop
            .as_deref()
            .ok_or_else(|| invalid("missing configuration directory"))?;
        update(
            path,
            || self.document(),
            |doc| {
                edit(doc)?;
                if let Some(fields) = doc.as_object_mut() {
                    fields.remove("autoNext");
                }
                parsed(doc).map(|_| ())
            },
        )
    }
}

fn parsed(doc: &Value) -> io::Result<Theme> {
    // Do not overwrite malformed fields which the graphical settings cannot load.
    for key in ["privateMode", "wubi", "rememberAccent", "nativePanel"] {
        if doc.get(key).is_some_and(|v| !v.is_boolean()) {
            return Err(invalid("invalid desktop flag"));
        }
    }
    if let Some(saved) = doc.get("savedAccents") {
        let entries = saved
            .as_object()
            .ok_or_else(|| invalid("invalid saved accents"))?;
        if entries.len() > Theme::names().count()
            || entries.iter().any(|(name, color)| {
                !Theme::names().any(|(id, _)| id == name)
                    || !Theme::accents().any(|(id, _)| color == id)
            })
        {
            return Err(invalid("unknown style or accent"));
        }
    }
    crate::profile::Legacy::visit_shortcuts(doc, |_, _| {})?;
    theme::parse_document(doc).ok_or_else(|| invalid("unreadable desktop.json"))
}

pub(super) fn read(path: &Path) -> io::Result<Option<Value>> {
    match std::fs::metadata(path) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        meta if meta.as_ref().is_ok_and(|m| m.len() > LIMIT as u64) => {
            return Err(invalid("settings too large"))
        }
        meta => meta?,
    };
    let doc: Value = serde_json::from_slice(&std::fs::read(path)?)?;
    if !doc.is_object() {
        return Err(invalid("settings are not an object"));
    }
    Ok(Some(doc))
}

fn update(
    path: &Path,
    load: impl FnOnce() -> io::Result<Value>,
    edit: impl FnOnce(&mut Value) -> io::Result<()>,
) -> io::Result<()> {
    use io::Write;
    // A graphical settings window may be saving. Keep the terminal responsive.
    let _guard = file::try_lock(path)?;
    let mut doc = load()?;
    edit(&mut doc)?;
    doc["version"] = json!(1);
    let mut data = serde_json::to_vec_pretty(&doc)?;
    data.push(b'\n');
    if data.len() > LIMIT {
        return Err(invalid("settings too large"));
    }
    // Keep a link to a file that is managed elsewhere.
    let target = path.canonicalize().unwrap_or_else(|_| path.to_owned());
    file::replace(&target, |out| out.write_all(&data))
}

/// Change one small document of the same directory, such as `tui.json`.
pub(super) fn edit(
    path: &Path,
    change: impl FnOnce(&mut Value) -> io::Result<()>,
) -> io::Result<()> {
    let load = || Ok(read(path)?.unwrap_or_else(|| json!({})));
    update(path, load, change)
}

fn id(
    names: impl Iterator<Item = (&'static str, &'static str)>,
    n: i32,
) -> io::Result<&'static str> {
    names
        .map(|n| n.0)
        .nth(n as usize)
        .ok_or_else(|| invalid("option out of range"))
}

/// As `Preferences` of the desktop window: a style may remember its accent.
fn style_accent(doc: &Value, old: Theme, look: i32) -> io::Result<i32> {
    if doc["rememberAccent"] != true || old.look == look {
        return Ok(old.accent);
    }
    let name = id(Theme::names(), look)?;
    let color = doc["savedAccents"][name]
        .as_str()
        .unwrap_or_else(|| Theme::suggested(look));
    Theme::accents()
        .position(|(id, _)| id == color)
        .map(|n| n as i32)
        .ok_or_else(|| invalid("unknown accent"))
}

fn assign(doc: &mut Value, key: &str, value: i32) -> io::Result<()> {
    let old = parsed(doc)?;
    match key {
        "style" => {
            let name = id(Theme::names(), value)?;
            let accent = style_accent(doc, old, value)?;
            doc[key] = json!(name);
            if accent != old.accent {
                doc["accent"] = json!(id(Theme::accents(), accent)?);
            }
        }
        "accent" => doc["accent"] = json!(id(Theme::accents(), value)?),
        "theme" | "fontSize" => doc[key] = json!(value),
        _ if FLAGS.iter().any(|f| f.0 == key) && value <= 1 => doc[key] = json!(value == 1),
        _ => return Err(invalid("unknown option")),
    }
    if doc["rememberAccent"] == true && matches!(key, "style" | "accent" | "rememberAccent") {
        let now = parsed(doc)?;
        let style = id(Theme::names(), now.look)?;
        if !doc["savedAccents"].is_object() {
            doc["savedAccents"] = json!({});
        }
        doc["savedAccents"][style] = json!(id(Theme::accents(), now.accent)?);
    }
    Ok(())
}

/// The display language for a setting, 0 for Chinese.
pub fn locale(setting: i32) -> i32 {
    let system = ["LC_ALL", "LC_MESSAGES", "LANG"]
        .iter()
        .find_map(|k| env::var(k).ok().filter(|v| !v.is_empty()))
        .unwrap_or_default();
    interface::resolve(setting, &system)
}

/// An application label in that language, or the label itself.
pub fn label(locale: i32, key: &str) -> &str {
    interface::label(locale, key).unwrap_or(key)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn appearance_changes_keep_everything_else() {
        let mut doc = json!({"style": "porcelain", "accent": "cobalt", "future": 7,
            "shortcuts": {"wx": "闻弦"}});
        assign(&mut doc, "rememberAccent", 1).unwrap();
        assert_eq!(doc["savedAccents"], json!({"porcelain": "cobalt"}));
        assign(&mut doc, "accent", 8 - 7).unwrap();
        assert_eq!(doc["accent"], "bamboo");
        assign(&mut doc, "style", 5).unwrap();
        assert_eq!(
            (&doc["style"], &doc["accent"]),
            (&json!("letter"), &json!("cinnabar"))
        );
        assign(&mut doc, "style", 4).unwrap();
        assert_eq!(doc["accent"], "bamboo");
        assign(&mut doc, "fontSize", 15).unwrap();
        assign(&mut doc, "vertical", 1).unwrap();
        assert!(assign(&mut doc, "style", 400).is_err());
        assert!(assign(&mut doc, "vertical", 2).is_err());
        assert!(assign(&mut doc, "shortcuts", 1).is_err());
        assert_eq!(
            (&doc["future"], &doc["shortcuts"]["wx"]),
            (&json!(7), &json!("闻弦"))
        );
        assign(&mut doc, "fontSize", 40).unwrap();
        assert!(parsed(&doc).is_err());
    }

    #[test]
    fn a_broken_file_is_never_replaced() {
        let dir = env::temp_dir().join(format!("prelude-settings-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("desktop.json");
        let settings = Settings {
            dir: dir.join("data"),
            desktop: Some(path.clone()),
        };
        settings.set("desk.theme", 2).unwrap();
        assert_eq!(settings.values().unwrap()["desk.theme"], 2);
        {
            let _writer = file::lock(&path).unwrap();
            let busy = settings.set("desk.theme", 1).unwrap_err();
            assert_eq!(busy.kind(), io::ErrorKind::WouldBlock);
            assert_eq!(settings.values().unwrap()["desk.theme"], 2);
        }
        let out = settings.set("desk.theme", 3);
        assert!(out.is_err() && settings.values().unwrap()["desk.theme"] == 2);
        // The other program wrote meanwhile.
        edit(&path, |doc| {
            doc["vertical"] = json!(true);
            Ok(())
        })
        .unwrap();
        settings.set("desk.fontSize", 16).unwrap();
        let all = settings.values().unwrap();
        assert_eq!(
            (
                all["desk.vertical"],
                all["desk.fontSize"],
                all["desk.theme"]
            ),
            (1, 16, 2)
        );
        settings.set("private", 1).unwrap();
        edit(&path, |doc| {
            doc["privateMode"] = json!(true);
            Ok(())
        })
        .unwrap();
        settings.set("private", 0).unwrap();
        assert_eq!(settings.values().unwrap()["private"], 0);
        edit(&path, |doc| {
            doc["autoNext"] = json!(true);
            doc["future"] = json!({"v": [1, true]});
            doc["rememberAccent"] = json!(true);
            doc["savedAccents"] = json!({"letter":"bamboo"});
            Ok(())
        })
        .unwrap();
        let before = settings.values().unwrap();
        for n in [5, 4] {
            settings.set("desk.style", n).unwrap();
            assert_eq!(
                before[&format!("desk.styleAccent.{n}")],
                settings.values().unwrap()["desk.accent"]
            );
        }
        let updated = read(&path).unwrap().unwrap();
        assert!(updated.get("autoNext").is_none());
        assert_eq!(updated["future"], json!({"v": [1, true]}));
        for broken in [
            json!({"savedAccents": {"letter": "??"}}),
            json!({"nativePanel": 1}),
            json!({"shortcuts": {"x": 1}}),
        ] {
            let bytes = serde_json::to_vec(&broken).unwrap();
            std::fs::write(&path, &bytes).unwrap();
            assert!(settings.set("desk.theme", 1).is_err() && settings.values().is_err());
            assert_eq!(std::fs::read(&path).unwrap(), bytes);
        }
        std::fs::write(&path, "{\"style\": ").unwrap();
        assert!(settings.set("desk.theme", 1).is_err() && settings.values().is_err());
        assert_eq!(std::fs::read(&path).unwrap(), b"{\"style\": ");
        std::fs::remove_dir_all(dir).unwrap();
    }
}
