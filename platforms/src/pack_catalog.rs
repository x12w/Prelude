//! Desktop language and interest lists. The UI owns the displayed rows,
//! while this immutable index answers subsequent searches without any I/O.
use crate::{bundles, commands::string, directory, interface::TAGS};
use std::{
    ffi::{c_char, c_void, CString},
    fmt::Write,
    panic::catch_unwind,
};

#[derive(Default)]
pub(crate) struct Pack {
    pub id: String,
    pub locale: String,
    pub title: String,
    pub group: String,
    pub description: String,
    pub bytes: usize,
    pub count: u32,
    pub remote: u32,
    pub local: u64,
    pub enabled: bool,
    pub channel: String,
    pub available: bool,
}

impl Pack {
    fn newer(&self) -> bool {
        self.local != 0 && self.available && u64::from(self.remote) > self.local
    }

    fn state(&self) -> &'static str {
        match (self.local, self.available, self.enabled) {
            (0, false, _) => "不可用",
            (0, true, _) => "未下载",
            (_, _, true) => "已启用",
            _ => "已停用",
        }
    }

    fn version(&self) -> String {
        let mut value = if self.local == 0 {
            "—".into()
        } else {
            format!("v{}", self.local)
        };
        if self.remote != 0 && self.local != u64::from(self.remote) {
            write!(value, " → v{}", self.remote).unwrap();
        }
        value
    }

    fn visit(&self, visit: Visit, context: *mut c_void) -> Option<()> {
        let version = self.version();
        let [key, locale, title, group, description, channel, state, version] = [
            self.id.as_str(),
            &self.locale,
            &self.title,
            &self.group,
            &self.description,
            &self.channel,
            self.state(),
            &version,
        ]
        .map(CString::new);
        let (key, locale, title, group) = (key.ok()?, locale.ok()?, title.ok()?, group.ok()?);
        let (description, channel, state, version) =
            (description.ok()?, channel.ok()?, state.ok()?, version.ok()?);
        visit(
            context,
            &Row {
                key: key.as_ptr(),
                locale: locale.as_ptr(),
                title: title.as_ptr(),
                group: group.as_ptr(),
                description: description.as_ptr(),
                channel: channel.as_ptr(),
                state: state.as_ptr(),
                version: version.as_ptr(),
                local: self.local,
                remote: self.remote,
                count: self.count,
                kib: self.bytes.div_ceil(1024) as u32,
                enabled: self.enabled.into(),
                available: self.available.into(),
                newer: self.newer().into(),
            },
        );
        Some(())
    }
}

// Preserve the established CLI wire format, including the unlocalized group.
pub(crate) fn tsv(items: &[Pack]) -> String {
    let mut text = String::new();
    for p in items {
        writeln!(
            text,
            "{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}",
            p.id,
            p.locale,
            p.title,
            p.group,
            p.description,
            p.bytes,
            p.count,
            p.remote,
            p.local,
            u8::from(p.enabled),
            p.channel,
            u8::from(p.available)
        )
        .unwrap();
    }
    text
}

struct SearchRow {
    id: String,
    group: String,
    language: Option<usize>,
    text: String,
    installed: bool,
    newer: bool,
}

impl From<Pack> for SearchRow {
    fn from(p: Pack) -> Self {
        let tag = p.locale.split(['-', '_']).next().unwrap_or("");
        let language = TAGS.iter().position(|t| t.eq_ignore_ascii_case(tag));
        let text = [&p.id, &p.locale, &p.title, &p.group, &p.description]
            .map(String::as_str)
            .join(" ")
            .to_lowercase();
        Self {
            installed: p.local > 0,
            newer: p.newer(),
            language,
            text,
            id: p.id,
            group: p.group,
        }
    }
}

pub struct Index {
    languages: bool,
    rows: Vec<SearchRow>,
}

impl Index {
    fn matching(
        &self,
        query: &str,
        language: usize,
        group: &str,
        scope: u32,
        mut select: impl FnMut(usize),
    ) {
        let q = query.trim().to_lowercase();
        // A language shortcut such as "ja" selects its exact entry. Two
        // Chinese characters ("日语") must still perform a normal search.
        let exact = self.languages && q.len() == 2 && self.rows.iter().any(|r| r.id == q);
        for (i, row) in self.rows.iter().enumerate() {
            if (scope == 1 && !row.installed)
                || (scope == 2 && !row.newer)
                || (language != 0 && row.language != Some(language - 1))
                || (!group.is_empty() && row.group != group)
            {
                continue;
            }
            let matches = if exact {
                row.id == q
            } else {
                row.text.contains(&q)
            };
            if matches {
                select(i);
            }
        }
    }
}

