#!/usr/bin/env bash
# Builds libwmtinyasr.so (tinyasr_jni.c linked against Telegram TinyASR's
# prebuilt libtinyasr.a, Apache-2.0) and copies it into
# core/voice/src/tinyasr/jniLibs/arm64-v8a/.
#
# libtinyasr.a is a binary and is not tracked in git. Put it at
# native/tinyasr-jni/prebuilt/arm64-v8a/libtinyasr.a first (the same archive
# BornoBit / Bit2Board carry), then:
#
#   ANDROID_NDK=/path/to/ndk native/tinyasr-jni/build.sh
#
# Without the .so the app still builds and TinyASR simply reports itself
# unavailable; dictation falls back to the other engines.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
NDK=${ANDROID_NDK:-${ANDROID_NDK_HOME:-}}
[ -n "$NDK" ] && [ -d "$NDK/toolchains/llvm/prebuilt" ] || {
    echo "Set ANDROID_NDK to an NDK install (r27 or newer)" >&2; exit 1; }
BIN=$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/bin)

# Only arm64: libtinyasr.a is an arm64-v8a archive. Other ABIs simply have
# no library, and TinyAsrEngine reports itself unavailable there.
abi=arm64-v8a
archive="$HERE/prebuilt/$abi/libtinyasr.a"
[ -f "$archive" ] || {
    echo "Missing $archive" >&2
    echo "Copy libtinyasr.a (arm64-v8a) from BornoBit/Bit2Board there first." >&2
    exit 1; }
dest=$REPO/core/voice/src/tinyasr/jniLibs/$abi
mkdir -p "$dest"
out=$(mktemp -d)
"$BIN/aarch64-linux-android24-clang" \
    -std=c11 -O3 -fPIC -shared -fvisibility=hidden -D_GNU_SOURCE \
    -ffile-prefix-map="$HERE"=. \
    -I"$HERE/include" \
    "$HERE/tinyasr_jni.c" \
    "$archive" \
    -llog -lm \
    -Wl,--gc-sections \
    -Wl,--exclude-libs,ALL \
    -Wl,--build-id=sha1 \
    -Wl,-z,max-page-size=16384 \
    -o "$out/libwmtinyasr.so"
"$BIN/llvm-strip" --strip-unneeded -o "$dest/libwmtinyasr.so" "$out/libwmtinyasr.so"
rm -rf "$out"
echo "$abi: $(wc -c < "$dest/libwmtinyasr.so") bytes -> $dest/libwmtinyasr.so"
"$BIN/llvm-nm" -D --defined-only "$dest/libwmtinyasr.so" | grep ' T '
