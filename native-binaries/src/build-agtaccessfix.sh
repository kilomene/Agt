#!/bin/sh
# Build libagtaccessfix for armeabi-v7a from agtaccessfix.c.
# Freestanding: plain clang cross compile, no NDK and no musl
# headers, because the file issues one raw syscall and leaves
# only __errno_location for musl libc to resolve at preload
# time. The pack builder copies the result into the armv7
# bootstrap pack at lib/libagtaccessfix.so and every shim
# execs the musl loader with --preload pointing at it.
# Usage: sh native-binaries/src/build-agtaccessfix.sh
set -eu
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CLANG="${CLANG:-clang}"
"$CLANG" -target armv7-linux-musleabihf \
  -march=armv7-a -mfpu=vfpv3-d16 -mfloat-abi=hard \
  -O2 -fPIC -shared -nostdlib -fno-stack-protector -fuse-ld=lld \
  -Wall -Wextra \
  -Wl,-soname,libagtaccessfix.so -Wl,--strip-all \
  -o "$ROOT/native-binaries/libagtaccessfix-armeabi-v7a.so" \
  "$ROOT/native-binaries/src/agtaccessfix.c"
sha256sum "$ROOT/native-binaries/libagtaccessfix-armeabi-v7a.so"
