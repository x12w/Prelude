//! The child receives a normal controlling tty. While the input method is
//! off, bytes go to the child, never to the input engine.
use super::{
    display::Display,
    line::safe,
    look::{overdue, Probe},
    reload::{Handoff, Saved, Watch},
    session::{Session, Surroundings},
    tokens::{Kind, Tokens},
    tty, Screen,
};
use std::{
    collections::VecDeque,
    ffi::OsString,
    fs::File,
    io::{self, Read, Write},
    os::{
        fd::{AsRawFd, FromRawFd, RawFd},
        unix::process::{CommandExt, ExitStatusExt},
    },
    process::{Child, Command, ExitCode, ExitStatus, Stdio},
    time::{Duration, Instant},
};

fn launch(args: &[OsString], original: &libc::termios) -> io::Result<(File, Child)> {
    let (mut master, mut slave) = (-1, -1);
    let size = tty::size();
    // SAFETY: openpty creates two owned descriptors. Never request a path
    // into a caller-supplied buffer. The parent has no global tty changes.
    let (master, slave) = unsafe {
        if libc::openpty(
            &mut master,
            &mut slave,
            std::ptr::null_mut(),
            original,
            &size,
        ) != 0
        {
            return Err(io::Error::last_os_error());
        }
        (File::from_raw_fd(master), File::from_raw_fd(slave))
    };
    for fd in [master.as_raw_fd(), slave.as_raw_fd()] {
        // SAFETY: fcntl operates only on the two live descriptors above.
        if unsafe { libc::fcntl(fd, libc::F_SETFD, libc::FD_CLOEXEC) } < 0 {
            return Err(io::Error::last_os_error());
        }
    }
    let mut cmd = Command::new(&args[0]);
    if let Ok(tty) = std::fs::read_link(format!("/proc/self/fd/{}", slave.as_raw_fd())) {
        cmd.env("PRELUDE_TUI_TTY", tty);
    }
    cmd.args(&args[1..])
        .env(super::NESTED, "1")
        .env(
            "PRELUDE_TUI_RELOAD",
            if super::hot_reload() { "1" } else { "0" },
        )
        .stdin(Stdio::from(slave.try_clone()?))
        .stdout(Stdio::from(slave.try_clone()?))
        .stderr(Stdio::from(slave));
    // SAFETY: after fork perform only session and controlling-terminal
    // setup on the already duped stdin. No allocation or blocking locks.
    unsafe {
        cmd.pre_exec(|| {
            if libc::setsid() < 0 || libc::ioctl(0, libc::TIOCSCTTY, 0) < 0 {
                return Err(io::Error::last_os_error());
            }
            Ok(())
        });
    }
    Ok((master, cmd.spawn()?))
}

fn resize(fd: RawFd, size: &libc::winsize) -> io::Result<()> {
    // SAFETY: fd is the child PTY master and size is initialized.
    if unsafe { libc::ioctl(fd, libc::TIOCSWINSZ, size) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

// The child of this process remains our child after exec, but Rust's
// Command handle cannot be reconstructed from a PID. Always reap by
// exact child PID, never by process group or executable name.
struct Shell {
    pid: libc::pid_t,
    status: Option<ExitStatus>,
}

impl Shell {
    fn wait(&mut self, blocking: bool) -> io::Result<Option<ExitStatus>> {
        while self.status.is_none() {
            let mut status = 0;
            // SAFETY: pid is positive, status is writable. A non-child
            // fails with ECHILD, in which case we never send a signal.
            let rc = unsafe {
                libc::waitpid(
                    self.pid,
                    &mut status,
                    if blocking { 0 } else { libc::WNOHANG },
                )
            };
            if rc == 0 {
                break;
            }
            if rc > 0 {
                self.status = Some(ExitStatus::from_raw(status));
            } else {
                let e = io::Error::last_os_error();
                if e.kind() != io::ErrorKind::Interrupted {
                    return Err(e);
                }
            }
        }
        Ok(self.status)
    }

    fn try_wait(&mut self) -> io::Result<Option<ExitStatus>> {
        self.wait(false)
    }
}

/// The child side of the pseudoterminal and its screen.
struct Window<'a> {
    master: &'a File,
    outgoing: VecDeque<u8>,
    display: Display<io::StdoutLock<'static>>,
}

impl Window<'_> {
    fn sync_size(&mut self, size: &mut libc::winsize) -> io::Result<bool> {
        if !tty::resized() {
            return Ok(false);
        }
        *size = tty::size();
        resize(self.master.as_raw_fd(), size)?;
        self.display.resize(size.ws_row, size.ws_col)?;
        Ok(true)
    }

    /// Returns when the queue is empty or the child stops reading.
    fn flush(&mut self) -> io::Result<()> {
        while !self.outgoing.is_empty() {
            match self.master.write(self.outgoing.as_slices().0) {
                Ok(n) => {
                    self.outgoing.drain(..n);
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
                Err(e) => return Err(e),
            }
        }
        Ok(())
    }
}

impl Surroundings for Window<'_> {
    fn hidden(&self) -> bool {
        // Respect password-style canonical no-echo prompts. Raw editors
        // disable echo routinely, and draw the text themselves.
        !tty::attributes(self.master.as_raw_fd())
            .is_ok_and(|t| t.c_lflag & libc::ECHO != 0 || t.c_lflag & libc::ICANON == 0)
    }
    fn full_screen(&self) -> bool {
        self.display.full_screen()
    }
    fn before_cursor(&self) -> (String, bool) {
        self.display.before_cursor()
    }
    fn commit(&mut self, text: &str) -> io::Result<bool> {
        self.outgoing.extend(
            text.chars()
                .filter(|&c| safe(c))
                .collect::<String>()
                .bytes(),
        );
        self.flush()?;
        Ok(self.outgoing.is_empty())
    }
}

