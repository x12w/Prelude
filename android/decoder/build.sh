#!/usr/bin/env bash
# build.sh OUTPUT host | build.sh APK_LIB arm64-v8a [x86_64]
# auto preserves Android's SDK-only path. An explicitly selected Rust build
# must succeed for every ABI. Never hide a compiler or linker error.
set -euo pipefail
test "$#" -ge 2 || { echo "Usage: $0 OUTPUT host|arm64-v8a [x86_64]" >&2; exit 2; }
here=$(cd "$(dirname "$0")" && pwd)
out=${1:?missing decoder output directory}
shift
mode=${PRELUDE_DECODER:-auto}
case "$mode" in
    java|rust|auto) ;;
    *) echo "PRELUDE_DECODER must be auto, rust or java" >&2; exit 2 ;;
esac
compatibility() {
    if [[ "$mode" == rust ]]; then echo "Rust decoder required: $1" >&2; exit 1; fi
    # A stale library would make ART silently use Rust in a Java build.
    # Never remove a previous build from a caller-owned directory.
    for lib in "$out"/{libprelude_decoder.so,libprelude_decoder.dylib,prelude_decoder.dll} "$out"/*/libprelude_decoder.so; do
        if [[ -e "$lib" ]]; then echo "Use a clean decoder output directory: $out" >&2; exit 1; fi
    done
    echo "Prelude decoder: Java ($1)" >&2
    exit 0
}
[[ "$mode" != java ]] || compatibility requested
command -v cargo >/dev/null && command -v rustc >/dev/null || compatibility "missing Rust toolchain"
target_dir=${CARGO_TARGET_DIR:-$here/target}
args=(--locked --release --manifest-path "$here/Cargo.toml" --target-dir "$target_dir")
if [[ "$1" == host ]]; then
    test "$#" == 1 || exit 2
    # Benchmarks are built offline. If the JNI dependencies aren't cached,
    # leave the JDK-only adapter available, unless Rust was required.
    if [[ "$mode" == auto && "${CARGO_NET_OFFLINE:-}" == true ]]; then
        host=$(rustc -vV | awk '/^host:/ {print $2}')
        cargo metadata --format-version 1 --locked --filter-platform "$host" \
            --manifest-path "$here/Cargo.toml" >/dev/null 2>&1 || compatibility "offline JNI dependencies unavailable"
    fi
    cargo build "${args[@]}"
    case "$(uname -s)" in
        Darwin) lib=libprelude_decoder.dylib ;;
        Linux) lib=libprelude_decoder.so ;;
        *) lib=prelude_decoder.dll ;;
    esac
    mkdir -p "$out"
    cp "$target_dir/release/$lib" "$out/"
    echo "Prelude decoder: Rust ($lib)" >&2
    exit 0
fi

ndk=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
if [[ -z "$ndk" ]]; then
    sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/lib/android-sdk}}
    if [[ -d "$sdk/ndk" ]]; then
        ndk=$(find "$sdk/ndk" -maxdepth 1 -mindepth 1 -type d | sort -V | tail -1)
    fi
fi
[[ -d "$ndk/toolchains/llvm/prebuilt" ]] || compatibility "missing NDK"
case "$(uname -s)" in
    Darwin) platform=darwin-x86_64 ;;
    Linux) platform=linux-x86_64 ;;
    *) platform=windows-x86_64 ;;
esac
bin="$ndk/toolchains/llvm/prebuilt/$platform/bin"
target_of() {
    case "$1" in
        arm64-v8a) echo aarch64-linux-android ;;
        x86_64) echo x86_64-linux-android ;;
        *) echo "Unsupported ABI: $1" >&2; return 2 ;;
    esac
}
for abi; do
    target=$(target_of "$abi")
    [[ -x "$bin/${target}26-clang" ]] || compatibility "missing NDK compiler for $target"
    if [[ "${PRELUDE_BUILD_STD:-0}" != 1 ]]; then
        dir=$(rustc --print target-libdir --target "$target")
        compgen -G "$dir/libstd-*.rlib" >/dev/null || compatibility "missing Rust target $target"
    fi
done
if [[ "${PRELUDE_BUILD_STD:-0}" == 1 ]]; then args+=(-Zbuild-std=std,panic_unwind); fi
# Remap compiler diagnostics embedded in the APK. The checkout and the
# developer's Cargo registry can both contain personal directory names.
# Cargo's unit-separator encoding also works with spaces in paths.
android_flags=(
    -C link-arg=-Wl,-z,max-page-size=16384
    -C link-arg=-Wl,-soname,libprelude_decoder.so
    "--remap-path-prefix=$(realpath "$here/../..")=/prelude"
    "--remap-path-prefix=${CARGO_HOME:-$HOME/.cargo}=/cargo"
    "--remap-path-prefix=$(rustc --print sysroot)=/rust"
)
for abi; do
    target=$(target_of "$abi")
    key=$(echo "$target" | tr '[:lower:]-' '[:upper:]_')
    flags_name="CARGO_TARGET_${key}_RUSTFLAGS"
    if [[ -n "${CARGO_ENCODED_RUSTFLAGS+x}" ]]; then
        IFS=$'\x1f' read -r -a extra <<<"$CARGO_ENCODED_RUSTFLAGS"
    else
        read -r -a extra <<<"${RUSTFLAGS:-${!flags_name:-}}"
    fi
    printf -v encoded '%s\x1f' "${extra[@]}" "${android_flags[@]}"
    env "CARGO_TARGET_${key}_LINKER=$bin/${target}26-clang" \
        "CARGO_ENCODED_RUSTFLAGS=${encoded%$'\x1f'}" \
        cargo build "${args[@]}" --target "$target"
    mkdir -p "$out/$abi"
    cp "$target_dir/$target/release/libprelude_decoder.so" "$out/$abi/"
    echo "Prelude decoder: Rust ($abi)" >&2
done
