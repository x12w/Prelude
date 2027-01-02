//! Cell layout is independent of the terminal driver. Draw only complete
//! characters, keep the selection visible, and never echo control strings.
use super::{
    console,
    display::Panel,
    line::{safe, Line},
    look::{self, Depth, Look, Paint, Probe, Style, Wish},
};
use crate::protocol::Frame;
use crate::settings;
use crate::theme::Theme;
use std::{env, fmt::Write, time::SystemTime};
use unicode_width::{UnicodeWidthChar, UnicodeWidthStr};

pub struct Screen {
    pub ascii: bool,
    pub locale: i32,
    language_stamp: Option<(SystemTime, u64, u64)>,
    font: Option<console::Font>,
    color: Depth,
    pub look: Look,
    /// What the command line asked for, and the file that it was read with.
    wish: Wish,
    stamp: Option<(SystemTime, u64, u64)>,
    /// The terminal's own background, for settings that follow the system.
    pub dark: Option<bool>,
    pub wide: bool,
}

pub fn width(s: &str) -> usize {
    s.width()
}

/// Cells of a row that may contain color changes.
pub fn visible(s: &str) -> usize {
    let mut cells = 0;
    let mut rest = s;
    while let Some(at) = rest.find("\x1b[") {
        cells += width(&rest[..at]);
        let tail = &rest[at..];
        rest = tail.find('m').map_or("", |end| &tail[end + 1..]);
    }
    cells + width(rest)
}

pub fn clip(s: &str, cells: usize) -> String {
    let mut space = cells;
    s.chars()
        .take_while(|c| {
            if let Some(rest) = space.checked_sub(c.width().unwrap_or(0)) {
                space = rest;
                true
            } else {
                false
            }
        })
        .collect()
}

pub fn tail(s: &str, cells: usize) -> String {
    let mut space = cells;
    let mut start = s.len();
    for (at, c) in s.char_indices().rev() {
        let Some(rest) = space.checked_sub(c.width().unwrap_or(0)) else {
            break;
        };
        start = at;
        space = rest;
    }
    s[start..].into()
}

impl Screen {
    pub fn new(ascii: bool, look: Look, wish: Wish, probe: &Probe) -> Self {
        let term = env::var("TERM").unwrap_or_default();
        Self {
            ascii: ascii || term == "linux",
            language_stamp: settings::language_stamp(),
            locale: prelude_platform::display_language(),
            font: if !ascii && term == "linux" {
                console::Font::load()
            } else {
                None
            },
            color: Depth::detect(),
            look,
            wish,
            stamp: look::stamp(),
            dark: probe.dark,
            wide: probe.wide,
        }
    }

    /// Follow a change of the file, as made in the settings. Keep the present
    /// look if it is not readable.
    pub fn refresh(&mut self) {
        let language_stamp = settings::language_stamp();
        if language_stamp != self.language_stamp {
            self.language_stamp = language_stamp;
            self.locale = prelude_platform::display_language();
        }
        let stamp = look::stamp();
        if stamp != self.stamp {
            self.stamp = stamp;
            if let Ok(mut look) = Look::saved() {
                if look.wish(&self.wish).is_ok() {
                    self.look = look;
                }
            }
        }
    }

    fn dark_for(&self, theme: &Theme, style: Style) -> bool {
        match theme.theme {
            _ if style.open() => self.dark.unwrap_or(true),
            1 => false,
            2 => true,
            _ => self.dark.unwrap_or(true),
        }
    }

    pub fn paint(&self, theme: &Theme, style: Style) -> Paint {
        let theme = self.look.colors.as_ref().unwrap_or(theme);
        let dark = self.dark_for(theme, style);
        let colors = theme.palette(dark).or(Theme::default().palette(dark));
        // On an unknown background only the terminal's own colors are safe.
        let depth = match self.color {
            Depth::Indexed | Depth::True if style.open() && self.dark.is_none() => Depth::Console,
            depth => depth,
        };
        colors.map_or_else(Paint::default, |c| Paint::new(depth, style, &c))
    }

