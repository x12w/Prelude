#!/usr/bin/env bash
# Test the installed service in private KWin sessions with real clients.
# Do not inherit any host display, input method socket or session bus.
set -euo pipefail
if [[ $# != 3 ]]; then
    echo "Usage: $0 InputMethod.desktop|prelude prelude-qt-test|gtk3|gtk4 prelude-kwin-keys" >&2
    exit 2
fi
entry=$(realpath "$1")
case "$2" in
    gtk3|gtk4)
        client="$2"
        gtk_client=$(realpath "$(dirname "$0")/gtk-client.py")
        export gtk_client
        ;;
    *) client=$(realpath "$2"); [[ -x $client ]] ;;
esac
keyboard=$(realpath "$3")
export entry client keyboard
export route=${PRELUDE_TEST_ROUTE:-native}
session_test=$(realpath "$(dirname "$0")/session-focus.py")
export session_test
if [[ ${PRELUDE_TEST_HANDOFF:-0} == 1 ]]; then
    [[ $route == session || $route == global ]]
    for tool in kate konsole foot python3; do command -v "$tool" >/dev/null; done
    export focus_test=$session_test PRELUDE_TEST_PANEL=${PRELUDE_TEST_PANEL:-1}
else
    unset focus_test
fi
case "$route" in
    native|fcitx|prelude|local|global|session|login|system|flatpak) ;;
    *) exit 2 ;;
esac
# Both a personal profile and the system default must work in a sandbox.
unset probe
if [[ $route == flatpak || ${PRELUDE_TEST_FLATPAK:-0} == 1 ]]; then
    [[ $route == flatpak || $route == system ]]
    command -v flatpak >/dev/null
    probe=$(realpath "$(dirname "$0")/flatpak-client.sh")
    export probe
