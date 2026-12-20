# pkgs.callPackage ./platforms/linux { }
# Source allowlist excludes local training corpora, signing keys and build trees.
{ lib, stdenv, cmake, pkg-config, python3, rustc, cargo, rustPlatform, curl, fcitx5, ibus,
  symlinkJoin, qt6, nlohmann_json, libxkbcommon, expat, xkeyboard_config, isocodes, librsvg,
  wayland, wayland-protocols, wayland-scanner, pango, cairo, kdePackages,
  withFcitx5 ? true, withIBus ? true, withDesktop ? false, compatAddons ? [ ],
  desktop ? builtins.pathExists ../../data/desktop.bin,
  spelling ? builtins.pathExists ../../data/spelling.bin }:

assert withFcitx5 || withIBus || withDesktop;
let
  # Never include the legacy Prelude addon in the independent runtime.
  runtime = symlinkJoin {
    name = "prelude-compat-${fcitx5.version}";
    paths = [ fcitx5 ] ++ compatAddons;
  };
  extraLibraries = lib.concatMap (addon: addon.extraLdLibraries or [ ]) compatAddons;
in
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
      ../../prediction/dialogue-zh.bin
      ../../prediction/dialogue-next.bin
      ../../prediction/frequency-zh.bin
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
    ] ++ lib.optional withDesktop ../../android/res/mipmap-xxxhdpi/ic_launcher.png
      ++ lib.optionals desktop [ ../../data/desktop.bin ../../prediction/daily-zh.bin ]
      ++ lib.optionals (desktop && spelling) [ ../../data/spelling.bin ../../prediction/aligned-zh.bin ../../prediction/dialogue-split.onnx ]);
  };
  cmakeDir = "../platforms";
  nativeBuildInputs = [ cmake pkg-config python3 rustc cargo rustPlatform.cargoSetupHook ]
    ++ lib.optionals withDesktop [ qt6.wrapQtAppsHook wayland-scanner ];
  cargoRoot = "platforms";
  cargoDeps = rustPlatform.importCargoLock { lockFile = ../Cargo.lock; };
  env.PRELUDE_CURL = "${lib.getExe curl}";
  buildInputs = lib.optional (withDesktop || withFcitx5) fcitx5 ++ lib.optional withIBus ibus
    ++ lib.optionals withDesktop [
      qt6.qtbase qt6.qtdeclarative qt6.qtwayland nlohmann_json libxkbcommon
      expat xkeyboard_config isocodes librsvg wayland wayland-protocols pango cairo kdePackages.plasma-wayland-protocols
    ];
  dontWrapQtApps = true;
  preFixup = lib.optionalString withDesktop ''
    wrapQtApp "$out/bin/prelude"
    wrapProgram "$out/bin/prelude-service" \
      --set GDK_PIXBUF_MODULE_FILE "$GDK_PIXBUF_MODULE_FILE" \
      ${lib.optionalString (extraLibraries != [ ]) ''--suffix LD_LIBRARY_PATH : "${lib.makeLibraryPath extraLibraries}"''}
  '';
  cmakeFlags = [
    (lib.cmakeBool "PRELUDE_LIGHT" (!desktop))
    (lib.cmakeBool "PRELUDE_FCITX5" withFcitx5)
    (lib.cmakeBool "PRELUDE_IBUS" withIBus)
    (lib.cmakeBool "PRELUDE_DESKTOP" withDesktop)
  ] ++ lib.optionals withDesktop [
    (lib.cmakeFeature "PRELUDE_FCITX_SOURCE" "${fcitx5.src}")
    (lib.cmakeFeature "PRELUDE_COMPAT_PREFIX" "${runtime}")
  ];
  doCheck = true;
  meta = {
    description = "Prelude offline Chinese input method, desktop app and Linux adapters";
    platforms = lib.platforms.linux;
  };
}
