"""Exercise session policy without opening a real desktop, bus or input socket."""
import importlib.util
import os
from pathlib import Path
import sys
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("refresh", sys.argv[1])
refresh = importlib.util.module_from_spec(spec)
spec.loader.exec_module(refresh)

old = "/nix/store/" + "a" * 32 + "-prelude-input-method-0.1.0"
addon = "/nix/store/" + "b" * 32 + "-prelude-with-addons-0.1.0/lib/qt-6/plugins"
new = "/nix/store/" + "c" * 32 + "-prelude-input-method-0.1.0"
private = "/run/current-system/sw/lib/prelude"
qt = [private + "/qt6", private + "/qt5"]
entry = "org.wenxian.Prelude.Wayland.desktop"
selection = new + "/share/applications/" + entry
variables = dict(QT_IM_MODULE="prelude-local", QT_IM_MODULES="", XMODIFIERS="@im=prelude",
                 GTK_IM_MODULE="", GTK_IM_MODULE_FILE="", SDL_IM_MODULE="")
config = dict(package=new, backend="global", waylandFrontend=True, serviceEntry=entry,
              qt=qt, gtk=[], variables=variables)
before = dict(QT_IM_MODULE="fcitx", GTK_IM_MODULE="fcitx", QT_IM_MODULES="prelude;fcitx",
              XMODIFIERS="@im=fcitx", SDL_IM_MODULE="fcitx",
              GTK_IM_MODULE_FILE=old + "/lib/prelude/immodules.cache",
              QT_PLUGIN_PATH=f"/first:{addon}:{old}/lib/prelude/qt6:{qt[1]}:/last",
              GTK_PATH=f"/custom:{old}/lib/prelude/gtk-4.0")
expected = dict(variables, QT_IM_MODULES="prelude-local;wayland",
                QT_PLUGIN_PATH=":".join([*qt, "/first", "/last"]), GTK_PATH="/custom")
assert refresh.environment_changes(config, before) == expected
assert refresh.environment_changes(config, expected) == {}
custom = dict(expected, QT_IM_MODULE="ibus", QT_IM_MODULES="ibus;wayland", XMODIFIERS="@im=other",
              GTK_IM_MODULE="ibus", GTK_IM_MODULE_FILE="/opt/gtk.cache")
assert refresh.environment_changes(config, custom) == {}
direct = dict(config, gtk=[private + "/gtk-4.0"], variables=dict(
    variables, GTK_IM_MODULE="prelude-local", GTK_IM_MODULE_FILE=private + "/immodules.cache"))
assert refresh.environment_changes(direct, expected) == dict(
    GTK_IM_MODULE="prelude-local", GTK_IM_MODULE_FILE=private + "/immodules.cache",
    GTK_PATH=private + "/gtk-4.0:/custom")
assert refresh.environment_changes(direct, custom) == {"GTK_PATH": private + "/gtk-4.0:/custom"}

with patch.dict(os.environ, before, clear=True), patch.object(refresh, "run") as run:
    refresh.refresh_environment(config)
    update, remove = run.call_args_list
    assert update.args[:2] == ("dbus-update-activation-environment", "--systemd")
    assert "GTK_IM_MODULE=" in update.args
    assert remove.args[:3] == ("systemctl", "--user", "unset-environment")
    assert set(remove.args[3:]) == {"GTK_IM_MODULE", "GTK_IM_MODULE_FILE", "SDL_IM_MODULE"}

for name in ("prelude-local", "prelude-global", refresh.COMPAT):
    assert refresh.runtime_path(Path(old, "bin", name), name)
    assert refresh.runtime_path(Path(new, "libexec", name), name)
    assert not refresh.runtime_path(Path(new, "libexec", "prelude"), name)
    assert not refresh.runtime_path(Path(old, "libexec/subdir", name), name)
    assert not refresh.runtime_path(Path("/tmp", "bin", name), name)

