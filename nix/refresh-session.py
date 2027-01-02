"""Reconcile one graphical user session with an activated NixOS generation."""

import json
import os
from pathlib import Path
import re
import signal
import socket
import struct
import subprocess
import sys
import time
from typing import NamedTuple

STORE = r"/nix/store/[0-9a-z]{32}-prelude-(?:input-method|with-addons)-[^/]+"
PLUGINS = re.compile(
    rf"(?:{STORE}|/run/current-system/sw)/lib/prelude/(?:qt[56]|gtk-4\.0|immodules\.cache)"
    rf"|{STORE}/lib/qt-[56]/plugins"
)
MODULES = {
    "QT_IM_MODULE": ("prelude-local", "fcitx"),
    "QT_IM_MODULES": ("prelude-local;wayland", "prelude;fcitx"),
    "GTK_IM_MODULE": ("prelude-local", "fcitx"),
    "SDL_IM_MODULE": ("fcitx",),
    "XMODIFIERS": ("@im=prelude", "@im=fcitx"),
}
COMPAT = ".prelude-service-wrapped"
LOCAL, WAYLAND_V1 = 1, 2  # platforms/linux/global/host.h


def environment_changes(config, current):
    """Preserve custom module choices and unrelated plugin search paths."""
    wanted = dict(config["variables"])
    if not wanted.get("QT_IM_MODULES"):
        wanted["QT_IM_MODULES"] = {
            "prelude-local": "prelude-local;wayland",
            "fcitx": "prelude;fcitx",
        }.get(wanted.get("QT_IM_MODULE"), "")
    changes = {}
    for key, value in wanted.items():
        old = current.get(key, "")
        if old and old not in MODULES.get(key, ()) and not PLUGINS.fullmatch(old):
            continue
        parent = {"QT_IM_MODULES": "QT_IM_MODULE", "GTK_IM_MODULE_FILE": "GTK_IM_MODULE"}.get(key)
        if parent and current.get(parent) and current[parent] not in MODULES[parent]:
            continue
        if old != value:
            changes[key] = value
    for key, paths in (("QT_PLUGIN_PATH", config["qt"]), ("GTK_PATH", config["gtk"])):
        old = current.get(key, "")
        other = [p for p in old.split(":") if p and p not in paths and not PLUGINS.fullmatch(p)]
        value = ":".join(paths + other)
        if old != value:
            changes[key] = value
    return changes


def run(*command, optional=False, timeout=3):
    result = subprocess.run(command, capture_output=True, text=True, timeout=timeout)
    if result.returncode:
        if optional:
            return ""
        raise RuntimeError(f"{Path(command[0]).name} failed ({result.returncode}): {result.stderr.strip()}")
    return result.stdout.strip()


def refresh_environment(config):
    changes = environment_changes(config, os.environ)
    if changes:
        # D-Bus activation accepts empty values but cannot delete keys. Unset
        # obsolete values in systemd as well, so e.g. native GTK gets no IM hint.
        run("dbus-update-activation-environment", "--systemd",
            *(f"{key}={value}" for key, value in changes.items()))
        removed = [key for key, value in changes.items() if not value]
        if removed:
            run("systemctl", "--user", "unset-environment", *removed)
        print("Updated session environment:", ", ".join(sorted(changes)))


def bus_pid(name):
    output = run("busctl", "--user", "--timeout=2s", "call", "org.freedesktop.DBus",
                 "/org/freedesktop/DBus", "org.freedesktop.DBus", "GetConnectionUnixProcessID",
                 "s", name, optional=True)
    return int(output[2:]) if output.startswith("u ") else None


class Process(NamedTuple):
    pid: int
    exe: Path
    parent: int

    def args(self):
        return (Path("/proc") / str(self.pid) / "cmdline").read_bytes().split(b"\0")[1:-1]


class Adapter(NamedTuple):
    owner: Process
    routes: int
    managed: bool

    def matches(self, target, kwin):
        if self.owner.exe != target or self.managed != bool(kwin):
            return False
        return not kwin or (self.owner.parent == kwin and bool(self.routes & WAYLAND_V1))


def runtime_path(exe, name):
    # Recognise the previous layout while upgrading an already running
    # session. New daemons are launched only from the private directory.
    return exe.name == name and re.fullmatch(STORE + r"/(?:bin|libexec)", str(exe.parent)) is not None


