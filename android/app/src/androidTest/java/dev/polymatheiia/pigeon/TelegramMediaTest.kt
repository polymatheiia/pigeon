package dev.polymatheiia.pigeon

import dev.polymatheiia.pigeon.FakeTd.Companion.animationContent
import dev.polymatheiia.pigeon.FakeTd.Companion.audioContent
import dev.polymatheiia.pigeon.FakeTd.Companion.authState
import dev.polymatheiia.pigeon.FakeTd.Companion.chat
import dev.polymatheiia.pigeon.FakeTd.Companion.documentContent
import dev.polymatheiia.pigeon.FakeTd.Companion.file
import dev.polymatheiia.pigeon.FakeTd.Companion.message
import dev.polymatheiia.pigeon.FakeTd.Companion.photoContent
import dev.polymatheiia.pigeon.FakeTd.Companion.privateType
import dev.polymatheiia.pigeon.FakeTd.Companion.stickerContent
import dev.polymatheiia.pigeon.FakeTd.Companion.user
import dev.polymatheiia.pigeon.FakeTd.Companion.videoContent
import dev.polymatheiia.pigeon.FakeTd.Companion.voiceContent
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Files in Telegram's messages: how they show, and how they are fetched. */
class TelegramMediaTest {
    private val dir = File(context.cacheDir, "telegram-media-test")
    private val key = ByteArray(32) { (it * 3 + 9).toByte() }
    private val events = CopyOnWriteArrayList<String>()
    private val sessions = mutableListOf<TelegramSession>()
    private val sources = mutableListOf<TelegramSource>()
    private val fakes = mutableListOf<FakeTd>()
    private val media = File(Engine.dataDir(context), "media")
    private val outgoing = File(context.cacheDir, "telegram-media-outgoing")

    private class World(val td: FakeTd, val session: TelegramSession, val source: TelegramSource)

    @Before
    fun clean() {
        dir.deleteRecursively()
        media.deleteRecursively()
        outgoing.deleteRecursively()
        outgoing.mkdirs()
    }

    @After
    fun close() {
        sources.forEach { it.close() }
        sessions.forEach { it.close() }
        fakes.forEach { it.close() }
        dir.deleteRecursively()
        media.deleteRecursively()
        outgoing.deleteRecursively()
    }

    private val me = 42L

    private fun said(id: Long, content: JSONObject, outgoing: Boolean = false) =
        message(1, id, "", from = if (outgoing) me else 1, outgoing = outgoing, content = content)

    private fun start(
        chats: List<JSONObject> = listOf(chat(1, privateType(1), "Alice A")),
        entities: List<JSONObject> = listOf(user(1, "Alice", "A", contact = true), user(me, "Me")),
        sendWaitMS: Long = 2000,
        script: FakeTd.() -> Unit = { scriptDownloads() },
    ): World {
        val td = FakeTd {
            landing = ::land
            scriptReady(me)
            scriptChats(chats, entities)
            scriptSending(me)
            script()
        }.also { fakes += it }
        val session = TelegramSession(dir, key, { td }, 12345, "hash-abc", {}).also { sessions += it }
        val source = TelegramSource(session, context, sendWaitMS = sendWaitMS).also { sources += it }
        source.emit = { events += it }
        td.update(authState("authorizationStateReady"))
        eventually { assertEquals(chats.size, source.chats().size) }
        return World(td, session, source)
    }

    /** TDLib's own plain file, as a download leaves it. */
    private fun plain(id: Int) = File(dir, "files/photos/f$id")

    private fun land(id: Int): String = plain(id).apply { parentFile!!.mkdirs(); writeText("content of $id") }.path

    private val kept get() = File(dir, "media").listFiles().orEmpty().toList()

    private fun assertKept(id: Int, path: String) {
        assertTrue(path, path.startsWith(File(dir, "media").path + "/") && path.endsWith(Vault.SUFFIX))
        assertEquals("content of $id", contentOf(path).decodeToString())
        eventually { assertFalse("Telegram's plain file is gone", plain(id).exists()) }
    }

    private fun World.history(vararg messages: JSONObject) {
        td.history[1] = messages.sortedByDescending { it.getLong("id") }
    }

