#!/usr/bin/env bash
# Exercise the non-flake entry point outside Git using only synthetic secrets.
set -euo pipefail
umask 077
root=$(cd -P -- "$(dirname -- "$0")/.." && pwd)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
src=$(nix eval --raw -f "$root/nix/local.nix" prelude.src)
cp -R --no-preserve=mode "$src/." "$work/"
mkdir -p "$work/nix" "$work/data"
cp "$root"/flake.{lock,nix} "$work/"
cp "$root"/nix/*.nix "$work/nix/"
cp "$root/platforms/linux/default.nix" "$work/platforms/linux/"
cd "$work"
# Exercise the full model layout even when starting from a lightweight checkout.
touch prediction/daily-zh.bin
for name in lexicon.tsv bigram.tsv en_words.tsv en_bigram.tsv wubi.tsv desktop.bin spelling.bin; do
  printf '%s\n' "$name" > "data/$name"
done
inputs() {
  for attr in prelude.src prelude.dictionaries devShell.drvPath; do
    nix eval --raw -f nix/local.nix "$attr"
    echo
  done
}
before=$(inputs)
mkdir -p release-signing data/daily dist server output platforms/linux/build
for file in release-signing/{prelude-release.jks,password} data/daily/preview.jks \
            android/endpoints.properties dist/example.apk server/.env output/model.bin \
            engine/src/key.pem platforms/linux/password platforms/linux/build/extra.cpp; do
  printf 'not a key\n' > "$file"
done
ln -s ../../release-signing/password platforms/linux/link.cpp
after=$(inputs)
if [[ "$after" != "$before" ]]; then
  echo 'Local source selection included an unrelated file.' >&2
  exit 1
fi
mv data/desktop.bin data/daily/model
ln -s daily/model data/desktop.bin
if nix eval --raw -f nix/local.nix prelude.dictionaries > /dev/null 2>error; then
  echo 'The local dictionary loader accepted a symlink.' >&2
  exit 1
fi
grep -q 'regular files.*desktop.bin' error
echo 'Local source, dictionary and development shell checks passed.'
