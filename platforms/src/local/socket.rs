//! Private, per-user transport. One connection is one input context.
//! No dependency on a display, user bus, systemd, root, or device nodes.
use super::{
    protocol::{self, Event, Frame, Input},
    Host,
};
#[cfg(target_os = "linux")]
use serde_json::json;
use std::{
    fs::{self, DirBuilder, File, OpenOptions, Permissions},
    io::{self, BufReader, Read},
    os::unix::{
        fs::{DirBuilderExt, FileTypeExt, MetadataExt, OpenOptionsExt, PermissionsExt},
        net::{UnixListener, UnixStream},
    },
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    thread,
    time::{Duration, Instant},
};

const LIMIT: usize = 128;
static STOP: AtomicBool = AtomicBool::new(false);

extern "C" fn stop(_: libc::c_int) {
    STOP.store(true, Ordering::Relaxed);
}

fn uid() -> u32 {
    // SAFETY: geteuid has no preconditions.
    unsafe { libc::geteuid() }
}

fn denied() -> io::Error {
    io::Error::new(
        io::ErrorKind::PermissionDenied,
        "need an owned private directory (0700) and socket (0600)",
    )
}

fn private_dir(path: &Path) -> io::Result<()> {
    let meta = fs::symlink_metadata(path)?;
    if !path.is_absolute() || !meta.is_dir() || meta.uid() != uid() || meta.mode() & 0o077 != 0 {
        return Err(denied());
    }
    Ok(())
}

pub fn path(explicit: Option<PathBuf>, create: bool) -> io::Result<PathBuf> {
    if let Some(p) = explicit.or_else(|| std::env::var_os("PRELUDE_SOCKET").map(Into::into)) {
        private_dir(p.parent().ok_or_else(denied)?)?;
        return Ok(p);
    }
    let root = std::env::var_os("XDG_RUNTIME_DIR")
        .map(PathBuf::from)
        .ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::NotFound,
                "set XDG_RUNTIME_DIR or specify --socket in a private directory",
            )
        })?;
    private_dir(&root)?;
    let dir = root.join("prelude");
    if create {
        if let Err(e) = DirBuilder::new().mode(0o700).create(&dir) {
            if e.kind() != io::ErrorKind::AlreadyExists {
                return Err(e);
            }
        }
    }
    private_dir(&dir)?;
    Ok(dir.join("input-v1.sock"))
}

fn socket_id(path: &Path) -> io::Result<(u64, u64)> {
    let meta = fs::symlink_metadata(path)?;
    if !meta.file_type().is_socket()
        || meta.uid() != uid()
        || meta.mode() & 0o077 != 0
        || meta.nlink() != 1
    {
        return Err(denied());
    }
    Ok((meta.dev(), meta.ino()))
}

#[cfg(any(target_os = "linux", target_os = "android"))]
pub(super) fn same_user(peer: &UnixStream) -> bool {
    use std::os::fd::AsRawFd;
    let mut cred = std::mem::MaybeUninit::<libc::ucred>::uninit();
    let size = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    let mut len = size;
    // SAFETY: the borrowed socket is live. Read the entire record only on success.
    unsafe {
        libc::getsockopt(
            peer.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            cred.as_mut_ptr().cast(),
            &mut len,
        ) == 0
            && len == size
            && cred.assume_init().uid == uid()
    }
}

#[cfg(any(
    target_os = "macos",
    target_os = "ios",
    target_os = "freebsd",
    target_os = "openbsd",
    target_os = "netbsd",
    target_os = "dragonfly"
))]
fn same_user(peer: &UnixStream) -> bool {
    use std::os::fd::AsRawFd;
    let (mut user, mut group) = (0, 0);
    // SAFETY: getpeereid writes to two live uid/gid slots.
    unsafe { libc::getpeereid(peer.as_raw_fd(), &mut user, &mut group) == 0 && user == uid() }
}

