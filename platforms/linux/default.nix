# pkgs.callPackage ./platforms/linux { }
# Source allowlist excludes local training corpora, signing keys and build trees.
{ lib, stdenv, cmake, pkg-config, python3, rustc, cargo, rustPlatform, curl, fcitx5, ibus,
  withFcitx5 ? true, withIBus ? true,
  desktop ? builtins.pathExists ../../data/desktop.bin,
  spelling ? builtins.pathExists ../../data/spelling.bin }:

assert withFcitx5 || withIBus;
stdenv.mkDerivation {
  pname = "prelude-input-method";
  version = "0.1.0";
  src = lib.fileset.toSource {
    root = ../..;
    fileset = lib.fileset.unions ([
      ../CMakeLists.txt
      ../Cargo.toml
      ../Cargo.lock
      ../src
      ../prepare.py
      ../words.py
      ../tests
      ./.
      ../../engine/include
      ../core/Cargo.toml
      ../../engine/src
      ../../training/languages/english_pack.py
      ../../data/en_words.tsv
      ../../data/en_bigram.tsv
      ../../android/models/en-slots.bin
      ../../android/models/keys.onnx
      ../../prediction/daily-en.bin
      ../../data/lexicon.tsv
      ../../data/bigram.tsv
      ../../data/wubi.tsv
      ../../android/models/prediction.sha256
      ../../android/res/mipmap-mdpi/ic_launcher.png
      ../../android/res/mipmap-xhdpi/ic_launcher.png
      ../../prediction/context.tsv
      ../../prediction/chat-spellings.bin
      ../../prediction/exclusions.txt
      ../../prediction/official.tsv
      ../../prediction/rare.tsv
      ../../prediction/sentence.bin
      ../../prediction/spellings.tsv
      ../../prediction/syllables.txt
      ../../prediction/words.tsv
      ../../LICENSE
      ../../THIRD_PARTY_NOTICES.md
      ../../licenses
    ] ++ lib.optionals desktop [ ../../data/desktop.bin ../../prediction/daily-zh.bin ]
      ++ lib.optionals (desktop && spelling) [ ../../data/spelling.bin ../../prediction/aligned-zh.bin ]);
  };
  cmakeDir = "../platforms";
  nativeBuildInputs = [ cmake pkg-config python3 rustc cargo rustPlatform.cargoSetupHook ];
  cargoRoot = "platforms";
  cargoDeps = rustPlatform.importCargoLock { lockFile = ../Cargo.lock; };
  env.PRELUDE_CURL = "${lib.getExe curl}";
  buildInputs = lib.optional withFcitx5 fcitx5 ++ lib.optional withIBus ibus;
  cmakeFlags = [
    (lib.cmakeBool "PRELUDE_LIGHT" (!desktop))
    (lib.cmakeBool "PRELUDE_FCITX5" withFcitx5)
    (lib.cmakeBool "PRELUDE_IBUS" withIBus)
  ];
  doCheck = true;
  meta = {
    description = "Prelude offline Chinese input method for Fcitx 5 and IBus";
    platforms = lib.platforms.linux;
  };
}
