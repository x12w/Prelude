#!/usr/bin/env python3
"""Round-trip a real Linux pseudoterminal, isolated from the login tty."""
import contextlib
import fcntl
import json
import os
import pty
import select
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
import termios
import time
from pathlib import Path

HELLO = "你好".encode()


def dimensions(fd, rows, cols):
    fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))


def until(fd, token, *, after=None):
    seen = b""
    end = time.monotonic() + 12
    def matched():
        return token in (seen.partition(after)[2] if after else seen)
    while not matched() and time.monotonic() < end:
        if select.select([fd], [], [], 0.2)[0]:
            piece = os.read(fd, 16384)
            if not piece:
                break
            seen += piece
    assert matched(), (after, token, seen[-300:])
    return seen


@contextlib.contextmanager
def terminal(*args, term="xterm-256color", child=False, connected=False, env=None, app=None):
    master, slave = pty.openpty()
    try:
        dimensions(slave, 24, 80)
        old = termios.tcgetattr(slave)
        source = [] if app else ["--connect"] if connected else ["--data", RESOURCES]
        cmd = [str(app or APP), "tui", *source, *args]
        with subprocess.Popen(cmd, stdin=slave, stderr=slave,
                              stdout=slave if child else subprocess.PIPE,
                              env={**os.environ, "TERM": term, "NO_COLOR": "1", **(env or {})}) as proc:
            try:
                yield master, slave, proc
            finally:
                if proc.poll() is None:
                    proc.terminate()
                    proc.wait(timeout=6)
                assert old == termios.tcgetattr(slave), "tty mode was not restored"
    finally:
        os.close(master)
        os.close(slave)


def standalone():
    with terminal() as (master, slave, proc):
        until(master, "闻弦".encode())
        os.write(master, b"nihxo\x1b[D\x7fa")
        until(master, b"niha|o")
        os.write(master, b"\x1b[6~")
        until(master, b"2/")
        dimensions(slave, 8, 22)
        proc.send_signal(signal.SIGWINCH)
        os.write(master, b"\x1b[5~")
        until(master, b"[1 " + HELLO)
        os.write(master, b" \r")
        out, _ = proc.communicate(timeout=12)
        assert proc.returncode == 0 and out == HELLO, out

    # Exercise the in-process bitmap renderer on a normal 80x24 Linux
    # console, then make it too short for glyphs and check the fallback.
    font = Path(__file__).resolve().parents[1] / "linux/console/unifont-18.0.02.hex.gz"
    with terminal(term="linux", env={"PRELUDE_CONSOLE_FONT": str(font)}) as (master, slave, proc):
        until(master, b"Prelude")
        os.write(master, b"nihao")
        until(master, b"nihao|")
        os.write(master, b"\x1b[B")
        seen = until(master, b"> 2 <")
        if "▀".encode() not in seen:
            until(master, "▀".encode())
        dimensions(slave, 8, 32)
        proc.send_signal(signal.SIGWINCH)
        os.write(master, b"\x1b[A")
        until(master, b"[1 U+4F60 U+597D]")
        os.write(master, b"\r")
        assert proc.communicate(timeout=12)[0] == HELLO and proc.returncode == 0

    with terminal(term="linux", env={"PRELUDE_CONSOLE_FONT": "/dev/null"}) as (master, _, proc):
        until(master, b"Prelude")
        os.write(master, b"nihao")
        assert until(master, b"U+4F60 U+597D").isascii()
        os.write(master, b"\x03")
        assert proc.communicate(timeout=12)[0] == b"" and proc.returncode == 130

    # No CJK font is assumed in a Linux virtual console.
    with terminal("--ascii", term="linux") as (master, _, proc):
        assert until(master, b"Prelude").isascii()
        os.write(master, b"nihao")
        assert until(master, b"U+4F60 U+597D").isascii()
        os.write(master, b"\r")
        out, _ = proc.communicate(timeout=12)
        assert proc.returncode == 0 and out == HELLO

    with terminal("--ascii") as (master, _, proc):
        until(master, b"Prelude")
        os.write(master, b"\x00ABC\x00nihao\x12\x1b[200~hi\nworld\x1b[201~\x04")
        out, _ = proc.communicate(timeout=12)
        assert proc.returncode == 0 and out == b"ABCnihaohi world", out

    for cancel in [b"\x03", None]:
        with terminal() as (master, _, proc):
            until(master, "闻弦".encode())
            os.write(master, b"nihao")
            until(master, b"nihao|")
            if cancel:
                os.write(master, cancel)
            else:
                proc.terminate()
            out, _ = proc.communicate(timeout=12)
            assert proc.returncode in (130, 143) and out == b""
            until(master, b"\x1b[?25h")


