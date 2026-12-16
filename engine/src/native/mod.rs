//! Read-only native input method resources and per-client composition.
mod correction;
mod data;
mod decode;
pub mod english;
mod initials;
mod model;
mod network;
mod spelling;
mod words;

pub use data::Resources;
pub use decode::Choice;

mod session;
pub use session::{key, ExitAction, Mode, Privacy, Session, PAGE};
pub mod ffi;

#[cfg(test)]
mod tests;
