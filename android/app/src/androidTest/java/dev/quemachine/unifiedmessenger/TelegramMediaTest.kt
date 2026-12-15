package dev.quemachine.unifiedmessenger

import dev.quemachine.unifiedmessenger.FakeTd.Companion.animationContent
import dev.quemachine.unifiedmessenger.FakeTd.Companion.audioContent
import dev.quemachine.unifiedmessenger.FakeTd.Companion.authState
import dev.quemachine.unifiedmessenger.FakeTd.Companion.chat
import dev.quemachine.unifiedmessenger.FakeTd.Companion.documentContent
import dev.quemachine.unifiedmessenger.FakeTd.Companion.file
import dev.quemachine.unifiedmessenger.FakeTd.Companion.message
import dev.quemachine.unifiedmessenger.FakeTd.Companion.photoContent
import dev.quemachine.unifiedmessenger.FakeTd.Companion.privateType
import dev.quemachine.unifiedmessenger.FakeTd.Companion.stickerContent
import dev.quemachine.unifiedmessenger.FakeTd.Companion.user
import dev.quemachine.unifiedmessenger.FakeTd.Companion.videoContent
import dev.quemachine.unifiedmessenger.FakeTd.Companion.voiceContent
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

    private class World(val td: FakeTd, val session: TelegramSession, val source: TelegramSource)

    @Before
    fun clean() {
        dir.deleteRecursively()
        media.deleteRecursively()
    }

    @After
    fun close() {
        sources.forEach { it.close() }
        sessions.forEach { it.close() }
        fakes.forEach { it.close() }
        dir.deleteRecursively()
        media.deleteRecursively()
    }

    private val me = 42L

    private fun said(id: Long, content: JSONObject, outgoing: Boolean = false) =
        message(1, id, "", from = if (outgoing) me else 1, outgoing = outgoing, content = content)

    private fun start(script: FakeTd.() -> Unit = { scriptDownloads() }): World {
        val td = FakeTd {
            scriptReady(me)
            scriptChats(listOf(chat(1, privateType(1), "Alice A")), listOf(user(1, "Alice", "A", contact = true), user(me, "Me")))
            scriptSending(me)
            script()
        }.also { fakes += it }
        val session = TelegramSession(dir, key, { td }, 12345, "hash-abc", {}).also { sessions += it }
        val source = TelegramSource(session, context).also { sources += it }
        source.emit = { events += it }
        td.update(authState("authorizationStateReady"))
        eventually { assertEquals(1, source.chats().size) }
        return World(td, session, source)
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

    @Test
    fun notDownloadedHasEmptyPathAndNoRequest() {
        val w = start()
        w.history(
            said(1, photoContent(file(11))),
            said(2, voiceContent(file(13))),
            said(3, documentContent(file(15, path = "/data/tdlib/files/done", complete = true))),
            // TDLib names the path of a file before it has any of it.
            said(4, documentContent(file(16, path = "/data/tdlib/files/partial", active = true, downloaded = 10))),
        )
        w.source.foreground(true)
        val page = w.source.messages("1", 0)
        eventually { assertEquals(1, w.td.requests("getChatHistory").count { !it.getBoolean("only_local") }) }
        assertEquals(listOf("", "", "/data/tdlib/files/done", ""), page.map { it.media!!.path })
        Thread.sleep(200)
        assertEquals(0, w.td.requests("downloadFile").size)
    }

    @Test
    fun fetchDownloadsOnceAndReturnsPath() {
        val w = start()
        w.history(said(1, photoContent(file(11))))
        assertEquals("/data/tdlib/files/f11", w.source.fetch("1:1"))
        val asked = w.td.requests("downloadFile").single()
        assertEquals(11, asked.getInt("file_id"))
        assertEquals(1, asked.getInt("priority"))
        assertFalse(asked.getBoolean("synchronous"))
        // The message shows the file once it is there.
        assertEquals("/data/tdlib/files/f11", w.source.messages("1", 0).single().media!!.path)
    }

    @Test
    fun secondFetchMakesNoRequest() {
        val w = start()
        w.history(said(1, photoContent(file(11))))
        w.source.fetch("1:1")
        assertEquals("/data/tdlib/files/f11", w.source.fetch("1:1"))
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
        assertEquals(listOf("/data/tdlib/files/f15").repeat(3), results.map { it.get(5, TimeUnit.SECONDS) })
        assertEquals(1, w.td.requests("downloadFile").size)
        pool.shutdown()
    }

    private fun <T> List<T>.repeat(times: Int) = flatMap { item -> List(times) { item } }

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
            assertEquals(-1, optimize.getInt("ttl"))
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
}
