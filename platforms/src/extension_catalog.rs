//! Read-only extension lists shared by the CLI, settings and keyboard hosts.
//! Selection uses stable keys. Translated titles and list order are presentation.
use std::{
    ffi::{c_char, CString},
    fmt::Write,
};

pub(crate) enum Detail {
    Keyboard {
        version: u32,
        active: bool,
    },
    Prediction {
        format: &'static str,
        digest: Option<String>,
    },
}

pub(crate) struct Item {
    pub key: String,
    pub title: String,
    pub detail: Detail,
}

impl Item {
    fn active(&self) -> bool {
        match &self.detail {
            Detail::Keyboard { active, .. } => *active,
            Detail::Prediction { digest, .. } => digest.is_some(),
        }
    }
}

#[derive(Default)]
pub(crate) struct Catalog {
    pub entries: Vec<Item>,
    // An identity of the *same* selection used to enumerate the parts.
    // The built-in set and keyboard libraries do not carry a digest.
    pub selection_digest: Option<String>,
}

impl Catalog {
    fn selected(&self, preferred: &str) -> i32 {
        let items = &self.entries;
        let prediction = items
            .first()
            .is_some_and(|item| matches!(item.detail, Detail::Prediction { .. }));
        if prediction {
            if let Some(i) = items.iter().position(|item| item.key == preferred) {
                return i as i32;
            }
        }
        items
            .iter()
            .position(Item::active)
            .map_or(if prediction { 0 } else { -1 }, |i| i as i32)
    }

    // The text interface remains byte-compatible for existing CLI clients.
    pub fn tsv(&self) -> String {
        let mut rows = String::new();
        for item in &self.entries {
            let (key, title) = (&item.key, &item.title);
            match &item.detail {
                Detail::Keyboard { version, active } => {
                    writeln!(rows, "{}\t{key}\t{version}\t{title}", u8::from(*active))
                }
                Detail::Prediction { format, digest } => writeln!(
                    rows,
                    "{key}\t{title}\t{format}\t{}",
                    digest.as_deref().unwrap_or("-")
                ),
            }
            .unwrap();
        }
        rows
    }

    pub fn visit(&self, preferred: &str, mut visit: impl FnMut(&Extension)) -> State {
        for item in &self.entries {
            let (format, digest, version) = match &item.detail {
                Detail::Keyboard { version, .. } => ("", "", *version),
                Detail::Prediction { format, digest } => {
                    (*format, digest.as_deref().unwrap_or(""), 0)
                }
            };
            // Keys, display names and digests have already passed validation.
            let [key, title, format, digest] =
                [item.key.as_str(), &item.title, format, digest].map(|s| CString::new(s).unwrap());
            visit(&Extension {
                key: key.as_ptr(),
                title: title.as_ptr(),
                format: format.as_ptr(),
                digest: digest.as_ptr(),
                version,
                active: item.active().into(),
            });
        }
        let mut selection_digest = [0; 65];
        if let Some(hash) = &self.selection_digest {
            selection_digest[..64].copy_from_slice(hash.as_bytes());
        }
        State {
            selected: self.selected(preferred),
            readable: 1,
            selection_digest,
        }
    }
}

/// Borrowed only for the duration of the visitor. See prelude_platform.h.
#[repr(C)]
pub struct Extension {
    pub key: *const c_char,
    pub title: *const c_char,
    pub format: *const c_char,
    pub digest: *const c_char,
    pub version: u32,
    pub active: u32,
}

#[repr(C)]
pub struct State {
    pub selected: i32,
    pub readable: u32,
    pub selection_digest: [u8; 65],
}

#[cfg(test)]
mod tests {
    use super::*;

    fn part(key: &str, active: bool) -> Item {
        Item {
            key: key.into(),
            title: key.into(),
            detail: Detail::Prediction {
                format: "TSV",
                digest: active.then(|| "a".repeat(64)),
            },
        }
    }

    #[test]
    fn prefer_manual_key_only_for_components() {
        let available = Catalog {
            entries: vec![part("a", false), part("b", true), part("c", true)],
            selection_digest: Some("b".repeat(64)),
        };
        assert_eq!(available.selected("a"), 0);
        assert_eq!(available.selected("missing"), 1);
        assert_eq!(available.selected("c"), 2);
        let built_in = Catalog {
            entries: vec![part("a", false)],
            selection_digest: None,
        };
        assert_eq!(built_in.selected(""), 0);
        assert_eq!(built_in.visit("", |_| {}).selection_digest, [0; 65]);
        let mut keyboard = Catalog::default();
        assert_eq!(keyboard.selected(""), -1);
        for (key, active) in [("day", false), ("night", true)] {
            keyboard.entries.push(Item {
                key: key.into(),
                title: key.into(),
                detail: Detail::Keyboard { version: 1, active },
            });
            assert_eq!(keyboard.selected("day"), if active { 1 } else { -1 });
        }
    }
}
