//! The child's screen, and a panel floating over it. Child output goes to the
//! terminal untouched. A copy of the screen repairs what the panel covered.
use std::{
    io::{self, Write},
    num::NonZeroU16,
};
use vt100::Parser;

#[derive(Default, Clone, Copy, PartialEq)]
enum State {
    #[default]
    Ground,
    Utf8(u8),
    Escape,
    Charset(u8),
    Csi,
    String,
    StringEscape,
}

/// Follow the parts of the stream the copy cannot represent. It also knows
/// whether the terminal is between two sequences and may be drawn on.
#[derive(Default)]
struct Scanner {
    state: State,
    csi: Vec<u8>,
    drawing: [bool; 2],
    shifted: bool,
    sync: bool,
    child_focus: bool,
    rearm_focus: bool,
    child_da: bool,
}

const LINES: [&str; 31] = [
    "◆", "▒", "␉", "␌", "␍", "␊", "°", "±", "␤", "␋", "┘", "┐", "┌", "└", "┼", "⎺", "⎻", "─", "⎼",
    "⎽", "├", "┤", "┴", "┬", "│", "≤", "≥", "π", "≠", "£", "·",
];

impl Scanner {
    /// Write an equivalent stream using only sequences the copy understands.
    fn feed(&mut self, bytes: &[u8], out: &mut Vec<u8>) {
        for &b in bytes {
            // A new Esc abandons an unfinished sequence.
            if b == 27 && !matches!(self.state, State::String | State::StringEscape) {
                self.state = State::Escape;
                self.csi.clear();
                continue;
            }
            match self.state {
                State::Ground | State::Utf8(_) => match b {
                    14 => self.shifted = true,
                    15 => self.shifted = false,
                    0x60..=0x7e if self.drawing[usize::from(self.shifted)] => {
                        out.extend_from_slice(LINES[usize::from(b - 0x60)].as_bytes());
                        self.state = State::Ground;
                    }
                    _ => {
                        out.push(b);
                        self.state = match (b, self.state) {
                            (0xc0..=0xdf, _) => State::Utf8(1),
                            (0xe0..=0xef, _) => State::Utf8(2),
                            (0xf0..=0xf7, _) => State::Utf8(3),
                            (0x80..=0xbf, State::Utf8(n)) if n > 1 => State::Utf8(n - 1),
                            _ => State::Ground,
                        };
                    }
                },
                State::Escape => {
                    self.state = State::Ground;
                    match b {
                        b'[' => self.state = State::Csi,
                        b']' | b'P' | b'X' | b'^' | b'_' => self.state = State::String,
                        b'(' | b')' => self.state = State::Charset(b - b'('),
                        0x20..=0x2f => self.state = State::Charset(9),
                        b'D' => out.extend_from_slice(b"\n"),
                        b'E' => out.extend_from_slice(b"\r\n"),
                        _ => {
                            if b == b'c' {
                                *self = Self::default();
                                self.rearm_focus = true;
                            }
                            out.extend_from_slice(&[27, b]);
                        }
                    }
                }
                State::Charset(slot) => {
                    if let Some(drawing) = self.drawing.get_mut(usize::from(slot)) {
                        *drawing = b == b'0';
                    }
                    self.state = State::Ground;
                }
                State::Csi if (0x40..=0x7e).contains(&b) => {
                    self.state = State::Ground;
                    let csi = std::mem::take(&mut self.csi);
                    if b == b'c' && (csi.is_empty() || csi == b"0") {
                        self.child_da = true;
                    }
                    if matches!(b, b'h' | b'l')
                        && csi.strip_prefix(b"?").is_some_and(|modes| {
                            modes.split(|&x| x == b';').any(|mode| mode == b"1004")
                        })
                    {
                        self.child_focus = b == b'h';
                        self.rearm_focus = !self.child_focus;
                    }
                    match (csi.as_slice(), b) {
                        (b"?2026", b'h') => self.sync = true,
                        (b"?2026", b'l') => self.sync = false,
                        (b"", b's') => out.extend_from_slice(b"\x1b7"),
                        (b"", b'u') => out.extend_from_slice(b"\x1b8"),
                        (b"?1047", b'h' | b'l') => {
                            out.extend_from_slice(b"\x1b[?47");
                            out.push(b);
                        }
                        _ => {
                            out.extend_from_slice(b"\x1b[");
                            out.extend_from_slice(&csi);
                            // Relative moves with a second name.
                            out.push(match b {
                                b'a' if csi.iter().all(u8::is_ascii_digit) => b'C',
                                b'e' if csi.iter().all(u8::is_ascii_digit) => b'B',
                                _ => b,
                            });
                        }
                    }
                }
                State::Csi => self.csi.push(b),
                // Titles, clipboard and images do not change the text.
                State::String => {
                    if b == 27 {
                        self.state = State::StringEscape;
                    } else if matches!(b, 7 | 24 | 26) {
                        self.state = State::Ground;
                    }
                }
                State::StringEscape => {
                    self.state = match b {
                        b'\\' => State::Ground,
                        27 => State::StringEscape,
                        _ => State::String,
                    }
                }
            }
        }
    }
}

