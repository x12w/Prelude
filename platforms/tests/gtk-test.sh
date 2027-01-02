#!/usr/bin/env bash
# Exercise the installed input method in a real GTK 3 or Qt widget. Always isolate
# both the display and session bus before starting a daemon or sending keys.
set -euo pipefail
case "$1" in desktop|fcitx|ibus) ;; *) echo "Usage: $0 desktop|fcitx|ibus" >&2; exit 2;; esac
gtkClient=$(realpath "$(dirname "$0")/gtk-client.py")
export gtkClient
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
unset QT_IM_MODULES PRELUDE_SOCKET DISPLAY WAYLAND_DISPLAY WAYLAND_SOCKET DBUS_SESSION_BUS_ADDRESS IBUS_ADDRESS XAUTHORITY
unset FCITX_CONFIG_HOME FCITX_CONFIG_DIRS FCITX_DATA_HOME
export HOME="$work" XDG_CONFIG_HOME="$work/config" XDG_CACHE_HOME="$work/cache"
export XDG_DATA_HOME="$work/data"
export XDG_RUNTIME_DIR="$work/runtime" IBUS_ADDRESS_FILE="$work/ibus.addr"
export LC_ALL=C.UTF-8 XDG_SESSION_TYPE=x11 GDK_BACKEND=x11 NO_AT_BRIDGE=1 GSETTINGS_BACKEND=memory
mkdir -p "$XDG_CONFIG_HOME/fcitx5" "$XDG_CACHE_HOME"
mkdir -m 700 "$XDG_RUNTIME_DIR"
xvfb-run -a dbus-run-session -- bash -seu -- "$1" <<'TEST'
if [[ $1 == desktop ]]; then
    export GTK_IM_MODULE=fcitx XMODIFIERS=@im=fcitx
    # Exercise the toolkit popup in Xvfb. Production X11 sessions normally
    # use the same renderer through the server-side ClassicUI window.
    if [[ ${PRELUDE_TEST_BRIDGE:-0} == 1 ]]; then export FCITX_X11_USE_CLIENT_SIDE_UI=1; fi
    prelude service start >"$HOME/daemon" 2>&1 &
elif [[ $1 == fcitx ]]; then
    export GTK_IM_MODULE=fcitx XMODIFIERS=@im=fcitx
    cat > "$XDG_CONFIG_HOME/fcitx5/profile" <<'PROFILE'
[Groups/0]
Name=Default
Default Layout=us
DefaultIM=prelude
[Groups/0/Items/0]
Name=keyboard-us
Layout=
[Groups/0/Items/1]
Name=prelude
Layout=
[GroupOrder]
0=Default
PROFILE
    fcitx5 -D --disable=clipboard,notificationitem,notifications,wayland,waylandim,ibusfrontend >"$HOME/daemon" 2>&1 &
else
    export GTK_IM_MODULE=ibus XMODIFIERS=@im=ibus IBUS_ADDRESS="unix:path=$HOME/socket"
    ibus-daemon --address="$IBUS_ADDRESS" --single --emoji-extension=disable \
        --panel=disable --config=disable --cache=none >"$HOME/daemon" 2>&1 &
fi
daemon=$!
gui=
cleanup() {
    if [[ $? -ne 0 ]]; then tail -30 "$HOME/daemon"; fi
    if [[ $gui ]]; then kill "$gui" 2>/dev/null || true; fi
    kill "$daemon" 2>/dev/null || true
    wait || true
}
trap cleanup EXIT
if [[ $1 == desktop ]]; then
    for i in {1..65}; do
        if busctl --user status org.wenxian.Prelude.Service >/dev/null 2>&1; then break; fi
        sleep .1
    done
    for name in org.wenxian.Prelude.Service org.fcitx.Fcitx5; do
        [[ $(busctl --user call org.freedesktop.DBus /org/freedesktop/DBus org.freedesktop.DBus GetConnectionUnixProcessID s "$name") == "u $daemon" ]]
    done
    # Both names must be owned by our process, even with the old addon installed.
    ! grep -q '/libprelude\.so' "/proc/$daemon/maps" || exit 1
    [[ -f $XDG_CONFIG_HOME/prelude/compat/profile && ! -f $XDG_CONFIG_HOME/fcitx5/profile ]]
    rc=0
    timeout 4 prelude service start >"$HOME/duplicate" 2>&1 || rc=$?
    [[ $rc == 2 ]]