    private fun progress() = events.map(::parseEvent).filter { it.type == "progress" }

    @Test
    fun photoVideoVoiceAudioFileKinds() {
        val w = start()
        w.history(
            said(1, photoContent(file(11, size = 4000), 1280, 720)),
            said(2, videoContent(file(12, size = 90_000), seconds = 12)),
            said(3, voiceContent(file(13, size = 3000), seconds = 5, mime = "audio/ogg")),
            said(4, audioContent(file(14, size = 5_000_000), seconds = 200, name = "song.mp3")),
            said(5, documentContent(file(15, size = 70_000), name = "report.pdf", mime = "application/pdf")),
            said(6, stickerContent(file(16, size = 20_000))),
            said(7, animationContent(file(17, size = 400_000), seconds = 3)),
        )
        val page = w.source.messages("1", 0)
        val kinds = page.map { it.media?.kind }
        assertEquals(
            listOf(MediaKind.PHOTO, MediaKind.VIDEO, MediaKind.VOICE, MediaKind.AUDIO, MediaKind.FILE, MediaKind.PHOTO, MediaKind.VIDEO),
            kinds,
        )
        val photo = page[0].media!!
        assertEquals("photo.jpg", photo.name)
        assertEquals("image/jpeg", photo.mime)
        // The largest size, not the thumbnail.
        assertEquals(1280, photo.width)
        assertEquals(720, photo.height)
        assertEquals(4000L, photo.size)
        val video = page[1].media!!
        assertEquals("clip.mp4", video.name)
        assertEquals(12_000L, video.durationMS)
        assertEquals(640, video.width)
        val voice = page[2].media!!
        assertEquals("audio/ogg", voice.mime)
        assertEquals(5000L, voice.durationMS)
        assertEquals("song.mp3", page[3].media!!.name)
        assertEquals(200_000L, page[3].media!!.durationMS)
        assertEquals("report.pdf", page[4].media!!.name)
        assertEquals("application/pdf", page[4].media!!.mime)
        assertEquals(70_000L, page[4].media!!.size)
        assertEquals("sticker.webp", page[5].media!!.name)
        assertEquals("funny.mp4", page[6].media!!.name)
    }

    /** Showing it here would outlast its timer, and Telegram would never be told that it was seen. */
    @Test
    fun aMessageThatDeletesItselfIsNamedAndItsFileNeverTouched() {
        val w = start { scriptDownloads(); scriptActions(me) }
        val timer = obj("messageSelfDestructTypeTimer", "self_destruct_time" to 10)
        val once = obj("messageSelfDestructTypeImmediately")
        // Whole on the phone already: not even then.
        fun whole(id: Int) = file(id, path = land(id), complete = true)
        w.history(
            said(1, photoContent(whole(11), caption = "secret words")).put("self_destruct_type", timer),
            said(2, videoContent(whole(12))).put("self_destruct_type", once),
            said(3, voiceContent(whole(13))).put("self_destruct_type", once),
            said(4, obj("messageVideoNote")).put("self_destruct_type", once),
            // A secret chat's, marked in the content.
            said(5, photoContent(whole(15)).put("is_secret", true)),
            said(6, message(1, 6, "psst").getJSONObject("content")).put("self_destruct_type", timer),
            said(7, obj("messageExpiredPhoto")),
            said(8, photoContent(file(18))).put("self_destruct_type", JSONObject.NULL),
            said(9, message(1, 9, "what?").getJSONObject("content"))
                .put("reply_to", obj("messageReplyToMessage", "chat_id" to 1L, "message_id" to 1L)),
        )
        val page = w.source.messages("1", 0)
        assertEquals(
            listOf(
                "Photo that deletes itself. Open it in Telegram.",
                "Video that deletes itself. Open it in Telegram.",
                "Voice message that deletes itself. Open it in Telegram.",
                "Video message that deletes itself. Open it in Telegram.",
                "Photo that deletes itself. Open it in Telegram.",
                "psst",
                "Expired photo",
                "",
                "what?",
            ),
            page.map { it.body },
        )
        assertEquals(listOf("1:8"), page.filter { it.media != null }.map { it.id })
        assertEquals("Photo that deletes itself. Open it in Telegram.", page.last().replyTo!!.body)
        for (id in listOf("1:1", "1:2", "1:3", "1:5")) assertThrows(IllegalStateException::class.java) { w.source.fetch(id) }
        assertEquals(0, w.td.requests("downloadFile").size)
        assertEquals(emptyList<File>(), kept)
    }

