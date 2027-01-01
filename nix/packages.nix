pkgs:
let
  build = pkgs.callPackage ../platforms/linux;
  prelude = build { };
  compat = build {
    withDesktop = true;
    withDirect = true;
  };
in
{
  inherit prelude;
  prelude-global = prelude;
  prelude-compat = compat;
  prelude-local = build { withSession = false; };
  prelude-direct = build { withDirect = true; };
  prelude-session = build {
    withSettings = false;
    withSession = true;
  };
  prelude-with-addons = pkgs.callPackage ./with-addons.nix { prelude = compat; };
  fcitx5-prelude = build { withFcitx5 = true; };
  ibus-prelude = build { withIBus = true; };
}
