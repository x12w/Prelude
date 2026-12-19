//! Replay pre-existing splits. No learning or persistent state.
//! 5 columns: source, method, context, spelling, target (daily sentence set)
//! 7 columns: source, id, group, length, context, target, spelling (daily words)
//! 4 columns: source, context, target, spelling (open_test.tsv)
//! 1-2 columns: spelling [TAB context] prints choices for manual inspection.
//! --outcomes: replay rows as non-text metrics for comparisons within the same Rust build.
//! --word-scores: one context per line, emit ranked word probabilities.
//! --keystrokes: type through real sessions, reporting first and subsequent key costs.
//! --check-dictionary <data>: check exact single characters, T9 and Wubi codes.
use shurufa_engine::native::{key, Resources, Session};
use std::{
    collections::BTreeMap,
    hash::{DefaultHasher, Hash, Hasher},
    io::{self, BufRead},
    path::Path,
    time::Instant,
};

#[derive(Default)]
struct Stats {
    one: usize,
    three: usize,
    errors: usize,
    chars: usize,
    times: Vec<u128>,
}

fn distance(target: &str, candidate: &str) -> usize {
    let mut row: Vec<_> = (0..=target.chars().count()).collect();
    for (i, a) in candidate.chars().enumerate() {
        let mut diagonal = row[0];
        row[0] = i + 1;
        for (j, b) in target.chars().enumerate() {
            let old = row[j + 1];
            row[j + 1] = (old.min(row[j]) + 1).min(diagonal + usize::from(a != b));
            diagonal = old;
        }
    }
    *row.last().unwrap()
}

fn latency(times: &mut [u128]) -> String {
    times.sort_unstable();
    let n = times.len();
    let avg = times.iter().sum::<u128>() as f64 / n as f64 / 1000.;
    let ms = |p: usize| times[(n * p).div_ceil(100usize) - 1] as f64 / 1000.;
    format!(
        "avg={avg:.3}ms p50={:.3}ms p95={:.3}ms p99={:.3}ms max={:.3}ms",
        ms(50),
        ms(95),
        ms(99),
        ms(100)
    )
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, message)
}

fn digits(code: &str) -> io::Result<String> {
    code.bytes()
        .map(|b| match b {
            b'a'..=b'z' => Ok(b"22233344455566677778889999"[(b - b'a') as usize] as char),
            b'\'' => Ok('\''),
            _ => Err(invalid("invalid T9 source")),
        })
        .collect()
}

fn check_dictionary(engine: &Resources, data: &Path, width: usize) -> io::Result<()> {
    let mut missing = 0;
    for mode in ["pinyin", "t9", "wubi"] {
        let file = if mode == "wubi" {
            "wubi.tsv"
        } else {
            "lexicon.tsv"
        };
        let rows = std::fs::read_to_string(data.join(file))?;
        let mut by_code = BTreeMap::<String, Vec<&str>>::new();
        for row in rows.lines() {
            let mut fields = row.split('\t');
            let word = fields.next().unwrap();
            let code = fields.next().ok_or_else(|| invalid("bad dictionary row"))?;
            if mode != "wubi" && word.chars().count() != 1 {
                continue;
            }
            let key = if mode == "t9" {
                digits(code)?
            } else {
                code.into()
            };
            by_code.entry(key).or_default().push(word);
        }
        if by_code.is_empty() {
            return Err(invalid("empty dictionary"));
        }
        let mut total = 0;
        let before = missing;
        for (key, targets) in by_code {
            let choices = if mode == "wubi" {
                engine.wubi(&key)
            } else {
                engine.query(&key, "", mode == "t9", width)
            };
            for word in targets {
                total += 1;
                if !choices
                    .iter()
                    .any(|c| c.text == word && c.consumed == key.len())
                {
                    if missing < 10 {
                        eprintln!("missing {mode} {key} {word}");
                    }
                    missing += 1;
                }
            }
        }
        println!("{mode}: {total} entries, {} missing", missing - before);
    }
    if missing != 0 {
        return Err(invalid("unreachable dictionary entries"));
    }
    Ok(())
}

