//! A whole pack is the base. Each override names one validated file in a
//! private A/B slot. The active marker remains the sole publication point.
//! One-line markers from older releases are a valid base without overrides.
use super::component_rules::{describe, PARTS};
use super::*;
use crate::extension_catalog::{Catalog, Detail, Item};
use shurufa_engine::native::{PredictionFile as Role, PredictionFiles};
use std::collections::BTreeMap;

fn role(key: &str) -> io::Result<Role> {
    PARTS
        .iter()
        .find(|(k, _)| *k == key)
        .map(|v| v.1)
        .ok_or_else(|| invalid("unknown prediction component"))
}

fn limit(role: Role) -> usize {
    catalog()
        .find(|v| v.0 == role.name())
        .expect("prediction catalogue")
        .2
}

fn folder(root: &Path, role: Role, slot: &str) -> PathBuf {
    root.join(format!("{}-{slot}", role.name()))
}

pub(super) struct Selection {
    pub slot: &'static str,
    pub hash: String,
}

impl Selection {
    fn parse(row: &str) -> io::Result<Self> {
        let (slot, hash) = row
            .split_once('\t')
            .filter(|(_, h)| valid_hash(h))
            .ok_or_else(|| invalid("bad prediction selection"))?;
        let slot = match slot {
            "a" => "a",
            "b" => "b",
            _ => return Err(invalid("bad prediction slot")),
        };
        Ok(Self {
            slot,
            hash: hash.into(),
        })
    }

    pub fn next(old: Option<&Self>) -> &'static str {
        if old.is_some_and(|s| s.slot == "a") {
            "b"
        } else {
            "a"
        }
    }
}

#[derive(Default)]
pub(super) struct Profile {
    pub base: Option<Selection>,
    parts: BTreeMap<Role, Selection>,
}

impl Profile {
    pub fn read(root: &Path) -> io::Result<Self> {
        let bytes = match read(&root.join(ACTIVE), (PARTS.len() + 1) * 96) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Self::default()),
            result => result?,
        };
        let mut rows = std::str::from_utf8(&bytes)
            .map_err(|_| invalid("bad prediction marker"))?
            .split('\n');
        let mut profile = Self::default();
        let base = rows.next().unwrap_or_default();
        if base != BUNDLED {
            profile.base = Some(Selection::parse(base)?);
        }
        for row in rows {
            let (key, selection) = row
                .split_once('\t')
                .ok_or_else(|| invalid("bad component row"))?;
            if profile
                .parts
                .insert(role(key)?, Selection::parse(selection)?)
                .is_some()
            {
                return Err(invalid("duplicate component"));
            }
        }
        Ok(profile)
    }

    fn encode(&self) -> String {
        let mut out = self
            .base
            .as_ref()
            .map_or_else(|| BUNDLED.to_owned(), |s| format!("{}\t{}", s.slot, s.hash));
        for &(key, role) in PARTS {
            if let Some(s) = self.parts.get(&role) {
                out += &format!("\n{key}\t{}\t{}", s.slot, s.hash);
            }
        }
        out
    }

    pub fn status(&self) -> String {
        self.selection_digest()
            .unwrap_or_else(|| BUNDLED.to_owned())
    }

    fn selection_digest(&self) -> Option<String> {
        if self.parts.is_empty() {
            return self.base.as_ref().map(|s| s.hash.clone());
        }
        // Physical A/B slots may change on reimport of the same bytes.
        // Expose a stable identity for the base plus verified overrides.
        let mut content = self
            .base
            .as_ref()
            .map_or_else(|| BUNDLED.to_owned(), |s| s.hash.clone());
        for &(key, role) in PARTS {
            if let Some(s) = self.parts.get(&role) {
                content += &format!("\n{key}\t{}", s.hash);
            }
        }
        Some(digest(content.as_bytes()))
    }

    pub fn base_path(&self, root: &Path) -> io::Result<Option<PathBuf>> {
        let Some(s) = &self.base else {
            return Ok(None);
        };
        let path = root.join(s.slot);
        if verify(&path, None)? != s.hash {
            return Err(invalid("prediction files differ from the selected pack"));
        }
        Ok(Some(path))
    }

    fn paths(&self, root: &Path, cold: bool) -> io::Result<BTreeMap<Role, PathBuf>> {
        let mut paths = BTreeMap::new();
        for (&role, s) in &self.parts {
            let directory = folder(root, role, s.slot);
            let path = directory.join(role.name());
            let result = check_directory(&directory)
                .and_then(|_| read(&path, limit(role)))
                .and_then(|bytes| {
                    if digest(&bytes) == s.hash {
                        Ok(())
                    } else {
                        Err(invalid("damaged prediction component"))
                    }
                });
            // A cold start can omit a damaged component. A live replacement
            // always rejects it, preserving the previous in-memory snapshot.
            if cold && result.is_err() {
                continue;
            }
            result?;
            paths.insert(role, path);
        }
        Ok(paths)
    }

    pub fn verify(&self, root: &Path) -> io::Result<()> {
        self.paths(root, false).map(drop)
    }

    pub fn resolve(&self, root: &Path, base: &Path, cold: bool) -> io::Result<PredictionFiles> {
        let paths = self.paths(root, cold)?;
        if cfg!(target_os = "ios") && !paths.is_empty() {
            phone_budget(base, &paths)?;
        }
        let mut files = self.files(base);
        for (role, path) in paths {
            files.bind(role, path, &self.parts[&role].hash);
        }
        Ok(files)
    }

    pub fn files(&self, base: &Path) -> PredictionFiles {
        match &self.base {
            Some(selection) => PredictionFiles::versioned(base, &selection.hash),
            None => PredictionFiles::new(base),
        }
    }

    pub fn customized(&self) -> bool {
        !self.parts.is_empty()
    }
}

