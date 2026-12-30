# pkgs.callPackage ./platforms/linux { }
# For a non-Git working directory, use nix build -f nix/local.nix default.
# A path: flake is copied before any package source filters run.
{
  lib,
  stdenv,
  callPackage,
  cmake,
  pkg-config,
  python3,
  rustc,
  cargo,
  rustPlatform,
  curl,
  fcitx5,
  ibus,
  symlinkJoin,
  wl-clipboard,
  xclip,
  qt6,
  nlohmann_json,
  libxkbcommon,
  expat,
  xkeyboard_config,
  isocodes,
  librsvg,
  wayland,
  wayland-protocols,
  wayland-scanner,
  pango,
  fribidi,
  cairo,
  kdePackages,
  libsysprof-capture ? null,
  withFcitx5 ? true,
  withIBus ? true,
  withDesktop ? false,
  withSettings ? true,
  compatAddons ? [ ],
  dataDir ? if builtins.pathExists ../../data/lexicon.tsv then ../../data else null,
  desktop ? dataDir != null && builtins.pathExists (dataDir + "/desktop.bin"),
  spelling ? desktop && dataDir != null && builtins.pathExists (dataDir + "/spelling.bin"),
  ignoreUserConfig ? false,
}:

assert withFcitx5 || withIBus || withDesktop;
assert lib.assertMsg (
  !desktop || dataDir != null
) "The WX05 desktop model requires a source export or an explicit dataDir.";
let
  # An offline source export includes the larger models. A Git checkout
  # instead builds the compact model with pinned, public dictionaries.
  dataFiles = [
    "lexicon.tsv"
    "bigram.tsv"
    "wubi.tsv"
    "en_words.tsv"
    "en_bigram.tsv"
  ]
  ++ lib.optional desktop "desktop.bin"
  ++ lib.optional (desktop && spelling) "spelling.bin";
  dictionaries =
    if dataDir == null then
      callPackage ../../nix/dictionaries.nix { }
    else
      let
        files = builtins.readDir dataDir;
        missing = lib.filter (file: (files.${file} or null) != "regular") dataFiles;
      in
      assert lib.assertMsg (
        missing == [ ]
      ) "Prelude needs regular files in dataDir. Missing: ${lib.concatStringsSep ", " missing}";
      # Accept both a source subdirectory and a locked non-flake input's
      # store path. The filter never descends into training directories.
      builtins.path {
        name = "source";
        path = dataDir;
        filter = file: type: type == "regular" && builtins.elem (baseNameOf file) dataFiles;
      };
  # Never include the legacy Prelude addon in the independent runtime.
  runtime = symlinkJoin {
    name = "prelude-compat-${fcitx5.version}";
    paths = [ fcitx5 ] ++ compatAddons;
  };
  gui = withDesktop || withSettings;
  extraLibraries = lib.concatMap (addon: addon.extraLdLibraries or [ ]) compatAddons;
  # Keep file selection shallow even when a developer puts a build tree
  # under a source directory. Do not import symlinks or arbitrary sidecars.
  sourceFiles =
    dir: suffixes:
    let
      selected = lib.filterAttrs (
        name: type: type == "regular" && lib.any (suffix: lib.hasSuffix suffix name) suffixes
      ) (builtins.readDir dir);
    in
    lib.fileset.unions (map (name: dir + "/${name}") (builtins.attrNames selected));
