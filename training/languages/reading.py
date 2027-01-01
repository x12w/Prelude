"""Convert dictionary readings to canonical training key streams."""
from pathlib import Path
import sys
import unicodedata as ud

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "common"))
try:
    from typing_rules import BEFORE_KANA, KANA, LEAD, TRAIL, VOWEL
finally:
    sys.path.pop(0)


def hira(s):
    return "".join(chr(ord(ch) - 96) if "ァ" <= ch <= "ヶ" else ch for ch in s)


def latin(s):
    return "".join(c for c in ud.normalize('NFD', s.lower().replace('ß', 'ss').replace('œ', 'oe').replace('æ', 'ae').replace('ı', 'i'))
                   if 'a' <= c <= 'z')


def romaji(s):
    out, i = [], 0
    while i < len(s):
        part = s[i:i+2] if s[i:i+2] in KANA else s[i]
        out.append(BEFORE_KANA.get(s[i:i+2], KANA.get(part, "")))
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
