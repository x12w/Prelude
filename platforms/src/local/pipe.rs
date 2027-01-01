//! Per-user transport on Windows. One connection is one input context, as on
//! a Unix socket. Text services run inside every application, including
//! sandboxed ones, so the pipe carries the access rules and the client
//! verifies who is on the other end before it sends a key.
use super::{protocol, Host};
use std::{
    ffi::{c_void, OsStr, OsString},
    io::{self, BufReader, Read, Write},
    os::windows::{
        ffi::{OsStrExt, OsStringExt},
        io::{AsRawHandle, FromRawHandle, OwnedHandle, RawHandle},
    },
    path::{Path, PathBuf},
    ptr,
    sync::{Arc, OnceLock},
    thread,
    time::{Duration, Instant},
};

const LIMIT: usize = 512;
const BUFFER: u32 = 16384;

type Handle = *mut c_void;
type Bool = i32;

const DUPLEX: u32 = 3;
const FIRST_INSTANCE: u32 = 0x0008_0000;
const OVERLAPPED: u32 = 0x4000_0000;
/// SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION: the service can never act
/// with the identity of the application that connects to it.
const IDENTIFY: u32 = 0x0010_0000 | 0x0001_0000;
const REJECT_REMOTE: u32 = 8;
const INFINITE: u32 = u32::MAX;
const TIMEOUT: u32 = 258;
const ACCESS_DENIED: i32 = 5;
const HANDLE_EOF: i32 = 38;
const BROKEN_PIPE: i32 = 109;
const PIPE_BUSY: i32 = 231;
const NO_DATA: i32 = 232;
const PIPE_CONNECTED: i32 = 535;
const IO_PENDING: i32 = 997;
/// Generic read and write without FILE_CREATE_PIPE_INSTANCE. A sandboxed
/// application may talk to the service, but not stand in for it.
const TALK: u32 = 0x0012_019b;

#[repr(C)]
struct Overlapped {
    internal: [usize; 2],
    offset: u64,
    event: Handle,
}

#[repr(C)]
struct SecurityAttributes {
    size: u32,
    descriptor: *mut c_void,
    inherit: Bool,
}

#[repr(C)]
struct StartupInfo {
    size: u32,
    strings: [*mut u16; 3],
    numbers: [u32; 8],
    show: [u16; 2],
    reserved: *mut u8,
    handles: [Handle; 3],
}

#[repr(C)]
struct ProcessInformation {
    process: Handle,
    thread: Handle,
    ids: [u32; 2],
}

#[link(name = "kernel32")]
extern "system" {
    fn CreateNamedPipeW(
        name: *const u16,
        open: u32,
        mode: u32,
        max: u32,
        output: u32,
        input: u32,
        timeout: u32,
        security: *const SecurityAttributes,
    ) -> Handle;
    fn ConnectNamedPipe(pipe: Handle, state: *mut Overlapped) -> Bool;
    fn WaitNamedPipeW(name: *const u16, ms: u32) -> Bool;
    fn GetNamedPipeServerProcessId(pipe: Handle, id: *mut u32) -> Bool;
    fn CreateFileW(
        name: *const u16,
        access: u32,
        share: u32,
        security: *const SecurityAttributes,
        create: u32,
        flags: u32,
        template: Handle,
    ) -> Handle;
    fn ReadFile(h: Handle, buf: *mut u8, n: u32, done: *mut u32, state: *mut Overlapped) -> Bool;
    fn WriteFile(h: Handle, buf: *const u8, n: u32, done: *mut u32, state: *mut Overlapped)
        -> Bool;
    fn GetOverlappedResult(h: Handle, s: *mut Overlapped, done: *mut u32, wait: Bool) -> Bool;
    fn CancelIoEx(h: Handle, state: *mut Overlapped) -> Bool;
    fn CreateEventW(s: *const SecurityAttributes, manual: Bool, set: Bool, n: *const u16)
        -> Handle;
    fn CreateMutexW(s: *const SecurityAttributes, own: Bool, name: *const u16) -> Handle;
    fn WaitForSingleObject(h: Handle, ms: u32) -> u32;
    fn GetCurrentProcess() -> Handle;
    fn GetCurrentProcessId() -> u32;
    fn ProcessIdToSessionId(id: u32, session: *mut u32) -> Bool;
    fn OpenProcess(access: u32, inherit: Bool, id: u32) -> Handle;
    fn QueryFullProcessImageNameW(p: Handle, flags: u32, name: *mut u16, n: *mut u32) -> Bool;
    fn IsWow64Process(p: Handle, wow: *mut Bool) -> Bool;
    fn CreateProcessW(
        app: *const u16,
        line: *mut u16,
        process: *const SecurityAttributes,
        thread: *const SecurityAttributes,
        inherit: Bool,
        flags: u32,
        environment: *const c_void,
        directory: *const u16,
        startup: *const StartupInfo,
        out: *mut ProcessInformation,
    ) -> Bool;
    fn LocalFree(p: *mut c_void) -> *mut c_void;
}

