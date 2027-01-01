//! Verified on-demand language and interest packages. Network I/O is
//! provided only by the explicit update utility. A single atomic index refers
//! to immutable assets, their signed receipts and per-channel high-water marks.
use crate::{
    catalog::{self, digest, invalid, valid_hash, Catalog, Offer, Trust, MANIFEST},
    file,
    interests::{Interests, Term},
    international::Language,
    pack_catalog::{self, Pack},
    personal::now,
    preferences, profile,
};
use serde_json::{json, Value};
use shurufa_engine::native::{Choice, Mode};
use std::{
    collections::{BTreeMap, BTreeSet, HashMap, VecDeque},
    fs::{self, File},
    io::{self, Read, Write},
    path::{Path, PathBuf},
};

pub(crate) const STATE: &str = "packages-v1.json";
const INDEX: usize = 2 << 20;
const READER: u32 = 62;
const MAX_INTEREST: usize = 8 << 20;
const LANGS: &[(&str, &str, &str)] = &[
    ("ja", "日本語", "日语 · 罗马字"),
    ("ko", "한국어", "韩语 · 两套式"),
    ("es", "Español", "西班牙语"),
    ("fr", "Français", "法语"),
    ("de", "Deutsch", "德语"),
    ("pt", "Português", "葡萄牙语"),
    ("ru", "Русский", "俄语 · ЙЦУКЕН"),
];

fn kind(s: &str) -> io::Result<&str> {
    match s {
        "languages" | "interests" => Ok(s),
        _ => Err(invalid("unknown package type")),
    }
}
fn scope(family: &str, channel: &str) -> io::Result<String> {
    if !matches!(channel, "stable" | "beta") {
        return Err(invalid("unknown channel"));
    }
    Ok(format!("{}-{channel}", kind(family)?))
}
fn safe_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 72
        && id.as_bytes()[0].is_ascii_lowercase()
        && id
            .bytes()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'-')
}
fn hash(v: &Value) -> io::Result<&str> {
    v.as_str()
        .filter(|s| valid_hash(s))
        .ok_or_else(|| invalid("package digest"))
}
fn blob(dir: &Path, sha: &str) -> io::Result<PathBuf> {
    if !valid_hash(sha) {
        return Err(invalid("invalid package name"));
    }
    Ok(dir.join("packages").join(sha))
}
fn limited(path: &Path, cap: usize) -> io::Result<Vec<u8>> {
    let mut bytes = vec![];
    File::open(path)?
        .take(cap as u64 + 1)
        .read_to_end(&mut bytes)?;
    if bytes.len() > cap {
        return Err(invalid("oversized package"));
    }
    Ok(bytes)
}
fn asset(dir: &Path, sha: &str, cap: usize) -> io::Result<Vec<u8>> {
    let data = limited(&blob(dir, sha)?, cap)?;
    if digest(&data) != sha {
        return Err(invalid("package checksum mismatch"));
    }
    Ok(data)
}
fn save_asset(dir: &Path, sha: &str, bytes: &[u8]) -> io::Result<()> {
    if digest(bytes) != sha {
        return Err(invalid("package checksum mismatch"));
    }
    fs::create_dir_all(dir.join("packages"))?;
    let path = blob(dir, sha)?;
    if asset(dir, sha, bytes.len()).is_ok() {
        return Ok(());
    }
    file::replace(&path, |out| out.write_all(bytes))
}
fn state(dir: &Path) -> io::Result<Value> {
    match limited(&dir.join(STATE), INDEX) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            Ok(json!({"version":1,"sources":{},"installed":{},"maximum":{},"revoked":{}}))
        }
        result => {
            let s: Value = serde_json::from_slice(&result?)?;
            if s["version"] != 1
                || ["sources", "installed", "maximum", "revoked"]
                    .iter()
                    .any(|k| !s[*k].is_object())
            {
                return Err(invalid("package index"));
            }
            Ok(s)
        }
    }
}
fn save(dir: &Path, s: &Value) -> io::Result<()> {
    let bytes = serde_json::to_vec(s)?;
    if bytes.len() > INDEX {
        return Err(invalid("package index limit"));
    }
    file::replace(&dir.join(STATE), |out| out.write_all(&bytes))
}

