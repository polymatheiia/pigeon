package dev.polymatheiia.pigeon

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/**
 * Hands a file to the app the owner opens or shares it with, and takes the picture of the camera app. Only files in
 * the media directory of a network are handed out. A sealed file is decrypted as it is read: no plain copy is written.
 */
class VaultProvider : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri): String {
        uri.getQueryParameter(TYPE)?.let { return it }
        val extension = label(uri).substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
        val file = fileOf(uri)
        val columns = (projection ?: COLUMNS).filter { it in COLUMNS }
        return MatrixCursor(columns.toTypedArray(), 1).apply {
            addRow(columns.map { if (it == OpenableColumns.SIZE) Vault.open(context!!, file).use(VaultFile::size) else label(uri) })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = fileOf(uri)
        if (mode != "r") {
            // Only the camera writes, into the empty file it was given.
            if (file.parentFile != Captures.dir(context!!).canonicalFile || file.name.endsWith(Vault.SUFFIX)) throw FileNotFoundException("Read only")
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        }
        if (!file.name.endsWith(Vault.SUFFIX)) return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val open = Vault.open(context!!, file)
        try {
            return context!!.getSystemService(StorageManager::class.java)
                .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, Served(open), handler)
        } catch (e: Exception) {
            open.close()
            throw FileNotFoundException("This file cannot be handed out")
        }
    }

    private class Served(private val file: VaultFile) : ProxyFileDescriptorCallback() {
        override fun onGetSize(): Long = file.size

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int = try {
            maxOf(0, file.readAt(offset, data, 0, size))
        } catch (e: Exception) {
            throw ErrnoException("read", OsConstants.EIO)
        }

        override fun onRelease() = file.close()
    }

    private fun label(uri: Uri) = safeFileName(uri.getQueryParameter(NAME).orEmpty())

    /** The file of the address, which has to be one in a media directory, however it is spelled. */
    private fun fileOf(uri: Uri): File {
        val segments = uri.pathSegments
        val root = roots(context!!)[segments.firstOrNull()] ?: throw FileNotFoundException("No such file")
        val file = File(root, segments.drop(1).joinToString("/")).canonicalFile
        if (!file.path.startsWith(root.path + "/") || !file.isFile) throw FileNotFoundException("No such file")
        return file
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = throw UnsupportedOperationException()

    companion object {
        private const val NAME = "name"
        private const val TYPE = "type"
        private val COLUMNS = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)

        /** Reads are answered here: whoever asks for one may be waiting on the main thread. */
        private val handler by lazy { Handler(HandlerThread("vault-files").apply { start() }.looper) }

        private fun roots(context: Context): Map<String, File> =
            (listOf("engine") + (NetworkKind.entries.flatMap(Accounts::slots) - Accounts.HOME))
                .associateWith { File(context.filesDir, "$it/media").canonicalFile } +
                // The sealed copies of the files of picture messages, which are only a cache.
                ("sms-parts" to File(context.cacheDir, "sms-parts").canonicalFile)

        /**
         * The address of a file, for an intent that grants it. The receiving app sees the name and the type given here,
         * not the name the file is stored under. Throws an IllegalArgumentException for a file that is not handed out.
         */
        fun uri(context: Context, file: File, name: String, mime: String): Uri {
            val path = file.canonicalPath
            val (root, dir) = roots(context).entries.firstOrNull { path.startsWith(it.value.path + "/") }
                ?: throw IllegalArgumentException("This file cannot be handed out")
            return Uri.Builder().scheme("content").authority("${context.packageName}.media").appendPath(root)
                .apply { path.removePrefix(dir.path + "/").split('/').forEach(::appendPath) }
                .appendQueryParameter(NAME, safeFileName(name))
                .apply { if (mime.isNotEmpty()) appendQueryParameter(TYPE, mime) }
                .build()
        }
    }
}
