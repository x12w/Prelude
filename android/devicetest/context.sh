#!/usr/bin/env bash
# Run only on a disposable, offline emulator with the preview and benchmark APKs.
# A newly configured preview uses Chinese QWERTY for this check.
set -euo pipefail
serial=${1:?pass an explicit emulator serial}
[[ "$serial" =~ ^emulator-[0-9]+$ ]] || exit 2
fixture_device() { adb -s "$serial" "$@"; }
read_setting() { fixture_device shell settings get "$1" "$2" | tr -d '\r'; }
test "$(fixture_device shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(read_setting global airplane_mode_on)" = 1
ime=com.shurufa.ime.prediction/com.shurufa.ime.ShurufaIME
original=$(read_setting secure default_input_method)
hardware=$(read_setting secure show_ime_with_hard_keyboard)
methods=$(fixture_device shell ime list -s | tr -d '\r')
fallback=$(grep -vxF "$ime" <<<"$methods" | head -1)
test -n "$fallback" && test -n "$original" && test "$original" != null || exit 2
watch=
restore_emulator() {
    if [[ -n "$watch" ]]; then
        kill "$watch" 2>/dev/null || true
        wait "$watch" 2>/dev/null || true
    fi
    fixture_device shell ime set "$original"
    if ! grep -qxF "$ime" <<<"$methods"; then fixture_device shell ime disable "$ime"; fi
    if [[ "$hardware" = null ]]; then
        fixture_device shell settings delete secure show_ime_with_hard_keyboard
    else
        fixture_device shell settings put secure show_ime_with_hard_keyboard "$hardware"
    fi
}
trap restore_emulator EXIT
fixture_device shell ime enable "$ime"
# Instrumentation restarts the target process. Start the IME after the fixture
# has focus so a previous activity cannot receive the test events.
fixture_device shell ime set "$fallback"
fixture_device shell settings put secure show_ime_with_hard_keyboard 1
(
    for ((i=0; i<65; ++i)); do
        if fixture_device shell dumpsys window | grep -E 'mCurrentFocus=.*com.shurufa.preview.bench/.*ContextFixture' >/dev/null; then
            fixture_device shell ime set "$ime"
            exit 0
        fi
        sleep .15
    done
    exit 1
) &
watch=$!
result=$(fixture_device shell am instrument -w -e fixture true -e timing "${TIMING:-false}" \
    com.shurufa.preview.bench/com.shurufa.ime.ContextBenchmark)
printf '%s\n' "$result"
wait "$watch"
watch=
grep -q 'INSTRUMENTATION_RESULT: editor=ok' <<<"$result"
