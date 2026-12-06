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
      devShells = forAllSystems (pkgs: rec {
        default = pkgs.mkShell {
          packages = [ pkgs.go_1_26 pkgs.gopls pkgs.protobuf pkgs.protoc-gen-go pkgs.jdk21 pkgs.sbt pkgs.nodejs_24 pkgs.python3 ];
        };
        # The TypeScript library's tests in Chromium, Firefox and WebKit (ts/browser/run.ts). playwright-core in
        # ts/package.json is held to the version of these browsers.
        browser = pkgs.mkShell ({
          inputsFrom = [ default ];
          PLAYWRIGHT_BROWSERS_PATH = "${pkgs.playwright-driver.browsers}";
          PLAYWRIGHT_SKIP_VALIDATE_HOST_REQUIREMENTS = "true";
        } // pkgs.lib.optionalAttrs pkgs.stdenv.hostPlatform.isLinux {
          # WebKit draws through EGL, and on a Linux that is not NixOS finds no driver it can load: nixpkgs' Mesa,
          # which draws in software where there is no GPU.
          __EGL_VENDOR_LIBRARY_DIRS = "${pkgs.mesa}/share/glvnd/egl_vendor.d";
          LIBGL_DRIVERS_PATH = "${pkgs.mesa}/lib/dri";
          GBM_BACKENDS_PATH = "${pkgs.mesa}/lib/gbm";
        });
      });
    };
}