#[cfg(not(any(
    target_os = "linux",
    target_os = "android",
    target_os = "macos",
    target_os = "ios",
    target_os = "freebsd",
    target_os = "openbsd",
    target_os = "netbsd",
    target_os = "dragonfly"
)))]
fn same_user(_: &UnixStream) -> bool {
    // Stdio stays available on Unix variants without a peer credential API.
    false
}

// A full accept queue can block even before SO_RCVTIMEO applies. Never
// stall a Linux editor waiting for room in another process's queue.
#[cfg(target_os = "linux")]
fn dial(path: &Path) -> io::Result<UnixStream> {
    use std::os::{fd::FromRawFd, unix::ffi::OsStrExt};
    let bytes = path.as_os_str().as_bytes();
    // SAFETY: sockaddr_un consists of integer fields with no invalid bit patterns.
    let mut addr: libc::sockaddr_un = unsafe { std::mem::zeroed() };
    if bytes.is_empty() || bytes.contains(&0) || bytes.len() >= addr.sun_path.len() {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    addr.sun_family = libc::AF_UNIX as _;
    for (dst, &byte) in addr.sun_path.iter_mut().zip(bytes) {
        *dst = byte as _;
    }
    let size = std::mem::offset_of!(libc::sockaddr_un, sun_path) + bytes.len() + 1;
    // SAFETY: acquire sole ownership before any fallible operation. The
    // validated NUL-terminated address is live for the entire connect.
    let stream = unsafe {
        let fd = libc::socket(
            libc::AF_UNIX,
            libc::SOCK_STREAM | libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK,
            0,
        );
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        let stream = UnixStream::from_raw_fd(fd);
        if libc::connect(fd, std::ptr::from_ref(&addr).cast(), size as _) != 0 {
            return Err(io::Error::last_os_error());
        }
        stream
    };
    stream.set_nonblocking(false)?;
    Ok(stream)
}

#[cfg(not(target_os = "linux"))]
fn dial(path: &Path) -> io::Result<UnixStream> {
    UnixStream::connect(path)
}

pub(super) struct Remote {
    pub(super) stream: UnixStream,
    #[cfg(target_os = "linux")]
    endpoint: (PathBuf, (u64, u64)),
    timeout: Duration,
    /// Set after a version 2 greeting, whether or not learning is allowed.
    second: bool,
    /// Greeted as a desktop frontend, see protocol::Control::Hello.
    #[cfg(target_os = "linux")]
    desktop: bool,
    #[cfg(target_os = "linux")]
    seat: bool,
}

impl Remote {
    fn reply(&self) -> BufReader<Reply<'_>> {
        BufReader::new(Reply {
            stream: &self.stream,
            deadline: Instant::now() + self.timeout,
        })
    }

    /// An older service rejects the greeting and keeps the connection.
    #[cfg(target_os = "linux")]
    fn greet(&mut self) -> io::Result<()> {
        let hello = protocol::greet(&mut self.reply(), &mut &self.stream)?;
        self.second = hello.is_some();
        self.seat = hello.unwrap_or(false);
        Ok(())
    }
}

#[cfg(target_os = "linux")]
impl Remote {
    /// Probe only when starting a fresh edit. A server that expired an idle
    /// connection must not cost the editor its first keystroke. Never retry
    /// a request after starting to transmit it.
    pub(super) fn disconnected(&self) -> bool {
        use std::os::fd::AsRawFd;
        let mut fd = libc::pollfd {
            fd: self.stream.as_raw_fd(),
            events: libc::POLLRDHUP,
            revents: 0,
        };
        // SAFETY: the single socket remains borrowed for this nonblocking poll.
        unsafe { libc::poll(&mut fd, 1, 0) > 0 && fd.revents != 0 }
    }

    pub(super) fn join_seat(&mut self, dark: Option<bool>) -> io::Result<()> {
        if self.seat {
            protocol::join_seat(dark, &mut self.reply(), &mut &self.stream)?;
        }
        Ok(())
    }

