//! The platform owns a single publisher. An editor borrows one generation
//! for an entire spelling, including segmentation, undo and background work.
use super::{data::Services, PredictionFiles, Resources};
use std::{
    cell::OnceCell,
    io,
    path::{Path, PathBuf},
    sync::{Arc, Mutex, RwLock},
};

struct Published {
    generation: u64,
    data: Arc<Resources>,
}

/// A runtime is local to one host, never a process-wide registry of file paths.
pub struct PredictionRuntime {
    pub(super) services: Arc<Services>,
    bundled: PathBuf,
    current: RwLock<Published>,
    // Serialize writers without blocking keyboard queries during validation.
    writer: Mutex<()>,
}

impl PredictionRuntime {
    pub fn load(dir: &Path) -> io::Result<Arc<Self>> {
        Self::open(dir, None)
    }

    /// A previously installed pack can be the first snapshot. English,
    /// handwriting and other host services still come from the application.
    /// The caller can retry with `load` if a selection is no longer usable.
    pub fn open(dir: &Path, selected: Option<&Path>) -> io::Result<Arc<Self>> {
        Self::open_files(dir, selected.map(PredictionFiles::new).as_ref())
    }

    pub fn open_files(dir: &Path, selected: Option<&PredictionFiles>) -> io::Result<Arc<Self>> {
        let data = match selected {
            Some(files) => Resources::read_files(files, Services::new(dir), true, None)?,
            None => Resources::load(dir)?,
        };
        Ok(Arc::new(Self {
            services: data.services.clone(),
            bundled: dir.to_owned(),
            current: RwLock::new(Published {
                generation: if selected.is_some() { 2 } else { 1 },
                data,
            }),
            writer: Mutex::new(()),
        }))
    }

    /// Read-only acquisition. No lock is held during decoding or file I/O.
    pub fn snapshot(&self) -> (u64, Arc<Resources>) {
        let current = self.current.read().unwrap_or_else(|e| e.into_inner());
        (current.generation, current.data.clone())
    }

    /// Blocking operation for a host's loader thread. None restores the
    /// packaged data. Failed loads leave both generation and data unchanged.
    pub fn reload(&self, dir: Option<&Path>) -> io::Result<u64> {
        self.replace(&PredictionFiles::new(dir.unwrap_or(&self.bundled)), false)
    }

    /// Component hosts supply verified content IDs. Imperative reloads
    /// above intentionally re-read even a directory at the same path.
    pub fn reload_files(&self, files: &PredictionFiles) -> io::Result<u64> {
        self.replace(files, true)
    }

    fn replace(&self, files: &PredictionFiles, reuse: bool) -> io::Result<u64> {
        let _writer = self.writer.lock().unwrap_or_else(|e| e.into_inner());
        let previous = reuse.then(|| self.snapshot().1);
        let data = Resources::read_files(files, self.services.clone(), true, previous.as_deref())?;
        drop(previous);
        let (generation, old) = {
            let mut current = self.current.write().unwrap_or_else(|e| e.into_inner());
            let generation = current.generation.wrapping_add(1).max(1);
            (
                generation,
                std::mem::replace(&mut *current, Published { generation, data }),
            )
        };
        drop(old);
        Ok(generation)
    }
}

/// The host can schedule a reload at a word boundary. This callback must
/// return promptly, without parsing models or waiting for another writer.
/// It is owned by the host and sessions, never by its own loading thread.
pub(super) type Check = Arc<dyn Fn(&Arc<PredictionRuntime>) + Send + Sync>;

/// One lightweight pin per input context. Idle contexts must not retain an
/// old dictionary forever. Standalone callers may keep a fixed snapshot.
pub(super) enum Binding {
    Fixed(Arc<Resources>),
    Live {
        runtime: Arc<PredictionRuntime>,
        check: Option<Check>,
        pin: OnceCell<Arc<Resources>>,
    },
}

impl Binding {
    pub(super) fn live(runtime: Arc<PredictionRuntime>, check: Option<Check>) -> Self {
        Self::Live {
            runtime,
            check,
            pin: OnceCell::new(),
        }
    }

    pub(super) fn get(&self) -> &Arc<Resources> {
        match self {
            Self::Fixed(data) => data,
            Self::Live {
                runtime,
                check,
                pin,
            } => pin.get_or_init(|| {
                if let Some(check) = check {
                    check(runtime);
                }
                runtime.snapshot().1
            }),
        }
    }

    pub(super) fn release(&mut self) {
        if let Self::Live { pin, .. } = self {
            pin.take();
        }
    }
}
