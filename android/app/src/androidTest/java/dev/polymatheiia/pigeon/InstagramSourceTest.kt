package dev.polymatheiia.pigeon

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class InstagramSourceTest {
    private val messenger = FakeEngineApi().apply {
        addChat("c1", "Messenger Bob")
        add("c1", "m1", "from messenger", 1000)
    }
    private val instagram = FakeEngineApi().apply {
        addChat("c1", "Ines Gram")
        add("c1", "i1", "from instagram", 2000)
    }

    @Before
    fun fresh() = wipeAccounts(NetworkKind.INSTAGRAM)

    @After
    fun clean() {
        Engine.reset()
        wipeAccounts(NetworkKind.INSTAGRAM)
    }

    private fun inbox(): Inbox {
        useInstagram(messenger, instagram)
        openEngine()
        return Engine.inbox(messenger)
    }

    @Test
    fun labelIsInstagram() {
        assertEquals(listOf("Messenger", "Instagram"), inbox().sources.map { it.label })
        assertEquals("Instagram", networkLabel("instagram"))
    }

    @Test
    fun instagramHasItsOwnLimitsAndNotices() {
        val source = inbox().source("instagram")
        assertEquals(25_000_000L, source.maxFileBytes)
        assertEquals(VoiceFormat.M4A, source.voice)
        assertEquals("not end-to-end encrypted", source.groupNotice)
    }

    @Test
    fun chatsMergeWithMessengersNewestFirst() {
        val (chats, failures) = inbox().chats()

        assertEquals(emptyList<String>(), failures)
        // The same chat ID on both networks is two chats.
        assertEquals(listOf(ChatKey("instagram", "c1"), ChatKey("messenger", "c1")), chats.map { it.key })
        assertEquals(listOf("Ines Gram", "Messenger Bob"), chats.map { it.name })
    }

    @Test
    fun sendGoesToTheChatsEngine() {
        val inbox = inbox()
        inbox.source("instagram").send("c1", "to instagram")
        inbox.source("messenger").send("c1", "to messenger")

        assertEquals(listOf("to instagram"), instagram.sent)
        assertEquals(listOf("to messenger"), messenger.sent)
    }

    @Test
    fun retryAndMarkReadGoToTheChatsEngine() {
        instagram.addChat("c2", "Failed", unread = true)
        messenger.addChat("c2", "Failed", unread = true)
        instagram.add("c2", "f1", "lost", 4000, fromMe = true, status = "failed")
        messenger.add("c2", "f1", "lost", 4000, fromMe = true, status = "failed")
        val inbox = inbox()

        inbox.source("instagram").retry("f1")
        inbox.source("instagram").markRead("c2")

        assertEquals(listOf("f1"), instagram.retried)
        assertEquals(emptyList<String>(), messenger.retried)
        assertEquals(listOf("c2"), instagram.markedRead)
        assertEquals(emptyList<String>(), messenger.markedRead)
    }

    @Test
    fun eventsAreRoutedByNetwork() {
        inbox()
        val seen = CopyOnWriteArrayList<SourceEvent>()
        val listener: (SourceEvent) -> Unit = { seen.add(it) }
        Engine.listen(listener)

        instagram.deliver("c1", "i2", "again", 4000)
        messenger.deliver("c1", "m2", "and", 5000)

        eventually { assertEquals(listOf(ChatKey("instagram", "c1"), ChatKey("messenger", "c1")), seen.map { it.key }) }
        Engine.unlisten(listener)
    }

    @Test
    fun instagramHaltedMessengerRuns() {
        val inbox = inbox()
        instagram.haltedCode = "checkpoint"

        assertEquals("checkpoint", inbox.source("instagram").state().stopped)
        assertEquals("", inbox.source("messenger").state().stopped)
        val (chats, failures) = inbox.chats()
        assertEquals(2, chats.size)
        assertEquals(emptyList<String>(), failures)
        inbox.source("messenger").send("c1", "still works")
        assertEquals(listOf("still works"), messenger.sent)
    }

    @Test
    fun addedOnce() {
        assertFalse(Accounts.isAdded(context, "instagram"))
        Accounts.mark(context, "instagram")
        Accounts.mark(context, "instagram")

        assertTrue(Accounts.isAdded(context, "instagram"))
        assertTrue(File(context.filesDir, "instagram").isDirectory)
    }

    @Test
    fun nothingOpensWhenNotAdded() {
        assertEquals(0, Engine.accountSources(context).size)
        Accounts.mark(context, "instagram")
        assertEquals(1, Engine.accountSources(context).size)
    }

    @Test
    fun addingOpensTheEngineNow() {
        Engine.reset()
        Engine.open = { _, listener -> messenger.also { it.listener = listener } }
        Engine.factories[NetworkKind.INSTAGRAM] = { _, _ ->
            { emit ->
                instagram.listener = engineListener(emit)
                instagram.network = "instagram"
                instagramSource(instagram)
            }
        }
        openEngine()
        assertEquals(listOf("Messenger"), Engine.inbox(messenger).sources.map { it.label })

        Engine.addInstagram(context)
        Engine.addInstagram(context)

        assertEquals(listOf("Messenger", "Instagram"), Engine.inbox(messenger).sources.map { it.label })
        assertTrue(Accounts.isAdded(context, "instagram"))
    }

    @Test
    fun keyIsSeparate() {
        Accounts.dir(context, "instagram").mkdirs()
        val key = DatabaseKey.load(File(context.filesDir, "instagram.key"), File(Accounts.dir(context, "instagram"), "um.db"))
        val messengerKey = DatabaseKey.load(File(context.filesDir, "ig-test-other.key"), File(context.filesDir, "ig-test-other.db"))

        assertTrue(File(context.filesDir, "instagram.key").exists())
        assertEquals(32, key.size)
        assertNotEquals(key.toList(), messengerKey.toList())
        assertArrayEquals(key, DatabaseKey.load(File(context.filesDir, "instagram.key"), File(context.filesDir, "x")))
        File(context.filesDir, "ig-test-other.key").delete()
    }

    @Test
    fun callForReachesTheNetworksOwnEngine() {
        inbox()
        val done = CountDownLatch(2)
        Engine.callFor(context, "instagram", { it.send("c1", "via callFor") }) { done.countDown() }
        Engine.callFor(context, "messenger", { it.send("c1", "via messenger") }) { done.countDown() }

        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("via callFor"), instagram.sent)
        assertEquals(listOf("via messenger"), messenger.sent)
    }

    @Test
    fun callForANetworkThatWasNotAddedFails() {
        useInstagram(messenger)
        openEngine()
        val done = CountDownLatch(1)
        var failed = false
        Engine.callFor(context, "instagram", { it.send("c1", "x") }) { failed = it.isFailure; done.countDown() }

        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertTrue(failed)
        assertEquals(emptyList<String>(), messenger.sent)
    }

    @Test
    fun pendingStepsAreKeptPerNetwork() {
        val step = Step("user_input", "", "", "", "", emptyList(), emptyList())
        LoginProgress.pendingStepFor("instagram", step)
        assertEquals(null, LoginProgress.pendingStep)
        assertEquals(step, LoginProgress.pendingStepFor("instagram"))
        LoginProgress.pendingStep = step
        LoginProgress.pendingStepFor("instagram", null)
        assertEquals(step, LoginProgress.pendingStep)
        assertEquals(null, LoginProgress.pendingStepFor("instagram"))
    }
}
