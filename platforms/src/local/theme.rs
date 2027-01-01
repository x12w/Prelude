//! Only numeric appearance values leave the service. In particular, GUI
//! clients never read the profile containing shortcuts or learned words.
use crate::keyboard::Style;
use serde::{Deserialize, Serialize};
use shurufa_engine::native::desktop::Appearance;
use std::path::Path;

#[derive(Debug, Serialize, Deserialize, Clone, Copy)]
#[serde(rename_all = "camelCase")]
pub struct Theme {
    pub look: i32,
    pub accent: i32,
    pub theme: i32,
    pub font_size: i32,
    pub vertical: bool,
    pub quiet: bool,
    pub opaque: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub custom: Option<Style>,
}

impl Default for Theme {
    fn default() -> Self {
        Self {
            look: 0,
            accent: 0,
            theme: 0,
            font_size: 13,
            vertical: false,
            quiet: false,
            opaque: false,
            custom: None,
        }
    }
}

/// The colors of a panel, RGB24.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Palette {
    pub base: u32,
    pub ink: u32,
    pub muted: u32,
    pub edge: u32,
    pub key: u32,
    pub accent: u32,
    pub on_accent: u32,
    /// The accent where it is text on `base`.
    pub tint: u32,
}

impl Theme {
    #[cfg(any(unix, windows))]
    pub(super) fn valid(&self) -> bool {
        (0..=255).contains(&self.look)
            && (0..=255).contains(&self.accent)
            && (0..=2).contains(&self.theme)
            && (10..=22).contains(&self.font_size)
            && self.custom.is_none_or(|c| {
                c.enabled == 1
                    && c.radius <= 24
                    && c.border <= 2
                    && c.light.into_iter().chain(c.dark).all(|rgb| rgb <= 0xffffff)
            })
    }
}

/// Without a separate desktop theme file, the profile that the session reads
/// anyway already holds the appearance.
#[cfg(not(target_os = "linux"))]
pub(super) struct Source(Option<std::path::PathBuf>);
#[cfg(not(target_os = "linux"))]
impl Source {
    pub(super) fn new(user: Option<&Path>) -> Self {
        Self(user.map(Path::to_owned))
    }
    pub(super) fn read(&self, now: Appearance) -> Theme {
        let custom = self.0.as_deref().map(crate::keyboard::current_style);
        Theme {
            look: now.look,
            accent: now.accent,
            theme: now.theme,
            font_size: now.font_size,
            vertical: now.vertical != 0,
            quiet: now.quiet != 0,
            opaque: now.opaque != 0,
            custom: custom.filter(|style| style.enabled == 1),
        }
    }
}

#[cfg(target_os = "linux")]
pub(super) use linux::{parse_document, Source};

#[cfg(target_os = "linux")]
mod linux {
    use super::*;
    use crate::file::{self, Stamp};
    use serde_json::Value;
    use std::{
        path::PathBuf,
        sync::{Mutex, OnceLock},
    };

