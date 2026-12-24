#!/usr/bin/env bash
# Tests for scripts/fetch-simplex.sh. No network. The refusals use made-up files; with SIMPLEX_TEST_APK set to the
# real pinned APK, the whole run is tried too (it also needs the NDK and the Android build tools).
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPT="$HERE/fetch-simplex.sh"
fails=0
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

ok()   { echo "ok   - $1"; }
fail() { echo "FAIL - $1"; fails=$((fails + 1)); }
expect_has() { case "$1" in *"$2"*) ok "$3" ;; *) fail "$3 (no '$2')" ;; esac; }
run() { SIMPLEX_OUT="$tmp/out" SIMPLEX_WORK_PARENT="$tmp/work" /bin/bash "$SCRIPT" "$@" 2>&1; }
nothing_installed() { [ ! -e "$tmp/out" ] && ok "$1: nothing installed" || fail "$1: something was installed"; }
mkdir "$tmp/work" "$tmp/shims"

out="$(run --check)"; rc=$?
[ "$rc" -eq 0 ] && ok "--check exits 0" || fail "--check exits 0 (got $rc)"
expect_has "$out" "v7.1.10" "--check prints the pinned version"
expect_has "$out" "8240ff68c2ee53fc87d198150000875d2b5167af8fa830ea3283de0fa1ccac62" "--check prints the APK hash"
expect_has "$out" "3c52c4fd3cad1c07c9b00a7080e358fab9fefcb8af5aec147765f16d0f21ad85" "--check prints the signer"

out="$(run --dry-run)"; rc=$?
[ "$rc" -eq 0 ] && ok "--dry-run exits 0" || fail "--dry-run exits 0 (got $rc)"
expect_has "$out" "releases/download/v7.1.10/simplex-aarch64.apk" "--dry-run downloads the pinned release"
expect_has "$out" "max-page-size=16384" "--dry-run links for 16 KB pages"
nothing_installed "--dry-run"

printf 'not the release' > "$tmp/fake.apk"
out="$(SIMPLEX_APK="$tmp/fake.apk" run)"; rc=$?
[ "$rc" -ne 0 ] && ok "a file with another hash is refused" || fail "a file with another hash is refused"
expect_has "$out" "sha256" "the refusal names the hash"
nothing_installed "wrong hash"

# The hash passes (a stand-in for sha256sum says so) and another key signed it.
printf '#!/bin/sh\necho "8240ff68c2ee53fc87d198150000875d2b5167af8fa830ea3283de0fa1ccac62  $1"\n' > "$tmp/shims/sha256sum"
printf '#!/bin/sh\necho "Signer #1 certificate SHA-256 digest: 0000"\n' > "$tmp/shims/apksigner"
chmod +x "$tmp/shims/"*
out="$(PATH="$tmp/shims:$PATH" APKSIGNER="$tmp/shims/apksigner" SIMPLEX_APK="$tmp/fake.apk" run)"; rc=$?
[ "$rc" -ne 0 ] && ok "another signer is refused" || fail "another signer is refused"
expect_has "$out" "signer" "the refusal names the signer"
nothing_installed "wrong signer"

out="$(run --bogus)"; rc=$?
[ "$rc" -ne 0 ] && ok "unknown flag exits non-zero" || fail "unknown flag exits non-zero"

if [ -n "${SIMPLEX_TEST_APK:-}" ]; then
  out="$(SIMPLEX_APK="$SIMPLEX_TEST_APK" run)"; rc=$?
  [ "$rc" -eq 0 ] && ok "the real APK installs" || fail "the real APK installs: $out"
  [ -f "$tmp/out/arm64-v8a/libsimplex.so" ] && [ -f "$tmp/out/arm64-v8a/libpigeonsx.so" ] \
    && ok "both libraries are there" || fail "both libraries are there"
  [ -z "$(ls -A "$tmp/work")" ] && ok "the work directory is gone" || fail "the work directory is gone"
fi

if [ "$fails" -eq 0 ]; then echo "PASS"; else echo "$fails FAILED"; exit 1; fi