#[link(name = "advapi32")]
extern "system" {
    fn OpenProcessToken(process: Handle, access: u32, token: *mut Handle) -> Bool;
    fn GetTokenInformation(t: Handle, class: u32, out: *mut c_void, n: u32, len: *mut u32) -> Bool;
    fn ConvertSidToStringSidW(sid: *const c_void, out: *mut *mut u16) -> Bool;
    fn ConvertStringSecurityDescriptorToSecurityDescriptorW(
        text: *const u16,
        revision: u32,
        out: *mut *mut c_void,
        size: *mut u32,
    ) -> Bool;
    fn GetSecurityInfo(
        h: Handle,
        kind: u32,
        what: u32,
        owner: *mut *mut c_void,
        group: *mut *mut c_void,
        dacl: *mut *mut c_void,
        sacl: *mut *mut c_void,
        descriptor: *mut *mut c_void,
    ) -> u32;
    fn GetSidSubAuthorityCount(sid: *const c_void) -> *const u8;
    fn GetSidSubAuthority(sid: *const c_void, index: u32) -> *const u32;
}

#[link(name = "userenv")]
extern "system" {
    fn CreateEnvironmentBlock(out: *mut *mut c_void, token: Handle, inherit: Bool) -> Bool;
    fn DestroyEnvironmentBlock(block: *mut c_void) -> Bool;
}

fn wide(text: impl AsRef<OsStr>) -> Vec<u16> {
    text.as_ref().encode_wide().chain([0]).collect()
}

