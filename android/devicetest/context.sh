#!/usr/bin/env bash
# Run only on a disposable, offline emulator with the preview and benchmark APKs.
# A newly configured preview uses Chinese QWERTY for this check.
set -euo pipefail
serial=${1:?pass an explicit emulator serial}
if [[ ${KEY_TIMING:-false} == true && ( ${TIMING:-false} == true || ${COMPOSITION:-false} == true ) ]]; then
    echo "Run the key timing fixture separately" >&2
    exit 2
fi
[[ "$serial" =~ ^emulator-[0-9]+$ ]] || exit 2
fixture_device() { adb -s "$serial" "$@"; }
read_setting() { fixture_device shell settings get "$1" "$2" | tr -d '\r'; }
test "$(fixture_device shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(read_setting global airplane_mode_on)" = 1
ime=com.shurufa.ime.prediction/com.shurufa.ime.ShurufaIME
# Immediately after a fresh install, the package manager can finish
# before the input method service has registered the preview. Do not
# change the device's current IME until the preview is actually present.
for ((attempt=0; attempt<40; attempt++)); do
    if fixture_device shell ime list -a -s | tr -d '\r' | grep -Fx "$ime" >/dev/null; then break; fi
    sleep .2
done
if ((attempt==40)); then
    echo "Preview input method did not register on the test emulator" >&2
    exit 2
fi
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
    # A headless runner may shut down the guest as soon as the test exits.
    # Flush the restored single layout, including the preferences rename.
    if [[ ${COMPOSITION:-false} == true || ${KEY_TIMING:-false} == true ]]; then fixture_device shell sync; fi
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
    -e composition "${COMPOSITION:-false}" -e keyTiming "${KEY_TIMING:-false}" \
    com.shurufa.preview.bench/com.shurufa.ime.ContextBenchmark)
printf '%s\n' "$result"
wait "$watch"
watch=
if [[ ${KEY_TIMING:-false} == true ]]; then
    grep -q 'INSTRUMENTATION_RESULT: p50-p95-key-paint-qwerty-ms=' <<<"$result"
    grep -q 'INSTRUMENTATION_RESULT: p50-p95-key-paint-t9-ms=' <<<"$result"
    exit
fi
grep -q 'INSTRUMENTATION_RESULT: editor=ok' <<<"$result"
if [[ ${COMPOSITION:-false} == true ]]; then
    grep -q 'INSTRUMENTATION_RESULT: composition-editor=ok' <<<"$result"
    grep -q 'INSTRUMENTATION_RESULT: composition-nine=ok' <<<"$result"
fi
