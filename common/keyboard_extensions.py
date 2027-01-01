"""Portable keyboard document contract shared by Android and native settings.

The format only describes replacements of existing buttons and style data.
Parsing, UI geometry and file storage stay in the respective adapters.
"""
import string

# A file may permute these keys, but never create or invoke an action.
LETTER_MODES = ("qwerty", "english", "wubi", "double")
LAYOUT_KEYS = {
    **dict.fromkeys(LETTER_MODES, tuple(string.ascii_lowercase)),
    "t9": tuple(f"T{i}" for i in range(1, 10)),
    "stroke": tuple(f"S{i}" for i in range(1, 7)),
}
FUNCTION_KEYS = ("DEL", "ENTER", "COMMA", "DOT")
MIN_WEIGHT, MAX_WEIGHT = 90, 110
MAX_DOCUMENT, MAX_ENTRIES = 16 * 1024, 12
MAX_RADIUS, MAX_BORDER = 24, 2
TEXT_CONTRAST, ACCENT_CONTRAST = 4.5, 3.0

# Bidi controls, zero-width separators and characters interpreted by rich-text
# controls. The two readers also reject ISO controls and outer whitespace.
FORBIDDEN_NAME = tuple(sorted((
    ord("<"), ord(">"), 0x061C, 0xFEFF, *range(0x200B, 0x2010),
    *range(0x2028, 0x202F), *range(0x2060, 0x2070),
)))
VERSION_DIGITS = 9


def tables():
    for mode, keys in LAYOUT_KEYS.items():
        if len(set(keys)) != len(keys) or set(keys).intersection(FUNCTION_KEYS):
            raise ValueError(f"Ambiguous keyboard actions for {mode}")
    return {
        "LAYOUT_TAG": "PreludeLayout1",
        "STYLE_TAG": "PreludeStyle1",
        "MAX_ID": 32,
        "MAX_NAME": 40,
        "VERSION_DIGITS": VERSION_DIGITS,
        "MAX_VERSION": 10 ** VERSION_DIGITS - 1,
        "FORBIDDEN_NAME": FORBIDDEN_NAME,
        "LAYOUT_MODES": tuple(LAYOUT_KEYS),
        "LAYOUT_KEYS": tuple(" ".join(v) for v in LAYOUT_KEYS.values()),
        "FUNCTION_KEYS": FUNCTION_KEYS,
        "MIN_WEIGHT": MIN_WEIGHT,
        "MAX_WEIGHT": MAX_WEIGHT,
        "MAX_DOCUMENT": MAX_DOCUMENT,
        "MAX_ENTRIES": MAX_ENTRIES,
        "MAX_RADIUS": MAX_RADIUS,
        "MAX_BORDER": MAX_BORDER,
        "TEXT_CONTRAST": TEXT_CONTRAST,
        "ACCENT_CONTRAST": ACCENT_CONTRAST,
    }
