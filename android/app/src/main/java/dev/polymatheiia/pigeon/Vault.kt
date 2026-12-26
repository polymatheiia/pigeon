package dev.polymatheiia.pigeon

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import dev.polymatheiia.pigeon.mobile.FileReader
import dev.polymatheiia.pigeon.mobile.Files
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * The files the app and its engines keep: attachments, pictures of people, what is being sent. They are encrypted
 * with one key, itself wrapped by the Android Keystore. The name says whether a file is sealed ([SUFFIX]); any other
 * is read as it is. Everything here reads or writes files: not for the main thread, except [open] for a player.
 */
object Vault {
    const val SUFFIX = ".sealed"

    /** What one call reads at least, so that small reads do not each cross into the engine. */
    private const val BLOCK = 64 * 1024

    private var files: Files? = null

    /**
     * The key, made on first run, for an engine that is being opened. The caller wipes it. Unlike a database key it
     * may be made anew when it is missing: that loses files, never a login.
     */
    @Synchronized
    fun key(context: Context): ByteArray = DatabaseKey.loadOrMake(File(context.applicationContext.filesDir, "files.key"))

    @Synchronized
    private fun files(context: Context): Files = files ?: run {
        val key = key(context)
        try {
            Files(key).also { files = it }
        } finally {
            key.fill(0)
        }
    }

    /** Throws an IOException if the file is not there, was changed, or was sealed with another key. */
    fun open(context: Context, file: File): VaultFile = VaultFile(io { files(context).open(file.path) })

    /** Writes a sealed file. If [block] throws, nothing is left and what was there before stays. */
    fun <T> write(context: Context, file: File, block: (OutputStream) -> T): T {
        val writer = io { files(context).create(file.path) }
        try {
            val out = BufferedOutputStream(object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()))
                override fun write(b: ByteArray, off: Int, len: Int) =
                    io { writer.write(if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len)) }
            }, BLOCK)
            val result = block(out)
            out.flush()
            io { writer.commit() }
            return result
        } finally {
            // After a commit there is nothing left to close.
            runCatching { writer.close() }
        }
    }

    /** A plain copy of a file, sealed or not, for what a network's library has to read. The caller removes it. */
    fun plainCopy(context: Context, from: File, to: File) {
        open(context, from).stream().use { input -> to.outputStream().use { input.copyTo(it) } }
    }

    /** The picture in the file, made smaller by the step that [sample] gives for its size; null if it is not one. */
    fun decode(context: Context, path: String, sample: (BitmapFactory.Options) -> Int): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open(context, File(path)).stream().use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null
        else open(context, File(path)).stream().use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample(bounds) })
        }
    } catch (e: IOException) {
        null
    }

    /** The engine's errors come as plain exceptions; to who reads a file they are errors of reading it. */
    internal fun <T> io(call: () -> T): T = try {
        call()
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        throw IOException(e.message)
    }
}

/** An open file. It may be read from several threads. */
class VaultFile internal constructor(private val reader: FileReader) : Closeable {
    val size: Long = reader.size()

    /** Reads until [count] bytes are there or the content ends, and returns how many: -1 at the end. */
    fun readAt(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        if (count == 0) return 0
        var done = 0
        while (done < count) {
            val part = Vault.io { reader.readAt(position + done, (count - done).toLong()) } ?: break
            if (part.isEmpty()) break
            part.copyInto(buffer, offset + done)
            done += part.size
        }
        return if (done == 0) -1 else done
    }

    /** The content from the start. Closing it closes the file. */
    fun stream(): InputStream = object : InputStream() {
        private var at = 0L

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            readAt(at, b, off, len).also { if (it > 0) at += it }

        override fun available(): Int = (size - at).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        override fun close() = this@VaultFile.close()
    }.buffered(64 * 1024)

    /** For a player. Closing it closes the file; a player does that when it is released. */
    fun source(): MediaDataSource = object : MediaDataSource() {
        override fun getSize(): Long = this@VaultFile.size
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
            this@VaultFile.readAt(position, buffer, offset, size)
        override fun close() = this@VaultFile.close()
    }

    override fun close() {
        runCatching { reader.close() }
    }
}
