# Groundlog for Android

A native Kotlin and Material 3 field journal for observations of pills, blister packs and packaging. Browse and log finds against your own Groundlog server. The app can transcribe a printed label with a vision provider you choose on this device.

## Connect

1. Open Settings on your Groundlog website. Register with an emailed sign-in link (no password), Google or a configured Mastodon instance, choose a local username, and create a named device token.
2. In the app's Settings, enter the HTTPS address of the website's Go service, the local username and that device token. The optional Anodyne setting takes the instance base URL, such as `https://anodyne.wiki`.
3. To enable label reading, configure a vision-capable Gemini, Anthropic, or OpenAI-compatible provider, its model and its own API key. The selected provider receives the image only when you request label reading. Review the suggestions before posting.

The app uses the system photo picker. A find needs a reported substance, which can be Unknown. A public entry may also include the printed dose, brand, approximate location, a map pin and one photo. Set the pin by tapping **Pick on map**, by typing a place and tapping **Find place** (Android geocoder), or with **Use current location**. Without a pin, the server geocodes the location text. The **Map** tab shows every find with coordinates.

Downloaded photos are cached on disk (64 MiB, refreshed after a week, and immediately for finds you edit or delete).

## Build and verify

Use Android Studio with JDK 17, Android SDK Platform 35 and Build Tools 35.0.0. The Gradle wrapper verifies its pinned distribution checksum. Maps use the Google Maps SDK with the Android-restricted key in `gradle.properties`. Override it with `-PMAPS_API_KEY=…`. In Google Cloud, add the SHA-1 of every signing key (debug and release) to that key's allowed apps, or the map tiles stay blank.

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew :app:assembleRelease :app:bundleRelease
```

Debug artifacts use Android's local development signing key. Release builds shrink code and resources. Both release outputs are unsigned. Use a protected release key when distributing an APK. Sign an AAB with your Play upload key before uploading to Play Console.

On **x86_64 Linux**, the Nix flake supplies the SDK, JDK and exact Gradle version. The build downloads content-addressed inputs and resolves Gradle dependencies from the locked Maven repository inside the build sandbox.

```sh
nix develop
nix flake check
nix build .#release
```

The Nix result contains `groundlog-unsigned.apk` and `groundlog-unsigned.aab`. To select one artifact, use `nix build .#apk` or `nix build .#aab`.

To run the smoke test locally, boot a fresh disposable emulator with no installation of Groundlog. Select it with `ANDROID_SERIAL` if multiple devices are connected. The script installs the debug build, exercises the native UI, and uninstalls it on exit.

```sh
scripts/smoke-device.sh app/build/outputs/apk/debug/app-debug.apk
```

## Release tags

GitHub Actions runs JVM tests, Android lint, a fresh API 35 emulator smoke test and the Nix APK/AAB build. For signed artifacts, configure the GitHub environment `release` with `KEYSTORE_B64`, `STORE_PASSWORD`, `KEY_PASSWORD` and `KEY_ALIAS`. Protect it with release reviewers and a tag policy. Pushing a version tag starting with `v` signs the tested release artifacts in a separate job. Pull requests never receive the signing secrets. Store credentials outside the repository.

## Maintenance

The Gradle dependency verification file covers the normal Android toolchain. When changing a dependency, run the verification and build tasks with `--write-verification-metadata sha256`, review the checksum changes against the upstream repositories, then refresh the Nix lock with `nix run --inputs-from . gradle2nix -- -t assembleRelease,bundleRelease`. Review the changes to `gradle.lock` and run the complete CI workflow. Android emulator/device testing requires a separate Android runtime.

Design references are [Better Sober](https://github.com/pilz0/better-sober) and [FreakLog Android](https://github.com/pilz0/freaklog-android).
