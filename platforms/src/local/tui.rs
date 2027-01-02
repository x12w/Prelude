//! What the panel looks like: a shape, and a palette in the colors that the
//! terminal can show. Nothing here depends on the text of a candidate.
use super::{settings, theme::Theme};
use serde_json::{json, Value};
use std::{env, io, path::PathBuf, time::SystemTime};

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub enum Style {
    /// A plain block of color.
    Flat,
    /// A rounded frame, not filled, that carries the spelling and the page.
    #[default]
    Card,
    /// A colored edge. The highlighted word is tinted, not filled.
    Bar,
    /// Every candidate is a key cap.
    Keys,
    /// No background at all.
    Line,
    /// Spelling and candidates share one row.
    Compact,
    /// Frames of other lines. Only the dashed one is not filled.
    Double,
    Heavy,
    Dashed,
    /// A thin frame with a wall between the candidates of a row.
    Grid,
    /// A thick frame of half blocks around everything.
    Blocks,
    /// The spelling in a bar of the accent color, like a window title.
    Title,
    /// A plain block with a hard shadow.
    Shadow,
    /// A line above and below.
    Rules,
    /// Corner quotes around the highlighted word.
    Quote,
    /// A rail beside the candidates, thicker at the highlighted one.
    Rail,
}

impl Style {
    pub const ALL: [(Self, &'static str, &'static str); 16] = [
        (Self::Flat, "flat", "平铺"),
        (Self::Card, "card", "圆角卡片"),
        (Self::Bar, "bar", "侧条"),
        (Self::Keys, "keys", "键帽"),
        (Self::Line, "line", "极简"),
        (Self::Compact, "compact", "单行"),
        (Self::Double, "double", "双线框"),
        (Self::Heavy, "heavy", "粗线框"),
        (Self::Dashed, "dashed", "虚线框"),
        (Self::Grid, "grid", "格子"),
        (Self::Blocks, "blocks", "像素框"),
        (Self::Title, "title", "标题栏"),
        (Self::Shadow, "shadow", "投影"),
        (Self::Rules, "rules", "上下线"),
        (Self::Quote, "quote", "引号"),
        (Self::Rail, "rail", "滑轨"),
    ];

    /// Drawn on the terminal's own background. A fill would show outside the
    /// round corners of a frame.
    pub fn open(self) -> bool {
        matches!(self, Self::Line | Self::Card | Self::Dashed | Self::Rules)
    }

    /// The lines of a frame: corners and edges from the upper left, with the
    /// walls in the middle. The second set is ASCII.
    pub fn border(self) -> Option<[&'static str; 2]> {
        Some(match self {
            Self::Card => ["╭─╮│╰─╯", "+-+|+-+"],
            Self::Double => ["╔═╗║╚═╝", "+=+|+=+"],
            Self::Heavy => ["┏━┓┃┗━┛", "#=#|#=#"],
            Self::Dashed => ["┌╌┐╎└╌┘", "+-+:+-+"],
            Self::Grid => ["┌─┐│└─┘", "+-+|+-+"],
            Self::Blocks => ["▛▀▜▌▙▄▟", "#######"],
            Self::Rules => ["─── ───", "--- ---"],
            _ => return None,
        })
    }

    /// Identifier and label.
    pub fn names(self) -> (&'static str, &'static str) {
        let all = Self::ALL.iter().find(|s| s.0 == self);
        all.map_or(("", ""), |s| (s.1, s.2))
    }

    fn named(name: &str) -> Option<Self> {
        Self::ALL.iter().find(|s| s.1 == name).map(|s| s.0)
    }
}

/// Candidates in one row or below each other.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub enum Layout {
    #[default]
    Auto,
    Row,
    List,
}

impl Layout {
    pub fn vertical(self, desktop: bool) -> bool {
        match self {
            Self::Auto => desktop,
            Self::Row => false,
            Self::List => true,
        }
    }

    pub const ALL: [(Self, &'static str, &'static str); 3] = [
        (Self::Auto, "auto", "跟随桌面设置"),
        (Self::Row, "row", "横排"),
        (Self::List, "list", "竖排"),
    ];
}

/// The user's choice. Without colors or a layout the panel follows the
/// desktop settings.
#[derive(Clone, Copy, Default)]
pub struct Look {
    pub style: Style,
    pub colors: Option<Theme>,
    pub layout: Layout,
}

