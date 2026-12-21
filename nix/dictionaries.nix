# Git deliberately excludes data/. The immutable release contains the five
# source dictionaries (not the desktop models). Never install or run the APK.
{
  fetchurl,
  runCommand,
  python3,
}:
let
  archive = fetchurl {
    name = "prelude-dictionaries-0.2.0.apk";
    url = "https://apps.x12w.com/prelude/app/v1/stable/e51aeb3119084af135a3b0ab9e571c8dbec568b6a32c0e6cc3da9dd5064e8ce0.apk";
    hash = "sha256-5RrrMRkISvE1o7Crnlccjb7FaLajLA5sw9qd1QZOjOA=";
  };
in
runCommand "prelude-dictionaries-0.2.0" { nativeBuildInputs = [ python3 ]; } ''
  python3 - <<'PY'
  from pathlib import Path
  import os
  from zipfile import ZipFile

  out = Path(os.environ["out"])
  out.mkdir()
  with ZipFile("${archive}") as apk:
      for name in ("lexicon.tsv", "wubi.tsv", "bigram.tsv", "en_words.tsv", "en_bigram.tsv"):
          (out / name).write_bytes(apk.read("assets/" + name))
  PY
''