def transient_notices():
    # An echoed key arriving before the notice timer expires must remove
    # the overlay. Trigger another repaint after its old deadline too.
    source = r"""
import os, tty
tty.setraw(0)
os.write(1, b"READY")
for key in b"abcd":
    assert os.read(0, 1) == bytes([key])
    os.write(1, b"ack-" + bytes([key]))
assert os.read(0, 1) == b"!"
"""
    with terminal("--isolated", "--", sys.executable, "-c", source, child=True) as (m, _, proc):
        until(m, b"READY")

        def echo(key, message):
            os.write(m, key)
            data = until(m, b"ack-" + key)
            while select.select([m], [], [], .09)[0]:
                data += os.read(m, 65536)
            # An initial greeting may already be queued when the child
            # reports READY. Only a repaint *after* its echo is a leak.
            assert message not in data.partition(b"ack-" + key)[2], data[-300:]

        echo(b"a", "Ctrl+空格".encode())
        os.write(m, b"\x1d")
        until(m, "拼音".encode())
        os.write(m, b"\x1d")
        direct = "直通".encode()
        until(m, direct)
        echo(b"b", direct)
        time.sleep(1.05)
        echo(b"c", direct)
        # Without a dismissal key the original timed hide still works.
        os.write(m, b"\0")
        until(m, "拼音".encode())
        os.write(m, b"\0")
        until(m, direct)
        time.sleep(1.05)
        echo(b"d", direct)
        os.write(m, b"!")
        assert proc.wait(timeout=5) == 0


def switched_language():
    """Change the desktop preference without restarting this terminal."""
    labels = [line.split("\t") for line in (Path(__file__).parents[1] / "src/ui.tsv").read_text().splitlines()]
    table = {row[0]: row for row in labels}
    with tempfile.TemporaryDirectory() as tmp:
        env = {"XDG_DATA_HOME": tmp, "LC_ALL": "pt_BR.UTF-8"}
        source = "import os, tty; tty.setraw(0); os.write(1, b'READY'); assert os.read(0,1)==b'!'"
        with terminal("--isolated", "--", sys.executable, "-c", source, child=True, env=env) as (m, _, proc):
            until(m, b"READY")
            for value in range(10):
                lang = value if value != 9 else 7
                subprocess.run([APP, "config", "set", "uiLanguage", str(value)], check=True,
                               timeout=5, env={**os.environ, **env})
                os.write(m, b"\x1d")
                until(m, table["中文标点"][lang].encode())
                os.write(m, b"\x1d")
                until(m, table["直通"][lang].encode())
            os.write(m, b"!")
            assert proc.wait(timeout=5) == 0


def resize_before_input():
    # The resize notification and the next key can wake the same poll.
    # Use a unique acknowledgement since a redraw can repeat old rows.
    source = r"""
import os, sys, tty
tty.setraw(0)
os.write(1, b"READY")
for i in range(int(sys.argv[1])):
    assert os.read(0, 1) == b"x"
    size = os.get_terminal_size(0)
    os.write(1, b"\r\n%dx%d#%d!" % (size.columns, size.lines, i))
assert os.read(0, 1) == b"q"
"""
    count = 32
    with terminal("--isolated", "--", sys.executable, "-c", source, str(count),
                  child=True) as (master, slave, proc):
        until(master, b"READY")
        for i in range(count):
            cols, rows = 60 + i % 19, 9 + i % 6
            dimensions(slave, rows, cols)
            proc.send_signal(signal.SIGWINCH)
            os.write(master, b"x")
            data = until(master, b"#%d!" % i)
            assert b"%dx%d#%d!" % (cols, rows, i) in data, (i, data[-120:])
        os.write(master, b"q")
        assert proc.wait(timeout=5) == 0


