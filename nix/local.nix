# Nix evaluates -f directly, without first copying the working directory as
# a flake. Only the pinned nixpkgs input and the package's file sets enter
# the store. This also works in an unpacked tree without Git metadata.
let
  lock = builtins.fromJSON (builtins.readFile ../flake.lock);
  input = lock.nodes.${lock.nodes.root.inputs.nixpkgs}.locked;
  nixpkgs = builtins.getFlake (builtins.flakeRefToString input);
  self = (import ../flake.nix).outputs { inherit self nixpkgs; };
  system = builtins.currentSystem;
in
self.packages.${system}
// {
  devShell = self.devShells.${system}.default;
  compatShell = self.devShells.${system}.compat;
  checks = self.checks.${system};
}