#[derive(Clone)]
struct Entry {
    offer: Offer,
    locale: String,
    title: String,
    group: String,
    description: String,
    count: u32,
}
struct Directory {
    serial: u32,
    entries: BTreeMap<String, Entry>,
    revoked: BTreeSet<String>,
}
fn positive(s: &str) -> io::Result<u32> {
    s.parse()
        .ok()
        .filter(|&v| v > 0)
        .ok_or_else(|| invalid("expected positive integer"))
}
fn interests(data: &[u8], locales: bool, items: &mut BTreeMap<String, Entry>) -> io::Result<()> {
    let text = std::str::from_utf8(data).map_err(|_| invalid("dictionary text"))?;
    let mut rows = text.lines();
    let base = "id\tcategory\ttitle\tintro\ttags\tversion\tcount\tsize\tsha256\texamples";
    let header = if locales {
        format!("{base}\tlocale\tzhTitle")
    } else {
        base.to_owned()
    };
    if rows.next() != Some(&header) {
        return Err(invalid("dictionary catalog header"));
    }
    for row in rows {
        if row == "id\ttitle\tmembers" {
            return Ok(());
        }
        let cols: Vec<_> = row.split('\t').collect();
        if cols.len() != if locales { 12 } else { 10 }
            || row.len() > 8192
            || !safe_id(cols[0])
            || !valid_hash(cols[8])
            || cols.iter().any(|c| c.chars().any(char::is_control))
        {
            return Err(invalid("dictionary catalog row"));
        }
        let lang = if locales { cols[10] } else { "zh-Hans" };
        let entry = Entry {
            offer: Offer {
                version: positive(cols[5])?,
                sha: cols[8].into(),
                size: positive(cols[7])? as usize,
                minimum: READER,
            },
            locale: lang.into(),
            title: cols[2].into(),
            group: cols[1].into(),
            description: format!(
                "{} · {} · {} {}",
                cols[3],
                cols[9],
                if locales { cols[11] } else { "" },
                cols[4]
            ),
            count: positive(cols[6])?,
        };
        if items.insert(cols[0].into(), entry).is_some() || items.len() > 1024 {
            return Err(invalid("duplicate dictionary"));
        }
    }
    Err(invalid("missing dictionary group list"))
}

impl Directory {
    fn read(
        family: &str,
        channel: &str,
        raw: &[u8],
        fresh: bool,
        mut part: impl FnMut(&str, usize) -> io::Result<Vec<u8>>,
    ) -> io::Result<Self> {
        let trust = Trust::official();
        let expected = fresh.then(|| (channel, now()));
        let mut entries = BTreeMap::new();
        if kind(family)? == "languages" {
            let cat = Catalog::verify(raw, &trust, expected)?;
            if cat.channel != channel {
                return Err(invalid("wrong language channel"));
            }
            for &(code, title, description) in LANGS {
                if let Some(offer) = cat.languages.get(code) {
                    entries.insert(
                        code.into(),
                        Entry {
                            offer: offer.clone(),
                            locale: code.into(),
                            title: title.into(),
                            group: "语言包".into(),
                            description: description.into(),
                            count: 0,
                        },
                    );
                }
            }
            return Ok(Self {
                serial: cat.serial,
                entries,
                revoked: cat.revoked.into_iter().collect(),
            });
        }
        let doc = catalog::verify_envelope(raw, &trust, "PreludeInterests1", expected)?;
        if doc["channel"] != channel
            || !doc["minApp"]
                .as_u64()
                .is_some_and(|v| v > 0 && v <= READER as u64)
        {
            return Err(invalid("incompatible dictionary catalog"));
        }
        let mut revoked = BTreeSet::new();
        for v in doc["revoked"]
            .as_array()
            .ok_or_else(|| invalid("missing revocations"))?
        {
            revoked.insert(hash(v)?.to_owned());
        }
        for (name, size, limit) in [
            ("sha256", "size", 256 << 10),
            ("localesSha256", "localesSize", 512 << 10),
        ] {
            let extra = name.starts_with("locales");
            if extra && doc.get(name).is_none() && doc.get(size).is_none() {
                continue;
            }
            let sha = hash(&doc[name])?;
            let n = doc[size]
                .as_u64()
                .filter(|&s| s > 0 && s <= limit)
                .ok_or_else(|| invalid("catalog size"))? as usize;
            if revoked.contains(sha) {
                return Err(invalid("withdrawn dictionary list"));
            }
            let bytes = part(sha, n)?;
            if bytes.len() != n || digest(&bytes) != sha {
                return Err(invalid("dictionary index digest"));
            }
            interests(&bytes, extra, &mut entries)?;
        }
        if entries.is_empty()
            || entries.values().map(|v| v.offer.size as u64).sum::<u64>() > MAX_INTEREST as u64
            || entries.values().map(|v| u64::from(v.count)).sum::<u64>() > 100_000
        {
            return Err(invalid("dictionary catalog bounds"));
        }
        Ok(Self {
            serial: doc["serial"].as_u64().unwrap() as u32,
            entries,
            revoked,
        })
    }
    fn cached(dir: &Path, family: &str, channel: &str, receipt: &str) -> io::Result<Self> {
        Self::read(
            family,
            channel,
            &asset(dir, receipt, MANIFEST)?,
            false,
            |sha, n| asset(dir, sha, n),
        )
    }
}

