package dev.quemachine.unifiedmessenger

import android.webkit.CookieManager
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import dev.quemachine.unifiedmessenger.mobile.Mobile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LoginWebTest {
    @get:Rule val permission = notifications()

    private fun onMain(work: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(work)

    private val step = Step(
        "cookies", "Sign in", "https://www.example.test/", "Agent/1.0",
        "^https://www\\.example\\.test/(?:t/[0-9]+)?$",
        listOf(Cookie("c_user", "c_user", "example.test", true), Cookie("xs", "xs", "example.test", true)),
        emptyList(),
    )

    @Test
    fun takesCookiesOnlyFromAMatchingAddressWithAllOfThem() {
        val jar = mutableMapOf("https://example.test" to "datr=1; c_user=42")
        fun read(url: String) = LoginWeb.cookies(step, url) { jar[it] }

        assertNull(read("https://www.example.test/"))
        jar["https://example.test"] = "datr=1; c_user=42; xs=a=b"
        assertNull(read("https://www.example.test/checkpoint/"))
        assertNull(read("https://evil.test/?u=https://www.example.test/"))
        assertEquals(mapOf("c_user" to "42", "xs" to "a=b"), read("https://www.example.test/t/7"))
    }

    @Test
    fun wipeRemovesTheCookies() {
        onMain { CookieManager.getInstance().setCookie("https://example.test", "xs=secret; Max-Age=600") }
        eventually { assertEquals("xs=secret", CookieManager.getInstance().getCookie("https://example.test")) }
        onMain { LoginWeb.wipe(null) }
        eventually { assertNull(CookieManager.getInstance().getCookie("https://example.test")) }
    }

    @Test
    fun debugBuildsKeepTheWebLoginOffMeta() {
        for (url in listOf(
            "https://www.facebook.com/", "https://facebook.com/x", "http://WWW.Messenger.com/",
            "https://static.xx.fbcdn.net/a.js", "https://www.facebook.com./",
        )) {
            assertTrue(url, LoginWeb.blocked(url))
        }
        for (url in listOf("http://127.0.0.1:8000/", "https://notfacebook.com/", "https://facebook.com.example.test/")) {
            assertFalse(url, LoginWeb.blocked(url))
        }
    }

    /** The whole cookie step, against a page served by this device. */
    @Test
    fun loadsTheStepAndHandsOverTheCookiesOnce() {
        useFake(FakeEngineApi())
        LocalServer(listOf("Set-Cookie: c_user=42", "Set-Cookie: xs=abc")).use { server ->
            val local = step.copy(
                url = server.url("/"),
                waitForURLPattern = "^http://127\\.0\\.0\\.1:[0-9]+/$",
                cookies = listOf(Cookie("c_user", "c_user", "127.0.0.1", true), Cookie("xs", "xs", "127.0.0.1", true)),
            )
            val got = java.util.concurrent.CopyOnWriteArrayList<Map<String, String>>()
            launch<LogActivity>().use { scenario ->
                scenario.onActivity { activity ->
                    val web = WebView(activity)
                    activity.setContentView(web)
                    LoginWeb.start(web, local, Mobile.clientHints()) { got.add(it) }
                }
                eventually { assertEquals(listOf(mapOf("c_user" to "42", "xs" to "abc")), got.toList()) }
                assertEquals("Agent/1.0", server.requests.first()["user-agent"])
                android.os.SystemClock.sleep(300)
                assertEquals(1, got.size)
                onMain { LoginWeb.wipe(null) }
            }
        }
    }

    /** The guard on a real web view. Network loads are off as well, in case it fails. */
    @Test
    fun debugBuildsAnswerForMetaThemselves() {
        useFake(FakeEngineApi())
        launch<LogActivity>().use { scenario ->
            lateinit var web: WebView
            scenario.onActivity { activity ->
                web = WebView(activity)
                web.settings.blockNetworkLoads = true
                activity.setContentView(web)
                LoginWeb.start(web, step.copy(url = "https://www.facebook.com/"), Mobile.clientHints()) {}
            }
            eventually {
                val text = java.util.concurrent.LinkedBlockingQueue<String>()
                onMain { web.evaluateJavascript("document.body.innerText") { text.add(it) } }
                assertTrue(text.poll(2, java.util.concurrent.TimeUnit.SECONDS)!!.contains("Debug builds"))
            }
        }
    }
}
