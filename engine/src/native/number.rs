//! Bounded V-mode calculator. Reduce rational numbers before every operation,
//! reject overflow and round only the display, never an intermediate result.
#[derive(Clone, Copy, Debug)]
struct Value(i128, i128);

fn gcd(mut a: i128, mut b: i128) -> i128 {
    while b != 0 {
        (a, b) = (b, a % b);
    }
    a
}

impl Value {
    fn new(mut a: i128, mut b: i128) -> Option<Self> {
        if a == i128::MIN || b == i128::MIN || b == 0 {
            return None;
        }
        if b < 0 {
            (a, b) = (-a, -b);
        }
        let d = gcd(a.abs(), b);
        (a.abs() / b < 10i128.pow(32)).then_some(Self(a / d, b / d))
    }

    fn add(self, other: Self) -> Option<Self> {
        let d = gcd(self.1, other.1);
        let a = self.0.checked_mul(other.1 / d)?;
        let b = other.0.checked_mul(self.1 / d)?;
        Self::new(a.checked_add(b)?, (self.1 / d).checked_mul(other.1)?)
    }

    fn mul(self, other: Self) -> Option<Self> {
        let p = gcd(self.0.abs(), other.1);
        let q = gcd(self.1, other.0.abs());
        Self::new(
            (self.0 / p).checked_mul(other.0 / q)?,
            (self.1 / q).checked_mul(other.1 / p)?,
        )
    }

    fn render(self) -> Option<(String, bool)> {
        let n = self.0.abs();
        let mut whole = n / self.1;
        let mut r = n % self.1;
        let mut frac = Vec::new();
        let mut precision = 12;
        while r > 0 && frac.len() < precision {
            let digit = r.checked_mul(10)?;
            r = digit % self.1;
            frac.push(b'0' + (digit / self.1) as u8);
            if whole == 0 && digit < self.1 && frac.len() + 12 == precision + 1 {
                precision += 1;
            }
        }
        if r >= self.1 - r {
            while frac.last() == Some(&b'9') {
                frac.pop();
            }
            if let Some(v) = frac.last_mut() {
                *v += 1;
            } else {
                whole += 1;
            }
        }
        while frac.last() == Some(&b'0') {
            frac.pop();
        }
        let mut result = format!("{}{whole}", if self.0 < 0 { "-" } else { "" });
        if !frac.is_empty() {
            result.push('.');
            result.push_str(std::str::from_utf8(&frac).ok()?);
        }
        Some((result, r != 0))
    }
}

struct Parser<'a> {
    s: &'a [u8],
    count: usize,
}

impl Parser<'_> {
    fn take(&mut self, c: u8) -> bool {
        if self.s.first() == Some(&c) {
            self.s = &self.s[1..];
            return true;
        }
        false
    }

    fn term(&mut self, depth: usize) -> Option<Value> {
        if depth > 12 || self.count > 24 {
            return None;
        }
        let sign = if self.take(b'-') {
            -1
        } else {
            self.take(b'+');
            1
        };
        let mut v = if self.take(b'(') {
            let sub = self.expr(depth + 1, false)?;
            self.take(b')').then_some(sub)?
        } else {
            let (mut a, mut b, mut digits, mut decimal) = (0i128, 1, 0, false);
            while let Some(&c) = self.s.first() {
                if c == b'.' && !decimal {
                    decimal = true;
                } else if c.is_ascii_digit() {
                    digits += 1;
                    if digits > 28 {
                        return None;
                    }
                    a = 10 * a + (c - b'0') as i128;
                    if decimal {
                        b *= 10;
                    }
                } else {
                    break;
                }
                self.s = &self.s[1..];
            }
            if digits == 0 || (decimal && b == 1) {
                return None;
            }
            Value::new(a, b)?
        };
        v.0 *= sign;
        if self.take(b'%') {
            self.count += 1;
            v = v.mul(Value(1, 100))?;
        }
        Some(v)
    }

    fn expr(&mut self, depth: usize, product: bool) -> Option<Value> {
        let mut a = if product {
            self.term(depth)?
        } else {
            self.expr(depth, true)?
        };
        while let Some(&op) = self.s.first() {
            if !(if product {
                b"*/x".contains(&op)
            } else {
                b"+-".contains(&op)
            }) {
                break;
            }
            self.s = &self.s[1..];
            self.count += 1;
            if product {
                let mut b = self.term(depth)?;
                if op == b'/' {
                    b = Value::new(b.1, b.0)?;
                }
                a = a.mul(b)?;
            } else {
                let mut b = self.expr(depth, true)?;
                if op == b'-' {
                    b.0 = -b.0;
                }
                a = a.add(b)?;
            }
        }
        Some(a)
    }
}

