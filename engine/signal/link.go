//go:build signal

package signal

// Where the libsignal_ffi.a that libsignalgo asks for is. The directories are
// here and not in the environment because one gomobile run builds both ABIs.
// libsignal holds BoringSSL, which is C++; the NDK's libstdc++ is only a stub.

/*
#cgo android,arm64 LDFLAGS: -L${SRCDIR}/../../build/libsignal/arm64-v8a -lc++_static -lc++abi -Wl,--exclude-libs,ALL -Wl,--gc-sections
#cgo android,amd64 LDFLAGS: -L${SRCDIR}/../../build/libsignal/x86_64 -lc++_static -lc++abi -Wl,--exclude-libs,ALL -Wl,--gc-sections
#cgo linux,!android LDFLAGS: -L${SRCDIR}/../../build/libsignal/host
*/
import "C"
