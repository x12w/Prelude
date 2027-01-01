//! Keyboard extensions live in two independent, bounded catalogues. The
//! active ID and its validated documents are published in one rename, so a
//! renderer never observes an ID pointing at a missing file.
mod format;
mod layout;
mod rules;
pub use layout::{
    prelude_layout_apply, prelude_layout_close, prelude_layout_has, prelude_layout_open,
};
#[cfg(test)]
mod tests;

use crate::{
    catalog::{digest, invalid},
    directory,
    extension_catalog::{Catalog, Detail, Item},
    file,
};
pub use format::Style;
use format::{Entry, Kind};
use std::{
    ffi::c_char,
    fs,
    io::{self, Write},
    panic::catch_unwind,
    path::{Path, PathBuf},
    sync::Mutex,
};

const CAPACITY: usize = rules::MAX_ENTRIES;
const SIZE: usize = (format::LIMIT + 1) * CAPACITY + 128;

#[derive(Default)]
struct Shelf {
    entries: Vec<Entry>,
    selected: Option<String>,
}

fn path(root: &Path, kind: Kind) -> PathBuf {
    root.join(format!("keyboard-{}.v1", kind.key()))
}

impl Shelf {
    fn read(path: &Path, kind: Kind) -> io::Result<Self> {
        let bytes = match file::read(path, SIZE) {
            Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(Self::default()),
            result => result?,
        };
        let damaged = || invalid("damaged keyboard catalogue");
        let (hash, body) = std::str::from_utf8(&bytes)
            .ok()
            .and_then(|s| s.split_once('\n'))
            .ok_or_else(damaged)?;
        if hash != digest(body.as_bytes()) {
            return Err(damaged());
        }
        let (id, documents) = body.split_once('\n').ok_or_else(damaged)?;
        let mut shelf = Self::default();
        if !documents.is_empty() {
            let documents = documents.strip_suffix('\n').ok_or_else(damaged)?;
            for raw in documents.split("\n\n") {
                if shelf.entries.len() == CAPACITY {
                    return Err(damaged());
                }
                let entry = format::parse(kind, format!("{raw}\n").as_bytes())?;
                if shelf.index(&entry.id).is_some() {
                    return Err(damaged());
                }
                shelf.entries.push(entry);
            }
        }
        if id != "-" {
            if shelf.index(id).is_none() {
                return Err(damaged());
            }
            shelf.selected = Some(id.into());
        }
        Ok(shelf)
    }

    fn index(&self, id: &str) -> Option<usize> {
        self.entries.iter().position(|e| e.id == id)
    }

    fn active(&self) -> Option<&Entry> {
        self.index(self.selected.as_deref()?)
            .map(|i| &self.entries[i])
    }

    fn catalog(&self) -> Catalog {
        Catalog {
            selection_digest: None,
            entries: self
                .entries
                .iter()
                .map(|entry| Item {
                    key: entry.id.clone(),
                    title: entry.name.clone(),
                    detail: Detail::Keyboard {
                        version: entry.version,
                        active: self.selected.as_ref() == Some(&entry.id),
                    },
                })
                .collect(),
        }
    }

    fn install(&mut self, new: Entry) -> io::Result<()> {
        let id = new.id.clone();
        if let Some(index) = self.index(&id) {
            let old = &self.entries[index];
            if old.version > new.version
                || (old.version == new.version && old.document != new.document)
            {
                return Err(invalid("version conflict"));
            }
            self.entries[index] = new;
        } else if self.entries.len() < CAPACITY {
            self.entries.push(new);
        } else {
            return Err(invalid("keyboard catalogue full"));
        }
        self.selected = Some(id);
        Ok(())
    }

    fn save(&self, path: &Path) -> io::Result<()> {
        if self.entries.is_empty() {
            return match fs::remove_file(path) {
                Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(()),
                result => result,
            };
        }
        let mut body = format!("{}\n", self.selected.as_deref().unwrap_or("-"));
        for (i, entry) in self.entries.iter().enumerate() {
            if i != 0 {
                body.push('\n');
            }
            body.push_str(&entry.document);
        }
        let hash = digest(body.as_bytes());
        file::replace(path, |out| write!(out, "{hash}\n{body}"))
    }
}

