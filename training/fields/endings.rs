//! Count complete multi-token clause endings from the pinned training files.
//! Both sides must be in a closed vocabulary. Nothing but IDs and counts is emitted.
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufRead, BufReader, Write};

fn main() -> io::Result<()> {
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    if args.len() != 4 {
        return Err(io::Error::other("expected four Chinese train streams"));
    }
    let vocab = io::stdin().lock().lines().collect::<io::Result<Vec<_>>>()?;
    let ids: HashMap<_, _> = vocab
        .iter()
        .enumerate()
        .map(|(i, text)| (text.as_str(), i))
        .collect();
    let mut totals = vec![[0u32; 2]; ids.len()];
    let mut pairs = HashMap::<(usize, usize), [u32; 2]>::new();
    let mut line = String::new();
    let mut clause = String::new();
    let mut ends = Vec::new();
    let mut votes = Vec::new();
    for (source, path) in args.iter().enumerate() {
        let group = usize::from(source != 0);
        let mut file = BufReader::new(File::open(path)?);
        while file.read_line(&mut line)? != 0 {
            votes.clear();
            for chunk in line.split('，') {
                clause.clear();
                ends.clear();
                for word in chunk.split_whitespace() {
                    clause.push_str(word);
                    ends.push(clause.len());
                }
                // The filtered train stream contains only three-byte Han
                // characters. Never create an edge across punctuation.
                if clause.len() < 6 || !clause.chars().all(|c| ('一'..='鿿').contains(&c)) {
                    continue;
                }
                for cut in (6..clause.len()).step_by(3) {
                    let tail = if clause.len() - cut <= 18
                        && ends.binary_search(&cut).is_ok_and(|i| i + 2 < ends.len())
                    {
                        ids.get(&clause[cut..])
                    } else {
                        None
                    };
                    for bytes in (6..=cut.min(15)).step_by(3) {
                        if let Some(&x) = ids.get(&clause[cut - bytes..cut]) {
                            totals[x][group] += 1;
                            if let Some(&y) = tail {
                                votes.push((x, y));
                            }
                        }
                    }
                }
            }
            votes.sort_unstable();
            votes.dedup();
            for &pair in &votes {
                pairs.entry(pair).or_default()[group] += 1;
            }
            line.clear();
        }
    }
    let mut out = io::BufWriter::new(io::stdout().lock());
    let mut rows: Vec<_> = pairs.into_iter().filter(|(_, [a, b])| a + b >= 8).collect();
    rows.sort_unstable();
    for ((x, y), [a, b]) in rows {
        let [c, d] = totals[x];
        writeln!(out, "{x} {y} {a} {b} {c} {d}")?;
    }
    out.flush()
}
