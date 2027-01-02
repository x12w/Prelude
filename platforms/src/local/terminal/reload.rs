//! Replace only the TUI executable. The process group, PTY, child and
//! focus lock stay alive across exec. No shell command is ever restarted.
use super::{look::Probe, session::Session, tty};
use serde::{Deserialize, Serialize};
use std::{
    env,
    ffi::OsString,
    fs::{self, File},
    io::{self, Read, Seek, Write},
    os::{
        fd::{AsRawFd, FromRawFd, RawFd},
        unix::{fs::MetadataExt, process::CommandExt},
    },
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
    time::{Duration, Instant},
};

const SYSTEM: &str = "/etc/prelude/tui-runtime";
const LIMIT: u64 = 4 << 20;
const SEALS: i32 = libc::F_SEAL_WRITE | libc::F_SEAL_GROW | libc::F_SEAL_SHRINK | libc::F_SEAL_SEAL;

#[derive(Serialize, Deserialize)]
pub struct ScreenState {
    pub text: String,
    pub child_focus: bool,
    pub drawing: [bool; 2],
    pub shifted: bool,
}

#[derive(Serialize, Deserialize)]
pub struct Saved {
    pid: u32,
    pub child: i32,
    pub master: RawFd,
    pub focus: Option<(RawFd, Option<bool>, bool, bool)>,
    pub rows: u16,
    pub cols: u16,
    pub screen: ScreenState,
    pub active: bool,
    pub mode: Option<(String, bool)>,
    dark: Option<bool>,
    wide: bool,
    // Never copy struct padding into the handover.
    flags: [libc::tcflag_t; 4],
    cc: Vec<libc::cc_t>,
    line: libc::cc_t,
}

fn invalid() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        crate::settings::label(prelude_platform::display_language(), "终端会话交接数据无效"),
    )
}

fn inherited(fd: RawFd) -> bool {
    // SAFETY: F_GETFD queries a descriptor without accessing a buffer.
    fd >= 3 && unsafe { libc::fcntl(fd, libc::F_GETFD) == 0 }
}

fn child_terminal(master: RawFd, child: libc::pid_t) -> bool {
    // SAFETY: tcgetsid only queries the terminal session. The child
    // became its session leader in launch(), before exec.
    let sid = unsafe { libc::tcgetsid(master) };
    if sid >= 0 {
        return sid == child;
    }
    // A command can close its last slave or exit while exec is in flight.
    // Linux then clears the session ID even with output still queued.
    // Check that this is a PTY master and the child still belongs to us.
    // Leave the exit status for the relay, which must also restore the TTY.
    let mut number: libc::c_uint = 0;
    let mut status = std::mem::MaybeUninit::<libc::siginfo_t>::uninit();
    // SAFETY: both calls have writable output buffers of the required
    // types. The positive child PID is checked before calling this helper.
    unsafe {
        libc::ioctl(master, libc::TIOCGPTN, &mut number) == 0
            && libc::waitid(
                libc::P_PID,
                child as libc::id_t,
                status.as_mut_ptr(),
                libc::WEXITED | libc::WNOHANG | libc::WNOWAIT,
            ) == 0
    }
}

impl Saved {
    pub fn read(fd: RawFd) -> io::Result<Self> {
        // SAFETY: the only accepted input is an inherited sealed memfd,
        // not an arbitrary file, pipe or device. Take ownership once.
        let seals = unsafe { libc::fcntl(fd, libc::F_GET_SEALS) };
        if !inherited(fd) || seals < 0 || seals & SEALS != SEALS {
            return Err(invalid());
        }
        let file = unsafe { File::from_raw_fd(fd) };
        if file.metadata()?.len() > LIMIT {
            return Err(invalid());
        }
        let mut bytes = Vec::new();
        file.take(LIMIT).read_to_end(&mut bytes)?;
        let saved: Self = serde_json::from_slice(&bytes)?;
        if saved.pid != std::process::id()
            || saved.child <= 1
            || saved.cc.len() != libc::NCCS
            || saved.master == fd
            || !inherited(saved.master)
            || saved
                .focus
                .is_some_and(|(f, ..)| f == fd || f == saved.master || !inherited(f))
            || !child_terminal(saved.master, saved.child)
        {
            return Err(invalid());
        }
        Ok(saved)
    }

