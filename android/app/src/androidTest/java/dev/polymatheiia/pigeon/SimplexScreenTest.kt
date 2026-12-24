package dev.polymatheiia.pigeon

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.Matchers.not
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The screen of one SimpleX account, over a fake core: nothing reaches a server. */
class SimplexScreenTest {
    @get:Rule val permission = notifications()

    private val core = FakeSx(user = false)

    @Before
    fun add() {
        wipeSimplex()
        Engine.reset()
        Engine.open = { _, listener -> FakeEngineApi().also { it.listener = listener } }
        Simplex.testCore = { core }
        Accounts.mark(context, "simplex")
    }

    @After
    fun remove() {
        Engine.reset()
        wipeSimplex()
        Simplex.testCore = null
    }

    private fun screen() = ActivityScenario.launch<SimplexLoginActivity>(SimplexLoginActivity.intent(context, "simplex"))

    @Test
    fun aProfileIsMadeOnlyWithTheConditionsAccepted() {
        screen().use {
            eventually { onView(withId(R.id.sx_name)).perform(scrollTo(), replaceText("Vera")) }
            onView(withId(R.id.sx_create)).check(matches(not(isEnabled())))
            onView(withId(R.id.sx_accept)).perform(scrollTo(), click())
            onView(withId(R.id.sx_create)).perform(scrollTo(), click())
            shows(context.getString(R.string.sx_connected_as, "Vera"))
            assertEquals(1, core.sent("/_create user").size)
        }
    }

    @Test
    fun removingAProfileIsAskedAboutAndTakesEverything() {
        core.user = true
        java.io.File(Accounts.dir(context, "simplex"), "conditions").writeText("done")
        screen().use {
            eventually { onView(withId(R.id.sx_remove)).perform(scrollTo(), click()) }
            eventually { onView(withText(R.string.sx_remove_ask)).inRoot(isDialog()).check(matches(isDisplayed())) }
            assertEquals(true, Accounts.isAdded(context, "simplex"))
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
            eventually {
                assertFalse(Accounts.dir(context, "simplex").exists())
                assertFalse(java.io.File(context.filesDir, "simplex.key").exists())
                org.junit.Assert.assertTrue(core.closed)
            }
        }
    }

    /** It exists nowhere else: the list offers its screen, where removing is asked about, and no button that removes. */
    @Test
    fun theAccountsScreenLeadsToTheProfileAndRemovesNothing() {
        core.user = true
        java.io.File(Accounts.dir(context, "simplex"), "conditions").writeText("done")
        openEngine()
        ActivityScenario.launch(AccountsActivity::class.java).use {
            shows(context.getString(R.string.sx_manage, "SimpleX"))
            onView(withText(context.getString(R.string.remove_account))).check(doesNotExist())
            onView(withId(R.id.sx_add)).perform(scrollTo()).check(matches(isDisplayed()))
        }
        val item = NetworkItem("simplex", "SimpleX", SourceState(), loggedIn = true)
        assertEquals(false to false, item.removable to item.canLogOut)
    }

    @Test
    fun aPastedLinkIsAskedAboutAndTheOwnAddressShownAsACode() {
        core.user = true
        java.io.File(Accounts.dir(context, "simplex"), "conditions").writeText("done")
        core.on("/_connect plan") { SxFixtures.result("connectionPlan") }
        core.on("/_show_address") {
            val link = SxFixtures.result("userContactLinkCreated").getJSONObject("connLinkContact")
            org.json.JSONObject().put("type", "userContactLink").put("contactLink", org.json.JSONObject().put("connLinkContact", link))
        }
        screen().use {
            eventually { onView(withId(R.id.sx_link)).perform(scrollTo(), replaceText("simplex:/contact#abc")) }
            onView(withId(R.id.sx_connect)).perform(scrollTo(), click())
            eventually { onView(withText(context.getString(R.string.sx_connect_ask, "testalice"))).inRoot(isDialog()).check(matches(isDisplayed())) }
            assertFalse(core.commands.any { it.startsWith("/_connect 1 ") })
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
            shows(context.getString(R.string.sx_request_sent))
            onView(withId(R.id.sx_address)).perform(scrollTo(), click())
            eventually { onView(withId(R.id.sx_qr)).perform(scrollTo()).check(matches(isDisplayed())) }
        }
    }
}

/** What a SimpleX account of a test left on this device. */
fun wipeSimplex() {
    for (slot in Accounts.slots(NetworkKind.SIMPLEX)) {
        Accounts.dir(context, slot).deleteRecursively()
        java.io.File(context.filesDir, "$slot.key").delete()
    }
}