fn parse_kind(kind: &str) -> io::Result<Kind> {
    Ok(match kind {
        "layout" => Kind::Layout,
        "style" => Kind::Style,
        _ => return Err(invalid("unknown extension kind")),
    })
}

pub(crate) fn catalog(root: &Path, kind: &str) -> io::Result<Catalog> {
    let kind = parse_kind(kind)?;
    Ok(Shelf::read(&path(root, kind), kind)?.catalog())
}

/// A list row is "active TAB id TAB version TAB name LF". Mutations return
/// the new list, including an empty successful result after last removal.
pub fn command(root: &Path, kind: &str, op: &str, arg: &str) -> io::Result<String> {
    let kind = parse_kind(kind)?;
    let path = path(root, kind);
    match op {
        "list" if arg.is_empty() => return Ok(Shelf::read(&path, kind)?.catalog().tsv()),
        "active" if arg.is_empty() => {
            return Ok(Shelf::read(&path, kind)?
                .active()
                .map(|e| e.document.clone())
                .unwrap_or_default())
        }
        _ => (),
    }
    // Parse the exact bytes that will be published before taking the lock.
    let entry = match op {
        "install" | "check" if Path::new(arg).is_absolute() => {
            let entry = format::parse(kind, &file::read(Path::new(arg), format::LIMIT)?)?;
            if op == "check" {
                // Format validation is independent of the local shelf. Never
                // create a directory or lock file just to inspect a document.
                let hash = digest(entry.document.as_bytes());
                return Ok(format!(
                    "{}\t{}\t{}\t{hash}\n",
                    entry.id, entry.version, entry.name
                ));
            }
            Some(entry)
        }
        "pause" | "reset" if arg.is_empty() => None,
        "activate" | "remove" if !arg.is_empty() => None,
        _ => return Err(invalid("invalid extension action or argument")),
    };
    let _lock = file::lock(&path)?;
    if op == "reset" {
        // The normal UI offers this separately, only for a damaged catalogue.
        Shelf::default().save(&path)?;
        return Ok(String::new());
    }
    let mut shelf = Shelf::read(&path, kind)?;
    if let Some(entry) = entry {
        shelf.install(entry)?;
    } else if op == "pause" {
        shelf.selected = None;
    } else {
        let index = shelf
            .index(arg)
            .ok_or_else(|| invalid("unknown extension"))?;
        if op == "remove" {
            shelf.entries.remove(index);
            if shelf.selected.as_deref() == Some(arg) {
                shelf.selected = None;
            }
        } else {
            shelf.selected = Some(arg.to_owned());
        }
    }
    shelf.save(&path)?;
    Ok(shelf.catalog().tsv())
}

struct Cached {
    path: PathBuf,
    stamp: file::Stamp,
    style: Style,
}

pub(crate) fn current_style(root: &Path) -> Style {
    // Single bounded entry, no per-keystroke parsing, private to this process.
    static CACHE: Mutex<Option<Cached>> = Mutex::new(None);
    let path = path(root, Kind::Style);
    let mut cache = CACHE.lock().unwrap_or_else(|e| e.into_inner());
    let stamp = file::stamp(&path);
    if let Some(c) = cache
        .as_ref()
        .filter(|c| c.path == path && c.stamp == stamp)
    {
        return c.style;
    }
    let style = stamp
        .and_then(|_| Shelf::read(&path, Kind::Style).ok())
        .and_then(|s| s.active()?.style)
        .unwrap_or_default();
    *cache = Some(Cached { path, stamp, style });
    style
}

/// # Safety
/// user must be a borrowed NUL-terminated UTF-8 path or NULL. The caller
/// owns the returned value. A disabled style uses the built-in appearance.
#[no_mangle]
pub unsafe extern "C" fn prelude_keyboard_style(user: *const c_char) -> Style {
    catch_unwind(|| {
        directory(user)
            .map(|dir| current_style(&dir))
            .unwrap_or_default()
    })
    .unwrap_or_default()
}
