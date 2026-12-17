package dev.quemachine.unifiedmessenger

import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.content.FileProvider

/**
 * A second provider over the same files, for the tests of the share screen: what another app
 * shares comes from a provider that is not ours. What a file does when it is opened depends on the
 * start of its display name: "stall-" gives nothing and then ends, "drip-" gives a byte now and
 * then, "boom-" fails with a message of its own, "liar-" says its size is 1 byte. Debug builds only.
 */
class ShareFixtureProvider : FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val name = uri.getQueryParameter("displayName").orEmpty()
        return when {
            name.startsWith("boom-") -> throw IllegalStateException("provider secret text")
            name.startsWith("stall-") -> pipe(0, 0)
            name.startsWith("drip-") -> pipe(30, 100)
            else -> super.openFile(uri, mode)
        }
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
        val name = uri.getQueryParameter("displayName").orEmpty()
        if (!name.startsWith("liar-")) return super.query(uri, projection, selection, args, sort)
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf(name, 1L)) }
    }

    /** A pipe that is fed one byte every pauseMS, count times, and then ended; the reader may leave before. */
    private fun pipe(count: Int, pauseMS: Long): ParcelFileDescriptor {
        val (read, write) = ParcelFileDescriptor.createPipe()
        Thread {
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                runCatching {
                    repeat(count) {
                        Thread.sleep(pauseMS)
                        out.write(1)
                    }
                    // A stall ends by itself after a while, so that a test that is not stopped finds out.
                    if (count == 0) Thread.sleep(4000)
                }
            }
        }.apply { isDaemon = true }.start()
        return read
    }
}