in
stdenv.mkDerivation {
  pname = "prelude-input-method";
  version = "0.1.0";
  src = lib.fileset.toSource {
    root = ../..;
    fileset = lib.fileset.unions (
      [
        ../CMakeLists.txt
        ../Cargo.toml
        ../Cargo.lock
        (sourceFiles ../src [ ".rs" ])
        ../src/ui.tsv
        ../prepare.py
        ../assist.py
        ../ink.py
        ../../android/models/hwcnn.onnx
        ../../android/models/hwcnn_chars.txt
        (sourceFiles ../../android/emoji [ ".tsv" ])
        ../../android/src/com/shurufa/ime/Kaomoji.java
        ../../android/src/com/shurufa/ime/SymbolCandidates.java
        ../../android/src/com/shurufa/ime/SymbolNames.java
        ../../prediction/shapes.tsv
        ../../prediction/hand-readings.tsv
        ../../prediction/aligned-zh.bin
        ../../prediction/dialogue-split.onnx
        ../words.py
        (sourceFiles ../tests [
          ".cpp"
          ".java"
          ".m"
          ".py"
          ".sh"
        ])
        ./CMakeLists.txt
        ./desktop/CMakeLists.txt
        ./desktop/theme/catalog.json
        ./desktop/theme/presets.json
        ./desktop/theme/catalog.cmake
        (sourceFiles ./. [
          ".cpp"
          ".h"
          ".in"
          ".conf"
          ".sh"
        ])
        (sourceFiles ./desktop [
          ".cpp"
          ".h"
          ".in"
          ".qml"
        ])
        (sourceFiles ./desktop/client [
          ".cpp"
          ".h"
        ])
        (sourceFiles ./desktop/theme [
          ".in"
          ".jpg"
        ])
        (sourceFiles ../../engine/include [ ".h" ])
        ../core/Cargo.toml
        (sourceFiles ../../engine/src [ ".rs" ])
        (sourceFiles ../../engine/src/native [ ".rs" ])
        (sourceFiles ../../engine/src/bin [ ".rs" ])
        ../../training/languages/english_pack.py
        ../../android/models/en-slots.bin
        ../../android/models/keys.onnx
        ../../prediction/daily-en.bin
        ../../android/models/prediction.sha256
        ../../android/res/mipmap-mdpi/ic_launcher.png
        ../../android/res/mipmap-xhdpi/ic_launcher.png
        ../../prediction/context.tsv
        ../../prediction/common.tsv
        ../../prediction/exact-zh.bin
        ../../prediction/chat-spellings.bin
        ../../prediction/dialogue-zh.bin
        ../../prediction/fields-zh.bin
        ../../prediction/dialogue-next.bin
        ../../prediction/classics.bin
        ../../prediction/frequency-zh.bin
        ../../prediction/exclusions.txt
        ../../prediction/homophones.txt
        ../../prediction/official.tsv
        ../../prediction/rare.tsv
        ../../prediction/sentence.bin
        ../../prediction/spellings.tsv
        ../../prediction/syllables.txt
        ../../prediction/words.tsv
        ../../LICENSE
        ../../THIRD_PARTY_NOTICES.md
        (sourceFiles ../../licenses [ ".txt" ])
      ]
      ++ lib.optional gui ../../android/res/mipmap-xxxhdpi/ic_launcher.png
      ++ lib.optional desktop ../../prediction/daily-zh.bin
    );
  };
  cmakeDir = "../platforms";
  nativeBuildInputs = [
    cmake
    pkg-config
    python3
    rustc
    cargo
    rustPlatform.cargoSetupHook
  ]
  ++ lib.optional gui qt6.wrapQtAppsHook
  ++ lib.optional withDesktop wayland-scanner;
  cargoRoot = "platforms";
  cargoDeps = rustPlatform.importCargoLock { lockFile = ../Cargo.lock; };
  env.PRELUDE_CURL = "${lib.getExe curl}";
  buildInputs =
    lib.optional (withDesktop || withFcitx5) fcitx5
    ++ lib.optional withIBus ibus
    ++ lib.optionals gui [
      qt6.qtbase
      qt6.qtdeclarative
      qt6.qtwayland
      nlohmann_json
      libxkbcommon
      pango
      cairo
      # CMake also asks pkg-config for the private Pango and GLib dependencies.
      fribidi
    ]
    ++ lib.optional (gui && libsysprof-capture != null) libsysprof-capture
    ++ lib.optionals withDesktop [
      expat
      xkeyboard_config
      isocodes
      librsvg
      wayland
      wayland-protocols
      kdePackages.plasma-wayland-protocols
    ];
  dontWrapQtApps = true;
  preFixup =
    lib.optionalString gui ''
      wrapQtApp "$out/bin/prelude"
    ''
    + lib.optionalString withDesktop ''
      wrapProgram "$out/bin/prelude-service" \
        ${lib.optionalString ignoreUserConfig "--set SKIP_FCITX_USER_PATH 1"} \
        --set GDK_PIXBUF_MODULE_FILE "$GDK_PIXBUF_MODULE_FILE" \
        ${lib.optionalString (
          extraLibraries != [ ]
        ) ''--suffix LD_LIBRARY_PATH : "${lib.makeLibraryPath extraLibraries}"''}
    '';
  cmakeFlags = [
    (lib.cmakeFeature "PRELUDE_WL_PASTE" "${wl-clipboard}/bin/wl-paste")
    (lib.cmakeFeature "PRELUDE_XCLIP" "${xclip}/bin/xclip")
    (lib.cmakeFeature "PRELUDE_DATA" (toString dictionaries))
    (lib.cmakeBool "PRELUDE_SPELLING" spelling)
    (lib.cmakeBool "PRELUDE_LIGHT" (!desktop))
    (lib.cmakeBool "PRELUDE_FCITX5" withFcitx5)
    (lib.cmakeBool "PRELUDE_IBUS" withIBus)
    (lib.cmakeBool "PRELUDE_SETTINGS_GUI" gui)
    (lib.cmakeBool "PRELUDE_DESKTOP" withDesktop)
  ]
  ++ lib.optionals withDesktop [
    (lib.cmakeFeature "PRELUDE_FCITX_SOURCE" "${fcitx5.src}")
    (lib.cmakeFeature "PRELUDE_COMPAT_PREFIX" "${runtime}")
  ];
  doCheck = true;
  passthru = {
    inherit
      dictionaries
      withDesktop
      withIBus
      withFcitx5
      ;
  };
  meta = {
    description = "Prelude offline Chinese input method, desktop app and Linux adapters";
    mainProgram = if gui then "prelude" else "prelude-settings";
    isIbusEngine = withIBus;
    platforms = lib.platforms.linux;
  };
}
