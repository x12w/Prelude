//! Split what the outer terminal sends into whole keys. Everything keeps its
//! original bytes, so an event nobody claims reaches the child unchanged.
use super::keys::{END_PASTE, START_PASTE};
use shurufa_engine::native::key;

#[derive(Debug, PartialEq, Clone, Copy)]
pub enum Kind {
    /// Ctrl+Space.
    Toggle,
    /// Ctrl+], which full-screen editors use themselves.
    Alternate,
    Key(u32, u32),
    /// A C0 control such as Ctrl+C.
    Control(u8),
    /// Finished text or a chord. It ends a composition.
    Text,
    /// Mouse, focus and replies to the child's queries. Never a key press.
    Report,
}

#[derive(Debug, PartialEq)]
pub struct Token {
    pub raw: Vec<u8>,
    pub kind: Kind,
}

#[derive(Default)]
pub struct Tokens {
    bytes: Vec<u8>,
    paste: bool,
    /// Inside a reply that ends with ST or BEL.
    string: bool,
}

const LONGEST: usize = 128;

impl Tokens {
    pub fn extend(&mut self, bytes: &[u8]) {
        self.bytes.extend_from_slice(bytes);
    }

    pub fn waiting(&self) -> bool {
        !self.bytes.is_empty()
    }

    pub fn idle(&self) -> bool {
        !self.waiting() && !self.paste && !self.string
    }

    /// Hand over a solitary Esc before it is known what follows.
    pub fn escape_only(&mut self) -> Option<Token> {
        (!self.paste && !self.string && self.bytes == [27])
            .then(|| self.next(true))
            .flatten()
    }

    fn take(&mut self, count: usize, kind: Kind) -> Option<Token> {
        let raw = self.bytes.drain(..count).collect();
        Some(Token { raw, kind })
    }

    /// Bytes up to and including a delimiter. A partial delimiter at the end
    /// stays in the queue until it is complete, or `flush`.
    fn until(&mut self, end: &[u8], kind: Kind, flush: bool) -> (Option<Token>, bool) {
        if let Some(at) = self.bytes.windows(end.len()).position(|w| w == end) {
            return (self.take(at + end.len(), kind), true);
        }
        let held = (1..end.len())
            .rev()
            .find(|&n| self.bytes.ends_with(&end[..n]))
            .unwrap_or(0);
        let ready = self.bytes.len() - if flush { 0 } else { held };
        ((ready > 0).then(|| self.take(ready, kind)).flatten(), false)
    }

    /// `flush` ends an ambiguous prefix, for example a solitary Esc.
    pub fn next(&mut self, flush: bool) -> Option<Token> {
        if self.bytes.is_empty() {
            return None;
        }
        if self.paste {
            let (token, done) = self.until(END_PASTE, Kind::Text, flush);
            self.paste = !done;
            return token;
        }
        if self.string {
            // A terminal may end a reply with BEL instead of ST.
            let bell = self.bytes.iter().position(|&b| b == 7);
            let st = self.bytes.windows(2).position(|w| w == b"\x1b\\");
            if let Some(at) = bell.filter(|&at| st.is_none_or(|st| at < st)) {
                self.string = false;
                return self.take(at + 1, Kind::Report);
            }
            let (token, done) = self.until(b"\x1b\\", Kind::Report, flush);
            self.string = !done;
            return token;
        }
        let first = self.bytes[0];
        let kind = match first {
            27 => return self.escape(flush),
            0 => Kind::Toggle,
            29 => Kind::Alternate,
            8 | 127 => Kind::Key(key::BACKSPACE, 0),
            9 => Kind::Key(key::TAB, 0),
            10 | 13 => Kind::Key(key::RETURN, 0),
            1..=31 => Kind::Control(first),
            32..=126 => Kind::Key(first.into(), 0),
            _ => {
                let size = match first {
                    0xc0..=0xdf => 2,
                    0xe0..=0xef => 3,
                    0xf0..=0xf7 => 4,
                    _ => 1,
                };
                return match (self.bytes.len() >= size, flush) {
                    (true, _) => self.take(size, Kind::Text),
                    (_, true) => self.take(self.bytes.len(), Kind::Text),
                    _ => None,
                };
            }
        };
        self.take(1, kind)
    }

