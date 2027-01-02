#!/usr/bin/env python3
"""Exercise the session service on its own socket, without a display or bus."""
import json
import os
from pathlib import Path
import shutil
import signal
import struct
import socket
import subprocess
import sys
import tempfile
import time

from config import LEFT, window
from input_client import connect, second, send, spelling
from terminal import terminal, until


def eventually(check):
    limit = time.monotonic() + 6
    while not check():
        if time.monotonic() > limit:
            raise AssertionError(f"timeout waiting for {check}")
        time.sleep(.04)


def editors(endpoint, config, local):
    with connect(endpoint) as a, connect(endpoint) as b, connect(endpoint) as tui:
        assert second(a, "hello")["seat"]
        assert second(a, "seat")["theme"]["theme"] == 2
        assert second(b, "seat")["mode"] == "pinyin"
        assert send(tui, "view")["theme"]["theme"] == 0
        assert "error" in send(tui, "stop")
        draft = spelling(a, "nihao")
        assert not send(b, "view")["preedit"]
        assert send(b, "key", key=269)["mode"] == "direct"
        assert send(a, "view")["revision"] == draft["revision"]
        assert send(a, "select", revision=draft["revision"], index=0)["commit"] == "你好"
        view = send(a, "view")
        assert view["mode"] == "direct" and not view["commit"]
        assert send(tui, "view")["mode"] == "pinyin"
        assert send(b, "key", key=269)["mode"] == "pinyin"
        punct = send(b, "key", key=270)["punctuation"]
        assert send(a, "view")["punctuation"] == punct
        send(a, "privacy", level="secure")
        assert not send(a, "key", key=269)["handled"]
        assert send(b, "view")["mode"] == "pinyin"
        send(a, "privacy", level="private")
        assert send(b, "key", key=276)["mode"] == "wubi"
        with connect(endpoint) as new_window:
            assert second(new_window, "seat")["mode"] == "wubi"
        # A shared system palette takes precedence over individual toolkits.
        (config / "kdeglobals").write_text("[General]\nColorScheme=BreezeLight\n")
        eventually(lambda: send(a, "view")["theme"]["theme"] == 1)
        assert send(b, "view")["theme"]["theme"] == 1
        # A slow atomic save may span several refreshes during a draft.
        target = config / "prelude/desktop.json"
        pending = target.with_suffix(".new")
        draft = spelling(tui, "nihao")
        pending.touch()
        assert send(tui, "view")["revision"] == draft["revision"]
        pending.write_text('{"theme":2,"vertical":true,"fontSize":18}')
        pending.replace(target)
        assert send(tui, "view")["revision"] == draft["revision"]
        assert send(tui, "key", key=32)["commit"] == "你好"
        for client in (a, b):
            theme = send(client, "view")["theme"]
            assert theme["vertical"] and theme["fontSize"] == 18 and theme["theme"] == 2

        # A live TUI and two desktop clients remain open during changes
        # made in the terminal settings UI. Only the shared page propagates.
        env = dict(os.environ, TERM="xterm-256color", NO_COLOR="1")
        with window(env, "tui", "settings", "--connect", app=local) as (panel, proc, _):
            panel.until("风格预设")
            panel.press(b"\r", b"/", b"nord", b"\r", b"\r")
            panel.until("已保存")
            assert json.loads((config / "prelude/tui.json").read_text())["colors"] == "nord"
            assert send(a, "view")["theme"] == theme
            panel.press(b"8", LEFT)
            for client in (a, b):
                assert send(client, "view")["theme"] == dict(theme, theme=1)
            panel.press(b"q")
            assert proc.wait(timeout=6) == 0


