{
  description = "Development shell for Straps Messages on Android";
  inputs.nixpkgs.url = "github:NixOS/nixpkgs/332be32d7d0c4a8958a51915e145e99171b16107";

  outputs = { nixpkgs, ... }:
    let
      system = "x86_64-linux";
      pkgs = import nixpkgs {
        inherit system;
        config = { allowUnfree = true; android_sdk.accept_license = true; };
      };
      sdk = (pkgs.androidenv.composeAndroidPackages {
        platformVersions = [ "26" "34" "35" ];
        buildToolsVersions = [ "35.0.0" ];
        includeEmulator = true;
        includeSystemImages = true;
        systemImageTypes = [ "google_apis" ];
        abiVersions = [ "x86_64" ];
      }).androidsdk;
    in {
      devShells.${system}.default = pkgs.mkShell {
        packages = [ pkgs.jdk17 sdk ];
        JAVA_HOME = pkgs.jdk17.home;
        GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdk}/libexec/android-sdk/build-tools/35.0.0/aapt2";
        ANDROID_HOME = "${sdk}/libexec/android-sdk";
      };
    };
}
