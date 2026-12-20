//! Physical keyboard input for PLP1. Keep the original ASCII keystrokes in
//! the composition so editing, cancellation and caret movement stay reversible.
use std::{collections::HashMap, sync::OnceLock};

const LEAD: &str = "rRseEfaqQtTdwWczxvg";
const VOWELS: [&str; 21] = [
    "k", "o", "i", "O", "j", "p", "u", "P", "h", "hk", "ho", "hl", "y", "n", "nj", "np", "nl", "b",
    "m", "ml", "l",
];
const TAIL: [&str; 28] = [
    "", "r", "R", "rt", "s", "sw", "sg", "e", "f", "fr", "fa", "fq", "ft", "fx", "fv", "fg", "a",
    "q", "qt", "t", "T", "d", "w", "c", "z", "x", "v", "g",
];

fn normalized_ko(raw: &str) -> String {
    raw.chars()
        .map(|c| {
            if "QWERTOP".contains(c) {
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
            out.push_str(VOWELS[i / 28 % 21]);
            out.push_str(TAIL[i % 28]);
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
            .is_some_and(|b| b"koiOjpuPhynbml".contains(b))
    };
    let mut result = String::new();
    while i < s.len() {
        let key = s.as_bytes()[i] as char;
        let lead = LEAD.find(key);
        if let Some(l) = lead {
            i += 1;
            if !vowel(i) {
                result.push(
                    "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
                        .chars()
                        .nth(l)
                        .unwrap(),
                );
                continue;
            }
        }
        let Some(v) = (1..=2)
            .rev()
            .find_map(|len| VOWELS.iter().position(|&x| s.get(i..i + len) == Some(x)))
        else {
            result.push(key);
            i += 1;
            continue;
        };
        i += VOWELS[v].len();
        if let Some(l) = lead {
            let tail = (1..=2)
                .rev()
                .filter(|&len| !vowel(i + len))
                .find_map(|len| TAIL.iter().position(|&x| s.get(i..i + len) == Some(x)))
                .unwrap_or(0);
            result.push(char::from_u32((0xac00 + l * 588 + v * 28 + tail) as u32).unwrap());
            i += TAIL[tail].len();
        } else {
            result.push(char::from_u32(0x314f + v as u32).unwrap());
        }
    }
    result
}

fn kana() -> &'static HashMap<String, String> {
    static MAP: OnceLock<HashMap<String, String>> = OnceLock::new();
    MAP.get_or_init(||{
        let mut result=HashMap::new();
        for (start,letters) in " k g s z t d n h b p m y r w x xy".split(' ').zip(
            "あいうえお かきくけこ がぎぐげご さしすせそ ざじずぜぞ たちつてと だぢづでど なにぬねの はひふへほ ばびぶべぼ ぱぴぷぺぽ まみむめも や_ゆ_よ らりるれろ わゐ_ゑを ぁぃぅぇぉ ゃ_ゅ_ょ".split(' ')){
            for (suffix,c) in "aiueo".chars().zip(letters.chars()){
                if c!='_'{result.insert(format!("{start}{suffix}"),c.to_string());}
            }
        }
        for pair in "shiし chiち tsuつ jiじ fuふ xtuっ xtsuっ nん nnん n'ん vuゔ xwaゎ -ー xkaゕ xkeゖ thiてぃ dhiでぃ twuとぅ dwuどぅ fiふぃ faふぁ feふぇ foふぉ wiうぃ weうぇ sheしぇ jeじぇ cheちぇ vaゔぁ viゔぃ veゔぇ voゔぉ".split(' '){
            let (key,value)=pair.split_at(pair.find(|c:char|!c.is_ascii()).unwrap());
            result.insert(key.into(),value.into());
        }
        for (stem,letter) in "ky gy sh j ch dy ny hy by py my ry sy zy ty jy cy".split(' ').zip("きぎしじちぢにひびぴみりしじちじち".chars()){
            for (a,b) in "auo".chars().zip("ゃゅょ".chars()){result.insert(format!("{stem}{a}"),format!("{letter}{b}"));}
        }
        for (key,val) in result.clone(){
            if let Some(tail)=key.strip_prefix('x'){result.insert(format!("l{tail}"),val);}
        }
        result
    })
}

fn japanese(raw: &str) -> String {
    let s = raw.to_ascii_lowercase();
    if !s.is_ascii() {
        return s;
    }
    let map = kana();
    let mut out = String::new();
    let mut rest = s.as_str();
    while !rest.is_empty() {
        let c = rest.as_bytes()[0] as char;
        let next = rest.as_bytes().get(1).copied().unwrap_or_default() as char;
        if c == 'm' && "bpm".contains(next)
            || c == 'n'
                && next == 'n'
                && rest
                    .as_bytes()
                    .get(2)
                    .is_some_and(|b| b"aiueoy".contains(b))
        {
            out.push('ん');
            rest = &rest[1..];
            continue;
        }
        if c == next && c.is_ascii_lowercase() && !"aeioun".contains(c) {
            out.push('っ');
            rest = &rest[1..];
            continue;
        }
        if let Some((len, label)) = (1..=rest.len().min(4))
            .rev()
            .find_map(|i| map.get(&rest[..i]).map(|m| (i, m)))
        {
            out.push_str(label);
            rest = &rest[len..];
        } else {
            out.push(c);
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
