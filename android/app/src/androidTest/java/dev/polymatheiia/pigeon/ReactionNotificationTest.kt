package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationManager
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val BOB_CHAT = "um://chat/messenger/c1"

/** A reaction to the owner's message: a silent line in that chat's notification. */
class ReactionNotificationTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "see you at six?", 1000, fromMe = true, status = "sent")
    }

    @Before
    fun start() {
        showTextInNotifications()
        useFake(fake)
        manager.cancelAll()
        eventually { assertEquals(0, posted().size) }
        SystemClock.sleep(1000)
        openEngine()
    }

    private fun posted() = manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }
    private fun expect(vararg tags: String) = eventually { assertEquals(tags.toList(), posted().map { addressOfTag(it.tag) }.sorted()) }

    private fun lines(): List<String> = eventually {
        posted().single().notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!
            .map { (it as android.os.Bundle).getCharSequence("text").toString() }
    }

    @Test
    fun aReactionIsALineWithoutSoundOrVibration() {
        fake.deliverReaction("c1", "m1", "❤️", "Anna")
        expect(BOB_CHAT)
        eventually {
            val posted = posted().single().notification
            assertEquals(listOf("Anna reacted ❤️ to: see you at six?"), lines())
            assertEquals("reactions", posted.channelId)
        }
        val channel = manager.getNotificationChannel("reactions")
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertFalse(channel.shouldVibrate())
        assertEquals(null, channel.sound)
    }

    @Test
    fun itDoesNotMarkTheChatUnread() {
        fake.deliverReaction("c1", "m1", "❤️", "Anna")
        expect(BOB_CHAT)
        assertFalse(Inbox(listOf(EngineSource.messenger(fake))).chats().first.single().unread)
        assertEquals(0L, 0L)
    }

    @Test
    fun itJoinsTheNotificationOfUnreadMessagesQuietly() {
        fake.deliver("c1", "m2", "and bring the tickets", 2000)
        expect(BOB_CHAT)
        fake.deliverReaction("c1", "m1", "👍", "Anna")
        eventually { assertEquals(2, lines().size) }
        assertTrue(lines().last().startsWith("Anna reacted 👍"))
        assertEquals("messages", posted().single().notification.channelId)
        assertTrue(posted().single().notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test
    fun mutedRequestAndOpenChatsShowNone() {
        fake.addChat("c3", "Muted", muted = true)
        fake.add("c3", "m3", "mine", 1000, fromMe = true, status = "sent")
        fake.addChat("c4", "Stranger", request = true)
        fake.add("c4", "m4", "mine", 1000, fromMe = true, status = "sent")
        fake.deliverReaction("c3", "m3", "❤️")
        fake.deliverReaction("c4", "m4", "❤️")
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example")).use {
            shows("see you at six?")
            fake.deliverReaction("c1", "m1", "❤️", "Anna")
            // Events are handled in order: this one shows the others are done with.
            fake.addChat("c2", "Dan")
            fake.add("c2", "m5", "x", 1000)
            fake.deliver("c2", "m6", "hello", 2000)
            expect("um://chat/messenger/c2")
        }
    }

    @Test
    fun takingTheReactionBackTakesTheLineBack() {
        fake.deliverReaction("c1", "m1", "❤️", "Anna")
        expect(BOB_CHAT)
        fake.removeReaction("c1", "m1", "❤️")
        expect()
    }

    @Test
    fun anEditedMessageIsQuotedAsItIsNowAndAnUnsentOneNotAtAll() {
        fake.deliverReaction("c1", "m1", "❤️", "Anna")
        expect(BOB_CHAT)
        fake.edit("m1", "see you at seven?")
        eventually { assertEquals(listOf("Anna reacted ❤️ to: see you at seven?"), lines()) }
        fake.unsend("m1")
        expect()
    }
}
