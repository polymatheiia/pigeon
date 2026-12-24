#!/usr/bin/env bash
# Builds libsignal_ffi.a, which the Signal connector links (Go build tag
# `signal`), from a pinned commit of libsignal. Signal publishes no such library
# for Android. The result goes to build/libsignal/<abi>/ (git-ignored).
# Usage: build-libsignal.sh [arm64-v8a] [x86_64] [host]; none: both Android
# ones. "host" is for go test -tags signal on this machine.
set -euo pipefail

# The version that mautrix-signal's pkg/libsignalgo/version.go asks for. Change
# the three together with the mautrix-signal line in engine/go.mod.
TAG=v0.109.3
PIN=ed4fb2a9f2d5b531db2bc16ecf047533aad185f1
RUST=1.98.1
URL=https://github.com/signalapp/libsignal.git
API=29
JOBS="${LIBSIGNAL_JOBS:-2}"
MIN_FREE_MB="${LIBSIGNAL_MIN_FREE_MB:-2048}"

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$REPO/build/libsignal"
# The source and cargo's output, several GB: outside the repository.
WORK="${LIBSIGNAL_WORK:-$HOME/.cache/pigeon-libsignal/$TAG}"
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
NDK="${ANDROID_NDK_HOME:-$SDK/ndk/30.0.16248370}"
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
# Set it to hold a lock while one target compiles.
LOCK="${LIBSIGNAL_LOCK:-}"

abis=("$@")
[ ${#abis[@]} -gt 0 ] || abis=(arm64-v8a x86_64)

die() { echo "build-libsignal: $*" >&2; exit 1; }

for tool in git rustup cmake protoc clang flock; do
	command -v "$tool" >/dev/null || die "missing tool: $tool"
done
[ -x "$BIN/llvm-ar" ] || die "no NDK at $NDK"
rustup toolchain list | grep -q "^$RUST-" ||
	die "missing Rust $RUST: rustup toolchain install $RUST --profile minimal --target aarch64-linux-android,x86_64-linux-android"

if [ ! -d "$WORK/src/.git" ]; then
	mkdir -p "$WORK"
	git clone --depth 1 --branch "$TAG" "$URL" "$WORK/src"
fi
cd "$WORK/src"
[ "$(git rev-parse HEAD)" = "$PIN" ] || die "$WORK/src is not at $PIN ($TAG)"
[ -z "$(git status --porcelain --untracked-files=no)" ] || die "$WORK/src has changes"

wait_for_memory() {
	while [ "$(awk '/^MemAvailable:/ {print int($2/1024)}' /proc/meminfo)" -lt "$MIN_FREE_MB" ]; do
		echo "waiting: less than $MIN_FREE_MB MB of memory available"
		sleep 30
	done
}

build() {
	local abi=$1 target
	case "$abi" in
		arm64-v8a) target=aarch64-linux-android ;;
		x86_64) target=x86_64-linux-android ;;
		host) target=x86_64-unknown-linux-gnu ;;
		*) die "unknown ABI $abi" ;;
	esac
	local under=${target//-/_} upper
	upper=$(echo "$under" | tr '[:lower:]' '[:upper:]')
	# No build machine's paths in the library that ships.
	local remap="--remap-path-prefix=$HOME=/home"
	local cflags="-ffile-prefix-map=$HOME=/home"
	# Smaller curve tables, as upstream builds for Android. Not for "host": ring
	# then leaves out code that it still calls on x86_64 Linux.
	[ "$abi" = host ] || cflags="-DOPENSSL_SMALL $cflags"
	local rustflags="$remap --cfg tokio_unstable"
	[ "$abi" = arm64-v8a ] && rustflags="$rustflags --cfg aes_armv8"
	wait_for_memory
	(
		[ -z "$LOCK" ] || flock 9
		wait_for_memory
		if [ "$abi" != host ]; then
			export ANDROID_NDK_HOME="$NDK"
			export "CC_$under=$BIN/$target$API-clang" "CXX_$under=$BIN/$target$API-clang++" "AR_$under=$BIN/llvm-ar"
			export "CARGO_TARGET_${upper}_LINKER=$BIN/$target$API-clang"
			# bindgen's clang needs the API level in the target.
			export "BINDGEN_EXTRA_CLANG_ARGS_$under=--target=$target$API --sysroot=$BIN/../sysroot"
			# BoringSSL's C++ runtime is linked at the end, by the Go build.
			export BORING_BSSL_RUST_CPPLIB="static:-bundle=c++"
		fi
		export "CFLAGS_$under=$cflags" "CXXFLAGS_$under=$cflags"
		export RUSTFLAGS="$rustflags"
		# Size over speed. Thin LTO: full LTO needs more memory than this may take.
		export CARGO_PROFILE_RELEASE_OPT_LEVEL=s CARGO_PROFILE_RELEASE_LTO=thin CARGO_PROFILE_RELEASE_DEBUG=0
		nice -n 10 cargo "+$RUST" build --locked --release -p libsignal-ffi --target "$target" \
			-j "$JOBS" --target-dir "$WORK/target"
	) 9>"${LOCK:-/dev/null}"
	mkdir -p "$OUT/$abi"
	cp "$WORK/target/$target/release/libsignal_ffi.a" "$OUT/$abi/"
	echo "$TAG $PIN" >"$OUT/$abi/VERSION"
	echo "built $OUT/$abi/libsignal_ffi.a"
}

for abi in "${abis[@]}"; do build "$abi"; done
