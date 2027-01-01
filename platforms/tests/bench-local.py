#!/usr/bin/env python3
"""Compare the stdio and Unix socket transports with a fixed private workload."""
import argparse
import contextlib
import json
import math
import os
from pathlib import Path
import platform
import socket
import subprocess
import tempfile
import time


def frame(op, **args):
    return json.dumps(dict(v=1, op=op, **args), separators=(",", ":")).encode() + b"\n"


RESET = frame("reset")
VIEW = frame("view")
KEYS = [frame("key", key=key) for key in b"nihao"]
PICK = frame("key", key=32)


def transact(pair, message):
    # Include stream writes, the entire reply and client-side JSON decoding.
    out, reader = pair
    out.write(message)
    out.flush()
    data = json.loads(reader.readline(65536))
    assert data.get("v") == 1 and "error" not in data
    return data


def sample(pair, times):
    transact(pair, RESET)
    for message in (*KEYS, PICK):
        start = time.perf_counter_ns()
        response = transact(pair, message)
        elapsed = (time.perf_counter_ns() - start) / 1e6
        if times is not None:
            times["commit" if message == PICK else "key"].append(elapsed)
        assert response["handled"]
        if message == KEYS[-1]:
            assert response["candidates"][0]["text"] == "你好"
        assert response["commit"] == ("你好" if message == PICK else "")


def distribution(numbers):
    ordered = sorted(numbers)
    result = {"n": len(numbers)}
    for percent in [50, 95, 99]:
        result["p" + str(percent)] = round(ordered[math.ceil(percent * len(ordered) / 100) - 1], 4)
    return result


def pss_kib(pid):
    try:
        for line in Path(f"/proc/{pid}/smaps_rollup").read_text().splitlines():
            if line.startswith("Pss:"):
                return int(line.split()[1])
    except OSError:
        pass
    return None


def connect(stack, endpoint, process):
    end = time.monotonic() + 15
    while True:
        assert process.poll() is None, "service exited during startup"
        peer = socket.socket(socket.AF_UNIX)
        peer.settimeout(5)
        try:
            peer.connect(str(endpoint))
        except (FileNotFoundError, ConnectionRefusedError):
            peer.close()
            if time.monotonic() >= end:
                raise TimeoutError("service startup")
            time.sleep(.005)
            continue
        stack.enter_context(peer)
        stream = stack.enter_context(peer.makefile("rwb"))
        return stream, stream


def measure(mode, args, home):
    endpoint = home / "bench.sock"
    cmd = [args.app, mode, "--isolated"]
    if args.data:
        cmd.extend(["--data", args.data])
    if mode == "serve":
        cmd.extend(["--socket", endpoint])
    env = dict(os.environ, HOME=str(home), XDG_RUNTIME_DIR=str(home))
    for name in ("PRELUDE_SOCKET", "DISPLAY", "WAYLAND_DISPLAY", "WAYLAND_SOCKET",
                 "DBUS_SESSION_BUS_ADDRESS", "IBUS_ADDRESS"):
        env.pop(name, None)
    started = time.perf_counter()
    times = {"key": [], "commit": []}
    with subprocess.Popen(cmd, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        try:
            with contextlib.ExitStack() as stack:
                pair = (proc.stdin, proc.stdout) if mode == "stdio" else connect(stack, endpoint, proc)
                assert transact(pair, VIEW)["mode"] == "pinyin"
                startup = round(1000 * (time.perf_counter() - started), 2)
                for _ in range(10):
                    sample(pair, None)
                for _ in range(args.iterations):
                    sample(pair, times)
                pss = {"1": pss_kib(proc.pid)}
                if mode == "serve":
                    for _ in range(3):
                        sample(connect(stack, endpoint, proc), None)
                    pss["4"] = pss_kib(proc.pid)
        finally:
            proc.stdin.close()
            if mode == "serve":
                proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                raise
        assert proc.returncode == 0
    return {"startupMs": startup, "hostPssKiB": pss,
            "roundTripMs": {k: distribution(v) for k, v in times.items()}}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("app", type=Path)
    parser.add_argument("--data", type=Path)
    parser.add_argument("--iterations", type=int, default=200)
    args = parser.parse_args()
    args.app = args.app.resolve(strict=True)
    if args.iterations < 1:
        parser.error("iterations must be positive")
    modes = ("stdio", "serve") if os.name == "posix" else ("stdio",)
    result = {"platform": platform.system(), "arch": platform.machine(), "spelling": "nihao"}
    with tempfile.TemporaryDirectory(prefix="prelude-perf.") as tmp:
        for mode in modes:
            result[mode] = measure(mode, args, Path(tmp))
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
