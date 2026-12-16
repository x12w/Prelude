//! Offline, bounded-vocabulary extension of training/sentence_prior.py.
//! Only aggregate counts survive. Never concatenate different lines or clauses.
use std::fs::File;
use std::io::{self, BufRead, BufReader, BufWriter, Write};
use std::path::Path;

const BITS: usize = 12;
const MASK: u64 = (1 << BITS) - 1;
const ORDER: usize = 5;

#[derive(Debug)]
struct Row {
    key: u64,
    count: u32,
    probability: f64,
    backoff: f64,
    size: u16,
}

fn suffix_probability(tables: &[Vec<Row>], key: u64) -> f64 {
    let n = tables.len();
    let suffix = key & ((1 << (n * BITS)) - 1);
    if let Ok(i) = tables[n - 1].binary_search_by_key(&suffix, |r| r.key) {
        return tables[n - 1][i].probability;
    }
    let prev = &tables[n - 2];
    let backoff = prev
        .binary_search_by_key(&(suffix >> BITS), |r| r.key)
        .map(|i| prev[i].backoff)
        .unwrap_or(1.);
    backoff * suffix_probability(&tables[..n - 1], key)
}

fn count_order(text: &[u16], n: usize, cutoff: u32) -> Vec<Row> {
    // One sorted 64-bit column at a time, including the most frequent 4095
    // Chinese characters in the existing vocabulary. Zero breaks the history.
    let mask = (1 << (n * BITS)) - 1;
    let mut windows = Vec::with_capacity(text.len());
    let mut key = 0;
    for &id in text {
        key = if id == 0 {
            0
        } else {
            (key << BITS | id as u64) & mask
        };
        if key >> ((n - 1) * BITS) != 0 {
            windows.push(key);
        }
    }
    windows.sort_unstable();
    let mut rows = Vec::new();
    for group in windows.chunk_by(|a, b| a == b) {
        if group.len() >= cutoff as usize {
            rows.push(Row {
                key: group[0],
                count: group.len() as u32,
                probability: 0.,
                backoff: 1.,
                size: 0,
            });
        }
    }
    rows
}

fn fit(text: &[u16], alphabet: usize) -> Vec<Vec<Row>> {
    let mut counts = vec![50u32; alphabet + 1];
    for &id in text {
        counts[id as usize] += 1;
    }
    let total: u64 = counts[1..].iter().map(|&x| u64::from(x)).sum();
    let singles = (1..=alphabet)
        .map(|i| Row {
            key: i as u64,
            count: counts[i],
            probability: counts[i] as f64 / total as f64,
            backoff: 1.,
            size: 0,
        })
        .collect();
    let mut tables: Vec<Vec<Row>> = vec![singles];
    // Non-decreasing cutoffs ensure every retained child has a parent.
    for (order, cutoff) in [(2, 6), (3, 6), (4, 8), (5, 10)] {
        let mut children = count_order(text, order, cutoff);
        let mut first = 0;
        for i in 0..tables[order - 2].len() {
            let row = &mut tables[order - 2][i];
            let mut end = first;
            let mut covered = 0;
            while end < children.len() && children[end].key >> BITS == row.key {
                covered += children[end].count;
                end += 1;
            }
            if end == first {
                continue;
            }
            row.size = (end - first) as u16;
            // Keep a little lower-order mass even for very common histories.
            let denom = row.count as f64 * 1.04 + 20. + 1.5 * row.size as f64;
            row.backoff = 1. - covered as f64 / denom;
            let backoff = row.backoff;
            for child in &mut children[first..end] {
                child.probability =
                    child.count as f64 / denom + backoff * suffix_probability(&tables, child.key);
            }
            first = end;
        }
        assert_eq!(first, children.len());
        eprintln!("{order}-gram: {} records (cutoff {cutoff})", children.len());
        tables.push(children);
    }
    tables
}

fn cost(p: f64) -> u8 {
    assert!(p > 0. && p <= 1.000001);
    (-16. * p.ln()).round().clamp(0., 255.) as u8
}

fn main() -> io::Result<()> {
    let mut args = std::env::args_os().skip(1);
    let vocab = std::fs::read_to_string(args.next().expect("vocab.txt"))?;
    let dest = args.next().expect("output model");
    let alphabet: Vec<u16> = vocab
        .lines()
        .filter_map(|s| {
            let ch = s.chars().next()?;
            (s.chars().count() == 1 && ('一'..='鿿').contains(&ch)).then_some(ch as u16)
        })
        .take(MASK as usize)
        .collect();
    let mut ids = vec![0u16; 65536];
    for (i, &ch) in alphabet.iter().enumerate() {
        assert_eq!(ids[ch as usize], 0);
        ids[ch as usize] = i as u16 + 1;
    }
    let mut text = Vec::new();
    for name in args {
        eprintln!("{} …", Path::new(&name).display());
        let mut input = BufReader::new(File::open(name)?);
        let mut line = String::new();
        while input.read_line(&mut line)? > 0 {
            for ch in line.chars().filter(|&ch| ch != ' ') {
                let id = ids.get(ch as usize).copied().unwrap_or(0);
                if id != 0 || text.last() != Some(&0) {
                    text.push(id);
                }
            }
            if text.last() != Some(&0) {
                text.push(0);
            }
            line.clear();
        }
    }
    assert!(!text.is_empty());
    let tables = fit(&text, alphabet.len());
    let mut out = BufWriter::new(File::create(dest)?);
    out.write_all(b"WX05")?;
    for table in &tables {
        out.write_all(&(table.len() as u32).to_be_bytes())?;
    }
    for (level, table) in tables.iter().enumerate() {
        for row in table {
            let id = if level == 0 {
                alphabet[row.key as usize - 1]
            } else {
                (row.key & MASK) as u16
            };
            out.write_all(&id.to_be_bytes())?;
            out.write_all(&[cost(row.probability)])?;
            if level + 1 < ORDER {
                out.write_all(&row.size.to_be_bytes())?;
                out.write_all(&[cost(row.backoff)])?;
            }
        }
    }
    out.flush()
}
