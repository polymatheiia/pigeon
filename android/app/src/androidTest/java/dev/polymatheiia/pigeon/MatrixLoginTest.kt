package dev.polymatheiia.pigeon

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withSubstring
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MatrixLoginTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fake = FakeMatrix()
    private val slot = "matrix"

    @Before fun fakeClient() = MatrixAccounts.useForTests { _, _, _ -> fake }

    @After fun clean() {
        runCatching { MatrixAccounts.session(context, slot).logOut() }
        MatrixAccounts.useForTests(null)
    }

    /** The screens ask on a thread of their own: a check is tried until it passes. */
    private fun eventually(check: () -> Unit) {
        val until = System.currentTimeMillis() + 5000
        while (true) {
            try {
                return check()
            } catch (e: Throwable) {
                if (System.currentTimeMillis() > until) throw e
                Thread.sleep(50)
            }
        }
    }

    private fun tap(id: Int) = eventually { onView(withId(id)).perform(scrollTo(), click()) }
    private fun type(id: Int, text: String) = eventually { onView(withId(id)).perform(scrollTo(), replaceText(text), closeSoftKeyboard()) }
    private fun says(text: String) = eventually { onView(withSubstring(text)).check(matches(androidx.test.espresso.matcher.ViewMatchers.isEnabled())) }

    @Test fun aServerWithoutSlidingSyncIsRefusedInWords() {
        fake.server = fake.server.copy(slidingSync = false)
        ActivityScenario.launch<MatrixLoginActivity>(MatrixLoginActivity.intent(context, slot)).use {
            says("homeserver")
            type(R.id.matrix_server, "old.example")
            tap(R.id.matrix_continue)
            says(context.getString(R.string.matrix_no_sliding_sync))
            onView(withId(R.id.matrix_password)).check(doesNotExist())
        }
    }

    /** The SDK does not follow Android's rule against plain HTTP, so the app keeps it. */
    @Test fun aServerReachedWithoutEncryptionIsRefused() {
        fake.server = fake.server.copy(url = "http://server")
        ActivityScenario.launch<MatrixLoginActivity>(MatrixLoginActivity.intent(context, slot)).use {
            type(R.id.matrix_server, "http://server")
            tap(R.id.matrix_continue)
            says(context.getString(R.string.matrix_not_https))
            onView(withId(R.id.matrix_password)).check(doesNotExist())
        }
        // Nor may the server move a login there afterwards.
        fake.login = fake.login.copy(homeserver = "http://elsewhere")
        val session = MatrixAccounts.session(context, slot)
        val made = session.begin("https://server")
        assertThrows(IllegalStateException::class.java) { session.finish(made) }
        assertFalse(session.kept)
    }

    @Test fun passwordSignInGoesOnToVerification() {
        ActivityScenario.launch<MatrixLoginActivity>(MatrixLoginActivity.intent(context, slot)).use {
            type(R.id.matrix_server, "server")
            tap(R.id.matrix_continue)
            type(R.id.matrix_user, "me")
            type(R.id.matrix_password, "secret")
            tap(R.id.matrix_sign_in)
            says(context.getString(R.string.matrix_unverified))
            tap(R.id.matrix_backup)
            eventually { onView(withId(R.id.matrix_new_key)).check(matches(withText("EsT0 abcd"))) }
        }
        check("login me" in fake.calls && "start" in fake.calls)
    }

    @Test fun withoutAnAccountAServerWithoutItsOwnPageSendsToElement() {
        ActivityScenario.launch<MatrixLoginActivity>(MatrixLoginActivity.intent(context, slot)).use {
            says(context.getString(R.string.matrix_no_account))
            type(R.id.matrix_server, "server")
            tap(R.id.matrix_create)
            says(context.getString(R.string.matrix_create_in_element))
        }
    }

    @Test fun afterASoftLogoutTheSameServerAsksForThePasswordOnly() {
        val session = MatrixAccounts.session(context, slot)
        session.finish(session.begin("http://server"))
        fake.listener.signedOut(true)
        ActivityScenario.launch<MatrixLoginActivity>(MatrixLoginActivity.intent(context, slot)).use {
            says(context.getString(R.string.matrix_sign_in_again, "@me:test"))
            onView(withId(R.id.matrix_server)).check(doesNotExist())
            tap(R.id.matrix_continue)
            eventually { onView(withId(R.id.matrix_user)).check(matches(withText("@me:test"))) }
            type(R.id.matrix_user, "other")
            type(R.id.matrix_password, "secret")
            tap(R.id.matrix_sign_in)
            says(context.getString(R.string.matrix_other_user, "@me:test"))
            check(fake.calls.none { call -> call.startsWith("login") }) { "${fake.calls}" }
        }
    }

    /** Another app can send an address of the redirect's kind at any time: the real answer must still be taken. */
    @Test fun aStrangersAnswerDoesNotEndAWaitingSignIn() {
        fake.server = fake.server.copy(oauth = true)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val web = android.content.IntentFilter(Intent.ACTION_VIEW).apply { addDataScheme("https") }
        web.addCategory(Intent.CATEGORY_BROWSABLE)
        // No browser is opened.
        val browser = instrumentation.addMonitor(web, android.app.Instrumentation.ActivityResult(0, null), true)
        try {
            ActivityScenario.launch<MatrixLoginActivity>(MatrixLoginActivity.intent(context, slot)).use {
                type(R.id.matrix_server, "server")
                tap(R.id.matrix_continue)
                tap(R.id.matrix_oauth)
                eventually { check(browser.hits == 1) }
                val redirect = { query: String ->
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(MatrixOAuth.REDIRECT_URI + query))
                            .setPackage(context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
                redirect("?code=evil&state=1")
                redirect("?error=access_denied")
                Thread.sleep(700)
                instrumentation.waitForIdleSync()
                check(fake.calls.none { call -> call.startsWith("oauthFinish") }) { "${fake.calls}" }
                redirect("?code=1&state=2")
                eventually { check("oauthFinish ${MatrixOAuth.REDIRECT_URI}?code=1&state=2" in fake.calls) { "${fake.calls}" } }
            }
        } finally {
            instrumentation.removeMonitor(browser)
        }
    }

    @Test fun emojiAreShownAndConfirmed() {
        val session = MatrixAccounts.session(context, slot)
        session.finish(session.begin("http://server"))
        fake.trustNow = MatrixTrust(false, MatrixTrust.Recovery.ON, otherDevices = true)
        ActivityScenario.launch<MatrixVerifyActivity>(MatrixVerifyActivity.intent(context, slot)).use {
            tap(R.id.matrix_verify_other)
            eventually { check("requestVerification" in fake.calls) }
            fake.listener.verification(MatrixVerification.Accepted)
            eventually { check("startEmoji" in fake.calls) }
            fake.listener.verification(MatrixVerification.Emojis(listOf("A" to "Dog", "B" to "Cat")))
            eventually { onView(withId(R.id.matrix_emojis)).check(matches(withSubstring("Dog"))) }
            tap(R.id.matrix_match)
            eventually { check("confirmEmoji" in fake.calls) }
        }
    }

    /** The key is shown once: nothing may take its screen away before the owner says they have it. */
    @Test fun theNewRecoveryKeyStaysUntilItIsAcknowledged() {
        val session = MatrixAccounts.session(context, slot)
        session.finish(session.begin("http://server"))
        val made = java.util.concurrent.CountDownLatch(1)
        fake.recoveryHold = made
        ActivityScenario.launch<MatrixVerifyActivity>(MatrixVerifyActivity.intent(context, slot)).use {
            tap(R.id.matrix_backup)
            eventually { check("enableRecovery" in fake.calls) }
            // Leaving now would lose the key, and a second tap would make another one.
            onView(withId(R.id.matrix_done)).check(doesNotExist())
            onView(withId(R.id.matrix_backup)).check(doesNotExist())
            androidx.test.espresso.Espresso.pressBackUnconditionally()
            oldBack(it)
            made.countDown()
            val key = { onView(withId(R.id.matrix_new_key)).check(matches(withText("EsT0 abcd"))) }
            eventually { key() }
            androidx.test.espresso.Espresso.pressBackUnconditionally()
            oldBack(it)
            fake.listener.verification(MatrixVerification.Done)
            fake.listener.verification(MatrixVerification.Cancelled)
            Thread.sleep(700)
            key()
            tap(R.id.matrix_done)
            eventually { onView(withId(R.id.matrix_new_key)).check(doesNotExist()) }
        }
    }

    /** What Back is before Android 16. */
    @Suppress("DEPRECATION")
    private fun oldBack(scenario: ActivityScenario<MatrixVerifyActivity>) {
        scenario.onActivity { it.onBackPressed() }
    }

    @Test fun aRecoveryKeyThatCouldNotBeMadeCanBeAskedForAgain() {
        val session = MatrixAccounts.session(context, slot)
        session.finish(session.begin("http://server"))
        ActivityScenario.launch<MatrixVerifyActivity>(MatrixVerifyActivity.intent(context, slot)).use {
            eventually { onView(withId(R.id.matrix_backup)).check(matches(withText(R.string.matrix_turn_on_backup))) }
            fake.fails = "no room for keys"
            tap(R.id.matrix_backup)
            says("no room for keys")
            fake.fails = null
            tap(R.id.matrix_backup)
            eventually { onView(withId(R.id.matrix_new_key)).check(matches(withText("EsT0 abcd"))) }
        }
    }

    /** Not known yet is not "off": the owner is not to think their keys are saved nowhere. */
    @Test fun aBackupWhoseStateIsNotKnownIsNotSaidToBeOff() {
        val session = MatrixAccounts.session(context, slot)
        session.finish(session.begin("http://server"))
        fake.trustNow = MatrixTrust(true, MatrixTrust.Recovery.UNKNOWN, otherDevices = false)
        ActivityScenario.launch<MatrixVerifyActivity>(MatrixVerifyActivity.intent(context, slot)).use {
            says(context.getString(R.string.matrix_backup_unknown))
            onView(withText(R.string.matrix_backup_off)).check(doesNotExist())
        }
    }

    private val answer = Uri.parse(MatrixOAuth.REDIRECT_URI + "?code=1&state=2")

    /** The process ended while the browser was open: what waited for its answer is gone. */
    @Test fun anAnswerNothingWaitsForSaysToStartAgain() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = instrumentation.addMonitor(MatrixLoginActivity::class.java.name, null, false)
        context.startActivity(Intent(Intent.ACTION_VIEW, answer).setPackage(context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val screen = instrumentation.waitForMonitorWithTimeout(monitor, 5000)
        try {
            says("Start the sign-in again")
        } finally {
            screen?.finish()
            instrumentation.removeMonitor(monitor)
        }
        // And with the slot still known, as when Android brings the screen back.
        ActivityScenario.launch<MatrixLoginActivity>(MatrixLoginActivity.intent(context, slot).setData(answer)).use {
            says("Start the sign-in again")
        }
    }
}