fi
# Qt can permanently fall back to direct input if its IBus client starts
# before the isolated daemon has published its socket. A later engine query
# only tells us what the daemon selected, not whether the widget connected.
if [[ $1 == ibus ]]; then
    for i in {1..100}; do
        if [[ -s $IBUS_ADDRESS_FILE && -S $HOME/socket ]]; then break; fi
        sleep .05
    done
    [[ -s $IBUS_ADDRESS_FILE && -S $HOME/socket ]]
    ibus list-engine >/dev/null
fi
if [[ -n ${PRELUDE_QT_CLIENT:-} ]]; then
    QT_QPA_PLATFORM=xcb QT_IM_MODULE=$GTK_IM_MODULE "$PRELUDE_QT_CLIENT" "$HOME/result" &
else
    python3 "$gtkClient" 3 &
fi
gui=$!
window=$(timeout 8 xdotool search --sync --onlyvisible --name '^Prelude (GTK|Qt) test$')
xdotool windowfocus --sync "$window"
# Wait for the widget and its asynchronous input context to obtain focus.
for i in {1..50}; do if [[ -s $HOME/result ]]; then break; fi; sleep .1; done
[[ -s $HOME/result ]]
if [[ $1 != ibus ]]; then
    if [[ $1 == desktop ]] && prelude __complete service | grep -Fxq remote; then
        remote() { prelude service remote "$@"; }
    else
        remote() { fcitx5-remote "$@"; }
    fi
    active() { remote -n; }
    for i in {1..50}; do
        if remote -s prelude && remote -o && [[ $(active) == prelude ]]; then break; fi
        sleep .1
    done
else
    # Some versions return nonzero even after switching. Verify active ID.
    ibus engine prelude || true
    active() { ibus engine; }
fi
for i in {1..50}; do if [[ $(active) == prelude ]]; then break; fi; sleep .1; done
[[ $(active) == prelude ]]
expect_text() {
    local expected=$1
    for i in {1..20}; do
        sleep .1
        if ! kill -0 "$gui" 2>/dev/null; then
            echo "Input client exited while waiting for $expected" >&2
            return 1
        fi
        if [[ $(cat "$HOME/result") == "$expected" ]]; then return; fi
    done
    echo "Expected $expected, got $(cat "$HOME/result")" >&2
    return 1
}
check() {
    local expected=$1
    shift
    [[ $(xdotool getwindowfocus) == "$window" ]]
    xdotool key --delay 50 "$@"
    expect_text "$expected"
}
if [[ -n ${PRELUDE_TEST_PREDICTIONS:-} ]]; then
    # The service, settings CLI and client are three independent processes.
    # Stage a minimal pack in this disposable profile. Never edit the input.
    pack="$HOME/test-pack"
    mkdir "$pack"
    cp "$PRELUDE_TEST_PREDICTIONS"/{pinyin.bin,sentence.bin,links.tsv} "$pack/"
    printf 'wq\t星河工坊\t1000\n' >"$pack/wubi.tsv"
    (cd "$pack" && sha256sum pinyin.bin sentence.bin links.tsv wubi.tsv >prediction.sha256)
    check '你|' ctrl+shift+F9 3 w q space
    xdotool key --delay 50 ctrl+a BackSpace w
    installed=$(prelude settings prediction install "$pack")
    [[ $installed == "prediction $(sha256sum "$pack/prediction.sha256" | cut -d' ' -f1)" ]]
    check '你|' q space
    # The first new composition schedules a loader. Allow that composition
    # to use either snapshot while waiting for actual delivery to the widget.
    await_choice() {
        for i in {1..20}; do
            [[ $(xdotool getwindowfocus) == "$window" ]]
            xdotool key --delay 50 ctrl+a BackSpace w q space
            sleep .15
            if [[ $(cat "$HOME/result") == "$1|" ]]; then return; fi
        done
        echo "Expected $1 after publication, got $(cat "$HOME/result")" >&2
        return 1
    }
    await_choice '星河工坊'
    printf 'bad' >"$pack/wubi.tsv"
    if prelude settings prediction install "$pack" 2>"$HOME/rejected"; then exit 1; fi
    [[ $(prelude settings prediction status) == "$installed" ]]
    check '星河工坊|' ctrl+a BackSpace w q space
    [[ $(prelude settings prediction restore) == 'prediction bundled' ]]
    await_choice '你'
    kill -0 "$daemon"
    echo "OK: $1 applied a local dictionary between compositions, rejected damage and restored bundled data"
    exit 0
