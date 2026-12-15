#!/usr/bin/env python3
"""Check resources and literal references without an SDK. Run from any directory."""
import collections
import json
import re
from pathlib import Path

HERE = Path(__file__).resolve().parent
SOURCE = HERE.parent / "src/com/shurufa/ime"
LANGUAGES = "zh en ja ko es fr de pt ru".split()
SLOT = re.compile(r"%(?:[1-9]\$)?[+0-9.]*[sdf]|%%")
LITERAL = re.compile(r'\bI18n\.(?:format|t)\(\s*("(?:[^"\\\n]|\\.)*")')
problems = []


def check(ok, message):
    if not ok:
        problems.append(message)


def decode(cell):
    return cell.replace(r"\n", "\n").replace(r"\s", " ")


def placeholders(cell):
    # Implicit argument positions are significant. Explicit ones may be reordered.
    slots = SLOT.findall(cell)
    if any("$" in slot for slot in slots):
        slots.sort()
    return slots


def main():
    header, *rows = (HERE / "ui.tsv").read_text(encoding="utf8").splitlines()
    check(header == "# " + "\t".join(LANGUAGES), "Unexpected column order")
    table = {}
    for line, row in enumerate(rows, 2):
        values = [decode(cell) for cell in row.split("\t")]
        if len(values) != len(LANGUAGES) or not all(values):
            problems.append(f"{line} incomplete translation")
            continue
        key = values[0]
        check(key not in table and not key.startswith("#"), f"{line} duplicate or hidden key {key!r}")
        check(row == row.rstrip(), f"{line} escape trailing spaces as \\s")
        table[key] = values
        for lang, text in zip(LANGUAGES, values):
            check(placeholders(key) == placeholders(text), f"{line} {lang} format arguments for {key!r}")
            check("\ufffd" not in text and not re.search(r"[\u202a-\u202e\u2066-\u2069]", text),
                  f"{line} {lang} invalid character")
            check(not re.search(r"[а-яА-Я][A-Za-z]|[A-Za-z][а-яА-Я]", text), f"{line} {lang} mixed scripts")
    references = collections.Counter()
    for path in sorted(SOURCE.glob("*.java")):
        src = path.read_text(encoding="utf8")
        for match in LITERAL.finditer(src):
            key = json.loads(match[1])
            references[key] += 1
            check(key in table, f"{path.name} line {src.count(chr(10), 0, match.start()) + 1} missing {key!r}")
    if problems:
        raise SystemExit("\n".join(problems))
    print(f"{len(rows)} labels × {len(LANGUAGES)} languages, {sum(references.values())} literal references OK")


if __name__ == "__main__":
    main()
