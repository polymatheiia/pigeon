package dev.polymatheiia.pigeon

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.util.UUID

/** The longest side of a photo that is sent as a photo. */
private const val LONG_EDGE = 2048
private const val JPEG_QUALITY = 85
internal const val UNREADABLE = "This file cannot be read"

/**
 * A file that is ready to send, in the capture directory. The caller deletes it once the
 * send call has returned. width and height are the picture's and durationMS the recording's.
 */
data class Prepared(
    val path: String,
    val kind: MediaKind,
    val mime: String,
    val name: String,
    val width: Int = 0,
    val height: Int = 0,
    val durationMS: Long = 0,
)

/**
 * A reason that is ours to show on screen. Anything else that goes wrong while a source is read,
 * a provider's own message among it, is shown as [UNREADABLE].
 */
internal class Refused(message: String) : IllegalStateException(message)

/**
 * The chats a file or text is being prepared or sent to, for the whole process: a recreated screen,
 * another screen and the share screen all see it. Main thread only.
 */
internal object Sending {
    private val keys = mutableSetOf<ChatKey>()

    /** True once for the one who gets to send; a second asker in the same frame finds it taken. */
    fun claim(key: ChatKey) = keys.add(key)

    fun release(key: ChatKey) {
        keys -= key
    }

    operator fun contains(key: ChatKey) = key in keys
}

/**
 * Temporary copies of what is being sent, in engine/media/capture/ under random names. The engine
 * sweeps only the files of media/ itself, and only when it opens, so it leaves this directory alone.
 * A copy that is in use is not swept away by a screen that opens meanwhile. The copies are sealed: only the camera
 * app needs a plain file to write into.
 */
internal object Captures {
    private val inUse = mutableSetOf<String>()

    fun dir(context: Context) = File(Engine.dataDir(context), "media/capture")

    @Synchronized
    fun create(context: Context, extension: String = Vault.SUFFIX): File {
        val dir = dir(context).apply { mkdirs() }
        return File(dir, UUID.randomUUID().toString() + extension).also {
            it.createNewFile()
            inUse += it.path
        }
    }

    /** A file made earlier, which a screen that came back is still waiting for. */
    @Synchronized
    fun hold(context: Context, file: File): File? =
        file.takeIf { it.parentFile == dir(context) && it.isFile }?.also { inUse += it.path }

    @Synchronized
    fun drop(file: File) {
        inUse -= file.path
        file.delete()
    }

    /** What an earlier run left, and nobody is using. */
    @Synchronized
    fun sweep(context: Context) {
        // A sealed file is written under a name of its own until it is whole: it belongs to one that is in use.
        dir(context).listFiles().orEmpty()
            .filter { it.isFile && it.path !in inUse && (inUse.isEmpty() || !it.name.endsWith(".tmp")) }
            .forEach { it.delete() }
    }
}

/**
 * Copies what the owner picked into the capture directory and makes it ready to send: a photo is
 * made smaller, a file is left as it is. It throws with a message for the screen, and leaves nothing
 * behind when it does. It reads and writes files: not for the main thread.
 *
 * asFile keeps the bytes, the type and the name; otherwise a picture becomes a JPEG of at most
 * 2048 pixels on its long side, turned upright, and a video keeps its bytes.
 */
fun prepare(context: Context, uri: Uri, asFile: Boolean, maxBytes: Long = Long.MAX_VALUE): Prepared =
    prepare(context, uri, asFile, maxBytes, null)

