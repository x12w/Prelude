//! One per-user atomic file contains the signed receipt and compressed asset.
//! A small recovery copy of version/revocation metadata contains no payload.
use crate::catalog::{
    digest, invalid, valid_hash, Catalog, Offer, Trust, ARCHIVE, MANIFEST, READER,
};
use serde_json::{json, Value};
use shurufa_engine::native::english::English;
use std::{
    collections::BTreeSet,
    fs::File,
    io::{self, Read, Write},
    path::{Path, PathBuf},
    time::{SystemTime, UNIX_EPOCH},
};

pub const FILE: &str = "english.update";
const META: usize = 256 << 10;

#[derive(Default)]
struct State {
    // Stable and Beta have separate serial spaces. Installed versions have
    // a shared high-water mark, even after a manual return to bundled v1.
    catalog: [(u32, String); 2],
    maximum: [(u32, String); 3],
    revoked: BTreeSet<String>,
    receipt: Vec<u8>,
    archive: Vec<u8>,
    damaged: bool,
}

fn pair(row: &Value) -> io::Result<(u32, String)> {
    let n = row[0]
        .as_u64()
        .filter(|v| *v <= i32::MAX as u64)
        .ok_or_else(|| invalid("local version"))?;
    let sha = row[1].as_str().ok_or_else(|| invalid("local digest"))?;
    if !(n == 0 && sha.is_empty() || n > 0 && valid_hash(sha)) {
        return Err(invalid("bad local digest"));
    }
    Ok((n as u32, sha.to_owned()))
}

impl State {
    fn read(path: &Path) -> io::Result<Self> {
        use io::ErrorKind::{InvalidData, NotFound, UnexpectedEof};
        let failure = match Self::snapshot(path) {
            Ok(state) => return Ok(state),
            Err(e) if matches!(e.kind(), NotFound | InvalidData | UnexpectedEof) => e,
            Err(e) => return Err(e),
        };
        // If the header itself was truncated, permit a reinstall without
        // forgetting a previous revocation or accepting a version rollback.
        // Never promote an archive from a recovery file.
        match File::open(path.with_extension("policy")) {
            Ok(file) => {
                let mut data = vec![];
                file.take(META as u64 + 65).read_to_end(&mut data)?;
                if !(65..=META + 64).contains(&data.len())
                    || digest(&data[64..]).as_bytes() != &data[..64]
                {
                    return Err(invalid("invalid recovery metadata"));
                }
                let mut state = Self::metadata(&data[64..])?;
                state.damaged = true;
                Ok(state)
            }
            Err(e) if e.kind() == NotFound && failure.kind() == NotFound => Ok(Self::default()),
            Err(_) => Err(failure),
        }
    }

    fn snapshot(path: &Path) -> io::Result<Self> {
        let f = File::open(path)?;
        let mut input = f.take((META + MANIFEST + ARCHIVE + 13) as u64);
        let mut header = [0; 12];
        input.read_exact(&mut header)?;
        let length = u32::from_be_bytes(header[4..8].try_into().unwrap()) as usize;
        let receipt = u32::from_be_bytes(header[8..12].try_into().unwrap()) as usize;
        if &header[..4] != b"PEU1" || length > META || receipt > MANIFEST {
            return Err(invalid("local English snapshot"));
        }
        let mut meta = vec![0; length];
        input.read_exact(&mut meta)?;
        let mut s = Self::metadata(&meta)?;
        s.receipt.resize(receipt, 0);
        if let Err(e) = input.read_exact(&mut s.receipt) {
            if e.kind() != io::ErrorKind::UnexpectedEof {
                return Err(e);
            }
            s.damaged = true;
            s.receipt.clear();
            return Ok(s);
        }
        input.take(ARCHIVE as u64 + 1).read_to_end(&mut s.archive)?;
        if s.archive.len() > ARCHIVE {
            s.archive.clear();
            s.damaged = true;
        }
        Ok(s)
    }

