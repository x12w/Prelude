#!/usr/bin/env python3
"""Exercise an installed independent session in a private desktop.

Run once per client. X11 uses xterm under Xvfb. Wayland uses headless Sway
or a nested Shell in Xvfb. No commands are sent to an existing user display.
"""
import argparse
import contextlib
import json
import os
from pathlib import Path
import re
import runpy
import shutil
import subprocess as sp
import sys
import tempfile
import time

from input_client import wait_mode

HERE = Path(__file__).resolve().parent
SOCKET = "prelude-test"
VERTICAL = '{"style":"mechanical","accent":"bamboo","vertical":true,"fontSize":22}'


def scale_steps(args):
    if args.desktop == "x11":
        return 1.5, 1
    return [s for s in (1.75, 2, 1, 1.5, 1.25) if s != args.scale] + [args.scale]


def wait_for(test, child, what):
    end = time.monotonic() + 15
    while time.monotonic() < end:
        if child.poll() is not None:
            raise AssertionError(f"{child.args[0]} exited before {what}")
        if result := test():
            return result
        time.sleep(.06)
    raise AssertionError(f"Timeout waiting for {what}")


def stop(child):
    if child.poll() is None:
        child.terminate()
        try:
            child.wait(6)
        except sp.TimeoutExpired:
            child.kill()
            child.wait()


def isolated(args):
    # Sanitize before starting even the session bus and virtual display.
    with tempfile.TemporaryDirectory(prefix=f"prelude-{args.desktop}.") as tmp:
        home = Path(tmp)
        env = os.environ.copy()
        for name in ("DISPLAY WAYLAND_DISPLAY WAYLAND_SOCKET XAUTHORITY XMODIFIERS GTK_IM_MODULE GTK_IM_MODULE_FILE "
                     "GTK_PATH QT_IM_MODULE QT_IM_MODULES QT_QPA_PLATFORM QT_QPA_PLATFORMTHEME GDK_BACKEND PRELUDE_SOCKET PRELUDE_AUTO_LOGIN "
                     "SWAYSOCK I3SOCK XDG_SESSION_ID XDG_SEAT XDG_VTNR DBUS_SESSION_BUS_ADDRESS DBUS_SYSTEM_BUS_ADDRESS "
                     "DBUS_STARTER_ADDRESS DBUS_STARTER_BUS_TYPE SESSION_MANAGER IBUS_ADDRESS PIPEWIRE_REMOTE "
                     "PIPEWIRE_RUNTIME_DIR XDG_ACTIVATION_TOKEN DESKTOP_STARTUP_ID").split():
            env.pop(name, None)
        runtime = home / "runtime"
        runtime.mkdir(mode=0o700)
        env.update(HOME=tmp, TMPDIR=tmp, XDG_RUNTIME_DIR=str(runtime), XDG_CACHE_HOME=tmp + "/cache",
                   XDG_CONFIG_HOME=tmp + "/config", XDG_CONFIG_DIRS=tmp + "/sys", XDG_DATA_HOME=tmp + "/data",
                   XDG_STATE_HOME=tmp + "/state", XDG_SESSION_TYPE="x11" if args.desktop == "x11" else "wayland",
                   XDG_CURRENT_DESKTOP="GNOME" if args.desktop == "gnome" else args.desktop,
                   GSETTINGS_BACKEND="keyfile", LIBGL_ALWAYS_SOFTWARE="1", GSK_RENDERER="cairo", GTK_A11Y="none",
                   LC_ALL="C.UTF-8", XKB_DEFAULT_LAYOUT="us", PATH=str(args.prefix / "bin") + ":" + env["PATH"])
        command = [sys.executable, "-B", str(Path(__file__).resolve()), *sys.argv[1:], "--home", tmp]
        if args.desktop != "x11":
            command = ["dbus-run-session", "--", *command]
        if args.desktop != "sway":
            command = ["xvfb-run", "-a", "-s", "-screen 0 1470x1080x24 -nolisten tcp", *command]
        try:
            sp.run(command, env=env, check=True)
        except sp.CalledProcessError:
            for log in home.glob("*.log"):
                contents = log.read_text(errors="replace")
                print(log.name, contents[-900:], file=sys.stderr)
                if log.name == "client.log":
                    print(*[line for line in contents.splitlines() if "err:" in line][-3:], file=sys.stderr)
            raise
        scenes = ["activate", "shift", "candidates", "vertical"]
        if args.rescale:
            scenes.extend(f"scale-{s:g}" for s in scale_steps(args))
        for scene in scenes:
            shutil.copyfile(home / f"{scene}.png", args.output / f"{scene}.png")