/** With a guard, what is read counts against its budget, and it can stop the copy at any time. */
internal fun prepare(context: Context, uri: Uri, asFile: Boolean, maxBytes: Long, guard: CopyGuard?): Prepared {
    // A picker hands out content. Another scheme would be a path into the app's own files.
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || guard?.stopped == true) throw Refused(UNREADABLE)
    val resolver = context.contentResolver
    val (label, declared) = describe(resolver, uri)
    if (declared > maxBytes) throw tooLarge(context, maxBytes)
    if (guard != null && declared > guard.bytesLeft) throw guard.overBudget(context)

    val copy = Captures.create(context)
    try {
        copyBounded(resolver, uri, copy, maxBytes, context, guard)
        val mime = mimeOf(resolver, uri, label).let { if (it == OCTET_STREAM && !asFile) sniffed(context, copy) ?: it else it }
        val name = safeFileName(label)
        return when {
            asFile -> Prepared(copy.path, MediaKind.FILE, mime, name)
            mime.startsWith("image/") -> photo(context, copy, name).also { Captures.drop(copy) }
            mime.startsWith("video/") -> video(context, copy, mime, name)
            else -> Prepared(copy.path, MediaKind.FILE, mime, name)
        }
    } catch (e: Throwable) {
        Captures.drop(copy)
        // What a source says about itself is not shown.
        throw if (e is RuntimeException && e !is Refused) Refused(UNREADABLE) else e
    }
}

/** The name the provider gives and the size it declares, or "" and -1. */
private fun describe(resolver: ContentResolver, uri: Uri): Pair<String, Long> = runCatching {
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !cursor.isNull(it) }?.let(cursor::getString)
        val size = cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !cursor.isNull(it) }?.let(cursor::getLong)
        (name ?: "") to (size ?: -1L)
    }
}.getOrNull() ?: ("" to -1L)

private fun tooLarge(context: Context, maxBytes: Long) =
    Refused("This file is too large. The limit is ${Formatter.formatShortFileSize(context, maxBytes)}")

/** One byte past the limit shows a file that is larger than it said. */
private fun copyBounded(
    resolver: ContentResolver,
    uri: Uri,
    to: File,
    maxBytes: Long,
    context: Context,
    guard: CopyGuard?,
) {
    val copied = try {
        val input = resolver.openInputStream(uri) ?: throw Refused(UNREADABLE)
        // Closing the stream from the guard is what ends a read that does not return.
        val watch = guard?.watching(input)
        try {
            input.use { source ->
                Vault.write(context, to) { out ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) throw tooLarge(context, maxBytes)
                        guard?.read(read, context)
                        out.write(buffer, 0, read)
                    }
                    // A read that ended because the guard closed the stream is not the end of the file.
                    if (guard?.stopped == true) throw Refused(UNREADABLE)
                    total
                }
            }
        } finally {
            watch?.cancel(false)
        }
    } catch (e: IOException) {
        throw Refused(UNREADABLE)
    } catch (e: SecurityException) {
        throw Refused(UNREADABLE)
    } catch (e: IllegalArgumentException) {
        throw Refused(UNREADABLE)
    }
    if (copied == 0L) throw Refused("This file is empty")
}

/**
 * What one share may copy in all, and how it is stopped. bytesLeft is spent by the copying thread; a
 * read that makes no progress for stallMS is ended by closing its stream, and so is a copy whose
 * screen has been left. Either way the read fails and the copy is deleted.
 */
internal class CopyGuard(private val stallMS: Long) {
    @Volatile
    var bytesLeft = Long.MAX_VALUE

    private var limit = Long.MAX_VALUE

    @Volatile
    var stopped = false
        private set

    @Volatile
    private var stream: java.io.Closeable? = null

    @Volatile
    private var progressAt = SystemClock.elapsedRealtime()

    fun budget(bytes: Long) {
        limit = bytes
        bytesLeft = bytes
    }

    fun overBudget(context: Context) =
        Refused("This is too large to share at once. The limit is ${Formatter.formatShortFileSize(context, limit)}")

    /** Counts what was read, and fails the copy that goes past the budget. */
    fun read(bytes: Int, context: Context) {
        progressAt = SystemClock.elapsedRealtime()
        bytesLeft -= bytes
        if (bytesLeft < 0) throw overBudget(context)
    }

    /** Ends a read that is blocked, now and for every later one. */
    fun stop() {
        stopped = true
        runCatching { stream?.close() }
    }

