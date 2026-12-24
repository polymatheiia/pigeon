package dev.polymatheiia.pigeon

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.ByteArrayInputStream

/** The web view of the cookie step. */
object LoginWeb {
    private val metaHosts = listOf("facebook.com", "messenger.com", "fbcdn.net", "instagram.com", "cdninstagram.com")

    /** What debug builds do not load, so that trying the app cannot reach Meta. */
    fun blocked(url: String): Boolean {
        val host = Uri.parse(url).host?.lowercase()?.trimEnd('.') ?: return false
        return metaHosts.any { host == it || host.endsWith(".$it") }
    }

    /**
     * The step's cookies by ID, once [url] is where a finished login ends up and
     * every required cookie is there. [read] returns a Cookie header for a URL.
     */
    fun cookies(step: Step, url: String, read: (String) -> String?): Map<String, String>? {
        if (step.waitForURLPattern != "" && !Regex(step.waitForURLPattern).containsMatchIn(url)) return null
        val found = mutableMapOf<String, String>()
        for (cookie in step.cookies) {
            for (header in listOfNotNull(read("https://" + cookie.domain.trimStart('.')), read(url))) {
                for (pair in header.split(';')) {
                    if (pair.substringBefore('=').trim() == cookie.name) found[cookie.id] = pair.substringAfter('=')
                }
            }
        }
        return found.takeIf { step.cookies.all { !it.required || it.id in found } }
    }

    /** Removes every trace of a web session: the engine keeps its own, encrypted. */
    fun wipe(web: WebView?) {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        web?.clearCache(true)
    }

    /**
     * [wipe] for a web view that was just destroyed. Its requests are cancelled
     * a moment later, and an answer that arrives before that sets cookies again.
     */
    fun wipeAfterDestroy() {
        destroyedAt = SystemClock.uptimeMillis()
        wipe(null)
        main.postDelayed({ wipe(null) }, LATE_MS)
    }

    private const val LATE_MS = 1000L
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var destroyedAt = -LATE_MS

    /**
     * Calls [then] once nothing of an earlier login is left, which may be another account's: the late answers of a
     * destroyed web view are waited for, and then the storage is wiped. Main thread.
     */
    fun clean(then: () -> Unit) {
        main.postDelayed({
            WebStorage.getInstance().deleteAllData()
            CookieManager.getInstance().removeAllCookies { then() }
        }, (destroyedAt + LATE_MS - SystemClock.uptimeMillis()).coerceAtLeast(0))
    }

    /** Makes the web view announce itself as the engine's own requests will. */
    @SuppressLint("SetJavaScriptEnabled")
    fun configure(web: WebView, userAgent: String, hints: String) {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = userAgent
            // A desktop page on a phone.
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = false
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            WebSettingsCompat.setUserAgentMetadata(web.settings, metadata(JSONObject(hints)))
        }
        // X-Requested-With still names this app: this web view cannot drop it
        // (docs/webview-fingerprint.md).
    }

    private fun metadata(hints: JSONObject): UserAgentMetadata {
        val brands = hints.getJSONArray("brands")
        return UserAgentMetadata.Builder()
            .setBrandVersionList(
                (0 until brands.length()).map { brands.getJSONObject(it) }.map {
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand(it.getString("brand"))
                        .setMajorVersion(it.getString("majorVersion"))
                        .setFullVersion(it.getString("fullVersion"))
                        .build()
                },
            )
            .setFullVersion(hints.getString("fullVersion"))
            .setPlatform(hints.getString("platform"))
            .setPlatformVersion(hints.getString("platformVersion"))
            .setArchitecture(hints.getString("architecture"))
            .setBitness(hints.getInt("bitness"))
            .setModel(hints.getString("model"))
            .setMobile(hints.getBoolean("mobile"))
            // Left alone it says "Mobile", whatever the user agent says.
            .setFormFactors(listOf(if (hints.getBoolean("mobile")) "Mobile" else "Desktop"))
            .setWow64(false)
            .build()
    }

    /** Loads the step's page and calls [onCookies] once, when the login is done. */
    fun start(web: WebView, step: Step, hints: String, onCookies: (Map<String, String>) -> Unit) {
        configure(web, step.userAgent, hints)
        var done = false
        fun check(url: String) {
            if (done) return
            val found = cookies(step, url) { CookieManager.getInstance().getCookie(it) } ?: return
            done = true
            onCookies(found)
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) = check(url)

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) = check(url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                // No links into other apps.
                return url.scheme !in listOf("http", "https") || refused(url) != null
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) = refused(request.url)
        }
        if (BuildConfig.DEBUG) {
            ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest) = refused(request.url)
            })
        }
        web.loadUrl(step.url)
    }

    private fun refused(url: Uri): WebResourceResponse? {
        if (!BuildConfig.DEBUG || !blocked(url.toString())) return null
        return WebResourceResponse(
            "text/plain", "utf-8", 403, "Blocked", emptyMap(),
            ByteArrayInputStream("Debug builds do not load Meta's pages.".toByteArray()),
        )
    }
}
