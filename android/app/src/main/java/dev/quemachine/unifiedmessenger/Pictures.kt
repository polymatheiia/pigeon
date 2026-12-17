package dev.quemachine.unifiedmessenger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import java.io.File

/**
 * Profile pictures, asked for only when a row that shows one is on screen. A picture is asked for once for each
 * chat while the process runs: the engine keeps the file, and a failure is not asked again until the next start.
 * Main thread only.
 */
internal object Pictures {
    private const val SIZE_PX = 96
    private val bitmaps = object : LruCache<ChatKey, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: ChatKey, value: Bitmap) = value.byteCount
    }
    private val asked = mutableSetOf<ChatKey>()

    /** Every call that asked a network for a picture, for tests. */
    val requests = mutableListOf<ChatKey>()

    /** Called when a picture arrives, so that the list that wanted it draws again. */
    var onLoaded: () -> Unit = {}

    fun reset() {
        bitmaps.evictAll()
        asked.clear()
        requests.clear()
    }

    /** Shows the chat's picture in [view] if there is one, and asks for it first if it was not asked for. */
    fun show(context: Context, view: ImageView, key: ChatKey) {
        val bitmap = bitmaps.get(key)
        view.setImageBitmap(bitmap)
        view.visibility = if (bitmap != null) View.VISIBLE else View.GONE
        if (bitmap != null || !asked.add(key)) return
        requests += key
        Engine.call(context, { api ->
            val path = Engine.inbox(api).source(key.network).profilePicture(key.id)
            if (path.isEmpty() || !File(path).exists()) null else decode(path)
        }) { result ->
            val decoded = result.getOrNull() ?: return@call
            bitmaps.put(key, decoded)
            onLoaded()
        }
    }

    private fun decode(path: String): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= SIZE_PX && bounds.outHeight / (sample * 2) >= SIZE_PX) sample *= 2
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
