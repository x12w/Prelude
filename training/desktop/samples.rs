//! Make training examples from the segmented Mandarin training streams.
//! Store (input, target) pairs by length bucket, no validation or test data.
use std::collections::HashMap;
use std::fs::{read_to_string, File};
use std::io::{self, BufRead, BufReader, BufWriter, Write};
use std::path::PathBuf;

const VOCAB: u16 = 4096;
const HISTORY: usize = 8;
const IGNORE: u16 = u16::MAX;

mod nine_usage;
struct Samples {
    usage: Option<nine_usage::Usage>,
    seed: u64,
    initials: bool,
    nine: bool,
    syllables: HashMap<String, u16>,
    whole: bool,
    buckets: Vec<BufWriter<File>>,
    bytes: Vec<u8>,
}

impl Samples {
    fn draw(&mut self, n: usize) -> usize {
        self.seed ^= self.seed << 13;
        self.seed ^= self.seed >> 7;
        self.seed ^= self.seed << 17;
        (self.seed % n as u64) as usize
    }

    fn push(&mut self, id: u16, target: u16) {
        self.bytes.extend(id.to_le_bytes());
        self.bytes.extend(target.to_le_bytes());
    }

    fn clause(&mut self, chars: &[(u16, &str)]) -> io::Result<()> {
        // One digit per Han character. Keep utterances intact and batch by
        // exact length, without exposing any preceding text to the encoder.
        if self.nine {
            for span in chars.chunks(24).filter(|s| s.len() >= 3) {
                self.usage.as_mut().unwrap().observe(span);
                self.bytes.clear();
                for &(ch, py) in span {
                    let digit = include_bytes!("../../prediction/t9.txt")[(py.as_bytes()[0] - b'a') as usize];
                    self.push(VOCAB + (digit - b'2') as u16, ch);
                }
                self.buckets[span.len() - 3].write_all(&self.bytes)?;
            }
            return Ok(());
        }
        if self.initials {
            return self.initial_clause(chars);
        }
        if chars.len() < 2 {
            return Ok(());
        }
        for _ in 0..chars.len().div_ceil(12) {
            let limit = (7 + self.draw(12)).min(chars.len());
            let size = if self.draw(4) == 0 {
                2 + self.draw(limit - 1)
            } else {
                limit
            };
            let start = self.draw(chars.len() - size + 1);
            self.bytes.clear();
            if self.draw(4) != 0 {
                for &(ch, _) in &chars[start.saturating_sub(HISTORY)..start] {
                    self.push(ch, IGNORE);
                }
            }
            // Full spelling, pure initials, and mixed spelling. Include both
            // spellings of retroflex initials and interrupted final syllables.
            let mode = self.draw(10);
            let rate = 20 + self.draw(61);
            for (i, &(ch, code)) in chars[start..start + size].iter().enumerate() {
                let mut n = code.len();
                if mode < 3 || (mode < 7 && self.draw(100) < rate) {
                    n = if matches!(&code.as_bytes().get(..2), Some(b"zh" | b"ch" | b"sh"))
                        && self.draw(8) == 0
                    {
                        2
                    } else {
                        1
                    };
                }
                if i + 1 == size && self.draw(6) == 0 {
                    n = 1 + self.draw(n);
                }
                for (j, b) in code.bytes().take(n).enumerate() {
                    self.push(VOCAB + (b - b'a') as u16, if j == 0 { ch } else { 0 });
                }
            }
            let bin = (self.bytes.len() - 1) / 32;
            if bin < self.buckets.len() {
                while self.bytes.len() < 32 * (bin + 1) {
                    self.push(0, IGNORE);
                }
                self.buckets[bin].write_all(&self.bytes)?;
            }
        }
        Ok(())
    }