fi
export ratio=${PRELUDE_TEST_SCALE:-1}
case $ratio in 1|1.25|1.5|1.75|2) ;; *) exit 2 ;; esac
export rescale=${PRELUDE_TEST_RESCALE:-0}
if [[ $ratio != 1 || $rescale == 1 ]]; then command -v kscreen-doctor >/dev/null; fi
export capture=${PRELUDE_TEST_CAPTURE:-}
export series=${PRELUDE_TEST_STYLES:-0}
if [[ $series == 1 && ! $capture ]]; then exit 2; fi
if [[ $capture ]]; then
    command -v spectacle >/dev/null
    [[ $capture == /*.png && ! -e $capture && ! -L $capture ]]
    if [[ $series == 1 ]]; then
        for part in activate shift vertical; do
            file="${capture%.png}-$part.png"
            [[ ! -e $file && ! -L $file ]]
        done
    fi
    export PRELUDE_TEST_PANEL=1
fi
export editor=${PRELUDE_TEST_KATE:-0}
if [[ $editor == 1 ]]; then
    command -v kate >/dev/null
    export PRELUDE_TEST_PANEL=1
fi
export search=${PRELUDE_TEST_SYSTEM:-}
if [[ $search ]]; then
    case $search in dolphin|systemsettings) ;; *) exit 2 ;; esac
    [[ $editor == 0 && $client != gtk* ]]
    command -v "$search" >/dev/null
    command -v wl-paste >/dev/null
    export PRELUDE_TEST_PANEL=1
fi
export terminal=${PRELUDE_TEST_TERMINAL:-}
if [[ ${PRELUDE_TEST_KONSOLE:-0} == 1 ]]; then terminal=konsole; fi
if [[ $terminal ]]; then
    [[ $editor != 1 && ! $search ]]
    export PRELUDE_TEST_PANEL=1
    case $terminal in
        konsole) command -v konsole >/dev/null ;;
        xterm) [[ $route == global || $route == system ]]; command -v xterm >/dev/null ;;
        kitty|foot) [[ $route == native || $route == global || $route == system ]]; command -v "$terminal" >/dev/null ;;
        vte) command -v vte-2.91 >/dev/null ;;
        *) echo "Unknown test terminal: $terminal" >&2; exit 2 ;;
    esac
fi
[[ -f $entry && -x $keyboard ]]
if [[ $client == gtk* ]]; then
    [[ -z $terminal && $editor == 0 ]]
    command -v python3 >/dev/null
fi
work=$(mktemp -d -t prelude-kwin.XXXXXXXXXX)
trap 'rm -rf "$work"' EXIT
unset WAYLAND_DISPLAY WAYLAND_SOCKET DISPLAY XAUTHORITY DBUS_SESSION_BUS_ADDRESS IBUS_ADDRESS
unset DBUS_STARTER_ADDRESS DESKTOP_STARTUP_ID XDG_ACTIVATION_TOKEN SESSION_MANAGER
unset GTK_IM_MODULE GTK_IM_MODULE_FILE PRELUDE_AUTO_LOGIN QT_IM_MODULE QT_IM_MODULES QT_QPA_PLATFORMTHEME QT_QPA_PLATFORM PRELUDE_SOCKET
unset FCITX_CONFIG_HOME FCITX_CONFIG_DIRS FCITX_DATA_HOME KWIN_IM_WAYLAND_DEBUG WAYLAND_DEBUG
export HOME="$work" XDG_CONFIG_HOME="$work/config" XDG_CACHE_HOME="$work/cache"
export XDG_STATE_HOME="$work/state" XDG_DATA_HOME="$work/data" XDG_RUNTIME_DIR="$work/runtime" XDG_CONFIG_DIRS="$work/system"
export XDG_SESSION_TYPE=wayland XDG_CURRENT_DESKTOP=KDE LC_ALL=C.UTF-8
mkdir -m 700 "$XDG_RUNTIME_DIR" "$XDG_CONFIG_HOME" "$XDG_CONFIG_DIRS"
dbus-run-session -- bash -seu <<'TEST'
light='{"style":"clear","accent":"indigo","theme":1,"fontSize":13,"reduceTransparency":true}'
if [[ $series == 1 ]]; then
    touch "$HOME/capture"
    mkdir -p "$XDG_CONFIG_HOME/prelude"
    printf '%s\n' "$light" >"$XDG_CONFIG_HOME/prelude/desktop.json"
fi
if [[ ${PRELUDE_TEST_PANEL:-0} == 1 ]]; then
    mkdir -p "$XDG_DATA_HOME/prelude"
    printf '%s\n' '{"version":1,"modes":["pinyin","en","wubi"],"default":"pinyin","panelPreedit":1}' \
        >"$XDG_DATA_HOME/prelude/desktop-v1.json"
fi
daemon=
standalone=false
if [[ $route == global || $route == session || $route == login || $route == system || $route == flatpak ]]; then
    standalone=true
    service=$(dirname "$(dirname "$(dirname "$entry")")")/bin/prelude
    [[ -x $service ]]
    login=$(dirname "$(dirname "$service")")/libexec/prelude-session
fi
# The handoff case exercises a cold login, including KWin starting the
# engine via the adapter. Other captures keep a foreground service.
if "$standalone" && [[ -z ${focus_test-} && $route != system ]]; then
    env -u DBUS_SESSION_BUS_ADDRESS -u WAYLAND_DISPLAY "$service" serve &
    daemon=$!
    trap 'kill "$daemon" 2>/dev/null || true' EXIT
    for i in {1..100}; do
        kill -0 "$daemon"
        [[ -S "$XDG_RUNTIME_DIR/prelude/input-v1.sock" ]] && break
        sleep .1
    done
    [[ -S "$XDG_RUNTIME_DIR/prelude/input-v1.sock" ]]
fi
if ! command -v kreadconfig6 >/dev/null; then export KDE_SESSION_VERSION=5; fi
case ${KDE_SESSION_VERSION-} in
    5) readconfig=kreadconfig5 writeconfig=kwriteconfig5 ;;
    *) readconfig=kreadconfig6 writeconfig=kwriteconfig6 ;;
esac
keyboard_entry() { "$readconfig" --file kwinrc --group Wayland --key InputMethod; }
select_entry() { "$writeconfig" --file kwinrc --group Wayland --key InputMethod -- "$1"; }
if [[ -n ${focus_test-} ]]; then
    # Exercise the same per-user selection, environment and restoration
    # as the settings GUI. This HOME and session bus are private.
    select_entry previous.desktop
    if [[ $route == session ]]; then "$service" service enable; else "$service" service enable --native; fi
    [[ $(keyboard_entry) == "$entry" ]]
    # shellcheck disable=SC1091
    source "$XDG_CONFIG_HOME/plasma-workspace/env/85-prelude.sh"
    touch "$HOME/handoff"
elif [[ $route == system ]]; then
    # Source the installed defaults before starting KWin. No kwinrc in
    # the user's home, no manual activation and no warm service.
    sysconf=$(dirname "$(dirname "$login")")/etc
    if [[ $login == /usr/libexec/prelude-session ]]; then sysconf=/etc; fi
    profile=$sysconf/xdg/plasma-workspace/env/85-prelude-default.sh
    (
        # Verify the real KConfig cascade, including a disable/re-enable
        # within one login. Start the compositor below with a clean home.
        export XDG_CONFIG_HOME="$HOME/policy"
        mkdir "$XDG_CONFIG_HOME"
        original_dirs=$XDG_CONFIG_DIRS
        for choice in other.desktop ""; do
            printf '[Wayland]\nInputMethod=%s\n' "$choice" >"$XDG_CONFIG_HOME/kwinrc"
            [[ -z $("$login" --auto-profile) ]]
        done
        rm "$XDG_CONFIG_HOME/kwinrc"
        # shellcheck disable=SC1090
        source "$profile"
        "$service" service selected
        export XDG_CONFIG_DIRS="$XDG_CONFIG_DIRS:$HOME/extra"
        "$service" service disable
        (unset PRELUDE_AUTO_LOGIN; [[ -z $("$login" --auto-profile) ]])
        "$service" service enable
        export XDG_CONFIG_DIRS=$original_dirs
        [[ $(keyboard_entry) == "$entry" ]]
        "$service" service disable
        [[ -z $(keyboard_entry) ]]
    )
    # shellcheck disable=SC1090
    source "$profile"
    [[ $PRELUDE_AUTO_LOGIN == "$login" ]]
    [[ $(keyboard_entry) == "$entry" ]]
    [[ ! -e $XDG_CONFIG_HOME/kwinrc ]]
elif [[ $route == login || $route == flatpak ]]; then
    "$service" service enable
    # An explicit selection replaces a previous session's GTK selectors.
    export GTK_IM_MODULE=prelude-local GTK_IM_MODULE_FILE="$HOME/old-gtk.cache"
    # shellcheck disable=SC1091
    source "$XDG_CONFIG_HOME/plasma-workspace/env/85-prelude.sh"
    [[ -z ${GTK_IM_MODULE_FILE+x} && -z ${GTK_IM_MODULE+x} ]]
elif [[ $route != local ]]; then
    # Model an installation via the NixOS module with no per-user setup.
    printf '[Wayland]\nInputMethod=%s\n' "$entry" >"$XDG_CONFIG_DIRS/kwinrc"
    [[ $(keyboard_entry) == "$entry" ]]
    (
        export XDG_CONFIG_HOME="$HOME/override"
        mkdir -p "$XDG_CONFIG_HOME"
        select_entry other.desktop
        [[ $(keyboard_entry) == other.desktop ]]
    )
fi
nest=()
if [[ $terminal == xterm ]]; then
    # Only KWin's session child knows its Xwayland display and credentials.
    # The parent and the test keyboard never use X11 or an inherited DISPLAY.
    cat >"$HOME/launch-xterm" <<'XTERM'
#!/bin/sh
set -eu
test "$WAYLAND_DISPLAY" = prelude-test
test -n "$DISPLAY"
test "$XDG_RUNTIME_DIR" = "$HOME/runtime"
tries=0
while [ ! -f "$HOME/launch" ]; do
    tries=$((tries + 1))
    [ "$tries" -lt 400 ] || exit 1
    sleep .05
done
if [ "$route" = system ]; then test "${XMODIFIERS-}" = @im=prelude; else export XMODIFIERS=@im=prelude; fi
exec xterm -u8 -fa monospace -geometry 118x32 -e bash -ec 'stty raw -echo; exec cat >"$HOME/result"'
XTERM
    chmod 700 "$HOME/launch-xterm"
    nest=(--xwayland "$HOME/launch-xterm")
fi
kwin_wayland --virtual --width 1200 --height 840 --scale "$ratio" --no-lockscreen --no-global-shortcuts \
    --no-kactivities -s prelude-test "${nest[@]}" >"$HOME/kwin.log" 2>&1 &
kwin=$!
keys=
widget=
cleanup() {
    if [[ $? -ne 0 ]]; then
        tail -35 "$HOME/kwin.log"
        if [[ -n ${probe-} ]]; then tail -15 "$HOME/widget.log" 2>/dev/null || true; fi
    fi
    if [[ $widget && $widget != "$kwin" ]]; then kill "$widget" 2>/dev/null || true; fi
    if [[ $daemon ]]; then kill "$daemon" 2>/dev/null || true; fi
    if [[ $keys ]]; then kill "$keys" 2>/dev/null || true; fi
    kill "$kwin" 2>/dev/null || true
    wait || true
    if [[ -n ${focus_test-} || $route == system ]]; then
        python3 -B "$session_test" --cleanup
    fi
}
trap cleanup EXIT
export WAYLAND_DISPLAY=prelude-test QT_QPA_PLATFORM=wayland
for i in {1..140}; do
    kill -0 "$kwin"
    if [[ -S $XDG_RUNTIME_DIR/prelude-test ]]; then
        if "$standalone"; then
            if "$service" status --json >/dev/null; then break; fi
        elif [[ $route == local ]] || busctl --user status org.wenxian.Prelude.Service >/dev/null 2>&1; then
            break
        fi
    fi
    sleep .1
done
launcher=()
if [[ $route == local ]]; then
    mkdir -p "$XDG_CONFIG_HOME/prelude"
    touch "$HOME/local"
    launcher=("$entry" run --)
    env -u DBUS_SESSION_BUS_ADDRESS -u WAYLAND_DISPLAY "$entry" serve &
    daemon=$!
    for i in {1..100}; do
        kill -0 "$daemon"
        [[ -S "$XDG_RUNTIME_DIR/prelude/input-v1.sock" ]] && break
        sleep .1
    done
    ! busctl --user status org.fcitx.Fcitx5 >/dev/null 2>&1 || exit 1
elif "$standalone"; then
    mkdir -p "$XDG_CONFIG_HOME/prelude"
    touch "$HOME/local"
    "$service" status --json | grep -q '"wayland":"input-method-v1"'
    for name in org.fcitx.Fcitx5 org.freedesktop.IBus; do
        ! busctl --user status "$name" >/dev/null 2>&1 || exit 1
    done
else
    # Nix bundles the compatibility controller privately. A plain CMake
    # install instead uses the distribution's external Fcitx utility.
    if prelude __complete service | grep -Fxq remote; then
        remote() { prelude service remote "$@"; }
    else
        remote() { fcitx5-remote "$@"; }
    fi
    busctl --user status org.wenxian.Prelude.Service >/dev/null
    [[ $(busctl --user call org.freedesktop.DBus /org/freedesktop/DBus org.freedesktop.DBus GetNameOwner s org.wenxian.Prelude.Service) == \
       "$(busctl --user call org.freedesktop.DBus /org/freedesktop/DBus org.freedesktop.DBus GetNameOwner s org.fcitx.Fcitx5)" ]]
fi
# Confirm ownership before changing a virtual output or saving a frame.
# --scale alone changes the virtual framebuffer size on Plasma 6.8.
for i in {1..90}; do
    kill -0 "$kwin"
    if busctl --user status org.kde.KWin >/dev/null 2>&1; then break; fi
    sleep .1
done
[[ $(busctl --user call org.freedesktop.DBus /org/freedesktop/DBus \
    org.freedesktop.DBus GetConnectionUnixProcessID s org.kde.KWin) == "u $kwin" ]]
scale_output() {
    kscreen-doctor -o | grep -q '1 Virtual-0 '
    kscreen-doctor "output.1.scale.$1"
    sleep .5
    kscreen-doctor -o | grep 'Scale:' | grep -Fq "$1"
}
if [[ $ratio != 1 ]]; then scale_output "$ratio"; fi
"$keyboard" &
keys=$!
sleep .4
if [[ $route == fcitx || $route == prelude ]]; then export QT_IM_MODULE=fcitx; fi
if [[ $route == prelude ]]; then
    export QT_IM_MODULES='prelude;fcitx'
    # Use stock:patched here to reproduce a toolkit plugin name collision.
    if [[ -n ${PRELUDE_TEST_QT_PLUGINS:-} ]]; then
        export QT_PLUGIN_PATH="$PRELUDE_TEST_QT_PLUGINS${QT_PLUGIN_PATH:+:$QT_PLUGIN_PATH}"
    fi
fi
if [[ $route == session && -z ${focus_test-} ]]; then
    # Explicit --direct still exercises the GTK 3 drawing layer.
    # shellcheck disable=SC1091
    source "$(dirname "$entry")/../prelude/session/env.sh"
fi
if [[ -n ${focus_test-} ]]; then
    "$service" service start  # the autostart entry must defer to KWin
    if "$service" service stop; then echo 'KWin lost its keyboard' >&2; exit 1; fi
    python3 -B "$focus_test" "$kwin"
    wait "$keys"
    keys=
    "$service" service disable
    [[ $(keyboard_entry) == previous.desktop ]]
    [[ ! -L $XDG_CONFIG_HOME/plasma-workspace/env/85-prelude.sh ]]
    echo "OK: restored KWin keyboard and removed login profile"
    exit 0
fi
if [[ $client == gtk* || $terminal == vte ]]; then
    export GDK_BACKEND=wayland GTK_A11Y=none GSETTINGS_BACKEND=memory GSK_RENDERER=cairo
    if [[ $route == prelude || $route == fcitx ]]; then
        export GTK_IM_MODULE=fcitx
        if [[ -n ${PRELUDE_TEST_GTK_PREFIX:-} ]]; then
            if [[ $client == gtk3 || $terminal == vte ]]; then
                export GTK_IM_MODULE_FILE="$HOME/immodules.cache"
                gtk-query-immodules-3.0 "$PRELUDE_TEST_GTK_PREFIX"/lib/gtk-3.0/*/immodules/im-fcitx5.so >"$GTK_IM_MODULE_FILE"
            else
                export GTK_PATH="$PRELUDE_TEST_GTK_PREFIX/lib/gtk-4.0"
            fi
        fi
    fi
fi
if [[ $route == system ]]; then
    "$login" --login
    if grep -q '^InputMethod=' "$XDG_CONFIG_HOME/kwinrc" 2>/dev/null; then exit 1; fi
fi
native=false
if [[ $route == native || $route == global || -n ${probe-} || $terminal == foot || $terminal == kitty ]]; then native=true; fi
if [[ $route == login || $route == system ]]; then
    # On a Qt 6-only install old Qt cannot load a Qt 5 plugin. KWin can
    # still serve its native requests, including on Plasma 5.
    if [[ $client == gtk* || $terminal == vte ||
          ( -z ${QT_IM_MODULE+x} && ( $client == */prelude-qt5-test || ${KDE_SESSION_VERSION-} == 5 ) ) ]]; then
        native=true
    fi
fi
if [[ -n ${probe-} ]]; then
    [[ -z $terminal && -z $search && $editor == 0 && $PRELUDE_TEST_PANEL == 1 ]]
    WAYLAND_DEBUG=client bash "$probe" "$client" "${gtk_client-}" 2>"$HOME/widget.log" &
elif [[ $terminal == xterm ]]; then
    "$service" status --json | grep -q '"xim":true'
    touch "$HOME/launch"
    # The session child exits with KWin. Watch the result and the compositor.
    widget=$kwin
elif [[ $client == gtk* ]]; then
    WAYLAND_DEBUG=client "${launcher[@]}" python3 "$gtk_client" "${client: -1}" 2>"$HOME/widget.log" &
elif [[ -n $terminal ]]; then
    # Observe the PTY byte for byte. The application is cat, never an
    # interactive shell. Neither line buffering nor echo may hide a leak.
    case $terminal in
        konsole) cmd=(konsole --separate --workdir "$HOME" -e) ;;
        kitty) cmd=(kitty --config NONE -o linux_display_server=wayland
                    -o update_check_interval=0 -o shell_integration=disabled --title 'Prelude · kitty') ;;
        foot) cmd=(foot -T 'Prelude · foot') ;;
        vte) cmd=(vte-2.91 --geometry=86x26 --title='Prelude · VTE' --) ;;
    esac
    WAYLAND_DEBUG=client "${launcher[@]}" "${cmd[@]}" \
        bash -ec 'stty raw -echo; exec cat >"$HOME/result"' 2>"$HOME/widget.log" &
