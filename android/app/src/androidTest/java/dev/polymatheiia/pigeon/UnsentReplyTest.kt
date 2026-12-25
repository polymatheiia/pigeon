package dev.polymatheiia.pigeon

import android.app.NotificationManager
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** What was typed into a notification and did not go out is not lost, and does not outlast its account. */
class UnsentReplyTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val fake = FakeEngineApi().apply { addChat("c1", "Bob Example") }
    private val bob = Slot.Chat(ChatKey("messenger", "c1"))

    @Before
    fun start() {
        showTextInNotifications()
        useFake(fake)
        manager.cancelAll()
        eventually { assertEquals(0, posted()) }
        openEngine()
    }

    private fun posted() = manager.activeNotifications.count { it.id == Notifier.CHAT_NOTIFICATION }
    private fun onMain(action: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(action)

    @Test
    fun aChatReadElsewhereKeepsTheReplyThatDidNotGoOut() {
        fake.deliver("c1", "m1", "hello", 1000)
        eventually { assertEquals(1, posted()) }
        onMain { Engine.notifier!!.replyFailed(bob, "typed answer", "Not sent") }
        fake.readElsewhere("c1")
        eventually { assertEquals(0, posted()) }

        assertEquals("typed answer", Notifier.unsentText(context, bob)?.toString())
    }

    private val kept get() = context.getSharedPreferences("unsent-replies", Context.MODE_PRIVATE)

    /** A Keystore that cannot open a draft now may open it later: neither asking for it nor a new one loses it. */
    @Test
    fun aDraftThatCannotBeOpenedIsNeitherRemovedNorWrittenOver() {
        UnsentReplies(context).add(bob, "typed answer")
        val name = kept.all.keys.single()
        val sealed = kept.getString(name, null)!!
        // Damaged, as one that the key does not open.
        val damaged = "A".repeat(sealed.length)
        kept.edit().putString(name, damaged).commit()

        assertNull(UnsentReplies(context).take(bob))
        assertEquals(damaged, kept.getString(name, null))

        UnsentReplies(context).add(bob, "second answer")
        assertEquals("second answer", UnsentReplies(context).take(bob))
        assertEquals(damaged, kept.getString(name, null))

        // It opens after all.
        kept.edit().putString(name, sealed).commit()
        assertEquals("typed answer", UnsentReplies(context).take(bob))
        assertNull(kept.getString(name, null))
    }

    /** A new process knows nothing of a person's notification that is gone, and the reply typed into it is still kept. */
    @Test
    fun loggingOutForgetsAPersonsUnsentReplyOfThatNetworkOnly() {
        fake.addChat("c1", "Bob Example")
        val (ofIt, ofAnother) = Slot.Person(71) to Slot.Person(72)
        onMain {
            Engine.notifier!!.replyFailed(bob, "to the chat", "Not sent")
        }
        UnsentReplies(context).add(ofIt, "to a person", "messenger")
        UnsentReplies(context).add(ofAnother, "to another", "fake")
        manager.cancelAll()
        eventually { assertEquals(0, posted()) }
        Engine.reset()
        useFake(fake)
        openEngine()

        onMain { Engine.notifier!!.forget("messenger") }

        eventually { assertNull(Notifier.unsentText(context, bob)) }
        engineIdle()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertNull(Notifier.unsentText(context, ofIt))
        assertEquals("to another", Notifier.unsentText(context, ofAnother)?.toString())
    }
}
