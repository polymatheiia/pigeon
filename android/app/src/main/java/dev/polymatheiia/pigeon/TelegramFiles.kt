package dev.polymatheiia.pigeon

import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** What the file downloads of [TelegramSource] need from it. */
internal interface TelegramFilesHost {
    val session: TelegramSession

    /** Runs the block holding the source's lock, then what was queued for after it. */
    fun <T> locked(block: () -> T): T

    /** Queues [task] for after the lock, as an event is. */
    fun later(task: () -> Unit)

    /** An event of the file's progress for the message. */
    fun progress(chat: Long, messageID: String, detail: String)

    /** Runs [task] on the source's helper thread. */
    fun help(task: () -> Unit)

    /** Where Messenger keeps its media: what Telegram's share of the cache is measured against. */
    val mediaDir: File
}

/**
 * Downloading the file of a message on Telegram: one download for however many fetches wait for it, its progress, a stall
 * or a refusal as "Unavailable", cancelling, and keeping the cache within its size. State is guarded by the host's lock.
 */
internal class TelegramFiles(private val host: TelegramFilesHost) {
    private val downloads = HashMap<Int, Download>()
    private val downloading = HashMap<String, Int>()

    /** One file being downloaded, and everything that waits for it: a message with its chat, or a picture with null, which has no progress to report. */
    private class Download(val fileID: Int) {
        val done = CompletableFuture<String>()
        val messages = LinkedHashMap<String, Long?>()
        @Volatile var cancelled = false
        /** Set once TDLib has answered the download request: an earlier "not active" is not this download's. */
        @Volatile var requested = false
        @Volatile var lastUpdate = System.nanoTime()
    }

    /**
     * The path of the message's file. A file TDLib has already is returned without a request; otherwise one
     * download is asked for, however many fetches wait for it, and progress is reported as it comes. A file
     * Telegram no longer has, or a download that fails, is "Unavailable".
     */
    fun fetch(messageID: String): String {
        val (chat, number) = parseTgMessageID(messageID) ?: throw IllegalArgumentException("Not a Telegram message")
        mayFetch()
        val (path, first) = download(fileOf(chat, number), messageID, chat)
        if (first) host.help { optimize() }
        return path
    }

    /** The path of the small profile picture of a chat, downloaded if TDLib does not have it yet; "" when the chat has none. */
    fun picture(chat: Long): String {
        mayFetch()
        val photo = host.session.td.call(obj("getChat", "chat_id" to chat)).optJSONObject("photo")
        val file = photo?.optJSONObject("small") ?: return ""
        return download(file, "picture:$chat", null).first
    }

    /** The path of the file for [waiter], and whether this call is the one that had it downloaded. */
    private fun download(file: JSONObject, waiter: String, chat: Long?): Pair<String, Boolean> {
        tgPath(file).takeIf { it.isNotEmpty() }?.let { return it to false }
        val fileID = file.optInt("id")
        val (download, first) = host.locked {
            val running = downloads[fileID]
            val download = running ?: Download(fileID).also { downloads[fileID] = it }
            download.messages[waiter] = chat
            downloading[waiter] = fileID
            download to (running == null)
        }
        try {
            if (first) start(download)
            return await(download) to first
        } finally {
            host.locked {
                download.messages.remove(waiter)
                downloading.remove(waiter)
                if (download.messages.isEmpty() && downloads[fileID] === download) downloads.remove(fileID)
            }
        }
    }

    private fun mayFetch() {
        if (host.session.auth.auth == TgAuth.ENDED || host.session.isClosed) throw IllegalStateException("$UNAVAILABLE: Telegram stopped")
    }

    /** The file object of the message now, as TDLib has it. */
    private fun fileOf(chat: Long, number: Long): JSONObject {
        val message = try {
            host.session.td.call(obj("getMessage", "chat_id" to chat, "message_id" to number))
        } catch (e: TdError) {
            throw IllegalStateException("$UNAVAILABLE: the message is gone")
        }
        return tgContentFile(message.optJSONObject("content")) ?: throw IllegalStateException("This message has no file")
    }

