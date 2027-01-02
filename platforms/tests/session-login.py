"""Exercise both generations of login scripts in a private home, without a bus or display."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def write(path, script):
    path.write_text("#!/bin/sh\nset -eu\n" + script, encoding="utf-8")
    path.chmod(0o700)


def check(home, template):
    binary = home / "commands"
    binary.mkdir()
    config = home / "my config"
    env = dict(PATH=f"{binary}:{os.environ['PATH']}", HOME=str(home),
               XDG_CONFIG_HOME=str(config), XDG_CURRENT_DESKTOP="test:KDE", XDG_SESSION_TYPE="wayland")
    keyboard = home / "keyboard"
    env["DBUS_SESSION_BUS_ADDRESS"] = "unix:path=" + str(home / "no-bus")
    notifications = home / "notifications"
    signal = ("--user --timeout=1s emit /kwinrc org.kde.kconfig.notify ConfigChanged "
              "a{saay} 1 Wayland 1 11 " + " ".join(map(str, b"InputMethod")))
    write(binary / "busctl", 'echo "$*" >>"$HOME/notifications"\n')
    system = home / "etc"
    automatic = system / "xdg/autostart/org.wenxian.Prelude.Session.desktop"
    original = "/some directory/test.desktop"
    keyboard.write_text(original)
    write(binary / "kreadconfig6", '''\
if [ -f "$HOME/keyboard" ]; then cat "$HOME/keyboard"
elif [ "${7-}" = --default ]; then printf %s "$8"
fi
''')
    write(binary / "kwriteconfig6", '''\
for value in "$@"; do :; done
if [ -f "$HOME/reject" ]; then exit 1; fi
if [ "$value" = --delete ]; then rm -f "$HOME/keyboard"; exit 0; fi
printf %s "$value" >"$HOME/keyboard"
''')

    def stage(prefix):
        bindir = home / prefix / "libexec"
        datadir = home / prefix / "share"
        bindir.mkdir(parents=True)
        entry = datadir / "applications/org.wenxian.Prelude.Wayland.desktop"
        entry.parent.mkdir(parents=True)
        entry.touch()
        session = datadir / "prelude/session"
        session.mkdir(parents=True)
        for filename in ("env.conf", "env.sh", "native.sh", "native.conf", "wayland.sh", "wayland.conf", "login.desktop"):
            (session / filename).touch()
        cli = bindir / "prelude-session"
        cli.write_text(template.replace("@CMAKE_INSTALL_FULL_LIBEXECDIR@", str(bindir))
                      .replace("@CMAKE_INSTALL_FULL_DATADIR@", str(datadir))
                      .replace("@CMAKE_INSTALL_FULL_SYSCONFDIR@", str(system)))
        write(bindir / "prelude-global", 'echo "$1" >>"$HOME/calls"\n')

        def run(*args, ok=True):
            result = subprocess.run(["sh", cli, *args], env=env, capture_output=True, text=True, timeout=4)
            assert (result.returncode == 0) == ok, (args, result.stdout, result.stderr)
            return result.stdout.strip()

        return run, str(entry), session

    old, first, initial = stage("old prefix")
    run, second, installed = stage("new prefix")
    login = config / "autostart/org.wenxian.Prelude.Session.desktop"
    desktop = config / "plasma-workspace/env/85-prelude.sh"
    environment = config / "environment.d/85-prelude.conf"
    backup = config / "prelude/previous-global-keyboard"
    calls = home / "calls"
    old("--enable")
    assert notifications.read_text().splitlines() == [signal]
    assert environment.resolve(strict=True) == initial / "wayland.conf"
    assert desktop.resolve(strict=True) == initial / "wayland.sh"
    old("--enable", "--direct")
    assert notifications.read_text().splitlines() == [signal] * 2
    assert environment.resolve(strict=True) == initial / "env.conf"
    old("--enable")
    assert environment.resolve(strict=True) == initial / "wayland.conf"
    assert keyboard.read_text() == first and backup.read_text().strip() == original
    old("--kwin-selected")
    old("--start")
    assert not calls.exists()  # KWin is responsible for starting its input method
    run("enable", "--native")
    assert keyboard.read_text() == second
    assert login.resolve(strict=True) == installed / "login.desktop"
    assert environment.resolve(strict=True) == installed / "native.conf"
    assert desktop.resolve(strict=True) == installed / "native.sh"
    run("--disable")
    run("disable")
    assert notifications.read_text().splitlines() == [signal] * 5
    assert calls.read_text().splitlines() == ["--stop"]
    assert keyboard.read_text() == original and not backup.exists()
    for path in login, desktop, environment:
        assert not path.is_symlink()

    # Only exact, unedited old launcher files are safe to upgrade.
    legacy = ('[Desktop Entry]\nType=Application\nName=Prelude Input Method\nName[zh_CN]=闻弦输入法\n'
              'Exec="/old/bin/prelude-session" --start\nNoDisplay=true\n')
    for flag in ("Terminal=false", "X-GNOME-Autostart-Phase=Initialization"):
        login.write_text(legacy + flag + "\n")
        run("--enable")
        assert login.is_symlink()
        keyboard.write_text("external.desktop")
        prior_signals = notifications.read_bytes()
        run("disable")
        assert notifications.read_bytes() == prior_signals
        assert keyboard.read_text() == "external.desktop"
    # The older standalone branch selected a differently named KWin
    # entry. Carry the saved user choice through an upgrade or direct
    # disable, leaving hand-edited scripts and shell profiles alone.
    old_entry = "/old/share/applications/org.wenxian.Prelude.InputMethod.desktop"
    script = desktop.with_name("prelude.sh")
    old_backup = backup.with_name("previous-input-method")
    shell = home / ".xprofile"
    shell.write_text("# >>> prelude-session >>>\ncustom\n# <<< prelude-session <<<\n")
    line = """if [ -x '/old/bin/prelude-session' ]; then eval "$('/old/bin/prelude-session' --env)"; fi\n"""
    for direct, prior in ((True, original), (False, original), (False, "")):
        keyboard.write_text(old_entry)
        old_backup.write_text(prior + "\n")
        login.write_text(legacy + "Terminal=false\n")
        script.write_text(line)
        if not direct:
            run("--enable")
            assert keyboard.read_text() == second and not script.exists()
        run("--disable")
        assert (keyboard.read_text() if keyboard.exists() else "") == prior and not script.exists()
        assert old_backup.read_text() == prior + "\n" and "custom" in shell.read_text()
    login.write_text(legacy + "Terminal=false\n")
    script.write_text(line + "# mine\n")
    keyboard.write_text(old_entry)
    run("enable")
    run("disable")
    assert keyboard.read_text() == old_entry and script.read_text() == line + "# mine\n"
    login.write_text(legacy + "Terminal=false\nHidden=true\n")
    run("enable", ok=False)
    run("disable")
    assert login.read_text().endswith("Hidden=true\n")
    login.unlink()
    (home / "reject").touch()
    prior_signals = notifications.read_bytes()
    run("enable", ok=False)
    assert notifications.read_bytes() == prior_signals
    assert not backup.exists() and not login.exists()
    (home / "reject").unlink()
    keyboard.write_text("")
    run("enable")
    desktop.unlink()
    desktop.write_text("custom")
    run("disable")
    assert desktop.read_text() == "custom" and keyboard.read_text() == ""
    desktop.unlink()
    environment.symlink_to(home / "not installed")
    run("enable", ok=False)
    run("disable")
    assert environment.is_symlink() and not desktop.is_symlink() and keyboard.read_text() == ""
    # Plasma 5 tools do not accept --notify. With both generations
    # installed, choose the tool matching the running session.
    write(binary / "kreadconfig5", 'cat "$HOME/keyboard"\n')
    write(binary / "kwriteconfig5", '''\
for value in "$@"; do if [ "$value" = --notify ]; then exit 1; fi; done
echo ok >>"$HOME/written5"
exec kwriteconfig6 "$@"
''')
    env["KDE_SESSION_VERSION"] = "5"
    prior_signals = notifications.read_bytes()
    keyboard.write_text(original)
    run("--kwin-selected", ok=False)
    environment.unlink()
    run("--enable")
    run("--kwin-selected")
    run("--disable")
    assert keyboard.read_text() == original and (home / "written5").read_text() == "ok\nok\n"
    assert notifications.read_bytes() == prior_signals
    del env["KDE_SESSION_VERSION"]
    keyboard.write_text("")
    environment.symlink_to(home / "not installed")
    automatic.parent.mkdir(parents=True)
    automatic.touch()
    assert not run("--auto-profile")  # unrelated dangling link
    environment.unlink()
    assert not run("--auto-profile")  # explicit empty choice
    keyboard.write_text(original)
    assert not run("--auto-profile")
    run("--login")
    assert keyboard.read_text() == original
    # Manual override and rollback must preserve the distinction between
    # explicit None and no KConfig preference, even after a default install.
    keyboard.write_text("")
    run("--enable")
    run("--disable")
    assert keyboard.read_text() == ""
    keyboard.unlink()
    run("--enable")
    run("--disable")
    assert not keyboard.exists()
    (config / "prelude/session-disabled").unlink()
    assert run("--auto-profile") == "wayland"
    # A Qt 6-only install supplies a Plasma profile that lets Qt 5
    # clients use native Wayland. Explicit direct mode still wins.
    (installed / "plasma.sh").write_text("qt-list-only")
    (installed / "plasma.conf").touch()
    assert run("--auto-profile") == "plasma"
    assert run("--env") == run("--env", "--wayland") == "qt-list-only"
    assert run("--env", "--direct") == ""
    assert not any(p.is_symlink() for p in (desktop, login, environment))
    for key, value in (("GTK_IM_MODULE", "ibus"), ("GTK_IM_MODULE_FILE", "/custom/cache"),
                       ("QT_IM_MODULE", "fcitx"), ("QT_IM_MODULES", "fcitx;wayland"),
                       ("QT_IM_MODULE", "wayland"), ("QT_IM_MODULES", "wayland"),
                       ("XMODIFIERS", "@im=other"), ("PRELUDE_AUTO_LOGIN", "old")):
        env[key] = value
        assert not run("--auto-profile")
        del env[key]
    (home / ".xinputrc").touch()
    assert not run("--auto-profile")
    (home / ".xinputrc").unlink()
    env["XDG_SESSION_TYPE"] = "x11"
    assert run("--auto-profile") == "direct"
    env["XDG_SESSION_TYPE"] = "wayland"
    env["XDG_CURRENT_DESKTOP"] = "sway"
    assert run("--auto-profile") == "wayland"
    env["XDG_CURRENT_DESKTOP"] = "GNOME"
    assert run("--auto-profile") == "direct"
    run("--enable", "--wayland")
    assert environment.resolve(strict=True) == installed / "wayland.conf"
    assert not run("--auto-profile")
    run("--disable")
    run("--disable")
    assert not run("--auto-profile")  # system defaults must honor the GUI switch
    run("--enable")
    assert environment.resolve(strict=True) == installed / "env.conf"
    assert not (config / "prelude/session-disabled").exists()
    run("--disable")
    assert not run("--auto-profile")

    # No real session bus or gsettings. Simulate discovery, inactive policy,
    # failed activation and a user who had already enabled the extension.
    extension = "prelude@wenxian.org"
    record = config / "prelude/session-gnome"
    active = home / "active"
    enabled = home / "enabled"
    write(binary / "gnome-extensions", """\
