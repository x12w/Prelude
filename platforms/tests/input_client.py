"""Helpers for tests of the local input wire protocol."""
import json
import socket
import time


def send(stream, op, **args):
    stream.write(json.dumps(dict(v=1, op=op, **args)).encode() + b"\n")
    stream.flush()
    line = stream.readline()
    assert line and len(line) <= 65536
    frame = json.loads(line)
    assert frame.get("v") == 1
    return frame


def spelling(stream, text):
    for key in text:
        frame = send(stream, "key", key=ord(key))
        assert frame["handled"] and frame["commit"] == ""
    return frame


def connect(endpoint):
    peer = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    peer.settimeout(12)
    try:
        peer.connect(str(endpoint))
        return peer.makefile("rwb")
    finally:
        peer.close()


def second(stream, op, c=0, **args):
    """Version 2: replies carry the request's id and context."""
    second.count += 1
    stream.write(json.dumps(dict(v=2, id=second.count, c=c, op=op, **args)).encode() + b"\n")
    stream.flush()
    frame = json.loads(stream.readline())
    assert frame["v"] == 2
    if "error" not in frame:
        assert frame["id"] == second.count and frame.get("c", c) == c
    return frame


second.count = 0


def wait_mode(endpoint, expected):
    """Observe the shared seat without sending keys or joining an editor."""
    with connect(endpoint) as stream:
        end = time.monotonic() + 4
        while True:
            actual = second(stream, "seat")["mode"]
            if actual == expected:
                return
            if time.monotonic() >= end:
                raise AssertionError(f"Expected seat mode {expected}, observed {actual}")
            time.sleep(.025)
