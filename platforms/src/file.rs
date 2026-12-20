//! A single writer replaces a whole file. Readers do not take this lock.
use crate::catalog::invalid;
use std::{
    fs::{self, File, OpenOptions},
    io,
    path::Path,
};

fn open_lock(path: &Path) -> io::Result<File> {
    fs::create_dir_all(path.parent().ok_or_else(|| invalid("missing directory"))?)?;
    let lock = OpenOptions::new()
        .create(true)
        .read(true)
        .write(true)
        .truncate(false)
        .open(path.with_extension("lock"))?;
    Ok(lock)
}
pub fn lock(path: &Path) -> io::Result<File> {
    let lock = open_lock(path)?;
    lock.lock()?;
    Ok(lock)
}

// A contended learning write may be skipped. Never stall the editor waiting
// for an import, export or another process to finish.
#[cfg(not(target_os = "ios"))]
pub fn try_lock(path: &Path) -> io::Result<File> {
    let lock = open_lock(path)?;
    lock.try_lock().map_err(io::Error::from)?;
    Ok(lock)
}

/// Caller holds the file's writer lock until the rename is complete.
pub fn replace(
    path: &Path,
    write_contents: impl FnOnce(&mut File) -> io::Result<()>,
) -> io::Result<()> {
    atomic(path, true, write_contents)
}

pub fn atomic(
    path: &Path,
    durable: bool,
    write_contents: impl FnOnce(&mut File) -> io::Result<()>,
) -> io::Result<()> {
    let tmp = path.with_extension("pending");
    // Writers own the exclusive lock while cleaning up interrupted work.
    match fs::remove_file(&tmp) {
        Ok(()) => (),
        Err(e) if e.kind() == io::ErrorKind::NotFound => (),
        Err(e) => return Err(e),
    }
    let mut options = OpenOptions::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.write(true).create_new(true).open(&tmp)?;
    let write = || -> io::Result<()> {
        write_contents(&mut file)?;
        if durable {
            file.sync_all()?;
        }
        drop(file);
        fs::rename(&tmp, path)?;
        #[cfg(unix)]
        if durable {
            if let Some(parent) = path.parent() {
                File::open(parent)?.sync_all()?;
            }
        }
        Ok(())
    };
    let result = write();
    if result.is_err() {
        let _ = fs::remove_file(tmp);
    }
    result
}
