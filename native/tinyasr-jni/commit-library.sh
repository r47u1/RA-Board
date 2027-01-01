#!/usr/bin/env bash
# One-time helper: build libwmtinyasr.so from the prebuilt libtinyasr.a and
# commit + push it to the current branch.
#
#   ANDROID_NDK=/path/to/ndk native/tinyasr-jni/commit-library.sh /path/to/libtinyasr.a
#
# libtinyasr.a is the arm64-v8a archive BornoBit / Bit2Board carry. The .so
# it produces is the one binary this feature needs in git; without it the
# app builds and TinyASR reports itself unavailable.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
cd "$REPO"

archive=${1:-}
[ -n "$archive" ] && [ -f "$archive" ] || {
    echo "Usage: ANDROID_NDK=/path/to/ndk $0 /path/to/libtinyasr.a" >&2; exit 1; }
command -v git >/dev/null || { echo "git is not on PATH" >&2; exit 1; }
git rev-parse --is-inside-work-tree >/dev/null
branch=$(git branch --show-current)
[ -n "$branch" ] || { echo "Not on a branch; check out the PR branch first" >&2; exit 1; }
git config user.name >/dev/null && git config user.email >/dev/null || {
    echo "Set git user.name and user.email first" >&2; exit 1; }

mkdir -p "$HERE/prebuilt/arm64-v8a"
cp "$archive" "$HERE/prebuilt/arm64-v8a/libtinyasr.a"
"$HERE/build.sh"

so=core/voice/src/tinyasr/jniLibs/arm64-v8a/libwmtinyasr.so
[ -f "$so" ] || { echo "Build did not produce $so" >&2; exit 1; }
git add "$so"
git commit -m "Add libwmtinyasr.so (TinyASR Bengali voice)"
git push origin "$branch"
echo "Pushed $so to $branch. The PR can be merged now."
