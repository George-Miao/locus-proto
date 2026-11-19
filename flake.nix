{
  description = "Locus development shell";

  inputs = {
    nixpkgs.url = "nixpkgs";
    flake-utils.url = "github:numtide/flake-utils";
    devshell = {
      url = "github:numtide/devshell";
      inputs.nixpkgs.follows = "nixpkgs";
    };
    rust-overlay = {
      url = "github:oxalica/rust-overlay";
      inputs.nixpkgs.follows = "nixpkgs";
    };
    uf2 = {
      url = "github:microsoft/uf2";
      flake = false;
    };
  };

  outputs =
    {
      nixpkgs,
      flake-utils,
      devshell,
      rust-overlay,
      uf2,
      ...
    }:
    flake-utils.lib.eachSystem
      [
        "aarch64-darwin"
        "aarch64-linux"
        "x86_64-linux"
      ]
      (
        system:
        let
          pkgs = import nixpkgs {
            inherit system;
            config.allowUnfree = true;
            config.android_sdk.accept_license = true;
            overlays = [ rust-overlay.overlays.default ];
          };
          rustToolchain = pkgs.rust-bin.stable.latest.minimal.override {
            extensions = [
              "clippy"
              "llvm-tools-preview"
              "rust-analyzer"
              "rust-src"
              "rustfmt"
            ];
            targets = [
              "thumbv7em-none-eabihf"
            ];
          };
          uf2conv = pkgs.writeShellApplication {
            name = "uf2conv";
            text = ''
              exec ${pkgs.python3}/bin/python3 ${uf2}/utils/uf2conv.py "$@"
            '';
          };
          cadPython = pkgs.python314;
          cadLibraries = with pkgs; [
            stdenv.cc.cc.lib
            expat
            libGL
            libX11
            zlib
          ];
          androidSdk =
            (pkgs.androidenv.composeAndroidPackages {
              platformVersions = [ "37.0" ];
              buildToolsVersions = [ "37.0.0" ];
              includeEmulator = false;
            }).androidsdk;
          sdkHome = "${androidSdk}/libexec/android-sdk";
        in
        {
          devShells.android = devshell.legacyPackages.${system}.mkShell {
            devshell.packages = [
              pkgs.jdk17
              androidSdk
            ];
            env = [
              {
                name = "ANDROID_HOME";
                value = sdkHome;
              }
              {
                name = "JAVA_HOME";
                value = pkgs.jdk17.home;
              }
              {
                name = "GRADLE_OPTS";
                value = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdkHome}/build-tools/37.0.0/aapt2";
              }
            ];
          };
          # Enter with: nix develop path:.
          # NINA-B306 uses the thumbv7em-none-eabihf target.
          # UF2 uses the USB bootloader. probe-rs needs a separate SWD probe.
          devShells.default = devshell.legacyPackages.${system}.mkShell {
            imports = [ "${devshell}/extra/language/c.nix" ];
            devshell.packages =
              (with pkgs; [
                rustToolchain
                uf2conv
                cadPython
                uv
                ty
                cargo-binutils
                cargo-generate
                coreutils
                flip-link
                gnumake
                pkg-config
                probe-rs-tools
                tio
              ])
              ++ pkgs.lib.optionals pkgs.stdenv.hostPlatform.isLinux [
                pkgs.udev
                pkgs.udisks
                pkgs.util-linux
              ];
            language.c = {
              compiler = pkgs.stdenv.cc;
              includes = pkgs.lib.optionals pkgs.stdenv.hostPlatform.isLinux [ pkgs.udev ];
              libraries = pkgs.lib.optionals pkgs.stdenv.hostPlatform.isLinux cadLibraries;
            };
            env = [
              {
                name = "UV_PYTHON";
                value = "${cadPython}/bin/python3";
              }
              {
                name = "UV_PYTHON_DOWNLOADS";
                value = "never";
              }
              {
                name = "MPLBACKEND";
                value = "Agg";
              }
              {
                name = "LIBCLANG_PATH";
                value = "${pkgs.libclang.lib}/lib";
              }
              {
                name = "BINDGEN_EXTRA_CLANG_ARGS_thumbv7em_none_eabihf";
                value = "-ffreestanding";
              }
            ];
            commands = [
              {
                name = "build-uf2";
                help = "Build the firmware UF2 image";
                command = ''
                  set -eu
                  cd "$PRJ_ROOT/firmware"
                  mkdir -p build
                  cargo objcopy --release --bin locus-firmware -- -O ihex build/locus-firmware.hex
                  uf2conv build/locus-firmware.hex --convert --family 0xADA52840 --output build/locus-firmware.uf2
                '';
              }

            ]
            ++ pkgs.lib.optionals pkgs.stdenv.hostPlatform.isLinux [
              {
                name = "flash";
                help = "Build and flash the firmware over USB";
                command = ''
                  exec python3 "$PRJ_ROOT/firmware/script/flash.py" "$@"
                '';
              }
              {
                name = "watch";
                help = "Watch serial";
                command = ''
                  exec tio /dev/serial/by-id/usb-Locus_Locus_debug_locus-test-if00
                '';
              }
            ];
          };
        }
      );
}
