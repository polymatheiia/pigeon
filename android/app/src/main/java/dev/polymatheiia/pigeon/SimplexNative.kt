package dev.polymatheiia.pigeon

import android.os.Build
import android.os.Process

/**
 * The SimpleX core, through Pigeon's own shim (src/main/c/simplex_shim.c). Text goes over as UTF-8 bytes. The core is
 * there only in builds that ran scripts/fetch-simplex.sh, and only for arm64: ask [present] first, then [load] once
 * before any of the calls. Loading it takes a large library and starts a Haskell runtime, so it waits until SimpleX is used.
 */
object SimplexNative {
    /** Whether this build and this phone have the core. Loads nothing. */
    val present: Boolean
        get() = BuildConfig.SIMPLEX && Process.is64Bit() && Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

    private var loaded = false

    /** Loads the core and starts its runtime, once in the process. False, and nothing loaded, without the core. */
    @Synchronized
    fun load(): Boolean {
        if (loaded || !present) return loaded
        System.loadLibrary("simplex")
        System.loadLibrary("pigeonsx")
        initHS()
        loaded = true
        return true
    }

    private external fun initHS()

    /** Opens the databases at [path], making them if need be; [ctrl] gets the controller when the answer is "ok". */
    external fun chatMigrateInit(path: ByteArray, key: ByteArray, confirm: ByteArray, ctrl: LongArray): ByteArray
    external fun chatCloseStore(ctrl: Long): ByteArray
    external fun chatSendCmd(ctrl: Long, cmd: ByteArray): ByteArray

    /** Waits up to [waitUS] microseconds for the next event; empty when none came. */
    external fun chatRecvMsgWait(ctrl: Long, waitUS: Int): ByteArray
    external fun chatEncryptFile(ctrl: Long, from: ByteArray, to: ByteArray): ByteArray

    /** An empty answer means [to] was written. */
    external fun chatDecryptFile(from: ByteArray, key: ByteArray, nonce: ByteArray, to: ByteArray): ByteArray
}
