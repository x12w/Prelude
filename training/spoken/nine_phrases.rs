//! Compact clause-edge priors for cold T9. Only recurrent combinations of
//! existing word IDs survive. Neither corpus lines nor user input are exported.
use super::{eligible, verify, Vocab, BLOCKED, STREAMS};
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufRead, BufReader, Write};
use std::path::{Path, PathBuf};

const MAX: usize = 10;
type Span = [u16; MAX];

#[derive(Default)]
struct Counts {
    starts: u32,
    ends: u32,
    clauses: u32,
    messages: u32,
    contexts: u64,
}

fn visit(paths: &[PathBuf], mut add: impl FnMut(Span, bool, bool, bool, u64)) -> io::Result<()> {
    let mut line = String::new();
    let mut chars = Vec::new();
    for path in paths {
        let mut reader = BufReader::new(File::open(path)?);
        loop {
            line.clear();
            if reader.read_line(&mut line)? == 0 {
                break;
            }
            chars.clear();
            chars.extend(line.chars().filter(|c| !c.is_whitespace()));
            // Occupied hash slots lower-bound the number of distinct messages.
            let hash = chars
                .iter()
                .fold(1u64, |h, &c| h.wrapping_mul(131) ^ c as u64);
            let context = 1u64 << (hash % 64);
            for part in chars.split(|c| !('一'..='鿿').contains(c)) {
                let mut start = Span::default();
                let mut end = Span::default();
                for i in 0..part.len().min(MAX) {
                    let n = i + 1;
                    start[i] = part[i] as u16;
                    end[i] = part[part.len() - n] as u16;
                    if n < 2 {
                        continue;
                    }
                    let whole = n == part.len();
                    add(start, true, whole, n == chars.len(), context);
                    if !whole {
                        let mut suffix = end;
                        suffix[..n].reverse();
                        add(suffix, false, false, false, context);
                    }
                }
            }
        }
    }
    Ok(())
}

fn tally(paths: &[PathBuf]) -> io::Result<HashMap<Span, Counts>> {
    // Only the prefilter is lossy. A collision merely costs another
    // exact count on pass two. Do not keep the singleton strings.
    let bucket = |key: Span| {
        let v = key
            .into_iter()
            .fold(0u64, |h, c| h.wrapping_mul(0x9e3779b97f4a7c15) ^ c as u64);
        (v.wrapping_mul(0x94d049bb133111eb) >> 38) as usize
    };
    let mut coarse = vec![0u8; 1 << 26];
    visit(paths, |word, _, _, _, _| {
        let n = &mut coarse[bucket(word)];
        *n = n.saturating_add(1);
    })?;
    let mut counts = HashMap::<Span, Counts>::new();
    visit(paths, |word, start, clause, message, context| {
        if coarse[bucket(word)] < 6 {
            return;
        }
        let v = counts.entry(word).or_default();
        v.starts += start as u32;
        v.ends += (!start || clause) as u32;
        v.clauses += clause as u32;
        v.messages += message as u32;
        v.contexts |= context;
    })?;
    Ok(counts)
}

#[derive(Clone, Copy)]
struct Phrase {
    key: u32,
    weights: [u8; 3],
    ids: [u16; 6],
}

fn weight(n: f64) -> u8 {
    (16. * n.ln_1p()).round().min(255.) as u8
}