impl PartialEq for Look {
    fn eq(&self, other: &Self) -> bool {
        let colors = |look: &Self| look.colors.map(|c| c.look);
        (self.style, self.layout, colors(self)) == (other.style, other.layout, colors(other))
    }
}

/// A shape, colors and a layout that belong together. One with colors has
/// their name, and one without the name of its shape.
pub struct Preset {
    pub id: &'static str,
    style: Style,
    layout: Layout,
    colors: bool,
}

const fn own(id: &'static str, style: Style, layout: Layout) -> Preset {
    Preset {
        id,
        style,
        layout,
        colors: false,
    }
}

const fn dyed(id: &'static str, style: Style, layout: Layout) -> Preset {
    Preset {
        id,
        style,
        layout,
        colors: true,
    }
}

/// Each group has a heading in the settings.
pub const PRESETS: [(&str, &[Preset]); 8] = [
    (
        "跟随桌面设置",
        &[
            own("default", Style::Card, Layout::Auto),
            own("minimal", Style::Line, Layout::Row),
            own("single", Style::Compact, Layout::Row),
            own("sidebar", Style::Bar, Layout::List),
            own("double", Style::Double, Layout::Auto),
            own("heavy", Style::Heavy, Layout::Auto),
            own("dashed", Style::Dashed, Layout::Auto),
            own("grid", Style::Grid, Layout::Row),
            own("blocks", Style::Blocks, Layout::Auto),
            own("title", Style::Title, Layout::Auto),
            own("shadow", Style::Shadow, Layout::Auto),
            own("rules", Style::Rules, Layout::Auto),
            own("quote", Style::Quote, Layout::Auto),
            own("rail", Style::Rail, Layout::Row),
        ],
    ),
    (
        "开发者配色",
        &[
            dyed("catppuccin", Style::Card, Layout::List),
            dyed("nord", Style::Bar, Layout::Row),
            dyed("gruvbox", Style::Flat, Layout::Row),
            dyed("rosepine", Style::Bar, Layout::List),
            dyed("tokyonight", Style::Keys, Layout::Row),
            dyed("everforest", Style::Compact, Layout::Row),
        ],
    ),
    (
        "平面图形",
        &[
            dyed("eink", Style::Flat, Layout::Row),
            dyed("blueprint", Style::Card, Layout::List),
            dyed("contrast", Style::Flat, Layout::List),
            dyed("brutal", Style::Shadow, Layout::List),
            dyed("memphis", Style::Shadow, Layout::Row),
            dyed("swiss", Style::Rules, Layout::List),
            dyed("bento", Style::Grid, Layout::Row),
            dyed("sketch", Style::Dashed, Layout::List),
            dyed("popart", Style::Blocks, Layout::Row),
            dyed("deco", Style::Double, Layout::Row),
        ],
    ),
    (
        "国风",
        &[
            dyed("porcelain", Style::Card, Layout::Row),
            dyed("shuimo", Style::Line, Layout::List),
            dyed("dunhuang", Style::Flat, Layout::List),
            dyed("ruyao", Style::Compact, Layout::Row),
            dyed("qinglv", Style::Rail, Layout::Row),
            dyed("palace", Style::Double, Layout::List),
            dyed("zhujian", Style::Quote, Layout::List),
            dyed("luodian", Style::Rail, Layout::List),
            dyed("letter", Style::Rules, Layout::Row),
        ],
    ),
    (
        "怀旧数码",
        &[
            dyed("pixel", Style::Flat, Layout::List),
            dyed("amber", Style::Bar, Layout::List),
            dyed("cyber", Style::Keys, Layout::Row),
            dyed("desk95", Style::Title, Layout::List),
            dyed("vapor", Style::Title, Layout::Row),
            dyed("pixgarden", Style::Blocks, Layout::List),
        ],
    ),
    (
        "材质触感",
        &[
            dyed("mechanical", Style::Keys, Layout::Row),
            dyed("oled", Style::Rail, Layout::Row),
            dyed("walnut", Style::Heavy, Layout::List),
            dyed("brick", Style::Shadow, Layout::Row),
        ],
    ),
    (
        "城市与出行",
        &[
            dyed("metro", Style::Rail, Layout::List),
            dyed("ticket", Style::Dashed, Layout::Row),
            dyed("flap", Style::Grid, Layout::Row),
            dyed("hkneon", Style::Heavy, Layout::Row),
        ],
    ),
    (
        "自然与场景",
        &[
            dyed("starry", Style::Card, Layout::Row),
            dyed("sakura", Style::Keys, Layout::Row),
            dyed("aurora", Style::Line, Layout::Row),
            dyed("firefly", Style::Quote, Layout::Row),
            dyed("ginkgo", Style::Title, Layout::Row),
            dyed("lantern", Style::Double, Layout::List),
            dyed("matcha", Style::Quote, Layout::List),
        ],
    ),
];