fn checked(ok: Bool) -> io::Result<()> {
    if ok == 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

/// Take ownership of a new handle, whichever way the call reports failure.
fn owned(handle: Handle) -> io::Result<OwnedHandle> {
    if handle.is_null() || handle as isize == -1 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: the caller passes a handle that was just created for it.
    Ok(unsafe { OwnedHandle::from_raw_handle(handle as RawHandle) })
}

fn code(error: &io::Error) -> i32 {
    error.raw_os_error().unwrap_or_default()
}

/// Memory that the security functions allocate with LocalAlloc.
struct Local(*mut c_void);
impl Drop for Local {
    fn drop(&mut self) {
        // SAFETY: allocated by the system for the caller, freed once.
        unsafe { LocalFree(self.0) };
    }
}

fn sid_text(sid: *const c_void) -> io::Result<String> {
    let mut text = ptr::null_mut();
    // SAFETY: sid is live for the call. The result is NUL-terminated.
    unsafe {
        checked(ConvertSidToStringSidW(sid, &mut text))?;
        let _free = Local(text.cast());
        let len = (0..).take_while(|&i| *text.add(i) != 0).count();
        Ok(String::from_utf16_lossy(std::slice::from_raw_parts(
            text, len,
        )))
    }
}

/// What this process may do. It cannot change while the process runs.
struct Identity {
    user: String,
    session: u32,
    /// May start the service for the user: not a sandbox, not a system
    /// account on the sign-in screen, and not the elevated half of a split
    /// token, which would leave an administrator's process running.
    launch: bool,
}

impl Identity {
    fn current() -> io::Result<&'static Self> {
        static CURRENT: OnceLock<Option<Identity>> = OnceLock::new();
        CURRENT
            .get_or_init(|| Self::read().ok())
            .as_ref()
            .ok_or_else(|| io::ErrorKind::PermissionDenied.into())
    }

    fn read() -> io::Result<Self> {
        const USER: u32 = 1;
        const ELEVATION: u32 = 18;
        const INTEGRITY: u32 = 25;
        const APP_CONTAINER: u32 = 29;
        let token = token()?;
        let query = |class| {
            // Aligned for the structures that start with a pointer.
            let mut data = [0usize; 32];
            let mut len = 0;
            // SAFETY: the buffer is writable for the stated size.
            checked(unsafe {
                GetTokenInformation(
                    token.as_raw_handle().cast(),
                    class,
                    data.as_mut_ptr().cast(),
                    size_of_val(&data) as u32,
                    &mut len,
                )
            })?;
            io::Result::Ok(data)
        };
        let user = query(USER)?;
        let user = sid_text(user[0] as *const c_void)?;
        let level = query(INTEGRITY)?;
        // SAFETY: a mandatory label always has at least one sub-authority.
        let level = unsafe {
            let sid = level[0] as *const c_void;
            *GetSidSubAuthority(sid, u32::from(*GetSidSubAuthorityCount(sid)) - 1)
        };
        // Both are 32-bit values, and only one kind of token is "full".
        let elevated = query(ELEVATION)?[0] as u32 == 2;
        let contained = query(APP_CONTAINER)?[0] as u32 != 0;
        let mut session = 0;
        // SAFETY: writes one integer.
        checked(unsafe { ProcessIdToSessionId(GetCurrentProcessId(), &mut session) })?;
        let system = matches!(user.as_str(), "S-1-5-18" | "S-1-5-19" | "S-1-5-20");
        Ok(Self {
            launch: !system && !elevated && !contained && level >= 0x2000,
            user,
            session,
        })
    }

    /// Two sign-ins of the same user do not share a service, so that signing
    /// out of one cannot stop input in the other.
    fn pipe(&self) -> Vec<u16> {
        wide(format!(
            r"\\.\pipe\prelude-input-v1-{}-{}",
            self.session, self.user
        ))
    }
}

fn token() -> io::Result<OwnedHandle> {
    const QUERY: u32 = 8;
    const DUPLICATE: u32 = 2;
    let mut token = ptr::null_mut();
    // SAFETY: writes one handle, which is owned from here on.
    checked(unsafe { OpenProcessToken(GetCurrentProcess(), QUERY | DUPLICATE, &mut token) })?;
    owned(token)
}

/// A byte stream with a deadline on every transfer.
struct Stream {
    handle: OwnedHandle,
    event: OwnedHandle,
}

impl Stream {
    fn new(handle: OwnedHandle) -> io::Result<Self> {
        // SAFETY: a private manual-reset event.
        let event = owned(unsafe { CreateEventW(ptr::null(), 1, 0, ptr::null()) })?;
        Ok(Self { handle, event })
    }

    fn raw(&self) -> Handle {
        self.handle.as_raw_handle().cast()
    }

