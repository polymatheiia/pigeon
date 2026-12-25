package dev.polymatheiia.pigeon

import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isNotChecked
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withSubstring
import androidx.test.espresso.matcher.ViewMatchers.withText
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Matrix accounts on the Accounts screen: added, listed, verified, logged out of and removed like the others. */
class MatrixAccountsScreenTest {
    @get:Rule val permission = notifications()

    private val matrix = FakeMatrix()

    @Before fun setUp() {
        wipe()
        MatrixAccounts.useForTests { _, _, _ -> matrix }
        useFake(FakeEngineApi())
    }

    @After fun tearDown() {
        Engine.reset()
        AppSettings(context).clear()
        MatrixAccounts.useForTests(null)
        wipe()
    }

    private fun wipe() {
        for (slot in Accounts.slots(NetworkKind.MATRIX)) {
            Accounts.dir(context, slot).deleteRecursively()
            File(context.filesDir, "$slot.key").delete()
        }
    }

    private fun signedIn() {
        Accounts.mark(context, "matrix")
        val session = MatrixAccounts.session(context, "matrix")
        session.finish(session.begin("http://server"))
        MatrixAccounts.useForTests { _, _, _ -> matrix }
    }

    /** The account's source went on with the kept login, as it does right after a start. */
    private fun connected() = eventually { assertTrue(MatrixAccounts.session(context, "matrix").gateway != null) }

    private fun warns(id: Int) = eventually { onView(withSubstring(context.getString(id))).inRoot(isDialog()).check(matches(isDisplayed())) }

    private fun open() = ActivityScenario.launch(AccountsActivity::class.java)

    private fun tap(text: String) = eventually { onView(withText(text)).perform(scrollTo(), click()) }

    private fun answer(text: String) = eventually { onView(withText(text)).inRoot(isDialog()).perform(click()) }

    private fun added() = Accounts.added(context, NetworkKind.MATRIX)

    @Test fun anAccountIsAddedAndItsSignInOpens() {
        open().use {
            eventually { onView(withId(R.id.add_matrix)).perform(scrollTo(), click()) }
            eventually { assertEquals(listOf("matrix"), added()) }
            eventually { onView(withId(R.id.matrix_server)).check(matches(isDisplayed())) }
            pressBack()
            // Never signed in to: nothing is kept, and it goes without asking.
            tap("Remove")
            eventually { assertEquals(emptyList<String>(), added()) }
        }
    }

    @Test fun fiveAccountsAreAllThereIsRoomFor() {
        for (slot in Accounts.slots(NetworkKind.MATRIX)) Accounts.mark(context, slot)
        open().use {
            shows("Matrix 1 is not logged in.")
            // The last lines of a long list are reached by scrolling all the way down.
            eventually {
                it.onActivity { screen -> (screen.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ScrollView).fullScroll(View.FOCUS_DOWN) }
                onView(withText("Matrix 5 is not logged in.")).check(matches(isDisplayed()))
            }
            onView(withId(R.id.add_matrix)).check(doesNotExist())
        }
    }

    @Test fun aSignedInAccountLeadsToItsVerificationAndKeyBackup() {
        signedIn()
        open().use {
            shows("Matrix is logged in.")
            tap(context.getString(R.string.matrix_verification_of, "Matrix"))
            eventually { onView(withId(R.id.matrix_backup)).check(matches(isDisplayed())) }
        }
    }

