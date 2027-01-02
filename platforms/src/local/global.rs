//! One display adapter per private socket. This process never opens an engine.
//! It holds a connection to the same prelude-local service as the TUI. Its
//! control socket is separate so stopping the desktop cannot stop terminals.
use super::socket::{self, Remote};
use std::{
    io::{self, Read, Write},
    os::unix::net::UnixListener,
    panic::{catch_unwind, AssertUnwindSafe},
    path::{Path, PathBuf},
    ptr,
    time::{Duration, Instant},
};

pub struct Running {
    control: UnixListener,
    _lease: socket::Lease,
    path: PathBuf,
    engine: Option<Remote>,
    next_launch: Instant,
    managed: bool,
    routes: u8,
    dark: bool,
}

fn control_path(path: &Path) -> PathBuf {
    let mut name = path.as_os_str().to_owned();
    name.push(".ctl");
    name.into()
}

impl Running {
    fn attach(&mut self, wait: Duration, dark: bool) -> io::Result<()> {
        // Retry connections rapidly after an upgrade, but allow a cold
        // worker time to bind before launching another copy.
        let start = (Instant::now() >= self.next_launch).then_some(wait);
        if start.is_some() {
            self.next_launch = Instant::now() + Duration::from_secs(2);
        }
        let mut remote = socket::resident(&self.path, start, Duration::from_millis(150))?;
        remote.join_seat(Some(dark))?;
        self.next_launch = Instant::now();
        self.engine = Some(remote);
        Ok(())
    }

    fn start(managed: bool, dark: bool) -> io::Result<Self> {
        let path = socket::path(None, true)?;
        let (control, lease) = socket::listen(&control_path(&path))?;
        control.set_nonblocking(true)?;
        let mut adapter = Self {
            control,
            _lease: lease,
            path,
            engine: None,
            next_launch: Instant::now(),
            managed,
            routes: 0,
            dark,
        };
        adapter.attach(Duration::from_secs(8), dark)?;
        Ok(adapter)
    }

    fn publish(&mut self, routes: u8, dark: bool) {
        if self.engine.as_ref().is_none_or(Remote::disconnected) {
            self.engine = None;
            // A slow restart must not freeze the compositor.
            let _ = self.attach(Duration::ZERO, dark);
        } else if self.dark != dark {
            if let Some(engine) = &mut self.engine {
                if engine.join_seat(Some(dark)).is_err() {
                    self.engine = None;
                }
            }
        }
        self.routes = routes;
        self.dark = dark;
    }

    fn stopping(&self) -> io::Result<bool> {
        let (mut peer, _) = self.control.accept()?;
        if !socket::same_user(&peer) {
            return Ok(false);
        }
        // The server speaks first. A probe sends nothing. A stop request
        // only follows an identified, unmanaged adapter's response.
        let limit = Some(Duration::from_millis(40));
        peer.set_write_timeout(limit)?;
        peer.set_read_timeout(limit)?;
        let routes = if self.engine.as_ref().is_some_and(|r| !r.disconnected()) {
            self.routes
        } else {
            self.routes & !1
        };
        peer.write_all(&[b'P', b'G', 1, routes, self.managed.into()])?;
        let mut command = [0];
        Ok(!self.managed && peer.read(&mut command)? == 1 && command == *b"S")
    }
}

fn query(stop: bool) -> io::Result<u8> {
    let control = control_path(&socket::path(None, false)?);
    let timeout = Duration::from_millis(150);
    let mut peer = socket::connect_timeout(&control, timeout)?.stream;
    peer.set_read_timeout(Some(timeout))?;
    let mut response = [0; 5];
    peer.read_exact(&mut response)?;
    if response[..3] != [b'P', b'G', 1] || (stop && response[4] != 0) {
        return Err(io::ErrorKind::Unsupported.into());
    }
    if stop {
        peer.write_all(b"S")?;
    }
    Ok(response[3])
}

#[no_mangle]
pub extern "C" fn prelude_global_language() -> i32 {
    catch_unwind(crate::display_language).unwrap_or_default()
}

#[no_mangle]
pub extern "C" fn prelude_global_start(managed: bool, dark: bool) -> *mut Running {
    match catch_unwind(|| Running::start(managed, dark)) {
        Ok(Ok(running)) => Box::into_raw(Box::new(running)),
        Ok(Err(err)) => {
            let reason = crate::text(prelude_global_language(), "无法连接本地输入服务");
            eprintln!("prelude service: {reason} ({err})");
            ptr::null_mut()
        }
        Err(_) => ptr::null_mut(),
    }
}

/// # Safety
/// Exclusive access to the display adapter during this call.
#[no_mangle]
pub unsafe extern "C" fn prelude_global_publish(host: &mut Running, routes: u8, dark: bool) {
    let _ = catch_unwind(AssertUnwindSafe(|| host.publish(routes, dark)));
}

/// # Safety
/// Caller borrows the descriptor only for the lifetime of the adapter.
#[no_mangle]
pub unsafe extern "C" fn prelude_global_control(host: &Running) -> libc::c_int {
    use std::os::fd::AsRawFd;
    host.control.as_raw_fd()
}

/// # Safety
/// The descriptor is borrowed until the next publish or stop call.
#[no_mangle]
pub unsafe extern "C" fn prelude_global_engine(host: &Running) -> libc::c_int {
    use std::os::fd::AsRawFd;
    host.engine.as_ref().map_or(-1, |r| r.stream.as_raw_fd())
}

/// # Safety
/// The handle must remain live for the call.
#[no_mangle]
pub unsafe extern "C" fn prelude_global_stopping(host: &Running) -> bool {
    catch_unwind(|| host.stopping()).is_ok_and(|r| r.unwrap_or(false))
}

#[no_mangle]
pub extern "C" fn prelude_global_request_stop() -> bool {
    catch_unwind(|| query(true)).is_ok_and(|r| r.is_ok())
}

/// # Safety
/// Takes ownership of a handle returned by prelude_global_start, once.
#[no_mangle]
pub unsafe extern "C" fn prelude_global_stop(host: *mut Running) {
    if !host.is_null() {
        drop(Box::from_raw(host));
    }
}

#[no_mangle]
pub extern "C" fn prelude_global_probe() -> u8 {
    catch_unwind(|| query(false))
        .ok()
        .and_then(Result::ok)
        .unwrap_or(0)
}
