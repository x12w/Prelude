//! Desktop display strings. Never pass candidate text, imported terms or typed
//! input to the lookup. Only application labels have entries.
use std::{
    collections::HashMap,
    ffi::{c_char, CStr, CString},
    sync::OnceLock,
};

pub(crate) const TAGS: [&str; 9] = ["zh", "en", "ja", "ko", "es", "fr", "de", "pt", "ru"];
const TABLE: &str = include_str!("ui.tsv");
type Catalog = HashMap<String, [CString; TAGS.len() - 1]>;

fn catalog() -> &'static Catalog {
    static LABELS: OnceLock<Catalog> = OnceLock::new();
    LABELS.get_or_init(|| {
        TABLE
            .lines()
            .skip(1)
            .filter_map(|row| {
                let mut cells = row.split('\t');
                let key = cells.next()?.replace("\\n", "\n");
                let values = cells
                    .map(|s| CString::new(s.replace("\\n", "\n").replace("\\s", " ")))
                    .collect::<Result<Vec<_>, _>>()
                    .ok()?;
                Some((key, values.try_into().ok()?))
            })
            .collect()
    })
}

pub(crate) fn resolve(value: i32, system: &str) -> i32 {
    if value == TAGS.len() as i32 {
        let base = system.split(['-', '_', '.', '@']).next().unwrap_or("");
        return TAGS
            .iter()
            .position(|tag| tag.eq_ignore_ascii_case(base))
            .unwrap_or(1) as i32;
    }
    if (0..TAGS.len() as i32).contains(&value) {
        value
    } else {
        0
    }
}

/// # Safety
/// system is NULL or a NUL-terminated language identifier provided by the host.
#[no_mangle]
pub unsafe extern "C" fn prelude_ui_locale(value: i32, system: *const c_char) -> i32 {
    let system = if system.is_null() {
        ""
    } else {
        CStr::from_ptr(system).to_str().unwrap_or("")
    };
    resolve(value, system)
}

/// CLI and terminal UI use the same preference as the graphical application.
/// Resolving "system" here also works without a desktop or active input host.
#[cfg(target_os = "linux")]
pub fn locale(setting: i32) -> i32 {
    let system = ["LC_ALL", "LC_MESSAGES", "LANG"]
        .iter()
        .find_map(|k| std::env::var(k).ok().filter(|v| !v.is_empty()))
        .unwrap_or_default();
    resolve(setting, &system)
}

#[cfg(target_os = "linux")]
pub fn display_language() -> i32 {
    let value = crate::default_directory()
        .and_then(|dir| crate::preferences::Preferences::read(&dir).ok())
        .and_then(|prefs| prefs.get("uiLanguage").ok())
        .unwrap_or(0);
    locale(value)
}

pub fn text(language: i32, key: &str) -> &str {
    label(language, key).unwrap_or(key)
}

/// The label in another language. `None` for Chinese, and for names that are
/// the same everywhere.
pub(crate) fn label(language: i32, key: &str) -> Option<&'static str> {
    let column = usize::try_from(language - 1).ok()?;
    catalog().get(key)?.get(column)?.to_str().ok()
}

/// # Safety
/// key must be NULL or a valid NUL-terminated UTF-8 string. Returns either
/// that same pointer or an immutable process-lifetime catalog entry.
#[no_mangle]
pub unsafe extern "C" fn prelude_ui_label(language: i32, key: *const c_char) -> *const c_char {
    if key.is_null() || !(1..TAGS.len() as i32).contains(&language) {
        return key;
    }
    CStr::from_ptr(key)
        .to_str()
        .ok()
        .and_then(|name| catalog().get(name))
        .map_or(key, |values| values[language as usize - 1].as_ptr())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn display_languages() {
        assert_eq!(resolve(9, "pt-BR"), 7);
        assert_eq!(resolve(9, "KO_kr.UTF-8"), 3);
        assert_eq!(resolve(0, "en"), 0);
        assert_eq!(resolve(9, "und"), 1);
        assert_eq!(resolve(123, "de"), 0);
        assert_eq!(
            TABLE.lines().next(),
            Some(format!("# {}", TAGS.join("\t")).as_str())
        );
        for label in ["分段选词", "五笔 86", "全键拼音", "英文预测", "键盘外观"] {
            assert!(catalog().contains_key(label), "missing {label}");
        }
        assert!(!catalog().keys().any(|key| key.contains("九键")));
        assert_eq!(catalog().len() + 1, TABLE.lines().count());
        for (key, entries) in catalog() {
            assert!(!key.is_empty());
            for label in entries {
                let value = label.to_str().unwrap();
                assert!(!value.trim().is_empty(), "{key}");
                assert_eq!(
                    key.matches('\n').count(),
                    value.matches('\n').count(),
                    "{key}"
                );
                // AppKit passes these static format strings to NSString.
                let args = |s: &str| {
                    s.split('%')
                        .skip(1)
                        .map(|a| {
                            if a.starts_with('@') {
                                0
                            } else if a.starts_with("lu") {
                                1
                            } else {
                                panic!("unexpected placeholder in {s}")
                            }
                        })
                        .collect::<Vec<_>>()
                };
                assert_eq!(args(key), args(value), "{key}");
            }
        }
        let key = CString::new("键盘外观").unwrap();
        unsafe {
            assert_eq!(
                CStr::from_ptr(prelude_ui_label(1, key.as_ptr()))
                    .to_str()
                    .unwrap(),
                "Appearance"
            );
            assert_eq!(prelude_ui_label(0, key.as_ptr()), key.as_ptr());
            assert!(prelude_ui_label(1, std::ptr::null()).is_null());
        }
    }
}