fn installed_key(family: &str, id: &str) -> io::Result<String> {
    if !safe_id(id) {
        return Err(invalid("bad package identifier"));
    }
    Ok(format!("{}:{id}", kind(family)?))
}
fn allowed(s: &Value, k: &str, offer: &Offer) -> bool {
    let old = &s["maximum"][k];
    let high = old["version"].as_u64().unwrap_or_default();
    offer.minimum <= READER
        && s["revoked"].get(&offer.sha).is_none()
        && (u64::from(offer.version) > high
            || u64::from(offer.version) == high && old["hash"] == offer.sha)
}

/// Fetch only the catalogs and (when explicitly requested) the named pack.
/// Signature, channel and compatibility checks precede every asset request.
pub fn sync(
    dir: &Path,
    family: &str,
    channel: &str,
    install: Option<&str>,
    mut fetch: impl FnMut(&str, usize) -> io::Result<Vec<u8>>,
) -> io::Result<String> {
    let source = scope(family, channel)?;
    let raw = fetch("manifest.json", MANIFEST)?;
    let sha = digest(&raw);
    let mut parts = vec![];
    let catalog = Directory::read(family, channel, &raw, true, |key, n| {
        let bytes = fetch(&format!("{key}.catalog"), n)?;
        parts.push((key.to_owned(), bytes.clone()));
        Ok(bytes)
    })?;
    if family == "languages" {
        // An English revocation has to take effect even if the user only
        // checked another language on the same channel.
        crate::Store::new(dir).update(channel, &raw, None)?;
    }
    let index = dir.join(STATE);
    {
        let _guard = file::lock(&index)?;
        let mut s = state(dir)?;
        let old = &s["sources"][&source];
        let n = old["serial"].as_u64().unwrap_or_default();
        if (catalog.serial as u64) < n || catalog.serial as u64 == n && old["hash"] != sha {
            return Err(invalid("catalog rollback or conflict"));
        }
        save_asset(dir, &sha, &raw)?;
        for (key, bytes) in parts {
            save_asset(dir, &key, &bytes)?;
        }
        s["sources"][&source] = json!({"hash":sha,"serial":catalog.serial});
        for revoked in &catalog.revoked {
            s["revoked"][revoked] = json!(true);
        }
        let mut remove = vec![];
        for (k, v) in s["installed"].as_object().unwrap() {
            if let Some(key) = v["hash"].as_str().filter(|s| valid_hash(s)) {
                if s["revoked"].get(key).is_some() {
                    remove.push((k.clone(), key.to_owned()));
                }
            }
        }
        for (k, _) in &remove {
            s["installed"].as_object_mut().unwrap().remove(k);
        }
        save(dir, &s)?;
        for (_, k) in remove {
            let _ = fs::remove_file(blob(dir, &k)?);
        }
    }
    let Some(id) = install else {
        return Ok(format!("{} {}", catalog.serial, catalog.entries.len()));
    };
    let key = installed_key(family, id)?;
    let entry = catalog
        .entries
        .get(id)
        .ok_or_else(|| invalid("package not offered"))?;
    let offer = &entry.offer;
    if !allowed(&state(dir)?, &key, offer) {
        return Err(invalid("incompatible or older package"));
    }
    let extension = if family == "languages" { "plp" } else { "pdi" };
    let bytes = fetch(&format!("{}.{extension}", offer.sha), offer.size)?;
    if bytes.len() != offer.size || digest(&bytes) != offer.sha {
        return Err(invalid("package integrity"));
    }
    if family == "languages" {
        Language::parse(id, offer.version, &bytes)?;
    } else {
        Interests::validate(id, &entry.locale, offer.version, entry.count, &bytes)?;
    }
    let _guard = file::lock(&index)?;
    let mut s = state(dir)?;
    if !allowed(&s, &key, offer) || s["sources"][&source]["hash"] != sha {
        return Err(invalid("package list changed during transfer"));
    }
    let previous = s["installed"][&key].clone();
    let enabled = previous["enabled"].as_bool().unwrap_or(true);
    save_asset(dir, &offer.sha, &bytes)?;
    s["maximum"][&key] = json!({"version":offer.version,"hash":offer.sha});
    s["installed"][&key] = json!({"hash":offer.sha,"receipt":sha,"version":offer.version,
        "channel":channel,"enabled":enabled});
    save(dir, &s)?;
    if let Some(old) = previous["hash"]
        .as_str()
        .filter(|h| valid_hash(h) && *h != offer.sha)
    {
        let _ = fs::remove_file(blob(dir, old)?);
    }
    Ok(format!("{id} {}", offer.version))
}