pub struct Panel {
    /// Each row occupies exactly `width` cells and ends with SGR 0.
    pub rows: Vec<String>,
    pub width: usize,
    /// Keep this far to the left of the cursor.
    pub indent: usize,
}

pub struct Display<W: Write> {
    out: W,
    copy: Parser,
    scanner: Scanner,
    scratch: Vec<u8>,
    /// First row and height of the panel on the terminal.
    covered: Option<(u16, u16)>,
    panel: Option<Panel>,
    pub track_focus: bool,
}

fn cells(rows: u16, cols: u16) -> (NonZeroU16, NonZeroU16) {
    (
        NonZeroU16::new(rows).unwrap_or(NonZeroU16::MIN),
        NonZeroU16::new(cols).unwrap_or(NonZeroU16::MIN),
    )
}

impl<W: Write> Display<W> {
    /// Earlier output cannot be repaired. Scroll it away, as a new line at
    /// the bottom of the terminal would, and start from a known screen.
    pub fn new(mut out: W, rows: u16, cols: u16) -> io::Result<Self> {
        let mut first = b"\x1b[0m\x1b[r".to_vec();
        first.extend(std::iter::repeat_n(b'\n', usize::from(rows)));
        first.extend_from_slice(b"\x1b[H\x1b[2J");
        out.write_all(&first)?;
        out.flush()?;
        Ok(Self::blank(out, rows, cols))
    }

    fn blank(out: W, rows: u16, cols: u16) -> Self {
        let (r, c) = cells(rows, cols);
        Self {
            out,
            copy: Parser::new(r, c, 0),
            scanner: Scanner::default(),
            scratch: vec![],
            covered: None,
            panel: None,
            track_focus: false,
        }
    }

    pub fn resume(out: W, rows: u16, cols: u16, saved: &super::reload::ScreenState) -> Self {
        let mut result = Self::blank(out, rows, cols);
        // Rebuild the repair buffer only. Do not clear the real terminal,
        // replay a command, send a query, or touch the user's scrollback.
        result.copy.process(saved.text.as_bytes());
        result.scanner.child_focus = saved.child_focus;
        result.scanner.drawing = saved.drawing;
        result.scanner.shifted = saved.shifted;
        result
    }

    pub fn idle(&self) -> bool {
        let s = &self.scanner;
        self.panel.is_none()
            && self.covered.is_none()
            && !self.full_screen()
            && s.state == State::Ground
            && !s.sync
            && !s.rearm_focus
    }

    pub fn checkpoint(&self) -> super::reload::ScreenState {
        super::reload::ScreenState {
            text: self.copy.screen().state_formatted(),
            child_focus: self.scanner.child_focus,
            drawing: self.scanner.drawing,
            shifted: self.scanner.shifted,
        }
    }

