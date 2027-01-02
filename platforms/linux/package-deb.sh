#!/usr/bin/env bash
# Build unprivileged in a Debian/Ubuntu userland. The installation prefix is
# /usr, but all installation happens under a private DESTDIR.
set -euo pipefail
dest="${1:-dist/native/deb}"
mkdir -p "$dest"
dest="$(cd "$dest" && pwd)"
root="$(cd "$(dirname "$0")/../.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cd "$work"
# mktemp keeps the staging tree private. Installed directories and DEBIAN
# must be readable by other users even when the builder uses umask 077.
umask 022
arch="$(dpkg --print-architecture)"
multiarch="$(dpkg-architecture -qDEB_HOST_MULTIARCH)"
version="${PRELUDE_DEB_VERSION:-0.1.0~preview7}"
lib="lib/$multiarch"
cmake -C "$root/platforms/linux/deb-options.cmake" -S "$root/platforms" -B build -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX=/usr -DCMAKE_INSTALL_LIBDIR="$lib" \
  -DPRELUDE_WL_PASTE=/usr/bin/wl-paste -DPRELUDE_XCLIP=/usr/bin/xclip \
  -DCMAKE_INSTALL_SYSCONFDIR=/etc -DCMAKE_INSTALL_LIBEXECDIR=libexec
cmake --build build --parallel 4
QT_QPA_PLATFORM=offscreen ctest --test-dir build --output-on-failure

data=prelude-ime-data
cli=prelude-ime-cli
tools=prelude-ime-tools
local_host=prelude-ime-local
clients=prelude-ime-direct
desktop=prelude-ime-desktop
fcitx=fcitx5-prelude
ibus='ibus-prelude'
ibus_client='ibus-prelude-local'

# Stage each registered CMake component once. New components need a
# package owner, and no two packages may own the same file.
mkdir debian
while IFS= read -r component; do
    case "$component" in
        data)        target=$data ;;
        tools)       target=$cli ;;
        gui)         target=$tools ;;
        local)       target=$local_host ;;
        direct)      target=$clients ;;
        session)     target=$desktop ;;
        fcitx5)      target=$fcitx ;;
        ibus)        target=$ibus ;;
        ibus-client) target=$ibus_client ;;
        *) echo "Unpackaged CMake component: $component" >&2; exit 1 ;;
    esac
    mkdir -p "$target/DEBIAN"
    DESTDIR="$work/$target" cmake --install build --component "$component" --strip
    (cd "$target" && find . ! -type d -print) >> debian/paths
done < build/linux/install-components.txt
sort debian/paths | uniq -d > debian/duplicates
if [[ -s debian/duplicates ]]; then
    echo 'Files in multiple packages:' >&2
    cat debian/duplicates >&2
    exit 1
fi
if [[ -d "$desktop/etc" ]]; then
    (cd "$desktop" && find etc -type f -printf '/%p\n' | sort > DEBIAN/conffiles)
fi

# Derive the ABI dependencies from the actual libraries used by this distro.
printf 'Source: prelude-ime\nSection: utils\nPriority: optional\n' > debian/control
deps() {
    dpkg-shlibdeps -O "$@" | sed -n 's/^shlibs:Depends=//p'
}
package() {
    local name="$1" architecture="$2" description="$3" depends="$4"
    local docs="$name/usr/share/doc/$name"
    mkdir -p "$docs"
    cat "$root/LICENSE" "$root/THIRD_PARTY_NOTICES.md" "$root/licenses/native-verifier.txt" > "$docs/copyright"
    if [[ "$name" == "$local_host" ]]; then
        cat "$root/licenses/unifont-OFL-1.1.txt" >> "$docs/copyright"
    fi
    cat > "$name/DEBIAN/control" <<EOF
Package: $name
Version: $version
Section: utils
Priority: optional
Architecture: $architecture
Maintainer: Prelude local build <root@localhost>
Installed-Size: $(du -sk "$name" | cut -f1)
Description: $description
 Offline Pinyin, Wubi and English with optional language packs.
EOF
    if [[ -n "$depends" ]]; then printf 'Depends: %s\n' "$depends" >> "$name/DEBIAN/control"; fi
    if [[ "$name" == "$cli" ]]; then
        # The public launcher and completions moved out of the GUI package.
        printf 'Breaks: %s (<< %s)\nReplaces: %s (<< %s)\n' "$tools" "$version" "$tools" "$version" >> "$name/DEBIAN/control"
    fi
    if [[ "$name" == "$fcitx" || "$name" == "$ibus" || "$name" == "$desktop" ]]; then
        # A minimal desktop may only have Latin fonts. Let an installed
        # CJK family satisfy the recommendation without changing defaults.
        printf 'Recommends: fonts-noto-cjk | fonts-wqy-zenhei | fonts-wqy-microhei, xclip, wl-clipboard\n' >> "$name/DEBIAN/control"
    fi
    (cd "$name" && find . -path ./DEBIAN -prune -o -type f -printf '%P\0' | sort -z | xargs -0 md5sum > DEBIAN/md5sums)
    dpkg-deb --build --root-owner-group -Zxz -z6 "$name" "$dest/"
}

