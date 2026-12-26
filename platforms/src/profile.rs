//! The desktop adapter never handles network requests. All filesystem reads
//! are bounded, use per-user paths, and are shared across editor sessions.
use crate::{
    bundles,
    personal::{self, Table},
    preferences::{self, Preferences},
};
use shurufa_engine::native::{
    desktop::{Clock, Desktop, Ranking, Selection, Settings},
    Choice, Mode,
};
use std::{
    collections::HashMap,
    path::{Path, PathBuf},
    sync::Mutex,
    time::SystemTime,
};

// Atomic replacement can preserve both length and modification time. Detect
// same-sized imports too, including edits by a different settings process.
pub(crate) type Stamp = Option<(SystemTime, u64, u64)>;
pub fn stamp(path: &Path) -> Stamp {
    let meta = path.metadata().ok()?;
    #[cfg(unix)]
    let identity = std::os::unix::fs::MetadataExt::ino(&meta);
    #[cfg(windows)]
    let identity = std::os::windows::fs::MetadataExt::creation_time(&meta);
    #[cfg(not(any(unix, windows)))]
    let identity = 0;
    Some((meta.modified().ok()?, meta.len(), identity))
}
// Older Linux releases store privacy, Wubi and a short list of
// personal abbreviations alongside the appearance. An IBus or Fcitx client
// must honor those settings even before the first settings-window launch.
#[cfg(target_os = "linux")]
#[derive(Default)]
struct Legacy {
    path: Option<PathBuf>,
    stamp: Stamp,
    shortcuts: std::collections::BTreeMap<String, String>,
}
#[cfg(target_os = "linux")]
impl Legacy {
    fn path(dir: &Path) -> Option<PathBuf> {
        if crate::default_directory().as_deref() != Some(dir) {
            return None;
        }
        std::env::var_os("XDG_CONFIG_HOME")
            .map(PathBuf::from)
            .filter(|p| p.is_absolute())
            .or_else(|| {
                std::env::var_os("HOME")
                    .map(PathBuf::from)
                    .filter(|p| p.is_absolute())
                    .map(|p| p.join(".config"))
            })
            .map(|p| p.join("prelude/desktop.json"))
    }
    fn apply(&mut self, options: &mut Settings, managed: bool) -> std::io::Result<()> {
        use crate::catalog::invalid;
        use std::io::{self, Read};
        self.shortcuts.clear();
        let Some(path) = &self.path else {
            return Ok(());
        };
        let mut bytes = Vec::new();
        match std::fs::File::open(path) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
            f => f?.take((512 << 10) + 1).read_to_end(&mut bytes)?,
        };
        if bytes.len() > 512 << 10 {
            return Err(invalid("desktop profile too large"));
        }
        let settings: serde_json::Value = serde_json::from_slice(&bytes)?;
        if !settings.is_object() || settings.get("version").is_some_and(|v| v != 1) {
            return Err(invalid("desktop profile version"));
        }
        let flag = |key: &str, default: bool| {
            settings.get(key).map_or(Ok(default), |v| {
                v.as_bool().ok_or_else(|| invalid("desktop flag"))
            })
        };
        options.private |= flag("privateMode", false)?;
        if !managed && flag("wubi", false)? && options.enabled.contains(&Mode::Wubi) {
            options.default = Mode::Wubi;
        }
        if let Some(values) = settings.get("shortcuts") {
            let rows = values
                .as_object()
                .ok_or_else(|| invalid("invalid shortcuts"))?;
            if rows.len() > 1000 {
                return Err(invalid("too many shortcuts"));
            }
            for (key, value) in rows {
                let word = value.as_str().ok_or_else(|| invalid("invalid shortcut"))?;
                if key.is_empty()
                    || key.len() > 32
                    || !key.bytes().all(|c| c.is_ascii_lowercase())
                    || word.is_empty()
                    || word.len() > 256
                    || word.chars().any(char::is_control)
                {
                    return Err(invalid("invalid shortcut"));
                }
                self.shortcuts.insert(key.to_owned(), word.to_owned());
            }
        }
        Ok(())
    }
}