    fn metadata(bytes: &[u8]) -> io::Result<Self> {
        let meta: Value =
            serde_json::from_slice(bytes).map_err(|_| invalid("bad local metadata"))?;
        let mut s = Self::default();
        for (i, item) in s.catalog.iter_mut().enumerate() {
            *item = pair(&meta["catalog"][i])?;
        }
        for (i, item) in s.maximum.iter_mut().enumerate() {
            *item = pair(&meta["maximum"][i])?;
        }
        for item in meta["revoked"]
            .as_array()
            .ok_or_else(|| invalid("local revocations"))?
        {
            s.revoked.insert(
                item.as_str()
                    .filter(|sha| valid_hash(sha))
                    .ok_or_else(|| invalid("revoked digest"))?
                    .to_owned(),
            );
        }
        Ok(s)
    }

    fn save(&self, path: &Path) -> io::Result<()> {
        let meta = serde_json::to_vec(
            &json!({"catalog":self.catalog,"maximum":self.maximum,"revoked":self.revoked}),
        )?;
        if meta.len() > META {
            return Err(invalid("local metadata limit"));
        }
        // The same writer lock protects both renames. Do this first so
        // successful installs always have a current recovery copy.
        crate::file::replace(&path.with_extension("policy"), |file| {
            file.write_all(digest(&meta).as_bytes())?;
            file.write_all(&meta)
        })?;
        crate::file::replace(path, |file| {
            file.write_all(b"PEU1")?;
            file.write_all(&(meta.len() as u32).to_be_bytes())?;
            file.write_all(&(self.receipt.len() as u32).to_be_bytes())?;
            file.write_all(&meta)?;
            file.write_all(&self.receipt)?;
            file.write_all(&self.archive)?;
            Ok(())
        })
    }

    fn restore(&mut self) {
        self.damaged = false;
        self.receipt.clear();
        self.archive.clear();
    }

    fn installed(&self, trust: &Trust) -> io::Result<Option<Offer>> {
        if self.damaged {
            return Err(invalid("incomplete English snapshot"));
        }
        if self.receipt.is_empty() && self.archive.is_empty() {
            return Ok(None);
        }
        let item = Catalog::verify(&self.receipt, trust, None)?
            .offer
            .ok_or_else(|| invalid("missing English receipt"))?;
        if self.revoked.contains(&item.sha)
            || item.version != self.maximum[2].0
            || item.sha != self.maximum[2].1
            || item.minimum > READER
            || self.archive.len() != item.size
            || digest(&self.archive) != item.sha
        {
            return Err(invalid("corrupt or revoked English snapshot"));
        }
        Ok(Some(item))
    }

    fn accept(&mut self, catalog: &Catalog, raw: &[u8]) -> io::Result<bool> {
        let i = usize::from(catalog.channel == "beta");
        let (serial, sha) = &self.catalog[i];
        let hash = digest(raw);
        if catalog.serial < *serial || catalog.serial == *serial && hash != *sha {
            return Err(invalid("catalog rollback or conflict"));
        }
        if catalog.serial == *serial {
            return Ok(false);
        }
        self.catalog[i] = (catalog.serial, hash);
        self.revoked.extend(catalog.revoked.iter().cloned());
        if let Some(item) = &catalog.offer {
            let (v, sha) = &self.maximum[i];
            if item.version < *v
                || item.version == *v && item.sha != *sha
                || self.revoked.contains(&item.sha)
            {
                return Err(invalid("English rollback, conflict or revocation"));
            }
            self.maximum[i] = (item.version, item.sha.clone());
        }
        if self.revoked.contains(&self.maximum[2].1) {
            self.restore();
        }
        Ok(true)
    }

    fn compatible(&self, item: &Offer) -> bool {
        let (v, sha) = &self.maximum[2];
        item.minimum <= READER
            && !self.revoked.contains(&item.sha)
            && (item.version > *v || item.version == *v && item.sha == *sha)
    }
}

pub fn read_verified(path: &Path) -> io::Result<English> {
    let s = State::read(path)?;
    s.installed(&Trust::official())?
        .ok_or_else(|| invalid("no English upgrade"))?
        .read(&s.archive)
}