    @Test fun logOutRemovesItAndAsksInASealedDialog() {
        AppSettings(context).hideScreens = true
        signedIn()
        matrix.trustNow = MatrixTrust(true, MatrixTrust.Recovery.ON, otherDevices = true)
        open().use {
            connected()
            tap("Log out of Matrix")
            shows(context.getString(R.string.matrix_log_out_ask, "Matrix"))
            eventually {
                onView(isRoot()).inRoot(isDialog()).check { root, _ ->
                    val flags = (root.rootView.layoutParams as WindowManager.LayoutParams).flags
                    assertTrue(flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                }
            }
            // Everything is in the backup and another device can read it: nothing to warn of.
            shows(context.getString(R.string.matrix_log_out_ask, "Matrix"))
            answer("Log out")
            eventually { assertEquals(emptyList<String>(), added()) }
        }
        assertTrue("uploadKeys" in matrix.calls && "logout" in matrix.calls)
        assertFalse(Accounts.dir(context, "matrix").exists())
        assertFalse(File(context.filesDir, "matrix.key").exists())
    }

    @Test fun theOnlyVerifiedDeviceWithoutABackupIsSaidToLoseItsMessages() {
        signedIn()
        matrix.trustNow = MatrixTrust(true, MatrixTrust.Recovery.OFF, otherDevices = false)
        open().use {
            connected()
            tap("Log out of Matrix")
            warns(R.string.matrix_log_out_only_device)
            answer(context.getString(R.string.action_cancel))
            assertEquals(listOf("matrix"), added())
        }
        assertFalse("logout" in matrix.calls)
    }

    @Test fun keysThatDidNotGetToTheBackupAreSaidAndCanBeWaitedFor() {
        signedIn()
        matrix.trustNow = MatrixTrust(true, MatrixTrust.Recovery.ON, otherDevices = false)
        matrix.uploads = false
        open().use {
            connected()
            tap("Log out of Matrix")
            warns(R.string.matrix_log_out_not_uploaded)
            matrix.uploads = true
            answer(context.getString(R.string.matrix_log_out_wait))
            warns(R.string.matrix_log_out_recovery_needed)
            answer("Log out")
            eventually { assertEquals(emptyList<String>(), added()) }
        }
    }

    @Test fun theOwnerNeedNotWaitForTheUpload() {
        signedIn()
        matrix.trustNow = MatrixTrust(true, MatrixTrust.Recovery.ON, otherDevices = false)
        matrix.uploadHold = java.util.concurrent.CountDownLatch(1)
        try {
            open().use {
                connected()
                tap("Log out of Matrix")
                shows(context.getString(R.string.matrix_log_out_checking, "Matrix"))
                answer(context.getString(R.string.matrix_log_out_anyway))
                eventually { assertEquals(emptyList<String>(), added()) }
            }
        } finally {
            matrix.uploadHold?.countDown()
        }
    }

    @Test fun aLogOutTheServerDidNotConfirmIsSaid() {
        signedIn()
        matrix.unreachable = 1000
        open().use {
            tap("Log out of Matrix")
            warns(R.string.matrix_log_out_unchecked)
            answer(context.getString(R.string.matrix_log_out_anyway))
            shows(context.getString(R.string.log_out_not_confirmed, "Matrix"))
            eventually { assertEquals(emptyList<String>(), added()) }
        }
    }

    /** The server is there: it is the login that is over, and signing in again keeps the keys. */
    @Test fun aLogOutAfterASoftLogoutSaysToSignInFirst() {
        signedIn()
        open().use {
            connected()
            matrix.listener.signedOut(true)
            // The list is loaded again after this, and a tap on the old one would be lost.
            shows(Halts.banner(MatrixSession.SOFT, "Matrix").toString())
            tap("Log out of Matrix")
            warns(R.string.matrix_log_out_signed_out)
            answer(context.getString(R.string.action_cancel))
        }
    }

    @Test fun aLoginTheServerEndedAsksToSignInAgain() {
        signedIn()
        open().use {
            shows("Matrix is logged in.")
            matrix.listener.signedOut(false)
            tap("Log in to Matrix again")
            eventually { onView(withId(R.id.matrix_server)).check(matches(isDisplayed())) }
        }
    }

    @Test fun aServerOutOfReachOffersReconnect() {
        signedIn()
        matrix.unreachable = 1000
        open().use {
            tap("Reconnect Matrix")
            eventually { assertTrue(matrix.calls.count { it.startsWith("restore") } >= 2) }
        }
    }

    /** Espresso's own scrollTo gives up on this long page, as in SettingsScreenTest. */
    private fun reveal() = object : androidx.test.espresso.ViewAction {
        override fun getConstraints() = androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(View::class.java)
        override fun getDescription() = "scroll into view"
        override fun perform(ui: androidx.test.espresso.UiController, view: View) {
            var top = 0
            var node = view
            while (node.parent !is ScrollView) {
                top += node.top
                node = node.parent as View
            }
            val scroll = node.parent as ScrollView
            scroll.scrollTo(0, maxOf(0, top + node.top - scroll.height / 2))
            ui.loopMainThreadUntilIdle()
        }
    }

    private fun restores() = synchronized(matrix.calls) { matrix.calls.count { it.startsWith("restore") } }

    @Test fun settingsHasTheThreeSwitchesAndTheKeysOneTakesEffectAtOnce() {
        signedIn()
        ActivityScenario.launch(SettingsActivity::class.java).use {
            connected()
            for ((id, on) in listOf(
                R.id.settings_matrix_receipts to true,
                R.id.settings_matrix_typing to false,
                R.id.settings_matrix_only_verified to true,
            )) {
                eventually { onView(withId(id)).perform(reveal()).check(matches(if (on) isChecked() else isNotChecked())) }
            }
            val before = restores()
            onView(withId(R.id.settings_matrix_typing)).perform(reveal(), click())
            onView(withId(R.id.settings_matrix_only_verified)).perform(reveal(), click())
            // The SDK takes that choice only as a client is built.
            eventually { assertTrue(restores() > before) }
        }
        assertTrue(AppSettings(context).matrixTyping)
        assertFalse(AppSettings(context).matrixOnlyVerified)
    }
}
