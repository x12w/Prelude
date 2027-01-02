//! The input method of one terminal window. While off, or at a password
//! prompt, every byte goes straight to the child.
use super::{
    screen::Screen,
    tokens::{Kind, Token},
    Opener,
};
use crate::protocol::{Event, Frame, Input, Level};
use shurufa_engine::native::key;
use std::{
    io,
    time::{Duration, Instant},
};

use super::display::Panel;

/// What the resident session needs to know about the child's screen.
pub trait Surroundings {
    /// The tty hides what is typed, as `sudo` does.
    fn hidden(&self) -> bool;
    fn full_screen(&self) -> bool;
    /// The line up to the cursor, and whether text follows it.
    fn before_cursor(&self) -> (String, bool);
    /// Deliver text now. `false` if the child has not taken all of it.
    fn commit(&mut self, text: &str) -> io::Result<bool>;
}

enum Notice {
    Mode,
    Text(&'static str, &'static str),
}

pub struct Session {
    open: Opener,
    learn: bool,
    input: Option<Box<dyn Input>>,
    frame: Option<Frame>,
    active: bool,
    /// The service went away while typing. Hold the keys, so that the rest of
    /// a spelling and its Return do not run as a command.
    broken: bool,
    /// The child received something else since the last committed text.
    moved: bool,
    // Announce a hidden field once, without re-arming the timer for
    // each password character. Never retain any of the characters.
    secret: bool,
    notice: Option<(Notice, Instant)>,
    next_check: Instant,
}

const SWITCH: Duration = Duration::from_millis(900);
const READ: Duration = Duration::from_millis(2500);

/// A remote program, such as `sudo` over SSH, hides its input without any
/// local sign of it. Its prompt is still at the end of the line.
fn asks_for_secret(line: &str) -> bool {
    let line = line.trim_end().to_lowercase();
    let Some(prompt) = line.strip_suffix([':', '：', '?', '？']) else {
        return false;
    };
    [
        "password",
        "passphrase",
        "passcode",
        "passwort",
        "contraseña",
        "mot de passe",
        "密码",
        "密碼",
        "口令",
        "验证码",
        "驗證碼",
        "パスワード",
        "암호",
        "verification code",
        "one-time",
        "otp",
        "pin",
        "token",
        "secret",
    ]
    .iter()
    .any(|word| {
        prompt.match_indices(word).any(|(at, _)| {
            // "pin" is a word of its own, not a part of "shipping".
            !word.is_ascii()
                || !prompt[..at].ends_with(|c: char| c.is_ascii_alphanumeric())
                    && !prompt[at + word.len()..].starts_with(|c: char| c.is_ascii_alphanumeric())
        })
    })
}

/// Drop the shell prompt, which is neither prose nor typed by the user.
fn prose(line: &str) -> &str {
    let start = line
        .char_indices()
        .rev()
        .find(|(_, c)| "$#%>❯➜λ│┃|~@/\\".contains(*c))
        .map_or(0, |(i, c)| i + c.len_utf8());
    line[start..].trim_start()
}

impl Session {
    pub fn new(open: Opener, learn: bool, greet: bool) -> Self {
        Self {
            open,
            learn,
            input: None,
            frame: None,
            active: false,
            broken: false,
            moved: true,
            secret: false,
            next_check: Instant::now(),
            notice: greet.then(|| {
                let text = Notice::Text(
                    "闻弦 · Ctrl+空格 切换中文",
                    "Prelude - Ctrl+Space: Chinese input",
                );
                (text, Instant::now() + READ)
            }),
        }
    }

    fn say(&mut self, notice: Notice, time: Duration) {
        self.notice = Some((notice, Instant::now() + time));
    }

    /// Milliseconds until the message at the cursor disappears.
    pub fn expires(&self) -> Option<Duration> {
        let (_, end) = self.notice.as_ref()?;
        Some(end.saturating_duration_since(Instant::now()))
    }

    /// Returns true when the panel has to change.
    pub fn tick(&mut self) -> bool {
        if Instant::now() >= self.next_check {
            self.next_check = Instant::now() + Duration::from_secs(1);
            if self.refresh() {
                return true;
            }
        }
        let over = self.expires().is_some_and(|left| left.is_zero());
        if over {
            self.notice = None;
        }
        over
    }

    fn refresh(&mut self) -> bool {
        if self.composing() || !self.input.as_ref().is_some_and(|i| i.replaced()) {
            return false;
        }
        let mode = self.mode();
        self.input = None;
        self.frame = None;
        self.resume(mode, self.active);
        true
    }

    fn visible(&self) -> bool {
        self.frame
            .as_ref()
            .is_some_and(|f| f.composing || f.methods || !f.candidates.is_empty())
    }

