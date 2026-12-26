package dev.polymatheiia.pigeon

import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.webkit.CookieManager
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import org.hamcrest.Matchers.not
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Logging in to Instagram against fakes only: its web page is served by this device and nothing reaches Meta.
 */
class InstagramLoginTest {
    @get:Rule val permission = notifications()

    private val messenger = FakeEngineApi()
    private val instagram = FakeEngineApi().apply {
        isLoggedIn = false
        hasHistory = false
    }

    @Before
    fun fresh() {
        wipeAccounts(NetworkKind.INSTAGRAM)
        LoginActivity.allowSender = ::isAdb
    }

    @After
    fun clean() {
        LoginActivity.allowSender = ::isAdb
        Engine.reset()
        wipeAccounts(NetworkKind.INSTAGRAM)
    }

    private fun cookieStep(url: String, done: String = "") = JSONObject()
        .put("type", "cookies").put("id", "cookies").put("instructions", "")
        .put("url", url).put("userAgent", "Agent/1.0").put("waitForURLPattern", done)
        .put(
            "cookies",
            JSONArray().apply {
                for (name in listOf("sessionid", "csrftoken", "ds_user_id")) {
                    put(JSONObject().put("id", name).put("name", name).put("domain", "127.0.0.1").put("required", true))
                }
            },
        )
        .put("fields", JSONArray())
        .toString()

    private val complete = JSONObject()
        .put("type", "complete").put("id", "complete").put("instructions", "").put("url", "").put("userAgent", "")
        .put("waitForURLPattern", "").put("cookies", JSONArray()).put("fields", JSONArray())
        .toString()

    private val cookies = """{"sessionid":"secret","csrftoken":"c","ds_user_id":"1"}"""

    private fun login(): ActivityScenario<LoginActivity> =
        ActivityScenario.launch(LoginActivity.intent(context, "instagram"))

    private fun hidden(id: Int) = eventually { onView(withId(id)).check(matches(not(isDisplayed()))) }

    private fun tap(text: String) = eventually { onView(withText(text)).perform(click()) }

    private fun shownCode(): String {
        var code = ""
        eventually {
            onView(withId(R.id.login_code)).check { view, missing ->
                if (missing != null) throw missing
                code = (view as TextView).text.toString()
            }
        }
        return code
    }

    /** Lets this process send in adb's place. */
    private fun sendingFromHere(test: () -> Unit) {
        LoginActivity.allowSender = { it == Process.myUid() }
        test()
    }

    @Test
    fun cookieStepOffersTheTwoWays() {
        LocalServer().use { server ->
            instagram.loginSteps.add { cookieStep(server.url("/")) }
            useInstagram(messenger, instagram)
            login().use {
                shows("From a computer")
                shows("In this app")
                SystemClock.sleep(1000)
                // Nothing is loaded, and nothing sent, before a choice.
                assertEquals(emptyList<Any>(), server.requests.toList())
                assertEquals(emptyList<String>(), instagram.loginAnswers.toList())
                assertEquals("instagram", instagram.loginFlow)
                assertEquals(0, messenger.loginsStarted)
            }
        }
    }

    @Test
    fun computerCodeNamesTheInstagramSite() {
        instagram.loginSteps.add { cookieStep("http://127.0.0.1:9/") }
        useInstagram(messenger, instagram)
        login().use {
            tap("From a computer")
            shows("On the computer, run scripts/send-login.py --site instagram and type this code:")
            assertTrue(Regex("[0-9]{6}").matches(shownCode()))
        }
    }

    @Test
    fun messengerCodeStillNamesTheScriptAlone() {
        messenger.isLoggedIn = false
        messenger.loginSteps.add { cookieStep("http://127.0.0.1:9/") }
        useInstagram(messenger, instagram)
        launch<LoginActivity>().use {
            tap("From a computer")
            shows("On the computer, run scripts/send-login.py and type this code:")
        }
    }

    @Test
    fun cookiesFromTheComputerGoToInstagramsEngineOnly() = sendingFromHere {
        instagram.loginSteps.addAll(listOf({ cookieStep("http://127.0.0.1:9/") }, { complete }))
        useInstagram(messenger, instagram)
        login().use { screen ->
            tap("From a computer")
            assertEquals("ok\n", sendLogin(shownCode(), cookies))
            eventually { assertEquals(Lifecycle.State.DESTROYED, screen.state) }

            assertEquals("secret", JSONObject(instagram.loginAnswers[0]).getString("sessionid"))
            assertEquals("Agent/1.0", instagram.loginAgent)
            assertEquals(0, messenger.loginsStarted)
            assertEquals(emptyList<String>(), messenger.loginAnswers.toList())
            assertEquals("", messenger.loginFlow)
        }
    }

