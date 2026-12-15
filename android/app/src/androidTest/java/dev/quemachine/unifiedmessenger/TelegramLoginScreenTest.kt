package dev.quemachine.unifiedmessenger

import android.app.UiAutomation
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import dev.quemachine.unifiedmessenger.FakeTd.Companion.authState
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

private val goneNow = matches(withEffectiveVisibility(Visibility.GONE))

/** The Telegram login screen, against a scripted TDLib: nothing reaches Telegram. */
class TelegramLoginScreenTest {
    @get:Rule val permission = notifications()

    private val dir = File(context.cacheDir, "telegram-login-screen-test")
    private val key = ByteArray(32) { (it * 3 + 5).toByte() }
    private val opens = AtomicInteger()
    private val sessions = mutableListOf<TelegramSession>()
    private val sources = mutableListOf<TelegramSource>()
    private val fakes = mutableListOf<FakeTd>()

    @Before
    fun clean() {
        dir.deleteRecursively()
    }

    @After
    fun close() {
        sources.forEach { it.close() }
        sessions.forEach { it.close() }
        fakes.forEach { it.close() }
        Engine.reset()
        dir.deleteRecursively()
    }

    private fun fake(script: FakeTd.() -> Unit = { scriptLogin() }): FakeTd = FakeTd(script).also { fakes += it }

    /** A scripted TDLib that is not started yet: its authorization begins once a session listens ([session]). */
    private fun begun(script: FakeTd.() -> Unit = { scriptLogin() }) = fake(script)

    /** The session over [td], which then asks for its parameters as a new TDLib client does. */
    private fun session(td: FakeTd) =
        TelegramSession(dir, key, { opens.incrementAndGet(); td }, 12345, "hash-abc", {}).also {
            sessions += it
            td.beginAuth()
        }

    /**
     * A source over [td], behind the screens. [next] makes the transport of every later session.
     */
    private fun start(td: FakeTd, next: () -> FakeTd = { begun() }): TelegramSource {
        val source = TelegramSource(session(td), context, newSession = { session(next()) }).also { sources += it }
        useFake(FakeEngineApi())
        Engine.extraSources = listOf { emit -> source.also { it.emit = emit } }
        return source
    }

    /** A TDLib that is logged in and can log out. */
    private fun loggedIn(): FakeTd = begun {
        scriptReady()
        on("logOut") {
            update(authState("authorizationStateLoggingOut"))
            update(authState("authorizationStateClosed"))
            FakeTd.ok()
        }
    }

    private fun TelegramSource.readyAfter(td: FakeTd) {
        td.update(authState("authorizationStateReady"))
        eventually { assertEquals(TgAuth.READY, session.auth.auth) }
    }

    private fun field(id: Int, text: String) = onView(withId(id)).perform(replaceText(text))

    private fun showsField(id: Int) = eventually { onView(withId(id)).check(matches(isDisplayed())) }

    private fun hidesField(id: Int) = eventually { onView(withId(id)).check(goneNow) }

    private fun submit() = onView(withId(R.id.tg_submit)).perform(click())

    private fun submitReads(text: String) = eventually { onView(withId(R.id.tg_submit)).check(matches(withText(text))) }

    private fun errorReads(text: String) = eventually { onView(withId(R.id.tg_error)).check(matches(withText(text))) }

    private fun submitEnabled() = eventually { onView(withId(R.id.tg_submit)).check(matches(isEnabled())) }

    private fun finished(scenario: ActivityScenario<*>) =
        eventually { assertEquals(Lifecycle.State.DESTROYED, scenario.state) }

    private fun logOutOfTelegram() {
        showsField(R.id.tg_logout)
        onView(withId(R.id.tg_logout)).perform(click())
        eventually { onView(withText("Log out")).inRoot(isDialog()).perform(click()) }
    }

    /** Types the phone number and then the code, as the owner does. */
    private fun logIn(phone: String = "+48123456789", code: String = "12345") {
        showsField(R.id.tg_phone)
        field(R.id.tg_phone, phone)
        submit()
        showsField(R.id.tg_code)
        field(R.id.tg_code, code)
        submit()
    }

    @Test
    fun phoneThenCodeThenDone() {
        val td = begun()
        start(td)
        launch<TelegramLoginActivity>().use { scenario ->
            shows("Log in to Telegram")
            shows("Unofficial client. Uses the Telegram API.")
            showsField(R.id.tg_phone)
            submitReads("Send code")
            field(R.id.tg_phone, "+48 123-456 789")
            submit()
            showsField(R.id.tg_code)
            hidesField(R.id.tg_phone)
            submitReads("Check code")
            assertEquals(listOf("+48123456789"), td.requests("setAuthenticationPhoneNumber").map { it.getString("phone_number") })
            field(R.id.tg_code, "12345")
            submit()
            finished(scenario)
            assertEquals(listOf("12345"), td.requests("checkAuthenticationCode").map { it.getString("code") })
        }
    }