    /// Offer pasted text for selection. Ask first whether the user's settings
    /// allow it, so that `read` never touches the clipboard otherwise.
    pub(super) fn clipboard(
        &mut self,
        read: impl FnOnce() -> Option<String>,
    ) -> io::Result<Option<Frame>> {
        if !self.second {
            return Ok(None);
        }
        protocol::greet_desktop(&mut self.reply(), &mut &self.stream)?;
        self.desktop = true;
        let view = json!({"op": "view"});
        let (_, state) = protocol::ask(view, &mut self.reply(), &mut &self.stream)?;
        let Some(text) = state.paste.then(read).flatten() else {
            return Ok(None);
        };
        let paste = json!({"op": "clipboard", "text": text});
        let (frame, _) = protocol::ask(paste, &mut self.reply(), &mut &self.stream)?;
        Ok(Some(frame))
    }
}

struct Reply<'a> {
    stream: &'a UnixStream,
    deadline: Instant,
}

impl Read for Reply<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        // Apply one deadline to the entire frame, including fragmented reads.
        let left = self.deadline.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return Err(io::ErrorKind::TimedOut.into());
        }
        self.stream.set_read_timeout(Some(left))?;
        self.stream.read(buf)
    }
}

impl Input for Remote {
    #[cfg(target_os = "linux")]
    fn replaced(&self) -> bool {
        socket_id(&self.endpoint.0).is_ok_and(|id| id != self.endpoint.1 || self.disconnected())
    }

    fn send(&mut self, event: Event) -> io::Result<Frame> {
        // Pasted text may have several lines, which the shared protocol refuses.
        #[cfg(target_os = "linux")]
        if self.desktop {
            let op = serde_json::to_value(event)?;
            return Ok(protocol::ask(op, &mut self.reply(), &mut &self.stream)?.0);
        }
        protocol::exchange(event, self.reply(), &self.stream)
    }

    fn context(&mut self, before: &str) -> io::Result<()> {
        if self.second {
            protocol::describe(before, &mut self.reply(), &mut &self.stream)?;
        }
        Ok(())
    }
}

pub fn connect(path: &Path) -> io::Result<Box<dyn Input>> {
    Ok(Box::new(connect_timeout(path, Duration::from_secs(4))?))
}

/// The connection of a resident client. With `start`, launch the shared service
/// of this user when none is running. It outlives the terminal, and exits
/// by itself once nobody has used it for a while.
#[cfg(target_os = "linux")]
pub fn attach(path: &Path, start: bool) -> io::Result<Box<dyn Input>> {
    Ok(Box::new(resident(
        path,
        start.then_some(Duration::from_secs(8)),
        Duration::from_secs(4),
    )?))
}

/// `start` is how long to wait for a service that is not running yet. With
/// zero it is only started, for a caller that must not block and will retry.
#[cfg(target_os = "linux")]
pub(super) fn resident(
    path: &Path,
    start: Option<Duration>,
    timeout: Duration,
) -> io::Result<Remote> {
    let mut remote = match connect_timeout(path, timeout) {
        Err(e)
            if start.is_some()
                && matches!(
                    e.kind(),
                    io::ErrorKind::NotFound | io::ErrorKind::ConnectionRefused
                ) =>
        {
            launch(path, start.unwrap_or_default(), timeout)?
        }
        result => result?,
    };
    remote.greet()?;
    Ok(remote)
}