    @Test
    fun completeClosesAndAccountIsLoggedIn() = sendingFromHere {
        instagram.loginSteps.addAll(
            listOf({ cookieStep("http://127.0.0.1:9/") }, { complete.also { instagram.isLoggedIn = true } }),
        )
        useInstagram(messenger, instagram)
        login().use { screen ->
            tap("From a computer")
            sendLogin(shownCode(), cookies)
            eventually { assertEquals(Lifecycle.State.DESTROYED, screen.state) }
        }
        assertTrue(instagram.loggedIn())
        assertNull(LoginProgress.pendingStepFor("instagram"))
    }

    @Test
    fun refusedLoginShowsTheEngineMessageAndAsksNothingMore() = sendingFromHere {
        val message = "Instagram wants a security check. Nothing more is sent."
        instagram.loginSteps.addAll(
            listOf(
                { cookieStep("http://127.0.0.1:9/") },
                { instagram.haltedCode = "checkpoint"; error(message) },
            ),
        )
        useInstagram(messenger, instagram)
        login().use {
            tap("From a computer")
            sendLogin(shownCode(), cookies)
            shows(message)
            shows(Halts.banner("checkpoint", "Instagram").toString())
            SystemClock.sleep(2000)
            assertEquals(1, instagram.loginAnswers.size)
            assertEquals(1, instagram.loginsStarted)
        }
    }

    @Test
    fun badMessageFromTheComputerAsksAgainWithoutReachingTheEngine() = sendingFromHere {
        instagram.loginSteps.add { cookieStep("http://127.0.0.1:9/") }
        useInstagram(messenger, instagram)
        login().use {
            tap("From a computer")
            sendLogin(shownCode(), "not json")
            shows("The computer's message was not understood.")
            assertEquals(emptyList<String>(), instagram.loginAnswers.toList())
        }
    }

    @Test
    fun leavingKeepsNoCookiesInTheWebView() {
        val cookieHeaders = listOf("sessionid=secret", "csrftoken=c", "ds_user_id=1").map { "Set-Cookie: $it" }
        LocalServer(headersFor = { if (it == "/") cookieHeaders else emptyList() }).use { server ->
            var cookieAtSubmit: String? = "not submitted"
            instagram.loginSteps.addAll(
                listOf(
                    { cookieStep(server.url("/")) },
                    {
                        cookieAtSubmit = CookieManager.getInstance().getCookie("http://127.0.0.1/")
                        complete
                    },
                ),
            )
            useInstagram(messenger, instagram)
            login().use { screen ->
                tap("In this app")
                eventually { assertEquals(Lifecycle.State.DESTROYED, screen.state) }
                assertEquals("secret", JSONObject(instagram.loginAnswers[0]).getString("sessionid"))
                // The web page is gone before the engine gets the cookies.
                assertNull(cookieAtSubmit)
                eventually { assertNull(CookieManager.getInstance().getCookie("http://127.0.0.1/")) }
            }
            assertEquals(0, messenger.loginsStarted)
        }
    }

    @Test
    fun blockedHostsInDebug() {
        for (url in listOf(
            "https://www.instagram.com/", "https://instagram.com/accounts/login/", "http://WWW.Instagram.com/",
            "https://scontent.cdninstagram.com/a.jpg", "https://static.xx.fbcdn.net/a.js", "https://www.instagram.com./",
        )) {
            assertTrue(url, LoginWeb.blocked(url))
        }
        // Messenger's stay blocked.
        assertTrue(LoginWeb.blocked("https://www.facebook.com/"))
        for (url in listOf("http://127.0.0.1:8000/", "https://notinstagram.com/", "https://instagram.com.example.test/")) {
            assertFalse(url, LoginWeb.blocked(url))
        }
    }

    @Test
    fun addInstagramShownUntilAdded() {
        useInstagram(messenger)
        launch<AccountsActivity>().use {
            shows("Add an Instagram account")
            onView(withText("Log in to Instagram")).check(doesNotExist())
            assertFalse(Accounts.isAdded(context, "instagram"))
        }
    }

    @Test
    fun addInstagramAddsTheAccountAndOpensItsLogin() {
        Engine.reset()
        Engine.open = { _, listener -> messenger.also { it.listener = listener } }
        Engine.factories[NetworkKind.INSTAGRAM] = { _, _ ->
            { emit ->
                instagram.listener = engineListener(emit)
                instagram.network = "instagram"
                instagramSource(instagram)
            }
        }
        instagram.loginSteps.add { cookieStep("http://127.0.0.1:9/") }
        launch<AccountsActivity>().use {
            tap("Add an Instagram account")
            shows("From a computer")
            assertTrue(Accounts.isAdded(context, "instagram"))
            assertEquals("instagram", instagram.loginFlow)
        }
    }