    pub fn composing(&self) -> bool {
        self.active && (self.broken || self.visible())
    }

    pub fn active(&self) -> bool {
        self.active
    }

    pub fn mode(&self) -> Option<(String, bool)> {
        self.frame.as_ref().map(|f| (f.mode.clone(), f.punctuation))
    }

    /// Recreate an idle editor without sending any of the user's input
    /// again. The next character must never fall through into a shell.
    pub fn resume(&mut self, mode: Option<(String, bool)>, active: bool) {
        self.active = active;
        let Some((code, punctuation)) = mode else {
            return;
        };
        let mut restore = || -> io::Result<()> {
            self.connect()?;
            let input = self.input.as_mut().unwrap();
            if let Some(mode) = shurufa_engine::native::Mode::from_code(&code) {
                if self.frame.as_ref().is_some_and(|f| f.mode != code) {
                    self.frame = Some(input.send(Event::Key {
                        key: key::SET_MODE + mode as u32,
                        mods: 0,
                    })?);
                }
            }
            if self
                .frame
                .as_ref()
                .is_some_and(|f| f.punctuation != punctuation)
            {
                self.frame = Some(input.send(Event::Key {
                    key: key::PUNCTUATION,
                    mods: 0,
                })?);
            }
            Ok(())
        };
        if restore().is_err() {
            self.lost();
        }
    }

    pub fn panel(&self, screen: &Screen, rows: usize, cols: usize) -> Option<Panel> {
        // A minimized pane may have room for neither a candidate nor a
        // separate row. SIGWINCH restores the panel and the current draft.
        if rows < 2 || cols < 6 {
            return None;
        }
        let theme = self.frame.as_ref().map(|f| &f.theme);
        if self.active && self.broken {
            return Some(screen.notice(
                "输入服务已断开   回车 重连   Esc 关闭输入法",
                "Input disconnected.  Enter: reconnect  Esc: turn off",
                theme,
                cols,
            ));
        }
        if let Some(frame) = self.frame.as_ref().filter(|_| self.composing()) {
            return Some(screen.choices(frame, cols, rows.saturating_sub(1).clamp(1, 12)));
        }
        match (&self.notice.as_ref()?.0, &self.frame) {
            (Notice::Text(native, ascii), _) => Some(screen.notice(native, ascii, theme, cols)),
            (Notice::Mode, Some(frame)) if self.active => Some(screen.switched(frame, cols)),
            (Notice::Mode, _) => Some(screen.notice("直通", "Direct", theme, cols)),
        }
    }

    fn connect(&mut self) -> io::Result<()> {
        let mut input = (self.open)()?;
        let mut frame = input.send(Event::Reset {})?;
        if self.learn {
            // Declined unless the service and the user's settings allow it.
            frame = input.send(Event::Privacy {
                level: Level::Profile,
            })?;
        }
        if frame.mode == "direct" {
            // The switch key already means "convert what I type".
            frame = input.send(Event::Key {
                key: key::TOGGLE,
                mods: 0,
            })?;
        }
        self.input = Some(input);
        self.frame = Some(frame);
        self.broken = false;
        self.moved = true;
        Ok(())
    }

    /// Send one event and deliver its text. `None` if the service is gone.
    fn send(&mut self, event: Event, child: &mut dyn Surroundings) -> io::Result<Option<bool>> {
        let Some(input) = self.input.as_mut() else {
            return Ok(None);
        };
        let Ok(frame) = input.send(event) else {
            self.lost();
            return Ok(None);
        };
        let handled = frame.handled;
        if !frame.commit.is_empty() {
            self.moved = false;
            let taken = child.commit(&frame.commit)?;
            if taken && self.learn {
                let revision = frame.revision;
                if input.send(Event::Ack { revision }).is_err() {
                    self.lost();
                    return Ok(None);
                }
            }
        }
        self.frame = Some(frame);
        Ok(Some(handled))
    }

    fn lost(&mut self) {
        self.input = None;
        self.frame = None;
        self.broken = true;
    }

    fn key(&mut self, code: u32, mods: u32, child: &mut dyn Surroundings) -> io::Result<bool> {
        Ok(self.send(Event::Key { key: code, mods }, child)? != Some(false))
    }

    fn toggle(&mut self, child: &mut dyn Surroundings) -> io::Result<()> {
        if self.active {
            if !self.broken {
                self.key(key::SWITCH_OUT, 0, child)?;
                // No draft or suggestion survives while keys pass through.
                self.send(Event::Reset {}, child)?;
            }
            self.active = false;
            self.broken = false;
            self.say(Notice::Mode, SWITCH);
            return Ok(());
        }
        // Reset doubles as a probe. An expired connection is replaced
        // before the first key of a new word.
        self.moved = true;
        let alive = self.input.is_some() && self.send(Event::Reset {}, child)?.is_some();
        if !alive && self.connect().is_err() {
            self.broken = false;
            self.say(
                Notice::Text("输入服务无法启动", "The input service could not start"),
                READ,
            );
            return Ok(());
        }
        self.active = true;
        self.say(Notice::Mode, SWITCH);
        Ok(())
    }

