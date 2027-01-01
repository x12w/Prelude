//! What the panel looks like: a shape, and a palette in the colors that the
//! terminal can show. Nothing here depends on the text of a candidate.
use crate::settings;
use crate::theme::{Palette, Theme};
use serde_json::Value;
use std::{
    env, io,
    path::PathBuf,
    sync::OnceLock,
    time::{Duration, Instant, SystemTime},
};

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

    fn named(id: &str) -> Option<&'static Self> {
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
            eprintln!("prelude-local: tui.json: {e}");
            Self::default()
        });
        look.wish(wish)?;
        Ok(look)
    }

    pub fn saved() -> io::Result<Self> {
        let mut look = Self::default();
        if let Some(path) = path().filter(|p| p.exists()) {
            look.read(&serde_json::from_slice(&std::fs::read(path)?)?)?;
        }
        Ok(look)
    }

    /// Keep this one for every terminal.
    pub fn save(&self) -> io::Result<()> {
        let path = path().ok_or_else(|| io::Error::other("no configuration directory"))?;
        let colors = self.colors.map_or("auto", |c| c.id());
        let layout = Layout::ALL.iter().find(|l| l.0 == self.layout);
        settings::edit(&path, |doc| {
            doc["style"] = self.style.names().0.into();
            doc["colors"] = colors.into();
            doc["layout"] = layout.map_or("auto", |l| l.1).into();
        })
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
        format!("unknown {what}. See prelude-local tui --styles"),
    )
}

/// Tells one version of the file from the next.
pub fn stamp() -> Option<(SystemTime, u64, u64)> {
    use std::os::unix::fs::MetadataExt;
    let meta = path()?.metadata().ok()?;
    Some((meta.modified().ok()?, meta.len(), meta.ino()))
}

fn path() -> Option<PathBuf> {
    env::var_os("XDG_CONFIG_HOME")
        .map(PathBuf::from)
        .filter(|p| p.is_absolute())
        .or_else(|| Some(PathBuf::from(env::var_os("HOME")?).join(".config")))
        .map(|p| p.join("prelude/tui.json"))
}

#[derive(Clone, Copy, PartialEq)]
pub enum Depth {
    Plain,
    Console,
    Indexed,
    True,
}

impl Depth {
    pub fn detect() -> Self {
        let term = env::var("TERM").unwrap_or_default();
        if env::var_os("NO_COLOR").is_some_and(|v| !v.is_empty()) {
            Self::Plain
        } else if term == "linux" {
            Self::Console
        } else if matches!(env::var("COLORTERM").as_deref(), Ok("truecolor" | "24bit")) {
            Self::True
        } else if term.ends_with("256color") {
            Self::Indexed
        } else {
            Self::Console
        }
    }

    /// SGR parameters of a foreground (38) or background (48).
    pub(super) fn code(self, layer: u8, rgb: u32) -> String {
        if self == Self::True {
            let [_, r, g, b] = rgb.to_be_bytes();
            format!("{layer};2;{r};{g};{b}")
        } else {
            format!("{layer};5;{}", indexed(rgb))
        }
    }
}

/// The nearest of the fixed colors. The first 16 depend on the user's theme.
fn indexed(rgb: u32) -> u8 {
    static TABLE: OnceLock<Vec<[i32; 3]>> = OnceLock::new();
    let table = TABLE.get_or_init(|| {
        let level = |n: i32| if n == 0 { 0 } else { 55 + 40 * n };
        (0..216)
            .map(|n| [level(n / 36), level(n / 6 % 6), level(n % 6)])
            .chain((0..24).map(|n| [8 + 10 * n; 3]))
            .collect()
    });
    let [_, r, g, b] = rgb.to_be_bytes().map(i32::from);
    let far = |c: &[i32; 3]| {
        // Differences in green are the most visible, and in blue the least.
        3 * (c[0] - r).pow(2) + 4 * (c[1] - g).pow(2) + 2 * (c[2] - b).pow(2)
    };
    let nearest = (0..table.len())
        .min_by_key(|&n| far(&table[n]))
        .unwrap_or(0);
    16 + nearest as u8
}

/// Escape sequences for the parts of a panel. `\x1b[0m` inside a row returns
/// to `base` when the panel is put together.
#[derive(Default)]
pub struct Paint {
    pub base: String,
    pub muted: String,
    pub edge: String,
    pub tint: String,
    pub chip: String,
    pub selected: String,
    /// The bar above the candidates.
    pub title: String,
}

