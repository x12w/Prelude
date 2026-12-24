#!/usr/bin/env bash
# Test the installed service with a fresh KWin compositor and a Qt client.
# Do not inherit any host display, input method socket or session bus.
set -euo pipefail
if [[ $# != 3 ]]; then
    echo "Usage: $0 /path/to/InputMethod.desktop /path/to/prelude-qt-test /path/to/prelude-kwin-keys" >&2
    exit 2
fi
export entry=$(realpath "$1") client=$(realpath "$2") keyboard=$(realpath "$3")
export route=${PRELUDE_TEST_ROUTE:-native}
[[ $route == native || $route == fcitx ]]
[[ -f $entry && -x $client && -x $keyboard ]]
work=$(mktemp -d -t prelude-kwin.XXXXXXXXXX)
trap 'rm -rf "$work"' EXIT
unset WAYLAND_DISPLAY WAYLAND_SOCKET DISPLAY XAUTHORITY DBUS_SESSION_BUS_ADDRESS IBUS_ADDRESS
unset GTK_IM_MODULE QT_IM_MODULE QT_IM_MODULES QT_QPA_PLATFORMTHEME QT_QPA_PLATFORM
unset FCITX_CONFIG_HOME FCITX_CONFIG_DIRS FCITX_DATA_HOME KWIN_IM_WAYLAND_DEBUG WAYLAND_DEBUG
export HOME="$work" XDG_CONFIG_HOME="$work/config" XDG_CACHE_HOME="$work/cache"
export XDG_DATA_HOME="$work/data" XDG_RUNTIME_DIR="$work/runtime" XDG_CONFIG_DIRS="$work/system"
export XDG_SESSION_TYPE=wayland XDG_CURRENT_DESKTOP=KDE LC_ALL=C.UTF-8
mkdir -m 700 "$XDG_RUNTIME_DIR" "$XDG_CONFIG_HOME" "$XDG_CONFIG_DIRS"
dbus-run-session -- bash -seu <<'TEST'
# Model an installation via the NixOS module with no per-user setup.
printf '[Wayland]\nInputMethod=%s\n' "$entry" >"$XDG_CONFIG_DIRS/kwinrc"
[[ $(kreadconfig6 --file kwinrc --group Wayland --key InputMethod) == "$entry" ]]
(
    export XDG_CONFIG_HOME="$HOME/override"
    mkdir -p "$XDG_CONFIG_HOME"
    kwriteconfig6 --file kwinrc --group Wayland --key InputMethod -- other.desktop
    [[ $(kreadconfig6 --file kwinrc --group Wayland --key InputMethod) == other.desktop ]]
)
kwin_wayland --virtual --width 1200 --height 840 --no-lockscreen --no-global-shortcuts \
    --no-kactivities -s prelude-test >"$HOME/kwin.log" 2>&1 &
kwin=$!
keys=
widget=
cleanup() {
    if [[ $? -ne 0 ]]; then tail -35 "$HOME/kwin.log"; fi
    if [[ $widget ]]; then kill "$widget" 2>/dev/null || true; fi
    if [[ $keys ]]; then kill "$keys" 2>/dev/null || true; fi
    kill "$kwin" 2>/dev/null || true
    wait || true
}
trap cleanup EXIT
export WAYLAND_DISPLAY=prelude-test QT_QPA_PLATFORM=wayland
for i in {1..140}; do
    kill -0 "$kwin"
    if [[ -S $XDG_RUNTIME_DIR/prelude-test ]] &&
       busctl --user status org.wenxian.Prelude.Service >/dev/null 2>&1; then break; fi
    sleep .1
done
busctl --user status org.wenxian.Prelude.Service >/dev/null
"$keyboard" &
keys=$!
sleep .4
if [[ $route == fcitx ]]; then export QT_IM_MODULE=fcitx; fi
"$client" "$HOME/result" &
widget=$!
ready() {
    local active
    active=$(busctl --user get-property org.kde.KWin /VirtualKeyboard org.kde.kwin.VirtualKeyboard active)
    [[ -s $HOME/result && $(fcitx5-remote -n) == prelude ]] || return 1
    [[ $route == native && $active == 'b true' || $route == fcitx && $active == 'b false' ]]
}
for i in {1..90}; do
    kill -0 "$keys" "$widget"
    if ready; then break; fi
    sleep .1
done
ready
touch "$HOME/ready"
for i in {1..70}; do
    kill -0 "$keys"
    [[ -d $HOME/composing ]] && break
    sleep .1
done
[[ -d $HOME/composing ]]
style() {
    printf '%s\n' "$1" >"$XDG_CONFIG_HOME/prelude/desktop.json"
    busctl --user call org.wenxian.Prelude.Service /controller org.fcitx.Fcitx.Controller1 ReloadAddonConfig s prelude
    grep -qx "Theme=prelude-$2" "$XDG_CONFIG_HOME/prelude/compat/conf/classicui.conf"
    sleep .1
    [[ $(cat "$HOME/result") == '|' ]]
}
style '{"style":"liquid","accent":"violet","theme":2}' liquid-violet-dark
style '{"style":"liquid","accent":"violet","theme":2,"reduceTransparency":true}' liquid-violet-dark
style '{"style":"mechanical","accent":"bamboo","vertical":true,"fontSize":22}' mechanical-bamboo-light
style '{"style":"contrast","accent":"graphite","theme":2,"nativePanel":false}' contrast-graphite-dark
style '{}' frosted-ocean-light
touch "$HOME/restyled"
wait "$keys"
keys=
for i in {1..25}; do
    if [[ $(cat "$HOME/result") == '你好你好人工1 |direct' ]]; then break; fi
    sleep .1
done
[[ $(cat "$HOME/result") == '你好你好人工1 |direct' ]]
! grep -q 'Input Method crashed' "$HOME/kwin.log" || exit 1
echo "OK: KWin defaults, Qt ($route), live appearance reload, burst typing, literal keys and password bypass"
TEST
