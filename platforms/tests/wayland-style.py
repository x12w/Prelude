#!/usr/bin/env python3
"""Compare actual Qt, GTK and terminal panels in isolated KWin sessions.

Requires ImageMagick 7 in addition to wayland-test.sh's capture tools.
Only run the opt-in test with a build that includes the toolkit clients.
"""
import argparse
from hashlib import sha256
import os
from pathlib import Path
import subprocess
import tempfile

APPS = ("kate", "konsole")
TERMINALS = ("konsole", "kitty", "foot", "vte", "xterm")
SYSTEM = ("dolphin", "systemsettings")
ROUTES = ("prelude", "native", "local")
SCALES = ("1", "1.25", "1.5", "1.75", "2")
SCENES = ("activate", "shift", "candidates", "vertical")


def routes(app, independent=False, logins=()):
    # VTE is a GTK 3 terminal. Standalone Wayland terminals have no
    # toolkit input module to load.
    if independent:
        if app.startswith("flatpak-") or app in ("kitty", "foot", "xterm"):
            primary = "flatpak" if app.startswith("flatpak-") else "global"
            return (primary, "system") if "system" in logins else (primary,)
        return ("global", "session", *logins)
    return ("native",) if app in ("kitty", "foot") else ROUTES


def capture(prefix, tests, out, scale, apps, independent, logins=(), flatpak_qt=None, rescale=False):
    script = Path(__file__).resolve().with_name("wayland-test.sh")
    entry = "Wayland" if independent else "InputMethod"
    menu = prefix / f"share/applications/org.wenxian.Prelude.{entry}.desktop"
    for app in apps:
        for route in routes(app, independent, logins):
            env = dict(os.environ, PRELUDE_TEST_KATE=str(int(app == "kate")),
                       PRELUDE_TEST_SYSTEM=app if app in SYSTEM else "", PRELUDE_TEST_HANDOFF="0",
                       PRELUDE_TEST_KONSOLE="0", PRELUDE_TEST_TERMINAL=app if app in TERMINALS else "",
                       PRELUDE_TEST_FLATPAK=str(int(app.startswith("flatpak-"))),
                       PRELUDE_TEST_ROUTE=route, PRELUDE_TEST_SCALE=scale, PRELUDE_TEST_GTK_PREFIX=str(prefix),
                       PRELUDE_TEST_STYLES="1", PRELUDE_TEST_RESCALE=str(int(rescale)),
                       PRELUDE_TEST_CAPTURE=str(out / f"{app}-{route}.png"))
            plugins = prefix / "lib/qt-6/plugins"
            if plugins.is_dir():
                env.setdefault("PRELUDE_TEST_QT_PLUGINS", str(plugins))
            entry = prefix / "bin/prelude-run" if route == "local" else menu
            name = app.removeprefix("flatpak-")
            client = name if name.startswith("gtk") else tests / "prelude-qt-test"
            if app == "flatpak-qt" and flatpak_qt:
                client = flatpak_qt
            subprocess.run(["bash", script, entry, client, tests / "prelude-kwin-keys"],
                           env=env, check=True)


