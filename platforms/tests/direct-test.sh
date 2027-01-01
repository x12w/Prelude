#!/usr/bin/env bash
# Smoke-test installed direct plugins without a desktop session. All key
# injection and test credentials stay inside a newly created Xvfb display.
set -euo pipefail
if [[ $# != 2 ]]; then
    echo "Usage: $0 /path/to/prelude-run gtk3|gtk4|/path/to/prelude-qt-test" >&2
    exit 2
fi
launcher=$(realpath "$1")
gtkClient=$(realpath "$(dirname "$0")/gtk-client.py")
export launcher gtkClient client
case $2 in
    gtk3|gtk4) client=$2 ;;
    *) client=$(realpath "$2"); [[ -x $client ]] ;;
esac
work=$(mktemp -d -t prelude-x11.XXXXXXXX)
trap 'rm -rf -- "$work"' EXIT
unset DISPLAY XAUTHORITY WAYLAND_DISPLAY WAYLAND_SOCKET DBUS_SESSION_BUS_ADDRESS PRELUDE_SOCKET
unset QT_IM_MODULES QT_IM_MODULE QT_QPA_PLATFORMTHEME GTK_IM_MODULE GTK_IM_MODULE_FILE
unset DBUS_STARTER_ADDRESS DESKTOP_STARTUP_ID XDG_ACTIVATION_TOKEN SESSION_MANAGER
export HOME=$work XDG_STATE_HOME=$work/state XDG_CONFIG_HOME=$work/config XDG_DATA_HOME=$work/data XDG_CACHE_HOME=$work/cache
export XDG_RUNTIME_DIR=$work/run XDG_CONFIG_DIRS=$work/system NO_AT_BRIDGE=1 GTK_A11Y=none
export GSETTINGS_BACKEND=memory GSK_RENDERER=cairo LC_ALL=C.UTF-8 QT_QPA_PLATFORM=xcb GDK_BACKEND=x11
mkdir -m 700 "$XDG_RUNTIME_DIR"
mkdir -p "$XDG_CONFIG_HOME/prelude" "$XDG_DATA_HOME/prelude"
printf '%s\n' '{"version":1,"modes":["pinyin","en","wubi"],"default":"pinyin","panelPreedit":1}' \
    >"$XDG_DATA_HOME/prelude/desktop-v1.json"
printf '%s\n' '{"version":1,"style":"clear","theme":1,"fontSize":13}' >"$XDG_CONFIG_HOME/prelude/desktop.json"
# Missing service must not silently run the command. A scoped host must
# propagate the exact status, stay out of stdout and remove its endpoint.
if "$launcher" true 2>/dev/null; then exit 1; fi
status=0
# Expand the variable inside the child launched by prelude-run.
# shellcheck disable=SC2016
"$launcher" --temporary -- sh -c 'test -S "$PRELUDE_SOCKET" && exit 19' || status=$?
[[ $status == 19 && -z $(ls -A "$XDG_RUNTIME_DIR") ]]

xvfb-run -a -s '-screen 0 1280x900x24 -nolisten tcp' bash -seu <<'TEST'
[[ $HOME == */prelude-x11.* && $XDG_RUNTIME_DIR == "$HOME/run" && $DISPLAY ]]
export DBUS_SESSION_BUS_ADDRESS="unix:path=$XDG_RUNTIME_DIR/no-bus"
daemon=
app=
cleanup() {
    if [[ $app ]]; then kill "$app" 2>/dev/null || :; fi
    if [[ $daemon ]]; then kill "$daemon" 2>/dev/null || :; fi
    wait || :
}
trap cleanup EXIT
start() {
    env -u DISPLAY -u DBUS_SESSION_BUS_ADDRESS "$(dirname "$launcher")/prelude-local" serve &
    daemon=$!
    for i in {1..200}; do
        kill -0 "$daemon"
        [[ -S $XDG_RUNTIME_DIR/prelude/input-v1.sock ]] && return
        sleep .05
    done
    return 1
}
start
if [[ $client == gtk* ]]; then
    "$launcher" python3 "$gtkClient" "${client: -1}" &
