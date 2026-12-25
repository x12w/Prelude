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
export terminal=${PRELUDE_TEST_KONSOLE:-0}
if [[ $terminal == 1 ]]; then
    command -v konsole >/dev/null
    export PRELUDE_TEST_PANEL=1
fi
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
if [[ ${PRELUDE_TEST_PANEL:-0} == 1 ]]; then
    mkdir -p "$XDG_DATA_HOME/prelude"
    printf '%s\n' '{"version":1,"modes":["pinyin","en","wubi"],"default":"pinyin","panelPreedit":1}' \
        >"$XDG_DATA_HOME/prelude/desktop-v1.json"
fi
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
if [[ $terminal == 1 ]]; then
    # Observe the PTY byte for byte. The application is cat, never an
    # interactive shell. Neither line buffering nor echo may hide a leak.
    konsole --separate --workdir "$HOME" -e bash -ec 'stty raw -echo; exec cat >"$HOME/result"' &
else
    "$client" "$HOME/result" &
fi
widget=$!
ready() {
    local active
    active=$(busctl --user get-property org.kde.KWin /VirtualKeyboard org.kde.kwin.VirtualKeyboard active)
    [[ -f $HOME/result && $(fcitx5-remote -n) == prelude ]] || return 1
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
if [[ ${PRELUDE_TEST_PANEL:-0} == 1 ]]; then
    [[ ! -e $HOME/result.draft ]]
else
    [[ -e $HOME/result.draft ]]
fi
if [[ $route == fcitx && ${PRELUDE_TEST_BRIDGE:-0} == 1 ]]; then
    grep -q 'libprelude-panel.so' "/proc/$widget/maps"
fi
style() {
    printf '%s\n' "$1" >"$XDG_CONFIG_HOME/prelude/desktop.json"
    busctl --user call org.wenxian.Prelude.Service /controller org.fcitx.Fcitx.Controller1 ReloadAddonConfig s prelude
    grep -qx "Theme=prelude-$2" "$XDG_CONFIG_HOME/prelude/compat/conf/classicui.conf"
    sleep .1
    if [[ $terminal == 1 ]]; then
        [[ ! -s $HOME/result ]]
    else
        [[ $(cat "$HOME/result") == '|' ]]
    fi
}
style '{"style":"liquid","accent":"violet","theme":2}' liquid-violet-dark
style '{"style":"liquid","accent":"violet","theme":2,"reduceTransparency":true}' liquid-violet-dark
style '{"style":"mechanical","accent":"bamboo","vertical":true,"fontSize":22}' mechanical-bamboo-light
style '{"style":"contrast","accent":"graphite","theme":2,"nativePanel":false}' contrast-graphite-dark
style '{}' frosted-ocean-light
touch "$HOME/restyled"
wait "$keys"
keys=
if [[ $terminal == 1 ]]; then
    # Tab goes to the PTY. The unfinished nihao following it is still in
    # the panel. Check CR/LF as well, which shell substitution could strip.
    printf '你好你好nihao人工1 \t' >"$HOME/expected"
else
    printf '你好你好nihao人工1 |direct' >"$HOME/expected"
fi
for i in {1..25}; do
    if cmp -s "$HOME/expected" "$HOME/result"; then break; fi
    sleep .1
done
cmp "$HOME/expected" "$HOME/result"
if [[ ${PRELUDE_TEST_PANEL:-0} == 1 ]]; then [[ ! -e $HOME/result.draft ]]; fi
! grep -q 'Input Method crashed' "$HOME/kwin.log" || exit 1
if [[ $terminal == 1 ]]; then
    echo "OK: Konsole ($route), no preedit or extra CR/LF reached the PTY"
else
    echo "OK: KWin defaults, Qt ($route), live appearance reload, burst typing, literal keys and password bypass"
fi
TEST
