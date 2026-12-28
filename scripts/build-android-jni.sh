#!/usr/bin/env bash
# Build libhydrang.so (crates/hydra-jni, which statically links libhydra from
# hya-ffi) for the HydraNG Android app, into android/app/src/main/jniLibs.
#
# Needs: rustup targets aarch64-linux-android armv7-linux-androideabi
# x86_64-linux-android, `cargo install cargo-ndk`, and an NDK (r28+ for 16 KB
# page alignment; CI uses r30) via ANDROID_NDK_HOME or $ANDROID_HOME/ndk.
#
#   scripts/build-android-jni.sh            # release profile
#   PROFILE=dev scripts/build-android-jni.sh
set -euo pipefail

cd "$(dirname "$0")/.."
PROFILE="${PROFILE:-release}"
API="${ANDROID_API:-24}"
OUT="android/app/src/main/jniLibs"

args=()
[ "$PROFILE" = "release" ] && args+=(--release) || args+=(--profile "$PROFILE")

cargo ndk \
  -t arm64-v8a -t armeabi-v7a -t x86_64 \
  -P "$API" \
  -o "$OUT" \
  build -p hydra-jni "${args[@]}"

# hya-ffi declares crate-type cdylib too, so cargo-ndk also copies its
# standalone libhydra.so. The app only needs libhydrang.so (which already
# contains the engine), so drop the duplicate to keep the APK small.
find "$OUT" -name 'libhydra.so' -delete

echo "Built:"
find "$OUT" -name '*.so' -print
