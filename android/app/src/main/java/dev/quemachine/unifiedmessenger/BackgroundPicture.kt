package dev.quemachine.unifiedmessenger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File

/**
 * The chat background picture, copied into app storage: the gallery hands over a one-time read of the picture, so no
 * storage permission is asked for, and the picture stays after the gallery forgets it. It is scaled down on the way.
 */
object BackgroundPicture {
    private const val LONG_EDGE = 1600

    fun file(context: Context) = File(context.applicationContext.filesDir, "background.jpg")

    /** Blocks (reads and writes a picture), so never on the main thread. False if the picture cannot be read. */
    fun save(context: Context, source: Uri): Boolean {
        val app = context.applicationContext
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            app.contentResolver.openInputStream(source)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= LONG_EDGE) sample *= 2
            val bitmap = app.contentResolver.openInputStream(source)!!.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return false
            // Written beside the final file and moved, so a failure never leaves half a picture.
            val temp = File(file(app).path + ".new")
            temp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            bitmap.recycle()
            check(temp.renameTo(file(app)) || (file(app).delete() && temp.renameTo(file(app))))
            true
        }.getOrDefault(false)
    }

    fun exists(context: Context) = file(context).isFile

    fun remove(context: Context) {
        file(context).delete()
    }

    /** A small version for a preview or a screen; null if there is no picture. */
    fun load(context: Context, maxEdge: Int = 800): Bitmap? {
        val f = file(context)
        if (!f.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
