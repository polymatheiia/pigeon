package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val NUMBER = "+48 600 000 000"

/** What the notifications of an account say of it, and what is left of them after its log out. */
class NotificationAccountsTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val fake = FakeEngineApi().apply { addChat("c1", "Bob Example") }
    private val other = FakeSource("whatsapp2", "WhatsApp 2 $NUMBER").apply { addChat("w1", "Zofia Example") }
    private val theirs = ChatKey("whatsapp2", "w1")

    @Before
    fun start() {
        AppSettings(context).clear()
        useFake(fake, other)
        manager.cancelAll()
        eventually { assertEquals(0, notices().size) }
        openEngine()
    }

    @After
    fun stop() {
        Engine.reset()
        for (slot in Accounts.slots(NetworkKind.WHATSAPP)) Accounts.dir(context, slot).deleteRecursively()
        Accounts.reset()
        manager.cancelAll()
    }

    private fun scheduled(key: ChatKey, id: String) = ScheduledMessage(key, id, "words", 1000, ScheduleState.LATE, "too late")

    /** Two accounts of a kind, whose names are their numbers. */
    private fun twoAccounts() {
        for (slot in listOf("whatsapp1", "whatsapp2")) {
            Accounts.mark(context, slot)
            Accounts.label(slot) { NUMBER }
        }
    }

    // Not the service's own, which cannot be cancelled.
    private fun notices() = manager.activeNotifications.filter { it.id in 2..6 && it.id != Notifier.SUMMARY && it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }

    @Test
    fun aQuietNotificationNamesTheAccountByItsNumberInTheListNotByItsPhoneNumber() {
        twoAccounts()
        other.deliver("w1", "m1", "hello", 2000)
        val due = OrganiseNotifier(context)
        due.reminder(theirs, "Zofia Example")
        due.waiting(scheduled(theirs, "s1"), "Zofia Example", "WhatsApp 2 $NUMBER")
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            Engine.notifier!!.onEvent(SourceEvent("call", theirs, "call1", false, "ringing"))
        }
        other.currentState = SourceState(stopped = "network", reconnectable = true)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { Engine.notifier!!.checkStops() }

        eventually { assertEquals(5, notices().size) }
        for (one in notices()) {
            val said = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT, Notification.EXTRA_BIG_TEXT)
                .joinToString(" | ") { one.notification.extras.getCharSequence(it)?.toString().orEmpty() }
            assertEquals("${one.id}: $said", false, said.contains("600"))
            assertEquals("${one.id}: $said", true, said.contains("WhatsApp 2"))
        }
    }

    @Test
    fun loggingOutTakesItsRemindersAndScheduledMessageNoticesAndLeavesTheOthers() {
        val due = OrganiseNotifier(context)
        val mine = ChatKey("messenger", "c1")
        due.reminder(theirs, "Zofia Example")
        due.waiting(scheduled(theirs, "s1"), "Zofia Example", "WhatsApp 2")
        due.reminder(mine, "Bob Example")
        due.waiting(scheduled(mine, "s2"), "Bob Example", "Messenger")
        eventually { assertEquals(4, notices().size) }

        InstrumentationRegistry.getInstrumentation().runOnMainSync { Engine.notifier!!.forget("whatsapp2") }

        eventually { assertEquals(2, notices().size) }
        for (one in notices()) {
            val title = one.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
            val network = one.notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString()
            assertEquals("$title on $network", "Messenger", network)
        }
    }

    @Test
    fun aStopNoticeShownWhenTheTextIsTurnedOffDropsThePhoneNumber() {
        AppSettings(context).lockedNotificationText = true
        twoAccounts()
        other.currentState = SourceState(stopped = "network", reconnectable = true)
        fun said() = notices().map { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { Engine.notifier!!.checkStops() }
        eventually { assertEquals(listOf(true), said().map { "600" in it }) }

        AppSettings(context).lockedNotificationText = false
        InstrumentationRegistry.getInstrumentation().runOnMainSync { Engine.notifier!!.quieten() }

        eventually { assertEquals(listOf(false), said().map { "600" in it }) }
    }

    /** The person's notification is gone from this process's memory: where the reply was to go comes with the reply itself. */
    @Test
    fun aPersonsFailedReplyIsKeptForTheNetworkItWasToGoTo() {
        val person = Slot.Person(71)
        fake.sendFailure = "no line"
        val intent = Intent(context, ReplyReceiver::class.java).setData(slotUri(person).buildUpon().appendQueryParameter("n", "messenger").appendQueryParameter("c", "c1").build())
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(Notifier.REPLY).build()), intent,
            Bundle().apply { putCharSequence(Notifier.REPLY, "typed answer") },
        )
        context.sendBroadcast(intent)
        val kept = context.getSharedPreferences("unsent-replies", Context.MODE_PRIVATE)
        eventually { assertEquals(1, kept.all.size) }

        InstrumentationRegistry.getInstrumentation().runOnMainSync { Engine.notifier!!.forget("whatsapp2") }
        engineIdle()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()

        assertEquals("typed answer", Notifier.unsentText(context, person)?.toString())
    }
}
