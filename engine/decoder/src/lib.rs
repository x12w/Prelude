//! Input-method logic shared by native sessions and hosts with a separate
//! sentence model. No UI, editor, inference runtime or platform FFI.
#![forbid(unsafe_code)]

pub mod binary;
pub mod exact;
pub mod keys;
pub mod learning;
mod learning_rules;
pub mod review;
pub mod spelling;
pub use exact::terms;
