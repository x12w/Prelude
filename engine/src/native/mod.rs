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
pub mod english;
pub(crate) mod exact;
mod initials;
mod ink;
mod model;
mod network;
mod phrases;
mod number;
mod segments;
mod spelling;
mod words;

pub use data::Resources;
pub use decode::Choice;

mod session;
pub use session::{key, ExitAction, Mode, Privacy, Session, PAGE};
pub mod ffi;

#[cfg(test)]
mod tests;
