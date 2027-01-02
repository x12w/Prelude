//! Mutual exclusion between a Linux terminal running Prelude and its outer IME.
//! Never change the desktop seat's language. A vacant file has no meaning.
use std::{
    env,
    fs::{self, File, OpenOptions},
    os::{
        fd::AsRawFd,
        unix::fs::{MetadataExt, OpenOptionsExt},
    },
    path::{Path, PathBuf},
    sync::OnceLock,
};

fn display() -> Option<PathBuf> {
    let wayland = env::var_os("WAYLAND_DISPLAY").filter(|s| !s.is_empty());
    let x11 = env::var_os("DISPLAY").filter(|s| !s.is_empty());
    let name = wayland.or(x11)?;
    let dir = PathBuf::from(env::var_os("XDG_RUNTIME_DIR")?);
    if !dir.is_absolute() {
        return None;
    }
    // An absolute Wayland socket path and its relative spelling denote
    // the same display. Keep the filename a single path component.
    let name = Path::new(&name);
    let name = name
        .strip_prefix(&dir)
        .unwrap_or(name)
        .as_os_str()
        .as_encoded_bytes();
    if name.is_empty() || name.len() > 108 {
        return None;
    }
    let suffix: String = name.iter().map(|b| format!("{b:02x}")).collect();
    Some(dir.join(format!("prelude-tui-{suffix}")))
}

fn open(path: &Path) -> Option<File> {
    // SAFETY: geteuid takes no arguments.
    let uid = unsafe { libc::geteuid() };
    let dir = fs::symlink_metadata(path.parent()?).ok()?;
    if !dir.is_dir() || dir.uid() != uid || dir.mode() & 0o077 != 0 {
        return None;
    }
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
        .ok()?;
    let meta = file.metadata().ok()?;
    (meta.is_file() && meta.uid() == uid && meta.mode() & 0o077 == 0 && meta.nlink() == 1)
        .then_some(file)
}

fn lock(file: &File, operation: libc::c_int, kind: libc::c_int) -> Option<libc::c_int> {
    // SAFETY: zero initializes the unused fields, including the offset,
    // length (through EOF) and pid. fcntl borrows the file and the record.
    let mut range: libc::flock = unsafe { std::mem::zeroed() };
    range.l_type = kind as _;
    range.l_whence = libc::SEEK_SET as _;
    let ok = unsafe { libc::fcntl(file.as_raw_fd(), operation, &mut range) };
    (ok == 0).then_some(range.l_type.into())
}

/// The outer foreground TTY holds this only while its pane has focus.
/// Independent reader locks tolerate either ordering of focus-out/in.
/// Close, including abnormal process exit, releases the lock in the kernel.
pub struct Focus(File);

impl Focus {
    pub fn for_display() -> Option<Self> {
        open(&display()?).map(Self)
    }

    pub fn descriptor(&self) -> libc::c_int {
        self.0.as_raw_fd()
    }

    pub fn set(&self, focused: bool) {
        let kind = if focused {
            libc::F_RDLCK
        } else {
            libc::F_UNLCK
        };
        if lock(&self.0, libc::F_OFD_SETLK, kind).is_some() && focused {
            // Wake a desktop popup even if the next event is not a key
            // (e.g. a mouse click in a Zellij pane). The timestamp itself
            // carries no state. A listener must recheck the live lock.
            let _ = self.0.set_modified(std::time::SystemTime::now());
        }
    }
}

fn marker() -> Option<&'static File> {
    static FILE: OnceLock<Option<File>> = OnceLock::new();
    FILE.get_or_init(|| open(&display()?)).as_ref()
}

/// Borrowed descriptor. Watch this inode, never a replacement by name.
#[no_mangle]
pub extern "C" fn prelude_tui_marker() -> libc::c_int {
    marker().map_or(-1, AsRawFd::as_raw_fd)
}

/// Desktop key filters use one non-blocking query. No IPC with the TUI,
/// shell, input engine or compositor, even if one of them is stalled.
#[no_mangle]
pub extern "C" fn prelude_tui_focused() -> bool {
    marker().is_some_and(|f| lock(f, libc::F_GETLK, libc::F_WRLCK) == Some(libc::F_RDLCK))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::{symlink, PermissionsExt};

    #[test]
    fn focus_follows_the_handle_not_the_path() {
        let dir = env::temp_dir().join(format!("prelude-focus-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        fs::set_permissions(&dir, fs::Permissions::from_mode(0o700)).unwrap();
        let path = dir.join("display");
        let probe = open(&path).unwrap();
        let active = || lock(&probe, libc::F_GETLK, libc::F_WRLCK) == Some(libc::F_RDLCK);
        let first = Focus(open(&path).unwrap());
        let second = Focus(open(&path).unwrap());
        assert!(!active());
        first.set(true);
        assert!(active());
        second.set(true);
        first.set(false);
        assert!(active());
        drop(second);
        assert!(!active());
        let link = dir.join("link");
        symlink(&path, &link).unwrap();
        assert!(open(&link).is_none());
        fs::set_permissions(&path, fs::Permissions::from_mode(0o644)).unwrap();
        assert!(open(&path).is_none());
        fs::remove_dir_all(dir).unwrap();
    }
}