elif [[ -n $search ]]; then
    touch "$HOME/$search" "$HOME/result"
    if [[ $search == dolphin ]]; then cmd=(dolphin --new-window "$HOME"); else cmd=(systemsettings); fi
    WAYLAND_DEBUG=client "${launcher[@]}" "${cmd[@]}" 2>"$HOME/widget.log" &
elif [[ $editor == 1 ]]; then
    touch "$HOME/kate" "$HOME/result"
    WAYLAND_DEBUG=client "${launcher[@]}" kate --block -n --startanon "$HOME/result" 2>"$HOME/widget.log" &
else
    "${launcher[@]}" "$client" "$HOME/result" &
fi
widget=$!
ready() {
    local active
    active=$(busctl --user get-property org.kde.KWin /VirtualKeyboard org.kde.kwin.VirtualKeyboard active)
    [[ -f $HOME/result ]] || return 1
    if [[ $terminal == xterm ]]; then
        sleep .4
        return 0
    fi
    if [[ -n $terminal || -n $search || $editor == 1 || $client == gtk* ]]; then
        # Kate's test file exists even before its window. Wait for the
        # private compositor to actually deliver keyboard focus.
        grep -Eq 'wl_keyboard[@#][0-9]+\.enter\(' "$HOME/widget.log" || return 1
    fi
    if [[ -n ${probe-} ]]; then
        grep -q 'Prelude isolated client' "$HOME/widget.log" || return 1
        grep -Eq 'zwp_text_input_v[23][@#][0-9]+\.enable\(' "$HOME/widget.log" || return 1
    elif ! "$native" && [[ $route == local || $standalone == true ]]; then
        if [[ $client == gtk* || $terminal == vte ]]; then
            grep -q 'im-prelude.so' "/proc/$widget/maps" || return 1
        else
            local module=libprelude-qt-client.so
            if [[ $client == */prelude-qt5-test ]]; then module=libprelude-qt5-client.so; fi
            grep -Fq "/$module" "/proc/$widget/maps" || return 1
        fi
    elif ! "$standalone"; then
        [[ $(remote -n) == prelude ]] || return 1
    fi
    # Dolphin only creates a text input after the fixture presses Ctrl+L.
    if [[ $search ]]; then return 0; fi
    if "$native"; then
        [[ $active == 'b true' ]]
    else
        [[ $active == 'b false' ]]
    fi
}
for i in {1..90}; do
    kill -0 "$keys" "$widget"
    if ready; then break; fi
    sleep .1