    pub fn restore(&self, raw: &mut tty::Raw) -> Probe {
        let t = &mut raw.0;
        [t.c_iflag, t.c_oflag, t.c_cflag, t.c_lflag] = self.flags;
        t.c_cc.copy_from_slice(&self.cc);
        t.c_line = self.line;
        Probe {
            dark: self.dark,
            wide: self.wide,
            ..Probe::default()
        }
    }

    fn seal(&self) -> io::Result<File> {
        // The screen repair buffer stays in this process. Do not store it
        // under HOME, pass it as an argument or leak it into the shell.
        let bytes = serde_json::to_vec(self)?;
        if bytes.len() as u64 > LIMIT {
            return Err(invalid());
        }
        // SAFETY: a constant NUL-terminated name. Own the new file on success.
        let fd = unsafe {
            libc::memfd_create(
                c"prelude-tui".as_ptr(),
                libc::MFD_ALLOW_SEALING | libc::MFD_CLOEXEC,
            )
        };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        let mut file = unsafe { File::from_raw_fd(fd) };
        file.write_all(&bytes)?;
        file.rewind()?;
        // SAFETY: the file is live, the last argument is a bit mask.
        if unsafe { libc::fcntl(fd, libc::F_ADD_SEALS, SEALS) } != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(file)
    }
}

/// One watcher per PTY. A switch to an incompatible or missing package is
/// harmless: the old PTY keeps serving the child.
pub struct Watch {
    path: PathBuf,
    installed: PathBuf,
    identity: (u64, u64),
    owner: u32,
    next: Instant,
    checking: Option<Checking>,
}

// Probe without blocking a single keystroke on the new executable. Mixed
// versions and rollbacks to versions without the protocol are expected.
struct Checking {
    child: Child,
    until: Instant,
    program: Program,
}

pub struct Program {
    file: File,
    exe: PathBuf,
}

pub struct Handoff<'a> {
    pub master: RawFd,
    pub child: libc::pid_t,
    pub original: &'a libc::termios,
    pub session: &'a Session,
    pub probe: &'a Probe,
    pub size: &'a libc::winsize,
    pub screen: ScreenState,
    pub reports: Option<&'a tty::Reports<io::Stdout>>,
}

// Do not pass the original command or potentially private arguments to
// either the compatibility probe or the replacement process.
fn options() -> impl Iterator<Item = OsString> {
    let mut args = env::args_os().skip(2).peekable();
    if args.peek().is_some_and(|a| a == "--resume-tui-v1") {
        args.next();
        args.next();
    }
    args.take_while(|a| a != "--")
}

impl Watch {
    pub fn new() -> Option<Self> {
        if env::args_os().nth(1)?.to_str()? != "tui" || env::var_os("PRELUDE_NO_RELOAD").is_some() {
            return None;
        }
        let exe = env::current_exe().ok()?;
        let path = if exe.starts_with("/nix/store") {
            let link = PathBuf::from(SYSTEM);
            if link.canonicalize().ok()? != exe {
                return None;
            }
            link
        } else {
            exe.clone()
        };
        let meta = fs::metadata("/proc/self/exe").ok()?;
        Some(Self {
            path,
            installed: exe,
            identity: (meta.dev(), meta.ino()),
            owner: meta.uid(),
            checking: None,
            next: Instant::now() + Duration::from_secs(2),
        })
    }