    fun watching(input: java.io.Closeable): java.util.concurrent.ScheduledFuture<*> {
        stream = input
        progressAt = SystemClock.elapsedRealtime()
        if (stopped) stop()
        val every = maxOf(50L, stallMS / 4)
        return watchdog.scheduleWithFixedDelay({
            if (SystemClock.elapsedRealtime() - progressAt > stallMS) stop()
        }, every, every, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private companion object {
        val watchdog: java.util.concurrent.ScheduledExecutorService =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor { Thread(it, "copy-watchdog").apply { isDaemon = true } }
    }
}

private const val OCTET_STREAM = "application/octet-stream"

/** What the bytes are, for a source that did not say: a picture the decoder knows. */
private fun sniffed(context: Context, file: File): String? = boundsOf(context, file).outMimeType

private fun boundsOf(context: Context, file: File) = BitmapFactory.Options().apply {
    inJustDecodeBounds = true
    Vault.open(context, file).stream().use { BitmapFactory.decodeStream(it, null, this) }
}

private val MIME = Regex("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+")

private fun mimeOf(resolver: ContentResolver, uri: Uri, name: String): String {
    val given = runCatching { resolver.getType(uri) }.getOrNull()?.substringBefore(';')?.trim()?.lowercase()
    val guessed = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
    return listOfNotNull(given, guessed).firstOrNull { MIME.matches(it) && it != OCTET_STREAM }
        ?: OCTET_STREAM
}

/** The photo as a JPEG, turned upright. The copy it is made from is not touched. */
private fun photo(context: Context, from: File, name: String): Prepared {
    val bounds = boundsOf(context, from)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw Refused("This picture cannot be read")
    // The biggest step down that still leaves the long side at 2048 or more; the rest is a scale.
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= LONG_EDGE) sample *= 2
    val decoded = try {
        Vault.decode(context, from.path) { sample }
    } catch (e: OutOfMemoryError) {
        null
    } ?: throw Refused("This picture cannot be read")

    val orientation = runCatching {
        Vault.open(context, from).stream().use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> { setRotate(180f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSPOSE -> { setRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { setRotate(-90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
        }
        val scale = minOf(1f, LONG_EDGE / maxOf(decoded.width, decoded.height).toFloat())
        postScale(scale, scale)
    }
    val out = Captures.create(context)
    try {
        var upright = try {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        } catch (e: OutOfMemoryError) {
            throw Refused("This picture is too large to send as a picture")
        }
        if (upright !== decoded) decoded.recycle()
        // A JPEG has no transparency: it would turn black.
        if (upright.hasAlpha()) {
            val flat = Bitmap.createBitmap(upright.width, upright.height, Bitmap.Config.ARGB_8888)
            Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(upright, 0f, 0f, null) }
            upright.recycle()
            upright = flat
        }
        val written = Vault.write(context, out) { upright.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
        val width = upright.width
        val height = upright.height
        upright.recycle()
        if (!written) throw Refused("This picture cannot be prepared")
        return Prepared(out.path, MediaKind.PHOTO, "image/jpeg", jpegName(name), width, height)
    } catch (e: Throwable) {
        Captures.drop(out)
        throw e
    }
}

/** The name of the picture with the extension of what it has become. */
private fun jpegName(name: String): String {
    val stem = name.substringBeforeLast('.').ifEmpty { "photo" }
    return safeFileName("$stem.jpg")
}

private fun video(context: Context, copy: File, mime: String, name: String): Prepared {
    val retriever = MediaMetadataRetriever()
    val source = Vault.open(context, copy).source()
    try {
        retriever.setDataSource(source)
        fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0L
        val turned = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION).let { it == 90L || it == 270L }
        val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
        val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
        return Prepared(
            copy.path, MediaKind.VIDEO, mime, name,
            if (turned) height else width, if (turned) width else height,
            number(MediaMetadataRetriever.METADATA_KEY_DURATION),
        )
    } catch (e: RuntimeException) {
        // What it says is only a hint: a file it cannot read is still sent.
        return Prepared(copy.path, MediaKind.VIDEO, mime, name)
    } finally {
        retriever.release()
        source.close()
    }
}
