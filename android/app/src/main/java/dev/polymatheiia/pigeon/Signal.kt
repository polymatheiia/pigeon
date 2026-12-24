package dev.polymatheiia.pigeon

import dev.polymatheiia.pigeon.mobile.Listener
import dev.polymatheiia.pigeon.mobile.Mobile
import dev.polymatheiia.pigeon.mobile.Session
import java.lang.reflect.InvocationTargetException

/** Signal's chats are all end-to-end encrypted, groups too; files go up to 100 MB, voice messages are AAC. */
val SIGNAL = EngineConfig("", 100_000_000L, VoiceFormat.M4A)

/** The Signal account's source. Linking it stays on the engine. Its name in the label is the number it is linked as. */
fun signalSource(api: EngineNetwork, slot: String = NetworkKind.SIGNAL.id) =
    EngineSource(api, slot, { Accounts.label(slot) { api.accountName() } }, SIGNAL)

/**
 * What only an engine built with Signal has (engine/build-aar.sh with SIGNAL=1), so it is reached by name: the app
 * compiles and runs with either engine. Tests put fakes here.
 */
object SignalBuild {
    private fun method(name: String) = Mobile::class.java.methods.firstOrNull { it.name == name }

    private val built by lazy { method("openSignal") != null }
    private val standardPresent = { built }
    private val standardQR: (String) -> ByteArray = { call("signalQR", it) as ByteArray }

    var present: () -> Boolean = standardPresent

    /** The text of a "qr" login step drawn as a PNG. */
    var qr: (String) -> ByteArray = standardQR

    fun open(dir: String, key: ByteArray, fileKey: ByteArray, slot: String, listener: Listener): Session =
        call("openSignal", dir, key, fileKey, slot, listener) as Session

    private fun call(name: String, vararg args: Any): Any? = try {
        checkNotNull(method(name)) { "This build of Pigeon has no Signal." }.invoke(null, *args)
    } catch (e: InvocationTargetException) {
        // The engine's own words.
        throw e.targetException
    }

    /** Whether a test left a fake here; it is taken away either way. */
    fun reset(): Boolean {
        val changed = present !== standardPresent || qr !== standardQR
        present = standardPresent
        qr = standardQR
        return changed
    }
}
