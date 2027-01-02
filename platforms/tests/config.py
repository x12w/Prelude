#!/usr/bin/env python3
"""Change settings in a real pseudoterminal, with a private profile."""
import contextlib
import fcntl
import json
import os
import pty
import re
import select
import struct
import subprocess
import sys
import tempfile
import termios
import time
from pathlib import Path

UP, DOWN, RIGHT, LEFT = b"\x1b[A", b"\x1b[B", b"\x1b[C", b"\x1b[D"
ANSI = re.compile(rb"\x1b\[[0-9;?<]*[A-Za-z]|\x1b\][^\x1b\x07]*(?:\x07|\x1b\\)")


class Window:
    def __init__(self, fd):
        self.fd = fd
        self.seen = b""

    def read(self, seconds):
        if select.select([self.fd], [], [], seconds)[0]:
            self.seen += os.read(self.fd, 65536)
            return True
        return False

    def until(self, text):
        end = time.monotonic() + 10
        want = text.encode()
        while want not in ANSI.sub(b"", self.seen):
            assert time.monotonic() < end, (text, ANSI.sub(b"", self.seen)[-900:].decode(errors="replace"))
            self.read(0.1)

    def press(self, *keys):
        for key in keys:
            while self.read(0.06):
                pass
            self.seen = b""
            os.write(self.fd, key)
            # An Esc key takes longer, as it may start a sequence.
            self.read(0.3)
        while self.read(0.06):
            pass

    def mouse_on(self, label):
        rows = re.findall(rb"\x1b\[(\d+);1H([^\r\n]*?)\x1b\[K", self.seen)
        row = next(n for n, text in reversed(rows) if label.encode() in ANSI.sub(b"", text))
        return b"\x1b[<0;40;" + row + b"M"


@contextlib.contextmanager
def window(env, *args, rows=30, cols=100, app=None):
    master, slave = pty.openpty()
    fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))
    before = termios.tcgetattr(slave)
    with subprocess.Popen([app or APP, *args], stdin=slave, stdout=slave, stderr=slave, env=env,
                          start_new_session=True,
                          preexec_fn=lambda: fcntl.ioctl(0, termios.TIOCSCTTY, 0)) as proc:
        try:
            yield Window(master), proc, slave
        finally:
            if proc.poll() is None:
                proc.terminate()
            proc.wait(timeout=6)
            assert before == termios.tcgetattr(slave), "tty mode was not restored"
    os.close(master)
    os.close(slave)