done
ready
# Like the handoff test, let Kate finish installing its editor focus
# object after wl_keyboard.enter on the top-level window.
if [[ $editor == 1 ]]; then sleep .25; fi
snapshot() {
    local dest=$1
    # The key driver already waits 100 ms before acknowledging a
    # standalone switch, then we check seat mode. Leave time for Spectacle
    # to cold-start before the real 900 ms notice times out.
    if "$standalone" && [[ $dest == *-activate.png || $dest == *-shift.png ]]; then
        sleep .12
    else
        sleep .30
    fi
    timeout 5 spectacle -b -n -f -o "$HOME/frame.png"
    [[ -s $HOME/frame.png ]]
    (set -C; cat "$HOME/frame.png" >"$dest")
    rm "$HOME/frame.png"
}
if [[ -z $terminal && -z $search && $editor != 1 ]]; then touch "$HOME/wait-focus"; fi
touch "$HOME/ready"
count=0
for expected in keyboard-us prelude keyboard-us prelude; do
    ((++count))
    if [[ $route == local ]] || "$standalone"; then
        if [[ $series != 1 ]]; then break; fi
        for i in {1..80}; do
            kill -0 "$keys" "$widget"
            if [[ -d $HOME/stroke-$count ]]; then break; fi
            sleep .04
        done
        [[ -d $HOME/stroke-$count ]]
        if "$standalone"; then
            mode=pinyin
            if [[ $expected == keyboard-us ]]; then mode=direct; fi
            python3 -B "$session_test" --mode "$mode"
        fi
    else
        for i in {1..80}; do
            kill -0 "$keys" "$widget"
            if [[ $(remote -n) == "$expected" ]]; then break; fi
            sleep .04
        done
        [[ $(remote -n) == "$expected" ]]
    fi
    if [[ $series == 1 ]]; then
        case $count in
            2) snapshot "${capture%.png}-activate.png" ;;
            3) snapshot "${capture%.png}-shift.png" ;;
        esac
    fi
    touch "$HOME/switched-$count"