class Mutter:
    """Use a virtual keyboard only on the nested compositor we started."""
    def __init__(self, stack, shell):
        from gi.repository import Gio, GLib
        bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)

        def call(dest, path, interface, op, sig=None, *values):
            args = GLib.Variant(sig, values) if sig else None
            return bus.call_sync(dest, path, interface, op, args, None,
                                 Gio.DBusCallFlags.NO_AUTO_START, 4000, None).unpack()

        dbus, path, remote = "org.freedesktop.DBus", "/org/freedesktop/DBus", "org.gnome.Mutter.RemoteDesktop"
        wait_for(lambda: call(dbus, path, dbus, "NameHasOwner", "(s)", remote)[0], shell, "Mutter")
        owner = call(dbus, path, dbus, "GetNameOwner", "(s)", remote)[0]
        assert call(dbus, path, dbus, "GetConnectionUnixProcessID", "(s)", owner)[0] == shell.pid
        session = call(owner, "/org/gnome/Mutter/RemoteDesktop", remote, "CreateSession")[0]
        self.call = lambda *args: call(owner, session, remote + ".Session", *args)
        self.call("Start")
        stack.callback(self.call, "Stop")

    def stroke(self, key, ctrl=False):
        # Fixed test input only. Codes are Linux KEY_* values.
        for code, down in ([(29, True)] if ctrl else []) + [(key, True), (key, False)] + ([(29, False)] if ctrl else []):
            self.call("NotifyKeyboardKeycode", "(ub)", code, down)
            time.sleep(.03)
        time.sleep(.05)