    /// Nine fixed-width cells. Never imply colors a console cannot display.
    pub fn swatch(&self, theme: &Theme, style: Style) -> Option<String> {
        if !matches!(self.color, Depth::True | Depth::Indexed)
            || (style.open() && self.dark.is_none())
        {
            return None;
        }
        let colors = theme.palette(self.dark_for(theme, style))?;
        let mut sample = String::new();
        for color in [colors.base, colors.key, colors.accent] {
            let _ = write!(sample, "\x1b[{}m   ", self.color.code(48, color));
        }
        sample.push_str("\x1b[0m");
        Some(sample)
    }

    /// Lines and blocks, or ASCII where their width is not certain.
    pub fn mark<'a>(&self, native: &'a str, ascii: &'a str) -> &'a str {
        if self.ascii || self.wide {
            ascii
        } else {
            native
        }
    }

    pub fn label<'a>(&self, native: &'a str, ascii: &'a str) -> &'a str {
        if self.ascii {
            ascii
        } else {
            settings::label(self.locale, native)
        }
    }

    pub fn display(&self, text: &str) -> String {
        let mut out = String::new();
        for c in text.chars().filter(|&c| safe(c)) {
            if self.ascii && !c.is_ascii() {
                if !out.is_empty() {
                    out.push(' ');
                }
                let _ = write!(out, "U+{:04X}", c as u32);
            } else {
                out.push(c);
            }
        }
        out
    }

