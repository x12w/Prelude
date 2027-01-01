#!/usr/bin/env python3
"""Run the real input host with private resources and no display or bus."""
import concurrent.futures
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time

from input_client import connect, second, send, spelling

APP, DATA = [str(Path(arg).resolve()) for arg in sys.argv[1:]]


def replay(stream):
    view = spelling(stream, "nihao")
    assert view["preedit"] == "nihao" and view["caret"] == 5
    assert view["candidates"][0]["text"] == "你好"
    assert send(stream, "key", key=267)["page"] == 1
    stale = send(stream, "select", revision=view["revision"], index=0)
    assert not stale["handled"] and not stale["commit"] and stale["page"] == 1
    back = send(stream, "key", key=266)
    pick = dict(revision=back["revision"], index=0)
    assert send(stream, "select", **pick)["commit"] == "你好"
    for frame in [send(stream, "view"), send(stream, "select", **pick), send(stream, "key", key=268)]:
        assert not frame["handled"] and not frame["commit"]
    spelling(stream, "ni")
    send(stream, "privacy", level="secure")
    locked = send(stream, "key", key=110)
    assert not locked["handled"] and not locked["preedit"] and not locked["candidates"]
    send(stream, "privacy", level="private")
    assert not send(stream, "view")["composing"]


def desktop(stream):
    """Queries of a frontend that has no engine in its own process."""
    assert "error" not in second(stream, "hello", desktop=True)
    second(stream, "privacy", level="profile")
    for _ in range(2):
        probe = second(stream, "probe", key=110)
        assert probe["handled"] and not probe["preedit"] and not probe["commit"]
    assert probe["desktop"]["request"] in (0, 1) and probe["desktop"]["edit"] == 0
    assert not second(stream, "probe", key=258)["handled"]
    assert "error" in second(stream, "probe", key=2222)
    # Pasting is off by default. A long text must not end the connection.
    paste = second(stream, "clipboard", text="长" * 5000)
    assert not paste["handled"] and not paste["desktop"]["paste"]
    second(stream, "key", key=ord("E"), mods=3)
    second(stream, "anchor")
    for key in b"te":
        typed = second(stream, "key", key=key)
        assert typed["commit"] == chr(key)
    assert typed["desktop"]["edit"] == 1 and typed["desktop"]["prefix"] == "te"
    assert second(stream, "reset")["desktop"]["prefix"] == ""
    second(stream, "key", key=ord("E"), mods=3)
    second(stream, "privacy", level="private")


def contexts(stream, learning):
    hello = second(stream, "hello")
    assert hello["versions"] == [1, 2] and hello["learning"] == learning
    for bad in [dict(op="open", c=0), dict(op="close", c=0), dict(op="key", c=9, key=110),
                dict(op="context", before="x" * 257), dict(op="hello", path="x"),
                dict(op="key", key=2222)]:
        assert "error" in second(stream, **bad), bad
    for op in [dict(op="probe", key=110), dict(op="anchor"), dict(op="clipboard", text="x")]:
        assert "error" in second(stream, **op), op
    assert "desktop" not in second(stream, "view")
    assert "error" not in second(stream, "open", c=7)
    for key in b"ni":
        second(stream, "key", key=key)
    for key in b"hao":
        frame = second(stream, "key", c=7, key=key)
    assert frame["preedit"] == "hao" and second(stream, "view")["preedit"] == "ni"
    # Version 1 requests on the same connection use context 0.
    assert send(stream, "view")["preedit"] == "ni"
    # A private context accepts the hint and ignores it.
    assert not second(stream, "context", c=7, before="今天")["commit"]
    second(stream, "close", c=7)
    assert "error" in second(stream, "view", c=7)
    second(stream, "reset")


class Pipes:
    def __init__(self, child):
        self.write = child.stdin.write
        self.flush = child.stdin.flush
        self.readline = child.stdout.readline


