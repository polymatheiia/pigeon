package dev.polymatheiia.pigeon

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * libsignal inside the engine, beside TDLib and its own OpenSSL. Skipped in a
 * build without Signal (engine/build-aar.sh with SIGNAL=1 has it), so the
 * calls go by reflection. Nothing is linked and nothing reaches Signal.
 */
@RunWith(AndroidJUnit4::class)
class SignalLibraryTest {
    private val mobile = Class.forName("dev.polymatheiia.pigeon.mobile.Mobile")

    private fun method(name: String) = mobile.methods.firstOrNull { it.name == name }

    @Test
    fun keyPairAndStoreBesideTdlib() {
        val check = method("checkSignalLibrary")
        assumeTrue("built without Signal", check != null)
        val tdlib = runCatching { System.loadLibrary("tdjsonjava") }.isSuccess
        check!!.invoke(null)

        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "signal-check")
        dir.deleteRecursively()
        dir.mkdirs()
        val session = method("openSignal")!!
            .invoke(null, dir.absolutePath, ByteArray(32), ByteArray(32), "signal", null)!!
        session.javaClass.getMethod("close").invoke(session)
        check.invoke(null)
        Log.i("SignalLibraryTest", "libsignal works, TDLib loaded: $tdlib")
        dir.deleteRecursively()
    }
}