else
    "$launcher" "$client" "$HOME/result" &
fi
app=$!
window=$(timeout 9 xdotool search --sync --onlyvisible --name '^Prelude (GTK|Qt) test$')
xdotool windowfocus --sync "$window"
expect() {
    for i in {1..40}; do
        kill -0 "$app"
        if [[ -s $HOME/result && $(cat "$HOME/result") == "$1" ]]; then return; fi
        sleep .05
    done
    echo "$client expected $1 got $(cat "$HOME/result")" >&2
    return 1
}
keys() { xdotool key --delay 55 "$@"; sleep .13; }
# GtkPopover windows need not carry a _NET_WM_PID property. This fresh
# X server is running only one window plus its input panel.
panel() {
    local w h
    while read -r w h; do
        if (( w > 200 && h > 55 )); then
            if [[ $1 == horizontal && $w -gt $h || $1 == vertical && $w -lt $h ]]; then return 0; fi
        fi
    done < <(xwininfo -root -tree | awk -v main="$(printf '0x%x' "$window")" '
        $1 != main && /^     0x/ {for (i=2;i<=NF;i++) if ($i ~ /^[0-9]+x[0-9]+[+-]/) {
            split($i, a, /[x+-]/); print a[1], a[2]}}')
    return 1
}
wait_panel() {
    for i in {1..40}; do
        if panel "$1"; then return; fi
        sleep .05
    done
    echo "No $1 panel" >&2
    xwininfo -root -tree >&2
    return 1
}
expect '|'
grep -q '/libprelude-input-client.so' "/proc/$app/maps"
! grep -Eq '/lib(fcitx|Fcitx|ibus|prelude-panel)' "/proc/$daemon/maps" || exit 1
keys n i h a o
wait_panel horizontal
printf '%s\n' '{"version":1,"style":"mechanical","vertical":true,"fontSize":21}' >"$XDG_CONFIG_HOME/prelude/desktop.json.new"
mv "$XDG_CONFIG_HOME/prelude/desktop.json.new" "$XDG_CONFIG_HOME/prelude/desktop.json"
wait_panel vertical
expect '|'
keys space
expect '你好|'
keys ctrl+space n i h a o
expect '你好nihao|'
keys ctrl+space n i h a o space
expect '你好nihao你好|'
keys Shift_L x Shift_L n i h a o space
expect '你好nihao你好x你好|'
[[ ! -f $HOME/result.draft ]]
# Do not replay a pending word into the editor on restart.
keys n i
kill "$daemon"
wait "$daemon"
daemon=
sleep .4
keys x
expect '你好nihao你好x你好x|'
start
sleep .35
keys n i h a o space
expect '你好nihao你好x你好x你好|'
# A disconnect while idle is known before the first new request. Reopen
# without dropping the first letter or replaying any unacknowledged edit.
keys Escape
kill "$daemon"
wait "$daemon"
daemon=
start
keys n i h a o space
expect '你好nihao你好x你好x你好你好|'
# Switching where composition is drawn must withdraw the inline draft
# without committing it or restarting candidate selection.
draft_mode() {
    printf '{"version":1,"modes":["pinyin","en","wubi"],"default":"pinyin","panelPreedit":%s}\n' "$1" \
        >"$XDG_DATA_HOME/prelude/next"
    mv "$XDG_DATA_HOME/prelude/next" "$XDG_DATA_HOME/prelude/desktop-v1.json"
}
draft_mode 0
keys n i h a o
for i in {1..40}; do [[ -e $HOME/result.inline ]] && break; sleep .05; done
[[ -e $HOME/result.inline ]]
draft_mode 1
for i in {1..40}; do [[ ! -e $HOME/result.inline ]] && break; sleep .05; done
[[ ! -e $HOME/result.inline ]]
keys space
expect '你好nihao你好x你好x你好你好你好|'
keys Tab n i h a o
expect '你好nihao你好x你好x你好你好你好|direct'
echo "OK: direct $client, switches, live geometry, restart and hidden entry"
TEST