    @Test
    fun notDownloadedHasEmptyPathAndNoRequest() {
        val w = start()
        w.history(
            said(1, photoContent(file(11))),
            said(2, voiceContent(file(13))),
            said(3, documentContent(file(15, path = land(15), complete = true))),
            // TDLib names the path of a file before it has any of it.
            said(4, documentContent(file(16, path = "/data/tdlib/files/partial", active = true, downloaded = 10))),
        )
        w.source.foreground(true)
        val page = w.source.messages("1", 0)
        eventually { assertEquals(1, w.td.requests("getChatHistory").count { !it.getBoolean("only_local") }) }
        // Not even the one TDLib has: it is plain, and is sealed when it is asked for.
        assertEquals(listOf("", "", "", ""), page.map { it.media!!.path })
        settle(w.td, w.source)
        w.td.files[15] = file(15, path = plain(15).path, complete = true)
        assertKept(15, w.source.fetch("1:3"))
        assertEquals(0, w.td.requests("downloadFile").size)
    }

    @Test
    fun fetchDownloadsOnceAndReturnsPath() {
        val w = start()
        w.history(said(1, photoContent(file(11))))
        val path = w.source.fetch("1:1")
        assertKept(11, path)
        val asked = w.td.requests("downloadFile").single()
        assertEquals(11, asked.getInt("file_id"))
        assertEquals(1, asked.getInt("priority"))
        assertFalse(asked.getBoolean("synchronous"))
        // The message shows the file once it is there.
        assertEquals(path, w.source.messages("1", 0).single().media!!.path)
        // And after a restart of the app, without a request.
        val later = start()
        later.history(said(1, photoContent(file(11))))
        assertEquals(path, later.source.messages("1", 0).single().media!!.path)
        assertEquals(path, later.source.fetch("1:1"))
        assertEquals(0, later.td.requests("downloadFile").size)
    }

    @Test
    fun aFileIsForgottenWithItsMessage() {
        val w = start()
        w.history(said(1, photoContent(file(11))), said(2, photoContent(file(11))), said(3, photoContent(file(12))))
        w.source.fetch("1:1")
        // The same file in another message: there already.
        val second = w.source.fetch("1:2")
        assertKept(11, second)
        assertEquals(1, w.td.requests("downloadFile").size)
        val third = w.source.fetch("1:3")
        w.td.update(obj("updateDeleteMessages", "chat_id" to 1L, "message_ids" to listOf(1L, 3L), "is_permanent" to true, "from_cache" to false))
        eventually { assertEquals(listOf(second), kept.map { it.path }) }
        assertFalse(File(third).exists())
        // Another picture in the same message takes the place of the first.
        w.history(said(2, photoContent(file(13))))
        assertEquals("", w.source.messages("1", 0).single().media!!.path)
        val edited = w.source.fetch("1:2")
        assertKept(13, edited)
        assertEquals(listOf(edited), kept.map { it.path })
    }

    @Test
    fun theFilesGoWhenTheSessionEnds() {
        val w = start()
        w.history(said(1, photoContent(file(11))))
        w.source.fetch("1:1")
        File(outbox, "x").apply { mkdirs() }.resolve("a.pdf").writeText("waiting")
        assertEquals(1, kept.size)
        w.td.update(authState("authorizationStateLoggingOut"))
        eventually { assertEquals(emptyList<File>(), kept) }
        eventually { assertEquals(emptyList<File>(), copies()) }
    }

    @Test
    fun closingTheAppKeepsTheFiles() {
        val w = start()
        w.history(said(1, photoContent(file(11))))
        w.source.fetch("1:1")
        w.session.close()
        w.source.idle()
        assertEquals(1, kept.size)
    }