impl Preset {
    pub fn look(&self) -> Look {
        Look {
            style: self.style,
            layout: self.layout,
            colors: self.colors.then(|| Theme::named(self.id)).flatten(),
        }
    }

    pub fn name(&self) -> &'static str {
        match self.id {
            "default" => "默认",
            id if self.colors => Theme::names().find(|n| n.0 == id).map_or(id, |n| n.1),
            _ => self.style.names().1,
        }
    }

    pub fn all() -> impl Iterator<Item = &'static Self> {
        PRESETS.iter().flat_map(|group| group.1)
    }

    pub fn named(id: &str) -> Option<&'static Self> {
        Self::all().find(|p| p.id == id)
    }
}

/// What the command line asks for. It wins over the file.
#[derive(Default)]
pub struct Wish {
    pub preset: Option<String>,
    pub style: Option<String>,
    pub colors: Option<String>,
}

impl Look {
    /// Command line first, then `tui.json` in the user's configuration.
    pub fn load(wish: &Wish) -> io::Result<Self> {
        // A typo must not keep a login shell from starting.
        let mut look = Self::saved().unwrap_or_else(|e| {
            eprintln!("prelude: tui.json: {e}");
            Self::default()
        });
        look.wish(wish)?;
        Ok(look)
    }

    pub fn saved() -> io::Result<Self> {
        Ok(Profile::load()?.look)
    }

    pub fn preset(&self) -> Option<&'static Preset> {
        Preset::all().find(|p| p.look() == *self)
    }

    /// The same display names in the terminal editor and the CLI. Keep
    /// identifiers separate so the file format never depends on a locale.
    pub fn name(&self, key: &str) -> &'static str {
        match key {
            "style" => self.style.names().1,
            "colors" => self
                .colors
                .and_then(|c| Theme::names().nth(c.look as usize))
                .map_or("跟随桌面设置", |n| n.1),
            "layout" => Layout::ALL
                .iter()
                .find(|l| l.0 == self.layout)
                .map_or("跟随桌面设置", |l| l.2),
            "preset" => self.preset().map_or("自定义", |p| p.name()),
            _ => "",
        }
    }

    pub fn value(&self, key: &str) -> &'static str {
        match key {
            "style" => self.style.names().0,
            "colors" => self.colors.map_or("auto", |c| c.id()),
            "layout" => Layout::ALL
                .iter()
                .find(|l| l.0 == self.layout)
                .map_or("auto", |l| l.1),
            "preset" => self.preset().map_or("custom", |p| p.id),
            _ => "",
        }
    }

    pub fn wish(&mut self, wish: &Wish) -> io::Result<()> {
        if let Some(id) = &wish.preset {
            *self = Preset::named(id).ok_or_else(|| unknown("preset"))?.look();
        }
        self.set(wish.style.as_deref(), wish.colors.as_deref())
    }

    fn read(&mut self, doc: &Value) -> io::Result<()> {
        self.set(doc["style"].as_str(), doc["colors"].as_str())?;
        if let Some(id) = doc["layout"].as_str() {
            let found = Layout::ALL.iter().find(|l| l.1 == id);
            self.layout = found.ok_or_else(|| unknown("layout"))?.0;
        }
        Ok(())
    }

    fn set(&mut self, style: Option<&str>, colors: Option<&str>) -> io::Result<()> {
        if let Some(name) = style {
            self.style = Style::named(name).ok_or_else(|| unknown("style"))?;
        }
        match colors {
            None => {}
            Some("auto") => self.colors = None,
            Some(id) => self.colors = Some(Theme::named(id).ok_or_else(|| unknown("colors"))?),
        }
        Ok(())
    }
}

fn unknown(what: &str) -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidInput,
        format!(
            "{} ({what})  prelude tui --help / prelude tui --styles",
            settings::label(crate::display_language(), "无效的终端设置")
        ),
    )
}

