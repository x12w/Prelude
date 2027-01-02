//! Linux terminal ownership and restoration. All writes for the UI go to
//! stderr. The command's stdout remains a pipe of committed UTF-8 text.
use super::attachment::Attachment;
use std::{
    io::{self, IsTerminal, Write},
    mem::MaybeUninit,
    os::fd::RawFd,
    sync::atomic::{AtomicBool, AtomicI32, Ordering},
};

static STOP: AtomicI32 = AtomicI32::new(0);
static RESIZED: AtomicBool = AtomicBool::new(false);

extern "C" fn notify(sig: libc::c_int) {
    if sig == libc::SIGWINCH {
        RESIZED.store(true, Ordering::Relaxed);
    } else {
        STOP.store(sig, Ordering::Relaxed);
    }
}

pub fn stopped() -> i32 {
    STOP.load(Ordering::Relaxed)
}
pub fn resized() -> bool {
    RESIZED.swap(false, Ordering::Relaxed)
}

pub fn attributes(fd: RawFd) -> io::Result<libc::termios> {
    let mut attr = MaybeUninit::uninit();
    // SAFETY: the descriptor is borrowed, and tcgetattr initializes the
    // complete record on success.
    unsafe {
        if libc::tcgetattr(fd, attr.as_mut_ptr()) != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(attr.assume_init())
    }
}

