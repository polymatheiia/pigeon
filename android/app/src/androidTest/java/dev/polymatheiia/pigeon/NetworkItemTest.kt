package dev.polymatheiia.pigeon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What Accounts offers for each account, and the one line the chat list says about them. */
class NetworkItemTest {
    private fun item(network: String = "messenger", stopped: String = "", reconnectable: Boolean = false, loggedIn: Boolean = true, unfinished: Boolean = false, waiting: Long = 0) =
        NetworkItem(network, networkLabel(network), SourceState(stopped, reconnectable, waiting), loggedIn, unfinished)

    @Test
    fun eachNetworkOffersOneStep() {
        assertNull(item().step)
        assertEquals(NetworkStep.LOG_IN, item(loggedIn = false).step)
        assertEquals(NetworkStep.CONTINUE, item(loggedIn = false, unfinished = true).step)
        assertEquals(NetworkStep.RECONNECT, item(stopped = "M_UNKNOWN", reconnectable = true).step)
        // The old login may still be stored: a stop comes before anything else.
        for (code in listOf("logged-out", "checkpoint", "challenge", "consent")) assertEquals(code, NetworkStep.LOG_IN_AGAIN, item(stopped = code, unfinished = true).step)
        for (code in listOf("suspended", "rate-limited", "send-rejected")) assertEquals(code, NetworkStep.START_AGAIN, item(stopped = code).step)
        assertEquals(NetworkStep.LOG_IN_AGAIN, item("telegram", stopped = "Telegram ended the session", loggedIn = false).step)
    }

    @Test
    fun theStepsNameTheirNetwork() {
        assertEquals("Reconnect Messenger", item(stopped = "x", reconnectable = true).stepText(context))
        assertEquals("Log in to Telegram", item("telegram", loggedIn = false).stepText(context))
        assertEquals("Log in to Instagram again", item("instagram", stopped = "logged-out").stepText(context))
        assertEquals("Continue login to Instagram", item("instagram", loggedIn = false, unfinished = true).stepText(context))
        assertEquals("I checked the account, start again", item(stopped = "suspended").stepText(context))
        val whatsApp = NetworkItem("whatsapp1", "WhatsApp 1", SourceState(), loggedIn = false)
        assertEquals("Link WhatsApp 1", whatsApp.stepText(context))
        assertEquals("Link WhatsApp 1 again", NetworkItem("whatsapp1", "WhatsApp 1", SourceState("wa-logged-out"), loggedIn = true).stepText(context))
    }

    @Test
    fun aFurtherAccountIsTreatedAsItsNetworkIs() {
        for (slot in listOf("messenger2", "whatsapp5", "instagram3", "telegram2")) {
            val never = item(slot, loggedIn = false)
            assertEquals(slot, NetworkStep.LOG_IN, never.step)
            // The owner added it, so it asks for them until it is logged in or removed.
            assertEquals(slot, true, never.needsOwner)
            assertEquals(slot, true, never.removable)
            assertEquals(slot, false, item(slot).removable)
        }
        for (first in listOf("messenger", "telegram")) assertEquals(first, false, item(first, loggedIn = false).removable)
        assertEquals(NetworkStep.LOG_IN_AGAIN, item("telegram3", stopped = "Telegram ended the session", loggedIn = false).step)
        // A stopped account that keeps what it had is logged out of, not removed.
        assertEquals(false, item("instagram2", stopped = "suspended", loggedIn = false).removable)
    }

    @Test
    fun theChatListSaysOneLineAndOnlyWhenSomethingWantsTheOwner() {
        fun line(vararg items: NetworkItem) = networksLine(context, items.toList())
        assertNull(line(item(), item("telegram")))
        // A network that was never used is not a problem: Accounts offers it.
        assertNull(line(item(), item("telegram", loggedIn = false)))
        assertEquals("Messenger stopped. See Accounts.", line(item(stopped = "suspended"), item("telegram")))
        assertEquals("Instagram is not logged in. See Accounts.", line(item(), item("instagram", loggedIn = false)))
        assertEquals("2 accounts need attention. See Accounts.", line(item(stopped = "suspended"), item("instagram", loggedIn = false)))
        val at = 1_700_000_000_000
        val time = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(at))
        assertEquals("Messenger connects again at $time.", line(item(waiting = at)))
        // What wants the owner comes first.
        assertEquals("Instagram stopped. See Accounts.", line(item(waiting = at), item("instagram", stopped = "consent")))
    }
}