def child():
    # No shell. The child validates every byte, including an untouched
    # bracketed paste, continuous conversion, a full-screen editor, a resize
    # and two kinds of password prompt.
    source = r"""
import os, sys, tty, termios
def get(n):
    data = b""
    while len(data) < n:
        data += os.read(0, n-len(data))
    return data
def want(text):
    text = text.encode() if isinstance(text, str) else text
    got = get(len(text))
    assert got == text, (got, text)
tty.setraw(0)
assert os.isatty(0) and os.tcgetpgrp(0) == os.getpgrp()
os.write(1, b"READY")
want(b"\x1b[200~abc\x00xyz\x1b[201~")
os.write(1, b"PASTED")
want("A你好世界，")
os.write(1, b"TWICE")
want(b"\x1b[A\x1b[24;5R\r")          # keys and replies the engine has no use for
want(b"nihao")                       # off again
os.write(1, b"\x1b[?1049h\x1b[HFULL")
want(b"\x1d")                        # an editor keeps Ctrl+]
want("你好")
os.write(1, b"\x1b[?1049lLEFT")
want(b"!")
assert os.get_terminal_size(0) == (60, 12)
os.write(1, b"\r\n[sudo] password for me: ")
want(b"secret1\r")
os.write(1, b"\r\nOPEN ")
want("你好")
p=termios.tcgetattr(0)
p[3] |= termios.ICANON
p[3] &= ~termios.ECHO
termios.tcsetattr(0,termios.TCSANOW,p)
os.write(1, b"HIDDEN")
assert os.read(0, 64) == b"abc\n"
os.write(1, b"DONE")
sys.exit(17)
"""
    with terminal("--", sys.executable, "-c", source, child=True) as (master, slave, proc):
        until(master, b"READY")
        os.write(master, b"\x1b[20")
        os.write(master, b"0~abc\x00xyz\x1b[201~")
        until(master, b"PASTED")
        os.write(master, b"A\x00")
        until(master, "拼音".encode())
        os.write(master, b"nihao")
        until(master, b"nihao|")
        os.write(master, b" shijie ,")
        until(master, b"TWICE")
        os.write(master, b"\x1b[A\x1b[24;5R\r\x00nihao")
        until(master, b"FULL")
        os.write(master, b"\x1d\x1b[32;5unihao")
        until(master, b"nihao|")
        os.write(master, b" ")
        until(master, b"LEFT")
        os.write(master, b"nihao")
        until(master, b"nihao|")
        os.write(master, b"\x03")
        dimensions(slave, 12, 60)
        proc.send_signal(signal.SIGWINCH)
        os.write(master, b"\x00!")
        until(master, b"password for me: ")
        os.write(master, b"\x00")
        until(master, "拼音".encode())
        # The warning is for entering password mode. Subsequent keystrokes
        # must neither extend nor repaint it beside the cursor.
        password = "密码输入 · 已直通".encode()
        os.write(master, b"s")
        until(master, password)
        os.write(master, b"e")
        seen = b""
        while select.select([master], [], [], .12)[0]:
            seen += os.read(master, 65536)
        os.write(master, b"cret1\r")
        seen += until(master, b"OPEN ")
        assert password not in seen and b"secret" not in seen, seen
        os.write(master, b"nihao ")
        until(master, b"HIDDEN")
        os.write(master, b"abc\n")
        assert b"abc" not in until(master, b"DONE")
        assert proc.wait(timeout=5) == 17


