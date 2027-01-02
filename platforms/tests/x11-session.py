#!/usr/bin/env python3
"""Test the opt-in X11 bridge built with PRELUDE_X11_COMPAT=ON on a private bus.

    xvfb-run dbus-run-session -- python3 x11-session.py PREFIX/bin/prelude
"""
import os
import signal
import subprocess
import sys
import tempfile
import time
from pathlib import Path

from gi.repository import Gio, GLib

NAME, PATH = "org.freedesktop.IBus", "/org/freedesktop/IBus"
FIELD = NAME + ".InputContext"
BACKSPACE, SPACE, SHIFT, RELEASE = 0xFF08, 0x20, 0xFFE1, 1 << 30


def main():
    app = Path(sys.argv[1]).resolve()
    with tempfile.TemporaryDirectory() as tmp:
        os.chmod(tmp, 0o700)
        os.environ.update(HOME=tmp, XDG_RUNTIME_DIR=tmp, XDG_CONFIG_HOME=tmp + "/config", XDG_DATA_HOME=tmp + "/data",
                          XMODIFIERS="@im=prelude", PRELUDE_X11_COMPAT="1")
        for name in ("PRELUDE_SOCKET", "WAYLAND_DISPLAY", "WAYLAND_SOCKET", "IBUS_ADDRESS"):
            os.environ.pop(name, None)
        bus = Gio.bus_get_sync(Gio.BusType.SESSION)
        worker = subprocess.Popen([app, "serve"])
        try:
            for _ in range(200):
                assert worker.poll() is None, "local input exited"
                if (Path(tmp) / "prelude/input-v1.sock").is_socket():
                    break
                time.sleep(.05)
            else:
                raise AssertionError("local input socket did not appear")
            proc = subprocess.Popen([app, "service", "run", "--xim"])
            try:
                check(bus, proc, app, Path(tmp))
            finally:
                proc.send_signal(signal.SIGTERM)
                assert proc.wait(10) == 0
            assert not list(Path(tmp, "config/ibus/bus").iterdir()), "stale address file"
        finally:
            worker.terminate()
            worker.wait(10)
    print("X11 session OK")


def check(bus, proc, app, tmp):
    context = GLib.MainContext.default()

    def call(path, iface, method, args=None, target=NAME):
        return bus.call_sync(target, path, iface, method, args, None, 0, 5000, None).unpack()

    # The address file is written last.
    files = tmp / "config/ibus/bus"
    for _ in range(200):
        assert proc.poll() is None, "XIM adapter exited"
        if files.is_dir() and list(files.iterdir()):
            break
        GLib.usleep(50_000)
    text = next(files.iterdir()).read_text()
    assert f"IBUS_DAEMON_PID={proc.pid}\n" in text and "IBUS_ADDRESS=unix:" in text

    committed, drafts = [], []

    def signal_(_bus, _sender, _path, _iface, name, args):
        value = args.unpack()
        if name == "CommitText":
            committed.append(value[0][2])
        elif name.startswith("UpdatePreeditText"):
            drafts.append(value[0][2] if value[2] else "")

    bus.signal_subscribe(NAME, FIELD, None, None, None, 0, signal_)

    def field():
        path = call(PATH, NAME, "CreateInputContext", GLib.Variant("(s)", ("test",)))[0]
        call(path, FIELD, "SetCapabilities", GLib.Variant("(u)", (1 | 8,)))
        call(path, FIELD, "FocusIn")
        return path

    def key(path, sym, state=0):
        handled = call(path, FIELD, "ProcessKeyEvent", GLib.Variant("(uuu)", (sym, 0, state)))[0]
        while context.iteration(False):
            pass
        return handled

    def purpose(path, value, hints=0):
        call(path, "org.freedesktop.DBus.Properties", "Set",
             GLib.Variant("(ssv)", (FIELD, "ContentType", GLib.Variant("(uu)", (value, hints)))))

    one = field()
    assert all(key(one, ord(c)) for c in "nihao")
    assert drafts[-1].replace(" ", "").replace("'", "") == "nihao", drafts
    assert key(one, SPACE) and committed == ["你好"], committed
    assert drafts[-1] == ""
    assert not key(one, BACKSPACE), "an empty draft leaves editing to the program"

    # A field that loses the focus keeps none of its spelling.
    assert key(one, ord("n"))
    two = field()
    call(two, FIELD, "ProcessKeyEvent", GLib.Variant("(uuu)", (SHIFT, 0, 0)))
    assert not key(two, SHIFT, 1 | RELEASE), "the program needs the release of Shift"
    key(two, ord("a"))
    assert "".join(committed) in ("你好", "你好a")
    call(two, FIELD, "ProcessKeyEvent", GLib.Variant("(uuu)", (SHIFT, 0, 0)))
    key(two, SHIFT, 1 | RELEASE)

    # Passwords never reach the engine.
    purpose(two, 8)
    before = list(committed), len(drafts)
    assert not any(key(two, ord(c)) for c in "secret ")
    assert before == (committed, len(drafts))
    purpose(two, 0)
    assert key(two, ord("n"))
    call(two, NAME + ".Service", "Destroy")
    try:
        key(two, ord("i"))
        raise AssertionError("the context should be gone")
    except GLib.Error:
        pass

    # A second instance must leave both the name and the address alone.
    assert subprocess.run([app, "service", "run", "--xim"], timeout=20, stderr=subprocess.DEVNULL).returncode == 1
    assert next(files.iterdir()).read_text() == text


if __name__ == "__main__":
    main()
