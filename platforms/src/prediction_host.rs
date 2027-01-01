//! Bind the initial snapshot without parsing the bundled Chinese models
//! twice. Desktop hosts watch later changes. A memory-constrained iOS
//! keyboard reopens its handle between presentations instead.
use crate::predictions;
use shurufa_engine::native::{PredictionRuntime, Shared};
use std::{io, path::Path};

pub(crate) fn open(bundled: &Path, user: Option<&Path>) -> io::Result<Shared> {
    let Some(user) = user else {
        return PredictionRuntime::load(bundled).map(Shared::new);
    };
    let root = predictions::root(user);
    #[cfg(not(target_os = "ios"))]
    let monitor = desktop::Monitor::new(root.join(predictions::ACTIVE), bundled.to_owned());
    let runtime = predictions::with_files(&root, bundled, true, |files| {
        PredictionRuntime::open_files(bundled, files)
    })
    .or_else(|_| PredictionRuntime::load(bundled))?;
    let handle = Shared::new(runtime);
    #[cfg(not(target_os = "ios"))]
    handle.observe_predictions(move |rt| monitor.check(rt));
    Ok(handle)
}

#[cfg(not(target_os = "ios"))]
mod desktop {
    use super::*;
    use crate::profile::{stamp, Stamp};
    use std::{
        path::PathBuf,
        sync::{Arc, Mutex},
        thread::{self, JoinHandle},
    };

    pub(super) struct Monitor {
        marker: PathBuf,
        bundled: PathBuf,
        state: Mutex<(Stamp, Option<JoinHandle<()>>)>,
    }

    impl Monitor {
        pub(super) fn new(marker: PathBuf, bundled: PathBuf) -> Self {
            let current = stamp(&marker);
            Self {
                marker,
                bundled,
                state: Mutex::new((current, None)),
            }
        }

        pub(super) fn check(&self, runtime: &Arc<PredictionRuntime>) {
            let Ok(mut state) = self.state.try_lock() else {
                return;
            };
            if state.1.as_ref().is_some_and(|t| !t.is_finished()) {
                return;
            }
            let current = stamp(&self.marker);
            if state.0 == current {
                return;
            }
            let root = self.marker.parent().unwrap().to_owned();
            let bundled = self.bundled.clone();
            let runtime = runtime.clone();
            let work = thread::Builder::new()
                .name("prelude-resources".into())
                .spawn(move || {
                    // A corrupt replacement keeps the last usable in-memory set.
                    // A new atomic marker schedules another attempt.
                    let _ = predictions::with_files(&root, &bundled, false, |files| match files {
                        Some(files) => runtime.reload_files(files),
                        None => runtime
                            .reload_files(&shurufa_engine::native::PredictionFiles::new(&bundled)),
                    });
                });
            if let Ok(work) = work {
                *state = (current, Some(work));
            }
        }
    }

    impl Drop for Monitor {
        fn drop(&mut self) {
            // Plugins may be unloaded immediately after their last session.
            let state = self.state.get_mut().unwrap_or_else(|e| e.into_inner());
            if let Some(work) = state.1.take() {
                let _ = work.join();
            }
        }
    }
}
