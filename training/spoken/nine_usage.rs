//! Append a cold-start usage prior to the P9R2 beam orders. The output
//! stores quantized frequency fingerprints and a small index of recurring
//! combinations of existing word-model IDs. See docs/nine-key-initials.md for the build command.
mod nine_phrases;

use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::Command;

const BASE: usize = 4 + 4 * (512 + 4096 + 32768 + 262144) + 37449 * 9;
const STREAMS: &str = include_str!("../../docs/daily-prediction/streams.sha256");
const PINS: &str = include_str!("../../android/models/prediction.sha256");
const BLOCKED: &str = include_str!("../../prediction/exclusions.txt");

#[derive(Default)]
struct Votes {
    starts: u32,
    clauses: u32,
    messages: u32,
    diversity: u64,
}

fn verify(path: &Path, manifest: &str, name: &str) -> io::Result<()> {
    let sha = Command::new("sha256sum").arg("--").arg(path).output()?;
    let suffix = format!("  {name}");
    if !sha.status.success()
        || !manifest.lines().any(|line| {
            line.strip_suffix(&suffix)
                .is_some_and(|hash| hash.len() == 64 && sha.stdout.starts_with(hash.as_bytes()))
        })
    {
        return Err(io::Error::other(format!("unexpected input {name}")));
    }
    Ok(())
}

fn streams(dir: &Path) -> io::Result<Vec<PathBuf>> {
    let mut paths = Vec::new();
    for name in ["train.lines", "general.train.lines"] {
        let path = dir.join(name);
        verify(&path, STREAMS, &format!("zh/{name}"))?;
        paths.push(path);
    }
    Ok(paths)
}

// Each token has the same ID on both platforms. Calculate an initial
// from the first dictionary reading. At inference the decoder also
// checks every character against the actual keyboard's reading mask.
struct Vocab {
    tag: u32,
    ids: HashMap<String, u16>,
    initials: HashMap<String, Vec<u8>>,
    syllables: Vec<Vec<u8>>,
}

fn digit(c: u8) -> u8 {
    include_bytes!("../../prediction/t9.txt")[(c - b'a') as usize] - b'2'
}

impl Vocab {
    fn load() -> io::Result<Self> {
        let daily = Path::new("prediction/daily-zh.bin");
        let lexicon = Path::new("data/lexicon.tsv");
        verify(daily, PINS, "daily-zh.bin")?;
        verify(lexicon, PINS, "lexicon.tsv")?;
        let data = std::fs::read(daily)?;
        let size = u32::from_be_bytes(data[6..10].try_into().unwrap()) as usize;
        let words = std::str::from_utf8(&data[10..10 + size]).map_err(io::Error::other)?;
        let ids: HashMap<_, _> = words
            .lines()
            .enumerate()
            .map(|(i, s)| (s.to_owned(), (i + 2) as u16))
            .collect();
        let mut initials = HashMap::new();
        for line in std::fs::read_to_string(lexicon)?.lines() {
            let mut cols = line.split('\t');
            let (Some(word), Some(code)) = (cols.next(), cols.next()) else {
                continue;
            };
            if ids.contains_key(word) && word.chars().count() == code.split_whitespace().count() {
                initials.entry(word.to_owned()).or_insert_with(|| {
                    code.split_whitespace()
                        .map(|s| digit(s.as_bytes()[0]))
                        .collect()
                });
            }
        }
        let syllables = include_str!("../../prediction/syllables.txt")
            .split_whitespace()
            .map(|s| s.bytes().map(digit).collect())
            .collect();
        Ok(Self {
            tag: words
                .encode_utf16()
                .fold(0u32, |h, c| h.wrapping_mul(31).wrapping_add(c as u32)),
            ids,
            initials,
            syllables,
        })
    }