done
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
if [[ $route == prelude || ( $route == fcitx && ${PRELUDE_TEST_BRIDGE:-0} == 1 ) ]]; then
    grep -q 'libprelude-panel.so' "/proc/$widget/maps"
fi
style() {
    # Match the settings UI's atomic save. A transient empty file would
    # correctly enter private mode and discard the active composition.
    local file=$XDG_CONFIG_HOME/prelude/desktop.json
    printf '%s\n' "$1" >"$file.new"
    mv "$file.new" "$file"
    if [[ $route == local ]] || "$standalone"; then
        sleep .35
    else
        busctl --user call org.wenxian.Prelude.Service /controller org.fcitx.Fcitx.Controller1 ReloadAddonConfig s prelude
        grep -qx "Theme=prelude-$2" "$XDG_CONFIG_HOME/prelude/compat/conf/classicui.conf"
        sleep .1
    fi
    if [[ -n $terminal || -n $search || $editor == 1 ]]; then
        [[ ! -s $HOME/result ]]
    else
        [[ $(cat "$HOME/result") == '|' ]]
    fi
}
if [[ $capture ]]; then
    style "$light" clear-light
    snapshot "$capture"
    if [[ $rescale == 1 ]]; then
        for value in 1.75 2 1 1.5 1.25; do
            scale_output "$value"
            snapshot "${capture%.png}-scale-$value.png"
        done
        if [[ $ratio != 1.25 ]]; then scale_output "$ratio"; fi
    fi
