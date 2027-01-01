//! Physical keyboard input for PLP1. Keep the original ASCII keystrokes in
//! the composition so editing, cancellation and caret movement stay reversible.
use crate::script_rules::{
    CONSONANTS, KANA, LEAD, LOOKAHEAD, MAX_ROMAJI, SHIFTED, SIMPLE_VOWELS, TRAIL, VOWEL,
};
use std::{collections::HashMap, sync::OnceLock};

fn normalized_ko(raw: &str) -> String {
    raw.chars()
        .map(|c| {
            if SHIFTED.contains(c) {
                c
            } else {
                c.to_ascii_lowercase()
            }
        })
        .collect()
}
pub fn initials(word: &str) -> String {
    word.chars()
        .filter(|c| ('가'..='힣').contains(c))
        .map(|c| LEAD.as_bytes()[(c as usize - 0xac00) / 588] as char)
        .collect()
}
fn strokes(word: &str) -> String {
    let mut out = String::new();
    for c in word.chars() {
        if ('가'..='힣').contains(&c) {
            let i = c as usize - 0xac00;
            out.push(LEAD.as_bytes()[i / 588] as char);
            out.push_str(VOWEL[i / 28 % 21]);
            out.push_str(TRAIL[i % 28]);
        } else {
            out.push(c);
        }
    }
    out
}
fn korean(raw: &str) -> String {
    let s = normalized_ko(raw);
    if !s.is_ascii() {
        return s;
    }
    let mut i = 0;
    let vowel = |i: usize| {
        s.as_bytes()
            .get(i)
            .is_some_and(|b| SIMPLE_VOWELS.as_bytes().contains(b))
    };
    let mut result = String::new();
    while i < s.len() {
        let key = s.as_bytes()[i] as char;
        let lead = LEAD.find(key);
        if let Some(l) = lead {
            i += 1;
            if !vowel(i) {
                result.push(CONSONANTS.chars().nth(l).unwrap());
                continue;
            }
        }
        let Some(v) = (1..=2)
            .rev()
            .find_map(|len| VOWEL.iter().position(|&x| s.get(i..i + len) == Some(x)))
        else {
            result.push(key);
            i += 1;
            continue;
        };
        i += VOWEL[v].len();
        if let Some(l) = lead {
            let tail = (1..=2)
                .rev()
                .filter(|&len| !vowel(i + len))
                .find_map(|len| TRAIL.iter().position(|&x| s.get(i..i + len) == Some(x)))
                .unwrap_or(0);
            result.push(char::from_u32((0xac00 + l * 588 + v * 28 + tail) as u32).unwrap());
            i += TRAIL[tail].len();
        } else {
            result.push(char::from_u32(0x314f + v as u32).unwrap());
        }
    }
    result
}

struct Kana {
    text: &'static str,
    consumed: usize,
}

fn kana() -> &'static HashMap<&'static str, Kana> {
    static MAP: OnceLock<HashMap<&str, Kana>> = OnceLock::new();
    MAP.get_or_init(|| {
        let mut map = HashMap::new();
        for (rules, lookahead) in [(KANA, false), (LOOKAHEAD, true)] {
            for entry in rules.split_ascii_whitespace() {
                let (keys, text) = entry.split_once('=').unwrap();
                let consumed = if lookahead { 1 } else { keys.len() };
                map.insert(keys, Kana { text, consumed });
            }
        }
        map
    })
}

fn japanese(raw: &str) -> String {
    let s = raw.to_ascii_lowercase();
    if !s.is_ascii() {
        return s;
    }
    let map = kana();
    let mut out = String::with_capacity(s.len());
    let mut rest = s.as_str();
    while !rest.is_empty() {
        if let Some(rule) = (1..=rest.len().min(MAX_ROMAJI))
            .rev()
            .find_map(|len| map.get(&rest[..len]))
        {
            out.push_str(rule.text);
            rest = &rest[rule.consumed..];
        } else {
            out.push(rest.as_bytes()[0] as char);
            rest = &rest[1..];
        }
    }
    out
}

fn russian(raw: &str) -> String {
    raw.chars()
        .map(|c| {
            let letters = "\x60qwertyuiop[]asdfghjkl;'zxcvbnm,./";
            if let Some(i) = letters.find(c.to_ascii_lowercase()) {
                let key = "ёйцукенгшщзхъфывапролджэячсмитьбю.".chars().nth(i).unwrap();
                if c.is_ascii_uppercase() {
                    return key.to_uppercase().next().unwrap();
                }
                key
            } else {
                c
            }
        })
        .collect()
}

pub fn compose(code: &str, raw: &str) -> String {
    match code {
        "ja" => japanese(raw),
        "ko" => korean(raw),
        "ru" => russian(raw),
        _ => raw.into(),
    }
}

pub fn fold(code: &str, text: &str) -> String {
    match code {
        "ko" => return strokes(text),
        "ja" => {
            return text
                .chars()
                .map(|c| {
                    if ('ァ'..='ヶ').contains(&c) {
                        char::from_u32(c as u32 - 96).unwrap()
                    } else {
                        c
                    }
                })
                .collect()
        }
        "ru" => return text.to_lowercase().replace('ё', "е"),
        _ => (),
    }
    let mut out = String::new();
    for c in text.chars().flat_map(char::to_lowercase) {
        let simple = match c {
            'á' | 'à' | 'â' | 'ä' | 'ã' | 'å' | 'ā' | 'ă' => 'a',
            'ç' | 'ć' | 'č' => 'c',
            'é' | 'è' | 'ê' | 'ë' | 'ē' | 'ě' => 'e',
            'í' | 'ì' | 'î' | 'ï' | 'ı' => 'i',
            'ñ' | 'ń' => 'n',
            'ó' | 'ò' | 'ö' | 'ô' | 'õ' | 'ø' | 'ō' => 'o',
            'ú' | 'ù' | 'û' | 'ü' | 'ū' => 'u',
            'ý' | 'ÿ' => 'y',
            'ß' => {
                out.push('s');
                's'
            }
            'œ' => {
                out.push('o');
                'e'
            }
            'æ' => {
                out.push('a');
                'e'
            }
            '’' => '\'',
            '\u{300}'..='\u{36f}' => continue,
            _ => c,
        };
        out.push(simple);
    }
    out
}
pub fn key(code: &str, raw: &str) -> String {
    if code == "ko" {
        normalized_ko(raw)
    } else {
        fold(code, &compose(code, raw))
    }
}
pub fn case(code: &str, raw: &str, word: &str) -> String {
    if matches!(code, "ko" | "ja") {
        return word.into();
    }
    if raw.len() > 1 && raw.chars().all(|c| c.is_ascii_uppercase()) {
        return word.to_uppercase();
    }
    if raw.as_bytes().first().is_some_and(u8::is_ascii_uppercase) {
        let mut chars = word.chars();
        if let Some(c) = chars.next() {
            return c.to_uppercase().to_string() + chars.as_str();
        }
    }
    word.into()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn typing() {
        assert_eq!(compose("ja", "konnichiha"), "こんにちは");
        assert_eq!(compose("ja", "gakkou"), "がっこう");
        assert_eq!(compose("ko", "dkssudgktpdy"), "안녕하세요");
        assert_eq!(compose("ko", "rkqt"), "값");
        assert_eq!(compose("ko", "rkqtl"), "갑시");
        assert_eq!(compose("ru", "Ghbdtn"), "Привет");
        assert_eq!(fold("fr", "Cœur"), "coeur");
        assert_eq!(fold("de", "Straße"), "strasse");
        assert_eq!(initials("안녕하세요"), "dsgtd");
    }
}
