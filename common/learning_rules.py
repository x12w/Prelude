"""Shared limits and filters for reviewed phrases and the Java-only build."""
from pathlib import Path
import re

LIMITS = {
    'REVIEW_LIMIT': 512,
    'MAX_REVIEW_CHARS': 16,
    'HALF_LIFE_DAYS': 30,
    'NUMERALS': '零〇一二三四五六七八九两兩幺壹贰叁肆伍陆柒捌玖',
}


def tables():
    # The Android fallback and the Rust crate both build from checked-in
    # projections. Neither host needs a path back to this repository.
    prediction = Path(__file__).resolve().parents[1] / 'prediction'
    blocked = (prediction / 'exclusions.txt').read_text(encoding='utf-8')
    sounds = (prediction / 'syllables.txt').read_text(encoding='utf-8')
    # Limit separators to the ones understood by both projections.
    words = blocked.strip(" \t\n")
    syllables = re.split(r"[ \t\n]+", sounds.strip(" \t\n"))
    if not all(re.fullmatch('[一-鿿]+', word) for word in words.split('|')):
        raise ValueError('Exclusions must be literal Han words')
    if not all(re.fullmatch('[a-z]{1,6}', s) for s in syllables):
        raise ValueError('Invalid phonetic inventory')
    # Java expects space-separated tokens. Rust consumes the original UTF-8
    # text, including separators, as if the source files were still present.
    java = dict(LIMITS, EXCLUSIONS=words, SYLLABLES=' '.join(syllables))
    rust = dict(LIMITS, EXCLUSIONS=blocked, SYLLABLES=sounds)
    return java, rust
