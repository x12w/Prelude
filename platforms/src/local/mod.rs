//! Local input service. The host owns policy and data, connections own
//! editor state. No GUI or system service is needed for this transport.
#[cfg(windows)]
mod desk;
#[cfg(target_os = "linux")]
mod global;
#[cfg(target_os = "linux")]
mod link;
#[cfg(windows)]
pub mod pipe;
pub mod protocol;
#[cfg(target_os = "linux")]
pub mod settings;
#[cfg(unix)]
pub mod socket;
pub mod theme;
#[cfg(target_os = "linux")]
pub mod tui;

use shurufa_engine::native::Shared;
use std::{
    io,
    path::{Path, PathBuf},
    sync::Arc,
};

pub struct Host {
    engine: Shared,
    seat: Arc<protocol::Seat>,
    theme: Arc<theme::Source>,
    allow_learning: bool,
}

impl Host {
    pub fn open(data: &Path, user: Option<PathBuf>, allow_learning: bool) -> io::Result<Self> {
        let theme = Arc::new(theme::Source::new(user.as_deref()));
        Ok(Self {
            engine: crate::open_input(data, user)?,
            seat: Arc::default(),
            theme,
            allow_learning,
        })
    }

    pub fn editor(&self) -> protocol::Editor {
        protocol::Editor::new(self)
    }
}
