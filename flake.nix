{
  description = "Accur8 Encode: write and read the types of a checkpoint model in msgpack and JSON, in Go, Scala and TypeScript";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixpkgs-unstable";
  };

  outputs = { self, nixpkgs, ... }:
    let
      systems = [ "x86_64-linux" "aarch64-linux" "x86_64-darwin" "aarch64-darwin" ];
      forAllSystems = f: nixpkgs.lib.genAttrs systems (system: f nixpkgs.legacyPackages.${system});
    in {
      devShells = forAllSystems (pkgs: {
        default = pkgs.mkShell {
          packages = [ pkgs.go_1_26 pkgs.gopls pkgs.protobuf pkgs.protoc-gen-go pkgs.jdk21 pkgs.sbt pkgs.nodejs_24 ];
        };
      });
    };
}