/// An Esc key and the start of a sequence look the same for this long.
const ESCAPE: Duration = Duration::from_millis(25);
/// Redraw the panel at least this often while the child keeps printing.
const REDRAW: Duration = Duration::from_millis(40);
/// A slow connection may answer our own questions only after the start.
const LATE: Duration = Duration::from_secs(3);

fn relay(
    master: &File,
    child: &mut Shell,
    session: &mut Session,
    screen: &mut Screen,
    probe: &Probe,
    original: &libc::termios,
    saved: Option<Saved>,
) -> io::Result<()> {
    let fd = master.as_raw_fd();
    // SAFETY: keep the parent responsive even if the child stops reading.
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
    if flags < 0 || unsafe { libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) } < 0 {
        return Err(io::Error::last_os_error());
    }
    let mut size = tty::size();
    let (mut reports, display) = if let Some(saved) = saved {
        let reports = saved.focus.and_then(|(lock, previous, visible, claimed)| {
            // SAFETY: validated by Saved::read. Keep the OFD lock across
            // the handoff until the new owner's lock has been acquired.
            let _previous = unsafe { File::from_raw_fd(lock) };
            tty::Reports::resume(io::stdout(), previous, visible, claimed)
        });
        let mut display =
            Display::resume(io::stdout().lock(), saved.rows, saved.cols, &saved.screen);
        resize(fd, &size)?;
        display.resize(size.ws_row, size.ws_col)?;
        session.resume(saved.mode, saved.active);
        (reports, display)
    } else {
        (
            tty::Reports::listen(io::stdout())?,
            Display::new(io::stdout().lock(), size.ws_row, size.ws_col)?,
        )
    };
    let mut version = Watch::new();
    let mut window = Window {
        master,
        outgoing: VecDeque::new(),
        display,
    };
    window.display.track_focus = reports.is_some();
    let mut tokens = Tokens::default();
    tokens.extend(&probe.typed);
    let mut late = probe.late.clone();
    let started = Instant::now();
    let mut expires = started;
    let mut buffer = [0; 16384];
    let mut dirty = true;
    let mut drawn = Instant::now();
    while tty::stopped() == 0 {
        dirty |= window.sync_size(&mut size)?;
        dirty |= session.tick();
        let foreground = reports.as_mut().is_none_or(|r| r.foreground(&mut dirty));
        if dirty {
            screen.refresh();
            let panel = if foreground {
                session.panel(screen, size.ws_row.into(), size.ws_col.into())
            } else {
                None
            };
            window.display.show(panel)?;
            dirty = false;
            drawn = Instant::now();
        }
        let read_more = window.outgoing.is_empty();
        if let Some(watch) = &mut version {
            let idle = read_more
                && tokens.idle()
                && !session.composing()
                && started.elapsed() >= LATE
                && window.display.idle();
            if let Some(program) = watch.check(idle) {
                let _ = program.replace(Handoff {
                    master: fd,
                    child: child.pid,
                    original,
                    session,
                    probe,
                    size: &size,
                    screen: window.display.checkpoint(),
                    reports: reports.as_ref(),
                });
            }
        }
        let mut fds = [
            libc::pollfd {
                fd: if read_more { 0 } else { -1 },
                events: libc::POLLIN,
                revents: 0,
            },
            libc::pollfd {
                fd,
                events: libc::POLLIN | if read_more { 0 } else { libc::POLLOUT },
                revents: 0,
            },
        ];
        let mut wait = Duration::from_millis(500);
        if reports.as_ref().is_some_and(tty::Reports::watching) {
            wait = super::attachment::CHECK;
        }
        if tokens.waiting() && read_more {
            wait = wait.min(expires.saturating_duration_since(Instant::now()));
        }
        if window.display.pending() {
            wait = wait.min(Duration::from_millis(2));
        }
        let notice = session.expires();
        if let Some(left) = notice {
            wait = wait.min(left + Duration::from_millis(1));
        }
        tty::poll(&mut fds, wait.as_millis() as i32)?;
        let output = fds[1].revents & libc::POLLIN != 0;
        if output {
            match (&mut &*master).read(&mut buffer) {
                Ok(0) => break,
                Ok(n) => window.display.child(&buffer[..n])?,
                Err(e) if e.raw_os_error() == Some(libc::EIO) => break,
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => {}
                Err(e) => return Err(e),
            }
        } else if fds[1].revents & (libc::POLLHUP | libc::POLLERR) != 0
            || child.try_wait()?.is_some()
        {
            break;
        }
        if window.display.pending() && (!output || drawn.elapsed() >= REDRAW) {
            window.display.redraw()?;
            drawn = Instant::now();
        }
        if fds[1].revents & libc::POLLOUT != 0 {
            window.flush()?;
        }
        let input = fds[0].revents & libc::POLLIN != 0;
        if input {
            let n = tty::read(&mut buffer)?;
            if n == 0 {
                break;
            }
            // SIGWINCH can arrive while drawing or together with POLLIN.
            // The child may query its size immediately on receiving this key.
            dirty |= window.sync_size(&mut size)?;
            tokens.extend(&buffer[..n]);
            expires = Instant::now() + ESCAPE;
        } else if fds[0].revents != 0 {
            break;
        }
        if !read_more {
            continue;
        }
        // A focus report can be split even immediately after its Esc.
        let flush = Instant::now() >= expires;
        while let Some(token) = tokens.next(flush) {
            if !window.display.child_queried()
                && started.elapsed() < LATE
                && overdue(&mut late, &token.raw)
            {
                continue;
            }
            if token.kind == Kind::Report
                && reports.as_mut().is_some_and(|reports| {
                    tty::FocusReport::parse(&token.raw)
                        .is_some_and(|report| reports.consume(report, window.display.child_focus()))
                })
            {
                continue;
            }
            if session.take(&token, &mut window)? {
                dirty = true;
            } else {
                // The first passthrough key dismisses a notice and cancels
                // its timer. Uncover it before the child echoes that key,
                // otherwise Display will keep repainting it at every cursor.
                dirty |= session.active() || (notice.is_some() && token.kind != Kind::Report);
                window.outgoing.extend(token.raw);
            }
        }
        if reports.is_none() && !session.active() {
            if let Some(token) = tokens.escape_only() {
                window.outgoing.extend(token.raw);
            }
        }
        window.flush()?;
    }
    Ok(())
}

