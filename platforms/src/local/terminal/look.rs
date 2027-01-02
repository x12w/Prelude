//! Terminal-specific color rendering and capability negotiation. The
//! profile and the complete catalog are shared with Qt and the CLI.
use crate::theme::Palette;
pub use prelude_platform::local::tui::*;
use std::{
    env, io,
    sync::OnceLock,
    time::{Duration, Instant},
};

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
    fn nearest_fixed_colors() {
        assert_eq!(indexed(0), 16);
        assert_eq!(indexed(0xffffff), 231);
        assert_eq!(indexed(0x262626), 235);
        assert_eq!(indexed(0x005faf), 25);
    }
}
