package dev.quemachine.unifiedmessenger

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSourceTest {
    private val engine = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "", 1000, media = Media(MediaKind.PHOTO, "a.jpg", "image/jpeg", 10, ""))
        people = listOf(Person("101", "Alice Example"), Person("102", "Bogdan Example"))
    }
    private val source = EngineSource.messenger(engine)

    @Test
    fun theMessengerSourceSpeaksTheEnginesNames() {
        source.sendFile("c1", "/tmp/v.ogg", MediaKind.VOICE, "audio/ogg", "v.ogg", 0, 0, 4500)
        assertEquals(FakeEngineApi.SentFile("c1", "/tmp/v.ogg", "voice", "audio/ogg", "v.ogg", 0, 0, 4500), engine.sentFiles.single())
        val sent = source.messages("c1", 0).last()
        assertEquals(MediaKind.VOICE, sent.media?.kind)
        assertEquals(4500L, sent.media?.durationMS)

        assertEquals(listOf(Person("101", "Alice Example")), source.search("alice"))
        assertEquals(emptyList<Person>(), source.search("  "))
        source.createGroup("Trip", listOf("101", "102"))
        assertEquals("Trip" to """["101","102"]""", engine.groups.single())
        assertEquals("not end-to-end encrypted", source.groupNotice)
        assertEquals(100_000_000L, source.maxFileBytes)
    }

    @Test
    fun theMessengerSourceTellsAGroupThatMayExist() {
        engine.groupFailure = "$GROUP_MAYBE_CREATED the group may exist already"
        val failure = runCatching { source.createGroup("Trip", listOf("101", "102")) }.exceptionOrNull()!!
        assertTrue(failure.groupMaybeCreated())
    }

    @Test
    fun fetchFillsInThePathAndReportsProgress() {
        val events = mutableListOf<SourceEvent>()
        engine.listener = { events += parseEvent(it) }
        engine.fetchProgress = listOf(3L to 10L, 10L to 10L)

        val path = source.fetch("m1")

        assertEquals("/fake/media/m1", path)
        assertEquals(listOf("3/10", "10/10"), events.filter { it.type == "progress" }.map { it.status })
        assertTrue(events.filter { it.type == "progress" }.all { it.messageID == "m1" })
        assertEquals(path, source.messages("c1", 0).single().media?.path)
    }

    @Test
    fun aStalledFetchEndsWhenCancelled() {
        engine.fetchGate = CountDownLatch(1)
        var failure: Throwable? = null
        val fetching = thread { failure = runCatching { source.fetch("m1") }.exceptionOrNull() }
        while (engine.fetched.isEmpty()) Thread.sleep(5)
        assertTrue(fetching.isAlive)

        source.cancel("m1")
        fetching.join(5000)

        assertFalse(fetching.isAlive)
        assertEquals("cancelled", failure?.message)
        assertEquals(listOf("m1"), engine.cancelled)
    }

    @Test
    fun aFailedFetchAndASendThatWaits() {
        engine.fetchFailure = "no connection"
        assertEquals("no connection", runCatching { source.fetch("m1") }.exceptionOrNull()?.message)

        val gate = CountDownLatch(1)
        engine.sendGate = gate
        var id = ""
        val sending = thread { id = source.sendFile("c1", "/tmp/a.jpg", MediaKind.PHOTO, "image/jpeg", "a.jpg") }
        while (engine.sentFiles.isEmpty()) Thread.sleep(5)
        assertTrue(sending.isAlive)
        gate.countDown()
        sending.join(5000)
        assertEquals("file-1", id)
    }

    @Test
    fun theFakeSourceRecordsAndFailsOnRequest() {
        val fake = FakeSource().apply {
            addChat("c1", "Carol")
            deliver("c1", "m1", "", 1000, media = Media(MediaKind.FILE, "x.pdf", "application/pdf", 5, ""))
            people = listOf(Person("201", "Dora Example"))
        }
        assertEquals("/fake/media/m1", fake.fetch("m1"))
        fake.cancel("m1")
        assertEquals("file-1", fake.sendFile("c1", "/tmp/b", MediaKind.AUDIO, "audio/mpeg", "b.mp3", 0, 0, 90))
        assertEquals(listOf(Person("201", "Dora Example")), fake.search("dora"))
        assertEquals("chat-201", fake.startChat("201"))
        assertEquals("group-1", fake.createGroup("Trip", listOf("201", "202")))
        assertEquals("retry-1", fake.retry("file-1"))
        assertEquals(listOf("m1"), fake.fetched)
        assertEquals(listOf("m1"), fake.cancelled)
        assertEquals(listOf("dora"), fake.searched)
        assertEquals(listOf("201"), fake.started)
        assertEquals(listOf("Trip" to listOf("201", "202")), fake.groups)
        assertEquals(listOf("file-1"), fake.retried)
        assertEquals(1, fake.sentFiles.size)

        fake.fetchError = "offline"
        fake.sendError = "offline"
        fake.groupError = "$GROUP_MAYBE_CREATED maybe"
        assertEquals("offline", runCatching { fake.fetch("m1") }.exceptionOrNull()?.message)
        assertEquals("offline", runCatching { fake.sendFile("c1", "/tmp/c", MediaKind.FILE, "x/y", "c") }.exceptionOrNull()?.message)
        assertTrue(runCatching { fake.createGroup("T", listOf("1", "2")) }.exceptionOrNull()!!.groupMaybeCreated())
    }
}
