#!/usr/bin/env python3
"""Exercise the installed hooks using private interactive shells, without a display."""
import fcntl
import os
from pathlib import Path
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


def prompt(command, env, expected):
    pid, master = pty.fork()
    if not pid:
        os.chdir(env["HOME"])
        os.execve(command[0], command, env)
    try:
        fcntl.ioctl(master, termios.TIOCSWINSZ, struct.pack("HHHH", 28, 100, 0, 0))
        flag = "1" if expected else env.get("PRELUDE_TUI", "")
        marker = f"ready-[{flag}]".encode()
        output = b""
        deadline = time.monotonic() + 6
        while marker not in output:
            assert time.monotonic() < deadline, (command, output[-300:])
            if not select.select([master], [], [], 0.15)[0]:
                continue
            part = os.read(master, 8192)
            output += part
            # Fish and Prelude both query the terminal's device attributes.
            if b"\x1b[0c" in part or b"\x1b[c" in part:
                os.write(master, b"\x1b[?1;2c")
        image = Path(f"/proc/{pid}/exe").readlink().name
        assert (image == "prelude-local") == expected, (command, image, output[-300:])
        assert output.count(b"\x1b[?1004$p") <= 1
        os.write(master, b"exit\r")
        deadline = time.monotonic() + 4
        while time.monotonic() < deadline:
            done, status = os.waitpid(pid, os.WNOHANG)
            if done:
                pid = None
                assert os.WIFEXITED(status), status
                return
            time.sleep(0.02)
        raise AssertionError("exiting the shell did not exit its wrapper")
    finally:
        os.close(master)
        if pid and not os.waitpid(pid, os.WNOHANG)[0]:
            os.kill(pid, signal.SIGHUP)
            os.waitpid(pid, 0)


def test(program, name, home):
    shell = shutil.which(name)
    assert shell, name
    env = dict(PATH=os.environ["PATH"], HOME=str(home), USER="tester", SHELL=shell,
               LANG="C.UTF-8", TERM="xterm-256color", XDG_RUNTIME_DIR=str(home),
               XDG_CONFIG_HOME=str(home / ".config"), XDG_DATA_HOME=str(home / "data"),
               XDG_CONFIG_DIRS=str(home / "system"))

    def manage(*args):
        return subprocess.check_output([program, "tui", *args], env=env, text=True, timeout=4)

    hook = manage("init", name)
    if name == "fish":
        rc = home / ".config/fish/config.fish"
        after = 'set -g fish_greeting ""\nfunction fish_prompt; echo -n "ready-[$PRELUDE_TUI] "; end\n'
        command = [shell, "-i"]
    else:
        rc = home / ("." + name + "rc")
        after = 'PS1="ready-[$PRELUDE_TUI] "\n'
        command = [shell, "--noprofile" if name == "bash" else "-d", "-i"]
    rc.parent.mkdir(parents=True, exist_ok=True)
    # A system hook and an older manual installation may both be present.
    rc.write_text(hook + "\n" + hook + "\n" + after)
    prompt(command, env, False)
    manage("enable")
    for extra in ({"SSH_CONNECTION": "example"}, {"TERM": "dumb"}, {"PRELUDE_NO_TUI": "1"},
                  {"PRELUDE_TUI": "1"}, {"PRELUDE_TUI": "1", "TMUX_PANE": "%2",
                                         "PRELUDE_TUI_TTY": "/dev/pts/outer"}):
        prompt(command, {**env, **extra}, False)
    prompt(command, {**env, "PRELUDE_TUI": "1", "PRELUDE_TUI_TTY": "/dev/pts/other"}, True)
    prompt(command, env, True)
    manage("disable")
    prompt(command, env, False)
    print(name, "automatic terminal integration OK")


if __name__ == "__main__":
    for shell_name in sys.argv[2:] or ["bash", "fish", "zsh"]:
        with tempfile.TemporaryDirectory(prefix="prelude-shell-") as tmp:
            test(Path(sys.argv[1]).resolve(), shell_name, Path(tmp))