    @Test
    fun theOldestFilesGoWhenThereIsNoRoom() {
        val w = start()
        w.history(said(1, photoContent(file(11))), said(2, photoContent(file(12))))
        // Messenger has filled the cache, so that Telegram has its floor of 256 MB. Not written, only measured.
        media.mkdirs()
        RandomAccessFile(File(media, "cached"), "rw").use { it.setLength(1000L shl 20) }
        val used = w.source.fetch("1:1")
        // The tidying after this one must not meet the files made below.
        w.source.idle()
        val old = File(dir, "media/old.sealed").also { f -> RandomAccessFile(f, "rw").use { it.setLength(200L shl 20) } }
        val newer = File(dir, "media/newer.sealed").also { f -> RandomAccessFile(f, "rw").use { it.setLength(200L shl 20) } }
        val now = System.currentTimeMillis()
        File(used).setLastModified(now - 9_000_000)
        old.setLastModified(now - 5_000_000)
        newer.setLastModified(now - 4_000_000)
        // What was looked at is not old.
        w.source.touch(listOf("1:1"))
        val fresh = w.source.fetch("1:2")
        eventually { assertFalse(old.exists()) }
        w.source.idle()
        assertEquals(setOf(used, newer.path, fresh), kept.map { it.path }.toSet())
    }

    @Test
    fun aFileThatIsStillGoingOutStaysWhereTelegramReadsIt() {
        val w = start(sendWaitMS = 50, script = { scriptDownloads(); scriptSending(me, delayMS = 1500) })
        val id = w.source.sendFile("1", sample("a.jpg", 300).path, MediaKind.PHOTO, "image/jpeg", "a.jpg")
        val copy = File(w.td.requests("sendMessage").single().getJSONObject("input_message_content").getJSONObject("photo").getString("path"))
        w.td.history[1] = listOf(message(1, id.substringAfter(':').toLong(), "", from = me, outgoing = true, content = photoContent(file(70, path = copy.path, complete = true))))
        assertEquals(300, contentOf(w.source.fetch(id)).size)
        assertTrue(copy.exists())
        assertEquals(0, w.td.requests("deleteFile").size)
    }

    @Test
    fun secondFetchMakesNoRequest() {
        val w = start()
        w.history(said(1, photoContent(file(11))))
        assertEquals(w.source.fetch("1:1"), w.source.fetch("1:1"))
        assertEquals(1, w.td.requests("downloadFile").size)
    }

    @Test
    fun progressEventsCarryDoneAndTotal() {
        val w = start { scriptDownloads(size = 1000, steps = listOf(250, 600)) }
        w.history(said(1, videoContent(file(12, size = 1000))))
        w.source.fetch("1:1")
        eventually {
            val seen = progress()
            assertEquals(listOf("250/1000", "600/1000", "1000/1000"), seen.filter { it.status != "0/1000" }.map { it.status })
            assertTrue(seen.all { it.messageID == "1:1" && it.key.network == "telegram" && !it.notify })
        }
    }

    @Test
    fun cancelStopsAndFailsTheFetch() {
        val gate = CountDownLatch(1)
        val w = start { scriptDownloads(gate = gate) }
        w.history(said(1, documentContent(file(15))))
        val failure = Executors.newSingleThreadExecutor().submit<Throwable?> {
            runCatching { w.source.fetch("1:1") }.exceptionOrNull()
        }
        eventually { assertEquals(1, w.td.requests("downloadFile").size) }
        w.source.cancel("1:1")
        val error = failure.get(5, TimeUnit.SECONDS)
        assertEquals("Cancelled", error?.message)
        assertEquals(15, w.td.requests("cancelDownloadFile").single().getInt("file_id"))
    }

