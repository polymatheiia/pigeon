package dev.polymatheiia.pigeon

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** What the files of [SimplexSource] need from it. */
internal interface SimplexFilesHost {
    val session: SimplexSession

    /** The item of a message, from what was seen or else from the core. */
    fun itemOf(messageID: String): JSONObject

    /** Takes in an AChatItem the core answered, and returns its chat and item. */
    fun noted(entry: JSONObject): Pair<String, JSONObject>?

    fun announce(type: String, chatID: String, messageID: String, status: String)
}

/**
 * The files of messages. The core keeps them encrypted in its own folder, each with a key in its database. To be
 * shown a file is decrypted and sealed with the [Vault] ([TelegramKept] does the sealing and the trimming), and the
 * plain copy deleted at once. To be sent it is copied, encrypted by the core into its folder and then forgotten.
 */
internal class SimplexFiles(context: Context, private val host: SimplexFilesHost) {
    private val context = context.applicationContext
    private val session get() = host.session
    private val files get() = File(session.dir, SimplexSession.FILES)
    private val kept = TelegramKept(this.context, File(session.dir, MEDIA))

    /** One file being received, and whoever waits for it. */
    private class Receiving(val messageID: String) {
        val done = CompletableFuture<JSONObject>()
        @Volatile var lastUpdate = System.nanoTime()
        /** The core was at it already, on its own or for a fetch before this process. */
        @Volatile var joined = false
    }

    private val receiving = ConcurrentHashMap<Long, Receiving>()

    /** The messages whose file is asked for just now, and those of them given up before the core was told. */
    private val fetching = ConcurrentHashMap.newKeySet<String>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()

    /** The messages whose file the owner said may be received from a server that sees the phone's address. */
    private val approved = ConcurrentHashMap.newKeySet<String>()

    fun approve(messageID: String) {
        approved.add(messageID)
    }

    private fun question() = NeedsApproval(context.getString(R.string.sx_file_unapproved))

    fun keptPath(messageID: String, file: SxFile): String = kept.find(messageID, file.id.toString())?.path.orEmpty()

    /** The path of the message's sealed file, received first if need be. */
    fun fetch(messageID: String): String {
        fetching.add(messageID)
        try {
            return fetched(messageID)
        } finally {
            fetching.remove(messageID)
            cancelled.remove(messageID)
        }
    }

    private fun fetched(messageID: String): String {
        val item = host.itemOf(messageID)
        val file = sxFile(item) ?: throw IllegalStateException("This message has no file")
        kept.findAny(messageID, file.id.toString())?.let { return it.path }
        val there = if (here(file)) file else sxFile(receive(messageID, file)) ?: throw IllegalStateException(GONE)
        val sealed = keep(messageID, there)
        kept.trim(CACHE)
        return sealed.path
    }

    private fun here(file: SxFile) = file.path.isNotEmpty() && file.status !in WAITING && File(files, file.path).isFile

    private fun receive(messageID: String, file: SxFile): JSONObject {
        val waiter = receiving.getOrPut(file.id) { Receiving(messageID) }
        try {
            // After the waiter is there for [cancel] to find: one of the two sees the other.
            if (messageID in cancelled) throw IllegalStateException("Cancelled")
            try {
                accept(file.id, session.tor || messageID in approved)?.let { waiter.done.complete(it) }
            } catch (e: SxError) {
                if (e.type != "fileAlreadyReceiving") throw e
                waiter.joined = true
                // It may have finished before anyone waited: its event then only changed the item.
                host.itemOf(messageID).takeIf { sxFile(it)?.status == "rcvComplete" }?.let { waiter.done.complete(it) }
            }
            while (true) {
                try {
                    return waiter.done.get(1, TimeUnit.SECONDS)
                } catch (e: TimeoutException) {
                    if (System.nanoTime() - waiter.lastUpdate > STALL_NS) throw IllegalStateException("Unavailable: the download stalled")
                } catch (e: ExecutionException) {
                    throw e.cause as? NeedsApproval ?: IllegalStateException(e.cause?.message ?: GONE)
                }
            }
        } catch (e: SxError) {
            throw if (e.type == "fileNotApproved") question() else e
        } finally {
            receiving.remove(file.id, waiter)
        }
    }

    /**
     * Tells the core to receive the file. Receiving from a server the owner did not choose shows it the phone's IP
     * address, unless all goes over Tor: without [approved] the core refuses such a file. Returns the item when the
     * file is there already.
     */
    private fun accept(fileID: Long, approved: Boolean): JSONObject? {
        val answer = session.send("/freceive $fileID ${if (approved) "approved_relays=on " else ""}encrypt=on")
        if (answer.optString("type") == "rcvFileAcceptedSndCancelled") throw IllegalStateException(GONE)
        val item = answer.optJSONObject("chatItem")?.let(host::noted)?.second ?: return null
        return item.takeIf { sxFile(it)?.status == "rcvComplete" }
    }