def desktop():
    # No real display, session bus, GUI or keyboard. Check the same kernel
    # lock the outer input module would query, only after the child has
    # acknowledged the bytes preceding each focus transition.
    display = "prelude-test"
    env = {"WAYLAND_DISPLAY": display}
    path = Path(os.environ["XDG_RUNTIME_DIR"]) / ("prelude-tui-" + display.encode().hex())

    # The status query must not assume that a tmux client reporting
    # "focused" with focus-events *off* will send a later FocusOut.
    with tempfile.TemporaryDirectory(dir=os.environ["HOME"]) as fake:
        tmux = Path(fake) / "tmux"
        tmux.write_text(f"#!{sys.executable}\nprint('0 1 1 attached,focused,UTF-8')\n")
        tmux.chmod(0o700)
        pane = dict(env, PATH=fake, TMUX="pane,1,0", TMUX_PANE="%0")
        status = subprocess.check_output([APP, "tui", "status", "--json"], env={**os.environ, **pane})
        assert json.loads(status)["tmuxNeedsFocus"]
        with terminal("--", sys.executable, "-c", "print('MUST NOT RUN')",
                      child=True, env=pane) as (master, _, proc):
            assert proc.wait(timeout=4) != 0
            message = until(master, b"focus-events")
            assert b"MUST NOT RUN" not in message and b"\x1b[?1004h" not in message
        assert not path.exists()

    def claimed():
        with path.open("r+b") as lock:
            try:
                fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                return True
            return False

    child = r"""
import os, tty
tty.setraw(0)
def expect(data, ack):
    received = b""
    while len(received) < len(data):
        received += os.read(0, len(data) - len(received))
    assert received == data, (data, received)
    os.write(1, ack)
os.write(1, b"READY")
expect(b"a", b"STARTED")
expect(b"b", b"LOST")
expect(b"\x1b[200~\x1b[I\x1d\x1b[201~", b"PASTED")
expect(b"c", b"\x1b[?1049h\x1b[?1;1004h\x1b[?1004$pSUBSCRIBED")
expect(b"\x1b[?1004;1$y\x1b[O\x1b[I", b"RECEIVED\x1b[?1004l\x1b[?1049l")
expect(b"d", b"RESTORED")
expect(b"e", b"FINISHED")
"""
    with terminal("--", sys.executable, "-c", child, env=env, child=True) as (master, _, proc):
        assert b"\x1b[?1004h" in until(master, b"READY")
        assert not claimed()  # unknown terminal without a positive reply
        os.write(master, b"\x1b[?1004;2$y\x1b[Ia")
        until(master, b"STARTED")
        assert claimed()
        os.write(master, b"\x1b")
        time.sleep(.004)
        os.write(master, b"[Ob")
        until(master, b"LOST")
        assert not claimed()
        os.write(master, b"\x1b[200~\x1b[I\x1d\x1b[201~")
        until(master, b"PASTED")
        assert not claimed()
        os.write(master, b"c")
        until(master, b"SUBSCRIBED")
        os.write(master, b"\x1b[?1004;1$y\x1b[O\x1b[I")
        assert b"RECEIVED" in until(master, b"\x1b[?1004h")
        assert claimed()
        os.write(master, b"\x1b[Od")
        until(master, b"RESTORED")
        assert not claimed()
        os.write(master, b"\x1b[Ie")
        until(master, b"\x1b[?1004l")
        assert proc.wait(timeout=5) == 0 and not claimed()

    # Redirected text contains only the committed word. Konsole does not
    # have to send the first FocusIn. Restore an existing subscription.
    with terminal(env={**env, "KONSOLE_VERSION": "1"}) as (master, _, proc):
        until(master, "闻弦".encode())
        assert claimed()
        os.write(master, b"\x1b[?1004;1$ynihao")
        # A partial spelling such as "nih" can also suggest 你好.
        until(master, b"[1 " + HELLO, after=b"nihao|")
        os.write(master, b"\x1b[O")
        assert HELLO not in until(master, b"Ctrl+T", after=b"nihao|")
        assert not claimed()
        os.write(master, b"\x1b[I")
        until(master, b"[1 " + HELLO)
        assert claimed()
        os.write(master, b" \r")
        until(master, b"\x1b[?1004h")
        assert proc.communicate(timeout=5)[0] == HELLO
        assert proc.returncode == 0 and not claimed()

    with terminal(env={**env, "KONSOLE_VERSION": "1", "SSH_TTY": "/dev/pts/1"}) as (master, _, proc):
        assert b"\x1b[?1004" not in until(master, "闻弦".encode())
        assert not claimed()
        proc.terminate()
        proc.wait(timeout=5)


def themed():
    path = Path(os.environ["XDG_CONFIG_HOME"]) / "prelude/desktop.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({"style": "clear", "theme": 1}))
    with terminal(env={"NO_COLOR": "", "COLORTERM": "truecolor"}) as (master, _, proc):
        until(master, "闻弦".encode())
        os.write(master, b"ni")
        until(master, b"48;2;10;95;201m")
        path.write_text(json.dumps({"style": "mechanical", "accent": "bamboo", "theme": 1}))
        os.write(master, b"hao")
        until(master, b"48;2;0;107;96m")
        os.write(master, b"\r")
        assert proc.communicate(timeout=12)[0] == HELLO and proc.returncode == 0
    path.unlink()