def stdio(home, user):
    history = user / "selections-v1.tsv"
    with subprocess.Popen([APP, "stdio", "--data", DATA, "--allow-learning"],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        try:
            editor = Pipes(proc)
            assert send(editor, "view")["pageSize"] == 9
            replay(editor)
            assert "error" in send(editor, "invalid")
            contexts(editor, True)
            desktop(editor)
            for private in [True, False]:
                if not private:
                    assert send(editor, "privacy", level="profile")["handled"]
                view = spelling(editor, "jiagou")
                index = [c["text"] for c in view["candidates"]].index("加购")
                picked = send(editor, "select", revision=view["revision"], index=index)
                assert not history.exists() and picked["commit"] == "加购"
                rev = picked["revision"]
                assert not send(editor, "ack", revision=rev - 1)["handled"]
                assert send(editor, "ack", revision=rev)["handled"] != private
                assert not send(editor, "ack", revision=rev)["handled"]
            assert "pinyin\tjiagou\t加购\t1\t" in history.read_text(encoding="utf-8")
        finally:
            proc.stdin.close()
            proc.wait(timeout=5)
        assert not proc.returncode


def sockets(home, user, options):
    runtime = Path(os.environ["XDG_RUNTIME_DIR"])
    endpoint = runtime / "prelude/input-v1.sock"
    args = [APP, "serve", "--data", DATA]

    def refused(path):
        result = subprocess.run(args + ["--socket", str(path)], capture_output=True, timeout=12)
        assert result.returncode != 0

    def client(_):
        with connect(endpoint) as peer:
            replay(peer)

    # The service never replaces a file, follows a symlink or publishes
    # into a directory visible to other accounts.
    target = runtime / "reserved"
    target.write_text("safe")
    link = runtime / "alias"
    link.symlink_to(target)
    refused(target)
    refused(link)
    assert target.read_text() == "safe" and link.is_symlink()
    open_dir = runtime / "not-private"
    open_dir.mkdir()
    open_dir.chmod(0o755)
    refused(open_dir / "bad.sock")
    assert not (open_dir / "bad.sock").exists()

    endpoint.parent.mkdir(mode=0o700)
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as stale:
        stale.bind(str(endpoint))
        endpoint.chmod(0o600)
    if sys.platform == "linux":
        # Even a live socket with a saturated queue cannot freeze the
        # caller in connect(). The stale probe also leaves it untouched.
        jammed = home / "full.sock"
        with socket.socket(socket.AF_UNIX) as server, socket.socket(socket.AF_UNIX) as first:
            server.bind(str(jammed))
            jammed.chmod(0o600)
            server.listen(0)
            first.connect(str(jammed))
            result = subprocess.run([APP, "doctor", "--connect", "--socket", str(jammed)],
                                    capture_output=True, timeout=2)
            assert result.returncode != 0 and jammed.is_socket()
            refused(jammed)
            assert jammed.is_socket()
    proc = subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        for _ in range(600):
            assert proc.poll() is None
            try:
                with connect(endpoint) as test:
                    assert send(test, "view")["mode"] == "pinyin"
                break
            except (FileNotFoundError, ConnectionRefusedError):
                time.sleep(0.025)
        else:
            raise AssertionError("input host did not start")
        assert endpoint.stat().st_mode & 0o777 == 0o600
        refused(endpoint)
        with connect(endpoint) as first, connect(endpoint) as second:
            send(first, "privacy", level="secure")
            assert not send(first, "privacy", level="profile")["handled"]
            assert not send(first, "key", key=110)["handled"]
            send(first, "privacy", level="private")
            spelling(first, "ni")
            assert send(second, "view")["preedit"] == ""
            assert spelling(second, "hao")["preedit"] == "hao"
            assert spelling(first, "hao")["preedit"] == "nihao"
            assert send(first, "key", key=32)["commit"] == "你好"
            assert send(second, "view")["preedit"] == "hao"
            send(second, "reset")
            assert not send(second, "view")["candidates"]
            # An effective preference change needs no server restart.
            assert send(second, "view")["uiLanguage"] == 0
            options.update(pageSize=5, uiLanguage=1)
            tmp = home / "new.json"
            tmp.write_text(json.dumps(options))
            tmp.replace(user / "desktop-v1.json")
            changed = spelling(first, "nihao")
            assert len(changed["candidates"]) == 5 and changed["uiLanguage"] == 1
        with connect(endpoint) as peer:
            contexts(peer, False)
        with connect(endpoint) as peer:
            peer.write(b"x" * 4097)
            peer.flush()
            assert not peer.readline()
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            list(pool.map(client, range(8)))
        result = subprocess.run([APP, "stdio", "--connect"], input=b'{"v":1,"op":"view"}\n',
                                check=True, capture_output=True, timeout=10)
        assert json.loads(result.stdout)["pageSize"] == 5
        result = subprocess.run([APP, "doctor", "--connect"],
                                env={**os.environ, "PRELUDE_SOCKET": str(endpoint)},
                                check=True, capture_output=True, timeout=8)
        assert b"socket" in result.stdout
    finally:
        proc.terminate()
        out, err = proc.communicate(timeout=5)
        assert not out and not err, (out, err)
    assert proc.returncode == 0 and not endpoint.exists()


def idle(home):
    path = home / "idle.sock"
    proc = subprocess.Popen([APP, "serve", "--data", DATA, "--socket", str(path), "--idle-exit", "2"])
    try:
        while not path.exists():
            assert proc.poll() is None
            time.sleep(0.02)
        with connect(path) as peer:
            time.sleep(3)
            assert send(peer, "view")["mode"] == "pinyin"
        assert proc.wait(timeout=8) == 0 and not path.exists()
    finally:
        proc.kill()


def main():
    with tempfile.TemporaryDirectory(prefix="prelude-local-") as tmp:
        home = Path(tmp)
        os.environ.update(HOME=tmp, XDG_RUNTIME_DIR=tmp, XDG_CONFIG_HOME=str(home / "config"),
                          XDG_DATA_HOME=str(home / "data"), XDG_CONFIG_DIRS=str(home / "system"), LOCALAPPDATA=tmp)
        for name in ("DISPLAY", "WAYLAND_DISPLAY", "WAYLAND_SOCKET", "DBUS_SESSION_BUS_ADDRESS", "IBUS_ADDRESS", "PRELUDE_SOCKET"):
            os.environ.pop(name, None)
        user = home / "data/prelude"
        if sys.platform == "darwin":
            user = home / "Library/Application Support/Prelude"
        if os.name == "nt":
            user = home / "Prelude"
        user.mkdir(parents=True)
        options = dict(version=1, modes=["pinyin", "en", "wubi"], default="pinyin", learn=1)
        (user / "desktop-v1.json").write_text(json.dumps(options))
        stdio(home, user)
        if os.name == "posix":
            sockets(home, user, options)
            idle(home)
        print("Local input OK")


if __name__ == "__main__":
    main()
