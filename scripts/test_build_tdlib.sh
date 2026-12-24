#!/usr/bin/env bash
# Tests for scripts/build-tdlib.sh. No network, no real build: --check and --dry-run only run
# read-only probes, and the one real-mode run is pointed at a missing SDK so it stops in the
# preflight, before anything is fetched.
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPT="$HERE/build-tdlib.sh"
PIN=ba53e6aefe05047ca11c476bfad519c5d580e7d5
fails=0
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

ok()   { echo "ok   - $1"; }
fail() { echo "FAIL - $1"; fails=$((fails + 1)); }
has()  { grep -qF -- "$2" <<<"$1"; }
expect_has() { if has "$1" "$2"; then ok "$3"; else fail "$3 (missing: $2)"; fi; }
expect_not() { if has "$1" "$2"; then fail "$3 (found: $2)"; else ok "$3"; fi; }

[ -f "$SCRIPT" ] || { echo "FAIL - $SCRIPT does not exist"; exit 1; }

# --check: exits 0 even when tools are missing, reports pin, NDK and ABIs.
out="$(/bin/bash "$SCRIPT" --check 2>&1)"; rc=$?
[ "$rc" -eq 0 ] && ok "--check exits 0" || fail "--check exits 0 (got $rc)"
expect_has "$out" "$PIN" "--check prints the pinned commit"
expect_has "$out" "30.0.16248370" "--check prints the NDK version"
expect_has "$out" "arm64-v8a x86_64" "--check prints the ABIs"
expect_has "$out" "gperf" "--check lists gperf"
expect_has "$out" "php" "--check lists php"

# --check with a missing SDK and a PATH without the tools: still exits 0, says MISSING.
mkdir "$tmp/emptybin"
out="$(ANDROID_SDK_ROOT="$tmp/nosdk" PATH="$tmp/emptybin" /bin/bash "$SCRIPT" --check 2>&1)"; rc=$?
[ "$rc" -eq 0 ] && ok "--check exits 0 with nothing installed" || fail "--check exits 0 with nothing installed (got $rc)"
expect_has "$out" "MISSING" "--check says MISSING for absent tools"

# --dry-run: prints the commands, runs none.
mkdir "$tmp/shims" "$tmp/work"
for t in git curl cmake ninja bash make; do
  printf '#!/bin/sh\necho "%s $*" >> "%s/ran.log"\nexit 99\n' "$t" "$tmp" > "$tmp/shims/$t"
  chmod +x "$tmp/shims/$t"
done
out="$(TDLIB_WORK_PARENT="$tmp/work" PATH="$tmp/shims:$PATH" /bin/bash "$SCRIPT" --dry-run 2>&1)"; rc=$?
[ "$rc" -eq 0 ] && ok "--dry-run exits 0" || fail "--dry-run exits 0 (got $rc)"
expect_has "$out" "https://github.com/tdlib/td" "--dry-run fetches TDLib"
expect_has "$out" "$PIN" "--dry-run uses the pinned commit"
expect_has "$out" "build-openssl.sh" "--dry-run builds OpenSSL"
expect_has "$out" "build-tdlib.sh" "--dry-run builds TDLib"
expect_has "$out" "-DCMAKE_CXX_FLAGS=-ffile-prefix-map=" "--dry-run keeps the build directory out of TDLib"
expect_has "$out" "JSONJava" "--dry-run builds the JSONJava interface"
expect_has "$out" "29" "--dry-run uses API level 29"
expect_has "$out" "arm64-v8a x86_64" "--dry-run builds the two ABIs"
expect_has "$out" "android/app/tdlib/libs" "--dry-run copies libs into the app"
expect_has "$out" "android/app/tdlib/java" "--dry-run copies java into the app"
expect_not "$out" "fetch-sdk" "--dry-run does not fetch an SDK"
[ ! -e "$tmp/ran.log" ] && ok "--dry-run ran no command" || fail "--dry-run ran: $(cat "$tmp/ran.log")"
[ -z "$(ls -A "$tmp/work")" ] && ok "--dry-run created no work directory" || fail "--dry-run created files in the work parent"

# Real mode with a missing SDK: non-zero, stops in the preflight, touches nothing.
out="$(ANDROID_SDK_ROOT="$tmp/nosdk" TDLIB_WORK_PARENT="$tmp/work" PATH="$tmp/shims:$PATH" /bin/bash "$SCRIPT" 2>&1)"; rc=$?
[ "$rc" -ne 0 ] && ok "real build stops when the NDK is missing" || fail "real build stops when the NDK is missing (got 0)"
expect_has "$out" "MISSING" "real build explains what is missing"
[ ! -e "$tmp/ran.log" ] && ok "failed preflight ran no command" || fail "failed preflight ran: $(cat "$tmp/ran.log")"
[ -z "$(ls -A "$tmp/work")" ] && ok "failed preflight created no work directory" || fail "failed preflight created files"

# Unknown flag: usage and non-zero.
out="$(/bin/bash "$SCRIPT" --bogus 2>&1)"; rc=$?
[ "$rc" -ne 0 ] && ok "unknown flag exits non-zero" || fail "unknown flag exits non-zero (got 0)"
expect_has "$out" "Usage" "unknown flag prints usage"
out="$(/bin/bash "$SCRIPT" --help 2>&1)"; rc=$?
[ "$rc" -eq 0 ] && ok "--help exits 0" || fail "--help exits 0 (got $rc)"
expect_has "$out" "gperf" "usage names the tools the build needs"

if [ "$fails" -eq 0 ]; then echo "PASS"; else echo "$fails FAILED"; exit 1; fi
