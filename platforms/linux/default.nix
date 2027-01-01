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
  libsForQt5,
  gtk3,
  gtk4,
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
  glib,
  xcb-imdkit,
  libxcb,
  kdePackages,
  libsysprof-capture ? null,
  withFcitx5 ? false,
  withIBus ? false,
  withDesktop ? false,
  # Match the CMake bundles. An explicit host or client narrows the
  # default, while withSession = true can combine it with the desktop.
  withSession ?
    !(
      withFcitx5
      || withIBus
      || withDesktop
      || args ? withGlobal
      || (args.withDirect or false)
      || (args.withQt5 or false)
    ),
  withGlobal ? withSession,
  withSettings ? withGlobal || withDesktop || withFcitx5 || withIBus,
  withLocal ? withDesktop || withGlobal || withDirect || withQt5 || !(withFcitx5 || withIBus),
  withDirect ? withSession,
  withQt5 ? withGlobal && withDirect,
  compatAddons ? [ ],
  dataDir ? if builtins.pathExists ../../data/lexicon.tsv then ../../data else null,
  desktop ? dataDir != null && builtins.pathExists (dataDir + "/desktop.bin"),
  spelling ? desktop && dataDir != null && builtins.pathExists (dataDir + "/spelling.bin"),
  ignoreUserConfig ? false,
}@args:

