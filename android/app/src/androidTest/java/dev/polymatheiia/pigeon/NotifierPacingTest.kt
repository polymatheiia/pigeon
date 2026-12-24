package dev.polymatheiia.pigeon

import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** The networks are rate-limited, so what one event makes the app ask of them is pinned. */
class NotifierPacingTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val fake = FakeEngineApi().apply { addChat("m1", "Mia") }
    private val a = FakeSource("alpha", "Alpha").apply { addChat("a1", "Ann") }
    private val b = FakeSource("beta", "Beta").apply { addChat("b1", "Bea") }

    private fun posted() = manager.activeNotifications.count { it.id == Notifier.CHAT_NOTIFICATION }

    @Test
    fun oneMessageMakesOnlyItsOwnNetworkReadItsChatsAndOnlyOnce() {
        manager.cancelAll()
        useFake(fake, a, b)
        openEngine()
        // A first event reads every network once.
        a.deliver("a1", "x1", "first", 1000)
        eventually { assertEquals(1, posted()) }
        val before = listOf(fake.chatReads, a.chatsCalls.get(), b.chatsCalls.get())

        b.deliver("b1", "y1", "hello", 2000)
        eventually { assertEquals(2, posted()) }

        val after = listOf(fake.chatReads, a.chatsCalls.get(), b.chatsCalls.get())
        assertEquals("Messenger, Alpha and Beta: only Beta asked, once", listOf(0, 0, 1), after.zip(before) { x, y -> x - y })
    }

    @Test
    fun theMainThreadNeverAsksTheSystemWhatIsShown() {
        manager.cancelAll()
        useFake(fake, a, b)
        openEngine()
        Notifier.mainThreadReads = 0
        a.deliver("a1", "x1", "first", 1000)
        eventually { assertEquals(1, posted()) }
        b.deliver("b1", "y1", "hello", 2000)
        eventually { assertEquals(2, posted()) }
        // A swipe away is seen by the next burst, not by a read on the main thread.
        manager.cancel(notificationTag(context, slotUri(Slot.Chat(ChatKey("alpha", "a1")))), Notifier.CHAT_NOTIFICATION)
        a.deliver("a1", "x2", "second", 3000)
        eventually { assertEquals(2, posted()) }
        engineIdle()
        assertEquals(0, Notifier.mainThreadReads)
    }
}