pub fn size() -> libc::winsize {
    let mut size = libc::winsize {
        ws_row: 0,
        ws_col: 0,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    // SAFETY: the winsize record is valid even if the terminal lacks the ioctl.
    unsafe {
        libc::ioctl(0, libc::TIOCGWINSZ, &mut size);
    }
    if size.ws_row == 0 {
        size.ws_row = 24;
    }
    if size.ws_col == 0 {
        size.ws_col = 80;
    }
    size
}

pub struct Raw(pub libc::termios);

pub fn identity() -> Option<String> {
    let link = std::fs::read_link("/proc/self/fd/0").ok()?;
    link.starts_with("/dev/pts")
        .then(|| link.to_string_lossy().into_owned())
}

pub const FOCUS_ON: &[u8] = b"\x1b[?1004h";
const FOCUS_OFF: &[u8] = b"\x1b[?1004l";

pub enum FocusReport {
    Change(bool),
    Previous(bool),
}

impl FocusReport {
    pub fn parse(bytes: &[u8]) -> Option<Self> {
        match bytes {
            b"\x1b[I" => Some(Self::Change(true)),
            b"\x1b[O" => Some(Self::Change(false)),
            b"\x1b[?1004;1$y" | b"\x1b[?1004;3$y" => Some(Self::Previous(true)),
            b"\x1b[?1004;0$y" | b"\x1b[?1004;2$y" | b"\x1b[?1004;4$y" => {
                Some(Self::Previous(false))
            }
            _ => None,
        }
    }
}

/// Keep the PTY's input mode independent of the desktop's current mode.
/// On a real console, SSH or an unrecognised display there is no local
/// request to make. The child still owns any reports it subscribed to.
pub struct Reports<W: Write> {
    focus: prelude_platform::terminal_focus::Focus,
    zellij: bool,
    attached: Option<Attachment>,
    previous: Option<bool>,
    visible: bool,
    claimed: bool,
    changed: bool,
    out: W,
}

impl<W: Write> Reports<W> {
    pub fn checkpoint(&self) -> (RawFd, Option<bool>, bool, bool) {
        (
            self.focus.descriptor(),
            self.previous,
            self.visible,
            self.claimed,
        )
    }

    pub fn resume(out: W, previous: Option<bool>, visible: bool, claimed: bool) -> Option<Self> {
        let mut reports = Self {
            focus: prelude_platform::terminal_focus::Focus::for_display()?,
            zellij: std::env::var_os("ZELLIJ_PANE_ID").is_some()
                && std::env::var_os("TMUX").is_none(),
            attached: None,
            previous,
            visible,
            claimed: false,
            changed: false,
            out,
        };
        if claimed {
            reports.update(true);
        }
        Some(reports)
    }

    pub fn listen(mut out: W) -> io::Result<Option<Self>> {
        let set = |name| std::env::var_os(name).is_some_and(|s| !s.is_empty());
        let term = std::env::var("TERM").unwrap_or_default();
        if term == "linux" || set("SSH_TTY") || set("SSH_CONNECTION") || set("SSH_CLIENT") {
            return Ok(None);
        }
        let Some(focus) = prelude_platform::terminal_focus::Focus::for_display() else {
            return Ok(None);
        };
        let zellij = set("ZELLIJ_PANE_ID") && !set("TMUX");
        // Ask before enabling, so an outer shell that had subscribed
        // continues to receive its own reports when we leave.
        out.write_all(b"\x1b[?1004$p")?;
        out.write_all(FOCUS_ON)?;
        out.flush()?;
        let mut reports = Self {
            focus,
            zellij,
            attached: None,
            previous: None,
            visible: true,
            claimed: false,
            changed: false,
            out,
        };
        // These emulators report subsequent changes but need not send
        // the initial FocusIn. Raw::enter checked the foreground group.
        // Other emulators must positively report focus first.
        let active = if set("TMUX") {
            super::attachment::tmux_focused().unwrap_or(false)
        } else {
            set("KONSOLE_VERSION")
                || set("KONSOLE_DBUS_SESSION")
                || zellij
                || set("KITTY_WINDOW_ID")
                || term == "xterm-kitty"
        };
        if active {
            reports.update(true);
        }
        Ok(Some(reports))
    }

    /// A later reply belongs to a child that issued its own query.
    pub fn consume(&mut self, report: FocusReport, forward: bool) -> bool {
        match report {
            FocusReport::Previous(on) if self.previous.is_none() => {
                self.previous = Some(on);
                true
            }
            FocusReport::Previous(_) => false,
            FocusReport::Change(focused) => {
                self.update(focused);
                !forward
            }
        }
    }

    fn update(&mut self, focused: bool) {
        if !focused {
            self.attached = None;
        } else if self.zellij && self.attached.is_none() {
            self.attached = Attachment::current();
        }
        let claim = focused && !self.detached();
        self.claimed = claim;
        self.focus.set(claim);
        self.changed |= self.visible != claim;
        self.visible = claim;
    }

    fn detached(&mut self) -> bool {
        self.attached.as_mut().is_some_and(|a| !a.attached())
    }

    // A pane can remain visible while the user types in another pane
    // of the same window. Erase the panel, never the composition.
    pub fn foreground(&mut self, dirty: &mut bool) -> bool {
        if self.detached() {
            self.update(false);
        }
        *dirty |= std::mem::take(&mut self.changed);
        self.visible
    }

    pub fn watching(&self) -> bool {
        self.attached.is_some()
    }
}

impl<W: Write> Drop for Reports<W> {
    fn drop(&mut self) {
        self.focus.set(false);
        let _ = self.out.write_all(if self.previous == Some(true) {
            FOCUS_ON
        } else {
            FOCUS_OFF
        });
        let _ = self.out.flush();
    }
}

impl Raw {
    pub fn enter(pty: bool) -> io::Result<Self> {
        let error = |key: &'static str| {
            io::Error::other(crate::settings::label(
                prelude_platform::display_language(),
                key,
            ))
        };
        if !io::stdin().is_terminal()
            || !io::stderr().is_terminal()
            || (pty && !io::stdout().is_terminal())
        {
            return Err(error("请在前台交互终端中运行 TUI"));
        }
        if std::env::var("TERM").as_deref() == Ok("dumb") {
            return Err(error("终端不支持光标移动，纯文本流请用 prelude stdio"));
        }
        let original = attributes(0)?;
        let mut raw = original;
        // SAFETY: this one-shot CLI changes only its own foreground tty.
        // Handlers perform atomic stores. Drop runs on all normal exits.
        unsafe {
            let group = libc::tcgetpgrp(0);
            if group >= 0 && group != libc::getpgrp() {
                return Err(error("请在前台交互终端中运行 TUI"));
            }
            for sig in [
                libc::SIGTERM,
                libc::SIGHUP,
                libc::SIGINT,
                libc::SIGQUIT,
                libc::SIGTSTP,
                libc::SIGWINCH,
            ] {
                if libc::signal(sig, notify as *const () as libc::sighandler_t) == libc::SIG_ERR {
                    return Err(io::Error::last_os_error());
                }
            }
            libc::cfmakeraw(&mut raw);
            if libc::tcsetattr(0, libc::TCSANOW, &raw) != 0 {
                return Err(io::Error::last_os_error());
            }
        }
        Ok(Self(original))
    }
}