    fn mode<'a>(&self, frame: &'a Frame) -> &'a str {
        if frame.methods {
            self.label("输入方式", "Methods")
        } else {
            let label = match frame.mode.as_str() {
                "pinyin" => "拼音",
                "direct" => "直通",
                "en" => "英文预测",
                "wubi" => "五笔",
                "ja" => "日语",
                "ko" => "韩语",
                "de" => "德语",
                "es" => "西班牙语",
                "fr" => "法语",
                "pt" => "葡萄牙语",
                "ru" => "俄语",
                _ => "输入",
            };
            self.label(label, &frame.mode)
        }
    }

    fn title(&self, frame: &Frame, cells: usize) -> String {
        let mode = self.mode(frame);
        let name = self.label("▂▆▃  闻弦", "Prelude");
        let page = if frame.total > frame.page_size {
            format!(
                "  {}/{}",
                frame.page + 1,
                frame.total.div_ceil(frame.page_size)
            )
        } else {
            String::new()
        };
        let left = if cells >= 26 {
            format!("{name}   {}{}", self.display(mode), self.punctuation(frame))
        } else {
            self.display(mode)
        };
        let cut = clip(&left, cells.saturating_sub(width(&page)));
        let pad = " ".repeat(cells.saturating_sub(width(&page) + width(&cut)));
        let heading = if self.color == Depth::Plain {
            cut
        } else {
            format!("\x1b[1m{cut}\x1b[0m")
        };
        format!("{heading}{pad}{}", clip(&page, cells))
    }

    fn draft(&self, frame: &Frame, cells: usize, caret: &str) -> String {
        let pos = frame
            .preedit
            .char_indices()
            .nth(frame.caret)
            .map_or(frame.preedit.len(), |p| p.0);
        let before = self.display(&frame.preedit[..pos]);
        let after = self.display(&frame.preedit[pos..]);
        let before = tail(&before, cells.saturating_sub(1));
        let after = clip(&after, cells.saturating_sub(width(&before) + 1));
        format!("{before}{caret}{after}")
    }

    /// One candidate with a cell on either side, `cells` wide or wider.
    fn entry(&self, frame: &Frame, n: usize, room: usize, cells: usize, paint: &Paint) -> String {
        let item = &frame.candidates[n];
        let word = clip(&self.display(&item.text), room.saturating_sub(4));
        let used = 4 + width(&word);
        // A list has space for what a code or a reading stands for.
        let hint = if cells > used + 2 {
            clip(&self.display(&item.hint), cells - used - 2)
        } else {
            String::new()
        };
        let gap = " ".repeat(cells.saturating_sub(used + width(&hint)));
        let n1 = n + 1;
        if n == frame.highlighted {
            if paint.selected.is_empty() {
                return format!("[{n1} {word}]{gap}{hint}");
            }
            // An underline belongs to the word, not to the space around it.
            if self.look.style == Style::Line {
                return format!(" {}{n1} {word}\x1b[0m {gap}{hint}", paint.selected);
            }
            let (open, close) = match self.look.style {
                Style::Quote => (self.mark("｢", "<"), self.mark("｣", ">")),
                _ => (" ", " "),
            };
            let row = format!("{open}{n1} {word}{gap}{hint}{close}");
            return format!("{}{row}\x1b[0m", paint.selected);
        }
        let Paint { chip, muted, .. } = paint;
        let end = |s: &str| if s.is_empty() { "" } else { "\x1b[0m" };
        format!(
            "{chip} {muted}{n1}{}{chip} {word}{gap}{muted}{hint}{}{chip} {}",
            end(muted),
            end(muted),
            end(chip)
        )
    }

    fn candidates(&self, frame: &Frame, cells: usize, paint: &Paint) -> String {
        if cells < 5 || frame.candidates.is_empty() {
            return String::new();
        }
        let wall = match self.look.style {
            Style::Keys if !paint.chip.is_empty() => " ".into(),
            Style::Grid => format!("{}{}\x1b[0m", paint.edge, self.mark("│", "|")),
            _ => String::new(),
        };
        let space = visible(&wall);
        let mut line = String::new();
        let mut used = 0;
        let mut found = false;
        // Slide by whole candidates until the highlighted one fits.
        for n in 0..frame.candidates.len() {
            let entry = self.entry(frame, n, cells, 0, paint);
            let len = visible(&entry);
            let gap = if used == 0 { 0 } else { space };
            if used + gap + len > cells {
                if found {
                    break;
                }
                used = 0;
                line.clear();
            } else {
                if gap > 0 {
                    line.push_str(&wall);
                }
                used += gap;
            }
            found |= n == frame.highlighted;
            line.push_str(&entry);
            used += len;
        }
        line
    }

    fn list(&self, frame: &Frame, cells: usize, paint: &Paint) -> Vec<String> {
        let room = cells.min(48);
        let widest = |hints: bool| {
            let cells = |c: &crate::protocol::Candidate| {
                let hint = width(&self.display(&c.hint));
                let hint = if hints && hint > 0 { hint + 2 } else { 0 };
                4 + width(&self.display(&c.text)) + hint
            };
            frame.candidates.iter().map(cells).max().unwrap_or(0)
        };
        let cells = widest(true).min(room).max(widest(false).min(cells));
        (0..frame.candidates.len())
            .map(|n| self.entry(frame, n, cells, cells, paint))
            .collect()
    }

    /// Bring rows of any width to one block with a margin of one cell.
    fn panel(&self, paint: &Paint, rows: Vec<String>, cols: usize, bar: Option<&[bool]>) -> Panel {
        let base = &paint.base;
        let side = usize::from(bar.is_some());
        let rail = self.look.style == Style::Rail;
        let widest = rows.iter().map(|r| visible(r)).max().unwrap_or(0);
        let width = (widest + 2 + side).min(cols);
        let rows = rows
            .iter()
            .enumerate()
            .map(|(n, row)| {
                let pad = width.saturating_sub(visible(row) + 1 + side);
                let edge = match bar {
                    Some(on) if on.get(n).copied().unwrap_or(true) => {
                        let mark = if rail { "┃" } else { "▌" };
                        format!("{}{}\x1b[0m", paint.tint, self.mark(mark, "|"))
                    }
                    Some(_) => {
                        let mark = if rail { "│" } else { "▏" };
                        format!("{}{}\x1b[0m", paint.edge, self.mark(mark, " "))
                    }
                    None => String::new(),
                };
                let row = format!("{edge} {row}{:pad$}", "");
                let title = n == 0 && rows.len() > 1 && self.look.style == Style::Title;
                self.on(if title { &paint.title } else { base }, &row)
            })
            .collect();
        Panel {
            rows,
            width,
            indent: 1 + side,
        }
    }

    fn on(&self, base: &str, row: &str) -> String {
        let row = row.replace("\x1b[0m", &format!("\x1b[0m{base}"));
        let row = if self.color == Depth::Plain {
            row.replace("\x1b[0m", "")
        } else {
            row
        };
        format!("{base}{row}")
    }

    /// The spelling and the page sit in the upper edge of the frame, or in a
    /// row of their own if the edge has no room for text.
    fn frame(
        &self,
        paint: &Paint,
        border: [&'static str; 2],
        head: &str,
        pages: &str,
        mut rows: Vec<String>,
    ) -> Panel {
        let solid = self.look.style == Style::Blocks;
        let widest = rows.iter().map(|r| visible(r)).max().unwrap_or(0);
        let inner = (widest + 2).max(visible(head) + visible(pages) + 6);
        let lines: Vec<char> = self.mark(border[0], border[1]).chars().collect();
        let edge = |text: &str| format!("{}{text}\x1b[0m", paint.edge);
        // Where walls between the candidates meet the frame.
        let mut joints = vec![];
        if let (Style::Grid, [row]) = (self.look.style, &rows[..]) {
            let (mut at, wall) = (1, lines[3]);
            for part in bare(row).split_inclusive(wall) {
                at += width(part);
                if part.ends_with(wall) {
                    joints.push(at - 1);
                }
            }
        }
        // Part of the upper or lower edge, `from` cells after the corner.
        let rule = |line: char, joint: &str, from: usize, cells: usize| {
            let joint = self.mark(joint, "+").chars().next().unwrap_or(line);
            let at = |n| if joints.contains(&n) { joint } else { line };
            edge(&(from..from + cells).map(at).collect::<String>())
        };
        let top = if solid {
            let gap = inner - 2 - visible(head) - visible(pages);
            rows.insert(0, format!("{head}{:gap$}{pages}", ""));
            rule(lines[1], "┬", 0, inner)
        } else {
            let label = if pages.is_empty() {
                rule(lines[1], "┬", inner - 2, 1)
            } else {
                format!(" {pages} ")
            };
            let from = 3 + visible(head);
            let gap = inner - from - visible(&label) - 1;
            format!(
                "{} {head} {}{label}{}",
                rule(lines[1], "┬", 0, 1),
                rule(lines[1], "┬", from, gap),
                rule(lines[1], "┬", inner - 1, 1),
            )
        };
        let corner = |n: usize| edge(&lines[n].to_string());
        let (left, mut right) = (corner(3), corner(3));
        if solid {
            right = edge(self.mark("▐", "#"));
        }
        let mut all = vec![format!("{}{top}{}", corner(0), corner(2))];
        all.extend(rows.iter().map(|row| {
            let pad = inner - 1 - visible(row);
            format!("{left} {row}{:pad$}{right}", "")
        }));
        let below = rule(lines[5], "┴", 0, inner);
        all.push(format!("{}{below}{}", corner(4), corner(6)));
        Panel {
            rows: all.iter().map(|r| self.on(&paint.base, r)).collect(),
            width: inner + 2,
            indent: 3,
        }
    }

    /// Half a cell to the right and below, on the terminal's own background.
    fn shade(&self, paint: &Paint, mut panel: Panel) -> Panel {
        let shade = |text: &str| {
            let text = format!("\x1b[0m{}{text}", paint.edge);
            self.on("", &text)
        };
        for (n, row) in panel.rows.iter_mut().enumerate() {
            let side = if n == 0 { "▖" } else { "▌" };
            row.push_str(&shade(self.mark(side, " ")));
        }
        let below = self.mark("▀", " ").repeat(panel.width - 1);
        let text = format!(" {below}{}", self.mark("▘", " "));
        panel.rows.push(shade(&text));
        panel.width += 1;
        panel
    }

    /// Below the candidates, with the thick part under the highlighted one.
    fn rail(&self, paint: &Paint, row: &str) -> String {
        let (thin, thick) = (self.mark("─", "-"), self.mark("━", "="));
        let (before, after) = match row.split_once(paint.selected.as_str()) {
            Some((before, rest)) if !paint.selected.is_empty() => {
                let after = rest.split_once("\x1b[0m").map_or("", |r| r.1);
                (visible(before), visible(after))
            }
            _ => (visible(row), 0),
        };
        let chosen = visible(row) - before - after;
        let edge = |n| format!("{}{}\x1b[0m", paint.edge, thin.repeat(n));
        let word = format!("{}{}\x1b[0m", paint.tint, thick.repeat(chosen));
        format!("{}{word}{}", edge(before), edge(after))
    }

    fn message(&self, theme: &Theme, text: String, cols: usize) -> Panel {
        let style = self.look.style;
        let bar = (style == Style::Bar && cols > 8).then_some([].as_slice());
        let text = if self.wide {
            text.replace('·', "-")
        } else {
            text
        };
        let text = clip(&text, cols.saturating_sub(3));
        self.panel(&self.paint(theme, style), vec![text], cols, bar)
    }

    /// A short message at the cursor, like the desktop's switch hint.
    pub fn notice(&self, native: &str, ascii: &str, theme: Option<&Theme>, cols: usize) -> Panel {
        let theme = theme.copied().unwrap_or_default();
        self.message(&theme, self.label(native, ascii).into(), cols)
    }

    fn punctuation(&self, frame: &Frame) -> String {
        if !matches!(frame.mode.as_str(), "pinyin" | "wubi") {
            return String::new();
        }
        let marks = if frame.punctuation {
            self.label("中文标点", "CJK")
        } else {
            self.label("英文标点", "ASCII")
        };
        format!(" {} {marks}", self.mark("·", "/"))
    }

    pub fn switched(&self, frame: &Frame, cols: usize) -> Panel {
        let text = format!(
            "{}{}",
            self.display(self.mode(frame)),
            self.punctuation(frame)
        );
        self.message(&frame.theme, text, cols)
    }

    /// The spelling, then the page of candidates in the desktop's direction.
    pub fn choices(&self, frame: &Frame, cols: usize, height: usize) -> Panel {
        // A small window keeps its space for the words.
        let style = self.look.style;
        let fits = match style {
            _ if self.font.is_some() => false,
            Style::Blocks => cols >= 24 && height >= 5,
            _ if style.border().is_some() => cols >= 24 && height >= 4,
            Style::Shadow => cols >= 16 && height >= 3,
            Style::Bar | Style::Rail => cols >= 16,
            Style::Compact => cols >= 40,
            _ => true,
        };
        let wanted = if fits { style } else { Style::Flat };
        let paint = self.paint(&frame.theme, wanted);
        // Text in a title bar has the color of the bar.
        let title = wanted == Style::Title;
        let tinted = |s: &str| {
            if s.is_empty() || paint.tint.is_empty() || title {
                s.to_string()
            } else {
                format!("{}{s}\x1b[0m", paint.tint)
            }
        };
        let faded = |s: String| {
            if s.is_empty() || paint.muted.is_empty() || title {
                s
            } else {
                format!("{}{s}\x1b[0m", paint.muted)
            }
        };
        let border = wanted.border();
        let framed = border.is_some();
        let margin = match wanted {
            _ if framed => 4,
            Style::Bar | Style::Rail | Style::Shadow => 3,
            _ => 2,
        };
        let cells = cols.saturating_sub(margin).clamp(1, 96);
        let label = if frame.methods {
            Some(self.label("输入方式", "Methods"))
        } else if frame.preedit.is_empty() {
            Some(self.label("Tab 补全", "Tab: complete"))
        } else {
            None
        };
        // Leave space for the translated label or the text around the caret.
        // Never let a page number or decorative pointer wrap the overlay into
        // the shell below it, even while a split pane is being resized.
        let header = cells.saturating_sub(if framed { 4 } else { 0 });
        let min_head = label.map_or(4, width);
        let gap = if framed { 0 } else { 2 };
        let (pages, room) = if frame.total > frame.page_size {
            let last = frame.total.div_ceil(frame.page_size);
            let page = format!("{}/{last}", frame.page + 1);
            let remaining = header.saturating_sub(width(&page) + gap);
            if remaining >= min_head {
                (faded(page), remaining)
            } else {
                (String::new(), header)
            }
        } else {
            (String::new(), header)
        };
        let head = if let Some(text) = label {
            let text = clip(text, room);
            if frame.methods {
                tinted(&text)
            } else {
                faded(text)
            }
        } else {
            let pointer = if wanted == Style::Line && room >= min_head + 2 {
                tinted(self.mark("❯ ", "> "))
            } else {
                String::new()
            };
            let caret = match self.color {
                Depth::Indexed | Depth::True => tinted(self.mark("▏", "|")),
                _ => "|".into(),
            };
            let room = room.saturating_sub(visible(&pointer));
            format!("{pointer}{}", self.draft(frame, room, &caret))
        };
        if wanted == Style::Compact && !frame.candidates.is_empty() {
            let used = visible(&head) + visible(&pages) + 3;
            // A long spelling gets a row of its own.
            if used + 24 <= cells {
                let words = self.candidates(frame, cells - used, &paint);
                let gap = if pages.is_empty() { "" } else { " " };
                let row = format!("{head} {words}{gap}{pages}");
                return self.panel(&paint, vec![row], cols, None);
            }
        }
        let mut rows = vec![];
        let preview = self
            .font
            .as_ref()
            .filter(|_| !frame.methods && height > console::HEIGHT + 1)
            .and_then(|font| font.preview(frame, cells, &paint.selected));
        // Rows that are not candidates, with one below each other.
        let others = match wanted {
            Style::Blocks => 3,
            Style::Shadow => 2,
            _ if framed => 2,
            _ => 1,
        };
        let mut list = false;
        let vertical = self.look.layout.vertical(frame.theme.vertical);
        if let Some(words) = preview {
            rows.extend(words);
        } else if vertical && height >= frame.candidates.len() + others {
            list = true;
            rows = self.list(frame, cells, &paint);
        } else if !frame.candidates.is_empty() {
            rows.push(self.candidates(frame, cells, &paint));
        }
        if let Some(border) = border {
            if rows.is_empty() {
                return self.panel(&paint, vec![head], cols, None);
            }
            return self.frame(&paint, border, &head, &pages, rows);
        }
        let height = height - usize::from(wanted == Style::Shadow);
        if wanted == Style::Rail && !list && rows.len() == 1 && height > 2 {
            rows.push(self.rail(&paint, &rows[0]));
        }
        let mut bar_rows: Vec<bool> = (0..rows.len())
            .map(|n| !list || n == frame.highlighted)
            .collect();
        if rows.len() < height {
            let widest = rows.iter().map(|r| visible(r)).max().unwrap_or(0);
            let used = visible(&head) + visible(&pages);
            let gap = if pages.is_empty() {
                0
            } else {
                widest.saturating_sub(used).max(2)
            };
            let row = format!("{head}{:gap$}{pages}", "");
            rows.insert(0, row);
            bar_rows.insert(0, !list);
        }
        rows.truncate(height.max(1));
        let bar = match wanted {
            Style::Bar => true,
            Style::Rail => list,
            _ => false,
        };
        let panel = self.panel(&paint, rows, cols, bar.then_some(bar_rows.as_slice()));
        if wanted == Style::Shadow {
            return self.shade(&paint, panel);
        }
        panel
    }

    pub fn rows(&self, line: &Line, cols: usize, height: usize, foreground: bool) -> Vec<String> {
        let cells = cols.saturating_sub(2).clamp(1, 96);
        let mut rows = Vec::new();
        if line.help {
            for (cn, en) in [
                (
                    "空格 / 1–9   选词      ↑ ↓   移动高亮",
                    "Space / 1-9   Select    Up/Down   Move",
                ),
                (
                    "PgUp / PgDn  翻页      ← →   移动光标",
                    "PgUp / PgDn   Page      Left/Right   Caret",
                ),
                (
                    "Ctrl+G   输入方式       Ctrl+空格   直通",
                    "Ctrl+G   Methods        Ctrl+Space   Direct",
                ),
                (
                    "Ctrl+N   切换输入方式   Ctrl+P   标点",
                    "Ctrl+N   Next method    Ctrl+P   Punctuation",
                ),
                (
                    "Ctrl+R   原样输入       Esc   返回",
                    "Ctrl+R   Raw spelling   Esc   Back",
                ),
            ] {
                rows.push(clip(self.label(cn, en), cells));
            }
        } else {
            let frame = &line.frame;
            // The editor draws on the terminal's own background.
            let paint = Paint {
                selected: self.paint(&frame.theme, Style::Flat).selected,
                ..Paint::default()
            };
            let has_items = foreground && !frame.candidates.is_empty();
            if height >= 4 {
                rows.push(self.title(frame, cells));
            }
            if height >= 5 {
                rows.push(tail(&self.display(&line.text), cells));
            }
            let draft = if !frame.preedit.is_empty() || height >= 5 {
                self.draft(frame, cells, "|")
            } else {
                format!(
                    "{}|",
                    tail(&self.display(&line.text), cells.saturating_sub(1))
                )
            };
            if height >= 2 || !has_items {
                rows.push(draft);
            }
            let guide = if line.full {
                self.label("本行已满，退格后重试", "Line full. Backspace to edit.")
            } else {
                self.label(
                    "空格 选词   回车 送出   Esc 取消   Ctrl+G 输入方式   Ctrl+T 帮助",
                    "Space Select   Enter Send   Esc Cancel   Ctrl+G Methods   Ctrl+T Help",
                )
            };
            if has_items {
                let preview = self
                    .font
                    .as_ref()
                    .filter(|_| !frame.methods && height > rows.len() + console::HEIGHT)
                    .and_then(|font| font.preview(frame, cells, &paint.selected));
                if let Some(words) = preview {
                    rows.extend(words);
                } else {
                    rows.push(self.candidates(frame, cells, &paint));
                }
            } else if height >= 5 {
                rows.push(clip(
                    self.label(
                        "输入拼写，按空格或数字选词",
                        "Type a spelling. Select with Space or 1-9.",
                    ),
                    cells,
                ));
            }
            if rows.len() < height {
                let guide = if rows.len() >= console::HEIGHT && !line.full {
                    "Space Select   Up/Down Move   PgUp/PgDn Page   Enter Send   Ctrl+T Help"
                } else {
                    guide
                };
                rows.push(clip(guide, cells));
            }
        }
        rows.truncate(height);
        rows
    }
}