/// Tells one version of the file from the next.
pub fn stamp() -> Option<(SystemTime, u64, u64)> {
    use std::os::unix::fs::MetadataExt;
    let meta = path()?.metadata().ok()?;
    Some((meta.modified().ok()?, meta.len(), meta.ino()))
}

pub fn path() -> Option<PathBuf> {
    env::var_os("XDG_CONFIG_HOME")
        .map(PathBuf::from)
        .filter(|p| p.is_absolute())
        .or_else(|| Some(PathBuf::from(env::var_os("HOME")?).join(".config")))
        .map(|p| p.join("prelude/tui.json"))
}

/// The GUI, CLI and terminal settings all go through these operations.
/// Temporary --style overrides never enter the saved profile.
#[derive(Default)]
pub struct Profile {
    pub enabled: bool,
    pub look: Look,
}

impl Profile {
    pub fn load() -> io::Result<Self> {
        let Some(path) = path() else {
            return Ok(Self::default());
        };
        match settings::read(&path)? {
            Some(doc) => Self::parse(&doc),
            None => Ok(Self::default()),
        }
    }

    fn parse(doc: &Value) -> io::Result<Self> {
        if doc.get("version").is_some_and(|v| *v != 1)
            || doc.get("enabled").is_some_and(|v| !v.is_boolean())
            || ["colors", "style", "layout"]
                .iter()
                .any(|&k| doc.get(k).is_some_and(|v| !v.is_string()))
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                settings::label(crate::display_language(), "终端配置文件格式无效"),
            ));
        }
        let mut look = Look::default();
        look.read(doc)?;
        Ok(Self {
            enabled: doc["enabled"].as_bool().unwrap_or(false),
            look,
        })
    }

    pub fn summary(&self) -> Value {
        json!({"enabled": self.enabled, "style": self.look.value("style"),
            "colors": self.look.value("colors"), "layout": self.look.value("layout"),
            "preset": self.look.value("preset")})
    }
}

fn assign(doc: &mut Value, key: &str, value: &str) -> io::Result<()> {
    let profile = Profile::parse(doc)?;
    match key {
        "enabled" => {
            doc["enabled"] = match value {
                "on" | "1" | "true" => true,
                "off" | "0" | "false" => false,
                _ => return Err(unknown("enabled on/off")),
            }
            .into();
        }
        "preset" => {
            let look = Preset::named(value)
                .ok_or_else(|| unknown("preset"))?
                .look();
            for name in ["style", "layout", "colors"] {
                doc[name] = look.value(name).into();
            }
        }
        "colors" | "style" | "layout" => {
            let mut look = profile.look;
            doc[key] = value.into();
            look.read(doc)?;
        }
        _ => return Err(unknown("tui")),
    }
    Ok(())
}

/// Only a preset replaces all three appearance values. The other settings
/// merge with the latest on-disk state under the writer lock.
pub fn change(key: &str, value: &str) -> io::Result<()> {
    let path = path().ok_or_else(|| io::Error::other("no configuration directory"))?;
    settings::edit(&path, |doc| assign(doc, key, value))
}

pub fn catalog() -> Value {
    let presets: Vec<_> = Preset::all().map(|p| (p.id, p.name())).collect();
    let colors: Vec<_> = std::iter::once(("auto", "跟随桌面设置"))
        .chain(Theme::names())
        .collect();
    json!({"preset": presets, "style": Style::ALL.map(|s| (s.1,s.2)), "colors": colors,
           "layout": Layout::ALL.map(|l| (l.1,l.2))})
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn presets_have_names_and_differ() {
        for (n, preset) in Preset::all().enumerate() {
            let look = preset.look();
            assert!(!preset.name().is_empty());
            assert_eq!(look.colors.is_some(), preset.colors, "{}", preset.id);
            assert!(Preset::all()
                .take(n)
                .all(|p| p.look() != look && p.id != preset.id));
        }
        let mut look = Look::default();
        let doc = serde_json::json!({"style": "bar", "colors": "nord", "layout": "list"});
        look.read(&doc).unwrap();
        assert!(look.layout == Layout::List && look.colors.unwrap().id() == "nord");
        assert!(look.read(&serde_json::json!({"layout": "up"})).is_err());
        let wish = Wish {
            preset: Some("amber".into()),
            style: Some("card".into()),
            colors: None,
        };
        look.wish(&wish).unwrap();
        assert!(look.style == Style::Card && look.colors.unwrap().id() == "amber");
    }
}