    @Test
    fun failedDownloadSaysUnavailable() {
        val w = start { scriptDownloads(failsLater = true) }
        w.history(said(1, documentContent(file(15))))
        val later = assertThrows(IllegalStateException::class.java) { w.source.fetch("1:1") }
        assertTrue(later.message, later.message!!.startsWith("Unavailable"))

        val refused = start { scriptDownloads(failWith = 404) }
        refused.history(said(1, documentContent(file(15))))
        val now = assertThrows(IllegalStateException::class.java) { refused.source.fetch("1:1") }
        assertTrue(now.message, now.message!!.startsWith("Unavailable"))

        // Gone from Telegram's side: the message cannot be found.
        val gone = assertThrows(IllegalStateException::class.java) { refused.source.fetch("1:99") }
        assertTrue(gone.message, gone.message!!.startsWith("Unavailable"))
    }

    @Test
    fun concurrentFetchesOfOneFileDownloadOnce() {
        val gate = CountDownLatch(1)
        val w = start { scriptDownloads(gate = gate) }
        // Two messages carry the same file.
        w.history(said(1, documentContent(file(15))), said(2, documentContent(file(15))))
        val pool = Executors.newFixedThreadPool(3)
        val results = (1..3).map { n -> pool.submit<String> { w.source.fetch("1:${if (n == 3) 2 else 1}") } }
        eventually { assertEquals(1, w.td.requests("downloadFile").size) }
        Thread.sleep(200)
        gate.countDown()
        results.forEach { assertKept(15, it.get(5, TimeUnit.SECONDS)) }
        assertEquals(1, w.td.requests("downloadFile").size)
        pool.shutdown()
    }

    /** Chat 1 as getChat answers it, with [small] as its picture; none when null. */
    private fun FakeTd.pictured(small: JSONObject?) = on("getChat") {
        chat(1, privateType(1), "Alice A").apply {
            if (small != null) put("photo", obj("chatPhotoInfo", "small" to (files[small.getInt("id")] ?: small), "big" to file(99)))
        }
    }

    @Test
    fun theProfilePictureIsTheSmallOneDownloadedOnceAndWithoutProgress() {
        val w = start { scriptDownloads(steps = listOf(250)); pictured(file(21)) }
        val path = w.source.profilePicture("1")
        assertKept(21, path)
        assertEquals(path, w.source.profilePicture("1"))
        assertEquals(listOf(21), w.td.requests("downloadFile").map { it.getInt("file_id") })
        settle(w.td, w.source)
        assertEquals("a picture is no message's file", emptyList<Any>(), progress())
    }

    @Test
    fun aChatWithoutAPictureHasNoneAndAsksForNoFile() {
        val w = start { scriptDownloads(); pictured(null) }
        assertEquals("", w.source.profilePicture("1"))
        assertEquals(1, w.td.requests("getChat").size)
        assertEquals(0, w.td.requests("downloadFile").size)
    }

    @Test
    fun aProfilePictureThatDoesNotArriveIsAnError() {
        val w = start { scriptDownloads(failsLater = true); pictured(file(21)) }
        val error = assertThrows(IllegalStateException::class.java) { w.source.profilePicture("1") }
        assertTrue(error.message, error.message!!.startsWith("Unavailable"))
    }

    @Test
    fun cacheLimitCallsOptimizeStorage() {
        val w = start()
        w.history(said(1, photoContent(file(11))))
        // A Messenger cache of 700 MB, which is not written, only measured.
        media.mkdirs()
        RandomAccessFile(File(media, "cached"), "rw").use { it.setLength(700L shl 20) }
        w.source.fetch("1:1")
        eventually {
            val optimize = w.td.requests("optimizeStorage").single()
            assertEquals((1024L - 700L) shl 20, optimize.getLong("size"))
            // What is left there is plain: it goes a week after it was last used.
            assertEquals(7 * 24 * 3600, optimize.getInt("ttl"))
        }
        // With nothing of Messenger's, Telegram may have the whole of it; with more than it, a floor.
        media.deleteRecursively()
        media.mkdirs()
        RandomAccessFile(File(media, "cached"), "rw").use { it.setLength(1000L shl 20) }
        w.history(said(1, photoContent(file(11))), said(2, photoContent(file(12))))
        w.source.fetch("1:2")
        eventually { assertEquals(listOf((1024L - 700L) shl 20, 256L shl 20), w.td.requests("optimizeStorage").map { it.getLong("size") }) }
    }

