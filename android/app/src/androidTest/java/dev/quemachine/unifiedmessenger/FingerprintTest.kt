package dev.quemachine.unifiedmessenger

import android.util.Log
import android.webkit.WebView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.webkit.WebViewFeature
import dev.quemachine.unifiedmessenger.mobile.Mobile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

private const val TAG = "Fingerprint"

private const val ACCEPT_CH = "Accept-CH: Sec-CH-UA-Full-Version-List, Sec-CH-UA-Full-Version, " +
    "Sec-CH-UA-Platform-Version, Sec-CH-UA-Arch, Sec-CH-UA-Bitness, Sec-CH-UA-Model, Sec-CH-UA-WoW64, " +
    "Sec-CH-UA-Form-Factors, Sec-CH-Prefers-Color-Scheme, DPR, Viewport-Width"

/** Sends what a page's scripts can see back to the server, as a request's path. */
private const val PAGE = """<!doctype html><script>
(async () => {
  const data = navigator.userAgentData;
  const gl = document.createElement('canvas').getContext('webgl');
  const info = gl && gl.getExtension('WEBGL_debug_renderer_info');
  const report = {
    userAgent: navigator.userAgent,
    userAgentData: data ? await data.getHighEntropyValues(['architecture', 'bitness', 'fullVersionList',
      'model', 'platformVersion', 'uaFullVersion', 'wow64', 'formFactors']) : null,
    platform: navigator.platform,
    languages: navigator.languages,
    maxTouchPoints: navigator.maxTouchPoints,
    touchEvents: 'ontouchstart' in window,
    coarsePointer: matchMedia('(pointer: coarse)').matches,
    darkScheme: matchMedia('(prefers-color-scheme: dark)').matches,
    screen: screen.width + 'x' + screen.height,
    window: innerWidth + 'x' + innerHeight,
    devicePixelRatio: devicePixelRatio,
    cores: navigator.hardwareConcurrency,
    memory: navigator.deviceMemory,
    plugins: navigator.plugins.length,
    webdriver: navigator.webdriver,
    windowChrome: typeof window.chrome,
    renderer: info ? gl.getParameter(info.UNMASKED_RENDERER_WEBGL) : null,
  };
  await fetch('/report?' + encodeURIComponent(JSON.stringify(report)));
})();
</script>"""

/**
 * What the login web view says about itself, against what the engine's own
 * requests say. Everything recorded is logged under [TAG] for
 * docs/webview-fingerprint.md. The page is served by this device.
 */
class FingerprintTest {
    @get:Rule val permission = notifications()

    @Test
    fun theLoginWebViewSendsTheEnginesHeaders() {
        val hints = JSONObject(Mobile.clientHints())
        val brands = hints.getJSONArray("brands")
        val major = brands.getJSONObject(1).getString("majorVersion")
        fun list(version: String) = (0 until brands.length()).map { brands.getJSONObject(it) }
            .joinToString(", ") { "\"${it.getString("brand")}\";v=\"${it.getString(version)}\"" }
        // mautrix-meta's useragent.UserAgent, which the real cookie step carries.
        val agent = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/$major.0.0.0 Safari/537.36"

        LocalServer(listOf(ACCEPT_CH), PAGE).use { server ->
            val step = JSONObject()
                .put("type", "cookies").put("id", "cookies").put("instructions", "")
                .put("url", server.url("/")).put("userAgent", agent).put("waitForURLPattern", "")
                .put("fields", JSONArray())
                .put(
                    "cookies",
                    JSONArray().put(
                        JSONObject().put("id", "xs").put("name", "xs").put("domain", "127.0.0.1")
                            .put("required", true),
                    ),
                )
            val fake = FakeEngineApi().apply {
                isLoggedIn = false
                hasHistory = false
                loginSteps.add { step.toString() }
            }
            useFake(fake)
            launch<LoginActivity>().use {
                eventually { onView(withText("In this app")).perform(click()) }
                val report = eventually { server.requests.first { it.getValue("path").startsWith("/report?") } }
                val page = server.requests.first { it["path"] == "/" }

                Log.i(TAG, "webview ${WebView.getCurrentWebViewPackage()?.versionName}")
                for (feature in listOf(
                    WebViewFeature.USER_AGENT_METADATA,
                    WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST,
                    WebViewFeature.CUSTOM_REQUEST_HEADERS)) {
                    Log.i(TAG, "supports $feature: ${WebViewFeature.isFeatureSupported(feature)}")
                }
                for ((name, request) in listOf("page" to page, "fetch" to report)) {
                    for ((header, value) in request) {
                        if (header != "path") Log.i(TAG, "$name $header: $value")
                    }
                }
                val seen = JSONObject(android.net.Uri.decode(report.getValue("path").substringAfter('?')))
                for (key in seen.keys()) Log.i(TAG, "js $key: ${seen.get(key)}")

                assertEquals(agent, page["user-agent"])
                assertEquals(list("majorVersion"), page["sec-ch-ua"])
                assertEquals("\"${hints.getString("platform")}\"", page["sec-ch-ua-platform"])
                assertEquals("?0", page["sec-ch-ua-mobile"])
                // Recorded above, not asserted: X-Requested-With, which the app cannot remove.
                assertEquals("\"Desktop\"", report["sec-ch-ua-form-factors"])
                assertEquals(list("fullVersion"), report["sec-ch-ua-full-version-list"])
                assertEquals("\"\"", report["sec-ch-ua-platform-version"])
                assertEquals("\"\"", report["sec-ch-ua-model"])
                assertEquals(agent, seen.getString("userAgent"))
            }
        }
    }
}