#[repr(C)]
pub struct Row {
    pub key: *const c_char,
    pub locale: *const c_char,
    pub title: *const c_char,
    pub group: *const c_char,
    pub description: *const c_char,
    pub channel: *const c_char,
    pub state: *const c_char,
    pub version: *const c_char,
    pub local: u64,
    pub remote: u32,
    pub count: u32,
    pub kib: u32,
    pub enabled: u32,
    pub available: u32,
    pub newer: u32,
}
type Visit = extern "C" fn(*mut c_void, *const Row);

/// # Safety
/// Strings are borrowed UTF-8 or NULL. Copy the row during each callback.
/// A NULL result means that the caller must discard any rows already copied.
#[no_mangle]
pub unsafe extern "C" fn prelude_packs_open(
    user: *const c_char,
    family: *const c_char,
    channel: *const c_char,
    language_group: *const c_char,
    visit: Option<Visit>,
    context: *mut c_void,
) -> *mut Index {
    catch_unwind(|| {
        let visit = visit?;
        let family = string(family, 16)?;
        let label = string(language_group, 1024)?;
        let items = bundles::list(&directory(user)?, family, string(channel, 16)?).ok()?;
        let languages = family == "languages";
        let mut rows = Vec::with_capacity(items.len());
        for mut p in items {
            if languages && !label.is_empty() {
                p.group = label.into();
            }
            p.visit(visit, context)?;
            rows.push(p.into());
        }
        Some(Box::into_raw(Box::new(Index { languages, rows })))
    })
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null_mut())
}

/// # Safety
/// index is live or NULL. Text and group are borrowed UTF-8 or NULL.
/// Never close the index inside the synchronous callback.
#[no_mangle]
pub unsafe extern "C" fn prelude_packs_filter(
    index: *const Index,
    text: *const c_char,
    language: u32,
    group: *const c_char,
    scope: u32,
    select: Option<extern "C" fn(*mut c_void, usize)>,
    context: *mut c_void,
) {
    let _ = catch_unwind(|| {
        let select = select?;
        if language as usize > TAGS.len() || scope > 2 {
            return None;
        }
        index.as_ref()?.matching(
            string(text, 16384)?,
            language as usize,
            string(group, 4096)?,
            scope,
            |i| select(context, i),
        );
        Some(())
    });
}

/// # Safety
/// Pass NULL or a live pointer returned by prelude_packs_open exactly once.
#[no_mangle]
pub unsafe extern "C" fn prelude_packs_close(index: *mut Index) {
    if !index.is_null() {
        drop(Box::from_raw(index));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn example(id: &str, local: u64, remote: u32, available: bool) -> Pack {
        Pack {
            id: id.into(),
            locale: "ja-JP".into(),
            title: "日本語".into(),
            group: "语言包".into(),
            description: "日语 · Romaji".into(),
            bytes: 1025,
            count: 3,
            remote,
            local,
            enabled: true,
            channel: "stable".into(),
            available,
        }
    }

    #[test]
    fn blocked_update_is_not_an_offer_and_preserves_the_local_selection() {
        let mut item = example("ja", 1, 9, false);
        assert_eq!(item.state(), "已启用");
        assert_eq!(item.version(), "v1 → v9");
        assert!(!item.newer());
        assert_eq!(
            tsv(&[example("ja", 1, 9, false)]),
            "ja\tja-JP\t日本語\t语言包\t日语 · Romaji\t1025\t3\t9\t1\t1\tstable\t0\n"
        );
        item.enabled = false;
        assert_eq!(item.state(), "已停用");
        item.local = 0;
        assert_eq!(item.state(), "不可用");
        item.available = true;
        assert_eq!(item.state(), "未下载");
        assert!(!item.newer());
        item.local = u64::from(u32::MAX);
        assert!(!item.newer());
        item.local = 2;
        assert!(item.newer());
    }

    #[test]
    fn filter_is_stable_and_language_shortcuts_do_not_hide_two_character_titles() {
        let rows = vec![
            example("ja", 1, 2, true).into(),
            example("other", 1, 2, false).into(),
            example("third", 0, 3, true).into(),
        ];
        let index = Index {
            languages: true,
            rows,
        };
        let matches = |q, lang, group, scope| {
            let mut ids = vec![];
            index.matching(q, lang, group, scope, |i| ids.push(i));
            ids
        };
        assert_eq!(matches(" JA ", 0, "", 0), [0]);
        assert_eq!(matches("日语", 3, "语言包", 0), [0, 1, 2]);
        assert_eq!(matches("ROMAJI", 3, "", 1), [0, 1]);
        assert_eq!(matches("", 0, "", 2), [0]);
        assert!(matches("", 1, "", 0).is_empty());
        assert!(matches("", 0, "游戏", 0).is_empty());
    }
}
