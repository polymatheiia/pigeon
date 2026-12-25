package dev.polymatheiia.pigeon

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Several accounts of a network on the Accounts screen, and what Settings says about them. */
class AccountsScreenTest {
    @get:Rule val permission = notifications()

    private val messenger = FakeEngineApi()
    private val phones = mapOf("whatsapp1" to FakeEngineApi(), "whatsapp2" to FakeEngineApi())
    private val add = AccountSteps.add
    private val remove = AccountSteps.remove

    @Before
    fun setUp() {
        wipe()
        useFake(messenger)
        Engine.whatsAppFactory = { _, slot ->
            { emit ->
                val phone = phones.getValue(slot)
                phone.listener = emit
                phone.network = slot
                whatsAppSource(slot, phone)
            }
        }
    }

    @After
    fun tearDown() {
        AccountSteps.add = add
        AccountSteps.remove = remove
        Engine.reset()
        wipe()
    }

    private fun wipe() {
        for (kind in NetworkKind.entries) for (slot in Accounts.slots(kind)) if (slot != Accounts.HOME) {
            Accounts.dir(context, slot).deleteRecursively()
            File(context.filesDir, "$slot.key").delete()
        }
    }

    /** Accounts beside those the fake engine makes: each marked as added and with a source of its own. */
    private fun others(vararg slots: String): List<FakeSource> {
        val sources = slots.map { FakeSource(it, Accounts.name(it)) }
        slots.forEach { Accounts.mark(context, it) }
        // Made where a start makes them: as extra sources they would stand beside the real engines of the same slots.
        val make: (Context, String) -> ((String) -> Unit) -> Source = { _, slot -> { emit -> sources.single { it.network == slot }.also { it.emit = emit } } }
        Engine.messengerFactory = make
        Engine.instagramFactory = make
        return sources
    }

    private fun open() = ActivityScenario.launch(AccountsActivity::class.java)

    private fun tap(text: String) = eventually { onView(withText(text)).perform(scrollTo(), click()) }

    private fun tap(id: Int) = eventually { onView(withId(id)).perform(scrollTo(), click()) }