fi
if [[ ${PRELUDE_TEST_PASTE:-0} == 1 ]]; then
    # Use only this nested display and a synthetic text selection. The stock
    # installation must not access it, even when the shortcut is pressed.
    mkdir -p "$XDG_DATA_HOME/prelude"
    printf '%s' '验证码 903126，请勿告知他人' | xclip -selection clipboard -in
    check '1|' ctrl+shift+F11 1
    printf '%s\n' '{"version":1,"modes":["pinyin","en","wubi"],"default":"pinyin","clipboard":1,"otp":1}' \
        >"$XDG_DATA_HOME/prelude/desktop-v1.json"
    check '903126|' ctrl+a BackSpace ctrl+shift+F11 1
    printf '%s' '[拥抱][拥抱][拥抱]' | xclip -selection clipboard -in
    check '[拥抱][拥抱][拥抱]|' ctrl+a BackSpace ctrl+shift+F11 1
    mv "$XDG_DATA_HOME/prelude/desktop-v1.json" "$HOME/test-paste"
    check '1|' ctrl+a BackSpace ctrl+shift+F11 1
    check '|' ctrl+a BackSpace
fi
# Temporary method selection must leave the draft untouched on cancel.
check '你好|' n i ctrl+shift+F9 Right Escape h a o space
check '你|' ctrl+a BackSpace ctrl+shift+F9 3 w q space
check '你好|' ctrl+a BackSpace ctrl+shift+F9 1 n i h a o space
check '架构|' ctrl+a BackSpace j i a g o u space
if [[ ${PRELUDE_TEST_LEARN:-0} == 1 ]]; then
    # Only inside this script's disposable profile, display and session bus.
    mkdir -p "$XDG_DATA_HOME/prelude"
    history="$XDG_DATA_HOME/prelude/selections-v1.tsv"
    [[ ! -e $history ]]
    [[ $(prelude settings learn) == 'learn off' ]]
    [[ $(prelude settings adaptive) == 'adaptive on' ]]
    [[ $(prelude settings training) == 'training interval_days=0 approved=0 trained=0 last=0' ]]
    [[ $(prelude settings training weekly) == 'training interval_days=7 approved=0 trained=0 last=0' ]]
    prelude settings training off
    # Probe the first page with learning off. An updated dictionary may
    # change the digit for 加购 without changing the learning contract.
    find_key() {
        local target=$1 digit
        shift
        for digit in {1..9}; do
            [[ $(xdotool getwindowfocus) == "$window" ]] || return 1
            xdotool key --delay 40 Escape ctrl+a BackSpace "$@" "$digit"
            for i in {1..6}; do
                sleep .05
                if [[ $(cat "$HOME/result") == "$target" ]]; then echo "$digit"; return; fi
            done
        done
        echo "No first-page key committed $target" >&2
        return 1
    }
    buy=$(find_key '加购|' j i a g o u)
    single=$(find_key '单|' d a n)
    [[ ! -e $history ]]
    prelude settings learn on
    check '加购|' ctrl+a BackSpace j i a g o u "$buy"
    grep -q $'^pinyin\tjiagou\t加购\t1\t' "$history"
    check '加购|' ctrl+a BackSpace j g space
    check '加购单|' ctrl+a BackSpace j i a g o u d a n 3 "$single"
    grep -q $'^pinyin\tjiagoudan\t加购单\t1\t' "$history"
    check '加购单|' ctrl+a BackSpace j g d space
    prelude settings adaptive off
    check '加购|' ctrl+a BackSpace j i a g o u space
    prelude settings adaptive on
    prelude settings review-only on
    check '架构|' ctrl+a BackSpace j i a g o u space
    prelude settings review-only off
    check '加购单|' ctrl+a BackSpace j g d space
    prelude settings learn off
    mv "$history" "$HOME/saved-choices"
    check '架构|' ctrl+a BackSpace j i a g o u space
    [[ ! -e $history ]]
