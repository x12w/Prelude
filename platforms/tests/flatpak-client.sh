#!/usr/bin/env bash
# Called only inside a private home and nested Wayland test session.
# The test runtime sees one disposable fixture directory. No portal, real
# app, host plugins, input socket, persistent overrides or network access.
set -euo pipefail
[[ $XDG_RUNTIME_DIR == "$HOME/runtime" && $WAYLAND_DISPLAY == prelude-test ]]
export FLATPAK_USER_DIR="$HOME/flatpak"
sandbox="$HOME/probe"
mkdir -m 700 "$sandbox"
for suffix in '' .draft .inline .emoji .focus; do
    ln -s "$sandbox/result$suffix" "$HOME/result$suffix"
done
case "$1" in
    gtk3|gtk4)
        runtime=${PRELUDE_TEST_FLATPAK_GTK:-org.gnome.Platform//51}
        cp "$2" "$sandbox/gtk-client.py"
        command=(python3 "$sandbox/gtk-client.py" "${1: -1}")
        ;;
    *)
        runtime=${PRELUDE_TEST_FLATPAK_QT:-org.kde.Platform//6.11}
        cp "$1" "$sandbox/qt-client"
        command=("$sandbox/qt-client" "$sandbox/result")
        ;;
esac
[[ $runtime == org.gnome.Platform//* || $runtime == org.kde.Platform//* ]]
# The inner variables must be expanded by the runtime's shell.
# shellcheck disable=SC2016
exec flatpak run --system --no-a11y-bus --no-documents-portal --no-session-bus \
    --unshare=network --socket=wayland --nofilesystem=host:reset --filesystem="$sandbox" \
    --command=sh "$runtime" -ec '
        test -f /.flatpak-info
        test -S "$XDG_RUNTIME_DIR/$WAYLAND_DISPLAY"
        test ! -e "$XDG_RUNTIME_DIR/prelude/input-v1.sock"
        test ! -e "$2"
        export HOME="$1"
        shift 2
        echo "Prelude isolated client" >&2
        exec "$@"
    ' sh "$sandbox" "$HOME/config/prelude/desktop.json" "${command[@]}"
