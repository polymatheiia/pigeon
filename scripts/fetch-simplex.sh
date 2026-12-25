#!/usr/bin/env bash
# Takes the SimpleX core (libsimplex.so) out of the official release APK at a pinned version, checks it, builds Pigeon's
# own JNI shim against it and installs both into android/app/simplex/libs (git-ignored; android/app/build.gradle.kts
# picks them up when present). The core is AGPL-3.0: its source is the same tag of github.com/simplex-chat/simplex-chat.
# A new version means new hashes here, on purpose.
set -u

VERSION=v7.1.10
URL="https://github.com/simplex-chat/simplex-chat/releases/download/$VERSION/simplex-aarch64.apk"
APK_SHA256=8240ff68c2ee53fc87d198150000875d2b5167af8fa830ea3283de0fa1ccac62
# The certificate the APK is signed with (CN=Evgeny Poberezkin, O=SimpleX Chat).
SIGNER=3c52c4fd3cad1c07c9b00a7080e358fab9fefcb8af5aec147765f16d0f21ad85
SO_SHA256=133e748ac2b5fb8fa54899553226356107ffe8a0f7d66255b7e66cdbbe5bee7e
ABI=arm64-v8a
NDK_VERSION="${SIMPLEX_NDK_VERSION:-30.0.16248370}"
SDK="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
TOOLCHAIN="$SDK/ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC="$TOOLCHAIN/aarch64-linux-android29-clang"
APKSIGNER="${APKSIGNER:-$(ls "$SDK"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1)}"
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SHIM="$REPO/android/app/src/main/c/simplex_shim.c"
OUT="${SIMPLEX_OUT:-$REPO/android/app/simplex/libs}"
WORK_PARENT="${SIMPLEX_WORK_PARENT:-${TMPDIR:-/tmp}}"

usage() {
  cat <<USAGE
Usage: scripts/fetch-simplex.sh [--check | --dry-run]

  --check     Print the pinned version and hashes and which tools are present. Changes nothing.
  --dry-run   Print what a real run would do. Downloads and creates nothing.
  (no flag)   Download the release APK (about 90 MB), check its sha256 and signer, take out libsimplex.so, check it,
              build libpigeonsx.so and install both into android/app/simplex/libs/$ABI.

Environment: SIMPLEX_APK (an APK already downloaded), ANDROID_SDK_ROOT, SIMPLEX_NDK_VERSION, APKSIGNER, SIMPLEX_OUT,
SIMPLEX_WORK_PARENT.
USAGE
}

die() { echo "Error: $*" >&2; exit 1; }
link_flags=(-shared -fPIC -O2 -Wall -Werror -fvisibility=hidden -Wl,-soname,libpigeonsx.so -Wl,-z,max-page-size=16384
  -Wl,--no-undefined -Wl,--build-id=none)

report() {
  echo "SimpleX core : $VERSION ($ABI only; upstream has no x86_64 Android build)"
  echo "APK          : $URL"
  echo "APK sha256   : $APK_SHA256"
  echo "Signer       : $SIGNER"
  echo "Core sha256  : $SO_SHA256"
  echo "Output       : $OUT/$ABI"
  local t
  for t in "$CC" "$APKSIGNER"; do
    if [ -x "$t" ]; then echo "  ok       $t"; else echo "  MISSING  ${t:-apksigner}"; fi
  done
}

check_hash() {
  local got
  got="$(sha256sum "$1" | cut -d' ' -f1)"
  [ "$got" = "$2" ] || die "$3 has sha256 $got, expected $2"
}

fetch() {
  local work apk certs
  work="$(mktemp -d "$WORK_PARENT/um-simplex.XXXXXX")" || exit 1
  # Expanded now: the variable is gone by the time the script exits.
  trap "$(printf 'rm -rf -- %q' "$work")" EXIT
  apk="${SIMPLEX_APK:-}"
  if [ -z "$apk" ]; then
    apk="$work/release.apk"
    curl -fL --retry 2 -o "$apk" "$URL" || die "download failed"
  fi
  check_hash "$apk" "$APK_SHA256" "the APK"
  certs="$("$APKSIGNER" verify --print-certs "$apk" 2>/dev/null)" || die "the APK's signature (signer) does not verify"
  [ "$(printf '%s\n' "$certs" | grep 'certificate SHA-256 digest:' | awk '{print $NF}')" = "$SIGNER" ] \
    || die "the APK has another signer"
  # One named member into a directory of its own; nothing else of the archive is written.
  mkdir "$work/core" "$work/shim"
  unzip -q -j "$apk" "lib/$ABI/libsimplex.so" -d "$work/core" || die "no libsimplex.so in the APK"
  check_hash "$work/core/libsimplex.so" "$SO_SHA256" "libsimplex.so"
  "$CC" "${link_flags[@]}" -o "$work/shim/libpigeonsx.so" "$SHIM" -L"$work/core" -lsimplex || die "the shim did not build"
  mkdir -p "$OUT/$ABI" || die "cannot create $OUT/$ABI"
  cp "$work/core/libsimplex.so" "$work/shim/libpigeonsx.so" "$OUT/$ABI/" || die "cannot install"
  echo "Done: $OUT/$ABI"
}

case "${1:-}" in
  --check) report ;;
  --dry-run)
    report
    echo "+ curl -fL --retry 2 -o <work>/release.apk $URL"
    echo "+ sha256sum, apksigner verify, unzip lib/$ABI/libsimplex.so, sha256sum"
    echo "+ $CC ${link_flags[*]} -o libpigeonsx.so $SHIM -lsimplex"
    echo "+ cp libsimplex.so libpigeonsx.so $OUT/$ABI/" ;;
  -h|--help) usage ;;
  "")
    [ -x "$CC" ] || die "no compiler at $CC"
    [ -x "$APKSIGNER" ] || die "apksigner not found"
    fetch ;;
  *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
esac
