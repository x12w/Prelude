#!/usr/bin/env python3
"""Check desktop labels without loading a user profile or building native UI."""
import json
import re
from pathlib import Path

BASE = Path(__file__).resolve().parents[1]
CATALOG = BASE / "src/ui.tsv"
DESKTOP = BASE / "linux/desktop"
# Nix only ships the Linux sources. The combined source archive includes all hosts.
SOURCES = [
    BASE / "src/predictions/bindings.rs", BASE / "src/local/terminal/config.rs",
    BASE / "src/local/terminal/look.rs", BASE / "src/local/terminal/screen.rs",
    BASE / "linux/direct/prelude-session.in", BASE / "src/local/terminal/tty.rs",
    BASE / "src/local/terminal/reload.rs", BASE / "src/local/terminal/session.rs", BASE / "src/local/terminal.rs",
    BASE / "src/local/global.rs", BASE / "linux/global/main.cpp",
    BASE / "linux/global/shell.cpp", BASE / "linux/direct/wayland.cpp",
    BASE / "src/main.rs", BASE / "src/local/main.rs", BASE / "linux/direct/prelude-run.in",
    BASE / "src/local/manage.rs", BASE / "src/local/tui.rs", BASE / "linux/prelude.in",
    *sorted(DESKTOP.glob("*.qml")),
    *(DESKTOP / name for name in ("controller.cpp", "integration.cpp",
                                  "library.cpp", "trial.cpp", "candidate_panel.cpp", "main.cpp")),
    BASE / "linux/labels.h", BASE / "linux/direct/client.cpp",
    BASE / "linux/keys.h", BASE / "linux/fcitx5.cpp", BASE / "linux/ibus.cpp",
    BASE.parent / "engine/include/prelude_settings.h",
    BASE.parent / "engine/include/prelude_card.h", BASE.parent / "engine/include/prelude_modes.h",
]
for folder, files in (
    ("windows", ["settings.cpp", "settings_io.h", "win.h", "card.cpp"]),
    ("apple/macOS", ["PRESettings.m", "PREPanel.m", "PREController.m"]),
):
    if (BASE / folder).exists():
        SOURCES.extend(BASE / folder / f for f in files)

LITERAL = re.compile(r'"((?:[^"\\\n]|\\.)*)"')
HAN = re.compile(r"[\u3400-\u9fff]")
# Product names, language endonyms and the actual preview candidates are data.
VERBATIM = {"闻弦", "闻弦  ·  Prelude", "简体中文", "日本語",
            "产品路线图", "今天 → 晚上 → 吃什么",
            "晚霞", "晚夏", *"晚玩万湾完碗弯挽丸腕宛顽婉豌皖蜿"}
FORMAT = re.compile(r"%(@|lu)")


def catalog():
    keys = set()
    header, *lines = CATALOG.read_text(encoding="utf-8").splitlines()
    if header != "# zh\ten\tja\tko\tes\tfr\tde\tpt\tru":
        raise ValueError("Unexpected language order")
    for line_no, line in enumerate(lines, 2):
        key, *labels = line.split("\t")
        if key in keys or not key or len(labels) != 8 or line.endswith(" "):
            raise ValueError(f"{CATALOG.name}:{line_no} Invalid or duplicate row {key!r}")
        keys.add(key)
        for value in labels:
            if not value.strip() or "\x00" in value or re.search(r"\\(?![ns])", value):
                raise ValueError(f"{CATALOG.name}:{line_no} Invalid label {value!r}")
            if (FORMAT.findall(key) != FORMAT.findall(value) or "%" in FORMAT.sub("", value)
                    or key.count(r"\n") != value.count(r"\n")):
                raise ValueError(f"{CATALOG.name}:{line_no} Format mismatch {value!r}")
    return keys


def main():
    keys = catalog()
    missing = []
    for path in SOURCES:
        source = path.read_text(encoding="utf-8")
        if path.suffix == ".rs":
            source = source.partition("#[cfg(test)]\nmod tests")[0]
        # Secret prompt patterns and example candidates are input data.
        if path == BASE / "src/local/main.rs":
            source = source.replace("闻弦 Prelude · 本地输入", "")  # Non-Linux help banner.
        if path.name == "session.rs":
            source = re.sub(r"(?s)fn asks_for_secret\(.*?\n}", lambda match: "\n" * match[0].count("\n"), source)
        elif path.name == "terminal.rs":
            source = re.sub(r"(?s)fn sample\(.*?\n}", lambda match: "\n" * match[0].count("\n"), source)
        for no, line in enumerate(source.splitlines(), 1):
            for label in LITERAL.findall(line):
                if HAN.search(label) and label not in keys and label not in VERBATIM:
                    missing.append(f"{path.name}:{no}: {label}")
    theme = json.loads((DESKTOP / "theme/catalog.json").read_text(encoding="utf-8"))
    for item in theme["styles"] + theme["accents"]:
        if item["name"] not in keys:
            missing.append("theme: " + item["name"])
    presets = json.loads((DESKTOP / "theme/presets.json").read_text(encoding="utf-8"))
    for item in presets["groups"] + presets["styles"]:
        # Color schemes such as Nord keep their own names.
        if HAN.search(item["name"]) and item["name"] not in keys:
            missing.append("preset: " + item["name"])
    if missing:
        raise SystemExit("Missing desktop labels\n" + "\n".join(missing))
    print(f"{len(keys)} desktop labels in 9 languages, {len(SOURCES)} files checked")


if __name__ == "__main__":
    main()