impl Drop for Raw {
    fn drop(&mut self) {
        // SAFETY: original came from tcgetattr on this descriptor.
        while unsafe { libc::tcsetattr(0, libc::TCSANOW, &self.0) } < 0
            && io::Error::last_os_error().kind() == io::ErrorKind::Interrupted
        {}
    }
}

pub fn poll(fds: &mut [libc::pollfd], millis: i32) -> io::Result<()> {
    // SAFETY: the pointer spans precisely the number of supplied entries.
    let n = unsafe { libc::poll(fds.as_mut_ptr(), fds.len() as libc::nfds_t, millis) };
    if n < 0 {
        let e = io::Error::last_os_error();
        if e.kind() != io::ErrorKind::Interrupted {
            return Err(e);
        }
        for fd in fds {
            fd.revents = 0;
        }
    }
    Ok(())
}

pub fn read(buf: &mut [u8]) -> io::Result<usize> {
    // Do not let a buffered read hide future bytes from poll.
    // SAFETY: buf has capacity for exactly the supplied length.
    let n = unsafe { libc::read(0, buf.as_mut_ptr().cast(), buf.len()) };
    if n < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(n as usize)
}

pub struct Panel {
    alternate: bool,
    paste: bool,
    height: usize,
}

impl Panel {
    pub fn open() -> io::Result<Self> {
        let alternate = std::env::var("TERM").as_deref() != Ok("linux");
        let panel = Self {
            alternate,
            paste: alternate,
            height: 0,
        };
        let mut out = io::stderr().lock();
        if alternate {
            out.write_all(b"\x1b[?1049h")?;
        }
        if panel.paste {
            out.write_all(b"\x1b[?2004h")?;
        }
        out.write_all(b"\x1b[?25l")?;
        Ok(panel)
    }

    pub fn paint(&mut self, rows: Vec<String>, capacity: usize) -> io::Result<()> {
        self.height = self.height.min(capacity);
        let mut out = io::stderr().lock();
        if self.alternate {
            out.write_all(b"\x1b[H")?;
        } else if self.height != 0 {
            write!(out, "\x1b[{}A", self.height)?;
        }
        self.height = self.height.max(rows.len());
        for i in 0..self.height {
            let row = rows.get(i).map_or("", String::as_str);
            write!(out, "\r\x1b[K {row}\r\n")?;
        }
        out.flush()
    }
}

impl Drop for Panel {
    fn drop(&mut self) {
        let mut out = io::stderr().lock();
        if self.paste {
            let _ = out.write_all(b"\x1b[?2004l");
        }
        if self.alternate {
            let _ = out.write_all(b"\x1b[0m\x1b[?1049l");
        } else if self.height != 0 {
            let _ = write!(out, "\x1b[{}A\r", self.height);
            for _ in 0..self.height {
                let _ = out.write_all(b"\x1b[K\x1b[B");
            }
            let _ = write!(out, "\x1b[{}A", self.height);
        }
        let _ = out.write_all(b"\x1b[?25h");
    }
}
