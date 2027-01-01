//! Decode a terminal byte stream, not individual reads. CSI sequences,
//! UTF-8 scalars and bracketed paste can all span multiple reads.
use shurufa_engine::native::key;

pub const START_PASTE: &[u8] = b"\x1b[200~";
pub const END_PASTE: &[u8] = b"\x1b[201~";
pub const MAX_TEXT: usize = 16 * 1024;

#[derive(Debug, PartialEq)]
pub enum Action {
    Key(u32, u32),
    Text(String),
    Accept,
    Escape,
    Abort,
    Help,
    /// Button, column and row of a press, from 0.
    Mouse(u32, usize, usize),
}

#[derive(Default)]
pub struct Keys {
    pending: Vec<u8>,
    paste: Option<Vec<u8>>,
    pub focus: Option<super::tty::FocusReport>,
}

impl Keys {
    pub fn waiting_for_escape(&self) -> bool {
        self.paste.is_none() && self.pending.first() == Some(&27)
    }

    /// A solitary Esc is ambiguous only for the next few milliseconds.
    pub fn timed_out(&mut self) -> Option<Action> {
        let escape = self.pending == [27];
        self.pending.clear();
        escape.then_some(Action::Escape)
    }

    pub fn push(&mut self, byte: u8) -> Option<Action> {
        if let Some(paste) = self.paste.as_mut() {
            // Hold only the possible end delimiter and a bounded literal.
            self.pending.push(byte);
            while !END_PASTE.starts_with(&self.pending) {
                let next = self.pending.remove(0);
                if paste.len() < MAX_TEXT {
                    paste.push(next);
                }
            }
            if self.pending == END_PASTE {
                self.pending.clear();
                let bytes = self.paste.take()?;
                let text = String::from_utf8_lossy(&bytes)
                    .replace("\r\n", " ")
                    .replace(['\r', '\n', '\t'], " ");
                return Some(Action::Text(text));
            }
            return None;
        }
        if self.waiting_for_escape() {
            self.pending.push(byte);
            if self.pending.len() == 2 && matches!(byte, b'[' | b'O') {
                return None;
            }
            if self.pending.len() <= 32 && (0x20..=0x3f).contains(&byte) && self.pending.len() > 2 {
                return None;
            }
            let sequence = std::mem::take(&mut self.pending);
            if let Some(report) = super::tty::FocusReport::parse(&sequence) {
                self.focus = Some(report);
                return None;
            }
            let code = match sequence.as_slice() {
                START_PASTE => {
                    self.paste = Some(Vec::new());
                    return None;
                }
                b"\x1b[A" | b"\x1bOA" => key::UP,
                b"\x1b[B" | b"\x1bOB" => key::DOWN,
                b"\x1b[C" | b"\x1bOC" => key::RIGHT,
                b"\x1b[D" | b"\x1bOD" => key::LEFT,
                b"\x1b[H" | b"\x1bOH" | b"\x1b[1~" | b"\x1b[7~" => key::HOME,
                b"\x1b[F" | b"\x1bOF" | b"\x1b[4~" | b"\x1b[8~" => key::END,
                b"\x1b[3~" => key::DELETE,
                b"\x1b[5~" => key::PAGE_UP,
                b"\x1b[6~" => key::PAGE_DOWN,
                b"\x1b[Z" => return Some(Action::Key(key::TAB, 1)),
                b"\x1b[11~" | b"\x1bOP" => return Some(Action::Help),
                b"\x1b[20~" => key::METHODS,
                b"\x1b[24~" => key::SCHEME,
                report => return mouse(report),
            };
            return Some(Action::Key(code, 0));
        }
        if byte >= 128 {
            self.pending.push(byte);
            let text = match std::str::from_utf8(&self.pending) {
                Ok(s) => Some(Action::Text(s.into())),
                Err(e) if e.error_len().is_none() && self.pending.len() < 4 => return None,
                Err(_) => None,
            };
            self.pending.clear();
            return text;
        }
        self.pending.clear();
        let code = match byte {
            27 => {
                self.pending.push(27);
                return None;
            }
            3 => return Some(Action::Abort),
            b'\r' | b'\n' | 4 => return Some(Action::Accept),
            8 | 127 => key::BACKSPACE,
            9 => key::TAB,
            0 => key::TOGGLE,                // Ctrl+Space
            7 => key::METHODS,               // Ctrl+G
            14 => key::NEXT_MODE,            // Ctrl+N
            16 => key::PUNCTUATION,          // Ctrl+P
            18 => key::RETURN,               // Ctrl+R, raw spelling
            20 => return Some(Action::Help), // Ctrl+T also works on a VT
            32..=126 => byte as u32,
            _ => return None,
        };
        Some(Action::Key(code, 0))
    }
}

/// `CSI < button ; column ; row M`, sent only where clicks were asked for.
fn mouse(report: &[u8]) -> Option<Action> {
    let text = std::str::from_utf8(report).ok()?;
    let mut numbers = text.strip_prefix("\x1b[<")?.strip_suffix('M')?.split(';');
    let mut next = || numbers.next()?.parse::<usize>().ok();
    let (button, col, row) = (next()?, next()?, next()?);
    Some(Action::Mouse(
        button as u32,
        col.checked_sub(1)?,
        row.checked_sub(1)?,
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn fragmented_keys_and_paste() {
        let mut keys = Keys::default();
        let actions: Vec<_> = "你\x1b[6~\x1b[200~ab   文\r\nλ\x1b[201~\x1b"
            .bytes()
            .filter_map(|b| keys.push(b))
            .collect();
        assert_eq!(
            actions,
            [
                Action::Text("你".into()),
                Action::Key(key::PAGE_DOWN, 0),
                Action::Text("ab   文 λ".into())
            ]
        );
        assert_eq!(keys.timed_out(), Some(Action::Escape));
        let clicks: Vec<_> = "\x1b[<0;12;5M\x1b[<0;12;5m\x1b[<;5M"
            .bytes()
            .filter_map(|b| keys.push(b))
            .collect();
        assert_eq!(clicks, [Action::Mouse(0, 11, 4)]);
    }
}
