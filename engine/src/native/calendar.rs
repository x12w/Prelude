//! Local civil time is supplied by the desktop adapter. No timezone or OS
//! assumptions in the engine. Date-only calculations do not go through DST.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Clock {
    pub year: u32,
    pub month: u32,
    pub day: u32,
    pub hour: u32,
    pub minute: u32,
    pub second: u32,
}

fn days(y: u32, m: u32) -> u32 {
    match m {
        2 if y.is_multiple_of(400) || (y.is_multiple_of(4) && !y.is_multiple_of(100)) => 29,
        2 => 28,
        4 | 6 | 9 | 11 => 30,
        1..=12 => 31,
        _ => 0,
    }
}

fn plain(value: u32) -> String {
    let mut v = Vec::new();
    super::number::numerals(&value.to_string(), &mut v);
    v.remove(0)
}
impl Clock {
    fn valid(self) -> bool {
        (1..=9999).contains(&self.year)
            && (1..=days(self.year, self.month)).contains(&self.day)
            && self.hour < 24
            && self.minute < 60
            && self.second < 60
    }
    fn shifted(mut self, mut by: i32) -> Self {
        while by > 0 {
            self.day += 1;
            if self.day > days(self.year, self.month) {
                self.day = 1;
                self.month += 1;
                if self.month == 13 {
                    self.year += 1;
                    self.month = 1;
                }
            }
            by -= 1;
        }
        if by < 0 {
            if self.day == 1 {
                if self.month == 1 {
                    self.year -= 1;
                    self.month = 12;
                } else {
                    self.month -= 1;
                }
                self.day = days(self.year, self.month);
            } else {
                self.day -= 1;
            }
        }
        self
    }
    fn dayname(self) -> char {
        let y = self.year - u32::from(self.month < 3);
        let offset = [0, 3, 2, 5, 0, 3, 5, 1, 4, 6, 2, 4][self.month as usize - 1];
        let i = (y + y / 4 - y / 100 + y / 400 + offset + self.day) % 7;
        ['日', '一', '二', '三', '四', '五', '六'][i as usize]
    }
    fn iso(self) -> String {
        format!("{:04}-{:02}-{:02}", self.year, self.month, self.day)
    }
    fn hm(self) -> String {
        format!("{:02}:{:02}", self.hour, self.minute)
    }
    fn dates(self, out: &mut Vec<String>) {
        if !self.valid() {
            return;
        }
        let md = format!("{}月{}日", self.month, self.day);
        let year: String = self
            .year
            .to_string()
            .bytes()
            .map(|b| {
                ['〇', '一', '二', '三', '四', '五', '六', '七', '八', '九'][(b - b'0') as usize]
            })
            .collect();
        out.extend([
            format!("{}年{md}", self.year),
            self.iso(),
            format!("{md}星期{}", self.dayname()),
            format!("{year}年{}月{}日", plain(self.month), plain(self.day)),
            format!("星期{}", self.dayname()),
        ]);
    }
    fn times(self, seconds: bool, out: &mut Vec<String>) {
        if !self.valid() {
            return;
        }
        let (h, m, s) = (self.hour, self.minute, self.second);
        out.push(if seconds {
            format!("{}:{s:02}", self.hm())
        } else {
            self.hm()
        });
        for han in [false, true] {
            let part = |n: u32| if han { plain(n) } else { n.to_string() };
            let tail = if m == 0 && !seconds {
                "整".into()
            } else {
                format!("{}分", part(m))
            };
            out.push(format!(
                "{}点{tail}{}",
                part(h),
                if seconds {
                    format!("{}秒", part(s))
                } else {
                    String::new()
                }
            ));
        }
        if !seconds {
            out.push(format!("{}:{s:02}", self.hm()));
        }
    }
}