    /// A row begins with zero to eight known characters. Every remaining
    /// letter stands for exactly one character, including a/e/o initials.
    /// Sample subclauses as well as complete messages. Never join two turns.
    fn initial_clause(&mut self, chars: &[(u16, &str)]) -> io::Result<()> {
        let spoken = !self.syllables.is_empty();
        if chars.len()
            < if spoken {
                3
            } else if self.whole {
                7
            } else {
                4
            }
        {
            return Ok(());
        }
        for i in 0..chars.len().div_ceil(if self.whole { 16 } else { 14 }) {
            // Last pass emphasizes complete messages without left context.
            // Other batches retain interior segments with visible context.
            let complete = self.whole && i == 0 && self.draw(4) != 0;
            let n = if complete { 24 } else { 7 + self.draw(18) }.min(chars.len());
            let size = if spoken {
                (3 + self.draw(10)).min(chars.len())
            } else if !self.whole && self.draw(5) == 0 {
                4 + self.draw(n - 3)
            } else {
                n
            };
            let start = if complete || spoken && self.draw(3) == 0 {
                0
            } else {
                self.draw(chars.len() - size + 1)
            };
            self.bytes.clear();
            let context = if self.whole {
                !complete && self.draw(4) != 0
            } else {
                self.draw(2) == 0
            };
            if context {
                for &(ch, _) in &chars[start.saturating_sub(HISTORY)..start] {
                    self.push(ch, IGNORE);
                }
            }
            for &(ch, code) in &chars[start..start + size] {
                let key = if spoken {
                    self.syllables[code]
                } else {
                    VOCAB + (code.as_bytes()[0] - b'a') as u16
                };
                self.push(key, ch);
            }
            let bin = (self.bytes.len() - 1) / 32;
            while self.bytes.len() < 32 * (bin + 1) {
                self.push(0, IGNORE);
            }
            self.buckets[bin].write_all(&self.bytes)?;
        }
        Ok(())
    }
}

fn main() -> io::Result<()> {
    let mut args = std::env::args_os().skip(1);
    let dir = PathBuf::from(args.next().unwrap());
    let vocab = read_to_string(args.next().unwrap())?;
    let mut ids = vec![0u16; 65536];
    let mut labels = File::create(dir.join("labels"))?;
    for (i, c) in vocab
        .lines()
        .filter_map(|s| {
            let ch = s.chars().next()?;
            (s.chars().count() == 1 && ('一'..='鿿').contains(&ch)).then_some(ch)
        })
        .take(VOCAB as usize - 1)
        .enumerate()
    {
        ids[c as usize] = i as u16 + 1;
        labels.write_all(&(c as u16).to_le_bytes())?;
    }
    let lexicon = read_to_string(args.next().unwrap())?;
    let mut readings = HashMap::new();
    let mut singles = vec![""; 65536];
    for line in lexicon.lines() {
        let mut row = line.split('\t');
        let word = row.next().unwrap();
        let py = row.next().unwrap();
        let c = word.chars().next().unwrap() as usize;
        if word.chars().count() == 1 && c < singles.len() {
            if singles[c].is_empty() {
                singles[c] = py;
            }
        } else {
            readings.entry(word).or_insert(py);
        }
    }
    let mut args = args.peekable();
    let whole = args.peek().is_some_and(|s| s == "--whole");
    let mut syllables = HashMap::new();
    if args.peek().is_some_and(|s| s == "--syllables") {
        let table = read_to_string(dir.join("syllables"))?;
        for (i, value) in table.lines().enumerate() {
            syllables.insert(value.to_owned(), VOCAB + i as u16);
        }
    }
    let initials = whole || !syllables.is_empty() || args.peek().is_some_and(|s| s == "--initials");
    let nine = args.peek().is_some_and(|s| s == "--nine");
    if initials || nine {
        args.next();
    }
    let mut out = Samples {
        usage: nine.then(nine_usage::Usage::new),
        initials,
        nine,
        syllables,
        whole,
        seed: if whole { 80912347 } else { 519237491 },
        buckets: (if nine { 3..=24 } else { 1..=8 })
            .map(|i| File::create(dir.join(format!("{i}.bin"))).map(BufWriter::new))
            .collect::<io::Result<_>>()?,
        bytes: Vec::new(),
    };
    let mut span = Vec::new();
    for path in args {
        let mut input = BufReader::new(File::open(path)?);
        let mut line = String::new();
        while input.read_line(&mut line)? != 0 {
            for word in line.split_whitespace() {
                let mut sounds = readings.get(word).into_iter().flat_map(|p| p.split(' '));
                for c in word.chars().map(|c| c as usize) {
                    let id = ids.get(c).copied().unwrap_or(0);
                    let py = sounds
                        .next()
                        .or_else(|| singles.get(c).copied())
                        .unwrap_or("");
                    if id == 0 || py.is_empty() {
                        out.clause(&span)?;
                        span.clear();
                    } else {
                        span.push((id, py));
                    }
                }
            }
            out.clause(&span)?;
            span.clear();
            line.clear();
        }
    }
    if let Some(usage) = out.usage {
        usage.write(BufWriter::new(File::create(dir.join("odds.bin"))?))?;
    }
    for mut f in out.buckets {
        f.flush()?;
    }
    Ok(())
}
