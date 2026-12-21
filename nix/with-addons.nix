# Expose only the client bridges on the system path. The independent service
# loads its private Fcitx runtime and engines without registering a second
# daemon, D-Bus activation file or login entry.
{
  lib,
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
    inherit ignoreUserConfig;
  };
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
    fcitx5-gtk
    libsForQt5.fcitx5-qt
    qt6Packages.fcitx5-qt
  ];
  # Expose the controller for existing hotkeys, never the second daemon.
  postBuild = ''
    ln -s "${fcitx5}/bin/fcitx5-remote" "$out/bin/fcitx5-remote"
  '';
  passthru = { inherit unwrapped addons; };
  inherit (prelude) meta;
}