#[derive(Default, Debug)]
pub struct Info {
    pub current: u32,
    pub available: u32,
    pub size: usize,
    pub sha: String,
    pub compatible: bool,
    pub damaged: bool,
}

pub struct Store {
    path: PathBuf,
    trust: Trust,
}

impl Store {
    pub fn new(dir: &Path) -> Self {
        Self {
            path: dir.join(FILE),
            trust: Trust::official(),
        }
    }
    fn info(&self, s: &State, offer: Option<&Offer>) -> Info {
        let active = s.installed(&self.trust);
        let mut result = Info {
            current: active
                .as_ref()
                .ok()
                .and_then(|o| o.as_ref())
                .map_or(1, |a| a.version),
            damaged: active.is_err(),
            ..Info::default()
        };
        if let Some(item) = offer {
            result.available = item.version;
            result.sha = item.sha.clone();
            result.size = item.size;
            result.compatible = s.compatible(item);
        }
        result
    }

    pub fn status(&self) -> io::Result<Info> {
        Ok(self.info(&State::read(&self.path)?, None))
    }
    pub fn restore(&self) -> io::Result<Info> {
        let _lock = crate::file::lock(&self.path)?;
        let mut s = State::read(&self.path)?;
        s.restore();
        s.save(&self.path)?;
        Ok(self.info(&s, None))
    }