    @Test
    fun passwordStepAppears() {
        val td = begun { scriptLogin(password = "secret") }
        start(td)
        launch<TelegramLoginActivity>().use { scenario ->
            logIn()
            showsField(R.id.tg_password)
            hidesField(R.id.tg_code)
            submitReads("Check password")
            shows("Password hint: your pet")
            field(R.id.tg_password, "wrong")
            submit()
            errorReads("That password is not right")
            showsField(R.id.tg_password)
            field(R.id.tg_password, "secret")
            submitEnabled()
            submit()
            finished(scenario)
            assertEquals(listOf("wrong", "secret"), td.requests("checkAuthenticationPassword").map { it.getString("password") })
        }
    }

    @Test
    fun errorIsShownAndKept() {
        val td = begun()
        start(td)
        launch<TelegramLoginActivity>().use { scenario ->
            logIn(code = "00000")
            errorReads("That code is not right")
            showsField(R.id.tg_code)
            hidesField(R.id.tg_phone)
            // The error stays while the screen is rebuilt: nothing clears it by itself.
            scenario.recreate()
            showsField(R.id.tg_code)
            errorReads("That code is not right")
            eventually { onView(withId(R.id.tg_error)).check(matches(isDisplayed())) }
            // Another try asks again, and the right code finishes.
            field(R.id.tg_code, "12345")
            submitEnabled()
            submit()
            finished(scenario)
            assertEquals(2, td.requests("checkAuthenticationCode").size)
        }
    }

    @Test
    fun doubleTapSendsOnce() {
        var answer: ((JSONObject) -> Unit)? = null
        val td = begun {
            scriptLogin()
            // The request stays open: nothing changes until the test lets it go.
            onAsync("setAuthenticationPhoneNumber") { _, reply -> answer = reply }
        }
        start(td)
        launch<TelegramLoginActivity>().use {
            showsField(R.id.tg_phone)
            field(R.id.tg_phone, "+48123456789")
            onView(withId(R.id.tg_submit)).perform(click(), click(), click())
            eventually { assertEquals(1, td.requests("setAuthenticationPhoneNumber").size) }
            onView(withId(R.id.tg_submit)).check(matches(not(isEnabled())))
            onView(withId(R.id.tg_submit)).perform(click())
            SystemClock.sleep(400)
            assertEquals(1, td.requests("setAuthenticationPhoneNumber").size)

            // The state changing lets the next step go ahead.
            td.update(authState("authorizationStateWaitCode"))
            answer?.invoke(FakeTd.ok())
            showsField(R.id.tg_code)
            field(R.id.tg_code, "12345")
            submitEnabled()
        }
    }

    @Test
    fun anErrorLetsTheNextTapThrough() {
        // A refusal frees the button again; the same thing sent again is one more request, one per tap.
        val td = begun()
        start(td)
        launch<TelegramLoginActivity>().use {
            logIn(code = "00000")
            errorReads("That code is not right")
            submitEnabled()
            submit()
            eventually { assertEquals(2, td.requests("checkAuthenticationCode").size) }
            errorReads("That code is not right")
            submitEnabled()
            SystemClock.sleep(300)
            assertEquals(2, td.requests("checkAuthenticationCode").size)
        }
    }

    @Test
    fun anUnusableNumberIsSaidOnTheScreenAndSendsNothing() {
        val td = begun()
        start(td)
        launch<TelegramLoginActivity>().use {
            showsField(R.id.tg_phone)
            field(R.id.tg_phone, "abc")
            submit()
            errorReads("Enter the number with the country code")
            submitEnabled()
            field(R.id.tg_phone, "abd")
            submit()
            errorReads("Enter the number with the country code")
            submitEnabled()
            assertTrue(td.requests("setAuthenticationPhoneNumber").isEmpty())
        }
    }

    @Test
    fun unsupportedShowsTheHint() {
        val td = begun()
        start(td)
        launch<TelegramLoginActivity>().use {
            showsField(R.id.tg_phone)
            td.update(authState("authorizationStateWaitEmailAddress"))
            shows("Sign up or confirm in the official Telegram app first")
            hidesField(R.id.tg_phone)
            onView(withId(R.id.tg_submit)).check(goneNow)
        }
    }

    @Test
    fun unconfiguredShowsWhy() {
        assertFalse("the test build has no api_id", Telegram.configured)
        useFake(FakeEngineApi())
        launch<TelegramLoginActivity>().use {
            shows("Log in to Telegram")
            shows("Telegram needs an api_id and api_hash in local.properties. See scripts/build-tdlib.sh.")
            onView(withId(R.id.tg_phone)).check(goneNow)
            onView(withId(R.id.tg_submit)).check(goneNow)
        }
    }

    @Test
    fun turningTheScreenKeepsTheStep() {
        val td = begun()
        start(td)
        launch<TelegramLoginActivity>().use { scenario ->
            showsField(R.id.tg_phone)
            field(R.id.tg_phone, "+48123456789")
            submit()
            showsField(R.id.tg_code)
            scenario.recreate()
            showsField(R.id.tg_code)
            hidesField(R.id.tg_phone)
            submitReads("Check code")
            assertEquals("the phone is not asked again", 1, td.requests("setAuthenticationPhoneNumber").size)
        }
    }