fn main() -> io::Result<()> {
    let mut args = std::env::args().skip(1);
    let dir = args.next().ok_or_else(|| {
        invalid("native-eval assets [beam] [--word-scores|--keystrokes|--check-dictionary data] [--outcomes] < cases.tsv")
    })?;
    let (mut width, mut scores, mut replay) = (24usize, false, false);
    let mut check = None;
    let mut outcomes = false;
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--word-scores" => scores = true,
            "--outcomes" => outcomes = true,
            "--keystrokes" => replay = true,
            "--check-dictionary" => {
                check = Some(args.next().ok_or_else(|| invalid("missing data path"))?)
            }
            _ => {
                width = arg
                    .parse()
                    .map_err(|_| invalid("unknown option or invalid width"))?
            }
        }
    }
    if !(2..=64).contains(&width) || (replay && (!matches!(width, 6 | 24) || scores)) {
        return Err(invalid("beam must be 2..64, or 6 or 24 for --keystrokes"));
    }
    let begin = Instant::now();
    let engine = Resources::load(Path::new(&dir))?;
    eprintln!(
        "model={} words={} spelling={} initials={} beam={width} cold={:.1}ms",
        engine.order(),
        engine.has_word_model(),
        engine.has_spelling_model(),
        engine.has_initials_model(),
        begin.elapsed().as_secs_f64() * 1000.
    );
    if let Some(path) = check {
        return check_dictionary(&engine, Path::new(&path), width);
    }
    if scores && !engine.has_word_model() {
        return Err(invalid("missing word model"));
    }
    let mut results = BTreeMap::<String, Stats>::new();
    let mut timings = [Vec::new(), Vec::new()];
    for line in io::stdin().lock().lines() {
        let line = line?;
        if scores {
            let row = engine
                .next_words(&line)
                .into_iter()
                .map(|(word, p)| format!("{word} {p}"))
                .collect::<Vec<_>>()
                .join("\t");
            println!("{row}");
            continue;
        }
        let fields: Vec<_> = line.split('\t').collect();
        let (set, kind, ctx, raw, target) = match fields.as_slice() {
            [s, m, c, k, t] => (*s, *m, *c, *k, *t),
            [s, _, m, _, c, t, k] => (*s, *m, *c, *k, *t),
            [s, c, t, k] => (*s, "full", *c, *k, *t),
            [k, c] => ("", "", *c, *k, ""),
            [k] => ("", "", "", *k, ""),
            _ => return Err(invalid("bad case")),
        };
        let numeric = raw.bytes().next().is_some_and(|b| b.is_ascii_digit());
        let t9 = kind == "t9" || kind.starts_with("t9_") || numeric;
        let keys = if t9 && !numeric {
            digits(raw)?
        } else {
            raw.to_owned()
        };
        let begin = Instant::now();
        let choices = if keys.is_empty() {
            engine.predict(ctx)
        } else if replay {
            let mut session = Session::new(engine.clone(), t9, width == 6);
            if t9 {
                session.key(key::SET_T9, 0);
            }
            session.set_context(ctx);
            for (i, b) in keys.bytes().enumerate() {
                let start = Instant::now();
                if !session.key(b as u32, 0) {
                    return Err(invalid("invalid key in replay"));
                }
                timings[usize::from(i > 0)].push(start.elapsed().as_micros());
            }
            session.page().to_vec()
        } else {
            engine.query(&keys, ctx, t9, width)
        };
        let time = begin.elapsed().as_micros();
        if outcomes && target.is_empty() {
            return Err(invalid("missing evaluation target"));
        }
        if target.is_empty() {
            println!(
                "{keys} [{time}µs] {}",
                choices
                    .iter()
                    .take(10)
                    .map(|c| format!("{}({})", c.text, c.consumed))
                    .collect::<Vec<_>>()
                    .join(" ")
            );
            continue;
        }
        let rank = choices
            .iter()
            .position(|c| c.text == target && c.consumed == keys.len())
            .unwrap_or(usize::MAX);
        let errors = distance(target, choices.first().map_or("", |c| c.text.as_str()));
        if outcomes {
            let mut hash = DefaultHasher::new();
            let mut aligned = 0usize;
            for c in &choices {
                (&c.text, c.consumed, &c.hint).hash(&mut hash);
                if c.consumed == keys.len() && c.text.chars().count() == target.chars().count() {
                    aligned += 1;
                }
            }
            let top = if rank < 5 { rank + 1 } else { 0 };
            let shown = usize::from(!choices.is_empty());
            let exact = rank.checked_add(1).unwrap_or(0);
            println!(
                "{set}\t{kind}\t{top}\t{shown}\t{errors}\t{aligned}\t{exact}\t-\t{:016x}",
                hash.finish()
            );
            continue;
        }
        let stats = results.entry(format!("{set}/{kind}")).or_default();
        stats.one += usize::from(rank == 0);
        stats.three += usize::from(rank < 3);
        stats.errors += errors;
        stats.chars += target.chars().count();
        stats.times.push(time);
    }
    for (group, mut st) in results {
        let n = st.times.len();
        let pct = |k| k as f64 * 100. / n as f64;
        println!(
            "{group:24} n={n:5} top1={:4} ({:5.1}%) top3={:4} ({:5.1}%) cer={:.2}% {}",
            st.one,
            pct(st.one),
            st.three,
            pct(st.three),
            st.errors as f64 * 100. / st.chars as f64,
            latency(&mut st.times)
        );
    }
    for (name, mut times) in ["first", "later"].into_iter().zip(timings) {
        if !times.is_empty() {
            println!("key/{name} n={} {}", times.len(), latency(&mut times));
        }
    }
    Ok(())
}