fi
# Undo the prefix and confirm the exact restored keys. Do not rely on
# the rank of a second prefix, which varies with the installed dictionary.
phrase=(j i n t i a n w a n s h a n g c h i s h e n m e)
check 'jintianwanshangchishenme|' ctrl+a BackSpace "${phrase[@]}" 4 BackSpace Return
check '今天晚上吃什么|' ctrl+a BackSpace "${phrase[@]}" space
check '|' ctrl+a BackSpace
# A panel filter belongs to the input method, never the application.
check '🐖|' ctrl+shift+semicolon p i g 1
check '明|' ctrl+a BackSpace u r i y u e space
check '相|' ctrl+a BackSpace u m u m u 2
check '木|' ctrl+a BackSpace u h s p n 1
check '50|' ctrl+a BackSpace v 1 2 period 5 asterisk 4 space
check '12.5*4=50|' ctrl+a BackSpace v 1 2 period 5 asterisk 4 equal 2
check '你|' ctrl+a BackSpace ctrl+shift+g ctrl+shift+g w q space
check '你好|' ctrl+shift+g ctrl+a BackSpace n i h a o space
check '你好中国|' z h o n g u o space
check '你好中国，|' comma
check '你好中国，|' n i Escape
check '你好中国，国|' ctrl+shift+F12 l g y i
check '你好中国，国你好|' w q v b space
check 'abc|' ctrl+shift+F12 ctrl+a BackSpace Shift_L a b c
check 'abc北京|' Shift_L b e i j i n g 1
check 't|' ctrl+a BackSpace ctrl+shift+e t
check 'thank|' h a n k
check 'thank |' space
check 'thank you |' y o Tab
check 'thank you!|' BackSpace Shift_L exclam Shift_L
check 'good mor|' ctrl+a BackSpace g o o d space m o r
check 'good morx|' x
check 'good mor|' BackSpace
check 'good morning |' Tab
check 'teh|' ctrl+a BackSpace t e h
if [[ -n ${PRELUDE_QT_CLIENT:-} ]]; then
    # Some Qt versions withdraw surrounding-text support between edits.
    # The candidate must then extend "teh" (e.g. "tehran"), never replace it.
    xdotool key Tab
    for i in {1..20}; do
        sleep .1
        if [[ $(cat "$HOME/result") == 'the |' || $(cat "$HOME/result") == 'tehran |' ]]; then break; fi
    done
    [[ $(cat "$HOME/result") == 'the |' || $(cat "$HOME/result") == 'tehran |' ]]
else
    check 'the |' Tab