    @Test
    fun badMessageIdIsRefused() {
        val w = start()
        w.history(said(1, FakeTd.textContent("just words")))
        assertThrows(IllegalArgumentException::class.java) { w.source.fetch("garbage") }
        assertThrows(IllegalArgumentException::class.java) { w.source.fetch("1") }
        assertThrows(IllegalArgumentException::class.java) { w.source.cancel("garbage") }
        // A message without a file has nothing to fetch.
        assertEquals("This message has no file", assertThrows(IllegalStateException::class.java) { w.source.fetch("1:1") }.message)
        assertEquals(0, w.td.requests("downloadFile").size)
    }

    @Test
    fun captionIsTheBody() {
        val w = start()
        w.history(
            said(1, photoContent(file(11), caption = "look at this")),
            said(2, documentContent(file(15), caption = "")),
            said(3, voiceContent(file(13))),
        )
        assertEquals(listOf("look at this", "", ""), w.source.messages("1", 0).map { it.body })
    }

    @Test
    fun unknownContentIsALabel() {
        val w = start()
        w.history(
            said(1, obj("messagePoll")),
            said(2, stickerContent(file(16), format = "stickerFormatTgs")),
            said(3, obj("messageContact")),
        )
        val page = w.source.messages("1", 0)
        assertEquals(listOf("Message", "Sticker", "Message"), page.map { it.body })
        assertTrue(page.all { it.media == null })
    }

    @Test
    fun touchMakesNoRequest() {
        val w = start()
        val before = w.td.requests.size
        w.source.touch(listOf("1:1", "1:2"))
        assertEquals(before, w.td.requests.size)
    }

    // Sending.

    private fun sample(name: String, size: Int = 64): File = File(outgoing, name).apply { writeBytes(ByteArray(size) { (it * 7).toByte() }) }

    private val outbox get() = File(dir, "outbox")

    private fun copies() = outbox.listFiles()?.toList().orEmpty()

    @Test
    fun eachKindSendsTheRightInputMessage() {
        // Slow to go, so that the copies are still there to look at.
        val w = start(sendWaitMS = 50, script = { scriptSending(me, delayMS = 3000) })
        val sent = listOf(
            Triple(MediaKind.PHOTO, "image/jpeg", "holiday.jpg"),
            Triple(MediaKind.VIDEO, "video/mp4", "clip.mp4"),
            Triple(MediaKind.VOICE, "audio/mp4", "voice.m4a"),
            Triple(MediaKind.AUDIO, "audio/mpeg", "song.mp3"),
            Triple(MediaKind.FILE, "application/pdf", "report.pdf"),
        ).map { (kind, mime, name) ->
            val original = sample(name)
            w.source.sendFile("1", original.path, kind, mime, name, width = 800, height = 600, durationMS = 12_400)
        }
        assertEquals(5, sent.toSet().size)
        val requests = w.td.requests("sendMessage").map { it.getJSONObject("input_message_content") }
        assertEquals(
            listOf("inputMessagePhoto", "inputMessageVideo", "inputMessageVoiceNote", "inputMessageAudio", "inputMessageDocument"),
            requests.map { it.getString("@type") },
        )
        val (photo, video, voice, audio, document) = requests
        assertEquals(800, photo.getInt("width"))
        assertEquals(600, photo.getInt("height"))
        assertEquals(12, video.getInt("duration"))
        assertEquals(800, video.getInt("width"))
        assertTrue(video.getBoolean("supports_streaming"))
        assertEquals(12, voice.getInt("duration"))
        assertEquals(12, audio.getInt("duration"))
        assertTrue(document.getBoolean("disable_content_type_detection"))
        // Each goes by its own name, from a copy that is Telegram's to use.
        val paths = listOf(photo.getJSONObject("photo"), video.getJSONObject("video"), voice.getJSONObject("voice_note"), audio.getJSONObject("audio"), document.getJSONObject("document"))
            .map { assertEquals("inputFileLocal", it.getString("@type")); File(it.getString("path")) }
        assertEquals(listOf("holiday.jpg", "clip.mp4", "voice.m4a", "song.mp3", "report.pdf"), paths.map { it.name })
        assertTrue(paths.all { it.path.startsWith(outbox.path) && it.length() == 64L })
        // And the thread shows them as what they are.
        eventually {
            val kinds = w.source.messages("1", 0).mapNotNull { it.media?.kind }
            assertEquals(listOf(MediaKind.PHOTO, MediaKind.VIDEO, MediaKind.VOICE, MediaKind.AUDIO, MediaKind.FILE), kinds)
        }
    }

