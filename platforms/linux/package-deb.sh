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
arch="$(dpkg --print-architecture)"
multiarch="$(dpkg-architecture -qDEB_HOST_MULTIARCH)"
version="${PRELUDE_DEB_VERSION:-0.1.0~preview3}"
gui="${PRELUDE_SETTINGS_GUI:-ON}"
lib="lib/$multiarch"
cmake -S "$root/platforms" -B build -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX=/usr -DCMAKE_INSTALL_LIBDIR="$lib" \
  -DPRELUDE_WL_PASTE=/usr/bin/wl-paste -DPRELUDE_XCLIP=/usr/bin/xclip \
  -DCMAKE_INSTALL_LIBEXECDIR=libexec -DPRELUDE_SETTINGS_GUI="$gui" -DPRELUDE_LIGHT="${PRELUDE_LIGHT:-OFF}"
cmake --build build --parallel 4
QT_QPA_PLATFORM=offscreen ctest --test-dir build --output-on-failure
DESTDIR="$work/stage" cmake --install build --strip

data=prelude-ime-data
tools=prelude-ime-tools
fcitx=fcitx5-prelude
ibus=ibus-prelude
mkdir -p "$data/usr/share" "$fcitx/usr/$lib" "$fcitx/usr/share" "$ibus/usr/share" debian
mkdir -p "$fcitx/DEBIAN" "$ibus/DEBIAN" "$tools/DEBIAN"
mv stage/usr/share/prelude "$data/usr/share/"
mv stage/usr/share/icons "$data/usr/share/"
mv stage/usr/share/fcitx5 "$fcitx/usr/share/"
mv "stage/usr/$lib/fcitx5" "$fcitx/usr/$lib/"
mv stage/usr/share/ibus "$ibus/usr/share/"
mv stage/usr/libexec "$ibus/usr/"
mkdir -p "$tools/usr"
mv stage/usr/bin "$tools/usr/"
if [[ -x "$tools/usr/bin/prelude" ]]; then
    mkdir -p "$tools/usr/share"
    mv stage/usr/share/applications "$tools/usr/share/"
fi
# A new installation rule must be explicitly assigned to a package.
if find stage -type f -print -quit | grep -q .; then
    echo 'Unpackaged files:' >&2
    find stage -type f >&2
    exit 1
fi

# Derive the ABI dependencies from the actual libraries used by this distro.
printf 'Source: prelude-ime\nSection: utils\nPriority: optional\n' > debian/control
deps() {
    dpkg-shlibdeps -O "$@" | sed -n 's/^shlibs:Depends=//p'
}
package() {
    local name="$1" architecture="$2" description="$3" depends="$4"
    local docs="$name/usr/share/doc/$name"
    mkdir -p "$name/DEBIAN" "$docs"
    cat "$root/LICENSE" "$root/THIRD_PARTY_NOTICES.md" > "$docs/copyright"
    cat > "$name/DEBIAN/control" <<EOF
Package: $name
Version: $version
Section: utils
Priority: optional
Architecture: $architecture
Maintainer: Prelude local build <root@localhost>
Installed-Size: $(du -sk "$name/usr" | cut -f1)
Description: $description
 Offline Pinyin, T9, Wubi and English with optional language packs.
EOF
    if [[ -n "$depends" ]]; then printf 'Depends: %s\n' "$depends" >> "$name/DEBIAN/control"; fi
    if [[ "$name" == "$fcitx" || "$name" == "$ibus" ]]; then
        printf 'Recommends: xclip, wl-clipboard\n' >> "$name/DEBIAN/control"
    fi
    (cd "$name" && find usr -type f -print0 | sort -z | xargs -0 md5sum > DEBIAN/md5sums)
    dpkg-deb --build --root-owner-group -Zxz -z6 "$name" "$dest/"
}

fclibs="$(deps "$fcitx/usr/$lib/fcitx5/libprelude.so")"
iblibs="$(deps "$ibus/usr/libexec/ibus-engine-prelude")"
test -n "$fclibs" && test -n "$iblibs" || exit 1
tools_depends="curl, $data (= $version)"
plugin_depends="$data (= $version)"
if [[ -x "$tools/usr/bin/prelude" ]]; then
    tools_depends+=", $(deps "$tools/usr/bin/prelude-settings" "$tools/usr/bin/prelude")"
    tools_depends+=", qml6-module-qtquick, qml6-module-qtquick-controls, qml6-module-qtquick-templates"
    tools_depends+=", qml6-module-qtquick-window, qml6-module-qtquick-layouts, qml6-module-qtquick-shapes"
    tools_depends+=", qml6-module-qtquick-dialogs, qml6-module-qtqml-workerscript, qt6-wayland, qt6-qpa-plugins"
    plugin_depends+=", $tools (= $version)"
else
    tools_depends+=", $(deps "$tools/usr/bin/prelude-settings")"
fi
package "$data" all "Prelude dictionaries and offline models" ""
package "$tools" "$arch" "Prelude preferences and resource manager" "$tools_depends"
package "$fcitx" "$arch" "Prelude for Fcitx 5" "$plugin_depends, fcitx5, $fclibs"
package "$ibus" "$arch" "Prelude for IBus" "$plugin_depends, ibus, $iblibs"