def exercise(args, stack):
    home = args.home
    runtime = home / "runtime"
    if (home != Path.home() or not home.name.startswith(f"prelude-{args.desktop}.") or
            str(runtime) != os.environ["XDG_RUNTIME_DIR"] or os.getenv("WAYLAND_DISPLAY")):
        raise RuntimeError("Expected a fresh private test session")
    x11, sway = args.desktop == "x11", args.desktop == "sway"
    outer = os.environ.get("DISPLAY", "")
    if not sway and (not re.fullmatch(r":\d+", outer) or home not in Path(os.environ["XAUTHORITY"]).parents or not Path(os.environ["XAUTHORITY"]).is_file()):
        raise RuntimeError("Expected Xvfb")
    if not x11:
        os.environ["DBUS_SYSTEM_BUS_ADDRESS"] = os.environ["DBUS_SESSION_BUS_ADDRESS"]

    def start(name, *command, **extra):
        with (home / (name + ".log")).open("wb") as out:
            child = sp.Popen(command, env=dict(os.environ, **extra), stdout=out, stderr=out)
        stack.callback(stop, child)
        return child

    config = home / "config/prelude/desktop.json"
    profile = home / "data/prelude/desktop-v1.json"
    for file in (config, profile):
        file.parent.mkdir(parents=True)
    config.write_text('{"style":"clear","accent":"indigo","theme":1,"fontSize":13,"reduceTransparency":true}')
    profile.write_text('{"version":1,"modes":["pinyin","en","wubi"],"default":"pinyin","panelPreedit":1}')
    service = start("engine", "prelude", "serve")
    wait_for((runtime / "prelude/input-v1.sock").is_socket, service, "input service")

    if sway:
        conf = home / "sway.conf"
        # Keep the logical desktop fixed while changing its physical pixels.
        width, height = int(1360 * args.scale), int(900 * args.scale)
        conf.write_text(f"output * mode {width}x{height} scale {args.scale:g}\n"
                        "xwayland disable\nfocus_follows_mouse no\n")
        shell = start("sway", "sway", "-c", conf, WLR_BACKENDS="headless", WLR_RENDERER="pixman",
                      WLR_LIBINPUT_NO_DEVICES="1", WLR_HEADLESS_OUTPUTS="1")
        socket = wait_for(lambda: next((p for p in runtime.glob("wayland-*") if p.is_socket()), None),
                          shell, "headless socket")
        (runtime / SOCKET).symlink_to(socket)
        os.environ["WAYLAND_DISPLAY"] = SOCKET
        keys = start("keys", args.build / "linux/global/prelude-sway-keys")
        wait_for((home / "keyboard").exists, keys, "test keyboard")
    elif not x11:
        # The nested Shell can put its startup (no display manager)
        # notification over a tall panel. Limit this to the private keyfile.
        assert os.environ["GSETTINGS_BACKEND"] == "keyfile" and Path(os.environ["XDG_CONFIG_HOME"]) == home / "config"
        sp.run(["gsettings", "set", "org.gnome.desktop.notifications", "show-banners", "false"], check=True)
        if not args.toolkit:
            uuid = "prelude@wenxian.org"
            if args.prefix != Path("/usr"):
                shutil.copytree(args.prefix / "share/gnome-shell/extensions" / uuid,
                                home / "data/gnome-shell/extensions" / uuid)
            enabled = "[]" if args.gnome_login else f"['{uuid}']"
            sp.run(["gsettings", "set", "org.gnome.shell", "enabled-extensions", enabled], check=True)
            sp.run(["gsettings", "set", "org.gnome.shell", "disable-user-extensions", "false"], check=True)
        os.environ["PIPEWIRE_RUNTIME_DIR"] = str(runtime)
        start("pipewire", "pipewire")
        flags = sp.check_output(["gnome-shell", "--help"])
        backend = "--devkit" if b"--devkit" in flags else "--nested"
        if backend == "--devkit":
            start("wireplumber", "wireplumber", "--profile=policy")
        shell = start("shell", "gnome-shell", backend, "--wayland", "--no-x11",
                      "--wayland-display=" + SOCKET, GDK_BACKEND="x11")
        del os.environ["DISPLAY"]
        os.environ["WAYLAND_DISPLAY"] = SOCKET
        wait_for((runtime / SOCKET).is_socket, shell, "nested display")
        keys = Mutter(stack, shell)
    elif args.system_login:
        # Exercise the installed Debian login hook, including its automatic
        # conflict checks, before starting the XDG session entry.
        sysconf = Path("/etc") if args.prefix == Path("/usr") else args.prefix / "etc"
        hook = sysconf / "X11/Xsession.d/85prelude"
        data = sp.check_output(["sh", "-ec", '. "$1"; env -0', "Xsession", hook])
        login = dict(pair.split(b"=", 1) for pair in data.split(b"\0") if pair)
        assert login[b"PRELUDE_AUTO_LOGIN"] == os.fsencode(args.prefix / "libexec/prelude-session")
        assert login[b"XMODIFIERS"] == b"@im=prelude"
        os.environb.update(login)
    else:
        os.environ["XMODIFIERS"] = "@im=prelude"

    def available():
        status = sp.run(["prelude", "status", "--json"], capture_output=True)
        if status.returncode:
            return False
        state = json.loads(status.stdout)
        if x11:
            return state["xim"]
        if sway:
            return state["wayland"] == "input-method-v2"
        return state["toolkit"] if args.toolkit else state["shell"]

    adapter = start("adapter", args.prefix / "libexec/prelude-session", "--login" if args.system_login else "--start")
    if args.gnome_login:
        # Use the real extension manager in this private nested Shell.
        def listed(flag):
            result = sp.run(["gnome-extensions", "list", flag], capture_output=True, text=True, timeout=6)
            return result.returncode == 0 and uuid in result.stdout.splitlines()

        wait_for(lambda: listed("--disabled"), shell, "disabled Prelude extension")
        assert not available()
        sp.run(["prelude", "service", "enable", "--gnome"], check=True)
        assert listed("--active")
        assert (home / "config/prelude/session-gnome").exists()
        assert (home / "config/environment.d/85-prelude.conf").resolve(strict=True).name == "wayland.conf"
    wait_for(available, adapter, "display adapter")
    if not x11:
        os.environ.update(QT_QPA_PLATFORM="wayland", GDK_BACKEND="wayland")
        if not sway:
            time.sleep(1)
            keys.stroke(1)  # leave the overview before starting any editor
            time.sleep(1)

    result = home / "result"
    title = f"prelude-test-{os.getpid()}"
    if args.client in ("foot", "xterm"):
        cmd = ["foot", "-T", title] if not x11 else ["xterm", "-u8", "-fa", "monospace", "-T", title, "-e"]
        cmd += ["bash", "-ec", 'stty raw -echo; exec cat >"$HOME/result"']
    elif args.client == "qt":
        cmd = [args.build / "linux/desktop/prelude-qt-test", result]
    else:
        cmd = [sys.executable, "-B", HERE / "gtk-client.py", args.client[-1]]
    if args.flatpak:
        # Migrate a private GTK login before entering the sandbox. The
        # live process keeps its old environment until the next login.
        profile = home / "config/plasma-workspace/env/85-prelude.sh"
        settings = args.prefix / "bin/prelude"
        if settings.is_file() and args.client == "gtk3" and not args.gnome_login:
            sp.run(["prelude", "service", "enable", "--direct"], check=True)
            old = profile.resolve(strict=True)
            assert old.name == "env.sh"

            def can_switch(script, current, saved):
                data = sp.check_output(["sh", "-ec", '. "$1"; exec "$2" status --input', "check", script, settings],
                                       env=dict(os.environ, QT_QPA_PLATFORM="offscreen"))
                status = json.loads(data)
                assert status["privateGtk"] == current and status["gtkProfile"] == saved, status
                return status["canUseNativeGtk"]

            assert can_switch(old, True, "direct")
            sp.run(["prelude", "service", "enable", "--wayland"], check=True)
            assert not can_switch(old, True, "wayland")
            assert not can_switch(profile, False, "wayland")
        sp.run(["prelude", "service", "enable"], check=True)
        assert profile.resolve(strict=True).name == "wayland.sh"
        widget = (args.qt_client or cmd[0]) if args.client == "qt" else args.client
        cmd = ["sh", "-ec", '. "$1"; shift; exec "$@"', "test",
               profile, "bash", HERE / "flatpak-client.sh",
               widget, HERE / "gtk-client.py"]
    elif args.toolkit:
        # Load only this installation's generated login exports.
        cmd = ["sh", "-ec", '. "$1"; shift; exec "$@"', "test", args.prefix / "share/prelude/session/env.sh", *cmd]
    client = start("client", *cmd, WAYLAND_DEBUG="client")
    wait_for(result.exists, client, "test editor")
    if x11:
        window = sp.check_output(["xdotool", "search", "--onlyvisible", "--name", "^" + title + "$"]).strip()
        if not window.isdigit():
            raise RuntimeError("No unique test window")
        sp.run(["xdotool", "windowfocus", "--sync", window], check=True)
        assert sp.check_output(["xdotool", "getwindowfocus"]).strip() == window
    else:
        wait_for(lambda: re.search(rb"wl_keyboard[@#]\d+\.enter\(", (home / "client.log").read_bytes()),
                 client, "keyboard focus")
        if args.flatpak:
            wait_for(lambda: re.search(rb"zwp_text_input_v[23][@#]\d+\.enable\(", (home / "client.log").read_bytes()),
                     client, "sandbox text input")
            assert "Prelude isolated client" in (home / "client.log").read_text(errors="replace")
        if args.toolkit:
            module = "libprelude-qt-client.so" if args.client == "qt" else "im-prelude.so"
            assert module in Path(f"/proc/{client.pid}/maps").read_text()
    time.sleep(.6)

    def shot(name):
        time.sleep(.22)
        path = home / (name + ".png")
        if sway:
            sp.run(["grim", path], check=True)
        else:
            image = sp.check_output(["xwd", "-display", outer, "-root", "-silent"])
            sp.run(["magick", "xwd:-", "-strip", path], input=image, check=True)

    def vertical():
        shot("candidates")
        if sway and args.scale % 1 and args.toolkit and args.client == "gtk3":
            # A registry binding alone does not prove that wlroots mapped
            # the subsurface or that the selected scale was actually used.
            trace = (home / "client.log").read_text(errors="replace")
            assert f".preferred_scale({round(args.scale * 120)})" in trace
            assert re.search(r"wp_viewport[@#]\d+\.set_destination\(", trace)
        if args.rescale and sway:
            # Only the socket of our own headless compositor. Keep the same
            # logical output area so all nine choices can stay on screen.
            ipc = runtime / f"sway-ipc.{os.getuid()}.{shell.pid}.sock"
            if not ipc.is_socket():
                raise AssertionError(f"Missing headless Sway socket {ipc}")
            for scale in scale_steps(args):
                mode = f"{int(1360 * scale)}x{int(900 * scale)}"
                command = f"output HEADLESS-1 mode {mode} scale {scale:g}"
                changed = sp.check_output(["swaymsg", "-r", "-s", ipc, command], timeout=3)
                reply = json.loads(changed)
                assert reply and all(item["success"] for item in reply), changed
                time.sleep(.2)
                shot(f"scale-{scale:g}")
        elif args.rescale:
            # Only the private Xvfb server. Keep the caret and framebuffer
            # fixed so the panel must react to RESOURCE_MANAGER itself.
            for scale in scale_steps(args):
                sp.run(["xrdb", "-nocpp", "-merge"], input=f"Xft.dpi: {96 * scale:g}\n", text=True, check=True)
                shot(f"scale-{scale:g}")
        pending = config.with_suffix(".new")
        pending.write_text(VERTICAL)
        pending.replace(config)
        time.sleep(.24)
        shot("vertical")

    if sway:
        if args.client != "foot":
            (home / "wait-focus").touch()
        for marker in ("local", "capture", "ready"):
            (home / marker).touch()
        for i in range(1, 5):
            wait_for((home / f"stroke-{i}").exists, keys, "switch")
            wait_mode(runtime / "prelude/input-v1.sock", "direct" if i % 2 else "pinyin")
            if i in (2, 3):
                shot("activate" if i == 2 else "shift")
            (home / f"switched-{i}").touch()
        wait_for((home / "composing").exists, keys, "candidate panel")
        vertical()
        (home / "restyled").touch()
        assert keys.wait(timeout=12) == 0
    else:
        def type_keys(*codes):
            if x11:
                names = {42: "Shift_L", 57: "space", 49: "n", 23: "i", 35: "h", 30: "a", 24: "o",
                         105: "Left", 28: "Return", 19: "r", 18: "e", 34: "g", 2: "1", 15: "Tab"}
                sp.run(["xdotool", "key", "--delay", "85", *(names.get(c, c) for c in codes)], check=True)
            else:
                for code in codes:
                    keys.stroke(57 if code == "ctrl+space" else code, code == "ctrl+space")

        type_keys("ctrl+space", "ctrl+space")
        shot("activate")
        type_keys(42)
        shot("shift")
        word = (49, 23, 35, 30, 24)
        type_keys(42, *word)
        vertical()
        type_keys(57, *word, 57, *word, 105, 28, 19, 18, 49, 34, 24, 49, 34, 57, 2, 57, 15)
        if args.client not in ("foot", "xterm"):
            wait_for((home / "result.focus").exists, client, "hidden entry focus")
        type_keys(*word)
    suffix = "\t" if args.client in ("foot", "xterm") else "|direct"
    expected = ("你好你好nihao人工1 " + suffix).encode()
    try:
        wait_for(lambda: result.read_bytes() == expected, client, "confirmed text")
    except AssertionError:
        print("Synthetic editor output", result.read_bytes(), "expected", expected, file=sys.stderr)
        raise
    if args.gnome_login:
        sp.run(["prelude", "service", "disable"], check=True)
        wait_for(lambda: listed("--disabled"), shell, "restored GNOME extension")
        assert not (home / "config/prelude/session-gnome").exists()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("prefix", type=Path)
    parser.add_argument("desktop", choices=["x11", "sway", "gnome"])
    parser.add_argument("output", type=Path)
    parser.add_argument("--client", choices=["foot", "qt", "gtk3", "gtk4"])
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--toolkit", action="store_true")
    modes.add_argument("--flatpak", action="store_true")
    modes.add_argument("--system-login", action="store_true", help="X11 only, use the installed Xsession hook")
    parser.add_argument("--gnome-login", action="store_true", help="enable and restore the installed Shell extension")
    parser.add_argument("--rescale", action="store_true", help="change Sway output scale or Xft.dpi under Xvfb")
    parser.add_argument("--scale", type=float, default=1, choices=(1, 1.25, 1.5, 1.75, 2),
                        help="Sway output scale")
    parser.add_argument("--reference", type=Path, help="compare the four panel interiors with this desktop run")
    parser.add_argument("--qt-client", type=Path, help="Qt test binary built for the Flatpak runtime ABI")
    parser.add_argument("--build", type=Path, default=Path("build/session"))
    parser.add_argument("--home", type=Path, help=argparse.SUPPRESS)
    args = parser.parse_args()
    args.prefix = args.prefix.resolve(strict=True)
    args.client = args.client or ("xterm" if args.desktop == "x11" else "foot")
    if (args.desktop == "x11" and args.client != "xterm") or ((args.toolkit or args.flatpak) and args.client in ("xterm", "foot")):
        parser.error("use xterm on X11, or a Qt/GTK client with --toolkit or --flatpak")
    if args.system_login and args.desktop != "x11":
        parser.error("--system-login requires X11")
    if args.rescale and args.desktop == "gnome":
        parser.error("--rescale requires Sway or X11")
    if args.scale != 1 and args.desktop != "sway":
        parser.error("--scale requires Sway")
    if args.gnome_login and (args.desktop != "gnome" or args.toolkit):
        parser.error("--gnome-login requires native GNOME input")
    if args.home:
        with contextlib.ExitStack() as stack:
            exercise(args, stack)
    else:
        args.output.mkdir(mode=0o700)
        isolated(args)
        visual = runpy.run_path(str(HERE / "wayland-style.py"))
        for scene in visual["SCENES"]:
            result = visual["region"](args.output / (scene + ".png"), scene)
            if args.reference:
                expected = visual["region"](args.reference / (scene + ".png"), scene)
                if result != expected:
                    raise AssertionError(f"{scene}: {result} differs from {args.reference} {expected}")
            print(scene, *result)
        if args.rescale:
            def panel(name):
                return visual["region"](args.output / (name + ".png"), "candidates")
            original = panel("candidates")
            base = panel("scale-1")
            for scale in scale_steps(args):
                name = f"scale-{scale:g}"
                result = panel(name)
                assert abs(result[1] - scale * base[1]) <= 1, (result, scale, base)
                if args.reference:
                    expected = visual["region"](args.reference / (name + ".png"), "candidates")
                    assert result == expected, (name, result, expected)
                print(name, *result)
            assert panel(f"scale-{args.scale:g}") == original
        print("OK", args.desktop, args.client)


if __name__ == "__main__":
    main()