    fn catalog() -> &'static (Value, Value) {
        static CATALOG: OnceLock<(Value, Value)> = OnceLock::new();
        CATALOG.get_or_init(|| {
            (
                serde_json::from_str(include_str!("../../linux/desktop/theme/catalog.json"))
                    .unwrap(),
                serde_json::from_str(include_str!("../../linux/desktop/theme/presets.json"))
                    .unwrap(),
            )
        })
    }

    impl Theme {
        /// For renderers without the graphics stack. As in Ribbon, a preset
        /// or user palette owns all of its colors.
        pub fn palette(&self, dark: bool) -> Option<Palette> {
            if let Some(custom) = self.custom {
                let [base, key, _, ink, accent, on_accent] =
                    if dark { custom.dark } else { custom.light };
                return Some(Palette {
                    base,
                    ink,
                    muted: mix(ink, base, 0.35),
                    edge: mix(ink, base, 0.65),
                    key,
                    accent,
                    on_accent,
                    tint: readable(accent, base, ink),
                });
            }
            let (core, presets) = catalog();
            let mode = if dark { "dark" } else { "light" };
            let look = usize::try_from(self.look).ok()?;
            let color = |v: &Value| u32::from_str_radix(v.as_str()?.strip_prefix('#')?, 16).ok();
            let styles = core["styles"].as_array()?;
            let (colors, accent, on_accent) = if look < styles.len() {
                (
                    &styles[look][mode],
                    color(&core["accents"][self.accent as usize][mode])?,
                    color(&core["onAccent"][mode])?,
                )
            } else {
                let colors = &presets["styles"][look - styles.len()][mode];
                (
                    colors,
                    color(&colors["accent"])?,
                    color(&colors["onAccent"])?,
                )
            };
            if look == 0 {
                // Frosted glass needs what is behind it. Use neutral grays.
                let mut brand = if dark { DARK } else { LIGHT };
                if self.accent != 0 {
                    brand.accent = accent;
                    brand.on_accent = on_accent;
                    brand.tint = readable(accent, brand.base, brand.ink);
                }
                return Some(brand);
            }
            let (base, ink) = (color(&colors["base"])?, color(&colors["ink"])?);
            Some(Palette {
                base,
                ink,
                muted: color(&colors["muted"])?,
                edge: color(&colors["edge"])?,
                key: color(&colors["key"])?,
                accent,
                on_accent,
                tint: readable(accent, base, ink),
            })
        }

        /// A built-in appearance by its identifier in the settings, with the
        /// accent that belongs to it.
        pub fn named(id: &str) -> Option<Self> {
            let look = Self::names().position(|(name, _)| name == id)?;
            let accent = catalog().0["styles"][look]["accent"].as_str();
            let accent = Self::accents().position(|(name, _)| Some(name) == accent);
            Some(Self {
                look: look as i32,
                accent: accent.unwrap_or(0) as i32,
                ..Self::default()
            })
        }

        pub fn names() -> impl Iterator<Item = (&'static str, &'static str)> {
            let (core, presets) = catalog();
            [core, presets]
                .into_iter()
                .filter_map(|doc| doc["styles"].as_array())
                .flatten()
                .filter_map(|s| Some((s["id"].as_str()?, s["name"].as_str()?)))
        }

        pub fn base_count() -> usize {
            catalog().0["styles"].as_array().map_or(0, Vec::len)
        }

        /// The heading before this swatch, in the same order as the desktop.
        pub fn heading(look: usize) -> Option<&'static str> {
            if look == 0 {
                return Some("外观样式");
            }
            let at = look.checked_sub(Self::base_count())?;
            let presets = &catalog().1;
            let styles = presets["styles"].as_array()?;
            let group = styles.get(at)?["group"].as_str()?;
            if at > 0 && styles[at - 1]["group"] == group {
                return None;
            }
            presets["groups"]
                .as_array()?
                .iter()
                .find(|g| g["id"] == group)?["name"]
                .as_str()
        }

        /// The identifier of a built-in appearance.
        pub fn id(&self) -> &'static str {
            let at = usize::try_from(self.look).unwrap_or(usize::MAX);
            Self::names().nth(at).map_or("frosted", |n| n.0)
        }

        pub fn accents() -> impl Iterator<Item = (&'static str, &'static str)> {
            let all = catalog().0["accents"].as_array();
            all.into_iter()
                .flatten()
                .filter_map(|s| Some((s["id"].as_str()?, s["name"].as_str()?)))
        }

        /// The accent of a style that has none chosen. Presets ignore it.
        pub fn suggested(look: i32) -> &'static str {
            let style = &catalog().0["styles"][look as usize];
            style["accent"].as_str().unwrap_or("ocean")
        }
    }

    const DARK: Palette = Palette {
        base: 0x26272b,
        ink: 0xe6e8ec,
        muted: 0x979ca6,
        edge: 0x555963,
        key: 0x383a40,
        accent: 0x2b66f6,
        on_accent: 0xffffff,
        tint: 0x7fb2ff,
    };
    const LIGHT: Palette = Palette {
        base: 0xeceff4,
        ink: 0x1b1d22,
        muted: 0x5f6673,
        edge: 0xa9b1bf,
        key: 0xffffff,
        accent: 0x1f5fe0,
        on_accent: 0xffffff,
        tint: 0x1f5fe0,
    };

    fn channels(rgb: u32) -> [f64; 3] {
        let [_, r, g, b] = rgb.to_be_bytes();
        [r, g, b].map(f64::from)
    }

    fn mix(a: u32, b: u32, share: f64) -> u32 {
        let (a, b) = (channels(a), channels(b));
        (0..3).fold(0, |rgb, i| {
            rgb << 8 | (a[i] + (b[i] - a[i]) * share).round() as u32
        })
    }

    /// Contrast ratio as defined by WCAG 2.
    fn contrast(a: u32, b: u32) -> f64 {
        let light = |rgb| {
            let [r, g, b] = channels(rgb).map(|c| {
                let c = c / 255.0;
                if c <= 0.04045 {
                    c / 12.92
                } else {
                    ((c + 0.055) / 1.055).powf(2.4)
                }
            });
            0.2126 * r + 0.7152 * g + 0.0722 * b + 0.05
        };
        let (a, b) = (light(a), light(b));
        a.max(b) / a.min(b)
    }

    fn readable(accent: u32, base: u32, ink: u32) -> u32 {
        if contrast(accent, base) >= 3.0 {
            accent
        } else {
            ink
        }
    }

    /// The same built-in identifiers and ordering as the desktop renderer.
    /// No UI assets, CSS or untrusted strings cross the transport.
    pub(crate) fn parse(data: &[u8]) -> Option<Theme> {
        let doc: Value = serde_json::from_slice(data).ok()?;
        parse_document(&doc)
    }

    pub(crate) fn parse_document(doc: &Value) -> Option<Theme> {
        if !doc.is_object() || doc.get("version").is_some_and(|v| v != 1) {
            return None;
        }
        let (core, presets) = catalog();
        let style = doc.get("style").map_or(Some("frosted"), Value::as_str)?;
        let accent = doc.get("accent").map_or(Some("ocean"), Value::as_str)?;
        let look = core["styles"]
            .as_array()?
            .iter()
            .chain(presets["styles"].as_array()?)
            .position(|entry| entry["id"] == style)?;
        let accent = core["accents"]
            .as_array()?
            .iter()
            .position(|entry| entry["id"] == accent)?;
        let number = |key: &str, default| {
            doc.get(key)
                .map_or(Some(default), Value::as_i64)
                .and_then(|v| i32::try_from(v).ok())
        };
        let flag = |key: &str| doc.get(key).map_or(Some(false), Value::as_bool);
        let theme = Theme {
            look: look as i32,
            accent: accent as i32,
            theme: number("theme", 0)?,
            font_size: number("fontSize", 13)?,
            vertical: flag("vertical")?,
            quiet: flag("quiet")?,
            opaque: flag("reduceTransparency")?,
            custom: None,
        };
        theme.valid().then_some(theme)
    }

    #[derive(Default)]
    struct Cache {
        active: Option<(usize, Stamp)>,
        theme: Theme,
    }

    pub(crate) struct Source {
        user: Option<PathBuf>,
        files: Vec<PathBuf>,
        cache: Mutex<Cache>,
    }

    impl Source {
        pub(crate) fn new(user: Option<&Path>) -> Self {
            let mut files = vec![];
            if let Some(path) = user.and_then(crate::profile::Legacy::path) {
                files.push(path);
                let paths = std::env::var_os("XDG_CONFIG_DIRS")
                    .filter(|p| !p.is_empty())
                    .unwrap_or_else(|| "/etc/xdg".into());
                files.extend(
                    std::env::split_paths(&paths)
                        .filter(|p| p.is_absolute())
                        .map(|p| p.join("prelude/desktop.json")),
                );
            }
            Self {
                user: user.map(Path::to_owned),
                files,
                cache: Default::default(),
            }
        }

        pub(crate) fn read(&self, _: Appearance) -> Theme {
            let Some(user) = &self.user else {
                return Theme::default();
            };
            let mut cache = self.cache.lock().unwrap_or_else(|e| e.into_inner());
            let active = self
                .files
                .iter()
                .enumerate()
                .find_map(|(i, path)| file::stamp(path).map(|stamp| (i, Some(stamp))));
            if cache.active != active {
                cache.theme = active
                    .and_then(|(i, _)| {
                        file::read(&self.files[i], 512 * 1024)
                            .ok()
                            .and_then(|data| parse(&data))
                    })
                    .unwrap_or_default();
                cache.active = active;
            }
            let custom = crate::keyboard::current_style(user);
            Theme {
                custom: (custom.enabled == 1).then_some(custom),
                ..cache.theme
            }
        }
    }

    #[test]
    fn translated_theme_contains_no_profile_values() {
        let data=br#"{"style":"clear","accent":"indigo","theme":1,"fontSize":13,"shortcuts":{"x":"example"}}"#;
        let theme = parse(data).unwrap();
        assert_eq!(
            (theme.look, theme.accent, theme.theme, theme.font_size),
            (12, 7, 1, 13)
        );
        let light = theme.palette(false).unwrap();
        assert_eq!((light.accent, light.on_accent), (0x0a5fc9, 0xffffff));
        assert_eq!(Theme::default().palette(true), Some(DARK));
        assert_eq!(Theme::names().count(), 92);
        let groups: Vec<_> = (0..Theme::names().count())
            .filter_map(Theme::heading)
            .collect();
        assert_eq!(Theme::base_count(), 12);
        assert_eq!(groups.len(), 13);
        assert_eq!(groups.first(), Some(&"外观样式"));
        assert_eq!(groups.last(), Some(&"四季与节庆"));
        for (look, (id, _)) in Theme::names().enumerate() {
            let named = Theme::named(id).unwrap();
            assert_eq!(named.look, look as i32);
            for dark in [false, true] {
                let p = named.palette(dark).unwrap();
                for (a, b, least) in [
                    (p.ink, p.base, 4.5),
                    (p.muted, p.base, 4.5),
                    (p.tint, p.base, 3.0),
                    (p.tint, p.key, 2.9),
                    (p.on_accent, p.accent, 4.5),
                ] {
                    assert!(contrast(a, b) >= least, "{id} {dark} {:.2}", contrast(a, b));
                }
            }
        }
        assert!(Theme { look: 255, ..theme }.palette(true).is_none());
        assert!(!serde_json::to_string(&theme).unwrap().contains("example"));
        assert!(parse(br#"{"style":"unknown"}"#).is_none());
        assert!(parse(br#"{"theme":0.5}"#).is_none());
        assert!(parse(br#"{"fontSize":300}"#).is_none());
    }
}