    fn encode<const N: usize>(&self, text: &str) -> Option<(Vec<u8>, [u16; N])> {
        // Use the fewest possible words, up to N. Every character in a
        // counted clause is a three-byte BMP Han character.
        let n = text.len() / 3;
        if !(2..=10).contains(&n) {
            return None;
        }
        let mut tokens = [N + 1; 11];
        let mut next = [0usize; 11];
        tokens[n] = 0;
        for i in (0..n).rev() {
            for j in i + 1..=n.min(i + 5) {
                if tokens[j] + 1 < tokens[i] && self.ids.contains_key(&text[3 * i..3 * j]) {
                    tokens[i] = tokens[j] + 1;
                    next[i] = j;
                }
            }
        }
        if tokens[0] > N {
            return None;
        }
        let mut ids = [0; N];
        let mut code = Vec::new();
        let mut i = 0;
        for id in &mut ids[..tokens[0]] {
            let part = &text[i * 3..next[i] * 3];
            *id = self.ids[part];
            if let Some(keys) = self.initials.get(part) {
                code.extend_from_slice(keys);
            } else {
                for j in i..next[i] {
                    code.push(*self.initials.get(&text[3 * j..3 * j + 3])?.first()?);
                }
            }
            i = next[i];
        }
        Some((code, ids))
    }

    fn opening(&self, text: &str) -> Option<(u32, [u16; 4])> {
        let (code, ids) = self.encode(text)?;
        let n = code.len();
        let mut reachable = [false; 9];
        reachable[0] = true;
        for i in 1..=n {
            reachable[i] = self
                .syllables
                .iter()
                .any(|s| code[..i].ends_with(s) && reachable[i - s.len()]);
        }
        if reachable[n] || code.iter().all(|k| *k == code[0]) {
            return None;
        }
        let key = code.into_iter().fold(1u32, |k, d| (k << 3) | d as u32);
        Some((key, ids))
    }
}

fn eligible(text: &str) -> bool {
    // Don't surface repeated symbols, strings of numbers, abuse or
    // promotional phrases in an automatic shortlist.
    let blocked = "加群|加我|约炮|滚开|傻逼|去死|妈的|他妈|他妹|白痴|贱人|混蛋|死胖子|你妈|你妹|智障|傻比|脑残|屌|尼玛|煞笔|操你|自杀|强奸|嫖|死去|去你的|你大爷|鸡巴|广告|关注我|求关注|转发|抽奖|淘宝|私信|微博|微信|爆照|互粉|求粉|中奖|买粉|约吗|求赞";
    !blocked.split('|').any(|s| text.contains(s))
        && !text.chars().collect::<Vec<_>>().windows(3).any(|a| {
            a[0] == a[1] && a[0] == a[2]
                || a.iter().all(|&c| "零一二三四五六七八九十两幺".contains(c))
        })
}

struct Prior {
    tag: u32,
    entries: Vec<u64>,
    openings: Vec<(u32, [u16; 4])>,
}

// Eight BMP characters fit in a u128, so voting itself is collision-free.
fn visit(paths: &[PathBuf], mut vote: impl FnMut(u128, bool, bool, u32)) -> io::Result<()> {
    let mut buf = String::new();
    let mut chars = Vec::new();
    for path in paths {
        let mut lines = BufReader::new(File::open(path)?);
        loop {
            buf.clear();
            if lines.read_line(&mut buf)? == 0 {
                break;
            }
            chars.clear();
            chars.extend(buf.chars().filter(|c| !c.is_whitespace()));
            let tag = chars
                .iter()
                .fold(0u32, |v, &c| v.wrapping_mul(31).wrapping_add(c as u32));
            for part in chars.split(|c| !('一'..='鿿').contains(c)) {
                let mut code = 0u128;
                for (i, &c) in part.iter().take(8).enumerate() {
                    code = (code << 16) | c as u128;
                    if i >= 2 {
                        vote(code, i + 1 == part.len(), i + 1 == chars.len(), tag);
                    }
                }
            }
        }
    }
    Ok(())
}