    pub fn update(&self, channel: &str, raw: &[u8], archive: Option<&[u8]>) -> io::Result<Info> {
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(|_| invalid("clock"))?
            .as_secs();
        self.at(channel, raw, archive, now)
    }
    fn at(&self, channel: &str, raw: &[u8], archive: Option<&[u8]>, now: u64) -> io::Result<Info> {
        let catalog = Catalog::verify(raw, &self.trust, Some((channel, now)))?;
        let _lock = crate::file::lock(&self.path)?;
        let mut s = State::read(&self.path)?;
        if s.accept(&catalog, raw)? {
            // A signed revocation takes effect even if the replacement
            // download never arrives, or is corrupt.
            s.save(&self.path)?;
        }
        if let Some(bytes) = archive {
            let offer = catalog
                .offer
                .as_ref()
                .ok_or_else(|| invalid("no English offer"))?;
            if !s.compatible(offer) {
                return Err(invalid("incompatible or older English version"));
            }
            offer.read(bytes)?;
            s.damaged = false;
            s.maximum[2] = (offer.version, offer.sha.clone());
            s.receipt = raw.to_vec();
            s.archive = bytes.to_vec();
            s.save(&self.path)?;
        }
        Ok(self.info(&s, catalog.offer.as_ref()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::{engine::general_purpose::STANDARD, Engine};
    use flate2::{write::GzEncoder, Compression};
    use p256::ecdsa::{signature::Signer, Signature, SigningKey};
    use std::fs;
    use std::sync::atomic::{AtomicU64, Ordering};

    // The test signer can never be configured by the CLI or the C interface.
    fn signer() -> SigningKey {
        SigningKey::from_slice(&[37u8; 32]).unwrap()
    }
    fn trust() -> Trust {
        Trust {
            id: "test".into(),
            key: *signer().verifying_key(),
        }
    }
    fn signed(
        channel: &str,
        serial: u32,
        version: u32,
        archive: &[u8],
        revoked: &[String],
    ) -> Vec<u8> {
        let mut payload = json!({"format":"PreludeLanguages1","serial":serial,"channel":channel,
            "issued":1000,"expires":3000,"packs":[],"revoked":revoked});
        if !archive.is_empty() {
            payload["english"] = json!({"code":"en","version":version,"minApp":60,"size":archive.len(),"sha256":digest(archive)});
        }
        let bytes = serde_json::to_vec(&payload).unwrap();
        let signature: Signature = signer().sign(&bytes);
        serde_json::to_vec(&json!({"keyId":"test","payload":STANDARD.encode(bytes),
            "signature":STANDARD.encode(signature.to_der().as_bytes())}))
        .unwrap()
    }

    fn fixture() -> (PathBuf, Store) {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let dir = std::env::temp_dir().join(format!(
            "prelude-en-{}-{}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&dir).unwrap();
        let store = Store {
            path: dir.join(FILE),
            trust: trust(),
        };
        (dir, store)
    }

    #[test]
    fn validate_catalog_even_without_english() {
        assert_eq!(Trust::official().id, "3cc3a5dcac74f729");
        let raw = signed("stable", 12, 0, &[], &[]);
        assert!(Catalog::verify(&raw, &Trust::official(), None).is_err());
        assert!(Catalog::verify(&raw, &trust(), Some(("stable", 3000))).is_err());
        assert!(Catalog::verify(&raw, &trust(), Some(("beta", 1001))).is_err());
        let mut bad: Value = serde_json::from_slice(&raw).unwrap();
        bad["payload"] = json!(STANDARD.encode(b"{}"));
        assert!(Catalog::verify(&serde_json::to_vec(&bad).unwrap(), &trust(), None).is_err());
        let (dir, s) = fixture();
        assert_eq!(s.at("stable", &raw, None, 1000).unwrap().current, 1);
        assert!(s
            .at("stable", &signed("stable", 11, 0, &[], &[]), None, 1001)
            .is_err());
        assert!(s
            .at(
                "stable",
                &signed("stable", 12, 2, b"other", &[]),
                None,
                1001
            )
            .is_err());
        assert_eq!(
            s.at("beta", &signed("beta", 1, 2, b"other", &[]), None, 1001)
                .unwrap()
                .available,
            2
        );
        fs::remove_dir_all(dir).unwrap();
    }

    fn gzip(raw: &[u8]) -> Vec<u8> {
        let mut encoder = GzEncoder::new(Vec::new(), Compression::fast());
        encoder.write_all(raw).unwrap();
        encoder.finish().unwrap()
    }

    fn read_fixture(path: &Path) -> io::Result<English> {
        let state = State::read(path)?;
        state
            .installed(&trust())?
            .ok_or_else(|| invalid("missing test receipt"))?
            .read(&state.archive)
    }

    #[test]
    fn live_session_switches_only_between_words() {
        use shurufa_engine::native::{ffi::*, key};
        use std::ffi::{CStr, CString};

        let Some(root) = std::env::var_os("PRELUDE_TEST_ASSETS") else {
            return;
        };
        let (dir, store) = fixture();
        let mut bytes = fs::read(Path::new(&root).join("english.bin")).unwrap();
        bytes[4..8].copy_from_slice(&2u32.to_be_bytes());
        let extra = b"preludetestword\t1\n";
        let size = u32::from_be_bytes(bytes[42..46].try_into().unwrap()) as usize;
        bytes[42..46].copy_from_slice(&((size + extra.len()) as u32).to_be_bytes());
        bytes.splice(46 + size..46 + size, extra.iter().copied());
        // Make a visible change to the final English key projection too.
        let mut end = 42;
        for _ in 0..5 {
            end += 4 + u32::from_be_bytes(bytes[end..end + 4].try_into().unwrap()) as usize;
        }
        let z = end - 4 * (60 - 26 - 25);
        bytes[z..z + 4].copy_from_slice(&100f32.to_le_bytes());
        let archive = gzip(&bytes);
        let catalog = signed("beta", 1, 2, &archive, &[]);
        let root = CString::new(root.to_str().unwrap()).unwrap();
        // Exercise the same C boundary used by the keyboard extension. Only
        // this test reader can verify our local, ephemeral catalog.
        unsafe {
            let data = prelude_load(root.as_ptr());
            assert!(!data.is_null());
            (*data).configure_english(store.path.clone(), read_fixture);
            let session = prelude_create(data, 1);
            prelude_unload(data);
            assert!(!session.is_null());
            assert_eq!(prelude_key(session, key::SET_ENGLISH_PREDICT, 0), 1);
            let check = |text: &str, updated: bool| {
                let text = CString::new(text).unwrap();
                assert_eq!(prelude_english_after(session, text.as_ptr()), 1);
                let mut view: View = std::mem::zeroed();
                assert_eq!(prelude_view(session, &mut view), 1);
                let changed = view.count > 0
                    && CStr::from_ptr(view.words[0]).to_bytes() == b"preludetestword";
                assert_eq!(changed, updated);
                let mut keys = [0f32; 26];
                assert_eq!(prelude_english_keys(session, keys.as_mut_ptr()), 1);
                assert_eq!(keys[25] > 0.95, updated);
            };
            check("preludetes", false);
            store.at("beta", &catalog, Some(&archive), 1500).unwrap();
            check("preludetest", false);
            check("first preludetes", true);
            store.restore().unwrap();
            check("first preludetest", true);
            check("second preludetes", false);
            prelude_destroy(session);
        }
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn atomic_install_restore_revoke() {
        let Some(root) = std::env::var_os("PRELUDE_TEST_ASSETS") else {
            return;
        };
        let mut bytes = fs::read(Path::new(&root).join("english.bin")).unwrap();
        let (dir, s) = fixture();
        bytes[4..8].copy_from_slice(&2u32.to_be_bytes());
        let v2 = gzip(&bytes);
        let raw = signed("beta", 1, 2, &v2, &[]);
        assert!(s.at("beta", &raw, Some(&v2[..10]), 1500).is_err());
        assert_eq!(s.status().unwrap().current, 1);
        assert_eq!(s.at("beta", &raw, Some(&v2), 1501).unwrap().current, 2);
        let installed = State::read(&s.path).unwrap();
        let offer = installed.installed(&trust()).unwrap().unwrap();
        assert_eq!(offer.read(&installed.archive).unwrap().version(), 2);
        assert!(installed.installed(&Trust::official()).is_err());
        assert!(s.at("beta", &raw, Some(&v2), 4000).is_err());
        assert!(!s.status().unwrap().damaged); // expiry doesn't break offline use
        let equiv = signed("beta", 2, 2, b"other", &[]);
        assert!(s.at("beta", &equiv, None, 1700).is_err());
        assert_eq!(s.restore().unwrap().current, 1);
        assert!(s.at("beta", &equiv, None, 1700).is_err());
        fs::write(s.path.with_extension("pending"), b"interrupted").unwrap();
        assert_eq!(s.at("beta", &raw, Some(&v2), 1700).unwrap().current, 2);
        bytes[4..8].copy_from_slice(&3u32.to_be_bytes());
        let mut v3 = gzip(&bytes);
        let r3 = signed("beta", 2, 3, &v3, &[]);
        v3[1000] ^= 1;
        assert!(s.at("beta", &r3, Some(&v3), 1800).is_err());
        assert_eq!(s.status().unwrap().current, 2);
        v3[1000] ^= 1;
        assert_eq!(s.at("beta", &r3, Some(&v3), 1800).unwrap().current, 3);
        let old = signed("stable", 1, 2, &v2, &[]);
        assert!(!s.at("stable", &old, None, 1900).unwrap().compatible);
        assert!(s.at("stable", &old, Some(&v2), 1900).is_err());
        let mut corrupted = fs::read(&s.path).unwrap();
        *corrupted.last_mut().unwrap() ^= 1;
        fs::write(&s.path, &corrupted).unwrap();
        assert!(s.status().unwrap().damaged);
        assert_eq!(s.at("beta", &r3, Some(&v3), 1900).unwrap().current, 3);
        fs::write(&s.path, b"PEU").unwrap();
        let status = s.status().unwrap();
        assert!(status.damaged && status.current == 1);
        assert!(s.at("beta", &raw, Some(&v2), 1900).is_err());
        assert_eq!(s.at("beta", &r3, Some(&v3), 1900).unwrap().current, 3);
        let revoke = signed("stable", 2, 0, &[], &[digest(&v3)]);
        assert_eq!(s.at("stable", &revoke, None, 2000).unwrap().current, 1);
        fs::write(&s.path, b"").unwrap();
        assert_eq!(s.restore().unwrap().current, 1);
        assert!(s.at("beta", &r3, Some(&v3), 2000).is_err());
        assert!(s.at("beta", &raw, Some(&v2), 2000).is_err());
        fs::remove_dir_all(dir).unwrap();
    }
}