#[cfg(target_os = "linux")]
fn launch(path: &Path, wait: Duration, timeout: Duration) -> io::Result<Remote> {
    use std::os::unix::process::CommandExt;
    use std::process::{Command, Stdio};
    // Other frontends are installed next to the host.
    let mut command = Command::new(std::env::current_exe()?.with_file_name("prelude-local"));
    command
        .args([
            "serve",
            "--allow-learning",
            "--idle-exit",
            "1800",
            "--socket",
        ])
        .arg(path)
        .env_remove("WAYLAND_SOCKET")
        .current_dir("/")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    // SAFETY: setsid is async-signal-safe. A closed terminal must not hang
    // up the service that other terminals share.
    unsafe {
        command.pre_exec(|| {
            // The display process consumes termination through signalfd.
            // Restore normal delivery for the independent service.
            let mut mask = std::mem::zeroed();
            if libc::sigemptyset(&mut mask) != 0
                || libc::sigprocmask(libc::SIG_SETMASK, &mask, std::ptr::null_mut()) != 0
                || libc::setsid() == -1
            {
                return Err(io::Error::last_os_error());
            }
            Ok(())
        });
    }
    let mut child = command.spawn()?;
    // Of two terminals started together only one service gets the lock. The
    // other exits, and both terminals reach the winner.
    let end = Instant::now() + wait;
    let mut gone = None;
    loop {
        let result = connect_timeout(path, timeout);
        if result.is_ok() || Instant::now() >= end {
            // Reap the child whenever it exits before this process.
            let _ = thread::Builder::new().spawn(move || child.wait());
            return result;
        }
        if gone.is_none() && child.try_wait()?.is_some() {
            gone = Some(Instant::now());
        }
        if gone.is_some_and(|t| t.elapsed() > Duration::from_secs(3)) {
            return Err(io::Error::other("the input service could not start"));
        }
        thread::sleep(Duration::from_millis(20));
    }
}

pub(super) fn connect_timeout(path: &Path, timeout: Duration) -> io::Result<Remote> {
    let _identity = socket_id(path)?;
    let stream = dial(path)?;
    if !same_user(&stream) {
        return Err(denied());
    }
    stream.set_write_timeout(Some(timeout))?;
    Ok(Remote {
        stream,
        #[cfg(target_os = "linux")]
        endpoint: (path.to_owned(), _identity),
        timeout,
        second: false,
        #[cfg(target_os = "linux")]
        desktop: false,
        #[cfg(target_os = "linux")]
        seat: false,
    })
}

pub(super) struct Lease {
    path: PathBuf,
    id: (u64, u64),
    _lock: File,
}

impl Drop for Lease {
    fn drop(&mut self) {
        if socket_id(&self.path).ok() == Some(self.id) {
            let _ = fs::remove_file(&self.path);
        }
    }
}

fn lock_path(path: &Path) -> PathBuf {
    let mut lock_name = path.as_os_str().to_owned();
    lock_name.push(".lock");
    lock_name.into()
}

pub(super) fn listen(path: &Path) -> io::Result<(UnixListener, Lease)> {
    let lock = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(lock_path(path))?;
    let meta = lock.metadata()?;
    if !meta.is_file() || meta.uid() != uid() || meta.mode() & 0o077 != 0 || meta.nlink() != 1 {
        return Err(denied());
    }
    lock.try_lock().map_err(io::Error::from)?;
    match socket_id(path) {
        Ok(id) => match dial(path) {
            Err(err)
                if err.kind() == io::ErrorKind::ConnectionRefused && socket_id(path)? == id =>
            {
                fs::remove_file(path)?;
            }
            Err(err) => return Err(err),
            Ok(_) => return Err(io::ErrorKind::AddrInUse.into()),
        },
        Err(err) if err.kind() == io::ErrorKind::NotFound => {}
        Err(err) => return Err(err),
    }
    let listener = UnixListener::bind(path)?;
    fs::set_permissions(path, Permissions::from_mode(0o600))?;
    Ok((
        listener,
        Lease {
            path: path.to_owned(),
            id: socket_id(path)?,
            _lock: lock,
        },
    ))
}

