#!/usr/bin/env bash
# Builds engine.aar (Java package dev.polymatheiia.pigeon.mobile) into
# the Android app: arm64 for the phone, amd64 for the emulator.
set -euo pipefail

cd "$(dirname "$0")"

OUT="$(cd .. && pwd)/android/app/libs/engine.aar"

export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/30.0.16248370}"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk}"
export PATH="$JAVA_HOME/bin:$PATH:$HOME/go/bin"

mkdir -p "$(dirname "$OUT")"

# -trimpath: no path of this computer in the app.
gomobile bind -trimpath \
	-target=android/arm64,android/amd64 \
	-androidapi 29 \
	-javapkg dev.polymatheiia.pigeon \
	-o "$OUT" \
	./mobile

echo "built $OUT"