    pub fn child_queried(&self) -> bool {
        self.scanner.child_da
    }

    pub fn full_screen(&self) -> bool {
        self.copy.screen().alternate_screen()
    }

    pub fn child_focus(&self) -> bool {
        self.scanner.child_focus
    }

    /// The current line up to the cursor, and whether anything follows it.
    pub fn before_cursor(&self) -> (String, bool) {
        let screen = self.copy.screen();
        let (row, col) = screen.cursor_position();
        let (_, cols) = screen.size();
        let text = |from, to| screen.contents_between(row, from, row, to);
        let mut before = text(0, col);
        // contents_between trims nothing, but unwritten cells are absent.
        if col > 0 && screen.cell(row, col - 1).is_some_and(|c| !c.has_contents()) {
            before.push(' ');
        }
        (before, !text(col, cols.get()).trim().is_empty())
    }

    /// The parts of the terminal state a panel may have changed.
    fn restore_state(&self, frame: &mut Vec<u8>) {
        let screen = self.copy.screen();
        frame.extend_from_slice(screen.cursor_state_formatted().as_bytes());
        frame.extend_from_slice(screen.attributes_formatted().as_bytes());
        for (slot, name) in [(0, b"\x1b(0"), (1, b"\x1b)0")] {
            if self.scanner.drawing[slot] {
                frame.extend_from_slice(name);
            }
        }
        if self.scanner.shifted {
            frame.push(14);
        }
    }

    /// A panel cell may split a wide character at its edge. Repair entire
    /// rows, including the parts that were not covered.
    fn uncover(&mut self, frame: &mut Vec<u8>) {
        let Some((top, height)) = self.covered.take() else {
            return;
        };
        let screen = self.copy.screen();
        self.plain(frame);
        let (_, cols) = screen.size();
        let rows = screen.rows_formatted(0, cols.get());
        for (n, row) in rows.enumerate().skip(top.into()).take(height.into()) {
            let _ = write!(frame, "\x1b[{};1H\x1b[0m\x1b[2K", n + 1);
            frame.extend_from_slice(row.as_bytes());
        }
    }

    fn plain(&self, frame: &mut Vec<u8>) {
        if self.scanner.drawing[0] {
            frame.extend_from_slice(b"\x1b(B");
        }
        if self.scanner.shifted {
            frame.push(15);
        }
    }

    fn cover(&mut self, frame: &mut Vec<u8>) {
        let Some(panel) = &self.panel else { return };
        let screen = self.copy.screen();
        let (rows, cols) = screen.size();
        let (rows, cols) = (usize::from(rows.get()), usize::from(cols.get()));
        let (row, col) = screen.cursor_position();
        let (row, col) = (usize::from(row), usize::from(col));
        let height = panel.rows.len().min(rows);
        let top = if row + 1 + height <= rows {
            row + 1
        } else if row >= height {
            row - height
        } else {
            rows - height
        };
        let left = col
            .saturating_sub(panel.indent)
            .min(cols.saturating_sub(panel.width));
        self.plain(frame);
        for (n, text) in panel.rows.iter().take(height).enumerate() {
            let _ = write!(
                frame,
                "\x1b[{};{}H\x1b[0m{text}\x1b[0m",
                top + n + 1,
                left + 1
            );
        }
        self.covered = Some((top as u16, height as u16));
    }

    /// The terminal shows all of it at once, if it knows this request.
    fn send(&mut self, frame: Vec<u8>, own: bool) -> io::Result<()> {
        if own {
            self.out.write_all(b"\x1b[?2026h")?;
        }
        self.out.write_all(&frame)?;
        if own {
            self.out.write_all(b"\x1b[?2026l")?;
        }
        self.out.flush()
    }