case "$1" in
    list)
        case "${2-}" in
            --disabled) [ ! -e "$HOME/enabled" ] || exit 0 ;;
            --enabled) [ -e "$HOME/enabled" ] || exit 0 ;;
            --active) [ -e "$HOME/active" ] || exit 0 ;;
        esac
        echo prelude@wenxian.org ;;
    enable)
        [ "$2" = prelude@wenxian.org ]
        touch "$HOME/enabled"
        [ ! -e "$HOME/refused" ] || exit 1
        touch "$HOME/active" ;;
    disable)
        [ "$2" = prelude@wenxian.org ]
        rm -f "$HOME/active" "$HOME/enabled" ;;
    *) exit 1 ;;
esac
""")
    run("--enable", "--gnome", ok=False)  # package without the extension
    metadata = installed.parents[1] / "gnome-shell/extensions" / extension / "metadata.json"
    metadata.parent.mkdir(parents=True)
    metadata.touch()
    run("--env", "--gnome", ok=False)
    env["XDG_CURRENT_DESKTOP"] = "KDE"
    run("--enable", "--gnome", ok=False)
    env["XDG_CURRENT_DESKTOP"] = "ubuntu:GNOME"
    run("--enable")
    assert not enabled.exists() and not record.exists()
    assert environment.resolve(strict=True) == installed / "env.conf"
    enabled.touch()  # enabled, but blocked by policy
    run("--enable", "--gnome", ok=False)
    assert enabled.exists() and not active.exists() and not record.exists()
    enabled.unlink()
    record.symlink_to(home / "other")
    run("--enable", "--gnome", ok=False)
    assert record.is_symlink() and not enabled.exists()
    record.unlink()
    (home / "refused").touch()
    run("--enable", "--gnome", ok=False)
    assert not enabled.exists() and not record.exists()
    assert environment.resolve(strict=True) == installed / "env.conf"
    (home / "refused").unlink()
    run("--enable", "--gnome")
    run("--enable", "--gnome")
    assert active.exists() and record.exists()
    assert environment.resolve(strict=True) == installed / "wayland.conf"
    run("--disable")
    assert not enabled.exists() and not active.exists() and not record.exists()
    enabled.touch()
    active.touch()
    run("--enable", "--gnome")
    assert not record.exists()
    run("--disable")
    assert enabled.exists() and active.exists()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="prelude-login-") as directory:
        check(Path(directory), Path(sys.argv[1]).read_text(encoding="utf-8"))