fn collect(paths: &[PathBuf]) -> io::Result<Prior> {
    let vocab = Vocab::load()?;
    // A saturating prefilter avoids keeping millions of one-offs. Collisions
    // can only cause extra exact counts in the second pass.
    let bucket = |mut k: u128| {
        k ^= k >> 67;
        k = k.wrapping_mul(0x9e3779b97f4a7c15);
        ((k >> 31) ^ k) as usize & ((1 << 26) - 1)
    };
    let mut filter = vec![0u8; 1 << 26];
    visit(paths, |key, _, _, _| {
        let count = &mut filter[bucket(key)];
        *count = count.saturating_add(1);
    })?;
    let mut tally = HashMap::<u128, Votes>::new();
    visit(paths, |key, clause, msg, tag| {
        if filter[bucket(key)] >= 8 {
            let v = tally.entry(key).or_default();
            v.starts += 1;
            v.clauses += clause as u32;
            v.messages += msg as u32;
            v.diversity |= 1 << (tag % 64);
        }
    })?;
    let mut entries = Vec::new();
    let mut seeds = Vec::new();
    for (key, v) in tally {
        // A repeated message by itself is insufficient. Prefer complete
        // clauses to openings which usually continue into a longer word.
        let count = 0.016 * v.starts as f64 + v.clauses as f64 + 0.4 * v.messages as f64;
        if v.starts < 8 || v.diversity.count_ones() < 4 || count < 9. {
            continue;
        }
        let text: String = (0..8)
            .rev()
            .map(|i| (key >> (16 * i)) as u16)
            .filter(|&n| n != 0)
            .map(|n| char::from_u32(n.into()).unwrap())
            .collect();
        if text.chars().all(|c| c as u16 == key as u16)
            || BLOCKED.trim().split('|').any(|s| text.contains(s))
        {
            continue;
        }
        let hash = text.encode_utf16().fold(0xcbf29ce484222325u64, |h, c| {
            (h ^ c as u64).wrapping_mul(0x100000001b3)
        });
        let weight = (count.ln_1p() * 16.).round().min(255.) as u64;
        entries.push((hash & 0x7fffffffffffff00) | weight);
        if v.clauses >= 10 && v.diversity.count_ones() >= 6 && eligible(&text) {
            if let Some((key, ids)) = vocab.opening(&text) {
                seeds.push((key, std::cmp::Reverse(weight), ids));
            }
        }
    }
    entries.sort_unstable();
    if !(1..=100_000).contains(&entries.len()) || entries.windows(2).any(|w| w[0] >> 8 == w[1] >> 8)
    {
        return Err(io::Error::other("invalid or colliding usage entries"));
    }
    seeds.sort_unstable();
    let mut openings = Vec::new();
    for group in seeds.chunk_by(|a, b| a.0 == b.0) {
        openings.extend(group.iter().take(4).map(|&(key, _, ids)| (key, ids)));
    }
    eprintln!(
        "{} counts, {} word combinations",
        entries.len(),
        openings.len()
    );
    Ok(Prior {
        tag: vocab.tag,
        entries,
        openings,
    })
}

fn main() -> io::Result<()> {
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    let [dir, input] = args.as_slice() else {
        return Err(io::Error::other(
            "expected ZH_STREAM_DIR (NINE_ORDER | --phrases) > output.bin",
        ));
    };
    if input == "--phrases" {
        return nine_phrases::write(Path::new(dir));
    }
    let mut bytes = std::fs::read(input)?;
    if !(bytes.len() == BASE && bytes.starts_with(b"P9R2")
        || bytes.len() >= BASE + 4 && bytes.starts_with(b"P9R3"))
    {
        return Err(io::Error::other("invalid beam orders"));
    }
    let Prior {
        tag,
        entries,
        openings,
    } = collect(&streams(Path::new(dir))?)?;
    bytes.truncate(BASE);
    bytes[..4].copy_from_slice(b"P9R3");
    bytes.extend((entries.len() as u32).to_be_bytes());
    for entry in entries {
        bytes.extend(entry.to_be_bytes());
    }
    bytes.extend(b"VOC1");
    bytes.extend(tag.to_be_bytes());
    bytes.extend((openings.len() as u32).to_be_bytes());
    for (key, ids) in openings {
        bytes.extend(key.to_be_bytes());
        for id in ids {
            bytes.extend(id.to_be_bytes());
        }
    }
    io::stdout().lock().write_all(&bytes)
}
