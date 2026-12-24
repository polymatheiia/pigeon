package dev.polymatheiia.pigeon

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import java.io.File

/**
 * Profile pictures, asked for only when a row that shows one is on screen. A picture is asked for once for each
 * chat while the process runs: the engine keeps the file. After a failure, which may only have been a lost connection, it is
 * asked for again once [RETRY_MS] have passed; after a rate answer ([EngineFault.PICTURE_RATE]), the next time it is shown.
 * Main thread only.
 */
internal object Pictures {
    private const val SIZE_PX = 96
    private const val RETRY_MS = 30 * 60 * 1000L

    /** The clock of the wait after a failure. Tests move it. */
    var now: () -> Long = android.os.SystemClock::elapsedRealtime

    /** When a picture that failed may be asked for again. */
    private val retryAt = HashMap<ChatKey, Long>()
    private val bitmaps = object : LruCache<ChatKey, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: ChatKey, value: Bitmap) = value.byteCount
    }
    private val asked = mutableSetOf<ChatKey>()

    /** Every call that asked a network for a picture, for tests. */
    val requests = mutableListOf<ChatKey>()

    /** Called when a picture arrives, so that the lists that wanted it draw again: one per owner, until it stops listening. */
    private val listeners = LinkedHashMap<Any, () -> Unit>()

    fun listen(owner: Any, onLoaded: () -> Unit) {
        listeners[owner] = onLoaded
    }

    fun unlisten(owner: Any) {
        listeners.remove(owner)
    }

    /** The network was logged out of. */
    fun forget(network: String) {
        bitmaps.snapshot().keys.filter { it.network == network }.forEach { bitmaps.remove(it) }
        asked.removeAll { it.network == network }
        retryAt.keys.removeAll { it.network == network }
    }

    fun reset() {
        bitmaps.evictAll()
        asked.clear()
        retryAt.clear()
        now = android.os.SystemClock::elapsedRealtime
        requests.clear()
    }

    /**
     * Shows the chat's picture in [view] if there is one, and asks for it first if it was not asked for. [placeholder]
     * stands in until it arrives, or for good when the chat has none.
     */
    fun show(context: Context, view: ImageView, key: ChatKey, placeholder: Drawable? = null) {
        val bitmap = bitmaps.get(key)
        if (bitmap != null) view.setImageBitmap(bitmap) else view.setImageDrawable(placeholder)
        // The room is kept even with nothing to show: the picture arrives later and must not move the name beside it.
        view.visibility = if (bitmap != null || placeholder != null) View.VISIBLE else View.INVISIBLE
        if (bitmap != null) return
        if (retryAt[key]?.let { now() >= it } == true) asked.remove(key)
        if (!asked.add(key)) return
        retryAt.remove(key)
        requests += key
        Engine.call(context, { api ->
            val path = Engine.inbox(api).source(key.network).profilePicture(key.id)
            if (path.isEmpty() || !File(path).exists()) null else decode(context, path)
        }) { result ->
            // The engine's limiter only asks for a wait: it is not a failure, so the next time the row is shown it asks again.
            // The same when the engine is still connecting or halted: it gives those errors as they are, and a halt may be lifted.
            val error = result.exceptionOrNull()
            if (EngineFault.of(error) == EngineFault.PICTURE_RATE || EngineFault.notReady(error)) asked.remove(key)
            else if (error != null) retryAt[key] = now() + RETRY_MS
            val decoded = result.getOrNull() ?: return@call
            bitmaps.put(key, decoded)
            listeners.values.toList().forEach { it() }
        }
    }

    private fun decode(context: Context, path: String): Bitmap? = Vault.decode(context, path) { bounds ->
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= SIZE_PX && bounds.outHeight / (sample * 2) >= SIZE_PX) sample *= 2
        sample
    }
}
