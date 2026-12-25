#!/usr/bin/env bash
# Usage: dbus-run-session -- bash ibus-test.sh <staged component dir> <test binary>
set -euo pipefail
work=$(mktemp -d)
export HOME="$work" XDG_CONFIG_HOME="$work/config" XDG_CACHE_HOME="$work/cache" XDG_RUNTIME_DIR="$work"
export XDG_DATA_HOME="$work/data"
mkdir -p "$XDG_DATA_HOME/prelude"
export IBUS_COMPONENT_PATH="$1" IBUS_ADDRESS_FILE="$work/ibus.addr"
export PRELUDE_TEST_BUS="$work/socket"
unset IBUS_ADDRESS DISPLAY WAYLAND_DISPLAY
ibus-daemon --single --emoji-extension=disable --panel=disable --config=disable --cache=none \
    --address="unix:path=$work/socket" >"$work/log" 2>&1 &
pid=$!
trap 'kill "$pid" 2>/dev/null || true; wait "$pid" || true; cat "$work/log"; rm -rf "$work"' EXIT
for i in {1..100}; do if [[ -s "$IBUS_ADDRESS_FILE" ]]; then break; fi; sleep .05; done
test -s "$IBUS_ADDRESS_FILE"
"$2"
