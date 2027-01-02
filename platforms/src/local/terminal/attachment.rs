//! A multiplexer can keep the PTY and the child alive after detaching.
use std::{
    collections::HashMap,
    fs,
    io::{BufRead, BufReader},
    os::unix::ffi::OsStrExt,
    path::{Path, PathBuf},
    process::{Command, Stdio},
    time::{Duration, Instant},
};

pub const CHECK: Duration = Duration::from_millis(100);

// tmux doesn't send the initial FocusIn and can disable all further
// reports. Only trust a focused, active pane with focus-events enabled.
// Query once without starting a server, changing its options or running
// a shell. A blocked server must not hold up the TUI.
pub fn tmux_focused() -> Option<bool> {
    let pane = std::env::var("TMUX_PANE").ok()?;
    pane.strip_prefix('%')?.parse::<u32>().ok()?;
    let mut child = Command::new("tmux")
        .args([
            "-N",
            "display-message",
            "-p",
            "-t",
            &pane,
            "#{focus-events} #{window_active} #{pane_active} #{client_flags}",
        ])
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .stdout(Stdio::piped())
        .spawn()
        .ok()?;
    let deadline = Instant::now() + CHECK;
    while child.try_wait().ok()?.is_none() {
        if Instant::now() >= deadline {
            let _ = child.kill();
            let _ = child.wait();
            return None;
        }
        std::thread::sleep(Duration::from_millis(2));
    }
    let output = child.wait_with_output().ok()?;
    let response = std::str::from_utf8(&output.stdout).ok()?.trim();
    let flags = response.strip_prefix("1 ")?;
    output.status.success().then(|| {
        flags
            .strip_prefix("1 1 ")
            .is_some_and(|flags| flags.split(',').any(|flag| flag == "focused"))
    })
}

/// Zellij can omit FocusOut when its last client disconnects. Track the
/// server's accepted socket, not the lifetime of the shell in the pane.
pub struct Attachment {
    peers: Vec<(PathBuf, PathBuf)>,
    next: Instant,
}

// Only follow this pane's own parent chain. Do not inspect command lines,
// environment, terminal data, or the contents of any socket.
fn server() -> Option<PathBuf> {
    let mut id = std::process::id();
    for _ in 0..32 {
        let dir = PathBuf::from(format!("/proc/{id}"));
        let status = fs::read_to_string(dir.join("status")).ok()?;
        let field = |key| {
            status
                .lines()
                .find_map(|s| s.strip_prefix(key))
                .map(str::trim)
        };
        if field("Name:")? == "zellij" {
            return Some(dir.join("fd"));
        }
        id = field("PPid:")?.parse().ok()?;
        if id <= 1 {
            break;
        }
    }
    None
}

impl Attachment {
    pub fn current() -> Option<Self> {
        // Called only on focus acquisition in a multiplexer, never by
        // a desktop input module. Restricted /proc falls back to CSI 1004.
        let peers = Self::peers(&server()?)?;
        Some(Self {
            peers,
            next: Instant::now() + CHECK,
        })
    }

    fn peers(dir: &Path) -> Option<Vec<(PathBuf, PathBuf)>> {
        let mut sockets = HashMap::new();
        for entry in fs::read_dir(dir).ok()?.flatten() {
            let fd = entry.path();
            if let Ok(link) = fs::read_link(&fd) {
                let target = link.as_os_str().as_bytes();
                if let Some(ino) = target
                    .strip_prefix(b"socket:[")
                    .and_then(|s| s.strip_suffix(b"]"))
                {
                    sockets.insert(ino.to_vec(), (fd, link));
                }
            }
        }
        // Only keep named stream sockets belonging to that server. Match
        // established connections to its listener, ignoring socket pairs
        // and connections to other services. Paths can contain spaces.
        let mut listeners = Vec::new();
        let mut clients = Vec::new();
        let table = BufReader::new(fs::File::open("/proc/self/net/unix").ok()?);
        for row in table.split(b'\n') {
            let row = row.ok()?;
            let mut columns = row.splitn(8, |&c| c == b' ').skip(3);
            if let (Some(flags), Some(b"0001"), Some(state), Some(ino), Some(path)) = (
                columns.next(),
                columns.next(),
                columns.next(),
                columns.next(),
                columns.next(),
            ) {
                if let Some(descriptor) = sockets.remove(ino) {
                    match (flags, state) {
                        (b"00010000", b"01") => listeners.push(path.to_vec()),
                        (_, b"03") => clients.push((path.to_vec(), descriptor)),
                        _ => {}
                    }
                }
            }
        }
        if listeners.is_empty() {
            return None;
        }
        Some(
            clients
                .into_iter()
                .filter_map(|(path, fd)| listeners.contains(&path).then_some(fd))
                .collect(),
        )
    }

    pub fn attached(&mut self) -> bool {
        if Instant::now() >= self.next {
            self.peers
                .retain(|(fd, target)| fs::read_link(fd).is_ok_and(|link| link == *target));
            self.next = Instant::now() + CHECK;
        }
        !self.peers.is_empty()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::net::{UnixListener, UnixStream};

    #[test]
    fn detach_closes_the_peer_even_when_the_server_is_still_running() {
        let path = std::env::temp_dir().join(format!("prelude peer {}", std::process::id()));
        let listener = UnixListener::bind(&path).unwrap();
        let _client = UnixStream::connect(&path).unwrap();
        let (peer, _) = listener.accept().unwrap();
        fs::remove_file(path).unwrap();
        let mut attachment = Attachment {
            peers: Attachment::peers(Path::new("/proc/self/fd")).unwrap(),
            next: Instant::now(),
        };
        assert!(attachment.attached());
        drop(peer);
        attachment.next = Instant::now();
        assert!(!attachment.attached());
    }
}