pub(super) fn evaluate(input: &str) -> Option<(String, bool)> {
    if input.len() > 64 {
        return None;
    }
    let mut p = Parser {
        s: input.strip_suffix('=').unwrap_or(input).as_bytes(),
        count: 0,
    };
    let v = p.expr(0, false)?;
    if !p.s.is_empty() || !(1..=24).contains(&p.count) {
        return None;
    }
    v.render()
}

fn digit(n: u8, big: bool) -> char {
    (if big {
        "零壹贰叁肆伍陆柒捌玖"
    } else {
        "零一二三四五六七八九"
    })
    .chars()
    .nth((n - b'0') as usize)
    .unwrap()
}

fn digits(s: &str, big: bool) -> String {
    s.bytes().map(|b| digit(b, big)).collect()
}

fn whole(s: &str, big: bool) -> String {
    let small = if big {
        [' ', '拾', '佰', '仟']
    } else {
        [' ', '十', '百', '千']
    };
    let mut out = String::new();
    let mut gap = false;
    for (g, group) in s.as_bytes().rchunks(4).enumerate().rev() {
        let mut used = false;
        for (i, &n) in group.iter().enumerate() {
            if n == b'0' {
                gap |= !out.is_empty();
                continue;
            }
            if gap {
                out.push('零');
            }
            gap = false;
            let p = group.len() - i - 1;
            if big || !out.is_empty() || n != b'1' || p != 1 {
                out.push(digit(n, big));
            }
            if p != 0 {
                out.push(small[p]);
            }
            used = true;
        }
        if used {
            if g > 0 {
                out.push([' ', '万', '亿', '兆'][g]);
            }
            gap = false;
        }
    }
    if out.is_empty() {
        out.push('零');
    }
    out
}

pub(super) fn numerals(text: &str, out: &mut Vec<String>) {
    let raw = text.strip_prefix('-').unwrap_or(text);
    let sign = if raw == text { "" } else { "负" };
    let (a, b) = raw.split_once('.').unwrap_or((raw, ""));
    if a.is_empty()
        || a.len() > 16
        || b.len() > 12
        || raw.ends_with('.')
        || !a.bytes().chain(b.bytes()).all(|x| x.is_ascii_digit())
    {
        return;
    }
    let plain = whole(a, false);
    let formal = whole(a, true);
    let with_fraction = |big| {
        if b.is_empty() {
            String::new()
        } else {
            format!("点{}", digits(b, big))
        }
    };
    if b.is_empty() && a.starts_with('0') && a.len() > 1 {
        out.push(format!("{sign}{}", digits(a, false)));
    }
    out.push(format!("{sign}{plain}{}", with_fraction(false)));
    if sign.is_empty() && b.len() <= 2 {
        let (j, f) = (
            b.as_bytes().first().copied().unwrap_or(b'0'),
            b.as_bytes().get(1).copied().unwrap_or(b'0'),
        );
        let mut s = format!("{formal}元");
        if j > b'0' {
            s.push(digit(j, true));
            s.push('角');
        }
        if f > b'0' {
            if j == b'0' && formal != "零" {
                s.push('零');
            }
            s.push(digit(f, true));
            s.push('分');
        } else if j == b'0' {
            s.push('整');
        }
        out.push(s);
    }
    out.push(format!("{sign}{formal}{}", with_fraction(true)));
    if b.is_empty() && a.len() > 1 {
        out.push(format!("{sign}{}", digits(a, false)));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn arithmetic() {
        for (s, r) in [
            ("0.1+0.2", "0.3"),
            ("(2+3)*4=", "20"),
            ("90x5%", "4.5"),
            ("100-45/5", "91"),
            ("1/3*3", "1"),
            ("-.5*3", "-1.5"),
            ("8/4/2", "1"),
            ("0+1/1000000000000000", "0.000000000000001"),
        ] {
            assert_eq!(evaluate(s), Some((r.into(), false)), "{s}");
        }
        assert_eq!(evaluate("2/3"), Some(("0.666666666667".into(), true)));
        for s in [
            "1",
            "1/0",
            "2**4",
            "2..3",
            "1+2)+",
            "(1+2",
            "2e5",
            "0/0",
            "1+=",
            "12345678912345678912345678912*2",
        ] {
            assert!(evaluate(s).is_none(), "{s}");
        }
        let mut out = vec![];
        numerals("10001.05", &mut out);
        assert!(out.contains(&"壹万零壹元零伍分".into()));
        assert_eq!(whole("101000101", false), "一亿零一百万零一百零一");
    }
}