impl Paint {
    pub fn new(depth: Depth, style: Style, colors: &Palette) -> Self {
        let open = style.open();
        if depth == Depth::Plain {
            return Self::default();
        }
        if depth == Depth::Console {
            let selected = match style {
                Style::Bar | Style::Line => "\x1b[1;4;34m",
                Style::Quote | Style::Rail | Style::Title => "\x1b[1;34m",
                _ => "\x1b[1;37;44m",
            };
            return Self {
                base: if open { "" } else { "\x1b[30;47m" }.into(),
                tint: "\x1b[1;34m".into(),
                title: "\x1b[1;37;44m".into(),
                selected: selected.into(),
                edge: if style == Style::Shadow {
                    "\x1b[1;30m"
                } else {
                    ""
                }
                .into(),
                ..Self::default()
            };
        }
        let fg = |rgb| depth.code(38, rgb);
        let bg = |rgb| depth.code(48, rgb);
        let filled = format!("\x1b[1;{};{}m", fg(colors.on_accent), bg(colors.accent));
        Self {
            base: if open {
                String::new()
            } else {
                format!("\x1b[{};{}m", fg(colors.ink), bg(colors.base))
            },
            muted: format!("\x1b[{}m", fg(colors.muted)),
            edge: format!("\x1b[{}m", fg(colors.edge)),
            tint: format!("\x1b[1;{}m", fg(colors.tint)),
            chip: if style == Style::Keys {
                format!("\x1b[{};{}m", fg(colors.ink), bg(colors.key))
            } else {
                String::new()
            },
            title: filled.clone(),
            selected: match style {
                Style::Line => format!("\x1b[1;4;{}m", fg(colors.tint)),
                Style::Quote | Style::Rail => format!("\x1b[1;{}m", fg(colors.tint)),
                Style::Bar | Style::Title => {
                    format!("\x1b[1;{};{}m", fg(colors.tint), bg(colors.key))
                }
                _ => filled,
            },
        }
    }
}

/// What the terminal says about itself.
#[derive(Default)]
pub struct Probe {
    pub dark: Option<bool>,
    /// Box drawing takes two cells, as in some East Asian setups.
    pub wide: bool,
    /// Keys typed meanwhile.
    pub typed: Vec<u8>,
    /// Answers that may still arrive, by their first or last byte. The child
    /// did not ask for them.
    pub late: Vec<u8>,
}

const QUESTION: &[u8] = "\r─\x1b[6n\r\x1b[K\x1b]11;?\x1b\\\x1b[c".as_bytes();
const PATIENCE: Duration = Duration::from_millis(250);

impl Probe {
    /// Every terminal answers the last question, so that an unsupported one
    /// costs no time. Requires raw mode.
    pub fn ask(out: &mut impl io::Write) -> io::Result<Self> {
        if env::var("TERM").as_deref() == Ok("linux") {
            return Ok(Self {
                dark: Some(true),
                ..Self::default()
            });
        }
        out.write_all(QUESTION)?;
        out.flush()?;
        let end = Instant::now() + PATIENCE;
        let mut probe = Self {
            dark: background(&env::var("COLORFGBG").unwrap_or_default()),
            late: b"R]c".to_vec(),
            ..Self::default()
        };
        let mut bytes = vec![];
        while !probe.late.is_empty() {
            let left = end.saturating_duration_since(Instant::now());
            let mut fds = [libc::pollfd {
                fd: 0,
                events: libc::POLLIN,
                revents: 0,
            }];
            super::tty::poll(&mut fds, left.as_millis() as i32)?;
            if fds[0].revents & libc::POLLIN != 0 {
                let mut buffer = [0; 1024];
                let n = super::tty::read(&mut buffer)?;
                if n == 0 {
                    break;
                }
                bytes.extend_from_slice(&buffer[..n]);
                probe.sort(&mut bytes);
            } else if left.is_zero() || fds[0].revents != 0 {
                break;
            }
        }
        probe.typed = bytes;
        Ok(probe)
    }

