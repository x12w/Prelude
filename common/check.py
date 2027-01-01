"""Run from any directory. Requires Python, rustc and a JDK, no app SDK."""
import itertools
from pathlib import Path
import shutil
import string
import subprocess
import sys
from tempfile import TemporaryDirectory

import typing_rules as rules

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
sys.path.insert(0, str(ROOT / "training/languages"))
try:
    from reading import romaji, two_set
finally:
    sys.path.pop(0)


def shared():
    for codepoint in range(0xac00, 0xd7a4):
        syllable = chr(codepoint)
        keys = two_set(syllable)
        yield "ko", keys, syllable
        yield "ks", syllable, keys
    for spelling, text in rules.japanese()[0].items():
        yield "ja", spelling, text
    for text in ("こんにちは", "きょう", "がっこう", "あい", "しゃしん", "おはよう", "しんぶん", "てぃー"):
        yield "ja", romaji(text), text
    # Stored dictionary spellings are not always reversible. Explicit n'
    # disambiguates a following vowel or y from the next onset.
    for keys, expected in (("an'i", "あんい"), ("anni", "あんに"), ("kan'you", "かんよう"),
                           ("n'ya", "んや"), ("mbo", "んぼ"), ("mmo", "んも"), ("mpa", "んぱ"),
                           ("nna", "んな"), ("nnyo", "んにょ"), ("ltu", "っ"), ("kkyu", "っきゅ")):
        yield "ja", keys, expected
    for keys, expected in (("rkqt", "값"), ("rkqtl", "갑시"), ("dkssudgktpdy", "안녕하세요")):
        yield "ko", keys, expected
    for key in string.ascii_lowercase:
        yield "nb", key, "".join(sorted(rules.neighbours(key)))
    # Squared distances in half-key units are integers, including the stagger.
    for (a, (x, y)), (b, (cx, cy)) in itertools.product(rules.CENTERS.items(), repeat=2):
        yield "ds", a + b, str(int(4 * ((x - cx)**2 + (y - cy)**2)))
    yield "ds", "?a", "324"
    for n, group in enumerate(rules.T9, 2):
        yield "t9", group.lower(), str(n) * len(group)
    yield "t9", "ni'hao-8", "64'426-8"
    yield "t9", "字a-z", "字2-9"


def java_only():
    for n in range(1, 3):
        for pair in itertools.product([s for s in rules.KANA if len(s) == 1], repeat=n):
            text = "".join(pair)
            yield "ro", text, romaji(text)


def verify(cmd, cases):
    inputs = "".join(f"{op}\t{text}\n" for op, text, _ in cases)
    outputs = subprocess.check_output(cmd, input=inputs, encoding="utf-8").splitlines()
    if len(outputs) != len(cases):
        raise SystemExit(f"expected {len(cases)} rows, got {len(outputs)}")
    for (op, text, expected), actual in zip(cases, outputs):
        if expected != actual:
            raise SystemExit(f"{cmd[0]} {op}({text!r}) = {actual!r}, expected {expected!r}")
    print(f"{cmd[0]} passed {len(cases)} rules and round trips")


def independent_decoder(tmp):
    # Only the crate's own sources are available. This also catches accidental
    # include_str! paths to product resources and new linker dependencies.
    src = tmp / "engine/decoder/src"
    shutil.copytree(ROOT / "engine/decoder/src", src)
    binary = tmp / "decoder-test"
    subprocess.run(["rustc", "--edition=2021", "--test", "--crate-name", "shurufa_decoder",
                    "lib.rs", "-o", binary], cwd=src, check=True)
    subprocess.run([binary, "--quiet"], cwd=src, check=True)


def main():
    subprocess.run([sys.executable, "-B", HERE / "generate.py", "--check"], check=True)
    with TemporaryDirectory() as tmp:
        independent_decoder(Path(tmp))
        rust = Path(tmp) / "typing-probe"
        subprocess.run(["rustc", "--edition=2021", HERE / "tests/typing_probe.rs", "-o", rust], check=True)
        subprocess.run(["javac", "--release", "8", "-nowarn", "-encoding", "UTF-8",
                        "-sourcepath", ROOT / "android/src", "-d", tmp, HERE / "tests/TypingProbe.java"], check=True)
        cases = list(shared())
        verify([rust], cases)
        verify(["java", "-cp", tmp, "com.shurufa.ime.TypingProbe"], cases + list(java_only()))


if __name__ == "__main__":
    main()