kwin = 123
adapter = refresh.Process(234, Path(new + "/libexec/prelude-global"), kwin)
host = refresh.Process(345, Path(new + "/libexec/prelude-local"), 1)
alive = refresh.Adapter(adapter, refresh.LOCAL | refresh.WAYLAND_V1, True)
session = dict(expected, WAYLAND_DISPLAY="wayland-test", XDG_RUNTIME_DIR="/private")


def unexpected(*args, **kwargs):
    raise AssertionError(("Unexpected operation", args, kwargs))


with (patch.dict(os.environ, {}, clear=True),
      patch.object(refresh, "run", unexpected),
      patch.object(refresh, "start_service", unexpected),
      patch.object(refresh, "notify_kwin", unexpected),
      patch.object(refresh, "replace_worker", unexpected)):
    refresh.refresh(config)  # No graphical session
    os.environ.update(session)
    os.environ["PRELUDE_SOCKET"] = "/my/socket"
    refresh.refresh(config)
    del os.environ["PRELUDE_SOCKET"]
    with patch.object(refresh, "bus_pid", side_effect=lambda name: kwin if name == "org.kde.KWin" else None):
        with patch.object(refresh, "run", return_value="/another/keyboard.desktop") as read:
            refresh.refresh(config)
            assert read.call_count == 1 and read.call_args.args[0] == "kreadconfig6"
        # KWin's adapter can bind its socket before it can reply. A busy
        # listener is not absent and must not cause a second launch.
        with (patch.object(refresh, "run", return_value=selection),
              patch.object(refresh.time, "sleep") as retry,
              patch.object(refresh, "peer", side_effect=[TimeoutError(), alive, host, alive, host])):
            refresh.refresh(config)
            assert retry.call_count == 1

        # An absent listener does need one notification. Simulate a cold
        # startup, then a transient delay during the final host check.
        with (patch.object(refresh, "run", return_value=selection),
              patch.object(refresh, "notify_kwin") as notify,
              patch.object(refresh.time, "sleep") as retry,
              patch.object(refresh, "peer", side_effect=[
                  None, host, TimeoutError(), alive, BlockingIOError(), alive, host])):
            refresh.refresh(config)
            notify.assert_called_once_with()
            assert retry.call_count == 2

        with (patch.object(refresh, "run", return_value=selection) as read,
              patch.object(refresh, "peer", side_effect=lambda path, control=False: alive if control else host)):
            refresh.refresh(config)  # Current store paths despite the same desktop version number
            assert read.call_count == 1
            alive = alive._replace(owner=adapter._replace(parent=987))
            refresh.refresh(config)  # A different compositor owns this process
            assert read.call_count == 2

with (patch.object(os, "pidfd_open", return_value=88), patch.object(os, "close"),
      patch.object(refresh.Process, "args", return_value=[b"serve", b"--data", b"/custom"]),
      patch.object(refresh, "start_service", unexpected),
      patch.object(refresh.signal, "pidfd_send_signal", unexpected)):
    assert not refresh.replace_worker(host, Path(sys.argv[1]), host.exe)

# A permanently busy adapter must still fail at the deadline. A peer
# identity or protocol error must propagate immediately without retrying.
with (patch.object(refresh.time, "monotonic", side_effect=[0, 0, .4, .5]),
      patch.object(refresh.time, "sleep") as sleep,
      patch.object(refresh, "peer", side_effect=TimeoutError()) as probe):
    try:
        refresh.wait_for(probe, "adapter not ready", seconds=.5, missing_ok=True)
    except RuntimeError as error:
        assert str(error) == "adapter not ready"
    else:
        raise AssertionError("A timed-out adapter was treated as absent")
    sleep.assert_called_once()

with (patch.object(refresh.time, "sleep", unexpected),
      patch.object(refresh, "peer", side_effect=RuntimeError("Unexpected session protocol")) as probe):
    try:
        refresh.wait_for(probe, "adapter not ready")
    except RuntimeError as error:
        assert str(error) == "Unexpected session protocol"
    else:
        raise AssertionError("Accepted an invalid adapter")

print("Prelude activation policy OK")
