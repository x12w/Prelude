//! Settings-only network adapter. One verification and installation path
//! serves both the legacy command API and the typed desktop clients.
use crate::{bundles, catalog::invalid, commands::string, directory, Info, Store};
use std::{
    ffi::{c_char, c_void, CString},
    io,
    panic::catch_unwind,
    path::Path,
};

#[derive(Default)]
#[repr(C)]
pub struct English {
    current: u32,
    available: u32,
    downloaded: u32,
    damaged: u32,
    checked: u32,
    compatible: u32,
}

impl English {
    fn new(info: &Info, checked: bool) -> Self {
        Self {
            current: info.current,
            available: info.available,
            downloaded: u32::from(info.current > 1),
            damaged: u32::from(info.damaged),
            checked: u32::from(checked),
            compatible: u32::from(info.compatible),
        }
    }
}

#[derive(Default)]
#[repr(C)]
pub struct Update {
    ok: u32,
    english: English,
}

/// # Safety
/// user must be NULL or a borrowed UTF-8 directory. No network access.
#[no_mangle]
pub unsafe extern "C" fn prelude_english_status(user: *const c_char) -> English {
    catch_unwind(|| {
        let info = Store::new(&directory(user)?).status().ok()?;
        Some(English::new(&info, false))
    })
    .ok()
    .flatten()
    .unwrap_or_default()
}

enum Receipt {
    Packages(String),
    English(Info),
}

impl Receipt {
    fn text(self) -> String {
        match self {
            Self::Packages(result) => result,
            Self::English(info) => format!(
                "{}\t{}\t{}\t{}\t{}",
                info.current,
                info.available,
                info.size,
                info.damaged as i32,
                info.compatible as i32
            ),
        }
    }

    fn status(self) -> Update {
        let english = match self {
            Self::English(info) => English::new(&info, true),
            Self::Packages(_) => English::default(),
        };
        Update { ok: 1, english }
    }
}

// The application supplies a bounded HTTPS reader for the fixed official host.
// Only this verifier decides which digest to request. The input service never
// supplies a reader or starts an update on its own.
type Reader = unsafe extern "C" fn(*mut c_void, *const c_char, *mut u8, usize) -> usize;

fn download(
    dir: &Path,
    family: &str,
    channel: &str,
    id: &str,
    mut read: impl FnMut(&str, usize) -> io::Result<Vec<u8>>,
) -> io::Result<Receipt> {
    if !matches!(channel, "stable" | "beta")
        || !matches!(family, "languages" | "interests" | "english")
    {
        return Err(invalid("unknown source"));
    }
    let path = if family == "english" {
        "languages"
    } else {
        family
    };
    let mut fetch =
        |name: &str, limit: usize| read(&format!("/prelude/{path}/v1/{channel}/{name}"), limit);
    if family != "english" {
        return bundles::sync(dir, family, channel, (!id.is_empty()).then_some(id), fetch)
            .map(Receipt::Packages);
    }
    if !matches!(id, "" | "en") {
        return Err(invalid("unknown english package"));
    }
    let store = Store::new(dir);
    let receipt = fetch("manifest.json", crate::MANIFEST)?;
    let mut info = store.update(channel, &receipt, None)?;
    if !id.is_empty() && (info.current != info.available || info.damaged) {
        if !info.compatible {
            return Err(invalid("no compatible English update"));
        }
        let data = fetch(&format!("{}.plp", info.sha), info.size)?;
        info = store.update(channel, &receipt, Some(&data))?;
    }
    Ok(Receipt::English(info))
}

unsafe fn run(
    user: *const c_char,
    family: *const c_char,
    channel: *const c_char,
    id: *const c_char,
    reader: Option<Reader>,
    ctx: *mut c_void,
) -> Option<Receipt> {
    catch_unwind(|| {
        let reader = reader?;
        download(
            &directory(user)?,
            string(family, 16)?,
            string(channel, 8)?,
            string(id, 128)?,
            |path, cap| {
                let name = CString::new(path).map_err(|_| invalid("archive location"))?;
                let mut data = vec![0u8; cap];
                let length = reader(ctx, name.as_ptr(), data.as_mut_ptr(), cap);
                if length == 0 || length > cap {
                    return Err(invalid("download incomplete"));
                }
                data.truncate(length);
                Ok(data)
            },
        )
        .ok()
    })
    .ok()
    .flatten()
}

/// # Safety
/// Each argument is a valid UTF-8 C string or NULL. A reader borrows ctx,
/// the ASCII path and at most cap bytes until it returns. It must report
/// failure (0) on truncation or excess data.
#[no_mangle]
pub unsafe extern "C" fn prelude_sync(
    user: *const c_char,
    family: *const c_char,
    channel: *const c_char,
    id: *const c_char,
    reader: Option<Reader>,
    ctx: *mut c_void,
) -> Update {
    run(user, family, channel, id, reader, ctx)
        .map(Receipt::status)
        .unwrap_or_default()
}

/// # Safety
/// Same arguments as prelude_sync. Free the returned text with prelude_free_text.
#[no_mangle]
pub unsafe extern "C" fn prelude_download(
    user: *const c_char,
    family: *const c_char,
    channel: *const c_char,
    id: *const c_char,
    reader: Option<Reader>,
    ctx: *mut c_void,
) -> *mut c_char {
    run(user, family, channel, id, reader, ctx)
        .and_then(|value| CString::new(value.text()).ok())
        .map(CString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn english_receipts_keep_local_and_checked_state_distinct() {
        let mut info = Info {
            current: 1,
            damaged: true,
            ..Info::default()
        };
        let local = English::new(&info, false);
        assert_eq!(
            (
                local.current,
                local.damaged,
                local.downloaded,
                local.checked
            ),
            (1, 1, 0, 0)
        );
        info.current = 7;
        info.damaged = false;
        info.available = 8;
        info.size = 1234;
        info.compatible = true;
        let checked = English::new(&info, true);
        assert_eq!(
            (checked.current, checked.available, checked.compatible),
            (7, 8, 1)
        );
        assert_eq!(
            (checked.downloaded, checked.checked, checked.damaged),
            (1, 1, 0)
        );
        assert_eq!(Receipt::English(info).text(), "7\t8\t1234\t0\t1");
        let packs = Receipt::Packages("ok".into()).status();
        assert_eq!((packs.ok, packs.english.current), (1, 0));
    }
}