    @Test
    fun loginButtonShownWhenNotLoggedIn() {
        useInstagram(messenger, instagram)
        launch<AccountsActivity>().use {
            shows("Log in to Instagram")
            instagram.isLoggedIn = true
        }
        launch<AccountsActivity>().use {
            shows("Instagram is logged in.")
            onView(withText("Log in to Instagram")).check(doesNotExist())
        }
    }

    @Test
    fun loginButtonOpensInstagramsLogin() {
        instagram.loginSteps.add { cookieStep("http://127.0.0.1:9/") }
        useInstagram(messenger, instagram)
        launch<AccountsActivity>().use {
            tap("Log in to Instagram")
            shows("From a computer")
            assertEquals("instagram", instagram.loginFlow)
            assertEquals(0, messenger.loginsStarted)
        }
    }

    @Test
    fun anUnfinishedLoginOffersToContinue() {
        useInstagram(messenger, instagram)
        val step = Step("user_input", "", "", "", "", emptyList(), emptyList())
        LoginProgress.pendingStepFor("instagram", step)
        launch<AccountsActivity>().use {
            shows("Continue login to Instagram")
        }
    }

    @Test
    fun aSuspendedInstagramOffersNoLogin() {
        instagram.haltedCode = "suspended"
        useInstagram(messenger, instagram)
        launch<AccountsActivity>().use {
            shows(Halts.banner("suspended", "Instagram").toString())
            onView(withText(org.hamcrest.Matchers.startsWith("Log in to Instagram"))).check(doesNotExist())
        }
    }

    @Test
    fun aLoggedOutInstagramOffersALoginThatEndsTheStop() {
        instagram.haltedCode = "logged-out"
        instagram.isLoggedIn = true
        instagram.loginSteps.add { cookieStep("http://127.0.0.1:9/") }
        useInstagram(messenger, instagram)
        launch<AccountsActivity>().use {
            tap("Log in to Instagram again")
            shows("From a computer")
            assertEquals(listOf(CHECKED_ACCOUNT), instagram.loginConfirmations.toList())
            assertEquals("instagram", instagram.loginFlow)
            assertEquals(0, messenger.loginsStarted)
        }
    }

    @Test
    fun intentCarriesTheNetwork() {
        val intent: Intent = LoginActivity.intent(context, "instagram")
        assertEquals("instagram", intent.getStringExtra("network"))
    }
}

/** An account added while a screen is shown is told that the app is in the foreground, as the ones that opened at start are. */
class AddedSourceForegroundTest {
    private val messenger = FakeEngineApi().apply { addChat("c1", "Bob Example") }
    private val seen = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())

    private fun watching(source: Source): Source = object : Source by source {
        override fun foreground(on: Boolean) { seen += source.network to on }
    }

    @org.junit.Before fun start() { wipeAccounts(NetworkKind.INSTAGRAM); useInstagram(messenger) }
    @org.junit.After fun stop() { wipeAccounts(NetworkKind.INSTAGRAM); Engine.reset() }

    @Test
    fun anInstagramAccountAddedOnAShownScreenIsToldItIsInTheForeground() {
        val instagram = FakeEngineApi()
        Engine.factories[NetworkKind.INSTAGRAM] = { _, _ ->
            { emit ->
                instagram.listener = engineListener(emit)
                instagram.network = "instagram"
                watching(instagramSource(instagram))
            }
        }
        val listener: (SourceEvent) -> Unit = {}
        Engine.listen(listener)
        try {
            Engine.addInstagram(context)
            assertTrue(seen.toString(), "instagram" to true in seen)
        } finally {
            Engine.unlisten(listener)
        }
    }

    @Test
    fun aWhatsAppAccountAddedOnAShownScreenIsToldToo() {
        val whatsapp = FakeEngineApi()
        Engine.factories[NetworkKind.WHATSAPP] = { _, slot ->
            { emit ->
                whatsapp.listener = engineListener(emit)
                whatsapp.network = slot
                watching(whatsAppSource(slot, whatsapp))
            }
        }
        val listener: (SourceEvent) -> Unit = {}
        Engine.listen(listener)
        try {
            Engine.addWhatsApp(context, "whatsapp1")
            assertTrue(seen.toString(), "whatsapp1" to true in seen)
        } finally {
            Engine.unlisten(listener)
            wipeAccounts(NetworkKind.WHATSAPP)
        }
    }
}
