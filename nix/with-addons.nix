# Expose only the client bridges on the system path. The independent service
# loads its private Fcitx runtime and engines without registering a second
# daemon, D-Bus activation file or login entry.
{
  lib,
  callPackage,
  symlinkJoin,
  writeShellScriptBin,
  fcitx5,
  prelude,
  fcitx5-gtk,
  libsForQt5,
  qt6Packages,
  wayland,
  wayland-protocols,
  wayland-scanner,
  addons ? [ ],
  ignoreUserConfig ? false,
}:
let
  unwrapped = prelude.override {
    compatAddons = addons;
    fcitx5 = server;
    inherit ignoreUserConfig;
  };
  # Wayland popup placement belongs to the application. XIM and clients
  # without a popup protocol use the private server's ClassicUI instead.
  # Both reuse the renderer without changing the global Fcitx packages.
  panel = callPackage ../platforms/linux/desktop/client { };
  gtkLayer = lib.fileset.toSource {
    root = ../platforms/linux/desktop;
    fileset = lib.fileset.unions [
      ../platforms/linux/desktop/wayland.cmake
      ../platforms/linux/desktop/panel_scale.cpp
      ../platforms/linux/desktop/panel_scale.h
      ../platforms/linux/desktop/panel_buffer.h
      ../platforms/linux/desktop/client/gtk3_layer.cpp
      ../platforms/linux/desktop/client/prelude-gtk-popup.h
      ../platforms/linux/desktop/client/prelude-popup.h
    ];
  };
  server = bridge "core" fcitx5;
  qt5Bridge = bridge "qt" libsForQt5.fcitx5-qt;
  qt6Bridge = bridge "qt" qt6Packages.fcitx5-qt;
  # A process-local alternative to changing the login environment. Qt 5
  # and older Qt 6 only read the single input method name.
  launchQt = writeShellScriptBin "prelude-qt" ''
    set -eu
    plugins="${qt6Bridge}/${qt6Packages.qtbase.qtPluginPrefix}"
    if [[ "''${1-}" == --qt5 ]]; then
      plugins="${qt5Bridge}/${libsForQt5.qtbase.qtPluginPrefix}"
      shift
    fi
    if [[ "''${1-}" == -- ]]; then shift; fi
    if [[ $# == 0 || "''${1-}" == --help ]]; then
      echo "Usage: prelude-qt [--qt5] [--] PROGRAM [ARG ...]"
      exit 0
    fi
    export QT_PLUGIN_PATH="$plugins''${QT_PLUGIN_PATH:+:$QT_PLUGIN_PATH}"
    export QT_IM_MODULE=prelude QT_IM_MODULES='prelude;fcitx'
    exec "$@"
  '';
  bridge =
    toolkit: package:
    package.overrideAttrs (old: {
      nativeBuildInputs =
        (old.nativeBuildInputs or [ ]) ++ lib.optional (toolkit == "gtk") wayland-scanner;
      buildInputs =
        (old.buildInputs or [ ])
        ++ lib.optionals (toolkit == "gtk") [
          wayland
          wayland-protocols
        ];
      patches = (old.patches or [ ]) ++ [ ../platforms/linux/desktop/client/fcitx5-${toolkit}.patch ];
      cmakeFlags =
        (old.cmakeFlags or [ ])
        ++ [
          (lib.cmakeFeature "PRELUDE_INCLUDE" "${panel}/include")
          (lib.cmakeFeature "PRELUDE_PANEL" "${panel}/lib/libprelude-panel.so")
        ]
        ++ lib.optional (toolkit == "gtk") (lib.cmakeFeature "PRELUDE_SCALE_SOURCE" (toString gtkLayer));
    });
in
assert lib.assertMsg (prelude.withDesktop or true
) "Use the standalone Prelude package for i18n.inputMethod.prelude.package.";
assert lib.assertMsg (lib.all (
  addon: (addon.pname or "") != "prelude-input-method"
) addons) "Prelude is already built into the service. Only add other engines to prelude.addons.";
symlinkJoin {
  name = "prelude-with-addons-${prelude.version}";
  paths = [
    unwrapped
    panel
    (bridge "gtk" fcitx5-gtk)
    qt5Bridge
    qt6Bridge
    launchQt
  ];
  # Expose the controller for existing hotkeys, never the second daemon.
  postBuild = ''
    ln -s "${server}/bin/fcitx5-remote" "$out/bin/fcitx5-remote"
  '';
  passthru = { inherit unwrapped addons server; };
  inherit (prelude) meta;
}
