//! The same ECDSA envelope, validity window and PLE1 archive as Android.
//! This module deliberately has no HTTP client, filesystem or configurable
//! production trust roots.
use base64::{engine::general_purpose::STANDARD, Engine};
use flate2::bufread::GzDecoder;
use p256::ecdsa::{signature::Verifier, Signature, VerifyingKey};
use serde_json::Value;
use sha2::{Digest, Sha256};
use shurufa_engine::native::english::{English, LIMIT};
use std::{
    collections::HashSet,
    io::{self, Read},
};

pub const MANIFEST: usize = 32 * 1024;
pub const ARCHIVE: usize = 5 << 20;
pub const READER: u32 = 60;
const PUBLIC:&str="MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEkvO8VaxcAnoenjRVKQwNKrxUSygtDQAiPoIJb02D9xqkghCQqKDKFsufeqUbbjMQgGN8Xdri9nJXnoT9dgDjsQ==";

pub fn invalid(which: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, which)
}
pub fn digest(data: &[u8]) -> String {
    format!("{:x}", Sha256::digest(data))
}
pub fn valid_hash(s: &str) -> bool {
    s.len() == 64
        && s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

pub struct Trust {
    pub id: String,
    pub key: VerifyingKey,
}

impl Trust {
    pub fn official() -> Self {
        let der = STANDARD.decode(PUBLIC).expect("compiled public key");
        let id = digest(&der)[..16].into();
        Self {
            id,
            key: VerifyingKey::from_sec1_bytes(&der[der.len() - 65..]).expect("P-256"),
        }
    }
}

#[derive(Clone, Debug)]
pub struct Offer {
    pub version: u32,
    pub sha: String,
    pub size: usize,
    pub minimum: u32,
}

pub struct Catalog {
    pub channel: String,
    pub serial: u32,
    pub revoked: Vec<String>,
    pub offer: Option<Offer>,
    #[cfg(not(target_os = "ios"))]
    pub languages: std::collections::BTreeMap<String, Offer>,
}

fn number(v: &Value) -> io::Result<u32> {
    v.as_u64()
        .filter(|n| *n > 0 && *n <= i32::MAX as u64)
        .map(|n| n as u32)
        .ok_or_else(|| invalid("invalid catalog number"))
}

fn b64(v: &Value) -> io::Result<Vec<u8>> {
    STANDARD
        .decode(v.as_str().unwrap_or_default())
        .map_err(|_| invalid("invalid base64"))
}

pub fn verify_envelope(
    data: &[u8],
    trust: &Trust,
    format: &str,
    expected: Option<(&str, u64)>,
) -> io::Result<Value> {
    if data.len() > MANIFEST {
        return Err(invalid("catalog too large"));
    }
    let envelope: Value = serde_json::from_slice(data)?;
    if envelope["keyId"] != trust.id {
        return Err(invalid("untrusted public key"));
    }
    let message = b64(&envelope["payload"])?;
    let signature =
        Signature::from_der(&b64(&envelope["signature"])?).map_err(|_| invalid("invalid DER"))?;
    trust
        .key
        .verify(&message, &signature)
        .map_err(|_| invalid("catalog signature"))?;
    let doc: Value = serde_json::from_slice(&message)?;
    let channel = doc["channel"].as_str().unwrap_or_default();
    number(&doc["serial"])?;
    let issued = doc["issued"]
        .as_u64()
        .ok_or_else(|| invalid("issue time"))?;
    let expires = doc["expires"]
        .as_u64()
        .ok_or_else(|| invalid("expiration"))?;
    if !matches!(channel, "stable" | "beta")
        || doc["format"] != format
        || expires <= issued
        || expires - issued > 366 * 86400
        || expected.is_some_and(|(want, now)| {
            want != channel || issued > now.saturating_add(86400) || expires <= now
        })
    {
        return Err(invalid(
            "wrong channel, incompatible format or expired catalog",
        ));
    }
    Ok(doc)
}

impl Catalog {
    // A previously installed, signed receipt remains usable offline after
    // expiration. Every new check and installation passes the current time.
    pub fn verify(data: &[u8], trust: &Trust, expected: Option<(&str, u64)>) -> io::Result<Self> {
        let doc = verify_envelope(data, trust, "PreludeLanguages1", expected)?;
        let channel = doc["channel"].as_str().unwrap();
        let serial = number(&doc["serial"])?;
        #[cfg(not(target_os = "ios"))]
        let mut languages = std::collections::BTreeMap::new();
        let mut codes = HashSet::new();
        let mut hashes = HashSet::new();
        let mut revoked = vec![];
        for item in doc["revoked"]
            .as_array()
            .ok_or_else(|| invalid("revocations"))?
        {
            let sha = item
                .as_str()
                .filter(|s| valid_hash(s))
                .ok_or_else(|| invalid("revoked digest"))?;
            if hashes.insert(sha) {
                revoked.push(sha.to_owned());
            }
        }
        let packs = doc["packs"]
            .as_array()
            .filter(|a| a.len() <= 48)
            .ok_or_else(|| invalid("pack list"))?;
        let mut offer = None;
        for (pos, item) in packs.iter().chain(doc.get("english")).enumerate() {
            let code = item["code"].as_str().unwrap_or_default();
            let sha = item["sha256"].as_str().unwrap_or_default();
            let size = number(&item["size"])? as usize;
            let version = number(&item["version"])?;
            let minimum = number(&item["minApp"])?;
            if !(2..=3).contains(&code.len())
                || !code.bytes().all(|b| b.is_ascii_lowercase())
                || !codes.insert(code)
                || code == "zh"
                || (code == "en") != (pos == packs.len())
                || !valid_hash(sha)
                || !hashes.insert(sha)
                || size > ARCHIVE
            {
                return Err(invalid("invalid, duplicate or withdrawn language resource"));
            }
            #[cfg(not(target_os = "ios"))]
            if code != "en" {
                languages.insert(
                    code.to_owned(),
                    Offer {
                        version,
                        sha: sha.into(),
                        size,
                        minimum,
                    },
                );
            }
            if code == "en" {
                if version < 2 || minimum < 60 {
                    return Err(invalid("invalid PLE1 version"));
                }
                offer = Some(Offer {
                    version,
                    sha: sha.into(),
                    size,
                    minimum,
                });
            }
        }
        Ok(Self {
            channel: channel.into(),
            serial,
            revoked,
            #[cfg(not(target_os = "ios"))]
            languages,
            offer,
        })
    }
}

impl Offer {
    pub fn read(&self, archive: &[u8]) -> io::Result<English> {
        if self.minimum > READER || archive.len() != self.size || digest(archive) != self.sha {
            return Err(invalid("English archive version, size or SHA-256"));
        }
        let mut gzip = GzDecoder::new(archive);
        let mut raw = Vec::with_capacity((self.size * 2).min(LIMIT));
        gzip.by_ref().take(LIMIT as u64 + 1).read_to_end(&mut raw)?;
        if raw.len() > LIMIT || !gzip.into_inner().is_empty() {
            return Err(invalid("oversized or concatenated gzip"));
        }
        English::parse(&raw, self.version)
    }
}