def styled():
    """Shapes, and the questions to the terminal that choose the colors."""
    path = Path(os.environ["XDG_CONFIG_HOME"]) / "prelude/tui.json"
    path.write_text(json.dumps({"style": "card", "colors": "nord"}))
    source = r"""
import os, termios, tty
# The probe may have forwarded bytes before this interpreter started.
# Preserve deliberately early keystrokes while changing the mode.
tty.setraw(0, termios.TCSANOW)
os.write(1, b"READY")
data = b""
while not data.endswith(b"Q"):
    data += os.read(0, 64)
os.write(1, b"GOT" + data.hex().encode())
"""
    light = {"NO_COLOR": "", "COLORTERM": "truecolor"}
    with terminal("--", sys.executable, "-c", source, child=True, env=light) as (master, _, proc):
        until(master, b"\x1b[c")
        # Keys typed before and between the answers belong to the child.
        os.write(master, b"a\x1b[1;2R\x1b]11;rgb:ffff/ffff/ffff\x1b\\b\x1b[?62;22c")
        until(master, b"READY")
        os.write(master, b"\0")
        until(master, "拼音".encode())
        os.write(master, b"nihao")
        page = until(master, "╯".encode())
        assert "╭".encode() in page and b"48;2;83;114;152m" in page, page
        os.write(master, b" \0Q")
        until(master, b"GOT" + (b"ab" + HELLO + b"Q").hex().encode())
        assert proc.wait(timeout=6) == 0
    # A late answer is not input either.
    with terminal("--style", "flat", "--", sys.executable, "-c", source, child=True) as (master, _, proc):
        until(master, b"READY")
        os.write(master, b"\x1b]11;rgb:0/0/0\x07\x1b[?1cQ")
        until(master, b"GOT" + b"Q".hex().encode())
        assert proc.wait(timeout=6) == 0
    path.unlink()
    for wrong in (["--style", "x"], ["--colors", "x"], ["--style"]):
        with terminal(*wrong, child=True) as (_, _, proc):
            assert proc.wait(timeout=6) != 0
    with terminal("--styles", child=True) as (master, _, proc):
        # A PTY can return the whole preview in one read.
        preview = until(master, b"prelude tui settings")
        assert "圆角卡片".encode() in preview
        assert proc.wait(timeout=6) == 0


@contextlib.contextmanager
def server(replace=False):
    path = Path(os.environ["XDG_RUNTIME_DIR"]) / "prelude/input-v1.sock"
    env = os.environ.copy()
    if replace:
        old = path.stat()
        env["PRELUDE_HANDOVER_FROM"] = f"{old.st_dev}:{old.st_ino}"
    with subprocess.Popen([APP, "serve", "--data", RESOURCES], env=env) as service:
        try:
            for _ in range(600):
                if path.exists() and (not replace or path.stat().st_ino != old.st_ino):
                    break
                assert service.poll() is None
                time.sleep(0.025)
            assert path.is_socket() and (not replace or path.stat().st_ino != old.st_ino)
            yield service
        finally:
            service.terminate()
            service.wait(timeout=6)


def remote():
    with server():
        with terminal(connected=True) as (master, _, proc):
            until(master, "闻弦".encode())
            os.write(master, b"nihao\r")
            assert proc.communicate(timeout=12)[0] == HELLO and proc.returncode == 0

    # A long-lived shell must survive a failed request. Never let the rest
    # of a spelling, or a Return typed for the panel, reach the shell.
    source = r"""
import os,tty
tty.setraw(0)
os.write(1, b"READY")
for expected, reply in [("你好".encode(), b"FIRST"), ("你好".encode(), b"SECOND"), (b"A", b"OFF")]:
    received = b""
    while len(received) < len(expected):
        received += os.read(0, len(expected) - len(received))
    assert received == expected, received
    os.write(1, reply)
"""
    with server() as running, terminal("--ascii", "--", sys.executable, "-c", source,
                                      child=True, connected=True) as (master, _, proc):
        until(master, b"READY")
        os.write(master, b"\x1dni")
        until(master, b"ni|")
        running.terminate()
        assert running.wait(timeout=6) == 0
        os.write(master, b"hao")
        until(master, b"Input disconnected")
        os.write(master, b"keep-out\r")
        with server():
            os.write(master, b"\rnihao ")
            until(master, b"FIRST")
        with server():
            # At a word boundary the replacement host can take over before
            # the next letter is sent. No Return or replay is required.
            os.write(master, b"nihao ")
            until(master, b"SECOND")
        os.write(master, b"ni")
        until(master, b"Input disconnected")
        os.write(master, b"\x1b")
        time.sleep(0.2)
        os.write(master, b"A")
        assert proc.wait(timeout=6) == 0


