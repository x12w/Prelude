//! A single optional, user-selected PreludeWords1 dictionary. It is always
//! copied into the profile. No watcher, arbitrary file paths or network I/O
//! are needed in an input service.
use crate::{
    catalog::{digest, invalid},
    file,
    interests::Interests,
};
use std::{
    collections::HashSet,
    fs::{self, File},
    io::{self, Read, Write},
    path::Path,
    sync::OnceLock,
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
    static SYLLABLES: OnceLock<HashSet<&str>> = OnceLock::new();
    let known = SYLLABLES.get_or_init(|| {
        include_str!("../../prediction/syllables.txt")
            .split_whitespace()
            .collect()
    });
    let count = word.chars().count();
    (2..=8).contains(&count)
        && word.chars().all(|c| ('一'..='鿿').contains(&c))
        && reading.len() < 7 * count
        && reading.split(' ').count() == count
        && reading.split(' ').all(|s| known.contains(s))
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
    fn preview(&self) -> String {
        let sample = self
            .rows
            .iter()
            .take(3)
            .map(|v| v.0)
            .collect::<Vec<_>>()
            .join("、");
        format!(
            "{}\t{}\t{}\t{}",
            self.version,
            self.rows.len(),
            sample,
            self.hash
        )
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

pub fn index(dir: &Path) -> io::Result<Interests> {
    let mut index = Interests::personal();
    if let Some(text) = read(&dir.join(NAME))? {
        for (word, reading, weight) in Pack::parse(&text)?.rows {
            index.add_zh(word, reading, weight);
        }
    }
    Ok(index)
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
            if let Some(text) = read(&path)? {
                if !incoming.upgrade(&Pack::parse(&text)?)? {
                    return Ok(preview);
                }
            }
            if write {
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
            for (word, reading, weight) in pack.rows {
                rows.push_str(&format!("word\t{word}\t{reading}\t权重 {weight}\n"));
            }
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