pub fn installed(dir: &Path, id: &str) -> bool {
    let Ok(s) = state(dir) else {
        return false;
    };
    has_language(dir, &s, id)
}
fn has_language(dir: &Path, s: &Value, id: &str) -> bool {
    let v = &s["installed"][format!("languages:{id}")];
    hash(&v["hash"])
        .is_ok_and(|h| s["revoked"].get(h).is_none() && blob(dir, h).is_ok_and(|f| f.is_file()))
}

pub(crate) fn list(dir: &Path, family: &str, channel: &str) -> io::Result<Vec<Pack>> {
    let source = scope(family, channel)?;
    let s = state(dir)?;
    let mut entries = match s["sources"].get(&source) {
        None => BTreeMap::new(),
        Some(v) => Directory::cached(dir, family, channel, hash(&v["hash"])?)?.entries,
    };
    let mut existing = HashMap::new();
    let prefix = format!("{family}:");
    for (k, v) in s["installed"].as_object().unwrap() {
        let Some(id) = k.strip_prefix(&prefix) else {
            continue;
        };
        let receipt = hash(&v["receipt"])?;
        if !entries.contains_key(id) && !existing.contains_key(receipt) {
            if let Ok(cat) =
                Directory::cached(dir, family, v["channel"].as_str().unwrap_or(""), receipt)
            {
                existing.insert(receipt, cat);
            }
        }
        if let Some(item) = existing.get(receipt).and_then(|c| c.entries.get(id)) {
            let mut entry = item.clone();
            entry.offer.version = 0;
            entries.entry(id.into()).or_insert(entry);
        }
        // A damaged old receipt must not prevent the user deleting its files.
        if safe_id(id) && !entries.contains_key(id) {
            entries.insert(
                id.into(),
                Entry {
                    offer: Offer {
                        version: 0,
                        sha: String::new(),
                        size: 0,
                        minimum: READER,
                    },
                    title: id.into(),
                    description: "需重新下载".into(),
                    locale: "—".into(),
                    group: "—".into(),
                    count: 0,
                },
            );
        }
    }
    // All language rows reflect the same preferences revision.
    let prefs = if family == "languages" {
        preferences::Preferences::read(dir).ok()
    } else {
        None
    };
    let mut items = Vec::with_capacity(entries.len());
    for (id, entry) in entries {
        let key = installed_key(family, &id)?;
        let local = &s["installed"][&key];
        let current = local["version"].as_u64().unwrap_or(0);
        let flag = if family == "languages" {
            prefs
                .as_ref()
                .is_some_and(|p| p.flag(&format!("enable.{id}")))
        } else {
            local["enabled"].as_bool().unwrap_or(false)
        };
        let o = entry.offer;
        let usable = o.version > 0 && allowed(&s, &key, &o);
        items.push(Pack {
            id,
            locale: entry.locale,
            title: entry.title,
            group: entry.group,
            description: entry.description,
            bytes: o.size,
            count: entry.count,
            remote: o.version,
            local: current,
            enabled: flag,
            channel: local["channel"].as_str().unwrap_or("-").into(),
            available: usable,
        });
    }
    Ok(items)
}

