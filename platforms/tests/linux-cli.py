#!/usr/bin/env python3
"""Verify the single Linux entry point without changing the user's session."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def test(root, template, *workers):
    bindir, libexec = root / "a bin", root / "private workers"
    bindir.mkdir()
    libexec.mkdir()
    script = bindir / "prelude"
    script.write_text(template.read_text()
                      .replace("@CMAKE_INSTALL_FULL_BINDIR@", str(bindir))
                      .replace("@CMAKE_INSTALL_FULL_LIBEXECDIR@", str(libexec))
                      .replace("@CMAKE_INSTALL_FULL_DATADIR@", str(root / "share"))
                      .replace("@PRELUDE_PORTABLE_LIBEXEC@", "")
                      .replace("@PRELUDE_PORTABLE_DATA@", "")
                      .replace("@PRELUDE_COMPAT_QT5@", "")
                      .replace("@PRELUDE_COMPAT_QT6@", "")
                      .replace("@PRELUDE_COMPAT_REMOTE@", "")
                      .replace("@PROJECT_VERSION@", "1.2.3"))
    script.chmod(0o700)
    env = dict(HOME=str(root), PATH=f"{root}:/usr/bin:/bin:{os.environ['PATH']}", LANG="C")

    def invoke(*args, code=0):
        result = subprocess.run([script, *args], env=env, stdin=subprocess.DEVNULL, capture_output=True, timeout=3)
        assert result.returncode == code, (args, result)
        return result.stdout

    def mock(program):
        program.write_text('#!/bin/sh\nprintf "%s\\0" "${0##*/}" "$@"\n')
        program.chmod(0o700)

    def check(target, args, *expected):
        assert invoke(*args) == b"".join(s.encode() + b"\0" for s in (target, *expected)), args

    # A minimal install should never borrow a GUI or service from PATH.
    # Stale programs can survive a manual /usr/local upgrade. Never use them,
    # even if they are in this prefix's bin directory or first in PATH.
    for name in ("settings", "local", "run", "session", "global", "service", "gui"):
        mock(root / f"prelude-{name}")
        mock(bindir / f"prelude-{name}")
    assert b"gui " not in invoke()
    invoke("gui", code=2)
    invoke("service", "start", code=2)
    invoke("status", "--json", code=2)
    invoke("tui", "status", code=2)
    invoke("doctor", code=2)
    assert b"tui" not in invoke("__complete").splitlines()
    mock(libexec / "prelude-gui")
    for name in ("settings", "local", "run", "session", "global"):
        mock(libexec / f"prelude-{name}")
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
    # With pipes on a headless machine a bare invocation should show help,
    # not crash in Qt or attempt to open an interactive editor.
    assert invoke() == invoke("--help")
    invoke("gui", code=2)
    invoke("status", "--input", code=2)
    check("prelude-gui", ["gui", "-platform", "offscreen"], "-platform", "offscreen")
    env["QT_QPA_PLATFORM"] = "offscreen"
    check("prelude-gui", ["status", "--input"], "--check-input")
    del env["QT_QPA_PLATFORM"]
    env["DISPLAY"] = ":1"
    check("prelude-gui", [])
    check("prelude-gui", ["gui"])
    check("prelude-gui", ["status", "--input"], "--check-input")
    del env["DISPLAY"]
    env["WAYLAND_DISPLAY"] = "wayland-test"
    check("prelude-gui", [])
    del env["WAYLAND_DISPLAY"]
    check("prelude-global", ["status", "--json"], "--check")
    assert invoke("status").endswith(b"prelude-global\0--status\0")
    check("prelude-global", ["service", "stop"], "--stop")
    check("prelude-session", ["service", "start"], "--start")
    check("prelude-session", ["service", "enable", "--wayland"], "--enable", "--wayland")
    check("prelude-session", ["service", "selected"], "--kwin-selected")
    check("prelude-session", ["run", "--session", "--", "wm", "a b"], "--", "wm", "a b")
    check("systemctl", ["service", "reload"], "--user", "start", "prelude-refresh.service")
    assert b"styles" not in invoke("__complete").splitlines()
    assert b"tui" not in invoke("__complete", "settings").splitlines()
    assert b"status" not in invoke("__complete", "service").splitlines()
    assert b"--styles" in invoke("__complete", "tui").splitlines()
    assert b"prelude tui settings" in invoke("config")
    for args in (["settings", "tui"], ["settings", "gui"], ["tui", "config"], ["config", "--ascii"],
                 ["tui", "catalog"], ["tui", "enabled"], ["settings", "restore"],
                 ["styles"], ["service", "status"], ["service", "run", "--stop"], ["--check-input"]):
        invoke(*args, code=2)
    check("prelude-local", ["tui", "--styles"], "tui", "--styles")
    check("prelude-local", ["tui", "settings", "--ascii"], "tui", "settings", "--ascii")
    check("prelude-local", ["tui", "status", "--json"], "tui", "status", "--json")
    check("prelude-local", ["tui", "start", "--", "a b", "$(touch bad)"], "tui", "--", "a b", "$(touch bad)")
    check("prelude-local", ["config", "set", "tui.colors", "nord"], "config", "set", "tui.colors", "nord")
    for action in ("tui", "doctor", "serve", "stdio"):
        check("prelude-local", [action, "--socket", "a b"], action, "--socket", "a b")
    check("prelude-settings", ["settings", "learn", "off"], "learn", "off")
    args = ["--temporary", "--", "an app", "", "a b", "*.log", "$(touch bad)", "中文"]
    check("prelude-run", ["run", *args], *args)
    for wrong in (["wat"], ["service", "unknown"], ["service", "stop", "now"], ["status", "--stop"]):
        invoke(*wrong, code=2)
    # Explicit terminal selection is an executable name, never a shell command.
    mock(root / "ghostty")
    env["TERMINAL"] = str(root / "ghostty")
    (libexec / "prelude-run").unlink()
    check("ghostty", ["tui", "open"], "--gtk-single-instance=false", "-e", str(script), "tui", "start")
    (libexec / "prelude-local").write_text("#!/bin/sh\nexit 29\n")
    invoke("doctor", code=29)
    (libexec / "prelude-session").unlink()
    mock(libexec / "prelude-service")
    check("prelude-service", ["service", "start"])
    invoke("run", "--qt5", "--", "true", code=2)
    # Use the real translated CLI, without a display or a service. Verify
    # resource-manager-only builds too, where there is no local engine.
    if workers:
        for name, worker in zip(("prelude-settings", "prelude-local"), workers):
            target = libexec / name
            target.unlink()
            target.symlink_to(Path(worker).resolve())
        profile = root / "data/prelude"
        profile.mkdir(parents=True)
        env["XDG_DATA_HOME"] = str(profile.parent)
        table = {}
        for line in (template.parents[1] / "src/ui.tsv").read_text(encoding="utf-8").splitlines():
            row = line.split("\t")
            table[row[0]] = row
        for i in range(9):
            (profile / "desktop-v1.json").write_text('{"version":1,"modes":["pinyin"],"default":"pinyin","uiLanguage":%d}' % i)
            for args, key in [(("--help",), "图形设置"), (("help", "tui"), "在当前终端启动"),
                              (("help", "config"), "查看全部配置项"),
                              (("help", "settings"), "中文预测资源"),
                              (("service", "--help"), "启动兼容服务")]:
                message = invoke(*args).decode()
                assert table[key][i] in message, (args, i, message)
                assert all(word not in message for word in ("prelude-local", "prelude-settings"))
            english = invoke("settings", "english", "status").decode()
            assert table["英文资源"][i] in english and table["内置版"][i] in english, english
            if len(workers) > 1:
                preview = invoke("tui", "--styles").decode()
                assert table["预览并保存终端外观"][i] in preview
                presets = preview.split("\n\n" + table["风格预设"][i] + "\n")[1]
                dashed = next(line for line in presets.splitlines() if line.startswith("  dashed "))
                assert dashed.count(table["虚线框"][i]) == 1, dashed
                status = invoke("tui", "status").decode()
                for key, value in [("默认", "default"), ("圆角卡片", "card"), ("跟随桌面设置", "auto")]:
                    assert table[key][i] in status and value in status, status
                error = subprocess.run([script, "tui", "set", "style", "bogus"], env=env,
                                       capture_output=True, timeout=3)
                assert error.returncode and table["无效的终端设置"][i].encode() in error.stderr
                error = subprocess.run([script, "tui", "settings", "--isolated"], env=env,
                                       stdin=subprocess.DEVNULL, capture_output=True, timeout=3)
                assert error.returncode and table["请在前台交互终端中运行 TUI"][i].encode() in error.stderr, error
        print("Linux CLI translations OK (9 languages)")
    print("Linux command dispatch OK")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="prelude-cli-") as tmp:
        test(Path(tmp), Path(sys.argv[1]).resolve(), *sys.argv[2:])
