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

# SIGNAL=1 adds Signal, which needs libsignal built first (several GB, slow).
tags=()
if [ -n "${SIGNAL:-}" ]; then
	../scripts/build-libsignal.sh arm64-v8a x86_64
	# cgo wants to be told that signal/link.go may hide the libraries' symbols.
	export CGO_LDFLAGS_ALLOW='-Wl,--(exclude-libs,ALL|gc-sections)'
	# libsignalgo asks for -lstdc++, which the NDK makes the shared C++ runtime
	# that the app does not ship. Nothing is left needing it: C++ is linked in.
	export CGO_LDFLAGS="-O2 -g -Wl,--as-needed"
	tags=(-tags signal)
fi

# -trimpath: no path of this computer in the app.
gomobile bind -trimpath "${tags[@]}" \
	-target=android/arm64,android/amd64 \
	-androidapi 29 \
	-javapkg dev.polymatheiia.pigeon \
	-o "$OUT" \
	./mobile

# Go still notes where the modules lie that go.mod replaces. The same length keeps the libraries as they are.
python3 - "$OUT" "$(cd .. && pwd)" <<'PY'
import os, sys, zipfile
path, root = sys.argv[1], sys.argv[2].encode()
new = path + ".new"
with zipfile.ZipFile(path) as old, zipfile.ZipFile(new, "w", zipfile.ZIP_DEFLATED) as out:
    for item in old.infolist():
        data = old.read(item)
        if item.filename.endswith(".so"):
            data = data.replace(root, b"/" + b"x" * (len(root) - 1))
            if os.path.expanduser("~").encode() + b"/" in data:
                sys.exit("a path of this computer is left in " + item.filename)
        out.writestr(item, data)
os.replace(new, path)
PY

echo "built $OUT"
