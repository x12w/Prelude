//! One settings-page snapshot per list. Row indices never identify a write:
//! editors still submit the original method, code and text for revalidation.
use crate::{bundles, commands::string, directory, interests::Term, personal, word_pack};
use std::{
    ffi::{c_char, c_void, CStr, CString},
    panic::catch_unwind,
    path::Path,
};

// The two kinds of list never need both fields. A record key is computed
// once per snapshot even when the user filters the list repeatedly.
enum Detail {
    Note(CString),
    RecordKey(CString),
}

struct Entry {
    mode: CString,
    code: CString,
    text: CString,
    detail: Detail,
    label: &'static CStr,
    last: u64,
    count: u32,
    approved: bool,
    kind: u32,
    search: String,
}

// Dictionary parsers and the record validator reject embedded NULs.
// Cache both search forms once. Only dictionary readings can be joined.
impl From<Term<'_>> for Entry {
    fn from(term: Term<'_>) -> Self {
        let (kind, label) = match term.kind {
            "word" => (1, c"词语"),
            "phrase" => (2, c"短语"),
            _ => (3, c"特殊写法"),
        };
        let mut search = [term.text, term.reading, term.note]
            .join(" ")
            .to_lowercase();
        if term.reading.contains(char::is_whitespace) {
            search.push('\n');
            search.extend(
                term.reading
                    .to_lowercase()
                    .chars()
                    .filter(|c| !c.is_whitespace()),
            );
        }
        Self {
            mode: CString::default(),
            code: CString::new(term.reading).unwrap(),
            text: CString::new(term.text).unwrap(),
            detail: Detail::Note(CString::new(term.note).unwrap()),
            label,
            kind,
            search,
            count: 0,
            last: 0,
            approved: false,
        }
    }
}

impl From<personal::Record<'_>> for Entry {
    fn from(r: personal::Record<'_>) -> Self {
        Self {
            mode: CString::new(r.mode).unwrap(),
            code: CString::new(r.code).unwrap(),
            text: CString::new(r.text).unwrap(),
            detail: Detail::RecordKey(
                CString::new(personal::record_key(r.mode, r.code, r.text)).unwrap(),
            ),
            label: match r.review {
                2 => c"已训练",
                1 => c"待训练",
                _ => c"",
            },
            last: r.last,
            count: r.count,
            approved: r.review > 0,
            kind: 0,
            search: [r.mode, r.code, r.text].join(" ").to_lowercase(),
        }
    }
}

#[derive(Default)]
pub struct Index {
    rows: Vec<Entry>,
    version: u32,
    sample: CString,
    approved: usize,
    trained: usize,
    trained_at: u64,
}

impl Index {
    fn read(dir: &Path, list: &str, id: &str) -> Option<Self> {
        let mut index = Self::default();
        match (list, id) {
            ("interests", id) if !id.is_empty() => {
                bundles::glossary(dir, id, |t| index.rows.push(t.into())).ok()?;
            }
            ("words", "") => {
                if let Some((version, sample)) =
                    word_pack::glossary(dir, |t| index.rows.push(t.into())).ok()?
                {
                    index.version = version;
                    index.sample = CString::new(sample).ok()?;
                }
            }
            ("history" | "phrases", "") => {
                let table = if list == "history" {
                    let table = personal::Table::with_model(dir).ok()?;
                    (index.approved, index.trained) = table.training_counts();
                    index.trained_at = table.trained_at();
                    table
                } else {
                    personal::Table::read(dir, false).ok()?
                };
                index.rows = table.records().map(Entry::from).collect();
            }
            _ => return None,
        }
        Some(index)
    }

    fn matching<'a>(
        &'a self,
        text: &str,
        mode: &'a str,
        kind: u32,
    ) -> impl Iterator<Item = usize> + 'a {
        let q = text.trim().to_lowercase();
        self.rows.iter().enumerate().filter_map(move |(i, row)| {
            ((kind == 0 || kind == row.kind)
                && (mode.is_empty() || mode.as_bytes() == row.mode.as_bytes())
                && row.search.contains(&q))
            .then_some(i)
        })
    }
}

#[repr(C)]
#[derive(Default)]
pub struct Summary {
    pub index: *mut Index,
    pub count: usize,
    pub approved: usize,
    pub trained: usize,
    pub trained_at: u64,
    pub version: u32,
    pub sample: *const c_char,
}