# A terminal installation needs the common launcher and settings, not Qt.
cli_depends="curl, $data (= $version), $(deps "$cli/usr/libexec/prelude-settings")"
package "$data" all "Prelude dictionaries and offline models" ""
package "$cli" "$arch" "Prelude command line and resource manager" "$cli_depends"
desktop_tools=$cli
plugin_depends="$data (= $version)"
if [[ -x "$tools/usr/libexec/prelude-gui" ]]; then
    desktop_tools=$tools
    tools_depends="$cli (= $version), $(deps "$tools/usr/libexec/prelude-gui")"
    tools_depends+=", qml6-module-qtquick, qml6-module-qtquick-controls, qml6-module-qtquick-templates"
    tools_depends+=", qml6-module-qtquick-window, qml6-module-qtquick-layouts, qml6-module-qtquick-shapes"
    tools_depends+=", qml6-module-qtquick-dialogs, qml6-module-qtqml-workerscript, qt6-wayland, qt6-qpa-plugins"
    plugin_depends+=", $tools (= $version)"
    package "$tools" "$arch" "Prelude graphical preferences" "$tools_depends"
fi
if [[ -d "$local_host" ]]; then
    hostlibs="$(deps "$local_host/usr/libexec/prelude-local")"
    test -n "$hostlibs" || exit 1
    package "$local_host" "$arch" "Prelude standalone input service and terminal" "$cli (= $version), $hostlibs"
fi
if [[ -d "$clients" ]]; then
    private="$clients/usr/$lib/prelude"
    # Prefer the staged SONAME to an older installation in the build
    # system's /usr. An embedded RUNPATH otherwise wins over -l alone.
    private_search=("-S$clients" "-l$private" "-x$clients")
    printf 'libprelude-input-client 1 %s\n' "$clients" > debian/shlibs.local
    mapfile -d '' -t modules < <(find "$private" -type f -name '*.so*' -print0)
    clientlibs="$(deps "${private_search[@]}" "${modules[@]}")"
    test -n "$clientlibs" || exit 1
    package "$clients" "$arch" "Prelude display client and optional Qt and GTK adapters" "$local_host (= $version), $clientlibs"
    if [[ -d "$ibus_client" ]]; then
        ibclientlibs="$(deps "${private_search[@]}" "$ibus_client/usr/libexec/prelude-ibus")"
        test -n "$ibclientlibs"
        package "$ibus_client" "$arch" "Prelude socket client for IBus" "$clients (= $version), ibus, $ibclientlibs"
    fi
    if [[ -d "$desktop" ]]; then
        desktoplibs="$(deps "${private_search[@]}" "$desktop/usr/libexec/prelude-global")"
        test -n "$desktoplibs" || exit 1
        package "$desktop" "$arch" "Prelude independent desktop input service" \
            "$clients (= $version), $desktop_tools (= $version), $desktoplibs"
    fi
fi
if [[ -d "$fcitx" ]]; then
    fclibs="$(deps "$fcitx/usr/$lib/fcitx5/libprelude.so")"
    test -n "$fclibs"
    package "$fcitx" "$arch" "Prelude for Fcitx 5" "$plugin_depends, fcitx5, $fclibs"
fi
if [[ -d "$ibus" ]]; then
    iblibs="$(deps "$ibus/usr/libexec/ibus-engine-prelude")"
    test -n "$iblibs"
    package "$ibus" "$arch" "Prelude for IBus" "$plugin_depends, ibus, $iblibs"
fi
