package dev.polymatheiia.pigeon

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The Signal account on the Accounts screen, its stops and history, and a build without Signal. */
class SignalAccountsTest {
    @get:Rule val permission = notifications()

    private val messenger = FakeEngineApi()
    private val signal = FakeEngineApi()
    private val setTempDir = Engine.setTempDir

    @Before
    fun setUp() = useSignal(messenger, signal)

    @After
    fun tearDown() {
        Engine.setTempDir = setTempDir
        Engine.reset()
        TestHooks.resetAll()
        wipeSignal()
    }

    private fun open() = ActivityScenario.launch(AccountsActivity::class.java)

    private fun tap(label: String) = eventually { onView(withText(label)).perform(scrollTo(), click()) }

    private fun see(label: String) = eventually { onView(withText(label)).perform(scrollTo()) }

    @Test
    fun thereIsRoomForOneAccount() {
        assertEquals(listOf("signal"), Accounts.slots(NetworkKind.SIGNAL))
        open().use {
            see("Signal is logged in.")
            onView(withId(R.id.add_signal)).check(doesNotExist())
        }
    }

    @Test
    fun itIsAddedWithoutAWarningAndItsLinkingOpens() {
        useSignal(messenger, signal, added = false)
        signal.isLoggedIn = false
        open().use {
            eventually { onView(withId(R.id.add_signal)).perform(scrollTo(), click()) }
            eventually { assertEquals(listOf("signal"), Accounts.added(context, NetworkKind.SIGNAL)) }
            shows(context.getString(R.string.signal_second_screen))
        }
    }

    @Test
    fun aLogOutThatSignalDidNotConfirmSaysToRemoveTheDevice() {
        signal.logOutEnds = false
        open().use {
            tap("Log out of Signal")
            eventually { onView(withText("Log out")).perform(click()) }
            shows(context.getString(R.string.log_out_not_confirmed_signal))
        }
        assertEquals(listOf(LOG_OUT), signal.logOuts)
    }

    @Test
    fun anUnlinkedPhoneIsOfferedANewLink() {
        for (code in listOf("signal-logged-out", "signal-not-logged-in")) {
            signal.haltedCode = code
            open().use {
                see(Halts.headline(code, "Signal"))
                see("Link Signal again")
            }
            assertTrue(Halts.headline(code, "Signal").contains("unlinked"))
        }
    }

    @Test
    fun aLostConnectionIsReconnected() {
        signal.haltedCode = "signal-connection-failed"
        signal.reconnectable = true
        open().use {
            see(Halts.headline("signal-connection-failed", "Signal"))
            tap("Reconnect Signal")
            eventually { assertEquals(1, signal.reconnects) }
        }
    }

    @Test
    fun everyOtherStopHasItsWordsAndIsStartedAgain() {
        val words = mapOf(
            "signal-rate-limited" to "slowing",
            "rate-limited" to "slowing",
            "client-outdated" to "Update Pigeon",
            "unknown" to "stopped",
        )
        for ((code, part) in words) {
            assertTrue(code, Halts.headline(code, "Signal").contains(part))
            assertEquals(code, WayOut.START_AGAIN, WayOut.of(SourceState(stopped = code), "signal"))
        }
        // A code the sentence explains is not shown again.
        assertEquals(Halts.headline("client-outdated", "Signal"), Halts.banner("client-outdated", "Signal").toString())
    }

    @Test
    fun theHistoryThatIsStillComingIsSaidAndAFailedOneIsTriedAgain() {
        signal.history = "pending"
        open().use {
            see(context.getString(R.string.signal_history_pending))
            onView(withText(R.string.signal_history_retry)).check(doesNotExist())
            signal.historyChanged("failed")
            see(context.getString(R.string.signal_history_failed))
            tap(context.getString(R.string.signal_history_retry))
            eventually { assertEquals(1, signal.historyRetries) }
            see(context.getString(R.string.signal_history_pending))
            signal.historyChanged("done")
            see(context.getString(R.string.signal_history_done))
            signal.historyChanged("none")
            see(context.getString(R.string.signal_history_none))
        }
    }

    @Test
    fun olderMessagesAskedTooEarlyAreAnsweredInWords() {
        val words = Halts.error(Exception("the older messages are still coming from your phone: try again later")).toString()
        assertTrue(words, words.startsWith("Older messages are still coming from your phone."))
    }

    @Test
    fun aBuildWithoutSignalShowsNothingOfIt() {
        // An account a build with Signal made stays on the phone.
        SignalBuild.present = { false }
        Engine.signalFactory = { _, _ -> error("there is no Signal to open") }
        open().use {
            see("Add a WhatsApp account")
            onView(withText("Signal")).check(doesNotExist())
            onView(withId(R.id.add_signal)).check(doesNotExist())
            onView(withText(context.getString(R.string.network_not_opened, "Signal"))).check(doesNotExist())
        }
        assertNull(Engine.inbox(messenger).sources.firstOrNull { it.network == "signal" })
        ActivityScenario.launch(SettingsActivity::class.java).use {
            eventually { onView(withId(R.id.settings_network_colours)).perform(reveal()) }
            onView(withId(R.id.settings_net_hex_whatsapp)).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
            onView(withId(R.id.settings_net_hex_signal)).check(doesNotExist())
        }
    }

    @Test
    fun theTemporaryDirectoryIsNamedOnceBeforeAnEngineOpens() {
        Engine.reset()
        val calls = mutableListOf<String>()
        Engine.setTempDir = { calls += "temp:$it" }
        Engine.open = { _, listener -> calls += "open"; messenger.also { it.listener = listener } }
        openEngine()
        openEngine()
        assertEquals(listOf("temp:" + context.cacheDir.absolutePath, "open"), calls.toList())
    }

    @Test
    fun itsMarkIsAnSAndItsColourItsOwn() {
        assertEquals("S", LookChoices.markLetter("signal", "Signal"))
        val palette = (PaletteGenerator.generate(PaletteGenerator.DEFAULT_ACCENT, false) as PaletteResult.Ok).palette
        assertEquals(palette.networkSignal, ChatRows.colourOf("signal", palette))
        assertTrue(palette.networkSignal != palette.networkTelegram && palette.networkSignal != palette.networkMessenger)
    }

    @Test
    fun itsScopeIsOwedAfterARestoreAsEveryAccountsIs() = assertTrue("signal" in Backup.accountScopes)
}