fi
check 'hel1|' ctrl+a BackSpace h e l 1
check 'hel|' BackSpace
check 'teh|' ctrl+a BackSpace t e h Escape
check 'teh |' ctrl+a BackSpace t e h space Escape
check 'teh 你好|' ctrl+shift+e n i h a o space
# Fourth choice for ni'hao is 你. Return exposes the exact remaining raw keys.
check "ni'hao|" ctrl+a BackSpace n i apostrophe h a o 4 BackSpace Return
check '是|' ctrl+a BackSpace s h i Page_Down Page_Up space
check '人工|' ctrl+a BackSpace r e n g o n g space
save_preferences() {
    local file=$XDG_CONFIG_HOME/prelude/desktop.json
    printf '%s\n' "$1" >"$file.new"
    mv "$file.new" "$file"
}
if [[ $1 == desktop ]]; then
    check '人工1 |' 1 space
    config() {
        save_preferences "$1"
        busctl --user call org.wenxian.Prelude.Service /controller org.fcitx.Fcitx.Controller1 ReloadAddonConfig s prelude
    }
    # Appearance reload during composition must preserve the page, raw
    # keystrokes and selection. Only the private compatibility profile changes.
    check '|' ctrl+a BackSpace n i apostrophe h a o 4
    config '{"style":"mechanical","accent":"bamboo","theme":2,"vertical":true,"fontSize":19}'
    grep -qx 'Theme=prelude-mechanical-bamboo-dark' "$XDG_CONFIG_HOME/prelude/compat/conf/classicui.conf"
    check "ni'hao|" BackSpace Return
    check '|' ctrl+a BackSpace s h i Page_Down
    config '{"style":"liquid","accent":"amber","theme":1,"reduceTransparency":true}'
    grep -qx 'Theme=prelude-liquid-amber-light' "$XDG_CONFIG_HOME/prelude/compat/conf/classicui.conf"
    check '是|' Page_Up space
    config '{"shortcuts":{"nh":"自定义短语"}}'
    check '自定义短语|' ctrl+a BackSpace n h space
    config '{"privateMode":true,"shortcuts":{"nh":"自定义短语"}}'
    check '你好|' ctrl+a BackSpace n h space
    config '{"wubi":true,"vertical":true,"theme":2}'
    check '国|' ctrl+a BackSpace l g y i
    config '{}'
    check '人工|' ctrl+a BackSpace r e n g o n g space
fi
# Test passthrough and typed context separately. After an application-side
# deletion Qt may stop offering its surrounding text to the input method.
check '人工1|' ctrl+semicolon 1
if [[ -z ${PRELUDE_QT_CLIENT:-} ]]; then
    [[ $(cat "$HOME/result.emoji") == application ]]