fn host_listener(endpoint: &Path) -> io::Result<(UnixListener, Lease)> {
    // The NixOS user service pins the old worker and passes the identity
    // of its socket. Load Host and bind privately before publishing the
    // new listener. Existing connections survive until the health check.
    #[cfg(target_os = "linux")]
    if let Some(previous) = std::env::var_os("PRELUDE_HANDOVER_FROM") {
        if std::env::var_os("PRELUDE_SOCKET").is_some() || endpoint != path(None, false)? {
            return Err(denied());
        }
        let pending = endpoint.with_extension("pending");
        let (listener, mut lease) = listen(&pending)?;
        let (device, inode) = socket_id(endpoint)?;
        if previous != std::ffi::OsStr::new(&format!("{device}:{inode}")) {
            return Err(io::ErrorKind::AddrInUse.into());
        }
        // Keep the public lock held throughout. The old lease cannot
        // unlink the new socket because Drop checks its original inode.
        fs::rename(lock_path(&pending), lock_path(endpoint))?;
        fs::rename(&pending, endpoint)?;
        lease.path = endpoint.to_owned();
        return Ok((listener, lease));
    }
    listen(endpoint)
}

pub fn serve(path: &Path, host: Host, idle_exit: Option<Duration>) -> io::Result<()> {
    use std::os::fd::AsRawFd;
    for sig in [libc::SIGINT, libc::SIGTERM, libc::SIGHUP] {
        // SAFETY: process entry point installs only an atomic flag setter.
        if unsafe { libc::signal(sig, stop as *const () as libc::sighandler_t) } == libc::SIG_ERR {
            return Err(io::Error::last_os_error());
        }
    }
    let host = Arc::new(host);
    let (listener, lease) = host_listener(path)?;
    let terminals = Arc::new(());
    listener.set_nonblocking(true)?;
    let mut used = Instant::now();
    while !STOP.load(Ordering::Relaxed) {
        if Arc::strong_count(&host) > 1 {
            used = Instant::now();
        } else if idle_exit.is_some_and(|limit| used.elapsed() >= limit) {
            break;
        }
        let mut fd = libc::pollfd {
            fd: listener.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: one initialized entry, bounded sleep for stop on another thread.
        let rc = unsafe { libc::poll(&mut fd, 1, 500) };
        if rc < 0 {
            let e = io::Error::last_os_error();
            if e.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(e);
        }
        if rc == 0 {
            continue;
        }
        let peer = match listener.accept() {
            Ok((peer, _)) => peer,
            Err(e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                ) =>
            {
                continue
            }
            Err(e) => return Err(e),
        };
        // Only this thread can add a connection. Every worker holds one
        // extra reference to the host until its session has been dropped.
        if !same_user(&peer) || Arc::strong_count(&host) > LIMIT {
            continue;
        }
        let connection = Arc::clone(&host);
        let pending = Arc::downgrade(&terminals);
        thread::Builder::new()
            .name("prelude-input".into())
            .spawn(move || -> io::Result<()> {
                peer.set_read_timeout(Some(Duration::from_secs(15 * 60)))?;
                peer.set_write_timeout(Some(Duration::from_secs(5)))?;
                let mut reader = BufReader::new(&peer);
                let mut client = protocol::Connection::new(&connection);
                let mut greeted = false;
                let mut draining = None;
                while client.turn(&mut reader, &mut &peer)? {
                    // Idle shells and unrelated connections must never
                    // keep an obsolete worker alive. A terminal releases
                    // its lease only after the final reply was written.
                    if client.pending_terminal_edit() {
                        if draining.is_none() {
                            draining = pending.upgrade();
                        }
                    } else {
                        draining.take();
                    }
                    // A greeted client holds its connection for the life of
                    // its window. The kernel reports when that process ends.
                    if client.greeted && !greeted {
                        greeted = true;
                        peer.set_read_timeout(None)?;
                    }
                }
                Ok(())
            })?;
    }
    // A NixOS handover has already rebound the public endpoint. Only
    // existing terminal streams can finish their pending word on the old
    // engine. Ordinary shutdown and stopped/deleted sockets stay immediate.
    drop(listener);
    if socket_id(path).is_ok_and(|id| id != lease.id) {
        let deadline = Instant::now() + Duration::from_secs(90);
        while Arc::strong_count(&terminals) > 1 && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(50));
        }
    }
    Ok(())
}
