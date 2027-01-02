#!/usr/bin/env python3
"""Verify the single Linux entry point without changing the user's session."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def test(root, template):
    bindir, libexec = root / "a bin", root / "libexec"
    bindir.mkdir()
    libexec.mkdir()
    script = bindir / "prelude"
    script.write_text(template.read_text()
                      .replace("@CMAKE_INSTALL_FULL_BINDIR@", str(bindir))
                      .replace("@CMAKE_INSTALL_FULL_LIBEXECDIR@", str(libexec))
                      .replace("@CMAKE_INSTALL_FULL_DATADIR@", str(root / "share"))
                      .replace("@PROJECT_VERSION@", "1.2.3"))
    script.chmod(0o700)
    env = dict(HOME=str(root), PATH=f"{root}:/usr/bin:/bin:{os.environ['PATH']}", LANG="C")

    def invoke(*args, code=0):
        result = subprocess.run([script, *args], env=env, capture_output=True, timeout=3)
        assert result.returncode == code, (args, result)
        return result.stdout

    def mock(program):
        program.write_text('#!/bin/sh\nprintf "%s\\0" "${0##*/}" "$@"\n')
        program.chmod(0o700)

    def check(target, args, *expected):
        assert invoke(*args) == b"".join(s.encode() + b"\0" for s in (target, *expected)), args

    # A minimal install should never borrow a GUI or service from PATH.
    mock(root / "prelude-global")
    assert b"gui " not in invoke()
    invoke("gui", code=2)
    invoke("service", "start", code=2)
    invoke("status", "--json", code=2)
    mock(libexec / "prelude-gui")
    for name in ("settings", "local", "run", "session", "global"):
        mock(bindir / f"prelude-{name}")
    mock(root / "systemctl")
    assert b"1.2.3" in invoke("--version")
    assert b"settings" in invoke("--help")
    assert b"service" in invoke("__complete").splitlines()
    assert b"reload" in invoke("__complete", "service").splitlines()
    assert invoke("__complete", "settings", "learn").splitlines() == [b"on", b"off"]
    assert not invoke("__complete", "service", "enable", "--gnome")
    assert invoke("help", "service") == invoke("service", "--help")
    assert invoke("help", "tui") == invoke("tui", "--help")
    assert b"tui enable" in invoke("--help")
    assert b"status" in invoke("__complete", "tui").splitlines()
    assert b"layout" in invoke("__complete", "tui", "set").splitlines()
    assert invoke("__complete", "config", "set", "tui.enabled").splitlines() == [b"on", b"off"]
    assert invoke("tui", "init", "tmux") == b"set -s focus-events on\n"
    scripts = root / "share/prelude/shell"
    scripts.mkdir(parents=True)
    for shell in ("bash", "zsh", "fish"):
        path = scripts / ("prelude." + shell)
        path.write_text("# " + shell)
        assert invoke("tui", "init", shell) == path.read_bytes()
    invoke("tui", "init", "../bad", code=2)
    invoke("tui", "start", "disable", code=2)
    invoke("tui", "open", "ignore", code=2)
    check("prelude-gui", [])
    check("prelude-gui", ["gui", "-platform", "offscreen"], "-platform", "offscreen")
    check("prelude-gui", ["--check-input"], "--check-input")
    check("prelude-gui", ["status", "--input"], "--check-input")
    check("prelude-global", ["status", "--json"], "--check")
    check("prelude-global", ["service", "stop"], "--stop")
    check("prelude-session", ["service", "start"], "--start")
    check("prelude-session", ["service", "enable", "--wayland"], "--enable", "--wayland")
    check("prelude-session", ["service", "selected"], "--kwin-selected")
    check("prelude-session", ["run", "--session", "--", "wm", "a b"], "--", "wm", "a b")
    check("systemctl", ["service", "reload"], "--user", "start", "prelude-refresh.service")
    check("prelude-local", ["styles"], "tui", "--styles")
    check("prelude-local", ["tui", "settings", "--ascii"], "config", "--ascii")
    check("prelude-local", ["tui", "status", "--json"], "tui", "status", "--json")
    check("prelude-local", ["tui", "start", "--", "a b", "$(touch bad)"], "tui", "--", "a b", "$(touch bad)")
    check("prelude-local", ["settings", "tui"], "config")
    check("prelude-gui", ["settings", "gui"])
    check("prelude-local", ["config", "set", "tui.colors", "nord"], "config", "set", "tui.colors", "nord")
    for action in ("tui", "config", "doctor", "serve", "stdio"):
        check("prelude-local", [action, "--socket", "a b"], action, "--socket", "a b")
    check("prelude-settings", ["settings", "learn", "off"], "learn", "off")
    args = ["--temporary", "--", "an app", "", "a b", "*.log", "$(touch bad)", "中文"]
    check("prelude-run", ["run", *args], *args)
    for wrong in (["wat"], ["service", "unknown"], ["service", "stop", "now"], ["status", "--stop"]):
        invoke(*wrong, code=2)
    # Explicit terminal selection is an executable name, never a shell command.
    mock(root / "ghostty")
    env["TERMINAL"] = str(root / "ghostty")
    (bindir / "prelude-run").unlink()
    check("ghostty", ["tui", "open"], "--gtk-single-instance=false", "-e", str(script), "tui", "start")
    (bindir / "prelude-local").write_text("#!/bin/sh\nexit 29\n")
    invoke("doctor", code=29)
    print("Linux command dispatch OK")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="prelude-cli-") as tmp:
        test(Path(tmp), Path(sys.argv[1]))
