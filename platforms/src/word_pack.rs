//! A single optional, user-selected PreludeWords1 dictionary. It is always
//! copied into the profile. No watcher, arbitrary file paths or network I/O
//! are needed in an input service.
use crate::{
    catalog::{digest, invalid},
    file,
    interests::{Interests, Term},
};
use std::{
    collections::HashSet,
    ffi::{c_char, c_void, CString},
    fs::{self, File},
    io::{self, Read, Write},
    path::Path,
};

pub const NAME: &str = "personal-words-v1.tsv";
const LIMIT: usize = 512 * 1024;

fn positive(s: &str, max: u32) -> io::Result<u32> {
    if s.len() > 10 || s.starts_with('0') || !s.bytes().all(|b| b.is_ascii_digit()) {
        return Err(invalid("word pack number"));
    }
    s.parse()
        .ok()
        .filter(|&n| n > 0 && n <= max)
        .ok_or_else(|| invalid("word pack number"))
}

pub fn valid(word: &str, reading: &str) -> bool {
    // A reviewed reading can join multiple selections with '/'. Each
    // imported row is a single word and permits only spaces.
    let count = word.chars().count();
    (2..=8).contains(&count)
        && word.chars().all(|c| ('一'..='鿿').contains(&c))
        && reading.len() < 7 * count
        && !reading.contains('/')
        && shurufa_engine::learning::valid_reading(word, reading)
}

struct Pack<'a> {
    version: u32,
    hash: &'a str,
    rows: Vec<(&'a str, &'a str, u32)>,
}
impl<'a> Pack<'a> {
    fn parse(text: &'a str) -> io::Result<Self> {
        if text.len() > LIMIT || !text.ends_with('\n') || text.contains(['\r', '\0']) {
            return Err(invalid("word pack length or line ending"));
        }
        let (header, body) = text
            .split_once('\n')
            .ok_or_else(|| invalid("missing header"))?;
        let fields: Vec<_> = header.split('\t').take(5).collect();
        if header.len() > 120
            || fields.len() != 4
            || fields[0] != "PreludeWords1"
            || digest(body.as_bytes()) != fields[3]
        {
            return Err(invalid("word pack format or checksum"));
        }
        let version = positive(fields[1], i32::MAX as u32)?;
        let count = positive(fields[2], 5000)? as usize;
        let mut rows = vec![];
        let mut seen = HashSet::new();
        for line in body.lines() {
            let mut row = line.split('\t');
            let word = row.next().unwrap_or_default();
            let reading = row.next().unwrap_or_default();
            let weight = positive(row.next().unwrap_or_default(), 100)?;
            if rows.len() >= count
                || row.next().is_some()
                || !valid(word, reading)
                || !seen.insert(word)
            {
                return Err(invalid("invalid word pack entry"));
            }
            rows.push((word, reading, weight));
        }
        if rows.len() != count {
            return Err(invalid("word pack count"));
        }
        Ok(Self {
            version,
            hash: fields[3],
            rows,
        })
    }
    fn sample(&self) -> String {
        self.rows
            .iter()
            .take(3)
            .map(|v| v.0)
            .collect::<Vec<_>>()
            .join("、")
    }
    fn preview(&self) -> String {
        format!(
            "{}\t{}\t{}\t{}",
            self.version,
            self.rows.len(),
            self.sample(),
            self.hash
        )
    }
    fn terms(&self, mut visit: impl FnMut(Term<'_>)) {
        for &(text, reading, weight) in &self.rows {
            visit(Term {
                kind: "word",
                text,
                reading,
                note: &format!("权重 {weight}"),
            });
        }
    }
    fn check_version(&self, path: &Path) -> io::Result<bool> {
        match read(path)? {
            None => Ok(true),
            Some(text) => self.upgrade(&Pack::parse(&text)?),
        }
    }

    fn upgrade(&self, old: &Self) -> io::Result<bool> {
        if self.version > old.version {
            Ok(true)
        } else if self.version == old.version && self.hash == old.hash {
            Ok(false)
        } else {
            Err(invalid("older or conflicting word pack"))
        }
    }
}

fn read(path: &Path) -> io::Result<Option<String>> {
    let mut text = String::new();
    match File::open(path) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        f => f?.take(LIMIT as u64 + 1).read_to_string(&mut text)?,
    };
    Ok(Some(text))
}

