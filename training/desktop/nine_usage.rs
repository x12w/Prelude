//! Estimate odds of initials vs. mixed spelling from digit transitions.
//! No words are stored. There are 1+8+64+512+4096+32768 histories.
use std::io::{self, Write};

const ORDER: usize = 5;
const SUFFIX: usize = 1 << (3 * ORDER);
const FIRST: usize = (SUFFIX - 1) / 7;
const ROWS: usize = FIRST + SUFFIX;
const T9: &[u8] = include_bytes!("../../prediction/t9.txt");

pub struct Usage {
    counts: Vec<[[u32; 9]; 2]>,
    seed: u64,
}

impl Usage {
    pub fn new() -> Self {
        Usage {
            counts: vec![[[0; 9]; 2]; ROWS],
            seed: 618_760_043,
        }
    }

    fn draw(&mut self, limit: usize) -> usize {
        self.seed ^= self.seed << 13;
        self.seed ^= self.seed >> 7;
        self.seed ^= self.seed << 17;
        (self.seed % limit as u64) as usize
    }

    pub fn observe(&mut self, span: &[(u16, &str)]) {
        let n = span.len();
        let mode = self.draw(5);
        let rate = 20 + self.draw(60);
        let always = self.draw(n);
        let abbreviated = (always + 1 + self.draw(n - 1)) % n;
        // Paired with the very same span. Include the common case where
        // only the final syllable is incomplete.
        for mixed in 0..2 {
            let mut hist = 0;
            let mut len = 0;
            for (i, &(_, py)) in span.iter().enumerate() {
                let full = mixed == 1
                    && if mode == 0 {
                        i + 1 != n
                    } else {
                        i == always || (i != abbreviated && self.draw(100) < rate)
                    };
                let size = if full { py.len() } else { 1 };
                for &b in &py.as_bytes()[..size] {
                    if len == 24 {
                        break;
                    }
                    let digit = (T9[(b - b'a') as usize] - b'2') as usize;
                    self.counts[hist][mixed][digit] += 1;
                    // Histories begin with the empty prefix. After five
                    // digits, retain only the most recent five digits.
                    let next = 1 + 8 * hist + digit;
                    hist = if next < ROWS {
                        next
                    } else {
                        FIRST + (next - ROWS) % SUFFIX
                    };
                    len += 1;
                }
            }
            self.counts[hist][mixed][8] += 1;
        }
    }

    pub fn write(self, mut writer: impl Write) -> io::Result<()> {
        for [plain, mixed] in self.counts {
            let p = plain.iter().sum::<u32>() as f64 + 9.;
            let q = mixed.iter().sum::<u32>() as f64 + 9.;
            for i in 0..9 {
                let x = ((plain[i] as f64 + 1.) * q / ((mixed[i] as f64 + 1.) * p)).ln();
                writer.write_all(&[(16. * x).round() as i8 as u8])?;
            }
        }
        writer.flush()
    }
}
