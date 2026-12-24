package dev.polymatheiia.pigeon

import org.hamcrest.Matchers.not
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import android.os.ParcelFileDescriptor
import android.graphics.Typeface
import android.widget.TextView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withParent
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.CoreMatchers.allOf
import org.hamcrest.Description
import org.hamcrest.TypeSafeMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

private val gone = matches(withEffectiveVisibility(Visibility.GONE))
private val visible = matches(withEffectiveVisibility(Visibility.VISIBLE))

private val bold = object : TypeSafeMatcher<android.view.View>() {
    override fun describeTo(description: Description) {
        description.appendText("bold text")
    }

    override fun matchesSafely(view: android.view.View) = (view as TextView).typeface?.style == Typeface.BOLD
}

private fun absent(text: String) = eventually { onView(withText(text)).check(doesNotExist()) }

class ChatListTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello there", 1000)
    }

    @Test
    fun showsADeliveredChatAndOpensIt() {
        useFake(fake)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            shows("hello there")
            onView(withId(R.id.networks_line)).check(gone)

            fake.deliver("c1", "m2", "and again", 2000)
            shows("and again")

            onView(withText("Bob Example")).perform(click())
            eventually { onView(withId(R.id.send)).check(visible) }
        }
    }

    @Test
    fun progressEventsDoNotReloadAScreen() {
        useFake(fake)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            val before = fake.chatReads

            repeat(50) { fake.progress("m1") }
            // The next real event is read, and it comes after the others.
            fake.deliver("c1", "m2", "and again", 2000)
            shows("and again")

            // The notifier reads once for it, and so does the screen: no more for the fifty.
            assertTrue("${fake.chatReads - before} reads", fake.chatReads - before <= 3)
        }
    }

    @Test
    fun offersLoginOnlyWhenNotLoggedIn() {
        fake.isLoggedIn = false
        fake.hasHistory = false
        useFake(fake)
        launch<AccountsActivity>().use {
            shows("Log in to Messenger")
            absent("Encrypted history is not set up.")
        }
    }

    @Test
    fun saysWhenHistoryIsNotSetUp() {
        fake.hasHistory = false
        useFake(fake)
        launch<AccountsActivity>().use {
            shows("Encrypted history is not set up.")
        }
    }

    @Test
    fun aStopThatNoLoginEndsIsStartedAgainInAccounts() {
        fake.isLoggedIn = false
        useFake(fake)
        launch<ChatListActivity>().use {
            shows("hello there")
            fake.halt("suspended")
            shows("Messenger stopped. See Accounts.").perform(click())
            shows(Halts.banner("suspended", "Messenger").toString())
            absent("Log in to Messenger")
            absent("Log in to Messenger again")
            shows("I checked the account, start again").perform(click())
            eventually { assertEquals(listOf(CHECKED_ACCOUNT), fake.resumeConfirmations.toList()) }
            absent("I checked the account, start again")
        }
    }

    @Test
    fun filtersKeepRequestsApart() {
        fake.addChat("c2", "Una Unread", unread = true)
        fake.addChat("c3", "Rae Request", unread = true, request = true)
        fake.add("c3", "r1", "do I know you?", 3000)
        useFake(fake)
        launch<ChatListActivity>().use { screen ->
            shows("Bob Example")
            shows("Una Unread")
            absent("Rae Request")
            shows("Requests (1)")
            onView(withText("Una Unread")).check(matches(bold))
            onView(withText("Bob Example")).check(matches(org.hamcrest.CoreMatchers.not(bold)))

            onView(withId(R.id.filter_unread)).perform(click())
            absent("Bob Example")
            shows("Una Unread")
            absent("Rae Request")

            onView(withId(R.id.filter_requests)).perform(click())
            shows("Rae Request")
            absent("Una Unread")

            // The choice survives a look at a thread, and a new instance of the screen.
            onView(withText("Rae Request")).perform(click())
            shows("do I know you?")
            pressBack()
            shows("Rae Request")
            screen.recreate()
            shows("Rae Request")
            absent("Bob Example")

            onView(withId(R.id.filter_all)).perform(click())
            shows("Bob Example")
        }
    }

    @Test
    fun showsTheNetworkOfEachRow() {
        val other = FakeSource().apply { addChat("c1", "Carol Example") }
        useFake(fake, other)
        launch<ChatListActivity>().use {
            fun label(name: String, network: String) = eventually {
                onView(allOf(withId(R.id.network), withParent(withParent(hasDescendant(allOf(withId(R.id.name), withText(name)))))))
                    .check(matches(withContentDescription(network)))
            }
            label("Bob Example", "Messenger")
            label("Carol Example", "Fake")
        }
    }

    @Test
    fun saysWhenItWillConnect() {
        fake.waitingUntil = 1_800_000_000_000
        // In the owner's own clock (12 or 24 hours, their language), and with no claim about how often it connected.
        val time = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(fake.waitingUntil))
        useFake(fake)
        launch<ChatListActivity>().use {
            shows("Messenger connects again at $time.")
        }
    }

    @Test
    fun offersReconnectOnlyWhenReconnectable() {
        useFake(fake)
        launch<AccountsActivity>().use {
            fake.halt("checkpoint")
            shows(Halts.banner("checkpoint", "Messenger").toString())
            absent("Reconnect Messenger")

            fake.reconnectable = true
            fake.halt("offline")
            shows("Reconnect Messenger").perform(click())
            eventually { assertEquals(1, fake.reconnects) }
        }
    }

    @Test
    fun offersToRunInTheBackgroundUntilAllowed() {
        fun exempt(sign: String) = ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("dumpsys deviceidle whitelist $sign${context.packageName}"),
        ).use { it.readBytes() }

        exempt("-")
        useFake(FakeEngineApi())
        launch<SettingsActivity>().use { shows("Allow running in the background") }

        exempt("+")
        try {
            useFake(FakeEngineApi().apply { addChat("c1", "Bob Example") })
            launch<SettingsActivity>().use {
                shows("Chats and data")
                engineIdle()
                onView(withId(R.id.allow_background)).check(matches(androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility(androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE)))
            }
        } finally {
            exempt("-")
        }
    }
}