pub(super) fn named(raw: &str, nine: bool) -> Option<&str> {
    if nine {
        return [
            "riqi", "shijian", "xingqi", "jintian", "mingtian", "houtian", "zuotian", "xianzai",
        ]
        .into_iter()
        .find(|w| super::data::t9(w) == raw);
    }
    match raw {
        "rq" | "riqi" | "jintian" | "jrrq" | "jinri" | "mingtian" | "houtian" | "zuotian"
        | "sj" | "shijian" | "xianzai" | "dqsj" | "xq" | "xingqi" | "zhouji" | "xingqiji"
        | "rqsj" | "riqishijian" => Some(raw),
        _ => None,
    }
}

pub(super) fn named_values(key: &str, now: Clock, out: &mut Vec<String>) {
    if !now.valid() {
        return;
    }
    match key {
        "" => out.extend([now.hm(), now.iso()]),
        "sj" | "shijian" | "xianzai" | "dqsj" => now.times(false, out),
        "xq" | "xingqi" | "zhouji" | "xingqiji" => out.extend([
            format!("星期{}", now.dayname()),
            format!("周{}", now.dayname()),
        ]),
        "rqsj" | "riqishijian" => out.extend([
            format!("{} {}", now.iso(), now.hm()),
            format!("{} {}:{:02}", now.iso(), now.hm(), now.second),
        ]),
        "mingtian" => now.shifted(1).dates(out),
        "houtian" => now.shifted(2).dates(out),
        "zuotian" => now.shifted(-1).dates(out),
        _ => now.dates(out),
    }
}

pub(super) fn numeric(raw: &str, out: &mut Vec<String>) -> bool {
    fn digits(s: &str) -> bool {
        !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())
    }
    let mut cv = Clock {
        year: 2000,
        month: 1,
        day: 1,
        hour: 0,
        minute: 0,
        second: 0,
    };
    if raw.contains(':') {
        let parts = raw.split(':').collect::<Vec<_>>();
        if (2..=3).contains(&parts.len())
            && parts[0].len() <= 2
            && parts[1..].iter().all(|v| v.len() == 2)
            && parts.iter().all(|s| digits(s))
        {
            cv.hour = parts[0].parse().unwrap();
            cv.minute = parts[1].parse().unwrap();
            if parts.len() == 3 {
                cv.second = parts[2].parse().unwrap();
            }
            cv.times(parts.len() == 3, out);
        }
        return true;
    }
    let compact = raw.len() == 8 && digits(raw);
    let (y, m, d) = if compact {
        (&raw[..4], &raw[4..6], &raw[6..])
    } else {
        let Some(&sep) = raw.as_bytes().get(4).filter(|v| b"./-".contains(v)) else {
            return false;
        };
        let fields = raw.split(sep as char).collect::<Vec<_>>();
        if fields.len() != 3
            || fields[0].len() != 4
            || fields[1].len() > 2
            || fields[2].len() > 2
            || fields.iter().any(|v| !digits(v))
        {
            return false;
        }
        (fields[0], fields[1], fields[2])
    };
    cv.year = y.parse().unwrap();
    cv.month = m.parse().unwrap();
    cv.day = d.parse().unwrap();
    if cv.year >= 1000 && cv.valid() {
        cv.dates(out);
        true
    } else {
        !compact
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn civil_dates() {
        let now = Clock {
            year: 2024,
            month: 2,
            day: 28,
            hour: 7,
            minute: 6,
            second: 8,
        };
        let mut out = vec![];
        named_values("mingtian", now, &mut out);
        assert_eq!(out[0], "2024年2月29日");
        assert_eq!(out[4], "星期四");
        assert_eq!(now.shifted(2).iso(), "2024-03-01");
        let mut out = vec![];
        assert!(numeric("2025-02-29", &mut out) && out.is_empty());
        assert!(numeric("2026/12/20", &mut out) && out[4] == "星期日");
        out.clear();
        assert!(numeric("15:09", &mut out) && out[1] == "15点9分");
        out.clear();
        assert!(numeric("23:60", &mut out) && out.is_empty());
    }
}