    /// Start one operation and wait for it. The system never keeps a pointer
    /// to the caller's buffer or to the state after this returns.
    fn run(
        &self,
        wait: Option<Duration>,
        start: impl FnOnce(Handle, *mut Overlapped) -> Bool,
    ) -> io::Result<usize> {
        let mut state = Overlapped {
            internal: [0; 2],
            offset: 0,
            event: self.event.as_raw_handle().cast(),
        };
        let mut done = 0;
        if start(self.raw(), &mut state) == 0 {
            let error = io::Error::last_os_error();
            if code(&error) != IO_PENDING {
                return Err(error);
            }
            let ms = wait.map_or(INFINITE, |d| d.as_millis().min(1 << 30) as u32);
            // SAFETY: the event outlives the wait.
            let late = unsafe { WaitForSingleObject(state.event, ms) } == TIMEOUT;
            if late {
                // SAFETY: cancels only the operation that uses this state.
                unsafe { CancelIoEx(self.raw(), &mut state) };
            }
            // SAFETY: blocks until the operation has completed or been cancelled.
            let result =
                checked(unsafe { GetOverlappedResult(self.raw(), &mut state, &mut done, 1) });
            if late && result.is_err() {
                return Err(io::ErrorKind::TimedOut.into());
            }
            result?;
        } else {
            // SAFETY: the operation has completed.
            checked(unsafe { GetOverlappedResult(self.raw(), &mut state, &mut done, 1) })?;
        }
        Ok(done as usize)
    }

    fn read(&self, buf: &mut [u8], wait: Option<Duration>) -> io::Result<usize> {
        let len = buf.len().min(1 << 20) as u32;
        // SAFETY: run() keeps the buffer borrowed until the read has ended.
        match self.run(wait, |h, s| unsafe {
            ReadFile(h, buf.as_mut_ptr(), len, ptr::null_mut(), s)
        }) {
            Err(e) if matches!(code(&e), BROKEN_PIPE | HANDLE_EOF | NO_DATA) => Ok(0),
            result => result,
        }
    }

    fn write(&self, buf: &[u8], wait: Option<Duration>) -> io::Result<usize> {
        let len = buf.len().min(1 << 20) as u32;
        // SAFETY: as in read().
        self.run(wait, |h, s| unsafe {
            WriteFile(h, buf.as_ptr(), len, ptr::null_mut(), s)
        })
    }
}

/// The service side of a connection. Windows closes it with its process.
struct Peer<'a>(&'a Stream);
impl Read for Peer<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.0.read(buf, None)
    }
}
impl Write for Peer<'_> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.0.write(buf, Some(Duration::from_secs(5)))
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

/// One deadline covers a whole request, including fragmented replies.
struct Exchange<'a> {
    stream: &'a Stream,
    end: Instant,
}
impl Exchange<'_> {
    fn left(&self) -> io::Result<Option<Duration>> {
        let left = self.end.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return Err(io::ErrorKind::TimedOut.into());
        }
        Ok(Some(left))
    }
}
impl Read for Exchange<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.stream.read(buf, self.left()?)
    }
}
impl Write for Exchange<'_> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.stream.write(buf, self.left()?)
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

pub(super) struct Remote {
    stream: Stream,
    timeout: Duration,
}

impl Remote {
    fn exchange(&self) -> (BufReader<Exchange<'_>>, Exchange<'_>) {
        let end = Instant::now() + self.timeout;
        let half = || Exchange {
            stream: &self.stream,
            end,
        };
        (BufReader::new(half()), half())
    }

    /// Never retried here: only the caller knows whether an edit may have
    /// reached the service.
    pub(super) fn ask(
        &self,
        op: serde_json::Value,
    ) -> io::Result<(protocol::Frame, protocol::Desktop)> {
        let (mut reader, mut writer) = self.exchange();
        protocol::ask(op, &mut reader, &mut writer)
    }
}

impl protocol::Input for Remote {
    fn send(&mut self, event: protocol::Event) -> io::Result<protocol::Frame> {
        let (reader, writer) = self.exchange();
        protocol::exchange(event, reader, writer)
    }
}

