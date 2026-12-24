#!/usr/bin/env bash
# Builds TDLib (JSON interface over JNI) from a pinned commit with TDLib's own
# example/android scripts, and installs the result into android/app/tdlib/{libs,java}
# (git-ignored; android/app/build.gradle.kts picks them up when present).
set -u

PIN=ba53e6aefe05047ca11c476bfad519c5d580e7d5
TD_URL=https://github.com/tdlib/td.git
OPENSSL_VERSION=OpenSSL_1_1_1w
INTERFACE=JSONJava
STL=c++_static
API_LEVEL=29
ABIS="arm64-v8a x86_64"
NDK_VERSION="${TDLIB_NDK_VERSION:-30.0.16248370}"
SDK="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
NDK="$SDK/ndk/$NDK_VERSION"
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$REPO/android/app/tdlib"
WORK_PARENT="${TDLIB_WORK_PARENT:-${TMPDIR:-/tmp}}"

# Tools that example/android/check-environment.sh insists on, plus what the scripts call.
TOOLS="git curl gperf jar java javadoc make perl php sed tar yes unzip ninja"

usage() {
  cat <<USAGE
Usage: scripts/build-tdlib.sh [--check | --dry-run]

  --check     Print the pinned commit, NDK, ABIs and which build tools are present or MISSING.
              Always exits 0. Changes nothing.
  --dry-run   Print the exact commands a real build would run. Runs none, creates nothing.
  (no flag)   Real build: fetch TDLib at the pin, build OpenSSL and TDLib for the ABIs, copy
              the result into android/app/tdlib/{libs,java}. Takes a long time and needs
              network access (GitHub for TDLib and OpenSSL sources). Exits non-zero before
              fetching anything if a required tool or the NDK is missing.

The real build needs gperf, php, perl, make, ninja, git, curl, a JDK (java, jar, javadoc),
tar, unzip, sed, yes, a cmake (the Android SDK's 3.22.1 under \$ANDROID_SDK_ROOT/cmake if
present, else the one on PATH), and the NDK $NDK_VERSION under \$ANDROID_SDK_ROOT/ndk.

Environment: ANDROID_SDK_ROOT (default ~/Android/Sdk), TDLIB_NDK_VERSION, TDLIB_WORK_PARENT
(where the temporary build directory is created; default \$TMPDIR or /tmp).
USAGE
}

# Prints the status table; sets MISSING to the list of absent required things.
MISSING=""
report() {
  echo "TDLib commit : $PIN"
  echo "Interface    : $INTERFACE (tdjni -> libtdjsonjava.so + JsonClient.java)"
  echo "NDK version  : $NDK_VERSION"
  echo "ABIs         : $ABIS"
  echo "API level    : $API_LEVEL"
  echo "STL          : $STL (OpenSSL $OPENSSL_VERSION, static)"
  echo "SDK root     : $SDK"
  echo "Output       : $OUT/{libs,java}"
  if [ -d "$NDK" ]; then echo "  ok       ndk $NDK"; else echo "  MISSING  ndk $NDK"; MISSING="$MISSING ndk"; fi
  local t p
  for t in $TOOLS; do
    if p="$(command -v "$t" 2>/dev/null)"; then echo "  ok       $t ($p)"
    else echo "  MISSING  $t"; MISSING="$MISSING $t"; fi
  done
  if [ -x "$SDK/cmake/3.22.1/bin/cmake" ]; then
    echo "  ok       cmake 3.22.1 ($SDK/cmake/3.22.1/bin/cmake)"
  elif p="$(command -v cmake 2>/dev/null)"; then
    echo "  ok       cmake ($p; SDK cmake 3.22.1 not installed, build-tdlib.sh falls back to PATH)"
  else
    echo "  MISSING  cmake"; MISSING="$MISSING cmake"
  fi
  if [ -z "$MISSING" ]; then echo "Ready to build."; else echo "Not ready, missing:$MISSING"; fi
}