    private operator fun <T> List<T>.component5() = this[4]

    @Test
    fun copyIsMadeBeforeTheSourceMayDisappear() {
        val w = start(sendWaitMS = 50, script = { scriptSending(me, delayMS = 600) })
        val original = sample("note.pdf", 500)
        val id = w.source.sendFile("1", original.path, MediaKind.FILE, "application/pdf", "note.pdf")
        // Still going out: the id is the temporary one. The screen deletes its own copy.
        assertTrue(id, id.startsWith("1:1000"))
        original.delete()
        val path = File(w.td.requests("sendMessage").single().getJSONObject("input_message_content").getJSONObject("document").getString("path"))
        assertTrue(path.exists())
        assertEquals(500L, path.length())
        // It goes, and then the copy is not needed.
        eventually { assertEquals(emptyList<File>(), copies()) }
    }

    @Test
    fun aSealedCopyIsSentAsItsContent() {
        val w = start(sendWaitMS = 50, script = { scriptSending(me, delayMS = 600) })
        val data = ByteArray(200_000) { (it * 7).toByte() }
        fun sealed(name: String, bytes: ByteArray) =
            File(outgoing, name + Vault.SUFFIX).also { file -> Vault.write(context, file) { it.write(bytes) } }.path
        w.source.sendFile("1", sealed("x", data), MediaKind.FILE, "application/pdf", "note.pdf")
        val path = File(w.td.requests("sendMessage").single().getJSONObject("input_message_content").getJSONObject("document").getString("path"))
        // TDLib reads the file itself, so it gets it plain, until it has gone.
        assertEquals("note.pdf", path.name)
        org.junit.Assert.assertArrayEquals(data, path.readBytes())
        eventually { assertEquals(emptyList<File>(), copies()) }
        assertEquals("The file is empty", assertThrows(IllegalArgumentException::class.java) { w.source.sendFile("1", sealed("empty", ByteArray(0)), MediaKind.FILE, "x/y", "a") }.message)
        val broken = File(sealed("broken", data)).apply { writeBytes(readBytes().also { it[100_000] = (it[100_000] + 1).toByte() }) }
        assertEquals("The file cannot be read", assertThrows(IllegalArgumentException::class.java) { w.source.sendFile("1", broken.path, MediaKind.FILE, "x/y", "a") }.message)
        assertEquals(1, w.td.requests("sendMessage").size)
        assertEquals(emptyList<File>(), copies())
    }

    @Test
    fun emptyAndUnreadableSendNothing() {
        val w = start()
        val empty = File(outgoing, "empty.bin").apply { writeBytes(ByteArray(0)) }
        assertEquals("The file is empty", assertThrows(IllegalArgumentException::class.java) { w.source.sendFile("1", empty.path, MediaKind.FILE, "x/y", "empty.bin") }.message)
        assertThrows(IllegalArgumentException::class.java) { w.source.sendFile("1", File(outgoing, "missing").path, MediaKind.FILE, "x/y", "missing") }
        assertThrows(IllegalArgumentException::class.java) { w.source.sendFile("1", outgoing.path, MediaKind.FILE, "x/y", "folder") }
        assertThrows(IllegalArgumentException::class.java) { w.source.sendFile("x", sample("a").path, MediaKind.FILE, "x/y", "a") }
        assertEquals(0, w.td.requests("sendMessage").size)
        assertEquals(emptyList<File>(), copies())
    }