    private fun start(download: Download) {
        try {
            val answer = host.session.td.call(
                obj("downloadFile", "file_id" to download.fileID, "priority" to 1, "offset" to 0, "limit" to 0, "synchronous" to false),
            )
            host.locked {
                download.requested = true
                fileChanged(answer)
            }
        } catch (e: TdError) {
            host.locked { fail(download, "$UNAVAILABLE: Telegram refused it") }
        }
    }

    private fun await(download: Download): String {
        while (true) {
            try {
                return download.done.get(1, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                if (System.nanoTime() - download.lastUpdate > STALL_NS) {
                    host.locked { fail(download, "$UNAVAILABLE: the download stalled") }
                }
            } catch (e: java.util.concurrent.ExecutionException) {
                throw IllegalStateException(e.cause?.message ?: UNAVAILABLE)
            }
        }
    }

    /** Stops the download of the message's file; the fetches waiting for it fail. */
    fun cancel(messageID: String) {
        val (chat, number) = parseTgMessageID(messageID) ?: throw IllegalArgumentException("Not a Telegram message")
        val fileID = host.locked { downloading[messageID] } ?: fileOf(chat, number).optInt("id")
        host.locked { downloads[fileID]?.let { it.cancelled = true; fail(it, "Cancelled") } }
        host.session.td.call(obj("cancelDownloadFile", "file_id" to fileID, "only_if_pending" to false))
    }

    /** TDLib reported a file: say how far it is, and finish the download that waits for it. */
    fun fileChanged(file: JSONObject) {
        val download = downloads[file.optInt("id")] ?: return
        val local = file.optJSONObject("local")
        download.lastUpdate = System.nanoTime()
        val path = tgPath(file)
        when {
            path.isNotEmpty() -> {
                report(download, tgSize(file), tgSize(file))
                download.done.complete(path)
            }
            local?.optBoolean("is_downloading_active") == false && download.requested -> fail(download, "$UNAVAILABLE: the download failed")
            else -> report(download, local?.optLong("downloaded_size") ?: 0L, tgSize(file))
        }
    }

    private fun report(download: Download, done: Long, total: Long) {
        for ((messageID, chat) in download.messages) {
            if (chat == null) continue
            host.later { host.progress(chat, messageID, "$done/$total") }
        }
    }

    private fun fail(download: Download, why: String) {
        download.done.completeExceptionally(IllegalStateException(why))
        if (downloads[download.fileID] === download) downloads.remove(download.fileID)
    }

    /** Keeps Telegram's files within what is left of the 1 GB cache once Messenger's share is taken off. */
    private fun optimize() {
        val used = host.mediaDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val size = maxOf(MIN_CACHE, CACHE - used)
        try {
            host.session.td.call(
                obj(
                    "optimizeStorage",
                    "size" to size, "ttl" to -1, "count" to -1, "immunity_delay" to -1,
                    "file_types" to emptyList<Any>(), "chat_ids" to emptyList<Any>(), "exclude_chat_ids" to emptyList<Any>(),
                    "return_deleted_file_statistics" to false, "chat_limit" to 0,
                ),
            )
        } catch (e: Exception) {
            // What is on the phone stays until the next download.
        }
    }

    /** The source's session ended or was replaced: every download fails and is forgotten. Called holding the lock. */
    fun failAll() {
        // A copy: fail takes the download out of the map.
        downloads.values.toList().forEach { fail(it, "$UNAVAILABLE: Telegram stopped") }
        downloads.clear()
        downloading.clear()
    }

    private companion object {
        const val UNAVAILABLE = "Unavailable"
        const val STALL_NS = 120_000_000_000L
        const val CACHE = 1L shl 30
        const val MIN_CACHE = 256L shl 20
    }
}
