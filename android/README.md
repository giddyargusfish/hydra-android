# HydraNG (Android)

Android app for the Hydra download engine. M0 spike: one screen that runs one
download through libhydra.

## Layout

- `crates/hydra-jni` (Rust): JNI bridge, built as `libhydrang.so`. It links
  `hya-ffi` (libhydra, MIT OR Apache-2.0) and must never depend on the GPL
  crates (hya-cli, hya-gui, hya-host, hya-updater). CI checks this.
- `android/` (Gradle): Kotlin + Jetpack Compose app, module `:app`.

## Build locally

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk --locked
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/30.0.16248370
scripts/build-android-jni.sh
gradle -p android assembleDebug   # Gradle 8.14+, JDK 17
```

The APK lands in `android/app/build/outputs/apk/debug/`.

## CI

`.github/workflows/android.yml` builds the Rust libraries and a debug APK on
every push and uploads it as the `HydraNG-debug-apk` artifact. CI debug builds
are signed with a throwaway debug key, so uninstall the previous build before
installing a new one.
