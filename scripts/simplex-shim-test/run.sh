#!/usr/bin/env bash
# Runs Pigeon's shim on this computer against the core of the official Linux desktop app, which has the same C functions
# as the Android one. Argument: the folder with that release's libsimplex.so (lib/app/resources inside their .deb; check
# the .deb's sha256 against the release page first). No network is used.
set -eu
[ $# -eq 1 ] && [ -f "$1/libsimplex.so" ] || { echo "Usage: run.sh <folder with libsimplex.so>" >&2; exit 2; }
CORE="$(cd "$1" && pwd)"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JDK="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/classes" "$tmp/data" "$tmp/home"
"${CC:-cc}" -shared -fPIC -O1 -Wall -Werror -I"$JDK/include" -I"$JDK/include/linux" -o "$tmp/libpigeonsx.so" \
  "$HERE/../../android/app/src/main/c/simplex_shim.c" -L"$CORE" -lsimplex
"$JDK/bin/javac" -d "$tmp/classes" "$HERE/dev/polymatheiia/pigeon/SimplexNative.java"
HOME="$tmp/home" LD_LIBRARY_PATH="$CORE" "$JDK/bin/java" --enable-native-access=ALL-UNNAMED -cp "$tmp/classes" \
  dev.polymatheiia.pigeon.SimplexNative "$tmp/libpigeonsx.so" "$tmp/data"