// Check the effective set, including unmodified files of the base pack.
// The phone keeps the large exact-word record pool file-backed.
fn phone_budget(base: &Path, paths: &BTreeMap<Role, PathBuf>) -> io::Result<()> {
    let mut remaining = 42 << 20;
    for (name, required, max) in catalog_for(true) {
        let path = paths
            .iter()
            .find(|(r, _)| r.name() == name)
            .map_or_else(|| base.join(name), |(_, path)| path.clone());
        let meta = match path.metadata() {
            Err(err) if !required && err.kind() == io::ErrorKind::NotFound => continue,
            result => result?,
        };
        if !meta.is_file() || meta.len() == 0 || meta.len() > max as u64 {
            return Err(invalid("invalid phone component"));
        }
        if name != Role::Exact.name() {
            remaining = usize::checked_sub(remaining, meta.len() as usize)
                .ok_or_else(|| invalid("phone prediction budget exceeded"))?;
        }
    }
    Ok(())
}

// Settings hosts use the same list of component IDs and formats. Keep
// labels as UI catalogue keys, never translated text in a saved manifest.
pub(crate) fn component_catalog(user: &Path) -> io::Result<Catalog> {
    let directory = root(user);
    let profile = if exists(&directory)? {
        Profile::read(&directory)?
    } else {
        Profile::default()
    };
    let mut items = Vec::with_capacity(PARTS.len());
    for &(key, role) in PARTS {
        let (title, format) = describe(role);
        items.push(Item {
            key: key.into(),
            title: title.into(),
            detail: Detail::Prediction {
                format,
                digest: profile.parts.get(&role).map(|s| s.hash.clone()),
            },
        });
    }
    Ok(Catalog {
        entries: items,
        selection_digest: profile.selection_digest(),
    })
}

pub fn inventory(user: &Path) -> io::Result<String> {
    Ok(component_catalog(user)?.tsv())
}

pub fn parts(user: &Path) -> io::Result<String> {
    let root = root(user);
    if !exists(&root)? {
        return Ok(String::new());
    }
    let profile = Profile::read(&root)?;
    let mut rows = String::new();
    for &(key, role) in PARTS {
        if let Some(s) = profile.parts.get(&role) {
            rows += &format!("{key}\t{}\n", s.hash);
        }
    }
    Ok(rows)
}

pub(super) fn clear(root: &Path) {
    for &(_, role) in PARTS {
        for slot in ["a", "b"] {
            let _ = clean_part(&folder(root, role, slot), role);
        }
    }
}

fn clean_part(dir: &Path, role: Role) -> io::Result<()> {
    clean_files(dir, [role.name()])
}

/// A slot is a single local copy, never a link back to a file provider.
/// Only publish after parsing the entire effective set, including dependants.
pub fn component(
    user: &Path,
    bundled: &Path,
    key: &str,
    source: Option<&Path>,
) -> io::Result<String> {
    let role = role(key)?;
    if !bundled.is_absolute() {
        return Err(invalid("missing bundled data directory"));
    }
    let root = writable_root(user)?;
    let _writer = file::lock(&root.join("writer"))?;
    let mut profile = Profile::read(&root)?;
    let old = profile.parts.remove(&role);
    let base = profile.base_path(&root)?;
    let base = base.as_deref().unwrap_or(bundled);
    let mut staged = None;
    if let Some(path) = source {
        let bytes = read(path, limit(role))?;
        let slot = Selection::next(old.as_ref());
        let dest = folder(&root, role, slot);
        clean_part(&dest, role)?;
        claim(&dest)?;
        let copy = || -> io::Result<()> {
            create(&dest.join(role.name()), &bytes)?;
            #[cfg(unix)]
            File::open(&dest)?.sync_all()?;
            Ok(())
        };
        copy().inspect_err(|_| {
            let _ = clean_part(&dest, role);
        })?;
        staged = Some(dest);
        profile.parts.insert(
            role,
            Selection {
                slot,
                hash: digest(&bytes),
            },
        );
    } else if old.is_none() {
        return Ok(profile.status());
    }
    let result = profile
        .resolve(&root, base, false)
        .and_then(|files| Resources::validate_files(&files));
    if let Err(err) = result {
        if let Some(dest) = staged {
            let _ = clean_part(&dest, role);
        }
        return Err(err);
    }
    // A directory sync can fail after rename. Never clean a slot that
    // might already be referenced by the active marker.
    publish(&root.join(ACTIVE), &profile.encode())?;
    if let Some(old) = old {
        let _ = clean_part(&folder(&root, role, old.slot), role);
    }
    Ok(profile.status())
}
