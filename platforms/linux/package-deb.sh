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
version="${PRELUDE_DEB_VERSION:-0.1.0~preview1}"
lib="lib/$multiarch"
cmake -S "$root/platforms" -B build -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX=/usr -DCMAKE_INSTALL_LIBDIR="$lib" \
  -DCMAKE_INSTALL_LIBEXECDIR=libexec -DPRELUDE_LIGHT="${PRELUDE_LIGHT:-OFF}"
cmake --build build --parallel 4
ctest --test-dir build --output-on-failure
DESTDIR="$work/stage" cmake --install build --strip

data=prelude-ime-data
tools=prelude-ime-tools
fcitx=fcitx5-prelude
ibus=ibus-prelude
mkdir -p "$data/usr/share" "$fcitx/usr/$lib" "$fcitx/usr/share" "$ibus/usr/share" debian
mkdir -p "$fcitx/DEBIAN" "$ibus/DEBIAN"
mv stage/usr/share/prelude "$data/usr/share/"
mv stage/usr/share/icons "$data/usr/share/"
mv stage/usr/share/fcitx5 "$fcitx/usr/share/"
mv "stage/usr/$lib/fcitx5" "$fcitx/usr/$lib/"
mv stage/usr/share/ibus "$ibus/usr/share/"
mv stage/usr/libexec "$ibus/usr/"
mkdir -p "$tools/usr"
mv stage/usr/bin "$tools/usr/"

# Derive the ABI dependencies from the actual libraries used by this distro.
printf 'Source: prelude-ime\nSection: utils\nPriority: optional\n' > debian/control
deps() {
    dpkg-shlibdeps -O -e"$1" | sed -n 's/^shlibs:Depends=//p'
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
 Offline Mandarin pinyin, Wubi 86 and English input method. Local preview build.
EOF
    if [[ -n "$depends" ]]; then printf 'Depends: %s\n' "$depends" >> "$name/DEBIAN/control"; fi
    (cd "$name" && find usr -type f -print0 | sort -z | xargs -0 md5sum > DEBIAN/md5sums)
    dpkg-deb --build --root-owner-group -Zxz -z6 "$name" "$dest/"
}

fclibs="$(deps "$fcitx/usr/$lib/fcitx5/libprelude.so")"
iblibs="$(deps "$ibus/usr/libexec/ibus-engine-prelude")"
test -n "$fclibs" && test -n "$iblibs" || exit 1
package "$data" all "Prelude dictionaries and offline models" ""
package "$tools" "$arch" "Prelude settings and English resource updater" "curl, $(deps "$tools/usr/bin/prelude-settings")"
package "$fcitx" "$arch" "Prelude for Fcitx 5" "$data (= $version), fcitx5, $fclibs"
package "$ibus" "$arch" "Prelude for IBus" "$data (= $version), ibus, $iblibs"
