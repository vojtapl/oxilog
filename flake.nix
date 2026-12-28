{
  description = "OxiLog: PF-10 oximeter recorder";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
  inputs.flake-utils.url = "github:numtide/flake-utils";

  outputs = { self, nixpkgs, flake-utils }:
    flake-utils.lib.eachSystem [ "x86_64-linux" ] (system:
      let
        pkgs = import nixpkgs {
          inherit system;
          config = {
            allowUnfree = true;
            android_sdk.accept_license = true;
          };
        };
        androidComposition = pkgs.androidenv.composeAndroidPackages {
          platformVersions = [ "36" ];
          buildToolsVersions = [ "36.0.0" ];
          includeEmulator = false;
          includeSystemImages = false;
          includeNDK = false;
        };
        sdk = "${androidComposition.androidsdk}/libexec/android-sdk";
      in {
        devShells.default = pkgs.mkShellNoCC {
          packages = [ pkgs.jdk21 pkgs.gradle pkgs.android-tools androidComposition.androidsdk ];
          JAVA_HOME = pkgs.jdk21.home;
          ANDROID_HOME = sdk;
          ANDROID_SDK_ROOT = sdk;
          # The Maven aapt2 is a dynamically linked binary that does not run on NixOS.
          GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdk}/build-tools/36.0.0/aapt2";
          shellHook = ''
            echo "sdk: $ANDROID_HOME"
            echo "build:   gradle assembleDebug"
            echo "install: adb install -r app/build/outputs/apk/debug/app-debug.apk"
          '';
        };
      });
}