/// Connect to the running service. `home` is the installation directory that
/// the service has to run from.
fn dial(home: &Path, timeout: Duration) -> io::Result<Remote> {
    let me = Identity::current()?;
    let name = me.pipe();
    let end = Instant::now() + timeout;
    let handle = loop {
        // SAFETY: the name is NUL-terminated and live for the call.
        let handle = owned(unsafe {
            CreateFileW(
                name.as_ptr(),
                TALK,
                0,
                ptr::null(),
                3,
                OVERLAPPED | IDENTIFY,
                ptr::null_mut(),
            )
        });
        match handle {
            // Every instance is taken until the service opens the next one.
            Err(e) if code(&e) == PIPE_BUSY && Instant::now() < end => {
                // SAFETY: as above.
                unsafe { WaitNamedPipeW(name.as_ptr(), 20) };
                thread::sleep(Duration::from_millis(1));
            }
            result => break result?,
        }
    };
    let stream = Stream::new(handle)?;
    genuine(&stream, me, home)?;
    Ok(Remote { stream, timeout })
}

pub fn connect(home: &Path) -> io::Result<Box<dyn protocol::Input>> {
    Ok(Box::new(dial(home, Duration::from_secs(4))?))
}

/// A desktop frontend. The greeting also proves that the service answers.
pub(super) fn desktop(home: &Path, timeout: Duration) -> io::Result<Remote> {
    let remote = dial(home, timeout)?;
    let (mut reader, mut writer) = remote.exchange();
    protocol::greet_desktop(&mut reader, &mut writer)?;
    drop((reader, writer));
    Ok(remote)
}

fn stranger() -> io::Error {
    io::Error::new(
        io::ErrorKind::PermissionDenied,
        "another program answers on the input service's pipe",
    )
}

/// Another account could have created the pipe first, or another program of
/// the same user. A sandboxed application cannot look at the process, and
/// relies on the owner alone.
fn genuine(stream: &Stream, me: &Identity, home: &Path) -> io::Result<()> {
    const KERNEL_OBJECT: u32 = 6;
    const OWNER: u32 = 1;
    let (mut owner, mut descriptor) = (ptr::null_mut(), ptr::null_mut());
    // SAFETY: the owner points into the descriptor, which is freed below.
    let status = unsafe {
        GetSecurityInfo(
            stream.raw(),
            KERNEL_OBJECT,
            OWNER,
            &mut owner,
            ptr::null_mut(),
            ptr::null_mut(),
            ptr::null_mut(),
            &mut descriptor,
        )
    };
    if status != 0 {
        return Err(io::Error::from_raw_os_error(status as i32));
    }
    let _free = Local(descriptor);
    if sid_text(owner)? != me.user {
        return Err(stranger());
    }
    let mut id = 0;
    // SAFETY: writes one integer.
    checked(unsafe { GetNamedPipeServerProcessId(stream.raw(), &mut id) })?;
    match image(id) {
        Ok(path) if installed(&path, home) => Ok(()),
        Ok(_) => Err(stranger()),
        Err(e) if code(&e) == ACCESS_DENIED => Ok(()),
        Err(e) => Err(e),
    }
}

fn image(id: u32) -> io::Result<PathBuf> {
    const QUERY_LIMITED: u32 = 0x1000;
    // SAFETY: the buffer is writable for the stated length.
    unsafe {
        let process = owned(OpenProcess(QUERY_LIMITED, 0, id))?;
        let mut name = vec![0; 32768];
        let mut len = name.len() as u32;
        checked(QueryFullProcessImageNameW(
            process.as_raw_handle().cast(),
            0,
            name.as_mut_ptr(),
            &mut len,
        ))?;
        Ok(OsString::from_wide(&name[..len as usize]).into())
    }
}

/// In order of preference on a 64-bit system.
const SERVERS: [&str; 2] = ["PreludeServer.exe", "PreludeServer32.exe"];

