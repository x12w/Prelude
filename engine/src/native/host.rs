//! Resources and host policies shared by local, C and service sessions.
use super::{PredictionRuntime, Session};
use std::{path::Path, sync::Arc};

pub struct Shared {
    runtime: Arc<PredictionRuntime>,
    check: std::sync::OnceLock<super::runtime::Check>,
    #[cfg(target_os = "linux")]
    worker: std::sync::OnceLock<Option<Arc<super::background::Worker>>>,
}

impl Shared {
    pub fn new(runtime: Arc<PredictionRuntime>) -> Self {
        Self {
            runtime,
            check: Default::default(),
            #[cfg(target_os = "linux")]
            worker: Default::default(),
        }
    }

    /// Every entry point observes the same hot-swap policy. The session
    /// keeps its own draft, privacy boundary and pinned generation.
    pub fn session(&self, touch: bool, light: bool) -> Session {
        Session::observed(
            self.runtime.clone(),
            touch,
            light,
            self.check.get().cloned(),
        )
    }

    #[cfg(target_os = "linux")]
    pub(super) fn worker(&self) -> Option<&Arc<super::background::Worker>> {
        self.worker
            .get_or_init(super::background::Worker::start)
            .as_ref()
    }

    /// Called during host initialization before any input contexts exist.
    pub fn predictions(&self) -> &PredictionRuntime {
        &self.runtime
    }
    pub fn observe_predictions(
        &self,
        check: impl Fn(&Arc<PredictionRuntime>) + Send + Sync + 'static,
    ) {
        let _ = self.check.set(Arc::new(check));
    }

    pub fn configure_desktop(&self, desktop: impl super::desktop::Desktop + 'static) {
        let _ = self.runtime.services.desktop.set(Box::new(desktop));
    }
    pub fn symbol_names(&self, code: &str) -> impl Iterator<Item = (&str, &str)> {
        self.runtime.services.assist.symbol_names(code)
    }
    pub fn expressions(&self, key: &str) -> Vec<String> {
        self.runtime.services.assist.lookup(key)
    }
    pub fn reading(&self, word: &str) -> Option<&str> {
        self.runtime.services.assist.reading(word)
    }

    pub fn handwritten(&self, points: &[f32]) -> Option<Vec<char>> {
        self.runtime.services.assist.handwritten(points)
    }

    pub fn configure_undo_pick(&self, enabled: impl Fn() -> bool + Send + Sync + 'static) {
        let _ = self.runtime.services.undo_pick.set(Box::new(enabled));
    }

    pub fn configure_exits(
        &self,
        read: impl Fn(bool) -> super::ExitAction + Send + Sync + 'static,
    ) {
        let _ = self.runtime.services.exits.set(Box::new(read));
    }

    /// Called once by the platform loader before handing this handle to an IME.
    pub fn configure_english(
        &self,
        path: std::path::PathBuf,
        reader: fn(&Path) -> std::io::Result<super::english::English>,
    ) {
        self.runtime.services.english.configure(path, reader);
    }
}