fi
style '{"style":"liquid","accent":"violet","theme":2}' liquid-violet-dark
style '{"style":"liquid","accent":"violet","theme":2,"reduceTransparency":true}' liquid-violet-dark
style '{"style":"mechanical","accent":"bamboo","vertical":true,"fontSize":22}' mechanical-bamboo-light
if [[ $series == 1 ]]; then snapshot "${capture%.png}-vertical.png"; fi
style '{"style":"contrast","accent":"graphite","theme":2,"nativePanel":false}' contrast-graphite-dark
style '{}' frosted-ocean-light
touch "$HOME/restyled"
wait "$keys"
keys=
if [[ -n $terminal ]]; then
    # Tab goes to the PTY. The unfinished nihao following it is still in
    # the panel. Check CR/LF as well, which shell substitution could strip.
    printf '你好你好nihao人工1 \t' >"$HOME/expected"
elif [[ -n $search ]]; then
    # Read only the selection made inside the private KWin display.
    printf '你好你好' >"$HOME/expected"
    timeout 3 wl-paste -n >"$HOME/result"
elif [[ $editor == 1 ]]; then
    printf '你好你好\n' >"$HOME/expected"
else
    printf '你好你好nihao人工1 |direct' >"$HOME/expected"
fi
for i in {1..25}; do
    if cmp -s "$HOME/expected" "$HOME/result"; then break; fi
    sleep .1
done
if ! cmp "$HOME/expected" "$HOME/result"; then
    od -An -tx1 "$HOME/result" >&2
    exit 1
fi
if [[ ${PRELUDE_TEST_PANEL:-0} == 1 ]]; then [[ ! -e $HOME/result.draft ]]; fi
! grep -q 'Input Method crashed' "$HOME/kwin.log" || exit 1
if [[ -n $terminal ]]; then
    echo "OK: $terminal ($route), no preedit or extra CR/LF reached the PTY"
elif [[ -n $search ]]; then
    echo "OK: $search ($route), switches, restyle and text selection"
elif [[ $editor == 1 ]]; then
    echo "OK: Kate ($route), switches, restyle and saved UTF-8"
elif [[ $client == gtk* ]]; then
    echo "OK: KWin $client ($route), switches, restyle, conversion and password bypass"
else
    echo "OK: KWin defaults, Qt ($route), live appearance reload, burst typing, literal keys and password bypass"
fi
TEST