fn installed(path: &Path, home: &Path) -> bool {
    let same = |a: &Path, b: &Path| {
        // Short names and links reach the same directory by another spelling.
        let full = |p: &Path| p.canonicalize().unwrap_or_else(|_| p.into());
        a == b
            || full(a)
                .as_os_str()
                .eq_ignore_ascii_case(full(b).as_os_str())
    };
    let Some((folder, name)) = path.parent().zip(path.file_name()) else {
        return false;
    };
    SERVERS
        .iter()
        .chain(&["prelude-local.exe"])
        .any(|server| name.eq_ignore_ascii_case(server))
        && same(folder, home)
}

/// Start the service when none is running, without waiting for it. Input
/// passes through until it has loaded. Several applications may do this at
/// once, all but one of the processes exit before reading any data.
pub(super) fn wake(home: &Path) -> io::Result<()> {
    let me = Identity::current()?;
    // SAFETY: the name is NUL-terminated and live for the call.
    let missing = unsafe { WaitNamedPipeW(me.pipe().as_ptr(), 1) } == 0
        && io::Error::last_os_error().kind() == io::ErrorKind::NotFound;
    if !missing || !me.launch {
        return Ok(());
    }
    let mut servers = SERVERS;
    if cfg!(target_pointer_width = "32") {
        let mut wow = 0;
        // SAFETY: writes one flag for the current process.
        checked(unsafe { IsWow64Process(GetCurrentProcess(), &mut wow) })?;
        if wow == 0 {
            servers.reverse();
        }
    }
    let server = servers
        .iter()
        .map(|name| home.join(name))
        .find(|path| path.is_file())
        .ok_or(io::ErrorKind::NotFound)?;
    launch(&server, home)
}

/// The host application's handles, job and edited environment must not leak
/// into a process that outlives it.
fn launch(server: &Path, home: &Path) -> io::Result<()> {
    const NO_WINDOW: u32 = 0x0800_0000;
    const UNICODE_ENVIRONMENT: u32 = 0x400;
    const BREAKAWAY: u32 = 0x0100_0000;
    const NEW_GROUP: u32 = 0x200;
    struct Block(*mut c_void);
    impl Drop for Block {
        fn drop(&mut self) {
            if !self.0.is_null() {
                // SAFETY: allocated by CreateEnvironmentBlock.
                unsafe { DestroyEnvironmentBlock(self.0) };
            }
        }
    }
    let mut block = Block(ptr::null_mut());
    // SAFETY: writes one pointer. Without a block the child inherits ours.
    unsafe {
        if CreateEnvironmentBlock(&mut block.0, token()?.as_raw_handle().cast(), 0) == 0 {
            block.0 = ptr::null_mut();
        }
    }
    let app = wide(server);
    let directory = wide(home);
    let mut quoted = OsString::from("\"");
    quoted.push(server);
    quoted.push("\"");
    let base = NO_WINDOW | NEW_GROUP | UNICODE_ENVIRONMENT;
    let mut result = Ok(());
    // A job may forbid children from leaving it.
    for flags in [base | BREAKAWAY, base] {
        let mut line = wide(&quoted);
        // SAFETY: plain integers and pointers, all valid when zero.
        let mut startup: StartupInfo = unsafe { std::mem::zeroed() };
        let mut child: ProcessInformation = unsafe { std::mem::zeroed() };
        startup.size = size_of::<StartupInfo>() as u32;
        // SAFETY: strings are NUL-terminated, the command line is writable.
        result = checked(unsafe {
            CreateProcessW(
                app.as_ptr(),
                line.as_mut_ptr(),
                ptr::null(),
                ptr::null(),
                0,
                flags,
                block.0,
                directory.as_ptr(),
                &startup,
                &mut child,
            )
        });
        if result.is_ok() {
            drop((owned(child.process)?, owned(child.thread)?));
            break;
        }
    }
    result
}