#[derive(Default)]
struct Cached {
    prefs: Preferences,
    options: Settings,
    phrases: Table,
    history: Table,
    config: Stamp,
    words: Stamp,
    counts: [Stamp; 2],
    packs: bundles::Shelf,
    personal_terms: crate::interests::Interests,
    dictionary: Stamp,
    observed: [Stamp; 4],
    initialized: bool,
    #[cfg(target_os = "linux")]
    legacy: Legacy,
}
impl Cached {
    fn refresh(&mut self, dir: &Path) {
        let updated = self.packs.refresh(dir);
        let mut changed_sources = updated;
        let epoch = self.options.sources;
        #[cfg(target_os = "linux")]
        let updated = {
            let legacy = self.legacy.path.as_deref().and_then(stamp);
            let changed = legacy != self.legacy.stamp;
            self.legacy.stamp = legacy;
            updated || changed
        };
        let stamp = stamp(&dir.join(preferences::NAME));
        if !self.initialized || self.config != stamp || updated {
            self.config = stamp;
            self.initialized = true;
            let input = Preferences::read(dir);
            let failed = input.is_err();
            let prefs = input.unwrap_or_default();
            for key in ["interests", "wordPack", "suggestHours", "reviewOnly"] {
                changed_sources |= prefs.get(key).ok() != self.prefs.get(key).ok();
            }
            if self.prefs.flag("reviewOnly") != prefs.flag("reviewOnly") {
                self.history.forget_links(None);
            }
            self.prefs = prefs;
            let next = self.prefs.settings(|m| self.packs.has(m));
            if next.adaptive != self.options.adaptive || next.context != self.options.context {
                self.history.forget_links(None);
            } else {
                for m in Mode::ALL {
                    let (a, b) = (self.options.skip(m), next.skip(m));
                    if a.learn != b.learn
                        || a.context != b.context
                        || (m == Mode::Pinyin && next.english != self.options.english)
                    {
                        self.history.forget_links(Some(m));
                    }
                }
            }
            self.options = next;
            #[cfg(target_os = "linux")]
            let previous_shortcuts = std::mem::take(&mut self.legacy.shortcuts);
            #[cfg(target_os = "linux")]
            let failed = failed
                || self
                    .legacy
                    .apply(&mut self.options, self.prefs.flag("managed"))
                    .is_err();
            #[cfg(target_os = "linux")]
            {
                changed_sources |= self.legacy.shortcuts != previous_shortcuts;
            }
            // Corrupt or inaccessible preferences must fail closed.
            if failed {
                self.options.private = true;
            }
        }
        // Detect imports, removals and history edits made from a separate
        // settings process. The tables themselves are loaded only on demand.
        if !self.options.private {
            let sources = [
                (self.options.phrases, personal::PHRASES),
                (self.prefs.flag("wordPack"), crate::word_pack::NAME),
                (self.options.learn, personal::HISTORY),
                (self.options.learn, personal::MODEL),
            ];
            for (old, (enabled, name)) in self.observed.iter_mut().zip(sources) {
                let current = if enabled {
                    crate::profile::stamp(&dir.join(name))
                } else {
                    None
                };
                changed_sources |= current != *old;
                *old = current;
            }
        }
        if self.options.private || !self.options.learn || self.counts != self.observed[2..] {
            self.history = Table::default();
            self.counts = [None; 2];
        }
        self.options.sources = epoch.wrapping_add(u64::from(changed_sources));
    }
    fn load_history(&mut self, dir: &Path) -> std::io::Result<()> {
        let latest = [self.observed[2], self.observed[3]];
        if latest != self.counts {
            self.history = Table::with_model(dir)?;
            self.counts = latest;
        }
        self.history
            .configure(self.prefs.flag("reviewOnly"), self.options.english);
        Ok(())
    }
    fn promote(&mut self, dir: &Path, input: Ranking<'_>, out: &mut Vec<Choice>) {
        let (m, raw, ctx) = (input.mode, input.raw, input.context);
        if self.options.private || raw.is_empty() {
            return;
        }
        let skip = self.options.skip(m);
        let normal = !input.remainder && !input.append_only;
        if normal && !skip.interests && self.prefs.flag("interests") {
            self.packs.promote(m, raw, ctx, out);
        }
        if normal && !skip.word_pack && m == Mode::Pinyin && self.prefs.flag("wordPack") {
            let stamp = stamp(&dir.join(crate::word_pack::NAME));
            if stamp != self.dictionary {
                self.personal_terms = crate::word_pack::index(dir).unwrap_or_default();
                self.dictionary = stamp;
            }
            self.personal_terms.promote(m, raw, ctx, out);
        }
        if self.options.learn && !skip.learn && self.load_history(dir).is_ok() {
            let hours = self.prefs.get("suggestHours").unwrap_or(24) as u64;
            if self.options.adaptive {
                self.history.predict(&input, hours, out);
            } else if normal {
                self.history.promote(m, raw, hours, out);
            }
        }
        if normal && self.options.phrases && !skip.phrases {
            let latest = stamp(&dir.join(personal::PHRASES));
            if latest != self.words {
                self.phrases = Table::read(dir, false).unwrap_or_default();
                self.words = latest;
            }
            self.phrases.promote(m, raw, 0, out);
            #[cfg(target_os = "linux")]
            if m == Mode::Pinyin {
                if let Some(word) = self.legacy.shortcuts.get(raw) {
                    out.retain(|v| v.text != *word);
                    out.insert(
                        0,
                        Choice {
                            text: word.clone(),
                            consumed: raw.len(),
                            hint: String::new(),
                        },
                    );
                }
            }
        }
    }
}
pub struct Profile {
    dir: PathBuf,
    cache: Mutex<Cached>,
    symbols: HashMap<&'static str, HashMap<String, String>>,
}
impl Profile {
    pub fn new(dir: PathBuf, resources: &shurufa_engine::native::ffi::Shared) -> Self {
        let symbols = Mode::ALL
            .into_iter()
            .filter(|m| m.foreign())
            .map(|m| {
                let code = m.code();
                let words = resources
                    .symbol_names(code)
                    .map(|(word, icon)| (crate::scripts::fold(code, word), icon.to_owned()))
                    .collect();
                (code, words)
            })
            .collect();
        let mut cache = Cached::default();
        #[cfg(target_os = "linux")]
        {
            cache.legacy.path = Legacy::path(&dir);
        }
        cache.refresh(&dir);
        Self {
            dir,
            cache: Mutex::new(cache),
            symbols,
        }
    }
    fn symbol(&self, m: Mode, key: &str) -> Option<&str> {
        self.symbols
            .get(m.code())
            .and_then(|table| table.get(key))
            .map(String::as_str)
            .or_else(|| crate::international::legacy_symbol(m.code(), key))
    }
}
impl Desktop for Profile {
    fn options(&self) -> Settings {
        let Ok(mut c) = self.cache.lock() else {
            return Settings {
                private: true,
                ..Default::default()
            };
        };
        c.refresh(&self.dir);
        c.options.clone()
    }
    fn ui_language(&self) -> i32 {
        self.cache
            .lock()
            .ok()
            .and_then(|c| c.prefs.get("uiLanguage").ok())
            .unwrap_or(0)
    }
    fn appearance(&self) -> shurufa_engine::native::desktop::Appearance {
        use shurufa_engine::native::desktop::Appearance;
        let Ok(c) = self.cache.lock() else {
            return Appearance::default();
        };
        let get = |key| c.prefs.get(key).unwrap_or(0);
        Appearance {
            look: get("look"),
            accent: get("accent"),
            theme: get("theme"),
            font_size: get("fontSize"),
            vertical: get("vertical"),
            quiet: get("quiet"),
            opaque: get("opaque"),
        }
    }
    fn now(&self) -> Option<Clock> {
        local_time()
    }
    fn display(&self, mode: Mode, raw: &str) -> String {
        crate::scripts::compose(mode.code(), raw)
    }
    fn candidates(&self, m: Mode, raw: &str, context: &str, private: bool) -> Vec<Choice> {
        let Ok(mut c) = self.cache.lock() else {
            return Vec::new();
        };
        let skip = c.options.skip(m);
        let (emoji, symbols) = (
            c.options.emoji && !skip.emoji,
            c.options.symbols && !skip.symbols,
        );
        let symbol = if symbols && !raw.is_empty() {
            self.symbol(m, &crate::scripts::key(m.code(), raw))
        } else {
            None
        };
        c.packs
            .language(&self.dir, m)
            .map_or_else(Vec::new, |model| {
                model.predict(raw, if private { "" } else { context }, emoji, symbol)
            })
    }
    fn expressions(&self, m: Mode, query: &str) -> Vec<String> {
        let Ok(mut c) = self.cache.lock() else {
            return Vec::new();
        };
        let key = crate::scripts::key(m.code(), query);
        let mut values = c
            .packs
            .language(&self.dir, m)
            .map_or_else(Vec::new, |model| model.expressions(&key));
        if let Some(symbol) = self.symbol(m, &key) {
            values.insert(0, symbol.to_owned());
        }
        values
    }
    fn rank(&self, input: Ranking<'_>, out: &mut Vec<Choice>) {
        if let Ok(mut c) = self.cache.lock() {
            c.promote(&self.dir, input, out);
        }
    }
    fn confirmed(&self, pick: &Selection, previous: Option<&Selection>) -> bool {
        let m = pick.mode;
        let Ok(mut c) = self.cache.lock() else {
            return false;
        };
        let path = self.dir.join(personal::HISTORY);
        let Ok(_guard) = crate::file::try_lock(&path) else {
            return false;
        };
        // Settings and the history can both change between picking a candidate
        // and the editor reporting success. Never rewrite a malformed import.
        c.refresh(&self.dir);
        if c.options.private
            || !c.options.learn
            || c.options.skip(m).learn
            || (m == Mode::Pinyin && pick.text.is_ascii() && !c.options.english)
            || (pick.segmented && !c.options.adaptive)
            || c.load_history(&self.dir).is_err()
        {
            return false;
        }
        // A foreign layout always offers a literal fallback even when the
        // letters do not form a word. Only learn a literal confirmed against
        // the actual language model, never an arbitrary string of keys.
        if pick.raw == pick.text && !c.options.adaptive {
            return false;
        }
        if m.foreign()
            && crate::scripts::compose(m.code(), &pick.raw) == pick.text
            && !c
                .packs
                .language(&self.dir, m)
                .is_some_and(|model| model.contains(&pick.text))
        {
            return false;
        }
        let previous = previous.filter(|last| {
            last.mode == m && c.options.adaptive && c.options.context && !c.options.skip(m).context
        });
        let Cached { history, prefs, .. } = &mut *c;
        match history.record(&self.dir, pick, previous, prefs) {
            Ok(true) => {
                c.counts = [stamp(&path), stamp(&self.dir.join(personal::MODEL))];
                c.observed[2] = c.counts[0];
                c.observed[3] = c.counts[1];
                c.options.sources = c.options.sources.wrapping_add(1);
                true
            }
            Ok(false) => false,
            Err(_) => {
                c.history = Table::default();
                c.counts = [None; 2];
                false
            }
        }
    }
}

fn local_time() -> Option<Clock> {
    let t: libc::time_t = personal::now().try_into().ok()?;
    let mut out = std::mem::MaybeUninit::<libc::tm>::uninit();
    // SAFETY: both arguments point to live, properly aligned local variables.
    // Only read the result after a successful conversion.
    let value = unsafe {
        #[cfg(windows)]
        if libc::localtime_s(out.as_mut_ptr(), &t) != 0 {
            return None;
        }
        #[cfg(unix)]
        if libc::localtime_r(&t, out.as_mut_ptr()).is_null() {
            return None;
        }
        #[cfg(not(any(unix, windows)))]
        return None;
        out.assume_init()
    };
    Some(Clock {
        year: (value.tm_year + 1900) as u32,
        month: (value.tm_mon + 1) as u32,
        day: value.tm_mday as u32,
        hour: value.tm_hour as u32,
        minute: value.tm_min as u32,
        second: value.tm_sec as u32,
    })
}