def handover():
    """Two real execs, an atomic host upgrade, one shell and one spelling."""
    directory = Path(os.environ["XDG_RUNTIME_DIR"])
    executable = directory / "prelude-local"
    started = directory / "child-count"
    display = "upgrade"
    lock = directory / ("prelude-tui-" + display.encode().hex())

    def upgrade():
        temporary = executable.with_suffix(".next")
        shutil.copyfile(APP, temporary)
        temporary.chmod(0o700)
        temporary.replace(executable)

    def check_owner():
        assert started.read_bytes() == b"1"
        with lock.open("r+b") as handle:
            try:
                fcntl.lockf(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                return
            raise AssertionError("lost desktop focus claim")

    def switched():
        for _ in range(160):
            assert proc.poll() is None, proc.returncode
            if image.samefile(executable):
                check_owner()
                return
            time.sleep(0.05)
        raise AssertionError("TUI did not follow the new executable")

    child = r"""
import os, sys, tty
tty.setraw(0)
with open(sys.argv[1], "ab") as f:
    f.write(b"1")
os.write(1, b"READY")
for want, ack in [("你好".encode(), b"FIRST"), ("你好".encode(), b"SECOND"),
                  (b"X", b"\033[?1049hFULL"), (b"Y", b"\033[?1049lBACK"), (b"Z", b"END")]:
    got = b""
    while len(got) < len(want):
        got += os.read(0, len(want) - len(got))
    assert got == want, got
    os.write(1, ack)
sys.exit(17)
"""
    upgrade()
    env = {"KONSOLE_VERSION": "1", "WAYLAND_DISPLAY": display}
    with server() as first, terminal("--connect", "--ascii", "--private", "--",
            sys.executable, "-c", child, str(started), app=executable, env=env, child=True) as (master, _, proc):
        until(master, b"READY")
        image = Path(f"/proc/{proc.pid}/exe")
        check_owner()
        os.write(master, b"\x1dni")
        until(master, b"ni|")
        upgrade()
        with server(replace=True):
            first.terminate()
            time.sleep(3.5)
            assert first.poll() is None and not image.samefile(executable)
            os.write(master, b"hao ")
            until(master, b"FIRST")
            assert first.wait(timeout=5) == 0
            switched()
            os.write(master, b"nihao ")
            until(master, b"SECOND")
            os.write(master, b"\x1dX")
            until(master, b"FULL")
            upgrade()
            time.sleep(3.5)
            assert not image.samefile(executable)
            os.write(master, b"Y")
            until(master, b"BACK")
            switched()
            os.write(master, b"Z")
            until(master, b"END")
            assert proc.wait(timeout=4) == 17
            with lock.open("r+b") as handle:
                fcntl.lockf(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)


def exit_during_handover():
    """The child exits during exec. Preserve its last bytes, exit code and tty."""
    # Supply the v1 checkpoint just after the last slave closes. Waiting
    # without reaping makes this race deterministic even on a busy builder.
    resume = r"""
import fcntl, json, os, pty, sys, termios, tty
saved = termios.tcgetattr(0)
tty.setraw(0)
child, master = pty.fork()
if not child:
    os.write(1, b"FINAL")
    os._exit(23)
os.waitid(os.P_PID, child, os.WEXITED | os.WNOWAIT)
record = os.memfd_create("test-tui", os.MFD_ALLOW_SEALING)
screen = dict(text="", child_focus=False, drawing=[False, False], shifted=False)
state = dict(pid=os.getpid(), child=child, master=master, focus=None, rows=24, cols=80,
             screen=screen, active=False, mode=None, dark=None, wide=False, flags=saved[:4],
             cc=[c if isinstance(c, int) else c[0] for c in saved[6]], line=0)
os.write(record, json.dumps(state).encode())
os.lseek(record, 0, os.SEEK_SET)
fcntl.fcntl(record, fcntl.F_ADD_SEALS, fcntl.F_SEAL_SEAL | fcntl.F_SEAL_WRITE |
            fcntl.F_SEAL_GROW | fcntl.F_SEAL_SHRINK)
for fd in (record, master):
    os.set_inheritable(fd, True)
os.execl(sys.argv[1], sys.argv[1], "tui", "--resume-tui-v1", str(record), "--private")
"""
    master, slave = pty.openpty()
    try:
        original = termios.tcgetattr(slave)
        dimensions(slave, 24, 80)
        with subprocess.Popen([sys.executable, "-c", resume, APP], env=dict(os.environ, TERM="xterm"),
                              stdin=slave, stdout=slave, stderr=slave) as proc:
            try:
                assert proc.wait(timeout=6) == 23, proc.returncode
                assert termios.tcgetattr(slave) == original
                until(master, b"FINAL")
            finally:
                if proc.poll() is None:
                    proc.kill()
    finally:
        os.close(master)
        os.close(slave)


def shared():
    """Without a service the first terminal starts one, the second joins."""
    data = Path(os.environ["XDG_DATA_HOME"]) / "prelude"
    data.mkdir(parents=True, exist_ok=True)
    options = dict(version=1, modes=["pinyin"], default="pinyin", learn=1)
    (data / "desktop-v1.json").write_text(json.dumps(options))
    history = data / "selections-v1.tsv"
    folder = Path(tempfile.mkdtemp(dir=os.environ["HOME"]))
    (folder / "libexec").mkdir()
    (folder / "share").mkdir()
    app = folder / "libexec/prelude-local"
    shutil.copy2(APP, app)
    (folder / "share/prelude").symlink_to(RESOURCES)
    source = r"""
import os,tty
tty.setraw(0)
os.write(1, b"READY")
data = b""
while not data.endswith(b"Q"):
    data += os.read(0, 64)
assert data == "加购Q".encode(), data
"""

    def services():
        found = []
        for entry in Path("/proc").glob("[0-9]*/cmdline"):
            with contextlib.suppress(OSError):
                if entry.read_bytes().startswith(f"{app}\0serve\0".encode()):
                    found.append(int(entry.parent.name))
        return found

    try:
        for private in [True, False]:
            flags = ["--private"] if private else []
            with terminal(*flags, "--", sys.executable, "-c", source, child=True, app=app) as (master, _, proc):
                until(master, b"READY")
                os.write(master, b"\0")
                until(master, "拼音".encode())
                os.write(master, b"jiagou")
                page = until(master, b"jiagou|")
                if "加购".encode() not in page:
                    page += until(master, "加购".encode())
                index = page[:page.rindex("加购".encode())].rstrip()[-1:]
                os.write(master, index)
                time.sleep(0.3)
                os.write(master, b"\0Q")
                assert proc.wait(timeout=6) == 0
            assert len(services()) == 1
            assert history.exists() != private
        assert "\t加购\t1\t" in history.read_text(encoding="utf-8")
    finally:
        for pid in services():
            os.kill(pid, signal.SIGTERM)


if __name__ == "__main__":
    APP, RESOURCES = [str(Path(arg).resolve()) for arg in sys.argv[1:]]
    with tempfile.TemporaryDirectory(prefix="prelude-tty-") as tmp:
        os.environ.update(HOME=tmp, XDG_RUNTIME_DIR=tmp, XDG_CONFIG_HOME=str(Path(tmp) / "config"),
                          XDG_CONFIG_DIRS=str(Path(tmp) / "system"), XDG_DATA_HOME=str(Path(tmp) / "data"))
        for key in ("DISPLAY", "WAYLAND_DISPLAY", "WAYLAND_SOCKET", "DBUS_SESSION_BUS_ADDRESS", "IBUS_ADDRESS",
                    "PRELUDE_SOCKET", "PRELUDE_TUI", "PRELUDE_TUI_TTY", "PRELUDE_HANDOVER_FROM",
                    "PRELUDE_NO_RELOAD", "KONSOLE_VERSION", "KONSOLE_DBUS_SESSION", "KITTY_WINDOW_ID",
                    "SSH_CLIENT", "SSH_CONNECTION", "SSH_TTY", "TMUX", "TMUX_PANE", "ZELLIJ_PANE_ID"):
            os.environ.pop(key, None)
        standalone()
        transient_notices()
        switched_language()
        resize_before_input()
        child()
        desktop()
        themed()
        styled()
        remote()
        handover()
        exit_during_handover()
        shared()
        print("Terminal OK")