    /// True if the key belongs to the input method and not to the child.
    pub fn take(&mut self, token: &Token, child: &mut dyn Surroundings) -> io::Result<bool> {
        let taken = self.offer(token.kind, child)?;
        if !taken && token.kind != Kind::Report {
            self.moved = true;
        }
        Ok(taken)
    }

    fn offer(&mut self, kind: Kind, child: &mut dyn Surroundings) -> io::Result<bool> {
        if kind == Kind::Report {
            return Ok(false);
        }
        let was_secret = std::mem::take(&mut self.secret);
        let hidden = child.hidden();
        let toggle = kind == Kind::Toggle || kind == Kind::Alternate && !child.full_screen();
        if toggle && (!hidden || self.active) {
            self.toggle(child)?;
            return Ok(true);
        }
        self.notice = None;
        if !self.active {
            return Ok(false);
        }
        // Check before sending the first event of a word. Never replay an
        // event after transmission, or reconnect in the middle of a word.
        if !self.composing() {
            self.refresh();
        }
        if self.broken {
            match kind {
                Kind::Key(key::ESCAPE, _) | Kind::Control(3) => {
                    self.active = false;
                    self.broken = false;
                }
                Kind::Key(key::RETURN, _) => {
                    let _ = self.connect();
                }
                _ => {}
            }
            return Ok(true);
        }
        let open = self.visible();
        if !open {
            let (line, more) = child.before_cursor();
            if hidden || !more && !child.full_screen() && asks_for_secret(&line) {
                self.secret = true;
                if !was_secret {
                    self.say(
                        Notice::Text("密码输入 · 已直通", "Password: typing directly"),
                        SWITCH,
                    );
                }
                return Ok(false);
            }
            if self.moved && matches!(kind, Kind::Key(33..=126, _)) {
                self.moved = false;
                if let Some(input) = self.input.as_mut() {
                    // The host applies its own privacy rules to the hint.
                    if input.context(prose(&line)).is_err() {
                        self.lost();
                        return Ok(true);
                    }
                }
            }
        }
        let composing = self
            .frame
            .as_ref()
            .is_some_and(|f| f.composing || f.methods);
        match kind {
            Kind::Key(code, mods) => {
                if self.key(code, mods, child)? {
                    return Ok(true);
                }
                if code == key::BACKSPACE {
                    self.key(key::ENGLISH_ERASED_BY_CLIENT, 0, child)?;
                } else if open {
                    self.send(Event::Reset {}, child)?;
                }
                Ok(self.broken)
            }
            Kind::Control(c) if composing => {
                // The same chords as in the line editor, but only while a
                // word is open. Otherwise they belong to the shell.
                let code = match c {
                    3 | 21 => key::ESCAPE,  // Ctrl+C, Ctrl+U
                    1 => key::HOME,         // Ctrl+A
                    5 => key::END,          // Ctrl+E
                    7 => key::METHODS,      // Ctrl+G
                    14 => key::NEXT_MODE,   // Ctrl+N
                    16 => key::PUNCTUATION, // Ctrl+P
                    18 => key::RETURN,      // Ctrl+R, raw spelling
                    _ => return Ok(true),
                };
                self.key(code, 0, child)?;
                if matches!(c, 14 | 16) {
                    self.say(Notice::Mode, SWITCH);
                }
                Ok(true)
            }
            // Finish the word before a paste, a chord or composed text.
            _ => {
                if open {
                    self.key(key::FINISH, 0, child)?;
                    if !self.broken {
                        self.send(Event::Reset {}, child)?;
                    }
                }
                Ok(false)
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prompts_for_secrets() {
        for line in [
            "[sudo] password for me: ",
            "Enter passphrase for key '/home/me/.ssh/id':",
            "密码：",
            "me@host's password: ",
            "PIN: ",
            "[sudo] me 的密码：",
        ] {
            assert!(asks_for_secret(line), "{line}");
        }
        for line in [
            "$ ",
            "",
            "me@host:~$ echo password",
            "Shipping: ",
            "password: x",
        ] {
            assert!(!asks_for_secret(line), "{line}");
        }
    }

    #[test]
    fn a_shell_prompt_is_not_context() {
        assert_eq!(prose("me@host:~/src$ "), "");
        assert_eq!(prose("me@host:~/src$ 今天"), "今天");
        assert_eq!(prose("今天天气"), "今天天气");
        assert_eq!(prose("│ > 你好，"), "你好，");
    }
}
