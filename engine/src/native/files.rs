//! Late binding for independently replaceable data. This type knows only
//! the roles of the files, never profile locations, manifests or UI policy.
use std::{collections::BTreeMap, path::PathBuf};

pub use super::prediction_rules::PredictionFile;

#[derive(Clone)]
pub struct PredictionFiles {
    pub(super) base: PathBuf,
    // A path alone cannot identify content: hosts can recycle A/B slots.
    base_id: Option<String>,
    overrides: BTreeMap<PredictionFile, (PathBuf, String)>,
}

impl PredictionFiles {
    pub fn new(base: impl Into<PathBuf>) -> Self {
        Self {
            base: base.into(),
            base_id: None,
            overrides: BTreeMap::new(),
        }
    }

    /// Only immutable application assets lack a revision. A host that
    /// recycles directories must supply the verified manifest digest.
    pub fn versioned(base: impl Into<PathBuf>, digest: &str) -> Self {
        Self {
            base_id: Some(digest.to_owned()),
            ..Self::new(base)
        }
    }

    pub fn bind(&mut self, role: PredictionFile, path: impl Into<PathBuf>, digest: &str) {
        self.overrides
            .insert(role, (path.into(), digest.to_owned()));
    }

    pub(super) fn unchanged(&self, old: &Self, inputs: &[PredictionFile]) -> bool {
        self.base == old.base
            && self.base_id == old.base_id
            && inputs
                .iter()
                .all(|role| self.overrides.get(role) == old.overrides.get(role))
    }

    pub(super) fn path(&self, role: PredictionFile) -> PathBuf {
        self.overrides
            .get(&role)
            .map(|(path, _)| path.clone())
            .unwrap_or_else(|| self.base.join(role.name()))
    }

    pub(super) fn validate(&self) -> std::io::Result<()> {
        for (path, _) in self.overrides.values() {
            // Optional assets are required once explicitly selected.
            if !path.is_file() {
                return Err(super::data::invalid("missing prediction component"));
            }
        }
        Ok(())
    }
}
