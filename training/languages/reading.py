"""Canonical training key streams. The matching runtime implementation is in ScriptInput.java."""
import unicodedata as ud

# The left column is the canonical spelling for key training. Other common spellings
# are accepted by the keyboard too. One code unit per physical key.
KANA = {}
for start, row in (
        ("", "あいうえお"), ("k", "かきくけこ"), ("g", "がぎぐげご"),
        ("s", "さしすせそ"), ("z", "ざじずぜぞ"), ("t", "たちつてと"),
        ("d", "だぢづでど"), ("n", "なにぬねの"), ("h", "はひふへほ"),
        ("b", "ばびぶべぼ"), ("p", "ぱぴぷぺぽ"), ("m", "まみむめも"),
        ("y", "や ゆ よ"), ("r", "らりるれろ"), ("w", "わゐ ゑを"),
        ("x", "ぁぃぅぇぉ"), ("xy", "ゃ ゅ ょ")):
    KANA.update({k: start + v for k, v in zip(row, 'aiueo') if k != ' '})
KANA.update({"し": "shi", "ち": "chi", "つ": "tsu", "じ": "ji", "ふ": "fu", "っ": "xtu",
             "ん": "n", "ゔ": "vu", "ゎ": "xwa", "ー": "-", "ゕ": "xka", "ゖ": "xke"})
for first, prefix in zip("きぎしじちぢにひびぴみり", "ky gy sh j ch dy ny hy by py my ry".split()):
    KANA.update({first + k: prefix + v for k, v in zip("ゃゅょ", "auo")})
for first, prefix, row in [("ふ", "f", "ぁぃ ぇぉ"), ("ゔ", "v", "ぁぃ ぇぉ"),
                           ("う", "w", " ぃ ぇ "), ("し", "sh", "   ぇ "),
                           ("じ", "j", "   ぇ "), ("ち", "ch", "   ぇ ")]:
    KANA.update({first + k: prefix + v for k, v in zip(row, "aiueo") if k != ' '})
KANA.update({"てぃ": "thi", "でぃ": "dhi", "とぅ": "twu", "どぅ": "dwu"})
LEAD = "rRseEfaqQtTdwWczxvg"
VOWEL = "k o i O j p u P h hk ho hl y n nj np nl b m ml l".split()
TRAIL = [""] + "r R rt s sw sg e f fr fa fq ft fx fv fg a q qt t T d w c z x v g".split()


def hira(s):
    return "".join(chr(ord(ch) - 96) if "ァ" <= ch <= "ヶ" else ch for ch in s)


def latin(s):
    return "".join(c for c in ud.normalize('NFD', s.lower().replace('ß', 'ss').replace('œ', 'oe').replace('æ', 'ae').replace('ı', 'i'))
                   if 'a' <= c <= 'z')


def romaji(s):
    out, i = [], 0
    while i < len(s):
        part = s[i:i+2] if s[i:i+2] in KANA else s[i]
        following = s[i+1:i+2]
        next_key = KANA.get(following, "")[:1]
        if part == "っ" and next_key and next_key not in "aeioun-":
            out.append(next_key)
        elif part == "ん" and next_key and next_key in "aiueoy":
            out.append("nn")
        else:
            out.append(KANA.get(part, ""))
        i += len(part)
    return "".join(out)


def two_set(s):
    keys = []
    for c in s:
        if "가" <= c <= "힣":
            v, tail = divmod(ord(c) - 0xac00, 28)
            lead, vowel = divmod(v, 21)
            keys.extend((LEAD[lead], VOWEL[vowel], TRAIL[tail]))
    return "".join(keys)


def keystrokes(code, reading):
    if code == 'ko':
        return two_set(reading).lower()
    if code == 'ja':
        return romaji(reading)
    if code == 'ru':
        return reading.lower().replace('ё', 'е')
    return latin(reading)