    /** Pictures, voice messages and short videos come by themselves, as far as the core's own app does it. */
    fun autoReceive(item: JSONObject) {
        val file = sxFile(item) ?: return
        if (file.status != "rcvInvitation") return
        // A refusal (a server not approved) leaves it for a tap.
        if (file.size <= autoLimit(item)) runCatching { accept(file.id, session.tor) }
    }

    /** Up to what size a file of this message comes by itself, below 0 when it never does. */
    private fun autoLimit(item: JSONObject): Long = when (sxMsgType(item)) {
        "image", "voice" -> AUTO_BYTES
        "video" -> AUTO_VIDEO_BYTES
        else -> -1
    }

    /** An event about a file, on the session's thread. */
    fun event(type: String, event: JSONObject) {
        val noted = event.optJSONObject("chatItem")?.let(host::noted) ?: event.optJSONObject("chatItem_")?.let(host::noted)
        val id = noted?.second?.let(::sxFile)?.id
            ?: event.optJSONObject("rcvFileTransfer")?.optLong("fileId")
            ?: return
        val waiter = receiving[id]
        val messageID = noted?.let { "${it.first}/${sxItemID(it.second)}" } ?: waiter?.messageID ?: return
        val chat = messageID.substringBeforeLast('/')
        when (type) {
            "rcvFileComplete" -> {
                val item = noted?.second ?: return
                // Small ones are sealed now, so that the thread shows them; a large one by whoever waits for it.
                if (waiter != null) waiter.done.complete(item) else sxFile(item)?.takeIf { it.size <= SEAL_NOW_BYTES }?.let {
                    runCatching { keep(messageID, it) }
                }
                host.announce("message", chat, messageID, "")
            }
            "rcvFileProgressXFTP" -> {
                waiter?.lastUpdate = System.nanoTime()
                host.announce("progress", chat, messageID, "${event.optLong("receivedSize")}/${event.optLong("totalSize")}")
            }
            "rcvFileError", "rcvFileSndCancelled" -> {
                waiter?.done?.completeExceptionally(IllegalStateException(GONE))
                host.announce("message", chat, messageID, "")
            }
            "sndFileCompleteXFTP", "sndFileError" -> host.announce("message", chat, messageID, "")
        }
    }

    /**
     * An item changed. A file that goes back to be received while it is waited for was refused: its description came
     * after it was accepted, and named a server that would see the phone's address.
     */
    fun updated(item: JSONObject) {
        val file = sxFile(item) ?: return
        if (file.status == "rcvInvitation" || file.status == "rcvAborted") receiving[file.id]?.done?.completeExceptionally(question())
    }

    /**
     * Stops a fetch. The core is told only where it downloads because somebody asked: telling it to cancel deletes what
     * it has, which would undo its own download of a picture, and for a file going out would delete the upload.
     */
    fun cancel(messageID: String) {
        if (messageID in fetching) cancelled.add(messageID)
        val item = host.itemOf(messageID)
        val file = sxFile(item) ?: return
        val waiter = receiving[file.id] ?: return
        waiter.done.completeExceptionally(IllegalStateException("Cancelled"))
        if (!file.status.startsWith("rcv") || waiter.joined && file.size <= autoLimit(item)) return
        // The item is an invitation again, and must be seen as one.
        session.send("/fcancel ${file.id}").optJSONObject("chatItem_")?.let(host::noted)
    }

    fun touch(messageIDs: List<String>) = kept.touch(messageIDs)
    fun forget(messageIDs: List<String>) = kept.forget(messageIDs)

    private fun temporary(name: String): File {
        val folder = File(File(session.dir, SimplexSession.TEMPORARY), UUID.randomUUID().toString()).apply { mkdirs() }
        return File(folder, name)
    }

    private fun <T> plain(name: String, block: (File) -> T): T {
        val file = temporary(name)
        try {
            return block(file)
        } finally {
            file.parentFile?.deleteRecursively()
        }
    }

    /** Seals what the core has for the message. */
    private fun keep(messageID: String, file: SxFile): File = plain("in") { plain ->
        val from = File(files, file.path)
        if (file.key.isEmpty()) from.copyTo(plain) else session.transport().decryptFile(from.path, file.key, file.nonce, plain.path)
        kept.keep(messageID, file.id.toString(), plain) ?: throw IllegalStateException(GONE)
    }

    /** A file on its way out: encrypted in the core's folder, the plain copy still there to be sealed or dropped. */
    class Outgoing(val message: JSONObject, val plain: File, val stored: File)