    @Test
    fun turningTheDeviceKeepsTheScreenItself() {
        val td = begun()
        start(td)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        launch<TelegramLoginActivity>().use { scenario ->
            showsField(R.id.tg_phone)
            field(R.id.tg_phone, "+48123456789")
            submit()
            showsField(R.id.tg_code)
            lateinit var before: TelegramLoginActivity
            scenario.onActivity { before = it }
            try {
                automation.setRotation(UiAutomation.ROTATION_FREEZE_90)
                SystemClock.sleep(1500)
                showsField(R.id.tg_code)
                hidesField(R.id.tg_phone)
                scenario.onActivity { assertSame("the screen was not rebuilt", before, it) }
            } finally {
                automation.setRotation(UiAutomation.ROTATION_FREEZE_0)
                automation.setRotation(UiAutomation.ROTATION_UNFREEZE)
            }
            assertEquals(1, td.requests("setAuthenticationPhoneNumber").size)
        }
    }

    @Test
    fun logoutAsksFirst() {
        val td = loggedIn()
        val source = start(td)
        source.readyAfter(td)
        launch<TelegramLoginActivity>().use { scenario ->
            // Already logged in: the screen stays and offers the logout.
            showsField(R.id.tg_logout)
            onView(withId(R.id.tg_logout)).check(matches(withText("Log out of Telegram")))
            onView(withId(R.id.tg_logout)).perform(click())
            eventually { onView(withText("Log out of Telegram?")).inRoot(isDialog()).check(matches(isDisplayed())) }
            assertTrue(td.requests("logOut").isEmpty())
            onView(withText("Cancel")).inRoot(isDialog()).perform(click())
            SystemClock.sleep(300)
            assertTrue("cancel logs nothing out", td.requests("logOut").isEmpty())
            assertEquals(Lifecycle.State.RESUMED, scenario.state)

            logOutOfTelegram()
            eventually { assertEquals(1, td.requests("logOut").size) }
            // Logged out by the owner: nothing went wrong, and it can be done again.
            submitReads("Log in again")
            assertEquals("", source.state().stopped)
        }
    }

    @Test
    fun logInAgainAfterOwnLogoutStartsAFreshSession() {
        val td = loggedIn()
        val source = start(td)
        source.readyAfter(td)
        val first = source.session
        launch<TelegramLoginActivity>().use { scenario ->
            logOutOfTelegram()
            submitReads("Log in again")
            assertEquals("no new session before the owner asks", 1, opens.get())
            submit()
            showsField(R.id.tg_phone)
            assertEquals(2, opens.get())
            assertNotSame(first, source.session)
            assertTrue(first.isClosed)
            logIn()
            finished(scenario)
            assertEquals(TgAuth.READY, source.session.auth.auth)
        }
    }

    @Test
    fun anEndedSessionIsReplacedWhenTheScreenIsShown() {
        val td = begun { scriptReady() }
        val source = start(td)
        source.readyAfter(td)
        td.update(authState("authorizationStateLoggingOut"))
        td.update(authState("authorizationStateClosed"))
        eventually { assertEquals(TgAuth.ENDED, source.session.auth.auth) }
        val first = source.session
        assertEquals(1, opens.get())
        launch<TelegramLoginActivity>().use { scenario ->
            showsField(R.id.tg_phone)
            assertEquals("the login started over with a fresh client", 2, opens.get())
            assertNotSame(first, source.session)
            assertTrue(first.isClosed)
            eventually { onView(withId(R.id.tg_status)).check(matches(withText(containsString("Telegram stopped: Telegram ended the session.")))) }
            logIn()
            finished(scenario)
            assertEquals(TgAuth.READY, source.session.auth.auth)
        }
    }

    @Test
    fun loginButtonOnlyWhenLoggedOut() {
        val td = begun()
        start(td)
        launch<ChatListActivity>().use {
            eventually { onView(withId(R.id.log_in_telegram)).check(matches(isDisplayed())) }
            onView(withId(R.id.log_in_telegram)).check(matches(withText("Log in to Telegram")))
            onView(withId(R.id.log_in_telegram)).perform(click())
            logIn()
            // The login screen is done; the chat list is shown again, without the button.
            eventually { onView(withId(R.id.new_chat)).check(matches(isDisplayed())) }
            eventually { onView(withId(R.id.log_in_telegram)).check(goneNow) }
        }
    }

    @Test
    fun loginButtonSaysWhyTelegramStopped() {
        dir.mkdirs()
        File(dir, "ended").writeText("Telegram ended the session")
        val td = begun()
        start(td)
        launch<ChatListActivity>().use {
            eventually {
                onView(withId(R.id.log_in_telegram))
                    .check(matches(withText("Telegram stopped: Telegram ended the session. Log in again")))
            }
            onView(withId(R.id.log_in_telegram)).check(matches(isDisplayed()))
        }
    }

    @Test
    fun noTelegramNoButton() {
        useFake(FakeEngineApi())
        launch<ChatListActivity>().use {
            eventually { onView(withId(R.id.new_chat)).check(matches(isDisplayed())) }
            SystemClock.sleep(300)
            onView(withId(R.id.log_in_telegram)).check(goneNow)
        }
    }
}