# Prints a command (single-quoting words that need it), and runs it unless --dry-run.
DRY=0
WORK_KEEP=""
show() {
  local a
  for a in "$@"; do
    if [[ "$a" =~ ^[A-Za-z0-9_./:=@%+,-]+$ ]]; then printf ' %s' "$a"; else printf " '%s'" "$a"; fi
  done
}
run() {
  printf '+'; show "$@"; printf '\n'
  [ "$DRY" -eq 1 ] || "$@" || { echo "Error: command failed (kept $WORK_KEEP)" >&2; exit 1; }
}
# Same, from inside a directory.
run_in() {
  local dir="$1"; shift
  printf '+ cd'; show "$dir"; printf ' &&'; show "$@"; printf '\n'
  [ "$DRY" -eq 1 ] || (cd "$dir" && "$@") || { echo "Error: command failed (kept $WORK_KEEP)" >&2; exit 1; }
}

build() {
  local work
  if [ "$DRY" -eq 1 ]; then work="$WORK_PARENT/um-tdlib-build.XXXXXX"
  else work="$(mktemp -d "$WORK_PARENT/um-tdlib-build.XXXXXX")" || exit 1; fi
  WORK_KEEP="$work"
  local td="$work/td" ex="$work/td/example/android"
  echo "# work directory (outside the repo): $work"
  [ "$DRY" -eq 1 ] && echo "# dry run: nothing below is executed"

  run git init -q "$td"
  run git -C "$td" remote add origin "$TD_URL"
  run git -C "$td" fetch -q --depth 1 origin "$PIN"
  run git -C "$td" checkout -q --detach FETCH_HEAD
  if [ "$DRY" -eq 0 ] && [ "$(git -C "$td" rev-parse HEAD)" != "$PIN" ]; then
    echo "Error: checked out commit is not the pin $PIN" >&2; exit 1
  fi
  # The machine already has the Android SDK, so example/android/fetch-sdk.sh is not used.
  run_in "$ex" bash ./build-openssl.sh "$SDK" "$NDK_VERSION" "$work/openssl" "$OPENSSL_VERSION"
  # Without the map, TDLib's log lines carry this directory, and with it the computer's user name, into the app.
  # As CMake options, because the NDK's toolchain file ignores CFLAGS and CXXFLAGS.
  local map="-ffile-prefix-map=$work/="
  run sed -i "s|cmake -DCMAKE_TOOLCHAIN_FILE=|cmake -DCMAKE_C_FLAGS=$map -DCMAKE_CXX_FLAGS=$map -DCMAKE_TOOLCHAIN_FILE=|" "$ex/build-tdlib.sh"
  # Its last step packs an archive with jar, whose temporary file fills a small /tmp.
  run_in "$ex" env "JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=$work" bash ./build-tdlib.sh "$SDK" "$NDK_VERSION" "$work/openssl" "$STL" "$INTERFACE" "$API_LEVEL" "$ABIS"
  if [ "$DRY" -eq 0 ] && grep -rlF --include='*.so' "$work" "$ex/tdlib/libs"; then
    echo "Error: the libraries above contain the build directory (kept $work)" >&2; exit 1
  fi
  run rm -rf "$OUT/libs" "$OUT/java"
  run mkdir -p "$OUT"
  run cp -r "$ex/tdlib/libs" "$OUT/libs"
  run cp -r "$ex/tdlib/java" "$OUT/java"
  run rm -rf "$work"
  [ "$DRY" -eq 1 ] || echo "Done: $OUT/libs and $OUT/java"
}

case "${1:-}" in
  --check)
    [ $# -eq 1 ] || { usage >&2; exit 2; }
    report; exit 0 ;;
  --dry-run)
    [ $# -eq 1 ] || { usage >&2; exit 2; }
    DRY=1; build; exit 0 ;;
  -h|--help)
    usage; exit 0 ;;
  "")
    report
    if [ -n "$MISSING" ]; then
      echo "Error: cannot build, MISSING:$MISSING (see --help)" >&2; exit 1
    fi
    build ;;
  *)
    echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
esac