def region(file, scene):
    # Align independently of editor position and cursor size. The exact
    # theme accent anchors the crop. Require the icon and/or selection
    # instead of declaring two empty or stock screenshots equivalent.
    color = "006B60" if scene == "vertical" else "0A5FC9"
    bounds = subprocess.check_output(["magick", file, "-fill", "black", "+opaque", "#" + color,
                                      "-trim", "-format", "%w %h %X %Y", "info:"])
    w, h, x, y = map(int, bounds.split())
    if min(w, h) < 8 or x < 0 or y < 0:
        raise ValueError(f"{file.name} has no visible #{color} selection or switch indicator")
    # The fixed nihao fixture has nine candidates. Ratios to the switch
    # icon or selection height cover both captions and extend to the last
    # choice at each tested scale, without the translucent outer corners.
    width, height = {
        "activate": (13 * w // 2, h),
        "shift": (3 * w, h),
        # The last 1/16 line-height may include the composited right
        # corners on systems with narrower fonts. Keep all nine labels.
        "candidates": (35 * h // 3 - h // 16, h),
        "vertical": (w - 3, 17 * h // 3),
    }[scene]
    pixels = subprocess.check_output(["magick", file, "-crop", f"{width}x{height}+{x}+{y}",
                                      "+repage", "-depth", "8", "rgb:-"])
    if len(pixels) != width * height * 3 or pixels.count(bytes.fromhex(color)) < 20:
        raise ValueError(f"{file.name} has a clipped or missing panel")
    return w, h, width, height, sha256(pixels).hexdigest()


def compare(folder, apps, independent=False, logins=(), rescale=False):
    scenes = [(s, "" if s == "candidates" else "-" + s) for s in SCENES]
    if rescale:
        scenes.extend(("candidates", "-scale-" + scale) for scale in SCALES)
    for scene, suffix in scenes:
        names = [f"{app}-{route}{suffix}.png" for app in apps for route in routes(app, independent, logins)]
        reference = region(folder / names[0], scene)
        for name in names[1:]:
            sample = region(folder / name, scene)
            if sample != reference:
                raise ValueError(f"{name} {sample} differs from {names[0]} {reference}")
        print(f"OK: {suffix.lstrip('-') or scene}, {len(names)} equal {reference[2]}x{reference[3]} crops, {reference[4]}")


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("prefix", nargs="?", type=Path, help="desktop install with prelude-run")
    cli.add_argument("tests", nargs="?", type=Path, help="build directory containing prelude-kwin-keys")
    cli.add_argument("--scale", default="1.5", choices=SCALES)
    cli.add_argument("--rescale", action="store_true", help="change output scale with candidates open")
    cli.add_argument("--global", dest="independent", action="store_true",
                     help="compare the independent Wayland and session toolkit routes")
    cli.add_argument("--login", action="store_true", help="also test the automatic per-user login profile")
    cli.add_argument("--system-login", action="store_true", help="also cold-start with installed XDG defaults")
    cli.add_argument("--flatpak-gtk", action="store_true", help="include GTK 3 and 4 inside org.gnome.Platform")
    cli.add_argument("--flatpak-qt", action="store_true", help="include Qt 6 inside org.kde.Platform")
    cli.add_argument("--qt-client", type=Path, help="a Qt test binary built for the KDE runtime ABI")
    cli.add_argument("--system", action="store_true", help="include Dolphin and System Settings")
    cli.add_argument("--gtk3", action="store_true", help="include a GTK 3 field")
    cli.add_argument("--gtk4", action="store_true", help="include a GTK 4 field (requires PyGObject)")
    cli.add_argument("--terminal", action="append", default=[], choices=TERMINALS[1:],
                     help="also check this terminal (repeatable)")
    output = cli.add_mutually_exclusive_group()
    output.add_argument("--keep", type=Path, help="save captures in a new directory")
    output.add_argument("--compare", type=Path, help="check saved captures without running a desktop")
    args = cli.parse_args()
    logins = tuple(k for k, enabled in (("login", args.login), ("system", args.system_login)) if enabled)
    if (logins or args.flatpak_gtk or args.flatpak_qt or "xterm" in args.terminal) and not args.independent:
        cli.error("the login, Flatpak and Xwayland tests require --global")
    apps = APPS + tuple(k for k in ("gtk3", "gtk4") if getattr(args, k))
    if args.system:
        apps += SYSTEM
    apps += tuple(dict.fromkeys(args.terminal))
    if args.flatpak_gtk:
        apps += ("flatpak-gtk3", "flatpak-gtk4")
    if args.flatpak_qt:
        apps += ("flatpak-qt",)
    if args.compare:
        return compare(args.compare.resolve(strict=True), apps, args.independent, logins, args.rescale)
    if not args.prefix or not args.tests:
        cli.error("supply both the install prefix and test directory, or --compare DIR")
    with tempfile.TemporaryDirectory(prefix="prelude-style.") as tmp:
        out = Path(tmp)
        if args.keep:
            out = args.keep.resolve()
            out.mkdir(mode=0o700)
        capture(args.prefix.resolve(strict=True), args.tests.resolve(strict=True), out, args.scale, apps,
                args.independent, logins, args.qt_client, args.rescale)
        compare(out, apps, args.independent, logins, args.rescale)


if __name__ == "__main__":
    main()
