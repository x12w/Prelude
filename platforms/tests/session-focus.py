"""Session assertions and cleanup for wayland-test.sh's private KWin."""
from contextlib import ExitStack
import os
from pathlib import Path
import socket
import signal
import struct
import subprocess
import sys
import time
from input_client import wait_mode


def until(test, reason):
    for _ in range(130):
        if test():
            return
        time.sleep(.05)
    raise AssertionError(reason)


def main(stack):
    home = Path.home()
    runtime = Path(os.environ["XDG_RUNTIME_DIR"])
    assert runtime == home / "runtime" and home.name.startswith("prelude-kwin.")
    assert os.environ["WAYLAND_DISPLAY"] == "prelude-test"
    endpoint = runtime / "prelude/input-v1.sock"
    if sys.argv[1] == "--mode":
        return wait_mode(endpoint, sys.argv[2])
    if not (home / "handoff").is_file() and not (
            sys.argv[1] == "--cleanup" and os.environ.get("route") == "system"):
        raise RuntimeError("Expected a cold start in the private compositor")
    control = str(endpoint) + ".ctl"

    def pid(path):
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
            s.connect(str(path))
            return struct.unpack("3i", s.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))[0]

    # Only the host launched for this test can be cleaned up. Do not
    # signal a process based on its name or a stale pid file.
    if not endpoint.exists() and sys.argv[1] == "--cleanup":
        return
    worker = pid(endpoint)
    process = Path(f"/proc/{worker}")
    local = Path(os.environ["entry"]).parents[2] / "bin/prelude-local"
    args = (process / "cmdline").read_bytes().split(b"\0")
    if (not (process / "exe").samefile(local) or args[1] != b"serve"
            or args[-3:-1] != [b"--socket", bytes(endpoint)]):
        raise RuntimeError("Expected the private KWin test's input service")
    if sys.argv[1] == "--cleanup":
        os.kill(worker, signal.SIGTERM)
        until(lambda: not endpoint.exists(), "test worker did not stop")
        return
    assert not any(k.startswith(b"WAYLAND_SOCKET=") for k in (process / "environ").read_bytes().split(b"\0"))
    compositor = int(sys.argv[1])
    adapter = pid(control)

    def mode(expected):
        assert pid(endpoint) == worker and pid(control) == adapter
        os.kill(compositor, 0)
        wait_mode(endpoint, expected)

    def stop(app):
        if app.poll() is None:
            app.terminate()
            try:
                app.wait(timeout=3)
            except subprocess.TimeoutExpired:
                app.kill()
                app.wait()

    def open_window(app, args, path):
        log = home / (app + ".log")
        with log.open("wb") as out:
            proc = subprocess.Popen([app, *args], env=dict(os.environ, WAYLAND_DEBUG="client"), stderr=out)
        stack.callback(stop, proc)
        until(lambda: proc.poll() is None and path.is_file() and b".enter(" in log.read_bytes(),
              app + " window was not shown")
        until(lambda: any(b"wl_keyboard" in line and b".enter(" in line
                          for line in log.read_bytes().splitlines()), app + " was not focused")
        if os.environ["route"] == "session" and app != "foot":
            assert "libprelude-qt-client.so" in Path(f"/proc/{proc.pid}/maps").read_text()
        time.sleep(.25)
        return proc

    def terminal(app, options):
        path = home / app
        proc = open_window(app, [*options, "bash", "-ec", 'stty raw -echo; exec cat >"$1"', app, path], path)
        (home / (app + "-focused")).touch()
        return proc, path

    file = home / "document.txt"
    file.touch()
    open_window("kate", ["--block", "-n", "--startanon", file], file)
    mode("pinyin")
    (home / "ready").touch()  # Ctrl+Space in Kate
    mode("direct")
    konsole, result = terminal("konsole", ["--separate", "--workdir", home, "-e"])
    until(lambda: (home / "draft").exists(), "missing draft")
    mode("pinyin")  # Shift in Konsole after literal text, with ni pending
    assert result.read_bytes() == b"nihao ", result.read_bytes()
    foot, converted = terminal("foot", ["-T", "Prelude input test"])
    until(lambda: converted.read_bytes() == "你好".encode(), "native terminal conversion")
    mode("direct")  # Ctrl+Space in a native client
    assert result.read_bytes() == b"nihao ", result.read_bytes()
    stop(foot)
    stop(konsole)
    until(lambda: sum(b"wl_keyboard" in line and b".enter(" in line
                      for line in (home / "kate.log").read_bytes().splitlines()) >= 2, "Kate refocus")
    time.sleep(.25)
    (home / "kate-focused").touch()
    until(lambda: file.read_text().strip() == "abc", "literal text after returning to Kate")
    mode("direct")
    # The GUI stays in direct mode while Ctrl+] activates only the TUI.
    # Record the bytes seen inside its child PTY, not the outer terminal.
    path = home / "tui-input"
    open_window("konsole", ["--separate", "--workdir", home, "-e", local, "tui", "--connect",
                             "--private", "--style", "card", "--colors", "nord", "--",
                             "bash", "-ec", 'stty raw -echo; exec cat >"$1"', "tui-test", path], path)
    (home / "tui-focused").touch()
    until(lambda: (home / "tui-draft").exists(), "TUI draft")
    time.sleep(.25)
    assert not path.read_bytes(), path.read_bytes()
    if frame := os.environ.get("PRELUDE_TEST_TUI_FRAME"):
        subprocess.run(["spectacle", "-b", "-n", "-f", "-o", home / "terminal.png"], check=True, timeout=5)
        with open(frame, "xb") as output:
            output.write((home / "terminal.png").read_bytes())
    (home / "tui-confirm").touch()
    until(lambda: path.read_bytes() == "你好".encode(), "TUI confirmation")
    mode("direct")
    print("OK: Kate → Konsole → foot → Kate → TUI, cold login, one service and isolated drafts")


if __name__ == "__main__":
    with ExitStack() as stack:
        main(stack)