    pub fn child(&mut self, bytes: &[u8]) -> io::Result<()> {
        let mut frame = vec![];
        if self.covered.is_some() {
            self.uncover(&mut frame);
            self.restore_state(&mut frame);
        }
        frame.extend_from_slice(bytes);
        self.scratch.clear();
        self.scanner.feed(bytes, &mut self.scratch);
        // A full-screen child can turn off focus tracking when it exits.
        // Restore our subscription only at a safe sequence boundary.
        if self.track_focus && self.scanner.rearm_focus && self.scanner.state == State::Ground {
            frame.extend_from_slice(super::tty::FOCUS_ON);
            self.scanner.rearm_focus = false;
        }
        self.copy.process(&self.scratch);
        // The caller redraws the panel once the output pauses.
        self.out.write_all(&frame)?;
        self.out.flush()
    }

    pub fn pending(&self) -> bool {
        self.panel.is_some() && self.covered.is_none()
    }

    /// Never draw in the middle of a sequence or a character.
    pub fn redraw(&mut self) -> io::Result<()> {
        if self.scanner.state != State::Ground {
            return Ok(());
        }
        let mut frame = vec![];
        self.uncover(&mut frame);
        self.cover(&mut frame);
        if frame.is_empty() {
            return Ok(());
        }
        self.restore_state(&mut frame);
        let own = !self.scanner.sync;
        self.send(frame, own)
    }

    pub fn show(&mut self, panel: Option<Panel>) -> io::Result<()> {
        if panel.is_none() && self.panel.is_none() {
            return Ok(());
        }
        self.panel = panel;
        self.redraw()
    }

    /// Terminals disagree on how a resize moves lines. Agree again by drawing
    /// the copy. The child redraws its own line or window after the signal,
    /// and the caller shows a panel that fits the new size.
    pub fn resize(&mut self, rows: u16, cols: u16) -> io::Result<()> {
        let (r, c) = cells(rows, cols);
        if self.copy.screen().size() == (r, c) {
            return Ok(());
        }
        self.copy.set_size(r, c);
        self.covered = None;
        // Its rows were laid out for the old width, and would wrap.
        self.panel = None;
        if self.scanner.state != State::Ground {
            return Ok(());
        }
        let mut frame = vec![];
        self.plain(&mut frame);
        frame.extend_from_slice(b"\x1b[r");
        frame.extend_from_slice(self.copy.screen().contents_formatted().as_bytes());
        self.restore_state(&mut frame);
        let own = !self.scanner.sync;
        self.send(frame, own)
    }
}