fi
check '人工智能|' ctrl+a BackSpace r e n g o n g space z h i n e n g space
if command -v prelude >/dev/null; then
    [[ -f $HOME/result.draft && $(prelude settings panel-preedit) == 'panel-preedit off' ]]
    rm "$HOME/result.draft"
    prelude settings panel-preedit on
    check '|' ctrl+a BackSpace n i h a o Left
    check 'nihao|' Return
    check 'nihao|' n i h a o Escape
    check 'nihao你好|' n i h a o space
    [[ ! -e $HOME/result.draft ]]
    if [[ $1 == desktop && ${PRELUDE_TEST_BRIDGE:-0} == 1 ]]; then
        # Check the actual toolkit popup, not just a loaded input module.
        grep -q 'libprelude-panel.so' "/proc/$gui/maps"
        read -r screenWidth screenHeight < <(xdotool getdisplaygeometry)
        click_panel() {
            local id x y w h
            for id in $(xdotool search --onlyvisible --pid "$gui"); do
                [[ $id != "$window" ]] || continue
                read -r x y w h < <(xdotool getwindowgeometry --shell "$id" |
                    awk -F= '/^X=/{x=$2} /^Y=/{y=$2} /^WIDTH=/{w=$2} /^HEIGHT=/{print x,y,w,$2}')
                (( w >= 236 && h >= 70 )) || continue
                (( x >= 0 && y >= 0 && x+w <= screenWidth && y+h <= screenHeight )) || return 1
                case $1 in
                    next) x=$((w-22)); y=19 ;;
                    prev) x=$((w-50)); y=19 ;;
                    first) x=28; y=52 ;;
                esac
                xdotool mousemove --window "$id" "$x" "$y" click 1
                sleep .2
                return 0
            done
            return 1
        }
        check '|' ctrl+a BackSpace n i h a o
        click_panel next
        click_panel first
        xdotool key Return
        sleep .2
        choice=$(cat "$HOME/result")
        [[ $choice == ?*'|' && $choice != '你好|' && $choice != 'nihao|' ]]
        check '|' ctrl+a BackSpace n i h a o
        click_panel next
        click_panel prev
        click_panel first
        expect_text '你好|'
        check 'nihao你好|' ctrl+a BackSpace n i h a o Return n i h a o space
        [[ ! -e $HOME/result.draft ]]
    fi
    prelude settings panel-preedit off
    check 'nihao你好|' n i Escape
    [[ -f $HOME/result.draft ]]
    [[ $(prelude settings undo-pick) == 'undo-pick on' ]]
    prelude settings undo-pick off
    check '你ha|' ctrl+a BackSpace n i apostrophe h a o 4 BackSpace Return
    prelude settings undo-pick on
    check "ni'haom|" ctrl+a BackSpace n i apostrophe h a o 4 m BackSpace Return
    # Shift can be an engine key (IBus) or an alternative trigger (Fcitx).
    # Keep the two preferences different and preserve the surrounding text.
    prelude settings switch raw
    check 'Xnihao|' ctrl+a BackSpace Shift_L shift+x Shift_L n i h a o Shift_L
    check 'Xnihao!|' exclam Shift_L
    prelude settings switch discard
    check 'Xnihao!e|' n i h a o Shift_L e Shift_L
    prelude settings switch first
    check 'Xnihao!e你好|' n i h a o Shift_L Shift_L
    if [[ $1 != ibus ]]; then
        prelude settings close raw
        xdotool key --delay 50 ctrl+a BackSpace n i h a o
        remote -c
        expect_text 'nihao|'
        remote -o
        for i in {1..50}; do if [[ $(active) == prelude ]]; then break; fi; sleep .1; done
        [[ $(active) == prelude ]]
    fi
    check '人工1|' ctrl+a BackSpace r e n g o n g space ctrl+semicolon 1
    check '人工智能|' ctrl+a BackSpace r e n g o n g space z h i n e n g space
fi
if [[ $1 != desktop ]]; then
    # Older standalone users keep both privacy and their original shortcuts
    # when switching to an IBus or Fcitx plugin.
    mkdir -p "$XDG_CONFIG_HOME/prelude"
    save_preferences '{"autoNext":false,"shortcuts":{"wxsr":"自定义短语"}}'
    check '自定义短语|' ctrl+a BackSpace w x s r space
    save_preferences '{"privateMode":true,"shortcuts":{"nh":"自定义短语"}}'
    check '你好|' ctrl+a BackSpace n h space
    save_preferences '{"autoNext":true}'
    check '人工1|' ctrl+a BackSpace r e n g o n g space ctrl+semicolon 1
    check '人工智能|' ctrl+a BackSpace r e n g o n g space z h i n e n g space
fi
if [[ ${PRELUDE_TEST_GUI:-0} == 1 ]]; then
    # The launcher must work from an ordinary framework client with no
    # PRELUDE service or user DBus session outside this temporary display.
    xdotool key --delay 75 ctrl+shift+F10
    settings=$(timeout 8 xdotool search --sync --onlyvisible --name '^闻弦输入法')
    test -n "$settings"
    busctl --user call org.wenxian.Prelude /Window org.wenxian.Prelude.Window Raise
    xdotool windowfocus --sync "$window"
    if [[ $1 != desktop ]]; then
        ! busctl --user status org.wenxian.Prelude.Service >/dev/null 2>&1
    fi
fi
check '人工智能|direct' Tab n i h a o
client="GTK 3"
if [[ -n ${PRELUDE_QT_CLIENT:-} ]]; then client="Qt"; fi
echo "OK: $1 in $client, conversion, English prediction and passthrough, paging, context and password bypass"
TEST