    /** Encrypts the file at [path] for the core and says what message carries it. */
    fun prepare(
        path: String, kind: MediaKind, name: String, durationMS: Long, maxBytes: Long,
    ): Outgoing {
        val original = File(path)
        val plain: File
        try {
            if (!original.isFile) throw IOException()
            val length = Vault.open(context, original).use { it.size }
            require(length > 0) { "The file is empty" }
            require(length <= maxBytes) { "The file is too large for SimpleX" }
            plain = temporary(safeName(name.ifEmpty { original.name.removeSuffix(Vault.SUFFIX) }))
            Vault.open(context, original).stream().use { input -> plain.outputStream().use { input.copyTo(it) } }
        } catch (e: IOException) {
            throw IllegalArgumentException("The file cannot be read")
        }
        files.mkdirs()
        val stored = unused(plain.name)
        try {
            val crypto = session.transport().encryptFile(plain.path, stored.path)
            val seconds = ((durationMS + 500) / 1000).toInt()
            val content = JSONObject().put("text", "")
            when (kind) {
                MediaKind.PHOTO -> content.put("type", "image").put("image", preview(BitmapFactory.decodeFile(plain.path, sampled(plain))))
                MediaKind.VIDEO -> content.put("type", "video").put("image", preview(frame(plain))).put("duration", seconds)
                MediaKind.VOICE -> content.put("type", "voice").put("duration", seconds)
                else -> content.put("type", "file")
            }
            val source = JSONObject().put("filePath", stored.name).put("cryptoArgs", crypto)
            return Outgoing(JSONObject().put("fileSource", source).put("msgContent", content).put("mentions", JSONObject()), plain, stored)
        } catch (e: Exception) {
            drop(Outgoing(JSONObject(), plain, stored), sent = false)
            throw e
        }
    }

    /**
     * The file of a message that is sent again, under a name of its own: taking the old message off the phone takes its
     * file with it. The copy is as encrypted as the file, under the same key.
     */
    fun copy(source: JSONObject): JSONObject {
        val from = File(files, source.optString("filePath"))
        if (!from.isFile) throw IllegalStateException(GONE)
        val to = unused(from.name)
        from.copyTo(to)
        return JSONObject(source.toString()).put("filePath", to.name)
    }

    /** Drops a [copy] that did not go out. */
    fun dropCopy(source: JSONObject) {
        File(files, source.optString("filePath")).delete()
    }

    /** The message went out as [messageID]: the owner's own copy is kept for the screen. */
    fun sent(messageID: String, outgoing: Outgoing) {
        sxFile(host.itemOf(messageID))?.let { runCatching { kept.keep(messageID, it.id.toString(), outgoing.plain) } }
        drop(outgoing, sent = true)
    }

    fun drop(outgoing: Outgoing, sent: Boolean) {
        outgoing.plain.parentFile?.deleteRecursively()
        if (!sent) outgoing.stored.delete()
    }

    /** The name is what the receiver is given, so it stays the file's own where it can. */
    private fun unused(name: String): File {
        val stem = name.substringBeforeLast('.')
        val extension = name.substring(stem.length)
        var file = File(files, name)
        var n = 1
        while (file.exists()) file = File(files, "$stem (${n++})$extension")
        return file
    }

    private fun safeName(name: String): String =
        name.substringAfterLast('/').substringAfterLast('\\').filter { !it.isISOControl() }.trim().trimStart('.').take(100).ifEmpty { "file" }

    private fun sampled(file: File): BitmapFactory.Options {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > PREVIEW_SIDE * 2) sample *= 2
        return BitmapFactory.Options().apply { inSampleSize = sample }
    }

    private fun frame(file: File): Bitmap? = runCatching {
        MediaMetadataRetriever().use {
            it.setDataSource(file.path)
            it.getFrameAtTime(0)
        }
    }.getOrNull()

    /** The small picture a message carries: the core takes no more than a few kilobytes. */
    private fun preview(picture: Bitmap?): String {
        val full = picture ?: Bitmap.createBitmap(1, 1, Bitmap.Config.RGB_565)
        val scale = minOf(1f, PREVIEW_SIDE.toFloat() / maxOf(full.width, full.height))
        val small = Bitmap.createScaledBitmap(full, maxOf(1, (full.width * scale).toInt()), maxOf(1, (full.height * scale).toInt()), true)
        var quality = 60
        var bytes: ByteArray
        do {
            bytes = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
            quality -= 15
        } while (bytes.size > PREVIEW_BYTES && quality > 0)
        return "data:image/jpg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    /** The sealed picture of a chat from its data URI, "" when it has none. */
    fun picture(chatID: String, image: String): String {
        if (!image.startsWith("data:image/")) return ""
        val owner = "picture:$chatID"
        val unique = image.hashCode().toString()
        kept.find(owner, unique)?.let { return it.path }
        return runCatching {
            plain("picture") { plain ->
                plain.writeBytes(Base64.decode(image.substringAfter(','), Base64.DEFAULT))
                kept.keep(owner, unique, plain)?.path.orEmpty()
            }
        }.getOrDefault("")
    }

    private companion object {
        const val MEDIA = "media"
        const val GONE = "Unavailable: the file is gone"
        val WAITING = setOf("rcvInvitation", "rcvAccepted", "rcvTransfer", "rcvCancelled", "rcvAborted", "rcvError", "rcvWarning")
        const val AUTO_BYTES = 510L * 1024
        const val AUTO_VIDEO_BYTES = 1023L * 1024
        const val SEAL_NOW_BYTES = 2L * 1024 * 1024
        const val CACHE = 512L shl 20
        const val STALL_NS = 120_000_000_000L
        const val PREVIEW_SIDE = 160
        const val PREVIEW_BYTES = 10_000
    }
}
