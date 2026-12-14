package dev.quemachine.unifiedmessenger

import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val BOB = "um://chat/messenger/c1"
private const val DAN = "um://chat/messenger/c2"

class NotificationTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        addChat("c2", "Dan Example")
    }

    @Before
    fun start() {
        useFake(fake)
        manager.cancelAll()
        // Not the service's own, which cannot be cancelled.
        eventually { assertEquals(0, posted().size + summaries()) }
        openEngine()
    }

    private fun posted() = manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }
    private fun tags() = posted().map { it.tag }.sorted()
    private fun summaries() = manager.activeNotifications.count { it.id == Notifier.SUMMARY }
    private fun expect(vararg tags: String) = eventually { assertEquals(tags.toList(), tags()) }

    private fun thread() =
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example"))

    @Test
    fun postsSenderAndText() {
        fake.deliver("c1", "m1", "hello there", 1000)
        expect(BOB)

        val notification = posted().single().notification
        assertEquals("Bob", notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("hello there", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("messages", notification.channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel("messages").importance)
        assertTrue(notification.contentIntent.isImmutable)
        assertTrue(notification.contentIntent.isActivity)
        eventually { assertEquals(1, summaries()) }
    }

    @Test
    fun twoMessagesUpdateOneNotification() {
        fake.deliver("c1", "m1", "one", 1000)
        fake.deliver("c1", "m2", "two", 2000)

        eventually {
            val notification = posted().single().notification
            assertEquals("two", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals(2, notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!.size)
        }
    }

    @Test
    fun aGroupIsTitledWithItsName() {
        fake.addChat("c3", "Book club", isGroup = true)
        fake.deliver("c3", "m1", "hello all", 1000)

        eventually {
            val extras = posted().single().notification.extras
            assertEquals("Book club", extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE).toString())
        }
    }

    @Test
    fun mutedRequestAndSilentEventsPostNothing() {
        fake.addChat("c3", "Muted", muted = true)
        fake.addChat("c4", "Stranger", request = true)
        fake.deliver("c3", "m1", "quiet", 1000)
        fake.deliver("c4", "m2", "do I know you?", 2000)
        fake.deliver("c1", "m3", "old news", 3000, notify = false)
        // Events are handled in order, so this one shows the others are done with.
        fake.deliver("c2", "m4", "hello", 4000)

        expect(DAN)
    }

    @Test
    fun nothingForTheThreadOnScreen_thenOneAfterLeaving() {
        thread().use {
            fake.deliver("c1", "m1", "while you look", 1000)
            shows("while you look")
            fake.deliver("c2", "m2", "meanwhile", 2000)
            expect(DAN)
        }
        fake.deliver("c1", "m3", "after you left", 3000)
        expect(BOB, DAN)
    }

    @Test
    fun readingElsewhereRemovesIt() {
        fake.deliver("c1", "m1", "hello", 1000)
        fake.deliver("c2", "m2", "hi", 2000)
        expect(BOB, DAN)

        fake.readElsewhere("c1")
        expect(DAN)
        assertEquals(1, summaries())

        fake.remove("c2")
        expect()
        eventually { assertEquals(0, summaries()) }
    }

    @Test
    fun openingTheThreadRemovesIt() {
        fake.deliver("c1", "m1", "hello", 1000)
        expect(BOB)

        thread().use { expect() }
    }

    /** What an earlier process posted is removed all the same. */
    @Test
    fun aRestartStillRemovesIt() {
        fake.deliver("c1", "m1", "hello", 1000)
        expect(BOB)

        useFake(fake)
        openEngine()
        fake.readElsewhere("c1")
        expect()
    }

    @Test
    fun theSameIdOnTwoNetworksGivesTwo() {
        val other = FakeSource().apply { addChat("c1", "Carol Example") }
        useFake(fake, other)
        openEngine()

        fake.deliver("c1", "m1", "hello", 1000)
        other.deliver("c1", "o1", "from elsewhere", 2000)

        expect("um://chat/fake/c1", BOB)
    }

    @Test
    fun chatUriRoundTripsARoomID() {
        val key = ChatKey("messenger", "!ab:cd/ef:local")
        assertEquals(key, chatKey(chatUri(key)))
        assertEquals(null, chatKey(null))
        assertEquals(null, chatKey(android.net.Uri.parse("https://chat/messenger/c1")))
    }
}