def test(home):
    config = home / "config"
    user = home / "data/prelude"
    user.mkdir(parents=True)
    (user / "desktop-v1.json").write_text(json.dumps(dict(
        version=1, modes=["pinyin", "en", "wubi"], default="pinyin", learn=1)))
    (config / "prelude").mkdir(parents=True)
    (config / "kdeglobals").write_text("[Colors:Window]\nBackgroundNormal=16,18,24\n")
    app = home / "libexec/prelude-global"
    app.parent.mkdir()
    shutil.copy(sys.argv[1], app)
    local = app.with_name("prelude-local")
    shutil.copy(sys.argv[2], local)
    (app.parent / "data").symlink_to(Path(sys.argv[3]).resolve())
    env = dict(os.environ, HOME=str(home), XDG_RUNTIME_DIR=str(home), XDG_CONFIG_HOME=str(config),
               XDG_CONFIG_DIRS=str(home / "sys"), XDG_DATA_HOME=str(home / "data"),
               XDG_CACHE_HOME=str(home / "cache"), XDG_CURRENT_DESKTOP="KDE", GSETTINGS_BACKEND="memory")
    for key in ("DISPLAY", "WAYLAND_DISPLAY", "WAYLAND_SOCKET", "PRELUDE_SOCKET",
                "DBUS_SESSION_BUS_ADDRESS", "DBUS_STARTER_ADDRESS", "PRELUDE_TUI"):
        env.pop(key, None)
    os.environ.clear()
    os.environ.update(env)
    endpoint = home / "prelude/input-v1.sock"
    endpoint.parent.mkdir(mode=0o700)
    control = endpoint.with_name(endpoint.name + ".ctl")

    def run(option):
        return subprocess.run([app, option], env=env, capture_output=True, timeout=8)

    # Commands for humans share the GUI preference. Machine probes remain
    # byte-for-byte stable, and an inactive service must not be started.
    probe = run("--check")
    assert probe.returncode and not endpoint.exists()
    profile = user / "desktop-v1.json"
    original = profile.read_bytes()
    messages = {row[0]: row for row in (line.split("\t") for line in
                (Path(__file__).parents[1] / "src/ui.tsv").read_text(encoding="utf-8").splitlines())}
    for i in range(9):
        profile.write_text(json.dumps(dict(json.loads(original), uiLanguage=i)))
        assert run("--check").stdout == probe.stdout
        state = run("--status")
        assert state.returncode and messages["独立服务未运行"][i].encode() in state.stdout, state
        stop = run("--stop")
        assert stop.returncode and messages["没有可停止的独立会话。如果输入法由桌面管理，请在桌面设置中切换。"][i].encode() in stop.stderr
        assert messages["请求的显示服务不可用"][i].encode() in run("--wayland").stderr
    profile.write_bytes(original)
    for option in ("--wayland", "--xim"):
        assert run(option).returncode and not endpoint.exists() and not control.exists()
    # An unrelated control socket must not receive a stop packet.
    with socket.socket(socket.AF_UNIX) as other:
        other.bind(str(control))
        control.chmod(0o600)
        other.listen()
        assert run("--stop").returncode
        other.settimeout(.5)
        with other.accept()[0] as probe:
            assert not probe.recv(8)

    def owner():
        with socket.socket(socket.AF_UNIX) as peer:
            peer.connect(str(endpoint))
            pid = struct.unpack("3i", peer.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))[0]
            assert Path(f"/proc/{pid}/exe").resolve() == local
            return pid

    def shutdown():
        if endpoint.is_socket():
            os.kill(owner(), signal.SIGTERM)
            eventually(lambda: not endpoint.exists())

    # A stale handover request must not replace a different worker. A valid
    # upgrade keeps the old connection intact while new clients can type.
    host_command = [local, "serve", "--isolated", "--socket", endpoint]
    old = subprocess.Popen(host_command, env=env)
    new = None
    try:
        eventually(lambda: endpoint.is_socket() and owner() == old.pid)
        with connect(endpoint) as existing:
            spelling(existing, "nihao")
            info = endpoint.lstat()
            stale = dict(env, PRELUDE_HANDOVER_FROM=f"{info.st_dev}:{info.st_ino + 1}")
            assert subprocess.run(host_command, env=stale, timeout=8, capture_output=True).returncode
            assert owner() == old.pid
            pending = dict(env, PRELUDE_HANDOVER_FROM=f"{info.st_dev}:{info.st_ino}")
            new = subprocess.Popen(host_command, env=pending)
            eventually(lambda: owner() == new.pid)
            assert not endpoint.with_suffix(".pending").exists()
            with connect(endpoint) as fresh:
                spelling(fresh, "nihao")
                assert send(fresh, "key", key=32)["commit"] == "你好"
            assert send(existing, "key", key=32)["commit"] == "你好"
        old.terminate()
        old.wait(timeout=4)
        assert owner() == new.pid
        assert subprocess.run(host_command, env=env, timeout=8, capture_output=True).returncode
    finally:
        for child in (old, new):
            if child is not None and child.poll() is None:
                child.terminate()
                child.wait(timeout=4)
    assert not endpoint.exists()

    if "--wayland" in sys.argv:
        # Model a compositor waiting for its child to exit while that child
        # is waiting for the compositor's first Wayland roundtrip. Keep the
        # display socket open, then exercise stale lease recovery twice.
        try:
            for _ in range(2):
                compositor, client = socket.socketpair()
                with compositor, client:
                    compositor.settimeout(10)
                    fd = client.fileno()
                    adapter = subprocess.Popen([app, "--wayland"], pass_fds=(fd,),
                                               env=dict(env, WAYLAND_SOCKET=str(fd)))
                    client.close()
                    try:
                        assert compositor.recv(4096)
                        adapter.terminate()
                        assert adapter.wait(timeout=1) == 0
                    finally:
                        if adapter.poll() is None:
                            adapter.kill()
                            adapter.wait()
        finally:
            shutdown()

    # The controller can adopt a service started by the terminal or start
    # one itself. Neither ending a TUI nor stopping the controller should
    # break an unrelated editor. A killed worker must be replaceable.
    child = """
import os, tty
tty.setraw(0)
os.write(1, b'READY')
word = b''
while not word.endswith(b'Q'):
    word += os.read(0, 64)
assert word == '你好Q'.encode(), word
"""
    for terminal_first in (True, False):
        service = None

        def start():
            nonlocal service
            service = subprocess.Popen([app, "--toolkit"], env=env)
            eventually(lambda: run("--check").returncode == 0 or service.poll() is not None)
            assert service.poll() is None
            assert json.loads(run("--check").stdout) == dict(
                running=True, wayland="none", xim=False, shell=False, toolkit=True, nativeWayland=False)
            for path in (endpoint, control):
                assert path.is_socket() and path.stat().st_mode & 0o777 == 0o600
            assert run("--auto").returncode

        try:
            if not terminal_first:
                start()
                initial = owner()
            with terminal("--private", "--", sys.executable, "-c", child, app=local, child=True) as (master, _, proc):
                until(master, b"READY")
                os.write(master, b"\0")
                until(master, "拼音".encode())
                os.write(master, b"ni")
                until(master, b"ni|")
                if terminal_first:
                    initial = owner()
                    start()
                    editors(endpoint, config, local)
                    assert owner() == initial
                    assert not (user / "selections-v1.tsv").exists()
                    assert not run("--stop").returncode and service.wait(timeout=4) == 0
                    assert not control.exists()
                os.write(master, b"hao ")
                time.sleep(.15)
                os.write(master, b"\0Q")
                assert proc.wait(timeout=6) == 0
                assert owner() == initial

            if not terminal_first:
                assert run("--check").returncode == 0
                shutdown()
                eventually(lambda: endpoint.exists() and owner() != initial and run("--check").returncode == 0)
                with connect(endpoint) as clean:
                    assert not second(clean, "seat")["preedit"]
                    spelling(clean, "nihao")
                    assert send(clean, "key", key=32)["commit"] == "你好"
                assert not run("--stop").returncode and service.wait(timeout=4) == 0
        finally:
            if service is not None and service.poll() is None:
                service.terminate()
                service.wait(timeout=4)
            shutdown()
    assert not endpoint.exists() and not control.exists()
    print("Independent desktop session OK")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="seat-") as tmp:
        test(Path(tmp))
