//! Local, explicitly selected Chinese prediction packs. The settings process
//! copies only known data files. IMEs see a tiny selection file and never
//! follow a source path, download data, or parse an upgrade in a key handler.
use crate::{
    catalog::{digest, invalid, valid_hash},
    file::{self, read},
};
use shurufa_engine::native::{PredictionFiles, Resources};
mod bindings;
mod component_rules;
pub(crate) use bindings::component_catalog;
pub use bindings::{component, inventory, parts};
use bindings::{Profile, Selection};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Write},
    path::{Path, PathBuf},
};

const INDEX: &str = "prediction.sha256";
const DIRECTORY: &str = "predictions-v1";
const OWNED: &str = ".prelude-slot";
pub(crate) const ACTIVE: &str = "active";
const BUNDLED: &str = "bundled";

fn catalog_for(phone: bool) -> impl Iterator<Item = (&'static str, bool, usize)> {
    include_str!("prediction-files.tsv")
        .lines()
        .map(move |row| {
            let mut columns = row.split('\t');
            let name = columns.next().unwrap();
            let group = columns.next().unwrap();
            let required = group == "base" || (phone && group == "nine");
            let mb = columns
                .nth(usize::from(phone))
                .unwrap()
                .parse::<usize>()
                .unwrap();
            (name, required, mb << 20)
        })
}

fn catalog() -> impl Iterator<Item = (&'static str, bool, usize)> {
    catalog_for(cfg!(target_os = "ios"))
}

fn create(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(path)?;
    file.write_all(bytes)?;
    file.sync_all()
}

/// Regenerate the ordered index from known file names. The supplied index
/// never contributes a path. Hash bytes and copy those same bytes once.
fn verify(dir: &Path, copy: Option<&Path>) -> io::Result<String> {
    verify_for(dir, copy, cfg!(target_os = "ios"))
}

fn verify_for(dir: &Path, copy: Option<&Path>, phone: bool) -> io::Result<String> {
    check_directory(dir)?;
    let index = read(&dir.join(INDEX), 2048)?;
    let mut actual = String::new();
    let mut remaining = if phone { 42 << 20 } else { usize::MAX };
    for (name, required, limit) in catalog_for(phone) {
        // The PXT1/PXT2 record pool stays file-backed in the keyboard
        // extension. Only this file has a separate size budget.
        let file_backed = name == "exact-zh.bin";
        let max = if file_backed {
            limit
        } else {
            limit.min(remaining)
        };
        let bytes = match read(&dir.join(name), max) {
            Err(e) if !required && e.kind() == io::ErrorKind::NotFound => continue,
            result => result?,
        };
        if !file_backed {
            remaining -= bytes.len();
        }
        actual.push_str(&digest(&bytes));
        actual.push_str("  ");
        actual.push_str(name);
        actual.push('\n');
        if let Some(dest) = copy {
            create(&dest.join(name), &bytes)?;
        }
    }
    if index != actual.as_bytes() {
        return Err(invalid("prediction inventory mismatch"));
    }
    if let Some(dest) = copy {
        create(&dest.join(INDEX), &index)?;
        #[cfg(unix)]
        File::open(dest)?.sync_all()?;
    }
    Ok(digest(&index))
}

fn check_directory(dir: &Path) -> io::Result<()> {
    if !dir.symlink_metadata()?.is_dir() {
        return Err(invalid("expected a prediction directory"));
    }
    Ok(())
}

pub(crate) fn root(user: &Path) -> PathBuf {
    user.join(DIRECTORY)
}

fn exists(root: &Path) -> io::Result<bool> {
    match check_directory(root) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        result => result.map(|()| true),
    }
}

fn writable_root(user: &Path) -> io::Result<PathBuf> {
    let dir = root(user);
    fs::create_dir_all(&dir)?;
    check_directory(&dir)?;
    Ok(dir)
}

pub fn status(user: &Path) -> io::Result<String> {
    let root = root(user);
    if !exists(&root)? {
        return Ok(BUNDLED.into());
    }
    Ok(Profile::read(&root)?.status())
}

/// For a settings worker. A status refresh in the keyboard only reads the
/// marker and must never call this full inventory check.
pub fn verified_status(user: &Path) -> io::Result<String> {
    let dir = root(user);
    with_selection(&dir, |profile, _| {
        profile.verify(&dir)?;
        Ok(profile.status())
    })
}