    pub fn check(&mut self, idle: bool) -> Option<Program> {
        if let Some(mut check) = self.checking.take() {
            match check.child.try_wait() {
                Ok(None) if Instant::now() < check.until => {
                    self.checking = Some(check);
                    return None;
                }
                Err(_) | Ok(None) => {
                    let _ = check.child.kill();
                    let _ = check.child.wait();
                    return None;
                }
                Ok(_) => {}
            }
            let reply = check.child.wait_with_output().ok()?;
            let meta = check.program.file.metadata().ok()?;
            let identity = (meta.dev(), meta.ino());
            if !reply.status.success() || reply.stdout != b"prelude-tui-v1\n" {
                self.identity = identity;
                self.installed = check.program.exe;
                return None;
            }
            let latest = self.path.metadata().ok()?;
            return (idle
                && identity == (latest.dev(), latest.ino())
                && self.path.canonicalize().ok()? == check.program.exe)
                .then_some(check.program);
        }
        if !idle || Instant::now() < self.next {
            return None;
        }
        self.next = Instant::now() + Duration::from_secs(2);
        let meta = self.path.metadata().ok()?;
        if !meta.is_file() || meta.uid() != self.owner || meta.mode() & 0o022 != 0 {
            return None;
        }
        let exe = self.path.canonicalize().ok()?;
        // Nix may deduplicate identical binaries across generations.
        // Their paths still select different data directories.
        if (self.identity == (meta.dev(), meta.ino()) && self.installed == exe)
            || exe.file_name()? != "prelude-local"
            || (self.path == Path::new(SYSTEM) && !exe.starts_with("/nix/store"))
        {
            return None;
        }
        // Pin the verified image across another simultaneous upgrade.
        let file = File::open(&exe).ok()?;
        let image = file.metadata().ok()?;
        if (meta.dev(), meta.ino()) != (image.dev(), image.ino())
            || image.uid() != self.owner
            || image.mode() & 0o6022 != 0
        {
            return None;
        }
        let program = Program { file, exe };
        let child = program
            .command()
            .arg("--tui-protocol")
            .args(options())
            .stdin(Stdio::null())
            .stderr(Stdio::null())
            .stdout(Stdio::piped())
            .spawn()
            .ok()?;
        self.checking = Some(Checking {
            child,
            program,
            until: Instant::now() + Duration::from_secs(2),
        });
        None
    }
}

impl Drop for Watch {
    fn drop(&mut self) {
        if let Some(mut check) = self.checking.take() {
            let _ = check.child.kill();
            let _ = check.child.wait();
        }
    }
}

impl Program {
    fn command(&self) -> Command {
        let mut cmd = Command::new(format!("/proc/self/fd/{}", self.file.as_raw_fd()));
        cmd.arg0(&self.exe);
        cmd
    }

    pub fn replace(self, handoff: Handoff<'_>) -> io::Result<()> {
        let Handoff {
            master,
            child,
            original,
            session,
            probe,
            size,
            screen,
            reports,
        } = handoff;
        // Duplicate only for exec. On any failure the duplicates close and
        // the original descriptors keep their close-on-exec flags.
        let inherit = |fd: RawFd| -> io::Result<File> {
            // SAFETY: F_DUPFD returns a new owned descriptor on success.
            let copy = unsafe { libc::fcntl(fd, libc::F_DUPFD, 3) };
            if copy < 0 {
                return Err(io::Error::last_os_error());
            }
            Ok(unsafe { File::from_raw_fd(copy) })
        };
        let master = inherit(master)?;
        let mut focus = reports.map(tty::Reports::checkpoint);
        let _lock = if let Some((fd, ..)) = &mut focus {
            let file = inherit(*fd)?;
            *fd = file.as_raw_fd();
            Some(file)
        } else {
            None
        };
        let header = Saved {
            pid: std::process::id(),
            master: master.as_raw_fd(),
            child,
            rows: size.ws_row,
            cols: size.ws_col,
            screen,
            focus,
            active: session.active(),
            mode: session.mode(),
            dark: probe.dark,
            wide: probe.wide,
            flags: [
                original.c_iflag,
                original.c_oflag,
                original.c_cflag,
                original.c_lflag,
            ],
            cc: original.c_cc.to_vec(),
            line: original.c_line,
        }
        .seal()?;
        let record = inherit(header.as_raw_fd())?;
        Err(self
            .command()
            .args(["tui", "--resume-tui-v1"])
            .arg(record.as_raw_fd().to_string())
            .args(options())
            .exec())
    }
}
