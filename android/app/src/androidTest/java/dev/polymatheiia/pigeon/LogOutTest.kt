package dev.polymatheiia.pigeon

import android.app.NotificationManager
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Logging out in Settings: what is asked, what goes, and what the other networks keep. */
class LogOutTest {
    @get:Rule val permission = notifications()

    private val messenger = FakeEngineApi().apply { addChat("c1", "Bob"); add("c1", "m1", "hi", 1000) }
    private val phone = FakeEngineApi().apply { addChat("w1", "Ann", unread = true); add("w1", "w-m1", "hello", 2000) }
    private val slot = "whatsapp1"
    private val dir = WhatsAppAccounts.dir(context, slot)
    private val key = File(context.filesDir, "$slot.key")
    private val manager = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        wipeWhatsApp()
        manager.cancelAll()
        WhatsAppAccounts.add(context, slot)
        File(dir, "um.db").writeText("chats")
        key.writeText("key")
        Engine.reset()
        Engine.open = { _, listener -> messenger.also { it.listener = listener } }
        Engine.whatsAppFactory = { _, name ->
            { emit -> phone.let { it.listener = emit; it.network = name; whatsAppSource(name, it) } }
        }
    }

    @After
    fun tearDown() {
        Engine.reset()
        wipeWhatsApp()
        manager.cancelAll()
    }

    private fun settings() = ActivityScenario.launch(SettingsActivity::class.java)

    private fun tap(text: String) = eventually { onView(withText(text)).perform(scrollTo(), click()) }

    private fun confirm() = eventually { onView(withText("Log out")).perform(click()) }

    private fun absent(text: String) = eventually { onView(withText(text)).check(doesNotExist()) }

    @Test
    fun anAccountGoesWithItsFilesAndKey() {
        settings().use {
            tap("Log out of WhatsApp 1")
            shows(context.getString(R.string.log_out_ask, "WhatsApp 1"))
            assertTrue(phone.logOuts.isEmpty())
            confirm()
            absent("WhatsApp 1 is logged in.")
            shows("Messenger is logged in.")
        }
        assertEquals(listOf(LOG_OUT), phone.logOuts)
        assertTrue(phone.closed)
        assertEquals(listOf(slot), messenger.forgotten)
        assertTrue(messenger.logOuts.isEmpty())
        assertFalse(dir.exists())
        assertFalse(File(dir.path + ".gone").exists())
        assertFalse(key.exists())
        assertEquals(emptyList<String>(), WhatsAppAccounts.added(context))
        assertEquals(listOf("messenger"), Engine.others.map { it.network }.plus("messenger").distinct())
        // It can be added again.
        Engine.addWhatsApp(context, slot)
        assertEquals(listOf(slot), Engine.others.map { it.network })
    }

    @Test
    fun messengerStaysAndCanBeLoggedInAgain() {
        settings().use {
            tap("Log out of Messenger")
            confirm()
            eventually { onView(withText("Messenger is not logged in.")).check(androidx.test.espresso.assertion.ViewAssertions.matches(org.hamcrest.Matchers.any(View::class.java))) }
            absent("Log out of Messenger")
            shows("WhatsApp 1 is logged in.")
        }
        assertEquals(listOf(LOG_OUT), messenger.logOuts)
        assertFalse(messenger.closed)
        assertTrue(phone.logOuts.isEmpty())
        assertTrue(dir.exists())
    }

    @Test
    fun cancellingChangesNothing() {
        settings().use {
            tap("Log out of Messenger")
            eventually { onView(withText("Cancel")).perform(click()) }
            shows("Messenger is logged in.")
        }
        assertTrue(messenger.logOuts.isEmpty())
    }

    @Test
    fun aNetworkThatDidNotConfirmIsSaid() {
        phone.logOutEnds = false
        settings().use {
            tap("Log out of WhatsApp 1")
            confirm()
            shows(context.getString(R.string.log_out_not_confirmed, "WhatsApp 1"))
        }
        assertFalse(dir.exists())
    }

    @Test
    fun aFailureKeepsTheAccount() {
        phone.logOutError = "a backup is running"
        settings().use {
            tap("Log out of WhatsApp 1")
            confirm()
            eventually { onView(withText(org.hamcrest.Matchers.containsString("a backup is running"))).check(androidx.test.espresso.assertion.ViewAssertions.matches(org.hamcrest.Matchers.any(View::class.java))) }
        }
        assertTrue(File(dir, "um.db").exists())
        assertTrue(key.exists())
        assertFalse(phone.closed)
    }

    @Test
    fun aStoppedAccountCanBeLoggedOutOf() {
        phone.haltedCode = "wa-temporary-ban"
        settings().use {
            tap("Log out of WhatsApp 1")
            confirm()
            absent("Log out of WhatsApp 1")
        }
        assertFalse(dir.exists())
    }

    @Test
    fun itsNotificationGoes() {
        openEngine()
        phone.deliver("w1", "w-m2", "psst", 3000)
        messenger.deliver("c1", "m2", "still here", 3000)
        fun tags() = manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }.map { addressOfTag(it.tag) }.toSet()
        eventually { assertEquals(2, tags().size) }
        Engine.logOut(context, slot)
        eventually { assertEquals(setOf(chatUri(ChatKey("messenger", "c1")).toString()), tags()) }
    }

    /** The process ended after the rename: the rest goes at the next start, and nothing opens it. */
    @Test
    fun aLogOutCutShortIsFinishedAtTheNextStart() {
        val gone = File(dir.path + ".gone")
        assertTrue(dir.renameTo(gone))
        openEngine()
        assertFalse(gone.exists())
        assertFalse(key.exists())
        assertEquals(emptyList<String>(), Engine.others.map { it.network })
    }
}
