pkgs:
let
  build = pkgs.callPackage ../platforms/linux;
  prelude = build {
    withDesktop = true;
    withFcitx5 = false;
    withIBus = false;
  };
in
{
  inherit prelude;
  prelude-with-addons = pkgs.callPackage ./with-addons.nix { inherit prelude; };
  fcitx5-prelude = build { withIBus = false; };
  ibus-prelude = build { withFcitx5 = false; };
}