    private fun views(root: View): List<View> =
        listOf(root) + ((root as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList())

    private fun texts(scenario: ActivityScenario<AccountsActivity>): List<String> {
        var found = emptyList<String>()
        scenario.onActivity { a -> found = views(a.findViewById(android.R.id.content)).filter { it is TextView && it.isShown }.map { (it as TextView).text.toString() } }
        return found
    }

    private val warning get() = context.getString(R.string.add_account_warning)

    @Test
    fun eachAccountStandsUnderTheHeadingOfItsNetwork() {
        others("messenger2", "instagram")
        open().use { scenario ->
            shows("Messenger 2 is logged in.")
            val wanted = listOf(
                "Messenger", "Messenger 1 is logged in.", "Log out of Messenger 1", "Messenger 2 is logged in.", "Log out of Messenger 2",
                "Add a Messenger account", "WhatsApp", "Add a WhatsApp account", "Instagram", "Instagram is logged in.",
                "Log out of Instagram", "Add an Instagram account",
            )
            assertEquals(wanted, texts(scenario).filter { it in wanted })
            // This build has no Telegram source, so there is nothing to say about it.
            assertTrue(texts(scenario).none { "Telegram" in it })
        }
    }

    @Test
    fun telegramIsOfferedWhereTheBuildHasIt() {
        useFake(messenger, FakeSource("telegram", "Telegram"))
        open().use {
            shows("Telegram is logged in.")
            onView(withId(R.id.add_telegram)).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
        }
    }

    @Test
    fun theFirstAccountOfANetworkIsAddedWithoutAWarning() {
        open().use {
            tap(R.id.add_whatsapp)
            eventually { assertEquals(listOf("whatsapp1"), Accounts.added(context, NetworkKind.WHATSAPP)) }
            onView(withText(warning)).check(doesNotExist())
        }
    }

    @Test
    fun aSecondAccountIsAddedOnlyAfterTheWarning() {
        Accounts.mark(context, "whatsapp1")
        phones.getValue("whatsapp2").isLoggedIn = false
        open().use {
            tap(R.id.add_whatsapp)
            shows(warning)
            onView(withText("Cancel")).perform(click())
            engineIdle()
            assertEquals(listOf("whatsapp1"), Accounts.added(context, NetworkKind.WHATSAPP))

            tap(R.id.add_whatsapp)
            eventually { onView(withText("Add anyway")).perform(click()) }
            eventually { assertEquals(listOf("whatsapp1", "whatsapp2"), Accounts.added(context, NetworkKind.WHATSAPP)) }
            // Its login opened.
            eventually { onView(withId(R.id.wa_number)).check(matches(isDisplayed())) }
            pressBack()
        }
    }

    @Test
    fun theSecondMessengerAccountIsWarnedAboutToo() {
        val added = mutableListOf<String>()
        AccountSteps.add = { _: Context, slot -> added += slot; error("stop before the login") }
        open().use {
            tap(R.id.add_messenger)
            shows(warning)
            assertTrue(added.isEmpty())
            onView(withText("Add anyway")).perform(click())
            eventually { assertEquals(listOf("messenger2"), added) }
            shows("stop before the login")
        }
    }

    @Test
    fun fiveOfANetworkLeaveNoButtonForMore() {
        others("messenger2", "messenger3", "messenger4", "messenger5")
        open().use {
            eventually { onView(withText("Messenger 5 is logged in.")).perform(scrollTo()).check(matches(isDisplayed())) }
            onView(withId(R.id.add_messenger)).check(doesNotExist())
            onView(withId(R.id.add_instagram)).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
        }
    }

    @Test
    fun anAccountNeverLoggedInCanBeRemoved() {
        Accounts.mark(context, "whatsapp1")
        phones.getValue("whatsapp1").isLoggedIn = false
        messenger.isLoggedIn = false
        val removed = mutableListOf<String>()
        AccountSteps.remove = { _, slot -> removed += slot }
        open().use { scenario ->
            shows("Link WhatsApp")
            // The first Messenger account is the app's own: logged out or not, it stays.
            scenario.onActivity { a ->
                val buttons = views(a.findViewById(android.R.id.content)).filterIsInstance<Button>().filter { it.text == "Remove" }
                assertEquals(listOf("Remove WhatsApp"), buttons.map { it.contentDescription.toString() })
            }
            tap("Remove")
            eventually { assertEquals(listOf("whatsapp1"), removed) }
        }
    }

    @Test
    fun theChatListShowsAnAccountThatDidNotOpenAsDanger() {
        Accounts.mark(context, "instagram")
        Engine.instagramFactory = { _, _ -> { error("damaged") } }
        launch<ChatListActivity>().use { scenario ->
            shows(context.getString(R.string.networks_one_stopped, "Instagram"))
            scenario.onActivity {
                val line = it.findViewById<android.widget.TextView>(R.id.networks_line)
                assertEquals(it.getColor(R.color.danger_container), (line.background as android.graphics.drawable.ColorDrawable).color)
            }
        }
    }

    @Test
    fun anAccountWhoseEngineDoesNotOpenIsShownAndRemovedOnlyAfterAsking() {
        Accounts.mark(context, "instagram")
        Engine.instagramFactory = { _, _ -> { error("damaged") } }
        val removed = mutableListOf<String>()
        AccountSteps.remove = { _, slot -> removed += slot }
        open().use {
            shows(context.getString(R.string.network_not_opened, "Instagram"))
            tap("Remove")
            shows(context.getString(R.string.remove_unopened_ask, "Instagram"))
            assertTrue(removed.isEmpty())
            eventually { onView(withText("Remove")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click()) }
            eventually { assertEquals(listOf("instagram"), removed) }
        }
    }

    @Test
    fun loggingOutOfOneAccountLeavesTheOther() {
        for (slot in phones.keys) Accounts.mark(context, slot)
        open().use {
            tap("Log out of WhatsApp 2")
            eventually { onView(withText("Log out")).perform(click()) }
            eventually { onView(withText("WhatsApp 2 is logged in.")).check(doesNotExist()) }
            // The only one of its kind again, so it has no number.
            shows("WhatsApp is logged in.")
        }
        assertEquals(listOf(LOG_OUT), phones.getValue("whatsapp2").logOuts)
        assertTrue(phones.getValue("whatsapp1").logOuts.isEmpty())
    }

    /** A rebuilt button would lose the focus, a screen reader's too. */
    @Test
    fun aLoadThatChangesNothingKeepsTheButtons() {
        open().use { scenario ->
            eventually { onView(withId(R.id.add_messenger)).perform(scrollTo()) }
            var before: View? = null
            scenario.onActivity { before = it.findViewById(R.id.add_messenger) }
            messenger.halt("")
            engineIdle()
            scenario.onActivity { assertSame(before, it.findViewById<View>(R.id.add_messenger)) }
        }
    }

    @Test
    fun settingsSaysHowManyAccountsWantTheOwnerAndLeadsToThem() {
        val (second, third) = others("messenger2", "messenger3")
        second.currentState = SourceState(stopped = "suspended")
        third.currentState = SourceState(stopped = "suspended")
        ActivityScenario.launch(SettingsActivity::class.java).use {
            shows("Accounts (2 need attention)").perform(click())
            shows("Add a WhatsApp account")
        }
        second.currentState = SourceState()
        ActivityScenario.launch(SettingsActivity::class.java).use { shows("Accounts (1 needs attention)") }
        third.currentState = SourceState()
        ActivityScenario.launch(SettingsActivity::class.java).use { shows("Accounts") }
    }

    @Test
    fun theLineOverTheChatsLeadsToTheAccounts() {
        val (second) = others("messenger2")
        second.currentState = SourceState(stopped = "suspended")
        ActivityScenario.launch(ChatListActivity::class.java).use {
            shows("Messenger 2 stopped. See Accounts.").perform(click())
            shows("Add a WhatsApp account")
        }
    }
}