    @Test
    fun oversizeSendsNothing() {
        val w = start()
        val big = File(outgoing, "big.bin")
        RandomAccessFile(big, "rw").use { it.setLength(2_000_000_001L) }
        assertEquals("The file is too large for Telegram", assertThrows(IllegalArgumentException::class.java) { w.source.sendFile("1", big.path, MediaKind.FILE, "x/y", "big.bin") }.message)
        assertEquals(0, w.td.requests("sendMessage").size)
        assertEquals(emptyList<File>(), copies())
        // Exactly the limit is allowed.
        RandomAccessFile(big, "rw").use { it.setLength(2_000_000_000L) }
        assertTrue(w.source.sendFile("1", big.path, MediaKind.FILE, "x/y", "big.bin").startsWith("1:"))
        assertEquals(1, w.td.requests("sendMessage").size)
        big.delete()
    }

    @Test
    fun outboxCopyRemovedAfterSuccess() {
        val w = start()
        w.source.sendFile("1", sample("a.pdf").path, MediaKind.FILE, "application/pdf", "a.pdf")
        eventually { assertEquals(emptyList<File>(), copies()) }
    }

    @Test
    fun keptWhileFailedAndRemovedAfterRetrySucceeds() {
        val w = start(script = { scriptSending(me, fails = { it == 1 }) })
        val failed = w.source.sendFile("1", sample("a.pdf").path, MediaKind.FILE, "application/pdf", "a.pdf")
        assertEquals("failed", w.source.messages("1", 0).single { it.id == failed }.status)
        settle(w.td, w.source)
        assertEquals(1, copies().size)
        assertEquals(1, w.td.requests("sendMessage").size)

        val again = w.source.retry(failed)
        assertEquals("sent", w.source.messages("1", 0).single { it.id == again }.status)
        // The retry sent the same message again, not a new one from the copy.
        assertEquals(1, w.td.requests("sendMessage").size)
        assertEquals(1, w.td.requests("resendMessages").size)
        eventually { assertEquals(emptyList<File>(), copies()) }
    }

    @Test
    fun requestAndForumRefuseFiles() {
        val forum = FakeTd.supergroupChatID(9)
        val w = start(
            chats = listOf(
                chat(1, privateType(1), "Alice A"),
                chat(5, privateType(5), "Stranger", unread = 1, last = message(5, 3, "do I know you", from = 5)),
                chat(forum, FakeTd.supergroupType(9), "Topics"),
            ),
            entities = listOf(user(1, "Alice", "A", contact = true), user(me, "Me"), user(5, "Stranger"), FakeTd.supergroup(9, forum = true)),
        )
        eventually { assertTrue(w.source.chats().first { it.key.id == "5" }.request) }
        val file = sample("a.pdf").path
        assertEquals("Accept the request before replying", assertThrows(IllegalStateException::class.java) { w.source.sendFile("5", file, MediaKind.FILE, "x/y", "a.pdf") }.message)
        assertEquals(
            "Topics are not supported yet. Reply in the official Telegram app.",
            assertThrows(IllegalStateException::class.java) { w.source.sendFile(forum.toString(), file, MediaKind.FILE, "x/y", "a.pdf") }.message,
        )
        assertEquals(0, w.td.requests("sendMessage").size)
        assertEquals(emptyList<File>(), copies())
    }

    @Test
    fun doubleCallSendsTwiceOnlyIfCalledTwice() {
        val w = start()
        val file = sample("a.pdf").path
        w.source.sendFile("1", file, MediaKind.FILE, "application/pdf", "a.pdf")
        assertEquals(1, w.td.requests("sendMessage").size)
        // The source never dedups: the screens' claim() does.
        w.source.sendFile("1", file, MediaKind.FILE, "application/pdf", "a.pdf")
        assertEquals(2, w.td.requests("sendMessage").size)
    }

    @Test
    fun oldOutboxCopiesAreSwept() {
        val old = File(outbox, "old").apply { mkdirs() }
        File(old, "a.pdf").writeText("old")
        old.setLastModified(System.currentTimeMillis() - 8L * 24 * 3600 * 1000)
        val recent = File(outbox, "recent").apply { mkdirs() }
        File(recent, "b.pdf").writeText("recent")
        recent.setLastModified(System.currentTimeMillis() - 24L * 3600 * 1000)
        start()
        eventually { assertFalse(old.exists()) }
        assertTrue(File(recent, "b.pdf").exists())
    }
}
