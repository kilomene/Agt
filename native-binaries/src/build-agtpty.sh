#!/bin/sh
# Build libagtpty for the core shell CPUs from agtpty.c.
# The arm64 library (native-binaries/libagtpty.so) keeps its
# long standing pin and is not rebuilt by this script.
# API 26 is the app minSdk floor.
# Usage: NDK=/path/to/ndk sh native-binaries/src/build-agtpty.sh
set -eu
NDK="${NDK:?set NDK to the Android NDK root}"
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
"$BIN/armv7a-linux-androideabi26-clang" -O2 -fPIC -shared -Wall \
  -o "$ROOT/native-binaries/libagtpty-armeabi-v7a.so" \
  "$ROOT/native-binaries/src/agtpty.c"
"$BIN/x86_64-linux-android26-clang" -O2 -fPIC -shared -Wall \
  -o "$ROOT/native-binaries/libagtpty-x86_64.so" \
  "$ROOT/native-binaries/src/agtpty.c"
sha256sum "$ROOT/native-binaries/libagtpty-armeabi-v7a.so" \
  "$ROOT/native-binaries/libagtpty-x86_64.so"
echo "Update the pins in app/build.gradle.kts and"
echo ".github/scripts/verify_apk_native.py if these hashes moved."