fn phrases(paths: &[PathBuf], vocab: &Vocab) -> io::Result<Vec<Phrase>> {
    let mut all = Vec::new();
    let filter = "私聊|广告|营销|粉丝|原博|转博|博主|爆炸|互关|关注我|网盘|链接|垃圾|癌症|你妈|法轮|操|自残|色情|牛逼|杀人|杀了你|滚蛋|强暴|做爱|名字叫|地址|小三";
    let blocked: Vec<_> = BLOCKED.trim().split('|').chain(filter.split('|')).collect();
    for (span, c) in tally(paths)? {
        let distinct = c.contexts.count_ones();
        if distinct < 5 {
            continue;
        }
        let n = span.iter().take_while(|&&v| v != 0).count();
        let mut weights = [0u8; 3];
        if n >= 3 && c.clauses >= 6 {
            weights[0] = weight(
                c.clauses as f64 + 1.4 * c.messages as f64 + 0.015 * (c.starts + c.ends) as f64,
            );
        }
        // At least six different messages must contain the span, even
        // when it occurs as a standalone clause only two to five times.
        // Keep this tier strictly below weight(6) for the page-tail pass.
        // At five or six digits this only diversifies a page that
        // already has several near-duplicates from the short beam.
        if n >= 5 && distinct >= 6 && (2..6).contains(&c.clauses) {
            weights[0] = weight(c.clauses as f64);
        }
        // Joined hypotheses require stronger evidence at each open edge.
        if n <= 9 && distinct >= 12 {
            for (i, count) in [c.starts, c.ends].into_iter().enumerate() {
                if count >= 32 {
                    weights[i + 1] = weight(count as f64);
                }
            }
        }
        if weights == [0; 3] {
            continue;
        }
        let text = String::from_utf16(&span[..n]).unwrap();
        if !eligible(&text) || blocked.iter().any(|s| text.contains(s)) {
            continue;
        }
        let Some((code, ids)) = vocab.encode(&text) else {
            continue;
        };
        if code.iter().all(|v| *v == code[0]) {
            weights[0] = 0;
        }
        let key = code.into_iter().fold(1u32, |h, k| (h << 3) + k as u32);
        all.push(Phrase { key, weights, ids });
    }
    all.sort_unstable_by_key(|e| (e.key, e.ids));
    // Retain only the strongest items for each role and key. A row can
    // serve several roles. Stable ties use the previously sorted token IDs.
    let mut out = Vec::new();
    for group in all.chunk_by_mut(|a, b| a.key == b.key) {
        for (i, limit) in [5, 4, 4].into_iter().enumerate() {
            group.sort_unstable_by_key(|row| (std::cmp::Reverse(row.weights[i]), row.ids));
            // A low-count clause is useful only in the absence of
            // an established clause. Keep at most one for this key.
            for (j, row) in group.iter_mut().enumerate() {
                if j >= limit || i == 0 && j > 0 && row.weights[0] < weight(6.) {
                    row.weights[i] = 0;
                }
            }
        }
        group.sort_unstable_by_key(|e| (std::cmp::Reverse(e.weights[0]), e.ids));
        out.extend(group.iter().copied().filter(|e| e.weights != [0; 3]));
    }
    Ok(out)
}

pub(super) fn write(dir: &Path) -> io::Result<()> {
    let vocab = Vocab::load()?;
    let mut paths = Vec::new();
    for name in [
        "train.lines",
        "daily.train.lines",
        "general.train.lines",
        "travel.train.lines",
    ] {
        let path = dir.join(name);
        verify(&path, STREAMS, &format!("zh/{name}"))?;
        paths.push(path);
    }
    let rows = phrases(&paths, &vocab)?;
    if !(1..=130_000).contains(&rows.len()) {
        return Err(io::Error::other(format!(
            "unexpected phrase count {}",
            rows.len()
        )));
    }
    let mut body = Vec::with_capacity(4 + 19 * rows.len());
    body.extend(vocab.tag.to_be_bytes());
    for row in &rows {
        body.extend(row.key.to_be_bytes());
        body.extend(row.weights);
        // P9C2 omits padding. The high bit terminates the list of
        // word IDs, so even a six-label row is no larger than P9C1.
        let n = row.ids.iter().take_while(|&&id| id != 0).count();
        assert!(n > 0);
        for (i, &id) in row.ids[..n].iter().enumerate() {
            assert!((2..16384).contains(&id));
            let last = if i + 1 == n { 0x8000 } else { 0 };
            body.extend((id | last).to_be_bytes());
        }
    }
    let mut crc = !0u32;
    for &byte in &body {
        crc ^= byte as u32;
        for _ in 0..8 {
            crc = (crc >> 1) ^ (0xedb88320 & 0u32.wrapping_sub(crc & 1));
        }
    }
    let mut out = io::stdout().lock();
    out.write_all(b"P9C2")?;
    out.write_all(&(rows.len() as u32).to_be_bytes())?;
    out.write_all(&(!crc).to_be_bytes())?;
    out.write_all(&(body.len() as u32).to_be_bytes())?;
    out.write_all(&body)?;
    eprintln!("{} clause-edge priors", rows.len());
    Ok(())
}