def main():
    with tempfile.TemporaryDirectory() as tmp:
        home = Path(tmp)
        (home / "run").mkdir(mode=0o700)
        config, data = home / "config/prelude", home / "data/prelude"
        config.mkdir(parents=True)
        base = {**os.environ, "HOME": tmp, "XDG_CONFIG_HOME": f"{tmp}/config", "XDG_DATA_HOME": f"{tmp}/data",
                "XDG_RUNTIME_DIR": f"{tmp}/run", "TERM": "xterm-256color", "NO_COLOR": "1"}
        # Without the input method below it. main() tests that separately.
        bare = {**base, "PRELUDE_TUI": "1"}
        desktop, shared, tui = config / "desktop.json", data / "desktop-v1.json", config / "tui.json"
        read = lambda path: json.loads(path.read_text())
        def cli(*args, success=True, **extra):
            run = subprocess.run([APP, *args], env={**base, **extra}, capture_output=True,
                                 text=True, timeout=3)
            assert (run.returncode == 0) == success, (args, run.returncode, run.stderr)
            return run.stdout.strip()

        cli("config", "--ascii", success=False)
        cli("tui", "config", success=False)
        assert not json.loads(cli("tui", "status", "--json"))["enabled"]
        assert cli("config", "get", "tui.enabled") == "false" and not tui.exists()
        cli("tui", "enable")
        assert json.loads(cli("tui", "status", "--json"))["enabled"]
        cli("config", "set", "tui.preset", "nord")
        assert cli("config", "get", "tui.style") == "bar"
        assert "tui.colors=nord" in cli("config", "list").splitlines()
        cli("tui", "set", "layout", "list")
        assert read(tui)["enabled"] and read(tui)["layout"] == "list"
        before = tui.read_bytes()
        cli("tui", "set", "style", "not-a-style", success=False)
        cli("config", "set", "tui.enabled", "maybe", success=False)
        assert tui.read_bytes() == before
        cli("tui", "disable")
        assert not read(tui)["enabled"] and read(tui)["colors"] == "nord"
        assert "TUI" in cli("tui", PRELUDE_TUI="1")
        tui.write_text('{"version":2,"future":1}')
        cli("tui", "enable", success=False)
        assert read(tui) == {"version": 2, "future": 1}
        tui.unlink()
        desktop.write_text(json.dumps({"version": 1, "style": "porcelain", "accent": "cobalt",
                                       "rememberAccent": True, "savedAccents": {"letter": "bamboo"},
                                       "shortcuts": {"wx": "闻弦"}, "later": [1]}))

        with window(bare, "tui", "settings") as (w, proc, slave):
            w.until("风格预设")
            # Horizontal and vertical previews leave every row in place.
            w.press(b"\r")
            w.until("圆角卡片 · 跟随桌面设置 · 横排")
            sidebar = w.mouse_on("侧条")
            w.press(sidebar)
            w.until("侧条 · 跟随桌面设置 · 竖排")
            assert not tui.exists() and not desktop.with_suffix(".lock").exists()
            w.press(sidebar)
            assert read(tui)["layout"] == "list"
            # A localized preset is searchable by its command-line name.
            w.press(b"1", b"\r", b"/", b"porcelain", b"\r", b"\r")
            assert read(tui)["colors"] == "porcelain"
            w.press(b"1", b"\r", b"/", b"nord", b"\r", b"\r")
            w.until("已保存")
            assert read(tui) == {"version": 1, "style": "bar", "colors": "nord", "layout": "row"}
            w.press(b"1", DOWN, DOWN, DOWN, RIGHT)
            assert read(tui)["layout"] == "list"
            # An external toggle is reflected without leaving the page.
            # Saving after a concurrent edit must preserve unrelated fields.
            cli("tui", "enable")
            w.until("自动启用终端输入")
            updated = {**read(tui), "future": 7}
            tui.write_text(json.dumps(updated))
            w.press(b"1", DOWN, DOWN, DOWN, DOWN, b" ")
            assert not read(tui)["enabled"] and read(tui)["future"] == 7
            assert cli("config", "get", "tui.enabled") == "false"

            # Shared options, including one that several files hold.
            w.press(b"2", b" ")
            assert read(shared)["private"] == 1
            w.press(b" ", DOWN, DOWN, b" ", DOWN, RIGHT)
            assert read(shared)["private"] == 0
            w.press(b"4", DOWN, DOWN, b" ", DOWN, DOWN, DOWN, LEFT)
            assert read(shared)["english"] == 1 and read(shared)["pageSize"] == 8

            # The order of the methods, and a refusal to lose the last one.
            w.press(b"3", DOWN, b"\r")
            w.until("默认输入法")
            w.press(DOWN, b"\r", DOWN, DOWN, b"\r")
            assert read(shared)["default"] == "en" and read(shared)["modes"][0] == "en"

            # The appearance of the desktop keeps what this page does not know.
            with desktop.with_suffix(".lock").open("a") as lock:
                fcntl.flock(lock, fcntl.LOCK_EX)
                w.press(b"8", b"\r")
                w.until("其他窗口正在保存设置")
                assert "theme" not in read(desktop)
            w.press(b"8", b"\r")
            w.press(DOWN, DOWN, b"\r")
            w.until("青花瓷")
            w.until("系统质感")
            before = desktop.read_bytes()
            letter = w.mouse_on("朱印信笺")
            w.press(letter)
            w.until("letter")
            assert desktop.read_bytes() == before
            w.press(letter)
            w.until("朱印信笺")
            doc = read(desktop)
            assert doc["style"] == "letter" and doc["theme"] == 1 and doc["accent"] == "bamboo", doc
            assert doc["later"] == [1] and doc["shortcuts"] == {"wx": "闻弦"}
            # Headings are skipped during keyboard navigation and filtering.
            w.press(b"8", DOWN, DOWN, b"\r", b"/", b"nord", b"\r", b"\r")
            assert read(desktop)["style"] == "nord" and read(tui)["colors"] == "nord"

            # Another program writes. The open page follows and does not undo it.
            w.seen = b""
            doc.update(style="porcelain", fontSize=17)
            desktop.with_suffix(".new").write_text(json.dumps(doc))
            desktop.with_suffix(".new").rename(desktop)
            w.until("17 pt")
            w.press(b"8", RIGHT)
            doc = read(desktop)
            assert (doc["fontSize"], doc["style"], doc["theme"]) == (17, "porcelain", 2), doc

            # A damaged file stays as it is, and its values stay in view.
            good = desktop.read_bytes()
            desktop.write_bytes(good[:40])
            w.until("已保留原文件")
            w.press(b"8", LEFT)
            assert desktop.read_bytes() == good[:40]
            desktop.write_bytes(good)

            # Phrases: add, find, remove after a question.
            w.press(b"5", b"\r", UP * 9, b"\r")
            w.until("简码")
            w.press(b"wx", b"\r", "闻弦输入法".encode(), b"\r")
            w.until("已保存个人短语")
            phrases = data / "phrases-v1.tsv"
            assert "wx\t闻弦输入法" in phrases.read_text()
            out = home / "out.tsv"
            w.press(b"5", DOWN, DOWN, DOWN, b"\r", b"~/out.tsv", b"\r")
            w.until("已导出")
            assert out.read_text() == phrases.read_text() and out.stat().st_mode & 0o77 == 0
            w.press(b"5", DOWN, b"\r", b"\r")
            w.until("删除")
            w.press(b"\r")
            w.until("删除这一项？")
            # The first answer is to cancel.
            w.press(b"\r")
            assert "闻弦" in phrases.read_text()
            w.press(b"\r", DOWN, b"\r")
            assert "闻弦" not in phrases.read_text()

            # Any size, and the mouse.
            for rows, cols in [(7, 20), (8, 24), (12, 40), (24, 80), (50, 200)]:
                fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))
                for page in b"123456789":
                    w.press(bytes([page]))
                assert proc.poll() is None
            w.press(b"\x1b[<0;5;4M")
            w.until("未完成的输入")
            w.press(b"q")
            assert proc.wait(timeout=6) == 0

        # A slow terminal answers the questions of the start as if typed.
        with window({**bare, "NO_COLOR": "", "COLORTERM": "truecolor"}, "tui", "settings") as (w, proc, _):
            w.until("风格预设")
            time.sleep(0.4)
            w.press(b"\x1b[1;2R\x1b]11;rgb:ffff/ff", b"ff/ffff\x1b\\\x1b[?62c")
            w.until("终端外观")
            # Real colors need a known background. The page is still the first.
            assert b"38;2;" in w.seen and "风格预设" in w.seen.decode()
            before = desktop.read_bytes()
            w.press(b"8", DOWN, DOWN, b"\r", DOWN)
            w.until("朱印信笺")
            # The dark bamboo accent is shared by the candidate preview
            # and this row's swatch. Browsing alone must not write it.
            assert w.seen.count(b"48;2;120;220;200m") >= 2
            assert desktop.read_bytes() == before
            w.press(b"q")
            assert proc.wait(timeout=6) == 0

        # English names where the console has no Chinese font.
        with window({**bare, "TERM": "linux"}, "tui", "settings", cols=80, rows=25) as (w, proc, _):
            w.until("Terminal look")
            assert b"Prelude Settings" in ANSI.sub(b"", w.seen)
            for page in b"23456789":
                w.press(bytes([page]))
                text = ANSI.sub(b"", w.seen)
                assert text.isascii(), [c for c in text.decode() if ord(c) > 127]
            w.press(b"\x1b")
            assert proc.wait(timeout=6) == 0

        # The other languages use the setting of the desktop window.
        doc = read(shared)
        labels = [line.split("\t") for line in (Path(__file__).parents[1] / "src/ui.tsv").read_text().splitlines()]
        table = {row[0]: row for row in labels}
        machine = cli("tui", "status", "--json")
        for lang in range(9):
            cli("config", "set", "uiLanguage", str(lang))
            assert cli("tui", "status", "--json") == machine
            status = cli("tui", "status")
            assert all(table[key][lang] in status for key in ("当前终端", "版本热重载", "打开闻弦设置")), status
            with window(bare, "tui", "settings") as (w, proc, _):
                w.until(table["终端外观"][lang])
                w.press(b"\x03")
                assert proc.wait(timeout=6) == 0
        cli("config", "set", "uiLanguage", "9")
        assert table["当前终端"][2] in cli("tui", "status", LC_ALL="", LC_MESSAGES="ja_JP", LANG="es_ES")
        assert table["当前终端"][1] in cli("tui", "status", LC_ALL="C", LC_MESSAGES="ja_JP")
        doc["uiLanguage"] = 0
        doc["default"] = "pinyin"
        shared.write_text(json.dumps(doc))

        # By itself the program has the input method on top.
        with window(base, "tui", "settings", "--data", RESOURCES) as (w, proc, _):
            w.until("风格预设")
            w.press(b"5", b"\r", UP * 9, b"\r", b"nh", b"\r")
            w.press(b"\x00")
            w.press(b"nihao")
            w.until("你好")
            w.press(b" ", b"\x00", b"\r")
            w.until("已保存个人短语")
            assert "nh\t你好" in (data / "phrases-v1.tsv").read_text()
            w.press(b"q")
            assert proc.wait(timeout=6) == 0

        # A terminal that is open takes over a new look.
        tui.write_text('{"style": "flat"}')
        with window(base, "tui", "--data", RESOURCES, "--", "cat") as (w, proc, _):
            w.press(b"\x00", b"nihao")
            w.until("你好")
            assert "╭" not in w.seen.decode()
            tui.with_suffix(".new").write_text('{"style": "card"}')
            tui.with_suffix(".new").rename(tui)
            w.press(b"\x1b[6~")
            w.until("╭")
    print("terminal settings passed")


if __name__ == "__main__":
    APP, RESOURCES = [str(Path(arg).resolve()) for arg in sys.argv[1:]]
    main()