pub(crate) fn glossary(dir: &Path, id: &str, visit: impl FnMut(Term<'_>)) -> io::Result<()> {
    let family = "interests";
    let key = installed_key(family, id)?;
    let s = state(dir)?;
    let local = &s["installed"][&key];
    let receipt = hash(&local["receipt"])?;
    let channel = local["channel"]
        .as_str()
        .ok_or_else(|| invalid("missing receipt channel"))?;
    let catalog = Directory::cached(dir, family, channel, receipt)?;
    let entry = catalog
        .entries
        .get(id)
        .ok_or_else(|| invalid("missing receipt entry"))?;
    let offer = &entry.offer;
    if local["version"] != offer.version
        || hash(&local["hash"])? != offer.sha
        || catalog.revoked.contains(&offer.sha)
        || !allowed(&s, &key, offer)
    {
        return Err(invalid("unavailable dictionary"));
    }
    let bytes = asset(dir, &offer.sha, offer.size)?;
    Interests::glossary(id, &entry.locale, offer.version, entry.count, &bytes, visit)
}

pub fn command(
    dir: &Path,
    action: &str,
    family: &str,
    id: &str,
    channel: &str,
) -> io::Result<String> {
    if action == "list" {
        return Ok(pack_catalog::tsv(&list(dir, family, channel)?));
    }
    if action == "terms" && family == "interests" {
        let mut text = String::new();
        glossary(dir, id, |term| term.write(&mut text))?;
        return Ok(text);
    }
    let key = installed_key(family, id)?;
    let _guard = file::lock(&dir.join(STATE))?;
    let mut s = state(dir)?;
    let sha = hash(&s["installed"][&key]["hash"])?.to_owned();
    if family == "languages" && matches!(action, "enable" | "disable" | "delete") {
        let pref = format!("enable.{id}");
        let value = i32::from(action == "enable");
        if preferences::preference(dir, &pref, -1)? != value {
            preferences::preference(dir, &pref, value)?;
        }
    }
    match action {
        "delete" => {
            s["installed"].as_object_mut().unwrap().remove(&key);
            save(dir, &s)?;
            match fs::remove_file(blob(dir, &sha)?) {
                Ok(()) => (),
                Err(e) if e.kind() == io::ErrorKind::NotFound => (),
                Err(e) => return Err(e),
            }
        }
        "enable" | "disable" => {
            s["installed"][&key]["enabled"] = json!(action == "enable");
            save(dir, &s)?;
        }
        _ => return Err(invalid("unknown package operation")),
    }
    Ok(String::new())
}

// Bound the set of decoded dictionaries per process. Alternating between
// several scripts must not reverify, inflate, and index 2 MB on every switch.
const RESIDENT_LANGUAGES: usize = 3;

/// Load only active, authenticated entries. Decode a language on first use.
#[derive(Default)]
pub struct Shelf {
    stamp: profile::Stamp,
    languages: HashMap<String, Offer>,
    recent: VecDeque<(String, Option<Language>)>,
    interests: Interests,
}
impl Shelf {
    pub fn refresh(&mut self, dir: &Path) -> bool {
        let latest = profile::stamp(&dir.join(STATE));
        if latest == self.stamp {
            return false;
        }
        let mut next = Self {
            stamp: latest,
            ..Default::default()
        };
        if let Ok(s) = state(dir) {
            let mut catalogs = HashMap::new();
            let mut remaining = MAX_INTEREST;
            for (key, v) in s["installed"].as_object().unwrap() {
                let Some((family, id)) = key.split_once(':') else {
                    continue;
                };
                let (Ok(sha), Ok(receipt), Some(channel)) =
                    (hash(&v["hash"]), hash(&v["receipt"]), v["channel"].as_str())
                else {
                    continue;
                };
                if !safe_id(id) || s["revoked"].get(sha).is_some() {
                    continue;
                }
                let Some(cat) = catalogs
                    .entry((family, channel, receipt))
                    .or_insert_with(|| Directory::cached(dir, family, channel, receipt).ok())
                else {
                    continue;
                };
                let Some(entry) = cat.entries.get(id) else {
                    continue;
                };
                let o = &entry.offer;
                if o.sha != sha
                    || o.minimum > READER
                    || cat.revoked.contains(sha)
                    || v["version"] != o.version
                {
                    continue;
                }
                if family == "languages" {
                    if has_language(dir, &s, id) {
                        next.languages.insert(id.into(), o.clone());
                    }
                } else if v["enabled"] == true && o.size <= remaining {
                    remaining -= o.size;
                    if let Ok(bytes) = asset(dir, sha, o.size) {
                        let _ =
                            next.interests
                                .load(id, &entry.locale, o.version, entry.count, &bytes);
                    }
                }
            }
        }
        // Removing, updating or revoking a package invalidates its decoded
        // model as soon as the new index is visible. Retry failed loads too.
        for (code, model) in self.recent.drain(..) {
            if model.is_some()
                && self.languages.get(&code).is_some_and(|old| {
                    next.languages
                        .get(&code)
                        .is_some_and(|new| old.sha == new.sha)
                })
            {
                next.recent.push_back((code, model));
            }
        }
        *self = next;
        true
    }
    pub fn has(&self, m: Mode) -> bool {
        self.languages.contains_key(m.code())
    }
    pub fn promote(&self, m: Mode, raw: &str, context: &str, out: &mut Vec<Choice>) {
        self.interests.promote(m, raw, context, out);
    }
    pub fn language(&mut self, dir: &Path, m: Mode) -> Option<&Language> {
        let code = m.code();
        if let Some(i) = self.recent.iter().position(|(id, _)| id == code) {
            self.recent.make_contiguous()[..=i].rotate_right(1);
        } else {
            let o = self.languages.get(code)?;
            self.recent.truncate(RESIDENT_LANGUAGES - 1);
            let loaded = asset(dir, &o.sha, o.size)
                .and_then(|bytes| Language::parse(code, o.version, &bytes))
                .ok();
            self.recent.push_front((code.into(), loaded));
        }
        self.recent.front()?.1.as_ref()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn released_dictionaries() {
        let Some(root) = std::env::var_os("PRELUDE_RELEASES") else {
            return;
        };
        let data = Path::new(&root).join("interests-beta-2");
        let read = |name: &str, limit: usize| limited(&data.join(name), limit);
        let raw = read("manifest.json", MANIFEST).unwrap();
        let catalog = Directory::read("interests", "beta", &raw, false, |sha, n| {
            read(&format!("{sha}.catalog"), n)
        })
        .unwrap();
        assert_eq!(catalog.entries.len(), 742);
        let mut index = Interests::default();
        let mut failures = vec![];
        let (mut words, mut literals) = (0, 0);
        for (id, e) in &catalog.entries {
            let bytes = read(&format!("{}.pdi", e.offer.sha), e.offer.size).unwrap();
            assert_eq!(digest(&bytes), e.offer.sha);
            if let Err(e) = index.load(id, &e.locale, e.offer.version, e.count, &bytes) {
                failures.push((id, e));
                continue;
            }
            let mut rows = String::new();
            Interests::glossary(id, &e.locale, e.offer.version, e.count, &bytes, |term| {
                term.write(&mut rows)
            })
            .unwrap();
            for row in rows.lines() {
                assert_eq!(row.split('\t').count(), 4);
                if row.starts_with("word\t") {
                    words += 1;
                } else {
                    literals += 1;
                }
            }
            if id == "ko-lck" {
                assert!(rows.contains("phrase\t정규 시즌\t\t\n"));
            }
            if id == "zzz-talk" {
                assert!(rows.contains("\t游戏里邦布说话的特殊声音"));
            }
        }
        assert!(
            failures.is_empty(),
            "{} rejected, first {:?}",
            failures.len(),
            failures.first()
        );
        assert_eq!((words, literals), (77591, 2601));
        let mut hits = vec![];
        index.promote(Mode::Pinyin, "bangbu", "", &mut hits);
        assert!(hits.iter().any(|c| c.text == "邦布"));
        hits.clear();
        index.promote(Mode::EnglishPredict, "bangbu", "", &mut hits);
        assert!(!hits.iter().any(|c| c.text == "邦布"));
    }
}