    /// Take the complete answers out of the input.
    pub fn sort(&mut self, bytes: &mut Vec<u8>) {
        let mut at = 0;
        while at < bytes.len() {
            let Some(len) = answer(&bytes[at..]) else {
                at += 1;
                continue;
            };
            let reply: Vec<u8> = bytes.drain(at..at + len).collect();
            match kind(&reply) {
                b'R' => self.wide = reply.ends_with(b";3R"),
                b']' => self.dark = brightness(&reply).map(|b| b < 0.5).or(self.dark),
                // The last one. What is missing by now will not come.
                _ => self.late.clear(),
            }
            self.late.retain(|&k| k != kind(&reply));
        }
    }
}

fn kind(reply: &[u8]) -> u8 {
    if reply[1] == b']' {
        b']'
    } else {
        reply[reply.len() - 1]
    }
}

/// Whether a reply belongs to a question at the start. Each is taken once, as
/// the child may ask the same.
pub fn overdue(late: &mut Vec<u8>, reply: &[u8]) -> bool {
    if answer(reply) != Some(reply.len()) {
        return false;
    }
    let kind = kind(reply);
    // One box drawing character was in front of the cursor.
    if kind == b'R' && !(reply.ends_with(b";2R") || reply.ends_with(b";3R")) {
        return false;
    }
    let found = late.contains(&kind);
    late.retain(|&k| k != kind);
    found
}

/// Length of a complete answer to one of the questions at the start.
fn answer(bytes: &[u8]) -> Option<usize> {
    if bytes.starts_with(b"\x1b]11;") {
        let bell = bytes.iter().position(|&b| b == 7).map(|n| n + 1);
        let st = bytes.windows(2).position(|w| w == b"\x1b\\").map(|n| n + 2);
        return bell.into_iter().chain(st).min();
    }
    let params = bytes.strip_prefix(b"\x1b[")?;
    let end = params
        .iter()
        .position(|b| !matches!(b, b'0'..=b'9' | b';' | b'?'))?;
    let private = params[0] == b'?';
    let ours = params[end] == b'c' && private
        || params[end] == b'R' && !private && params[..end].contains(&b';');
    ours.then_some(end + 3)
}

/// `rgb:1e1e/1e1e/2e2e`, with one to four digits for each channel.
fn brightness(reply: &[u8]) -> Option<f32> {
    let text = std::str::from_utf8(reply).ok()?;
    let mut channels = text.split_once(':')?.1.split('/').map(|c| {
        let digits: String = c.chars().take_while(char::is_ascii_hexdigit).collect();
        let max = 16u32.checked_pow(digits.len() as u32)? - 1;
        Some(u32::from_str_radix(&digits, 16).ok()? as f32 / max as f32)
    });
    let mut next = || channels.next().flatten();
    Some(0.3 * next()? + 0.59 * next()? + 0.11 * next()?)
}

/// `COLORFGBG=15;0`, set by Konsole and rxvt.
fn background(value: &str) -> Option<bool> {
    let color: u8 = value.rsplit_once(';')?.1.parse().ok()?;
    Some(color < 7 || color == 8)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn answers_are_told_from_keys() {
        let mut probe = Probe {
            late: b"R]c".to_vec(),
            ..Probe::default()
        };
        let mut bytes =
            b"l\x1b[A\x1b[12;2Rs\x1b]11;rgb:ffff/ffff/dddd\x1b\\\x1b[1;5R\x1b[?62;22cx".to_vec();
        probe.sort(&mut bytes);
        assert_eq!(bytes, b"l\x1b[Asx");
        assert_eq!(probe.dark, Some(false));
        assert!(!probe.wide && probe.late.is_empty());
        let mut late = b"R]c".to_vec();
        assert!(!overdue(&mut late, b"\x1b[24;5R"));
        assert!(!overdue(&mut late, b"\x1b[A"));
        assert!(overdue(&mut late, b"\x1b[24;2R"));
        assert!(!overdue(&mut late, b"\x1b[24;2R"));
        let mut bytes = b"\x1b[4;3R\x1b]11;rgb:1e/1e/2e\x07\x1b[?6".to_vec();
        probe.sort(&mut bytes);
        assert!(probe.wide && probe.dark == Some(true));
        assert_eq!(bytes, b"\x1b[?6");
        assert_eq!(background("0;15"), Some(false));
        assert_eq!(background("15;default;0"), Some(true));
        assert_eq!(background(""), None);
    }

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

    #[test]
    fn nearest_fixed_colors() {
        assert_eq!(indexed(0), 16);
        assert_eq!(indexed(0xffffff), 231);
        assert_eq!(indexed(0x262626), 235);
        assert_eq!(indexed(0x005faf), 25);
    }
}