def process(pid, name):
    if not pid:
        return None
    proc = Path("/proc") / str(pid)
    try:
        exe = (proc / "exe").readlink()
        if proc.stat().st_uid != os.getuid() or not runtime_path(exe, name):
            return None
        ppid = int(re.search(r"^PPid:\s+(\d+)", (proc / "status").read_text(), re.M)[1])
        return Process(pid, exe, ppid)
    except FileNotFoundError:
        return None


def peer(path, control=False):
    """Identify a listening process, never by a process name or a pid file."""
    try:
        with socket.socket(socket.AF_UNIX) as client:
            client.settimeout(.4)
            client.connect(str(path))
            pid, uid, _ = struct.unpack("3i", client.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
            if uid != os.getuid():
                raise RuntimeError("Unexpected Prelude socket owner")
            owner = process(pid, "prelude-global" if control else "prelude-local")
            if not owner:
                raise RuntimeError("Leaving an unrecognized socket owner alone")
            if control:
                # A timed socket may return a partial frame even with MSG_WAITALL.
                with client.makefile("rb") as stream:
                    hello = stream.read(5)
                if len(hello) != 5 or hello[:3] != b"PG\x01":
                    raise RuntimeError("Unexpected session protocol")
                return Adapter(owner, hello[3], bool(hello[4]))
            return owner
    except (FileNotFoundError, ConnectionRefusedError, ConnectionResetError):
        return None


def wait_for(ready, message, seconds=9, *, missing_ok=False):
    # The adapter binds its control socket before joining the seat and
    # connecting to KWin. A probe timeout is not evidence of an absent
    # adapter. Retry the probe, never the operation that started it.
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            state = ready()
        except (TimeoutError, BlockingIOError):
            pass
        else:
            if state or (missing_ok and state is None):
                return state
        time.sleep(min(.08, max(0, end - time.monotonic())))
    raise RuntimeError(message)


def replace_worker(owner, path, engine):
    # Only the auto-launched, per-user host. A private socket, custom --data,
    # manually started server, or reused PID must never be stopped.
    fd = os.pidfd_open(owner.pid)
    try:
        args = ["serve", "--allow-learning", "--idle-exit", "1800", "--socket", str(path)]
        info = path.lstat()
        if (owner.args() != list(map(os.fsencode, args)) or os.getsid(owner.pid) != owner.pid
                or peer(path) != owner):
            print("Leaving a manually managed input host alone")
            return False
        # The new process binds privately after loading its models. It
        # replaces only the endpoint we just inspected, in one rename.
        start_service(engine, *args, handover=f"{info.st_dev}:{info.st_ino}")
        wait_for(lambda: (p := peer(path)) and p.exe == engine,
                 "The replacement engine did not start; kept the original process")
        run(engine, "doctor", "--connect", "--socket", str(path))
        if process(owner.pid, "prelude-local") == owner:
            signal.pidfd_send_signal(fd, signal.SIGTERM)
        print("Updated resident input host:", engine)
        return True
    finally:
        os.close(fd)


def start_service(command, *args, bridge=False, handover=None):
    options = ["--property=PartOf=graphical-session.target", "--property=TimeoutStopSec=3s",
               "--property=UnsetEnvironment=WAYLAND_SOCKET", "--property=UMask=0077"]
    if bridge:
        options.extend(["--unit=prelude-transition-compat", "--setenv=QT_IM_MODULE=compose",
                        "--setenv=QT_IM_MODULES=compose", "--setenv=GTK_IM_MODULE=gtk-im-context-simple",
                        "--setenv=XMODIFIERS=@im=none"])
    if handover:
        options.append(f"--setenv=PRELUDE_HANDOVER_FROM={handover}")
    run("systemd-run", "--user", "--quiet", "--collect", *options, "--", command, *args)


def notify_kwin():
    # KWin watches KConfig notifications for this key. Do not set InputMethod
    # to an empty value, toggle the virtual keyboard or restart the compositor.
    key = b"InputMethod"
    run("busctl", "--user", "emit", "/kwinrc", "org.kde.kconfig.notify", "ConfigChanged",
        "a{saay}", "1", "Wayland", "1", str(len(key)), *map(str, key))


def compatibility_service():
    pid = bus_pid("org.wenxian.Prelude.Service")
    if pid and pid == bus_pid("org.fcitx.Fcitx5"):
        return process(pid, COMPAT)
    return None


def refresh_compat(bindir, kwin, compat):
    # A Nix wrapper is the desktop entry; the unwrapped binary owns D-Bus.
    command = bindir / "prelude-service"
    target = command.resolve().with_name(COMPAT)
    if kwin and compat and compat.parent != kwin:
        bridge = "prelude-transition-compat.service"
        pid = run("systemctl", "--user", "show", "-p", "MainPID", "--value", bridge, optional=True)
        if pid != str(compat.pid):
            print("Keeping an externally managed compatibility service")
            return
        run("systemctl", "--user", "stop", bridge)
        compat = None
    if compat and compat.exe == target:
        return
    if kwin:
        if not compat and bus_pid("org.fcitx.Fcitx5"):
            print("Keeping another input framework")
            return
        notify_kwin()
    elif compat:
        # Ask the verified Prelude instance to stop normally so Fcitx can
        # save its profile. Never send an Exit to a shared D-Bus name.
        fd = os.pidfd_open(compat.pid)
        try:
            if compatibility_service() != compat or compat.args():
                return
            signal.pidfd_send_signal(fd, signal.SIGTERM)
        finally:
            os.close(fd)
        wait_for(lambda: not bus_pid("org.fcitx.Fcitx5"), "The previous toolkit service is still busy", 4)
        start_service(command)
    else:
        return
    wait_for(lambda: (p := compatibility_service()) and p.exe == target and (not kwin or p.parent == kwin),
             "The selected compatibility service did not become ready")


def refresh(config):
    env = os.environ
    if not (env.get("DISPLAY") or env.get("WAYLAND_DISPLAY")) or not env.get("XDG_RUNTIME_DIR"):
        return
    if "PRELUDE_SOCKET" in env:
        print("Skipping a private Prelude session")
        return
    package = Path(config["package"])
    bindir = package / "libexec"
    path = Path(env["XDG_RUNTIME_DIR"]) / "prelude/input-v1.sock"
    control = path.with_name(path.name + ".ctl")
    kwin = (config["waylandFrontend"] and env.get("WAYLAND_DISPLAY") and bus_pid("org.kde.KWin"))
    if kwin:
        selected = run("kreadconfig6", "--file", "kwinrc", "--group", "Wayland", "--key", "InputMethod")
        entry = package / "share/applications" / config["serviceEntry"]
        if not selected or Path(selected).resolve() != entry.resolve():
            print("Keeping the user's KWin keyboard selection")
            return

    refresh_environment(config)
    compat = compatibility_service()
    if config["backend"] == "compat":
        refresh_compat(bindir, kwin, compat)
        return

    target = (bindir / "prelude-global").resolve()
    engine = (bindir / "prelude-local").resolve()

    def ready():
        state = peer(control, True)
        return state and state.matches(target, kwin) and state.routes & LOCAL

    adapter = wait_for(lambda: peer(control, True),
                       "The existing Prelude display adapter did not respond", missing_ok=True)
    if not adapter and not kwin:
        # Respect a stopped standalone service.
        return
    if adapter and ((adapter.managed and adapter.owner.parent != kwin)
                    or (not adapter.managed and adapter.owner.args() not in ([], [b"--auto"]))):
        print("Leaving a differently managed Prelude session alone")
        return
    worker = wait_for(lambda: peer(path), "The existing Prelude input host did not respond", missing_ok=True)
    if worker and worker.exe != engine:
        if not replace_worker(worker, path, engine):
            return
    if not adapter or not adapter.matches(target, kwin):
        if not worker:
            run(engine, "doctor", "--isolated", timeout=10)
        if kwin:
            notify_kwin()
        else:
            run(target, "--stop")
            start_service(target)
        wait_for(ready, "The selected Prelude display adapter did not become ready")
        print("Updated display adapter:", target)

    # Already open Qt/GTK clients cannot unload Fcitx. When moving from our
    # own KWin compat runtime, keep its D-Bus interface until logout only.
    if (kwin and compat and compat.parent == kwin and not bus_pid("org.fcitx.Fcitx5")
            and not bus_pid("org.wenxian.Prelude.Service")):
        start_service(compat.exe.with_name("prelude-service"), bridge=True)
        wait_for(compatibility_service, "The previous toolkit bridge did not start", 4)
        print("Retained the previous toolkit bridge until logout")

    wait_for(lambda: ready() and (p := peer(path)) and p.exe == engine,
             "Prelude did not reconnect to the activated input host")
    print("Prelude input session is current")


if __name__ == "__main__":
    try:
        refresh(json.loads(Path(sys.argv[1]).read_text()))
    except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
        sys.exit(f"Prelude: {error}")