pub fn run(
    args: &[OsString],
    original: &libc::termios,
    session: &mut Session,
    screen: &mut Screen,
    probe: &Probe,
    saved: Option<Saved>,
) -> io::Result<ExitCode> {
    let (master, pid) = if let Some(saved) = &saved {
        // SAFETY: inherited PTY from this process, validated before use.
        let master = unsafe { File::from_raw_fd(saved.master) };
        if unsafe { libc::fcntl(saved.master, libc::F_SETFD, libc::FD_CLOEXEC) } < 0 {
            return Err(io::Error::last_os_error());
        }
        (master, saved.child)
    } else {
        let (master, child) = launch(args, original)?;
        (master, child.id() as libc::pid_t)
    };
    let mut child = Shell { pid, status: None };
    let result = relay(&master, &mut child, session, screen, probe, original, saved);
    // A short-lived program can close its last slave descriptor just
    // before returning. Do not race its normal exit with a master HUP
    // (status 129 would also abort an outer shell running with set -e).
    if result.is_ok() && tty::stopped() == 0 {
        for _ in 0..10 {
            if child.try_wait()?.is_some() {
                break;
            }
            std::thread::sleep(Duration::from_millis(2));
        }
    }
    drop(master);
    // Closing the master hangs up the child session. Reap it also on a
    // lost outer terminal or a failed PTY operation.
    for _ in 0..40 {
        if child.try_wait()?.is_some() {
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    if child.try_wait()?.is_none() {
        // SAFETY: the single reaper confirmed our child is still alive.
        unsafe {
            libc::kill(child.pid, libc::SIGKILL);
        }
    }
    let status = child.wait(true)?.expect("blocking wait returned a child");
    result?;
    Ok(ExitCode::from(
        status
            .code()
            .unwrap_or_else(|| 128 + status.signal().unwrap_or(1)) as u8,
    ))
}