/// Held for the life of the service. Checked before loading any resources.
pub struct Lease {
    _mutex: OwnedHandle,
    descriptor: Local,
    name: Vec<u16>,
}

impl Lease {
    pub fn take() -> io::Result<Self> {
        let me = Identity::current()?;
        let sid = &me.user;
        // Only this user, directly or from a sandbox of theirs. The label
        // admits sandboxes and other low-integrity processes to write.
        let rules = wide(format!(
            "O:{sid}G:{sid}D:P(A;;FA;;;{sid})(A;;{TALK:#x};;;AC)\
             (A;;{TALK:#x};;;S-1-15-2-2)S:(ML;;NW;;;LW)"
        ));
        let mut descriptor = ptr::null_mut();
        // SAFETY: allocates one descriptor, owned by the result.
        checked(unsafe {
            ConvertStringSecurityDescriptorToSecurityDescriptorW(
                rules.as_ptr(),
                1,
                &mut descriptor,
                ptr::null_mut(),
            )
        })?;
        let descriptor = Local(descriptor);
        let name = wide(format!(r"Local\prelude-input-v1-{sid}"));
        // SAFETY: the name is NUL-terminated. Released with the handle.
        let mutex = owned(unsafe { CreateMutexW(ptr::null(), 0, name.as_ptr()) })?;
        // SAFETY: the handle is live.
        match unsafe { WaitForSingleObject(mutex.as_raw_handle().cast(), 0) } {
            0 | 0x80 => {}
            _ => return Err(io::ErrorKind::AddrInUse.into()),
        }
        Ok(Self {
            _mutex: mutex,
            descriptor,
            name: me.pipe(),
        })
    }

    fn instance(&self, first: bool) -> io::Result<Stream> {
        let security = SecurityAttributes {
            size: size_of::<SecurityAttributes>() as u32,
            descriptor: self.descriptor.0,
            inherit: 0,
        };
        let open = DUPLEX | OVERLAPPED | if first { FIRST_INSTANCE } else { 0 };
        // SAFETY: the name and descriptor are owned by self.
        Stream::new(owned(unsafe {
            CreateNamedPipeW(
                self.name.as_ptr(),
                open,
                REJECT_REMOTE,
                255,
                BUFFER,
                BUFFER,
                0,
                &security,
            )
        })?)
    }
}

/// The lease comes first, so that a second service never loads the models.
pub fn serve(lease: Lease, host: Host, idle_exit: Option<Duration>) -> io::Result<()> {
    let host = Arc::new(host);
    let mut next = lease.instance(true)?;
    let mut used = Instant::now();
    loop {
        // SAFETY: run() waits for the operation or cancels it.
        let result = next.run(Some(Duration::from_secs(1)), |h, s| unsafe {
            ConnectNamedPipe(h, s)
        });
        match result {
            Ok(_) => {}
            Err(e) if code(&e) == PIPE_CONNECTED => {}
            Err(e) if e.kind() == io::ErrorKind::TimedOut => {
                if Arc::strong_count(&host) > 1 {
                    used = Instant::now();
                } else if idle_exit.is_some_and(|limit| used.elapsed() >= limit) {
                    return Ok(());
                }
                continue;
            }
            // The client left between two instances.
            Err(e) if matches!(code(&e), NO_DATA | BROKEN_PIPE) => {
                next = lease.instance(false)?;
                continue;
            }
            Err(e) => return Err(e),
        }
        used = Instant::now();
        let peer = std::mem::replace(&mut next, lease.instance(false)?);
        if Arc::strong_count(&host) > LIMIT {
            continue;
        }
        let host = Arc::clone(&host);
        thread::Builder::new()
            .name("prelude-input".into())
            .spawn(move || -> io::Result<()> {
                let mut reader = BufReader::new(Peer(&peer));
                let mut client = protocol::Connection::new(&host);
                while client.turn(&mut reader, &mut Peer(&peer))? {}
                Ok(())
            })?;
    }
}