    fn escape(&mut self, flush: bool) -> Option<Token> {
        let Some(&second) = self.bytes.get(1) else {
            return flush
                .then(|| self.take(1, Kind::Key(key::ESCAPE, 0)))
                .flatten();
        };
        match second {
            b'[' => {}
            b'O' if self.bytes.len() >= 3 => {
                let kind = named(self.bytes[2], 0).map_or(Kind::Report, |k| Kind::Key(k, 0));
                return self.take(3, kind);
            }
            b'O' if !flush => return None,
            b']' | b'P' | b'_' | b'^' if self.bytes.len() > 2 => {
                self.string = true;
                return self.next(flush);
            }
            b']' | b'P' | b'_' | b'^' if !flush => return None,
            27 => return self.take(1, Kind::Key(key::ESCAPE, 0)),
            _ => {
                // Alt is an Esc prefix, and may precede a multi-byte letter.
                let size = match second {
                    0xc0..=0xdf => 3,
                    0xe0..=0xef => 4,
                    0xf0..=0xf7 => 5,
                    _ => 2,
                };
                return if self.bytes.len() >= size || flush {
                    self.take(size.min(self.bytes.len()), Kind::Text)
                } else {
                    None
                };
            }
        }
        let end = self.bytes[2..]
            .iter()
            .position(|b| (0x40..=0x7e).contains(b));
        let Some(end) = end.map(|at| at + 2) else {
            let bad = self.bytes[2..].iter().any(|b| !(0x20..=0x3f).contains(b));
            return (flush || bad || self.bytes.len() > LONGEST)
                .then(|| self.take(self.bytes.len(), Kind::Report))
                .flatten();
        };
        // X10 mouse reports carry three raw bytes after CSI M.
        if end == 2 && self.bytes[2] == b'M' {
            return if self.bytes.len() >= 6 || flush {
                self.take(self.bytes.len().min(6), Kind::Report)
            } else {
                None
            };
        }
        if self.bytes.starts_with(START_PASTE) {
            self.paste = true;
            return self.take(START_PASTE.len(), Kind::Text);
        }
        let kind = csi(&self.bytes[2..end], self.bytes[end]);
        self.take(end + 1, kind)
    }
}

fn named(end: u8, number: u32) -> Option<u32> {
    Some(match (end, number) {
        (b'A', _) => key::UP,
        (b'B', _) => key::DOWN,
        (b'C', _) => key::RIGHT,
        (b'D', _) => key::LEFT,
        (b'H', _) | (b'~', 1 | 7) => key::HOME,
        (b'F', _) | (b'~', 4 | 8) => key::END,
        (b'~', 3) => key::DELETE,
        (b'~', 5) => key::PAGE_UP,
        (b'~', 6) => key::PAGE_DOWN,
        _ => return None,
    })
}

