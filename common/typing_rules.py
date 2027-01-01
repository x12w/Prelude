"""Rules shared by the training readers and the compiled input engines.

This is the editable source. Run python3 -B common/generate.py after changing
the tables. The small checked-in projections have no runtime dependencies.
"""
import string

QWERTY = ("qwertyuiop", "asdfghjkl", "zxcvbnm")
T9 = ("ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ")
LETTERS = "".join(QWERTY)
DIGITS = "".join(str(d) for d, row in enumerate(T9, 2) for _ in row)

# Use key widths as units. Rows are centred relative to the first row.
CENTERS = {key: (col + (len(QWERTY[0]) - len(keys)) / 2, row)
           for row, keys in enumerate(QWERTY) for col, key in enumerate(keys)}
SLIP_RADIUS = 1.2


def neighbours(letter):
    x, y = CENTERS[letter]
    return "".join(k for k, (cx, cy) in CENTERS.items()
                   if k != letter and (x-cx)**2 + (y-cy)**2 <= SLIP_RADIUS**2)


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
CONSONANTS = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
SHIFTED = "".join(sorted(set("".join(VOWEL + TRAIL) + LEAD) & set(string.ascii_uppercase)))
SIMPLE_VOWELS = "".join(k for k in VOWEL if len(k) == 1)


def japanese():
    """Return the forward map and rules that look ahead but consume one key.

    Multiple kana can have the same preferred training spelling. In particular
    ゐ/ゑ keep wi/we for indexing, while typing wi/we produces うぃ/うぇ.
    """
    mapping = {keys: kana for kana, keys in KANA.items()}
    for stem, letters in (("し", ("sy",)), ("じ", ("zy", "jy")), ("ち", ("ty", "cy"))):
        for prefix in letters:
            for vowel, kana in zip("auo", "ゃゅょ"):
                mapping[prefix + vowel] = stem + kana
    mapping.update(si="し", ti="ち", tu="つ", zi="じ", hu="ふ", xtsu="っ", nn="ん")
    mapping["n'"] = "ん"
    for keys, kana in list(mapping.items()):
        if keys.startswith("x"):
            mapping["l" + keys[1:]] = kana
    lookahead = {c + c: "っ" for c in string.ascii_lowercase if c not in "aeiounm"}
    lookahead.update({"m" + c: "ん" for c in "bpm"})
    lookahead.update({"nn" + c: "ん" for c in "aiueoy"})
    return mapping, lookahead


def kana_context():
    """Spelling of one kana when the next key changes how it is indexed."""
    table = {}
    for kana, keys in KANA.items():
        if len(kana) == 1:
            if keys[0] not in "aeioun-":
                table["っ" + kana] = keys[0]
            if keys[0] in "aiueoy":
                table["ん" + kana] = "nn"
    return table


BEFORE_KANA = kana_context()