assert withFcitx5 || withIBus || withDesktop || withLocal;
assert (withDirect || withQt5 || withGlobal) -> withLocal;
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
  client = withGlobal || withDirect || withQt5;
  graphicalInput = withDesktop || client || withFcitx5 || withIBus;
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
        (sourceFiles ../src/keyboard [ ".rs" ])
        (sourceFiles ../src/local [ ".rs" ])
        (sourceFiles ../src/local/terminal [ ".rs" ])
        (sourceFiles ../src/predictions [ ".rs" ])
        ../../extensions/cases.tsv
        (sourceFiles ../../extensions/examples [ ".tsv" ])
        ../src/ui.tsv
        ../src/prediction-files.tsv
        ../prediction_files.py
        # Run the same drift check as CMake in a full checkout. Only generated
        # constants and the generator itself are needed from other targets.
        ../../common/typing_rules.py
        ../../common/learning_rules.py
        ../../common/keyboard_extensions.py
        ../../common/prediction_components.py
        ../../common/generate.py
        ../../android/src/com/shurufa/ime/ExtensionSpec.java
        ../../android/src/com/shurufa/ime/TypingRules.java
        ../../android/src/com/shurufa/ime/LearningRules.java
        ../../android/src/com/shurufa/ime/PredictionSpec.java
        ../apple/iOS/PREKeyRows.h
        ../prepare.py
        ../assist.py
        ../ink.py
        ../../android/models/hwcnn.onnx
        ../../android/models/hwcnn_chars.txt
        (sourceFiles ../../android/emoji [ ".tsv" ])
        ../../prediction/shapes.tsv
        ../../prediction/hand-readings.tsv
        ../../prediction/aligned-zh.bin
        ../../prediction/dialogue-split.onnx
        ../words.py
        (sourceFiles ../tests [
          ".h"
          ".cpp"
          ".java"
          ".m"
          ".py"
          ".sh"
        ])
        ./CMakeLists.txt
        ./options.cmake
        ./deb-options.cmake
        ./desktop/CMakeLists.txt
        ./direct/CMakeLists.txt
        ./direct/session.cmake
        ./desktop/wayland.cmake
        ./global/CMakeLists.txt
        (sourceFiles ./global [
          ".cpp"
          ".h"
          ".in"
        ])
        (sourceFiles ./direct/protocol [ ".xml" ])
        (sourceFiles ./global/gnome [
          ".js"
          ".json"
        ])
        ./console/unifont-18.0.02.hex.gz
        (sourceFiles ./direct [
          ".cpp"
          ".h"
          ".json"
          ".in"
        ])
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
        (sourceFiles ../../engine/include [
          ".h"
          ".hpp"
        ])
        ../core/Cargo.toml
        ../../engine/decoder/Cargo.toml
        (sourceFiles ../../engine/decoder/src [ ".rs" ])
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
        ../../prediction/t9.txt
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
    python3
    rustc
    cargo
    rustPlatform.cargoSetupHook
  ]
  ++ lib.optional (gui || graphicalInput) pkg-config
  ++ lib.optional gui qt6.wrapQtAppsHook
  ++ lib.optional (withDesktop || withGlobal || withDirect) wayland-scanner;
  cargoRoot = "platforms";
  cargoDeps = rustPlatform.importCargoLock { lockFile = ../Cargo.lock; };
  env.PRELUDE_CURL = "${lib.getExe curl}";
  buildInputs =
    lib.optional (withDesktop || withFcitx5) fcitx5
    ++ lib.optional withIBus ibus
    ++ lib.optionals gui [
      qt6.qtdeclarative
      qt6.qtwayland
      nlohmann_json
    ]
    ++ lib.optionals withDirect [
      gtk3
      gtk4
    ]
    ++ lib.optional (gui || withDirect) qt6.qtbase
    ++ lib.optionals (gui || client) [
      libxkbcommon
      pango
      cairo
      # CMake also asks pkg-config for the private Pango and GLib dependencies.
      fribidi
    ]
    ++ lib.optional ((gui || client) && libsysprof-capture != null) libsysprof-capture
    ++ lib.optionals withGlobal [
      glib
      xcb-imdkit
      libxcb
    ]
    ++ lib.optionals (withDesktop || withGlobal || withDirect) [
      wayland
      wayland-protocols
    ]
    ++ lib.optionals withDesktop [
      expat
      xkeyboard_config
      isocodes
      librsvg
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
    (lib.cmakeFeature "PRELUDE_DATA" (toString dictionaries))
    (lib.cmakeBool "PRELUDE_SPELLING" spelling)
    (lib.cmakeBool "PRELUDE_LIGHT" (!desktop))
    (lib.cmakeBool "PRELUDE_FCITX5" withFcitx5)
    (lib.cmakeBool "PRELUDE_IBUS" withIBus)
    (lib.cmakeBool "PRELUDE_SETTINGS_GUI" gui)
    (lib.cmakeBool "PRELUDE_DESKTOP" withDesktop)
    (lib.cmakeBool "PRELUDE_SESSION" withSession)
    (lib.cmakeBool "PRELUDE_GLOBAL" withGlobal)
    (lib.cmakeBool "PRELUDE_LOCAL" withLocal)
    (lib.cmakeBool "PRELUDE_DIRECT" withDirect)
    (lib.cmakeBool "PRELUDE_DIRECT_QT5" withQt5)
  ]
  ++ lib.optionals graphicalInput [
    (lib.cmakeFeature "PRELUDE_WL_PASTE" "${wl-clipboard}/bin/wl-paste")
    (lib.cmakeFeature "PRELUDE_XCLIP" "${xclip}/bin/xclip")
  ]
  # Expose Qt 5 only to CMake. Importing its setup hook alongside Qt 6
  # would mix incompatible Qt search paths in the settings wrapper.
  ++ lib.optional withQt5 (lib.cmakeFeature "CMAKE_PREFIX_PATH" "${lib.getDev libsForQt5.qtbase}")
  ++ lib.optionals withDesktop [
    (lib.cmakeFeature "PRELUDE_FCITX_SOURCE" "${fcitx5.src}")
    (lib.cmakeFeature "PRELUDE_COMPAT_PREFIX" "${runtime}")
  ];
  doCheck = true;
  passthru = {
    withSettings = gui;
    inherit
      dictionaries
      withDesktop
      withGlobal
      withLocal
      withDirect
      withQt5
      withIBus
      withFcitx5
      ;
  };
  meta = {
    description = "Prelude offline Chinese input method, desktop app and Linux adapters";
    mainProgram =
      if withGlobal then
        "prelude-global"
      else if withDirect || withQt5 then
        "prelude-run"
      else if gui then
        "prelude"
      else if withLocal then
        "prelude-local"
      else
        "prelude-settings";
    isIbusEngine = withIBus;
    platforms = lib.platforms.linux;
  };
}