/// Legacy keys, xterm's modifyOtherKeys and the kitty keyboard protocol. The
/// child chooses the encoding, the same key must work in each of them.
fn csi(params: &[u8], end: u8) -> Kind {
    let Ok(text) = std::str::from_utf8(params) else {
        return Kind::Report;
    };
    let fields: Vec<Vec<u32>> = text
        .split(';')
        .map(|f| f.split(':').map(|n| n.parse().unwrap_or(0)).collect())
        .collect();
    let at = |i: usize, j: usize| fields.get(i).and_then(|f| f.get(j)).copied().unwrap_or(0);
    if text.starts_with(['<', '>', '?', '=']) {
        return Kind::Report;
    }
    let (code, shifted, mods) = match end {
        b'u' => (at(0, 0), at(0, 1), at(1, 0)),
        b'~' if at(0, 0) == 27 && fields.len() == 3 => (at(2, 0), 0, at(1, 0)),
        b'Z' => return Kind::Key(key::TAB, 1),
        _ => {
            // Shift, Ctrl and Alt with a cursor key belong to the program.
            let plain = at(1, 0).saturating_sub(1) & 63 == 0 && at(1, 1) != 3;
            return match named(end, at(0, 0)) {
                Some(k) if plain => Kind::Key(k, 0),
                Some(_) => Kind::Text,
                None if end == b'~' => Kind::Text,
                None => Kind::Report,
            };
        }
    };
    if at(1, 1) == 3 {
        return Kind::Report; // a key release
    }
    // Ignore Caps Lock and Num Lock.
    match (mods.saturating_sub(1) & 63, code) {
        (4, 32 | 64) => Kind::Toggle,
        (4, 93) => Kind::Alternate,
        (4, 97..=122) => match (code - 96) as u8 {
            8 => Kind::Key(key::BACKSPACE, 0),
            c => Kind::Control(c),
        },
        (0 | 1, 27) => Kind::Key(key::ESCAPE, 0),
        (0, 13) => Kind::Key(key::RETURN, 0),
        (0 | 1, 127) => Kind::Key(key::BACKSPACE, 0),
        (shift @ (0 | 1), 9) => Kind::Key(key::TAB, shift),
        (0, 32..=126) => Kind::Key(code, 0),
        (1, 97..=122) => Kind::Key(code - 32, 0),
        (1, 32..=126) if (32..=126).contains(&shifted) => Kind::Key(shifted, 0),
        _ => Kind::Text,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn all(text: &str) -> Vec<Token> {
        // Every split point gives the same keys.
        let whole = |cut: usize| {
            let mut t = Tokens::default();
            let mut out = vec![];
            for part in [&text.as_bytes()[..cut], &text.as_bytes()[cut..]] {
                t.extend(part);
                out.extend(std::iter::from_fn(|| t.next(false)));
            }
            out.extend(std::iter::from_fn(|| t.next(true)));
            out
        };
        let expected = whole(text.len());
        for cut in 0..text.len() {
            let parts = whole(cut);
            let bytes: Vec<u8> = parts.iter().flat_map(|t| t.raw.clone()).collect();
            assert_eq!(bytes, text.as_bytes(), "{text:?} at {cut}");
            let keys = |list: &[Token]| {
                list.iter()
                    .map(|t| t.kind)
                    .filter(|k| !matches!(k, Kind::Text | Kind::Report))
                    .collect::<Vec<_>>()
            };
            assert_eq!(keys(&parts), keys(&expected), "{text:?} at {cut}");
        }
        expected
    }

    #[test]
    fn keys_keep_their_bytes_in_every_encoding() {
        for (text, kind) in [
            ("\0", Kind::Toggle),
            ("\x1b[32;5u", Kind::Toggle),
            ("\x1b[27;5;32~", Kind::Toggle),
            ("\x1b[32;69u", Kind::Toggle),
            ("\x1b[32;5:3u", Kind::Report),
            ("\x1d", Kind::Alternate),
            ("\x1b[93;5u", Kind::Alternate),
            ("\x03", Kind::Control(3)),
            ("\x1b[99;5u", Kind::Control(3)),
            ("n", Kind::Key(110, 0)),
            ("\x1b[110u", Kind::Key(110, 0)),
            ("\x1b[110;2u", Kind::Key(78, 0)),
            ("\x1b", Kind::Key(key::ESCAPE, 0)),
            ("\x1b[27u", Kind::Key(key::ESCAPE, 0)),
            ("\x1b[A", Kind::Key(key::UP, 0)),
            ("\x1bOA", Kind::Key(key::UP, 0)),
            ("\x1b[1;5A", Kind::Text),
            ("\x1b[15~", Kind::Text),
            ("\x1bx", Kind::Text),
            ("你", Kind::Text),
            ("\x1b[I", Kind::Report),
            ("\x1b[24;80R", Kind::Report),
            ("\x1b[?64;1c", Kind::Report),
            ("\x1b[<0;10;5M", Kind::Report),
            ("\x1b[M !!", Kind::Report),
        ] {
            assert_eq!(
                all(text),
                [Token {
                    raw: text.into(),
                    kind
                }],
                "{text:?}"
            );
        }
    }

    #[test]
    fn handover_waits_for_incomplete_input_even_with_an_empty_queue() {
        for (prefix, end) in [
            ("\x1b[200~text".as_bytes(), "\x1b[201~".as_bytes()),
            (b"\x1b]11;rgb:1e1e", b"\x1b\\"),
            (b"\xe4\xbd", b"\xa0"),
            (b"\x1b[", b"I"),
        ] {
            let mut t = Tokens::default();
            t.extend(prefix);
            while t.next(false).is_some() {}
            assert!(!t.idle(), "{prefix:?}");
            t.extend(end);
            while t.next(false).is_some() {}
            assert!(t.idle(), "{prefix:?}");
        }
    }

    #[test]
    fn a_paste_or_a_reply_never_toggles() {
        for text in [
            "\x1b[200~a\0b\x1d\x1b[32;5u\x1b[201~",
            "\x1b]11;rgb:1e1e/1e1e/1e1e\x1b\\",
            "\x1b]11;rgb:1e1e/1e1e/1e1e\x07",
            "\x1bP1$r0m\x1b\\",
        ] {
            assert!(all(text)
                .iter()
                .all(|t| matches!(t.kind, Kind::Text | Kind::Report)));
            let after = all(&format!("{text}n"));
            assert_eq!(after.last().unwrap().kind, Kind::Key(110, 0));
        }
    }
}
