//! Read-only native input method resources and per-client composition.
#[cfg(target_os = "linux")]
mod background;
mod calendar;
mod classics;
mod continuations;
mod correction;
mod data;
mod decode;
pub mod desktop;
mod dialogue;
mod editor;
pub mod english;
pub(crate) use shurufa_decoder::exact;
mod files;
pub use files::{PredictionFile, PredictionFiles};
mod initials;
mod ink;
mod load;
mod model;
mod network;
mod phrases;
mod prediction_rules;
mod runtime;
pub use runtime::PredictionRuntime;
mod number;
mod segments;
mod spelling;
mod words;

pub use data::{DictionaryId, Resources};
pub use decode::Choice;

mod host;
pub use host::Shared;

mod session;
pub use session::{key, ExitAction, InputSeat, Mode, Privacy, Session, Snapshot, PAGE};
pub mod ffi;

#[cfg(test)]
mod tests;