/// The text without colors.
fn bare(s: &str) -> String {
    let mut out = String::new();
    let mut rest = s;
    while let Some(at) = rest.find("\x1b[") {
        out.push_str(&rest[..at]);
        rest = rest[at..].split_once('m').unwrap().1;
    }
    out + rest
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::Candidate;

    /// Remove the colors.
    fn check(screen: &Screen, line: &mut Line) {
        let plain = screen.color == Depth::Plain;
        let printable = |r: &str| r.chars().all(safe) && (!screen.ascii || r.is_ascii());
        for columns in 12..108 {
            for height in 1..=5 {
                let rows = screen.rows(line, columns, height, true);
                assert!(rows.len() <= height);
                assert!(rows
                    .iter()
                    .map(|r| bare(r))
                    .all(|r| { width(&r) < columns && printable(&r) }));
                assert!(!plain || rows.iter().any(|r| r.contains("[8 ")));
            }
            for (vertical, hint) in [(false, ""), (true, ""), (true, "ni hao")] {
                line.frame.theme.vertical = vertical;
                for item in &mut line.frame.candidates {
                    item.hint = hint.into();
                }
                for height in 1..=12 {
                    let panel = screen.choices(&line.frame, columns, height);
                    assert!(!panel.rows.is_empty() && panel.rows.len() <= height);
                    assert!(panel.width <= columns);
                    for row in &panel.rows {
                        let text = bare(row);
                        assert_eq!(width(&text), panel.width, "{text}");
                        assert_eq!(visible(row), panel.width);
                        assert!(printable(&text) && (!plain || &text == row));
                    }
                    let word = if screen.ascii { "8 U+4F60" } else { "8 你好" };
                    assert!(columns < 18 || panel.rows.iter().any(|r| bare(r).contains(word)));
                    assert!(!plain || panel.rows.iter().any(|r| r.contains("[8 ")));
                }
            }
        }
    }

    #[test]
    fn controls_are_never_displayed_and_the_active_word_stays_visible() {
        let frame = Frame {
            v: 1,
            theme: Default::default(),
            ui_language: 0,
            handled: true,
            revision: 2,
            mode: "pinyin".into(),
            punctuation: true,
            composing: true,
            panel_preedit: true,
            methods: false,
            caret: 3,
            preedit: "nihao".into(),
            commit: String::new(),
            page: 0,
            page_size: 9,
            total: 21,
            highlighted: 7,
            candidates: (0..9)
                .map(|_| Candidate {
                    text: "你好\u{1b}\n".into(),
                    hint: String::new(),
                })
                .collect(),
        };
        let mut line = Line {
            text: "文\r字".into(),
            frame,
            help: false,
            full: false,
        };
        for (ascii, wide) in [(true, false), (false, false), (false, true)] {
            for (style, ..) in Style::ALL {
                for color in [Depth::Plain, Depth::Console, Depth::Indexed, Depth::True] {
                    let screen = Screen {
                        ascii,
                        locale: 0,
                        language_stamp: None,
                        wide,
                        color,
                        font: None,
                        dark: Some(true),
                        look: Look {
                            style,
                            ..Look::default()
                        },
                        wish: Wish::default(),
                        stamp: None,
                    };
                    check(&screen, &mut line);
                }
            }
        }
        assert_eq!(visible("\x1b[1;37m你好\x1b[0m a"), 6);
    }

    #[test]
    fn localized_overlays_fit_narrow_panes() {
        let mut screen = Screen::new(false, Look::default(), Wish::default(), &Probe::default());
        screen.ascii = false;
        screen.color = Depth::True;
        let frame = crate::terminal::sample();
        let mut tab = crate::terminal::sample();
        tab.preedit.clear();
        tab.caret = 0;
        let mut methods = crate::terminal::sample();
        methods.methods = true;
        for locale in 0..9 {
            screen.locale = locale;
            for (style, ..) in Style::ALL {
                screen.look.style = style;
                for cols in [6, 8, 12, 16, 20, 24, 40, 60, 100] {
                    for panel in [
                        screen.notice("直通", "Direct", None, cols),
                        screen.notice("密码输入 · 已直通", "Password: typing directly", None, cols),
                        screen.switched(&frame, cols),
                        screen.choices(&frame, cols, 4),
                        screen.choices(&methods, cols, 5),
                        screen.choices(&tab, cols, 4),
                    ] {
                        assert!(panel.width <= cols);
                        for row in panel.rows {
                            assert_eq!(visible(&row), panel.width, "{locale} {style:?} {cols}");
                            assert!(bare(&row).chars().all(safe));
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn swatches_honor_the_surface_behind_the_candidate_text() {
        let mut screen = Screen::new(false, Look::default(), Wish::default(), &Probe::default());
        screen.color = Depth::True;
        screen.dark = Some(true);
        let light = Theme {
            theme: 1,
            ..Theme::default()
        };
        let dark = Theme { theme: 2, ..light };
        let card = screen.swatch(&light, Style::Card).unwrap();
        assert_eq!(visible(&card), 9);
        assert_eq!(card, screen.swatch(&dark, Style::Card).unwrap());
        assert_ne!(card, screen.swatch(&light, Style::Flat).unwrap());
        screen.dark = None;
        assert!(screen.swatch(&light, Style::Card).is_none());
        assert!(screen.swatch(&light, Style::Flat).is_some());
        screen.color = Depth::Plain;
        assert!(screen.swatch(&light, Style::Flat).is_none());
    }

    #[test]
    fn shapes_follow_the_candidates() {
        use super::look::Layout;
        let mut frame = crate::terminal::sample();
        frame.candidates.truncate(3);
        frame.highlighted = 1;
        let draw = |style, layout, height| -> Vec<String> {
            let screen = Screen {
                ascii: false,
                locale: 0,
                language_stamp: None,
                wide: false,
                color: Depth::True,
                font: None,
                dark: Some(true),
                look: Look {
                    style,
                    layout,
                    colors: None,
                },
                wish: Wish::default(),
                stamp: None,
            };
            let rows = screen.choices(&frame, 60, height).rows;
            rows.iter().map(|r| bare(r).trim_end().to_owned()).collect()
        };
        let at = |row: &str, c: char| row.find(c).map(|n| width(&row[..n]));
        // The thick part lies under the highlighted word.
        let rows = draw(Style::Rail, Layout::Row, 6);
        assert_eq!(rows.len(), 3);
        assert_eq!(at(&rows[2], '━'), at(&rows[1], '2').map(|n| n - 1));
        assert_eq!(rows[2].matches('━').count(), width(" 2 拟好 "));
        let rows = draw(Style::Rail, Layout::List, 6);
        assert!(rows[2].starts_with('┃') && rows[1].starts_with('│'));
        // Walls meet the lower edge.
        let rows = draw(Style::Grid, Layout::Row, 6);
        let walls = |r: &str, c: char| -> Vec<usize> {
            let at = r.match_indices(c).map(|(n, _)| width(&r[..n]));
            at.collect()
        };
        let inner = walls(&rows[1], '│');
        assert_eq!(walls(&rows[2], '┴'), inner[1..inner.len() - 1]);
        assert_eq!(inner.len(), 4);
        assert!(draw(Style::Quote, Layout::Row, 6)[1].contains("｢2 拟好｣"));
        // A list needs every candidate in view. Otherwise it is a row.
        for (style, others) in [(Style::Blocks, 3), (Style::Shadow, 2), (Style::Double, 2)] {
            assert_eq!(draw(style, Layout::List, 3 + others).len(), 3 + others);
            let rows = draw(style, Layout::List, 2 + others);
            assert!(rows.iter().any(|r| r.contains("1 你好  2 ")), "{rows:?}");
        }
    }
}