/// Hold the reader lock through parsing, so even two rapid installs cannot
/// recycle files underneath a loader. Dropping it never affects a snapshot.
fn with_selection<T>(
    root: &Path,
    load: impl FnOnce(&Profile, Option<&Path>) -> io::Result<T>,
) -> io::Result<T> {
    if !exists(root)? || !root.join(ACTIVE).try_exists()? {
        return load(&Profile::default(), None);
    }
    let lock = root.join(ACTIVE).with_extension("lock");
    if !lock.symlink_metadata()?.is_file() {
        return Err(invalid("invalid prediction lock"));
    }
    let guard = File::open(lock)?;
    guard.lock_shared()?;
    let profile = Profile::read(root)?;
    let path = profile.base_path(root)?;
    if path.is_none() && !profile.customized() {
        drop(guard);
    }
    load(&profile, path.as_deref())
}

pub(crate) fn with_files<T>(
    root: &Path,
    bundled: &Path,
    cold: bool,
    load: impl Fn(Option<&PredictionFiles>) -> io::Result<T>,
) -> io::Result<T> {
    with_selection(root, |profile, base| {
        if profile.customized() {
            let result = profile
                .resolve(root, base.unwrap_or(bundled), cold)
                .and_then(|files| load(Some(&files)));
            // On an app upgrade a previously compatible overlay may no
            // longer fit the new bundle. Try the unmodified base on startup.
            if !cold || result.is_ok() {
                return result;
            }
        }
        load(base.map(|path| profile.files(path)).as_ref())
    })
}

/// Slots are private to this feature. Never recursively delete a directory
/// or follow a symlink, even if another program has populated a slot.
fn clean(dir: &Path) -> io::Result<()> {
    clean_files(dir, catalog().map(|row| row.0).chain([INDEX]))
}

fn clean_files(dir: &Path, names: impl IntoIterator<Item = &'static str>) -> io::Result<()> {
    match dir.symlink_metadata() {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
        result => {
            if !result?.is_dir() {
                return Err(invalid("invalid prediction slot"));
            }
        }
    }
    // An interrupted copy may not have an index yet. Never remove files
    // from a directory we did not create, even if their names match ours.
    match read(&dir.join(OWNED), DIRECTORY.len()) {
        Ok(owner) if owner == DIRECTORY.as_bytes() => (),
        _ => return Err(invalid("unmanaged prediction slot")),
    }
    for name in names.into_iter().chain([OWNED]) {
        if let Err(e) = fs::remove_file(dir.join(name)) {
            if e.kind() != io::ErrorKind::NotFound {
                return Err(e);
            }
        }
    }
    fs::remove_dir(dir)
}

fn claim(dest: &Path) -> io::Result<()> {
    fs::create_dir(dest)?;
    create(&dest.join(OWNED), DIRECTORY.as_bytes()).inspect_err(|_| {
        let _ = fs::remove_dir(dest);
    })
}

/// Serialize imports separately from publishing. A new input process can
/// read the current pack while a slow provider copies the *other* slot.
/// Only the short marker change must wait for readers of the previous pack.
fn publish(marker: &Path, selection: &str) -> io::Result<()> {
    let _guard = file::lock(marker)?;
    file::replace(marker, |f| f.write_all(selection.as_bytes()))
}

pub fn install(user: &Path, source: &Path) -> io::Result<String> {
    let root = writable_root(user)?;
    let marker = root.join(ACTIVE);
    let _writer = file::lock(&root.join("writer"))?;
    let old = Profile::read(&root)?.base;
    let slot = Selection::next(old.as_ref());
    let dest = root.join(slot);
    clean(&dest)?;
    claim(&dest)?;
    let staged = verify(source, Some(&dest)).and_then(|hash| {
        Resources::validate_predictions(&dest)?;
        Ok(hash)
    });
    let hash = staged.inspect_err(|_| {
        let _ = clean(&dest);
    })?;
    publish(&marker, &format!("{slot}\t{hash}"))?;
    bindings::clear(&root);
    if let Some(old) = old {
        let _ = clean(&root.join(old.slot));
    }
    Ok(hash)
}

pub fn restore(user: &Path) -> io::Result<String> {
    let root = writable_root(user)?;
    let marker = root.join(ACTIVE);
    let _writer = file::lock(&root.join("writer"))?;
    publish(&marker, BUNDLED)?;
    bindings::clear(&root);
    // The published marker, not file deletion, determines the active set.
    for slot in ["a", "b"] {
        let _ = clean(&root.join(slot));
    }
    Ok(BUNDLED.into())
}

#[cfg(test)]
#[path = "prediction_tests.rs"]
mod tests;
