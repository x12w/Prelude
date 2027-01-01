{
  description = "闻弦 Prelude · Linux input method, desktop settings and NixOS integration";

  inputs.nixpkgs.url = "github:nixos/nixpkgs/nixos-unstable";

  outputs =
    { self, nixpkgs }:
    let
      inherit (nixpkgs) lib;
      forLinux = lib.genAttrs [
        "x86_64-linux"
        "aarch64-linux"
      ];
    in
    {
      overlays.default = final: _: import ./nix/packages.nix final;
      nixosModules = {
        prelude = import ./nix/module.nix;
        default = self.nixosModules.prelude;
        # Prefer the installation over a shared mkDefault (1000) while
        # preserving explicit host choices (100), including other IMEs.
        install = {
          imports = [ self.nixosModules.prelude ];
          i18n.inputMethod.type = lib.mkOverride 900 "prelude";
        };
      };

      packages = forLinux (
        system:
        let
          packages = import ./nix/packages.nix nixpkgs.legacyPackages.${system};
        in
        packages // { default = packages.prelude; }
      );

      apps = forLinux (
        system:
        let
          package = self.packages.${system}.default;
          app = program: {
            type = "app";
            program = "${package}/bin/${program}";
            inherit (package) meta;
          };
        in
        {
          default = app "prelude";
          settings = app "prelude-settings";
          global = {
            type = "app";
            program = "${self.packages.${system}.prelude-global}/bin/prelude-global";
            inherit (self.packages.${system}.prelude-global) meta;
          };
          direct = {
            type = "app";
            program = "${self.packages.${system}.prelude-direct}/bin/prelude-run";
            inherit (self.packages.${system}.prelude-direct) meta;
          };
          local = {
            type = "app";
            program = "${self.packages.${system}.prelude-local}/bin/prelude-local";
            inherit (self.packages.${system}.prelude-local) meta;
          };
        }
      );

      devShells = forLinux (
        system:
        let
          pkgs = nixpkgs.legacyPackages.${system};
          native = self.packages.${system}.prelude;
        in
        {
          global = self.devShells.${system}.default;
          default = pkgs.mkShell {
            inputsFrom = [ native ];
            PRELUDE_DATA = native.dictionaries;
            dontWrapQtApps = true;
          };
          compat = pkgs.mkShell {
            inputsFrom = [
              self.packages.${system}.prelude-compat
              self.packages.${system}.ibus-prelude
            ];
            FCITX_SOURCE = pkgs.fcitx5.src;
            PRELUDE_DATA = native.dictionaries;
            dontWrapQtApps = true;
          };
        }
      );

      checks = forLinux (
        system:
        import ./nix/checks.nix {
          inherit nixpkgs system;
          module = self.nixosModules.default;
          install = self.nixosModules.install;
          packages = self.packages.${system};
        }
      );
      formatter = forLinux (system: nixpkgs.legacyPackages.${system}.nixfmt);
    };
}