#[repr(C)]
#[derive(Default)]
pub struct Row {
    pub mode: *const c_char,
    pub code: *const c_char,
    pub text: *const c_char,
    pub note: *const c_char,
    pub label: *const c_char,
    pub record_key: *const c_char,
    pub last: u64,
    pub count: u32,
    pub approved: u32,
}

/// # Safety
/// All strings are borrowed NUL-terminated UTF-8 or NULL.
#[no_mangle]
pub unsafe extern "C" fn prelude_entries_open(
    user: *const c_char,
    list: *const c_char,
    id: *const c_char,
) -> Summary {
    catch_unwind(|| {
        let data = Index::read(&directory(user)?, string(list, 16)?, string(id, 256)?)?;
        Some(Summary {
            count: data.rows.len(),
            approved: data.approved,
            trained: data.trained,
            trained_at: data.trained_at,
            version: data.version,
            sample: data.sample.as_ptr(),
            index: Box::into_raw(Box::new(data)),
        })
    })
    .ok()
    .flatten()
    .unwrap_or_default()
}

/// # Safety
/// Keep the snapshot alive while using the returned strings.
#[no_mangle]
pub unsafe extern "C" fn prelude_entries_at(index: *const Index, position: usize) -> Row {
    let Some(row) = index.as_ref().and_then(|index| index.rows.get(position)) else {
        return Row::default();
    };
    let (note, record_key) = match &row.detail {
        Detail::Note(note) => (note.as_c_str(), c""),
        Detail::RecordKey(key) => (c"", key.as_c_str()),
    };
    Row {
        mode: row.mode.as_ptr(),
        code: row.code.as_ptr(),
        text: row.text.as_ptr(),
        note: note.as_ptr(),
        record_key: record_key.as_ptr(),
        label: row.label.as_ptr(),
        last: row.last,
        count: row.count,
        approved: row.approved.into(),
    }
}

/// # Safety
/// Keep the index and borrowed UTF-8 strings live for the entire call.
#[no_mangle]
pub unsafe extern "C" fn prelude_entries_filter(
    index: *const Index,
    text: *const c_char,
    mode: *const c_char,
    kind: u32,
    select: Option<extern "C" fn(*mut c_void, usize)>,
    context: *mut c_void,
) {
    let _ = catch_unwind(|| {
        let select = select?;
        for i in index
            .as_ref()?
            .matching(string(text, 16384)?, string(mode, 64)?, kind)
        {
            select(context, i);
        }
        Some(())
    });
}

/// # Safety
/// Pass NULL or an open index exactly once, after all readers finish.
#[no_mangle]
pub unsafe extern "C" fn prelude_entries_close(index: *mut Index) {
    if !index.is_null() {
        drop(Box::from_raw(index));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn terms_match_readings_notes_and_kinds_without_changing_the_literal() {
        let items = [
            ("word", "语音画布", "yu yin hua bu", "声学工具"),
            ("phrase", "Speak OUT", "", "语音"),
            ("form", "Écran™", "", ""),
        ];
        let index = Index {
            rows: items
                .into_iter()
                .map(|(kind, text, reading, note)| {
                    Term {
                        kind,
                        text,
                        reading,
                        note,
                    }
                    .into()
                })
                .collect(),
            ..Index::default()
        };
        let find = |q: &str, k| index.matching(q, "", k).collect::<Vec<_>>();
        assert_eq!(find(" YuYinHUA ", 0), [0]);
        assert_eq!(find("声学", 1), [0]);
        assert_eq!(find("语音", 0), [0, 1]);
        assert_eq!(find("语音", 2), [1]);
        assert_eq!(find("speak out", 2), [1]);
        assert!(find("speakout", 2).is_empty());
        assert_eq!(find("éCRAN", 3), [2]);
        assert_eq!(index.rows[2].text.to_str().unwrap(), "Écran™");
        assert!(find("", 42).is_empty());
    }

    #[test]
    fn failed_open_never_reuses_or_exposes_an_incomplete_list() {
        assert!(Index::read(Path::new("."), "unknown", "").is_none());
        assert!(Index::read(Path::new("."), "history", "ignored").is_none());
        assert!(Index::read(Path::new("."), "interests", "").is_none());
        let empty = Index::default();
        assert!(unsafe { prelude_entries_at(&empty, 0) }.text.is_null());
        assert!(unsafe { prelude_entries_at(std::ptr::null(), 0) }
            .mode
            .is_null());
    }
}
