{
  description = "Groundlog native Android client";
  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
    gradle2nix = {
      url = "github:tadfisher/gradle2nix/v2";
      inputs.nixpkgs.follows = "nixpkgs";
    };
  };

  outputs = { self, nixpkgs, gradle2nix }: let
    system = "x86_64-linux";
    pkgs = import nixpkgs {
      inherit system;
      config = {
        allowUnfree = true;
        android_sdk.accept_license = true;
      };
    };
    # Build Tools 35 contains x86_64 host executables. The 32-bit ELF files
    # are target RenderScript libraries and do not need i686 host libraries.
    composeSdk = pkgs.androidenv.composeAndroidPackages.override {
      callPackage = path: args: pkgs.callPackage path (args // pkgs.lib.optionalAttrs
        (baseNameOf path == "build-tools.nix") { pkgsi686Linux = pkgs; });
    };
    sdk = (composeSdk {
      toolsVersion = null;
      buildToolsVersions = [ "35.0.0" ];
      platformVersions = [ "35" ];
      includeEmulator = false;
    }).androidsdk;
    sdkRoot = "${sdk}/libexec/android-sdk";
    wrapper = builtins.readFile ./gradle/wrapper/gradle-wrapper.properties;
    version = builtins.head (builtins.match ".*gradle-([0-9.]+)-bin[.]zip.*" wrapper);
    hash = builtins.head (builtins.match ".*distributionSha256Sum=([a-f0-9]+).*" wrapper);
    gradle = (pkgs.gradle-packages.mkGradle {
      inherit version;
      defaultJava = pkgs.jdk17;
      hash = "sha256:${hash}";
    }).wrapped;
    release = gradle2nix.builders.${system}.buildGradlePackage {
      pname = "groundlog-android";
      version = "0.1.0";
      inherit gradle;
      buildJdk = pkgs.jdk17;
      lockFile = ./gradle.lock;
      src = pkgs.lib.fileset.toSource {
        root = ./.;
        fileset = pkgs.lib.fileset.unions [
          ./app/build.gradle.kts ./app/src ./build.gradle.kts
          ./gradle ./gradle.properties ./gradlew ./settings.gradle.kts
        ];
      };
      ANDROID_HOME = sdkRoot;
      nativeBuildInputs = [ pkgs.jdk17 sdk ];
      gradleBuildFlags = [
        "--no-daemon"
        "-Pandroid.aapt2FromMavenOverride=${sdkRoot}/build-tools/35.0.0/aapt2"
        ":app:assembleRelease"
        ":app:bundleRelease"
      ];
      preBuild = ''
        export ANDROID_USER_HOME=$TMPDIR/android-user
        mkdir -p "$ANDROID_USER_HOME"
      '';
      installPhase = ''
        mkdir -p "$out"
        cp app/build/outputs/apk/release/app-release-unsigned.apk "$out/groundlog-unsigned.apk"
        cp app/build/outputs/bundle/release/app-release.aab "$out/groundlog-unsigned.aab"
      '';
    };
    artifact = filename: pkgs.runCommand filename {} ''ln -s "${release}/${filename}" "$out"'';
  in {
    packages.${system} = {
      inherit release;
      default = release;
      apk = artifact "groundlog-unsigned.apk";
      aab = artifact "groundlog-unsigned.aab";
    };
    checks.${system}.release = release;
    devShells.${system}.default = pkgs.mkShell {
      packages = [ gradle pkgs.jdk17 sdk ];
      ANDROID_HOME = sdkRoot;
      JAVA_HOME = pkgs.jdk17.home;
      GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdkRoot}/build-tools/35.0.0/aapt2";
    };
  };
}
