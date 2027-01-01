//! Linux terminal ownership and restoration. All writes for the UI go to
//! stderr. The command's stdout remains a pipe of committed UTF-8 text.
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

impl Raw {
    pub fn enter(pty: bool) -> io::Result<Self> {
        if !io::stdin().is_terminal()
            || !io::stderr().is_terminal()
            || (pty && !io::stdout().is_terminal())
        {
            return Err(io::Error::other(
                "tui needs a terminal on stdin and stderr (and stdout for a child)",
            ));
        }
        if std::env::var("TERM").as_deref() == Ok("dumb") {
            return Err(io::Error::other(
                "tui needs cursor movement. Use stdio for a plain stream",
            ));
        }
        let original = attributes(0)?;
        let mut raw = original;
        // SAFETY: this one-shot CLI changes only its own foreground tty.
        // Handlers perform atomic stores. Drop runs on all normal exits.
        unsafe {
            let group = libc::tcgetpgrp(0);
            if group >= 0 && group != libc::getpgrp() {
                return Err(io::Error::other("tui must run in the foreground"));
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
