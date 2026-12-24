package dev.polymatheiia.pigeon

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Puts fakes behind the screens: Messenger's, and Signal's in a build that has Signal. [added]: the account is there. */
fun useSignal(messenger: FakeEngineApi, signal: FakeEngineApi, added: Boolean = true) {
    Engine.reset()
    wipeSignal()
    SignalBuild.present = { true }
    // The bytes stand for the picture: the screen says which text they were made of.
    SignalBuild.qr = { SignalFakes.picture(it) }
    Engine.open = { _, listener -> messenger.also { it.listener = listener } }
    if (added) Accounts.mark(context, "signal")
    Engine.signalFactory = { _, slot ->
        { emit ->
            signal.listener = emit
            signal.network = slot
            signalSource(signal, slot)
        }
    }
}

object SignalFakes {
    /** The texts the screen asked a picture of, in order. */
    val drawn = java.util.concurrent.CopyOnWriteArrayList<String>()

    fun picture(text: String): ByteArray {
        drawn += text
        val bitmap = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
        return java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }
}

fun wipeSignal() {
    SignalFakes.drawn.clear()
    Accounts.dir(context, "signal").deleteRecursively()
    File(context.filesDir, "signal.key").delete()
    Accounts.reset()
}

/** A login step as the engine writes it. */
fun signalStep(type: String, data: String = ""): () -> String = {
    JSONObject().put("type", type).put("id", type).put("instructions", "").put("url", "").put("userAgent", "")
        .put("waitForURLPattern", "").put("cookies", JSONArray()).put("fields", JSONArray())
        .put("display", if (type == "display_and_wait") "qr" else "").put("displayData", data).toString()
}
