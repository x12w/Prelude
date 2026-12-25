# Expose only the client bridges on the system path. The independent service
# loads its private Fcitx runtime and engines without registering a second
# daemon, D-Bus activation file or login entry.
{
  lib,
  callPackage,
  symlinkJoin,
  fcitx5,
  prelude,
  fcitx5-gtk,
  libsForQt5,
  qt6Packages,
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
  server = bridge "core" fcitx5;
  bridge =
    toolkit: package:
    package.overrideAttrs (old: {
      patches = (old.patches or [ ]) ++ [ ../platforms/linux/desktop/client/fcitx5-${toolkit}.patch ];
      cmakeFlags = (old.cmakeFlags or [ ]) ++ [
        (lib.cmakeFeature "PRELUDE_INCLUDE" "${panel}/include")
        (lib.cmakeFeature "PRELUDE_PANEL" "${panel}/lib/libprelude-panel.so")
      ];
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
    (bridge "qt" libsForQt5.fcitx5-qt)
    (bridge "qt" qt6Packages.fcitx5-qt)
  ];
  # Expose the controller for existing hotkeys, never the second daemon.
  postBuild = ''
    ln -s "${server}/bin/fcitx5-remote" "$out/bin/fcitx5-remote"
  '';
  passthru = { inherit unwrapped addons server; };
  inherit (prelude) meta;
}