/// Read the version, sample and terms from the same validated bytes.
pub(crate) fn glossary(
    dir: &Path,
    visit: impl FnMut(Term<'_>),
) -> io::Result<Option<(u32, String)>> {
    let Some(text) = read(&dir.join(NAME))? else {
        return Ok(None);
    };
    let pack = Pack::parse(&text)?;
    pack.terms(visit);
    Ok(Some((pack.version, pack.sample())))
}

pub fn index(dir: &Path) -> io::Result<Interests> {
    let mut index = Interests::personal();
    if let Some(text) = read(&dir.join(NAME))? {
        for (word, reading, weight) in Pack::parse(&text)?.rows {
            index.add_zh(word, reading, weight);
        }
    }
    Ok(index)
}

#[repr(C)]
pub struct Preview {
    version: u32,
    count: u32,
    sample: *const c_char,
    digest: *const c_char,
    approval: *const c_char,
}

/// # Safety
/// user is NULL or a borrowed UTF-8 directory. bytes must be readable for len
/// bytes. The callback must copy strings before it returns.
#[no_mangle]
pub unsafe extern "C" fn prelude_preview_words(
    user: *const c_char,
    bytes: *const u8,
    len: usize,
    visit: Option<extern "C" fn(*mut c_void, *const Preview)>,
    context: *mut c_void,
) -> u32 {
    std::panic::catch_unwind(|| {
        if bytes.is_null() || !(1..=LIMIT).contains(&len) {
            return None;
        }
        let dir = crate::directory(user)?;
        let text = std::str::from_utf8(std::slice::from_raw_parts(bytes, len)).ok()?;
        let incoming = Pack::parse(text).ok()?;
        incoming.check_version(&dir.join(NAME)).ok()?;
        let sample = CString::new(incoming.sample()).ok()?;
        let digest = CString::new(incoming.hash).ok()?;
        let approval = CString::new(incoming.preview()).ok()?;
        visit?(
            context,
            &Preview {
                version: incoming.version,
                count: incoming.rows.len() as u32,
                sample: sample.as_ptr(),
                digest: digest.as_ptr(),
                approval: approval.as_ptr(),
            },
        );
        Some(1)
    })
    .ok()
    .flatten()
    .unwrap_or(0)
}

pub fn command(dir: &Path, action: &str, content: &str, approved: &str) -> io::Result<String> {
    let path = dir.join(NAME);
    match action {
        "preview" | "import" => {
            let incoming = Pack::parse(content)?;
            let preview = incoming.preview();
            let write = action == "import";
            // Bind confirmation to both version and content, including when
            // the native file chooser reopens a file after the preview.
            if write && approved != preview {
                return Err(invalid("dictionary changed after preview"));
            }
            let _lock = if write {
                Some(file::lock(&path)?)
            } else {
                None
            };
            if incoming.check_version(&path)? && write {
                file::replace(&path, |f| f.write_all(content.as_bytes()))?;
            }
            Ok(preview)
        }
        "clear" => {
            let _lock = file::lock(&path)?;
            match fs::remove_file(path) {
                Err(e) if e.kind() == io::ErrorKind::NotFound => (),
                result => result?,
            }
            Ok(String::new())
        }
        "status" | "list" | "terms" => {
            let Some(text) = read(&path)? else {
                return Ok(String::new());
            };
            let pack = Pack::parse(&text)?;
            if action == "status" {
                return Ok(pack.preview());
            }
            if action == "list" {
                return Ok(text);
            }
            let mut rows = String::new();
            pack.terms(|term| term.write(&mut rows));
            Ok(rows)
        }
        _ => Err(invalid("unknown word pack operation")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn sample(version: u32, rows: &str) -> String {
        format!(
            "PreludeWords1\t{version}\t{}\t{}\n{rows}",
            rows.lines().count(),
            digest(rows.as_bytes())
        )
    }
    #[test]
    fn validate_mobile_format() {
        let ok = sample(1, "语音画布\tyu yin hua bu\t85\n虐待\tnve dai\t35\n");
        let p = Pack::parse(&ok).unwrap();
        assert!(p.preview().starts_with("1\t2\t语音画布、虐待\t"));
        assert!(Pack::parse(&ok.replace("85", "86")).is_err());
        assert!(Pack::parse(&ok.replace('\n', "\r\n")).is_err());
        for data in [
            "",
            "个人\tge  ren\t1\n",
            "个人\tge/ren\t1\n",
            "个人\tge ren\t0\n",
            "个人\tge ren\t101\n",
            "个人\tge ren\t+8\n",
            "个人\tge\t3\n",
            "自己\tzi ji\t1\n自己\tzi ji\t3\n",
            "语音\tyu yinn\t4\n",
            "语\tyu\t5\n",
        ] {
            assert!(Pack::parse(&sample(1, data)).is_err());
        }
    }

    #[test]
    fn confirm_before_replacing() {
        let dir = std::env::temp_dir().join(format!("prelude-words-test-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let v1 = sample(1, "星河工坊\txing he gong fang\t85\n");
        let v2 = sample(2, "语音画布\tyu yin hua bu\t85\n");
        let preview = |s| command(&dir, "preview", s, "").unwrap();
        let import = |s: &str, approved: &str| command(&dir, "import", s, approved);
        let yes = preview(&v1);
        assert!(import(&v2, &yes).is_err());
        assert!(!dir.join(NAME).exists());
        import(&v1, &yes).unwrap();
        assert!(import(&v1, &yes).is_ok());
        let conflict = v2.replacen("\t2\t", "\t1\t", 1);
        assert!(import(&conflict, &Pack::parse(&conflict).unwrap().preview()).is_err());
        import(&v2, &preview(&v2)).unwrap();
        assert!(import(&v1, &yes).is_err());
        assert_eq!(command(&dir, "list", "", "").unwrap(), v2);
        command(&dir, "clear", "", "").unwrap();
        assert!(index(&dir).is_ok());
        fs::remove_dir_all(&dir).unwrap();
    }
}