impl<W: Write> Drop for Display<W> {
    fn drop(&mut self) {
        let _ = self.show(None);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn panel() -> Panel {
        Panel {
            rows: vec![
                "\x1b[7mabcdefg\x1b[0m".into(),
                "\x1b[44m你好 ni\x1b[0m".into(),
            ],
            width: 7,
            indent: 1,
        }
    }

    fn screen(bytes: &[u8], rows: u16, cols: u16) -> Parser {
        let (r, c) = cells(rows, cols);
        let mut p = Parser::new(r, c, 0);
        let mut plain = vec![];
        Scanner::default().feed(bytes, &mut plain);
        p.process(&plain);
        p
    }

    #[test]
    fn resume_repairs_the_buffer_without_replaying_any_terminal_output() {
        let mut d = Display::new(Vec::new(), 24, 80).unwrap();
        d.child("\x1b[?1004h\x1b[32m闻弦\x1b[0m $ ".as_bytes())
            .unwrap();
        for (start, end) in [
            ("\x1b[?1049h", "\x1b[?1049l"),
            ("\x1b[?2026h", "\x1b[?2026l"),
            ("\x1b]2;window", "\x07"),
            ("\x1b[", "0m"),
        ] {
            d.child(start.as_bytes()).unwrap();
            assert!(!d.idle(), "{start:?}");
            d.child(end.as_bytes()).unwrap();
            assert!(d.idle(), "{end:?}");
        }
        d.show(Some(panel())).unwrap();
        assert!(!d.idle());
        d.show(None).unwrap();
        d.child(b"\x1b)0\x0e").unwrap();
        assert!(d.idle());
        let resumed = Display::resume(Vec::new(), 24, 80, &d.checkpoint());
        assert!(resumed.out.is_empty());
        assert!(resumed.child_focus());
        assert!(resumed.scanner.drawing[1] && resumed.scanner.shifted);
        assert_eq!(resumed.copy.screen().contents(), d.copy.screen().contents());
        assert_eq!(
            resumed.copy.screen().cursor_position(),
            d.copy.screen().cursor_position()
        );
    }

    #[test]
    fn keep_our_focus_subscription_across_full_screen_programs() {
        let mut d = Display::new(Vec::new(), 24, 80).unwrap();
        d.track_focus = true;
        for byte in b"\x1b[?1049;1004h" {
            d.child(&[*byte]).unwrap();
        }
        assert!(d.child_focus());
        d.child(b"\x1b[?1004l\x1b[?104").unwrap();
        assert!(!d.child_focus());
        assert!(d.out.ends_with(b"\x1b[?104"));
        d.child(b"9l").unwrap();
        assert!(d.out.ends_with(super::super::tty::FOCUS_ON));
        d.child(b"\x1b[?1004h\x1bc").unwrap();
        assert!(!d.child_focus());
        assert!(d.out.ends_with(super::super::tty::FOCUS_ON));
    }

    /// The terminal ends up exactly as if the panel had never existed, for
    /// output split at every byte.
    #[test]
    fn a_panel_leaves_no_trace() {
        let text = "\x1b[31m第一行宽字符测试\r\nsecond \x1b[44m色块\x1b[0m 混排\r\n\
            \x1b(0lqqk\x1b(B ok\r\n\x1b[s\x1b[2;3H\x1b[7m插\x1b[u\x1b]0;标题\x07\x1b[1;32m\
            0123456789012345678\x1b[?25l第三\x1b[3D尾";
        let bytes = text.as_bytes();
        for full in [false, true] {
            for cut in 0..=bytes.len() {
                let mut out = vec![];
                {
                    let mut d = Display::new(&mut out, 6, 20).unwrap();
                    if full {
                        d.child(b"\x1b[?1049h").unwrap();
                    }
                    d.child(&bytes[..cut]).unwrap();
                    d.show(Some(panel())).unwrap();
                    d.child(&bytes[cut..]).unwrap();
                    d.redraw().unwrap();
                }
                let mut expected = b"\x1b[r\n\n\n\n\n\n\x1b[H\x1b[2J".to_vec();
                if full {
                    expected.extend_from_slice(b"\x1b[?1049h");
                }
                expected.extend_from_slice(bytes);
                // Later text also lands in the same place and style.
                for bytes in [&mut out, &mut expected] {
                    bytes.extend_from_slice("续x".as_bytes());
                }
                let (a, b) = (screen(&out, 6, 20), screen(&expected, 6, 20));
                assert_eq!(
                    a.screen().contents_formatted(),
                    b.screen().contents_formatted(),
                    "split at {cut}"
                );
            }
        }
    }

    #[test]
    fn a_narrower_terminal_shows_no_part_of_the_old_panel() {
        let mut out = vec![];
        {
            let mut d = Display::new(&mut out, 6, 20).unwrap();
            d.child(b"$ ").unwrap();
            d.show(Some(panel())).unwrap();
            d.resize(6, 5).unwrap();
        }
        // What was sent after the last full clear is all that remains.
        let clear = out.windows(3).rposition(|w| w == b"\x1b[J").unwrap();
        let rest = screen(&out[clear..], 6, 5);
        assert_eq!(rest.screen().contents().trim(), "$");
    }

    #[test]
    fn the_panel_stays_next_to_the_cursor() {
        for (row, expected) in [(1, 2), (3, 4), (5, 3), (6, 4)] {
            let mut out = vec![];
            let mut d = Display::new(&mut out, 6, 20).unwrap();
            d.child(format!("\x1b[{row};18H").as_bytes()).unwrap();
            d.show(Some(panel())).unwrap();
            assert_eq!(d.covered, Some((expected - 1, 2)));
        }
    }
}
